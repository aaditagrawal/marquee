package com.mav.marquee.data

import android.content.Context
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import java.io.File

/**
 * Home payload with stale-while-revalidate: [cached] returns the last first screen from disk (fast, ~ms),
 * [fetch] refreshes every shelf in parallel and persists the result.
 *
 * A shelf whose request failed keeps its previous contents; only a successful empty answer removes it.
 */
object HomeRepository {
    private const val FILE = "home_snapshot.json"
    private const val FIRST = "home_first_screen.json"
    private const val MIN_SHELF = 5
    /** Shelves above and below the ones built from the catalog. */
    private val LEAD = setOf("resume", "nextup")
    private val TAIL = setOf("because", "collections")

    /** The complete current Home; never the first-screen excerpt. */
    @Volatile private var memory: HomeSnapshot? = null
    /** The instance the disk files hold, so an unchanged Home is not written again. */
    @Volatile private var persisted: HomeSnapshot? = null
    private val diskLock = Any()

    /**
     * [failure] is set when a shelf could not be refreshed and still shows its previous contents.
     * [tailFailure] is the same for the two optional shelves at the bottom, which is not worth a message.
     */
    class Refresh(val snapshot: HomeSnapshot, val failure: Throwable?, val tailFailure: Throwable? = null)

    private fun file(ctx: Context) = File(ctx.filesDir, FILE)
    private fun HomeSnapshot.isCurrentAccount() = userId == Session.userId && serverUrl == Session.serverUrl
    private fun read(f: File): HomeSnapshot? = runCatching { MarqueeJson.decodeFromString(HomeSnapshot.serializer(), f.readText()) }
        .getOrNull()?.takeIf { it.isCurrentAccount() }

    /** First screen (or everything, when already loaded) for the current user, or null. Does IO; not for the main thread. */
    fun cached(ctx: Context): HomeSnapshot? {
        memory?.let { if (it.isCurrentAccount()) return it }
        return read(File(ctx.filesDir, FIRST).takeIf { it.exists() } ?: file(ctx))
    }

    /** The complete saved Home. Shelves equal to those in [shown] keep their instances. Does IO on first use. */
    fun cachedFull(ctx: Context, shown: HomeSnapshot? = null): HomeSnapshot? {
        memory?.let { if (it.isCurrentAccount()) return it }
        return read(file(ctx))?.let { reuse(shown, it) }?.also { memory = it; persisted = it }
    }

    /**
     * Refreshes Home on worker threads. [publish], called on one too, receives Continue Watching and Next Up as soon as they are known, on top of
     * the shelves already on screen. Unchanged content comes back as the same instance.
     * Throws when nothing could be refreshed.
     */
    suspend fun fetch(ctx: Context, publish: suspend (HomeSnapshot) -> Unit = {}): Refresh = withContext(Dispatchers.Default) {
        val userId = Session.userId
        val serverUrl = Session.serverUrl
        val previous = withContext(Dispatchers.IO) {
            // Without the saved shelves there is nothing the catalog mark could vouch for.
            cachedFull(ctx).also { if (it == null) CatalogRepository.forget(ctx) }
        }
        fun saved(key: String) = previous?.rows?.firstOrNull { it.key == key }
        suspend fun commit(views: List<Item>, rows: List<HomeRow>): HomeSnapshot {
            val next = reuse(memory ?: previous, HomeSnapshot(userId, views, rows, System.currentTimeMillis(), serverUrl))
            currentCoroutineContext().ensureActive()
            if (userId != Session.userId || serverUrl != Session.serverUrl) throw CancellationException("Home account changed")
            memory = next
            return next
        }

        val viewsD = async { attempt { JellyfinRepository.views().filter { it.collectionType in BROWSABLE } } }
        val resumeD = async { attempt { JellyfinRepository.resume(20).map(::lean) } }
        val nextUpD = async { attempt { JellyfinRepository.nextUp(20).map(::lean) } }
        val stampD = async { attempt { CatalogRepository.stamp() } }
        val currentD = async(Dispatchers.IO) {
            val stamp = stampD.await().getOrNull()
            previous != null && stamp != null && CatalogRepository.isCurrent(ctx, stamp)
        }
        val collectionsD = async {
            attempt { shelf("collections", "Collections", JellyfinRepository.items(ItemQuery(includeItemTypes = listOf("BoxSet"), limit = 100)).items.map(::lean)) }
        }
        val becauseD = async {
            attempt<HomeRow?> {
                val played = JellyfinRepository.items(ItemQuery(includeItemTypes = listOf("Movie", "Episode"),
                    filters = listOf("IsPlayed"), sortBy = listOf(SortBy.DatePlayed), descending = true, limit = 1)).items.firstOrNull()
                val title = "Because you watched ${played?.seriesName ?: played?.name}"
                if (played == null) null
                // The server may order equal matches differently each time. Ask again only when something changed.
                else saved("because")?.takeIf { it.title == title && currentD.await() }
                    ?: shelf("because", title, JellyfinRepository.similar(played.seriesId ?: played.id, 20).map(::lean))
            }
        }

        // Continue Watching and Next Up first; they never wait for the catalog.
        val resume = resumeD.await()
        val nextUp = nextUpD.await()
        val resumeRow = resume.fold({ shelf("resume", "Continue Watching", it, wide = true) }, { saved("resume") })
        // Next Up minus anything already in Continue Watching.
        val resumeIds = (resume.getOrNull() ?: resumeRow?.items.orEmpty()).mapTo(HashSet()) { it.id }
        val nextUpRow = nextUp.fold({ items -> shelf("nextup", "Next Up", items.filter { it.id !in resumeIds }, wide = true) }, {
            saved("nextup")?.let { row -> row.copy(items = row.items.filter { it.id !in resumeIds }) }?.takeIf { it.items.isNotEmpty() }
        })
        val lead = listOfNotNull(resumeRow, nextUpRow)
        val savedCatalog = previous?.rows.orEmpty().filter { it.key !in LEAD && it.key !in TAIL }
        val savedTail = previous?.rows.orEmpty().filter { it.key in TAIL }
        val watched = HashMap<String, UserData>()
        for (item in resume.getOrNull().orEmpty() + nextUp.getOrNull().orEmpty()) item.userData?.let { watched[item.id] = it }

        // Titles that just left Continue Watching also sit in catalog shelves with their old progress.
        val finishedD = async {
            val shelved = savedCatalog.flatMapTo(HashSet()) { row -> row.items.map { it.id } }
            val left = if (resume.isFailure) emptyList<String>() else saved("resume")?.items.orEmpty().map { it.id }.filter { it !in resumeIds && it in shelved }
            if (left.isEmpty()) emptyList<Item>()
            else attempt { JellyfinRepository.items(ItemQuery(ids = left, limit = left.size, fields = emptyList())).items }.getOrDefault(emptyList<Item>())
        }

        if (resume.isSuccess || nextUp.isSuccess) {
            val views = previous?.views ?: viewsD.await().getOrNull()
            val rows = lead + withUserData(savedCatalog, watched) + savedTail
            // An empty Home would claim the library is empty before the catalog has answered.
            if (views != null && rows.isNotEmpty()) publish(commit(views, rows))
        }

        val views = viewsD.await()
        val stamp = stampD.await()
        if (views.isFailure && resume.isFailure && nextUp.isFailure && stamp.isFailure) throw views.exceptionOrNull()!!
        val savedViews = views.getOrNull() ?: previous?.views ?: throw views.exceptionOrNull()!!

        // Download the catalog only when the library changed or the saved shelves are old.
        val download = if (currentD.await() || previous != null && stamp.isFailure) null else attempt {
            val catalog = CatalogRepository.fetch(ctx)
            val cards = HashMap<String, Item>()
            CatalogIndex.rows(catalog.items, catalog.episodeAudio).map { row -> row.copy(items = row.items.map { cards.getOrPut(it.id) { lean(it) } }) }
        }
        if (previous == null) download?.exceptionOrNull()?.let { throw it }
        for (item in finishedD.await()) item.userData?.let { watched[item.id] = it }
        val catalogRows = download?.getOrNull() ?: withUserData(savedCatalog, watched)
        val becauseResult = becauseD.await()
        val collectionsResult = collectionsD.await()
        val because = becauseResult.getOrElse { saved("because") }
        val collections = collectionsResult.getOrElse { saved("collections") }

        val before = memory
        val snapshot = commit(savedViews, lead + catalogRows + listOfNotNull(because, collections))
        if (snapshot !== before) android.util.Log.i("Marquee", "MARQUEE_HOME_ROWS " + snapshot.rows.joinToString(" | ") { "${it.title}=${it.items.size}" })
        withContext(Dispatchers.IO) {
            val saved = persist(ctx, snapshot)
            if (download?.isSuccess == true) CatalogRepository.remember(ctx, stamp.getOrDefault(""), saved)
        }
        Refresh(snapshot, failureOf(listOf(resume, nextUp, views, stamp, download)), failureOf(listOf(becauseResult, collectionsResult)))
    }

    /** A lost connection wins over a refusal, because only the first is asked again once the server is back. */
    private fun failureOf(results: List<Result<*>?>): Throwable? {
        val failures = results.mapNotNull { it?.exceptionOrNull() }
        return failures.firstOrNull { it.isConnectivityFailure() } ?: failures.firstOrNull()
    }

    private suspend fun <T> attempt(block: suspend () -> T): Result<T> =
        try { Result.success(block()) } catch (e: CancellationException) { throw e } catch (e: Exception) { Result.failure(e) }

    private fun shelf(key: String, title: String, items: List<Item>, wide: Boolean = false): HomeRow? =
        if (items.size >= MIN_SHELF) HomeRow(key, title, items, wide) else null

    // Classifier metadata stays in catalog_index.json. A browse card must not repeatedly carry
    // every audio stream in each of the genre/language rows in the startup snapshot.
    private fun lean(item: Item) = item.copy(mediaStreams = null, mediaSources = null, people = null, chapters = null,
        studios = null, providerIds = null, originalTitle = null, productionLocations = null)

    private fun withUserData(rows: List<HomeRow>, fresh: Map<String, UserData>): List<HomeRow> = rows.map { row ->
        fun changed(item: Item) = fresh[item.id]?.takeIf { it != item.userData }
        if (row.items.none { changed(it) != null }) row
        else row.copy(items = row.items.map { item -> changed(item)?.let { item.copy(userData = it) } ?: item })
    }

    /**
     * [fresh] with every unchanged card, shelf or the whole snapshot replaced by its [old] instance, so the
     * UI can tell what changed by identity. The save time alone is not a change.
     */
    internal fun reuse(old: HomeSnapshot?, fresh: HomeSnapshot): HomeSnapshot {
        if (old == null || old.userId != fresh.userId || old.serverUrl != fresh.serverUrl) return fresh
        val oldRows = old.rows.associateBy { it.key }
        val rows = fresh.rows.map { row ->
            val before = oldRows[row.key]
            if (before == null || before === row) return@map row
            val cards = before.items.associateBy { it.id }
            val items = row.items.map { item -> cards[item.id]?.takeIf { it == item } ?: item }
            if (before.title == row.title && before.wide == row.wide && before.libraryId == row.libraryId && sameInstances(before.items, items)) before
            else row.copy(items = items)
        }
        val views = if (old.views == fresh.views) old.views else fresh.views
        return if (views === old.views && sameInstances(old.rows, rows)) old else fresh.copy(views = views, rows = rows)
    }

    internal fun <T : Any> sameInstances(a: List<T>, b: List<T>) = a.size == b.size && a.indices.all { a[it] === b[it] }

    /** True when the disk holds [snapshot] afterwards. */
    private fun persist(ctx: Context, snapshot: HomeSnapshot): Boolean = synchronized(diskLock) {
        if (persisted === snapshot) return@synchronized true
        // A newer refresh or a sign-out owns the files now.
        val valid = { memory === snapshot && snapshot.isCurrentAccount() }
        runCatching {
            fun write(name: String, content: HomeSnapshot) =
                writeAtomically(ctx, File(ctx.filesDir, name), MarqueeJson.encodeToString(HomeSnapshot.serializer(), content), valid)
            val written = write(FIRST, snapshot.copy(rows = snapshot.rows.take(1))) && write(FILE, snapshot)
            if (written) persisted = snapshot
            written
        }.getOrDefault(false)
    }

    fun clear(ctx: Context) {
        memory = null; persisted = null
        file(ctx).delete(); File(ctx.filesDir, FIRST).delete()
        CatalogRepository.forget(ctx)
    }

    private val BROWSABLE = setOf("movies", "tvshows", "boxsets", "homevideos", "musicvideos", null)
}

package com.mav.marquee.data

import android.content.Context
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.Serializable
import java.io.File

/**
 * An account-scoped, atomic disk index. Only unresolved series need a lazy episode lookup.
 *
 * Home keeps the shelves built from the last download, so the index itself is read back only when it is
 * downloaded again. [stamp] is the cheap question that decides whether a download is needed.
 */
object CatalogRepository {
    /** Shelves built from a download this recent are trusted, also after a process restart. */
    private const val MAX_AGE_MS = 30 * 60 * 1000L
    private val TYPES = listOf("Movie", "Series")

    @Serializable
    data class Snapshot(val account: String, val items: List<Item>,
        val episodeAudio: Map<String, List<MediaStream>> = emptyMap(), val savedAt: Long)

    /** The library's [stamp] when the saved Home shelves were built, and when that was. */
    @Serializable
    internal data class Mark(val account: String, val stamp: String, val fetchedAt: Long)
    @Volatile private var mark: Mark? = null

    private fun account() = "${Session.serverUrl}|${Session.userId}"
    private fun file(ctx: Context) = File(ctx.filesDir, "catalog_index.json")
    private fun markFile(ctx: Context) = File(ctx.filesDir, "catalog_mark.json")
    private fun cached(ctx: Context): Snapshot? = runCatching {
        MarqueeJson.decodeFromString(Snapshot.serializer(), file(ctx).readText())
    }.getOrNull()?.takeIf { it.account == account() }

    /** Changes when a film or show is added or removed: total count plus the newest DateCreated. One small request. */
    internal suspend fun stamp(): String {
        val newest = JellyfinRepository.items(ItemQuery(includeItemTypes = TYPES, fields = listOf("DateCreated"),
            sortBy = listOf(SortBy.DateAdded), descending = true, limit = 1))
        return "${newest.totalRecordCount}|${newest.items.firstOrNull()?.dateCreated.orEmpty()}"
    }

    /** Whether the saved shelves still describe a library with this [stamp]. Reads a small file once; call off the main thread. */
    internal fun isCurrent(ctx: Context, stamp: String): Boolean {
        val known = mark ?: runCatching { MarqueeJson.decodeFromString(Mark.serializer(), markFile(ctx).readText()) }.getOrNull()?.also { mark = it }
        return known != null && known.account == account() && known.stamp == stamp &&
            System.currentTimeMillis() - known.fetchedAt in 0 until MAX_AGE_MS
    }

    /** Record that Home's shelves now match [stamp]. Written after the shelves, so a crash between the two only costs a download. */
    internal fun remember(ctx: Context, stamp: String, saved: Boolean) {
        val next = Mark(account(), stamp, System.currentTimeMillis())
        mark = next
        if (saved) runCatching { writeAtomically(ctx, markFile(ctx), MarqueeJson.encodeToString(Mark.serializer(), next)) }
    }

    internal fun forget(ctx: Context) { mark = null; markFile(ctx).delete() }

    /** Downloads the complete catalog. */
    suspend fun fetch(ctx: Context): Snapshot = withContext(Dispatchers.IO) {
        val expected = account()
        val items = ArrayList<Item>()
        do {
            val page = JellyfinRepository.items(ItemQuery(includeItemTypes = TYPES,
                fields = Fields.Catalog, limit = 250, startIndex = items.size))
            items += page.items
        } while (page.items.isNotEmpty() && items.size < page.totalRecordCount)
        val audio = cached(ctx)?.episodeAudio.orEmpty().toMutableMap()
        // Sequential, bounded to this small unresolved set. The cached Home is already on screen.
        for (item in items) {
            if (item.type != "Series" || item.id in audio || CatalogIndex.classify(item).origin != CatalogIndex.Origin.Unknown) continue
            try { audio[item.id] = JellyfinRepository.firstEpisodeAudio(item.id) }
            catch (e: CancellationException) { throw e }
            catch (e: Exception) { if (e.isConnectivityFailure()) break } // The rest would only time out one by one.
        }
        if (expected != account()) throw CancellationException("Catalog account changed")
        val result = Snapshot(expected, items.distinctBy { it.id }, audio, System.currentTimeMillis())
        // Losing the disk copy costs a few audio lookups later; it must not fail the refresh.
        runCatching {
            writeAtomically(ctx, file(ctx), MarqueeJson.encodeToString(Snapshot.serializer(), result)) { expected == account() }
        }
        result
    }
}

/** Replace [target] in one step. [stillValid] is checked right before the swap. */
internal fun writeAtomically(ctx: Context, target: File, text: String, stillValid: () -> Boolean = { true }): Boolean {
    val tmp = File.createTempFile("save", ".tmp", ctx.filesDir)
    try {
        tmp.writeText(text)
        return stillValid() && tmp.renameTo(target)
    } finally { tmp.delete() }
}

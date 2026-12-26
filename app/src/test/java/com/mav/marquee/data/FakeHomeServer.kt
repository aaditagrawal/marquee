package com.mav.marquee.data

import okhttp3.mockwebserver.Dispatcher
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.RecordedRequest
import okhttp3.mockwebserver.SocketPolicy
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

/** Answers the requests Home makes from a small mutable library. All values are synthetic. */
internal class FakeHomeServer : AutoCloseable {
    private val server = MockWebServer()
    /** Paths, with the two `/Items` questions about the library named "stamp" and "catalog". */
    val requests = CopyOnWriteArrayList<String>()
    @Volatile var library = (1..6).map { film("film$it", day = it) }
    @Volatile var resume = (1..5).map { episode("resume$it") }
    @Volatile var nextUp = (1..5).map { episode("next$it") }
    @Volatile var collections = (1..5).map { Item(id = "set$it", name = "Set $it", type = "BoxSet") }
    /** Request names that answer HTTP [failingCode]. */
    @Volatile var failing = emptySet<String>()
    @Volatile var failingCode = 500
    /** Request names whose connection closes without an answer. */
    @Volatile var dropping = emptySet<String>()
    /** Every connection closes without an answer. */
    @Volatile var down = false
    /** Requests are accepted and never answered. */
    @Volatile var hanging = false
    /** Holds the catalog download until it is released. */
    @Volatile var catalogGate: CountDownLatch? = null

    init {
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                val url = request.requestUrl!!
                val types = url.queryParameter("includeItemTypes").orEmpty()
                val name = when {
                    url.encodedPath != "/Items" -> url.encodedPath
                    types == "BoxSet" -> "collections"
                    url.queryParameter("filters") == "IsPlayed" -> "played"
                    url.queryParameter("ids") != null -> "ids"
                    url.queryParameter("limit") == "1" -> "stamp"
                    else -> "catalog"
                }
                requests += name
                if (down || name in dropping) return MockResponse().setSocketPolicy(SocketPolicy.DISCONNECT_AFTER_REQUEST)
                if (hanging) return MockResponse().setSocketPolicy(SocketPolicy.NO_RESPONSE)
                if (name in failing) return MockResponse().setResponseCode(failingCode)
                val items = when (name) {
                    "/UserViews" -> listOf(Item(id = "movies", name = "Movies", type = "CollectionFolder", collectionType = "movies"))
                    "/UserItems/Resume" -> resume
                    "/Shows/NextUp" -> nextUp
                    "collections" -> collections
                    "stamp" -> library.sortedByDescending { it.dateCreated }.take(1)
                    "ids" -> library.filter { it.id in url.queryParameter("ids")!!.split(',') }
                    "catalog" -> { catalogGate?.await(10, TimeUnit.SECONDS); library }
                    "/Users/Me" -> return json("""{"Id":"user","Name":"Demo"}""")
                    "/System/Info/Public" -> return json("""{"Id":"server"}""")
                    else -> emptyList()
                }
                val total = if (name == "stamp") library.size else items.size
                return json(MarqueeJson.encodeToString(ItemsResult.serializer(), ItemsResult(items, total)))
            }
        }
        server.start()
        Session.login(server.url("/").toString(), "synthetic-token", "user", "Demo")
        ServerStatus.reset()
    }

    fun count(name: String) = requests.count { it == name }

    override fun close() {
        catalogGate?.countDown()
        Session.httpClient.dispatcher.cancelAll()
        Session.logout(); Session.setServer("")
        ServerStatus.reset()
        server.shutdown()
    }

    companion object {
        fun film(id: String, day: Int, positionTicks: Long = 0) = Item(id = id, name = id, type = "Movie", mediaType = "Video",
            dateCreated = "2026-01-%02dT00:00:00Z".format(day), runTimeTicks = 1_000_000, userData = UserData(playbackPositionTicks = positionTicks))
        fun episode(id: String, positionTicks: Long = 100) = Item(id = id, name = id, type = "Episode", mediaType = "Video",
            runTimeTicks = 1_000_000, userData = UserData(playbackPositionTicks = positionTicks))
        private fun json(body: String) = MockResponse().setHeader("Content-Type", "application/json").setBody(body)

        /** What a process restart leaves: the files, and nothing in memory. */
        fun forgetMemory() {
            for (name in listOf("memory", "persisted")) HomeRepository::class.java.getDeclaredField(name).apply { isAccessible = true }.set(null, null)
            CatalogRepository::class.java.getDeclaredField("mark").apply { isAccessible = true }.set(null, null)
        }
    }
}

package com.mav.marquee.data

import com.mav.marquee.data.FakeHomeServer.Companion.film
import com.mav.marquee.data.FakeHomeServer.Companion.forgetMemory
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.After
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import java.util.concurrent.CountDownLatch

/** What Home keeps, publishes and downloads, against a local server. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [30], application = android.app.Application::class)
class HomeRepositoryTest {
    private lateinit var server: FakeHomeServer
    private val app get() = RuntimeEnvironment.getApplication()

    @Before fun setup() {
        Session::class.java.getDeclaredField("prefs").apply { isAccessible = true }.set(null, null)
        Session.init(app)
        server = FakeHomeServer()
        HomeRepository.clear(app)
    }
    @After fun cleanup() { HomeRepository.clear(app); server.close() }

    private fun fetch() = runBlocking { withTimeout(20_000) { HomeRepository.fetch(app) } }
    private fun HomeSnapshot.row(key: String) = rows.firstOrNull { it.key == key }

    @Test fun failedShelvesKeepTheirRowsOnScreenAndOnDisk() {
        val before = fetch().snapshot
        assertEquals(listOf("resume", "nextup", "recent", "collections"), before.rows.map { it.key })
        server.failing = setOf("/UserItems/Resume", "/Shows/NextUp", "collections")
        server.library = server.library + film("film7", day = 7) // Something else did change, so Home is saved again.
        val after = fetch()
        assertNotNull(after.failure)
        for (key in listOf("resume", "nextup", "collections")) assertSame(before.row(key), after.snapshot.row(key))
        forgetMemory()
        val saved = requireNotNull(HomeRepository.cachedFull(app))
        assertEquals(after.snapshot.rows, saved.rows)
        assertEquals("film7", saved.row("recent")!!.items.first().id)
    }

    @Test fun aRefusedShelfDoesNotHideALostConnection() {
        fetch()
        server.failing = setOf("/UserItems/Resume")
        assertFalse(fetch().failure!!.isConnectivityFailure())
        server.dropping = setOf("/Shows/NextUp")
        assertTrue(fetch().failure!!.isConnectivityFailure())
    }

    @Test fun aStartingServerCountsAsAwayAndARefusalDoesNot() {
        server.failing = setOf("/System/Info/Public")
        fun ask() = runBlocking { runCatching { JellyfinRepository.publicInfo() } }
        ask()
        assertFalse(ServerStatus.isDown)
        server.failingCode = 503
        ask()
        assertTrue(ServerStatus.isDown)
        val recoveries = ServerStatus.recovered.value
        server.failing = emptySet()
        assertTrue(ask().isSuccess)
        assertEquals(recoveries + 1, ServerStatus.recovered.value)
    }

    @Test fun emptyAnswerRemovesTheRow() {
        fetch()
        server.resume = emptyList()
        val after = fetch()
        assertNull(after.failure)
        assertNull(after.snapshot.row("resume"))
    }

    @Test fun unchangedRefreshReturnsTheSameSnapshotWithoutADownload() {
        val first = fetch().snapshot
        val second = fetch()
        assertSame(first, second.snapshot)
        assertNull(second.failure)
        assertEquals(1, server.count("catalog"))
        assertEquals(2, server.count("stamp"))
    }

    @Test fun recentCatalogIsTrustedAfterARestart() {
        val first = fetch().snapshot
        forgetMemory()
        assertEquals(first.rows, fetch().snapshot.rows)
        assertEquals(1, server.count("catalog"))
    }

    @Test fun newItemIsFoundAndOtherCardsKeepTheirInstances() {
        val before = fetch().snapshot.row("recent")!!.items
        server.library = server.library + film("film7", day = 7)
        val after = fetch().snapshot.row("recent")!!.items
        assertEquals("film7", after.first().id)
        assertEquals(2, server.count("catalog"))
        assertEquals(before.size, after.drop(1).size)
        before.zip(after.drop(1)).forEach { (old, new) -> assertSame(old, new) }
    }

    @Test fun continueWatchingDoesNotWaitForTheCatalog() = runBlocking {
        HomeRepository.fetch(app)
        val gate = CountDownLatch(1)
        server.catalogGate = gate
        server.library = server.library + film("film7", day = 7)
        server.resume = listOf(FakeHomeServer.episode("fresh")) + server.resume
        val shown = CompletableDeferred<HomeSnapshot>()
        val refresh = async(Dispatchers.Default) { HomeRepository.fetch(app) { shown.complete(it) } }
        val early = withTimeout(5_000) { shown.await() }
        assertEquals("fresh", early.rows.first { it.key == "resume" }.items.first().id)
        assertEquals("film6", early.rows.first { it.key == "recent" }.items.first().id)
        assertFalse(refresh.isCompleted)
        gate.countDown()
        assertEquals("film7", withTimeout(10_000) { refresh.await() }.snapshot.rows.first { it.key == "recent" }.items.first().id)
    }

    @Test fun catalogShelvesFollowWatchedProgress() {
        val watching = film("film3", day = 3, positionTicks = 500)
        server.library = server.library.map { if (it.id == "film3") watching else it }
        server.resume = server.resume + watching
        assertEquals(500L, fetch().snapshot.row("recent")!!.items.first { it.id == "film3" }.userData!!.playbackPositionTicks)
        // Finished: it leaves Continue Watching, and its other cards lose their progress bar too.
        server.resume = server.resume - watching
        server.library = server.library.map { if (it.id == "film3") it.copy(userData = UserData(played = true)) else it }
        val after = fetch().snapshot.row("recent")!!.items.first { it.id == "film3" }
        assertEquals(UserData(played = true), after.userData)
        assertEquals(1, server.count("catalog"))
    }

    @Test fun outcomesReachServerStatusExceptCancellation() = runBlocking {
        val start = ServerStatus.recovered.value
        server.down = true
        assertTrue(runCatching { JellyfinRepository.views() }.exceptionOrNull()!!.isConnectivityFailure())
        assertTrue(ServerStatus.isDown)
        server.down = false
        server.failing = setOf("/UserViews")
        val refused = runCatching { JellyfinRepository.views() }.exceptionOrNull()!!
        assertFalse(refused.isConnectivityFailure())
        assertFalse("any HTTP answer means the server is there", ServerStatus.isDown)
        assertEquals(start + 1, ServerStatus.recovered.value)

        server.hanging = true
        val asked = server.requests.size
        val job = launch(Dispatchers.Default) { JellyfinRepository.views() }
        withTimeout(5_000) { while (server.requests.size == asked) delay(10) }
        job.cancelAndJoin()
        assertFalse("giving up says nothing about the server", ServerStatus.isDown)
    }

    @Test fun nothingAnsweredIsAFailureAndLosesNothing() {
        val before = fetch().snapshot
        server.down = true
        assertTrue(runCatching { fetch() }.exceptionOrNull()!!.isConnectivityFailure())
        assertSame(before, HomeRepository.cachedFull(app))
    }
}

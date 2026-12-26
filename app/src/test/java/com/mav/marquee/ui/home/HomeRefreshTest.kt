package com.mav.marquee.ui.home

import android.net.ConnectivityManager
import android.os.Looper
import com.mav.marquee.data.FakeHomeServer
import com.mav.marquee.data.HomeRepository
import com.mav.marquee.data.ServerStatus
import com.mav.marquee.offline.OfflineApplication
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import org.junit.After
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowNetwork
import java.time.Duration

/** HomeController's refresh, recovery and focus rules against a local server. The test thread is the main thread. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [30], application = OfflineApplication::class)
class HomeRefreshTest {
    private lateinit var server: FakeHomeServer
    private var loop: Job? = null
    private val app get() = RuntimeEnvironment.getApplication()

    @Before fun setup() {
        server = FakeHomeServer()
        HomeRepository.clear(app)
        HomeController.reset()
        HomeController.error.value = null
        HomeController.setContextArtEnabled(false)
    }
    @After fun cleanup() {
        loop?.cancel()
        HomeController.reset()
        HomeController.error.value = null
        HomeRepository.clear(app)
        server.close()
    }

    /** Runs main-thread work until [done]. [stepMs] moves the main clock, which drives retry delays. */
    private fun pump(what: String, stepMs: Long = 0, done: () -> Boolean) {
        val deadline = System.nanoTime() + 8_000_000_000
        while (!done()) {
            assertTrue("timed out: $what", System.nanoTime() < deadline)
            if (stepMs > 0) shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(stepMs)) else shadowOf(Looper.getMainLooper()).idle()
            Thread.sleep(5)
        }
    }
    private fun refresh() {
        val job = requireNotNull(HomeController.refresh(app))
        pump("refresh") { job.isCompleted }
    }
    private fun keepConnected() { loop = CoroutineScope(Dispatchers.Main).launch { HomeController.keepConnected(app) } }
    private val rows get() = HomeController.snapshot.value!!.rows
    private fun focus(key: String, index: Int) {
        val row = rows.indexOfFirst { it.key == key }
        val item = rows[row].items[index]
        HomeController.restore = key to item.id; HomeController.restoreHero = false
        HomeController.collapsed.value = row > 0
        HomeController.onFocus(item)
        HomeController.column.requestScrollToItem(row)
        HomeController.rowState(key).requestScrollToItem(index)
    }

    @Test fun retryReplacesAHungRefresh() {
        server.hanging = true
        val hung = requireNotNull(HomeController.refresh(app))
        pump("requests sent") { server.requests.isNotEmpty() }
        assertSame("an automatic refresh leaves the running one alone", hung, HomeController.refresh(app))
        server.hanging = false
        HomeController.retry(app)
        assertTrue(hung.isCancelled)
        pump("retry, before the hung requests reach their 10 s deadline") { HomeController.snapshot.value != null }
        assertNull(HomeController.error.value)
    }

    @Test fun homeRecoversByItselfAfterAnOutage() {
        val recoveries = ServerStatus.recovered.value
        server.down = true
        refresh()
        assertNotNull(HomeController.error.value)
        assertTrue(ServerStatus.isDown)
        keepConnected()
        server.down = false
        pump("recovery", stepMs = 250) { HomeController.snapshot.value != null }
        assertNull(HomeController.error.value)
        assertEquals(recoveries + 1, ServerStatus.recovered.value)
    }

    @Test fun partialFailureSaysSoUntilARefreshSucceeds() {
        refresh()
        assertNull(HomeController.error.value)
        server.failing = setOf("/UserItems/Resume")
        refresh()
        assertNotNull(HomeController.error.value)
        assertTrue("the saved row stays", rows.any { it.key == "resume" })
        server.failing = setOf("collections")
        refresh()
        assertNull("an optional shelf is not worth a message", HomeController.error.value)
    }

    @Test fun returningNetworkRetriesAtOnce() {
        server.down = true
        refresh()
        keepConnected()
        val manager = app.getSystemService(ConnectivityManager::class.java)
        pump("callback") { shadowOf(manager).networkCallbacks.isNotEmpty() }
        server.down = false
        shadowOf(manager).networkCallbacks.toList().forEach { it.onAvailable(ShadowNetwork.newInstance(1)) }
        // The main clock stands still, so none of the retry delays can have passed.
        pump("recovery") { HomeController.snapshot.value != null }
    }

    @Test fun outageSeenByAnotherScreenIsProbedWithoutReloadingHome() {
        refresh()
        val recoveries = ServerStatus.recovered.value
        val shelves = server.count("/UserItems/Resume")
        ServerStatus.unreachable()
        keepConnected()
        pump("probe", stepMs = 250) { ServerStatus.recovered.value == recoveries + 1 }
        assertEquals(shelves, server.count("/UserItems/Resume"))
    }

    @Test fun unchangedRefreshLeavesTheSnapshotAlone() {
        refresh()
        val before = HomeController.snapshot.value
        refresh()
        assertSame(before, HomeController.snapshot.value)
    }

    @Test fun newItemAppearsWithoutMovingTheFocusedCard() {
        refresh()
        focus("recent", 2)
        val focused = HomeController.restore
        val row = HomeController.column.firstVisibleItemIndex
        server.library = server.library + FakeHomeServer.film("film7", day = 7)
        refresh()
        assertEquals("film7", rows[row].items.first().id)
        assertEquals(focused, HomeController.restore)
        assertEquals(row, HomeController.column.firstVisibleItemIndex)
        assertEquals("the card keeps its place on screen", 3, HomeController.rowState("recent").firstVisibleItemIndex)
    }

    @Test fun shelfArrivingAboveTheFocusedFirstRowWaitsBelow() {
        server.resume = emptyList(); server.nextUp = emptyList()
        refresh()
        focus("recent", 1)
        server.resume = (1..5).map { FakeHomeServer.episode("resume$it") }
        refresh()
        assertEquals(listOf("recent", "resume"), rows.take(2).map { it.key })
        assertEquals(0, HomeController.column.firstVisibleItemIndex)
        HomeController.onControlFocus("play")
        refresh()
        assertEquals(listOf("resume", "recent"), rows.take(2).map { it.key })
    }

    @Test fun finishedTitleHandsFocusToTheCardInItsPlace() {
        server.resume = (1..6).map { FakeHomeServer.episode("resume$it") }
        refresh()
        focus("resume", 1)
        server.resume = server.resume.filter { it.id != "resume2" }
        refresh()
        assertEquals("resume" to "resume3", HomeController.restore)
        assertEquals("resume3", HomeController.hero.value?.id)
        assertEquals(1, HomeController.rowState("resume").firstVisibleItemIndex)
    }

    @Test fun progressIsAskedForAgainAfterThePlayerReported() {
        HomeController.onResume(app)
        refresh()
        HomeController.playbackStarted(); HomeController.onPause()
        val asked = server.count("/UserItems/Resume")
        HomeController.onResume(app)
        shadowOf(Looper.getMainLooper()).idle()
        assertEquals("too early: the player has not reported yet", asked, server.count("/UserItems/Resume"))
        server.resume = server.resume.map { it.copy(userData = it.userData?.copy(playbackPositionTicks = 900)) }
        HomeController.playbackStopped(app)
        pump("fresh progress", stepMs = 100) { rows.first().items.first().userData?.playbackPositionTicks == 900L }
        HomeController.onPause()
    }
}

// SPDX-License-Identifier: GPL-3.0-or-later
package com.mav.marquee.ui.library

import android.os.Looper
import android.view.WindowManager
import androidx.activity.ComponentActivity
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.SideEffect
import androidx.compose.ui.input.InputMode
import androidx.compose.ui.platform.LocalInputModeManager
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import com.mav.marquee.data.ServerStatus
import com.mav.marquee.data.Session
import com.mav.marquee.offline.OfflineApplication
import com.mav.marquee.offline.OfflineServer
import com.mav.marquee.ui.nav.LocalNavigator
import com.mav.marquee.ui.nav.Navigator
import com.mav.marquee.ui.nav.Route
import org.junit.*
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

/** Filter lists, failed library pages and the pages that span every library. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [30], qualifiers = "sw540dp-w960dp-h540dp-land-television-xhdpi-notouch", application = OfflineApplication::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class LibraryRecoveryTest {
    @get:Rule val compose = createAndroidComposeRule<ComponentActivity>()
    private lateinit var server: OfflineServer

    @Before fun setup() {
        ServerStatus.reset()
        compose.activity.setTheme(com.mav.marquee.R.style.Theme_Marquee)
        compose.activity.window.addFlags(WindowManager.LayoutParams.FLAG_FULLSCREEN)
        server = OfflineServer(compose.activity)
        server.start()
    }
    @After fun cleanup() { server.close(); ServerStatus.reset() }

    private fun requests(path: String) = server.requests.count { it == path }
    /** Runs the main looper between checks; waitUntil alone only advances the Compose clock. */
    private fun waitFor(condition: () -> Boolean) = compose.waitUntil(15_000) { compose.waitForIdle(); condition() }
    /** Drives the model without a composition. */
    private fun await(message: String, condition: () -> Boolean) {
        val deadline = System.nanoTime() + 15_000_000_000
        while (!condition()) {
            Assert.assertTrue(message, System.nanoTime() < deadline)
            Thread.sleep(10)
            shadowOf(Looper.getMainLooper()).idle()
        }
    }

    @Test fun filtersLoadInParallelAndCanBeRetried() {
        val model = LibraryModel.get("offline-facets", "movies")
        server.holdData = true
        model.loadFacets()
        // Neither has been answered, so the second request did not wait for the first.
        await("Genres and years are requested together") { requests("/Genres") == 1 && requests("/Years") == 1 }
        model.loadFacets()
        Session.httpClient.dispatcher.cancelAll()
        server.holdData = false
        await("A failure can be retried") { model.loadFacets(); model.genres.isNotEmpty() && requests("/Years") == 2 }
        Assert.assertEquals(listOf("Comedy"), model.genres)
        repeat(10) { Thread.sleep(20); shadowOf(Looper.getMainLooper()).idle(); model.loadFacets() }
        Assert.assertEquals("Loaded filters are kept for the library", 2, requests("/Genres"))
        Assert.assertEquals(2, requests("/Years"))
    }

    @Test fun libraryPagesFiltersAndLetterJumpsUseTheSameScope() {
        val movies = LibraryModel.get(null, "movies")
        val shows = LibraryModel.get(null, "tvshows")
        val archive = LibraryModel.get("archive-movies", "movies")
        Assert.assertNotSame(movies, shows)
        Assert.assertNotSame(movies, archive)
        for ((model, type, parentId) in listOf(
            Triple(movies, "Movie", null),
            Triple(shows, "Series", null),
            Triple(archive, "Movie", "archive-movies"),
        )) {
            server.libraryRequests.clear()
            model.reloadIfNeeded()
            await("The first page loads") { model.itemAt(0) != null }
            model.loadFacets()
            model.jump('m')
            await("Filters and the letter jump load") {
                !model.jumpBusy && server.libraryRequests.any { it.encodedPath == "/Genres" } &&
                    server.libraryRequests.any { it.encodedPath == "/Years" }
            }
            Assert.assertNull(model.jumpError)
            val items = server.libraryRequests.filter { it.encodedPath == "/Items" }
            Assert.assertTrue(items.any { it.queryParameter("nameLessThan") == null })
            Assert.assertTrue(items.any { it.queryParameter("nameLessThan") == "m" })
            for (url in server.libraryRequests) {
                Assert.assertEquals(parentId, url.queryParameter("parentId"))
                Assert.assertEquals(type, url.queryParameter("includeItemTypes"))
            }
            Assert.assertEquals(type, model.itemAt(0)!!.type)
        }
    }

    @Test fun failedLibraryLoadsAndMovesFocusFromRetryWhenTheServerRecovers() {
        val model = LibraryModel.get("offline-recovery", "movies")
        val nav = Navigator(Route.Library("offline-recovery", "Movies", "movies"))
        server.fail = true
        compose.setContent {
            val input = LocalInputModeManager.current
            SideEffect { input.requestInputMode(InputMode.Keyboard) }
            CompositionLocalProvider(LocalNavigator provides nav) { LibraryScreen("offline-recovery", "Movies", "movies") }
        }
        waitFor { model.error != null && model.retryFocused }

        server.fail = false
        ServerStatus.unreachable(); ServerStatus.reachable()
        waitFor { model.itemAt(0) != null }
        compose.waitForIdle()
        Assert.assertNull(model.error)
        compose.onNode(isFocused() and hasAnyAncestor(hasTestTag("library/0")), useUnmergedTree = true).assertExists()
    }
}

package com.mav.marquee.ui.detail

import android.os.Looper
import android.view.WindowManager
import androidx.activity.ComponentActivity
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.SideEffect
import androidx.compose.ui.input.InputMode
import androidx.compose.ui.platform.LocalInputModeManager
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import com.mav.marquee.data.ServerStatus
import com.mav.marquee.offline.OfflineApplication
import com.mav.marquee.offline.OfflineFixtures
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

/** A detail page that failed loads again: on the next visit, and by itself when the server comes back. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [30], qualifiers = "sw540dp-w960dp-h540dp-land-television-xhdpi-notouch", application = OfflineApplication::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class DetailRecoveryTest {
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

    private fun titleRequests() = server.requests.count { it == "/Items/${OfflineFixtures.SERIES_ID}" }
    private fun recover() { ServerStatus.unreachable(); ServerStatus.reachable() }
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

    @Test fun failedPageLoadsAgainOnReentryAndALoadedPageDoesNot() {
        val model = DetailModel.get(OfflineFixtures.SERIES_ID)
        server.fail = true
        model.load(compose.activity)
        await("The first load fails") { model.error != null && !model.loading }
        Assert.assertEquals(1, titleRequests())

        server.fail = false
        model.load(compose.activity)
        await("Coming back loads the page") { model.item != null && !model.loading }
        Assert.assertNull(model.error)
        Assert.assertEquals(OfflineFixtures.episodes.size, model.currentEpisodes?.size)
        Assert.assertEquals(2, titleRequests())

        model.load(compose.activity)
        repeat(10) { Thread.sleep(20); shadowOf(Looper.getMainLooper()).idle() }
        Assert.assertEquals("A loaded page is kept", 2, titleRequests())
    }

    @Test fun visibleFailedPageLoadsWhenTheServerRecovers() {
        val model = DetailModel.get(OfflineFixtures.SERIES_ID)
        val nav = Navigator(Route.Detail(OfflineFixtures.SERIES_ID))
        server.fail = true
        compose.setContent {
            val input = LocalInputModeManager.current
            SideEffect { input.requestInputMode(InputMode.Keyboard) }
            CompositionLocalProvider(LocalNavigator provides nav) { DetailScreen(OfflineFixtures.SERIES_ID) }
        }
        waitFor { model.error != null && model.focus.last == "retry" }

        // Still down: the page keeps its message and its focused Retry button.
        recover()
        waitFor { titleRequests() == 2 }
        repeat(10) { Thread.sleep(20); compose.waitForIdle() }
        Assert.assertEquals("One recovery is one attempt", 2, titleRequests())
        Assert.assertNotNull(model.error)
        Assert.assertEquals("retry", model.focus.last)

        server.fail = false
        recover()
        waitFor { model.item != null && model.currentEpisodes != null && model.focus.last == "play" }
        Assert.assertNull(model.error)
        val loaded = titleRequests()
        recover()
        repeat(10) { Thread.sleep(20); compose.waitForIdle() }
        Assert.assertEquals("A loaded page ignores later recoveries", loaded, titleRequests())
    }
}

// SPDX-License-Identifier: GPL-3.0-or-later
package com.mav.marquee.login

import androidx.activity.ComponentActivity
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.ui.input.InputMode
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.platform.LocalInputModeManager
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import com.mav.marquee.data.FakeJellyfin
import com.mav.marquee.data.ServerMove
import com.mav.marquee.data.Session
import com.mav.marquee.ui.nav.LocalNavigator
import com.mav.marquee.ui.nav.Navigator
import com.mav.marquee.ui.nav.Route
import com.mav.marquee.ui.settings.SettingsScreen
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

/** Settings > Change server address, driven by D-pad against local synthetic servers. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [30], qualifiers = "sw540dp-w960dp-h540dp-land-television-xhdpi-notouch", application = LoginRenderApp::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class ServerChangeScreenTest {
    @get:Rule val compose = createAndroidComposeRule<ComponentActivity>()
    private val current = FakeJellyfin(FakeJellyfin.HOME_ID)
    private val nav = Navigator(Route.Settings)

    @Before fun setup() {
        resetSettingsMemory()
        Session::class.java.getDeclaredField("prefs").apply { isAccessible = true }.set(null, null)
        Session.init(compose.activity)
        Session.login(current.url, FakeJellyfin.TOKEN, FakeJellyfin.USER, "Demo", FakeJellyfin.HOME_ID)
        compose.activity.window.decorView.requestFocusFromTouch()
        compose.setContent {
            val inputMode = LocalInputModeManager.current
            LaunchedEffect(Unit) { inputMode.requestInputMode(InputMode.Keyboard) }
            CompositionLocalProvider(LocalNavigator provides nav) { SettingsScreen() }
        }
        waitForText("Synthetic")
        compose.waitUntil(15_000) { compose.onAllNodesWithText("Checking server…").fetchSemanticsNodes().isEmpty() }
        compose.onNode(isFocused()).assertTextContains("Switch user")
        key(Key.DirectionUp)
        compose.onNode(isFocused()).assertTextContains("Change server address")
        key(Key.DirectionCenter)
        compose.onNode(isFocused()).assertTextContains("Connect")
        compose.onNode(hasSetTextAction()).assertTextContains(current.url)
    }

    @After fun cleanup() {
        Session.logout(); Session.setServer("")
        current.close()
        resetSettingsMemory()
    }

    /** Settings keeps its list position and focus in a process-wide object; do not leak it into other tests. */
    private fun resetSettingsMemory() {
        val type = Class.forName("com.mav.marquee.ui.settings.SettingsMemory")
        val memory = type.getDeclaredField("INSTANCE").apply { isAccessible = true }.get(null)
        val list = type.getDeclaredMethod("getList").apply { isAccessible = true }.invoke(memory) as androidx.compose.foundation.lazy.LazyListState
        val focus = type.getDeclaredMethod("getFocus").apply { isAccessible = true }.invoke(memory) as com.mav.marquee.ui.library.kit.FocusMemory
        list.requestScrollToItem(0)
        focus.last = null
        focus.pending = null
    }

    private fun waitForText(text: String) =
        compose.waitUntil(15_000) { compose.onAllNodesWithText(text).fetchSemanticsNodes().isNotEmpty() }

    private fun key(k: Key) {
        compose.onRoot().performKeyInput { pressKey(k) }
        compose.waitForIdle()
    }

    /** Typing focuses the field, so press Connect through its semantics action. */
    private fun connect(address: String) {
        compose.onNode(hasSetTextAction()).performTextReplacement(address)
        compose.onNodeWithText("Connect").performSemanticsAction(SemanticsActions.OnClick) { it() }
        compose.waitForIdle()
    }

    private fun back() {
        compose.runOnIdle { compose.activity.onBackPressedDispatcher.onBackPressed() }
        compose.waitForIdle()
    }

    private fun assertBackOnSettingsRow() {
        compose.onNode(isFocused()).assertTextContains("Change server address")
        assertEquals(Route.Settings, nav.current)
        assertEquals(current.url, Session.serverUrl)
        assertEquals(FakeJellyfin.TOKEN, Session.accessToken)
    }

    @Test fun backAndCancelKeepTheAddress() {
        back()
        assertBackOnSettingsRow()
        key(Key.DirectionCenter)
        key(Key.DirectionRight)
        compose.onNode(isFocused()).assertTextContains("Cancel")
        key(Key.DirectionCenter)
        assertBackOnSettingsRow()
    }

    @Test fun sameServerOpensHomeWithoutSignIn() {
        FakeJellyfin(FakeJellyfin.HOME_ID).use { moved ->
            connect(moved.url)
            compose.waitUntil(15_000) { nav.current == Route.Home }
            assertEquals(moved.url, Session.serverUrl)
            assertEquals(FakeJellyfin.TOKEN, Session.accessToken)
        }
    }

    @Test fun differentServerAsksForSignInAndBackReturns() {
        FakeJellyfin(FakeJellyfin.OTHER_ID).use { other ->
            connect(other.url)
            waitForText("Who’s watching?")
            compose.onNodeWithText(ServerMove.DIFFERENT).assertExists()
            compose.onNodeWithText("Quick Connect").assertExists()
            assertEquals(emptyList<String>(), other.withToken())
            back()
            compose.onNode(hasSetTextAction()).assertTextContains(other.url)
            back()
            assertBackOnSettingsRow()
        }
    }
}

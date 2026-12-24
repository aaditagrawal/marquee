package com.mav.marquee.player

import android.app.Application
import android.content.Intent
import android.view.KeyEvent
import android.view.View
import android.view.ViewGroup
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.TextView
import androidx.activity.ComponentActivity
import androidx.lifecycle.lifecycleScope
import androidx.media3.common.MediaItem
import androidx.media3.common.PlaybackException
import androidx.media3.common.Player
import androidx.media3.exoplayer.ExoPlayer
import com.mav.marquee.R
import com.mav.marquee.data.ServerStatus
import com.mav.marquee.data.Session
import java.lang.reflect.Proxy
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.cancel
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonObject
import okhttp3.mockwebserver.Dispatcher
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.RecordedRequest
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowLooper

/** The activity's recovery decisions with a recording player and a local server. No codec or media I/O. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [30], application = Application::class, qualifiers = "w960dp-h540dp-xhdpi")
class PlayerRecoveryTest {
    private class Recorder(var playing: Boolean = true) {
        val calls = mutableListOf<String>()
        var state = Player.STATE_IDLE
        fun exo(): ExoPlayer = Proxy.newProxyInstance(ExoPlayer::class.java.classLoader, arrayOf(ExoPlayer::class.java)) { _, method, args ->
            when (method.name) {
                "getPlaybackState" -> state
                "getPlayWhenReady" -> playing
                "isPlaying" -> false
                "getCurrentPosition" -> 42_000L
                "getDuration" -> 3_600_000L
                "getBufferedPosition" -> 42_000L
                "stop", "prepare", "play", "pause" -> { calls += method.name; Unit }
                "setPlayWhenReady" -> { calls += "playWhenReady=${args!![0]}"; Unit }
                else -> throw AssertionError("Unexpected player call ${method.name}")
            }
        } as ExoPlayer
    }

    private class Fixture(val activity: PlayerActivity, val player: Recorder, val server: MockWebServer) {
        @Volatile var up = true
        fun field(name: String) = PlayerActivity::class.java.getDeclaredField(name).apply { isAccessible = true }
        @Suppress("UNCHECKED_CAST") fun <T> get(name: String): T = field(name).get(activity) as T
        fun set(name: String, value: Any?) = field(name).set(activity, value)
        fun call(name: String) { PlayerActivity::class.java.getDeclaredMethod(name).apply { isAccessible = true }.invoke(activity) }
        fun error(code: Int) = get<Player.Listener>("playerListener").onPlayerError(PlaybackException("synthetic", null, code))
        val mode get() = get<DeviceProfile.Mode>("mode")
        /** Runs the paused main looper while real I/O threads answer. */
        fun until(what: String, condition: () -> Boolean) {
            val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(10)
            while (!condition()) {
                assertTrue("Timed out waiting for $what", System.nanoTime() < deadline)
                ShadowLooper.idleMainLooper(50, TimeUnit.MILLISECONDS)
                Thread.sleep(5)
            }
        }
    }

    private fun withPlayer(playing: Boolean = true, test: Fixture.() -> Unit) {
        PlaybackCapabilities.override = ReferenceDevices.BRAVIA_VU1
        val app = RuntimeEnvironment.getApplication()
        Session::class.java.getDeclaredField("prefs").apply { isAccessible = true }.set(null, null)
        Session.init(app)
        val server = MockWebServer()
        val activity = Robolectric.buildActivity(PlayerActivity::class.java,
            Intent().putExtra("itemId", "item").putExtra("osdLayer", false)).get()
        activity.setTheme(R.style.Theme_Marquee_Player)
        val player = Recorder(playing)
        val fixture = Fixture(activity, player, server)
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest) = when {
                !fixture.up -> MockResponse().setResponseCode(503)
                request.path == "/System/Info/Public" -> MockResponse().setBody("{}")
                else -> MockResponse().setResponseCode(500)
            }
        }
        server.start()
        Session.login(server.url("/").toString(), "synthetic-token", "user", "Demo")
        fixture.set("prefs", PlayerPrefs(activity))
        fixture.set("player", player.exo())
        fixture.set("renderers", MarqueeRenderersFactory(activity))
        fixture.call("buildSurface"); fixture.call("buildOverlays")
        val root = fixture.get<FrameLayout>("root")
        (root.parent as? ViewGroup)?.removeView(root)
        val host = Robolectric.buildActivity(ComponentActivity::class.java).setup()
        host.get().setContentView(root); host.visible()
        root.dispatchWindowFocusChanged(true)
        fixture.set("ttffMs", 500L)
        fixture.set("playIntent", playing)
        fixture.set("resolved", Resolved(MediaItem.fromUri(server.url("/Videos/item/stream").toString()), "item", "session", "source",
            JsonObject(emptyMap()), DeviceProfile.Mode.Direct, "DirectPlay", false, emptyList(), null, -1, 0))
        try { fixture.test() } finally {
            activity.lifecycleScope.cancel()
            host.pause().stop().destroy()
            PlaybackCapabilities.override = null
            Session.logout(); Session.setServer("")
            ServerStatus.reset()
            server.shutdown()
        }
    }

    @Test fun connectionLossWaitsForTheServerAndResumesTheSameStream() = withPlayer(playing = false) {
        up = false
        error(PlaybackException.ERROR_CODE_IO_NETWORK_CONNECTION_FAILED)
        until("the outage") { get<Boolean>("outage") }
        assertEquals("Reconnecting…", get<TextView>("banner").text.toString())
        assertEquals(View.VISIBLE, get<TextView>("banner").visibility)
        assertEquals(42_000L, get<StartPoint>("pendingStart").positionMs)
        assertFalse("prepare" in player.calls)
        up = true
        until("the same stream to be prepared") { "prepare" in player.calls }
        // No new media item or position, no quality change, and a paused title stays paused.
        assertEquals(DeviceProfile.Mode.Direct, mode)
        assertTrue(player.calls.all { it == "stop" || it == "prepare" })
        assertFalse(get<Boolean>("playIntent"))
        assertFalse("an outage does not use up the repeat", get<Boolean>("retriedSameLevel"))
        assertFalse(get<Boolean>("recovering"))
    }

    @Test fun pauseCountsBeforeThePlayerHasAnythingToPause() = withPlayer {
        // Playback is wanted but still loading, so the player itself is paused and reports no change.
        player.playing = false
        val key = android.view.KeyEvent(android.view.KeyEvent.ACTION_DOWN, android.view.KeyEvent.KEYCODE_MEDIA_PAUSE)
        PlayerActivity::class.java.getDeclaredMethod("handleKey", android.view.KeyEvent::class.java).apply { isAccessible = true }.invoke(activity, key)
        assertFalse(get<Boolean>("playIntent"))
    }

    @Test fun brokenStreamOnAHealthyServerRepeatsOnceThenStepsDown() = withPlayer {
        error(PlaybackException.ERROR_CODE_IO_NETWORK_CONNECTION_FAILED)
        until("the repeat") { "prepare" in player.calls }
        assertEquals(DeviceProfile.Mode.Direct, mode)
        assertTrue(get("retriedSameLevel"))
        error(PlaybackException.ERROR_CODE_IO_NETWORK_CONNECTION_FAILED)
        until("the step down") { mode == DeviceProfile.Mode.Remux }
    }

    @Test fun decoderErrorStepsDownWithoutAskingTheServer() = withPlayer {
        error(PlaybackException.ERROR_CODE_DECODING_FAILED)
        assertEquals(DeviceProfile.Mode.Remux, mode)
        assertEquals(0, server.requestCount)
    }

    private fun Fixture.stall() {
        player.state = Player.STATE_BUFFERING
        ShadowLooper.idleMainLooper(20, TimeUnit.SECONDS)
        set("stallStart", 1L)
        call("checkStall")
    }

    @Test fun stallWithAReachableServerStillStepsDown() = withPlayer {
        stall()
        until("the step down") { mode == DeviceProfile.Mode.Remux }
        assertFalse(get("outage"))
    }

    @Test fun stallWithAnUnreachableServerKeepsTheQuality() = withPlayer {
        up = false
        stall()
        until("the outage") { get<Boolean>("outage") }
        assertEquals(DeviceProfile.Mode.Direct, mode)
    }

    @Test fun backStopsReconnectingAtOnce() = withPlayer {
        up = false
        error(PlaybackException.ERROR_CODE_IO_NETWORK_CONNECTION_FAILED)
        until("the outage") { get<Boolean>("outage") }
        activity.dispatchKeyEvent(KeyEvent(KeyEvent.ACTION_DOWN, KeyEvent.KEYCODE_BACK))
        assertTrue(activity.isFinishing)
        up = true
        ShadowLooper.idleMainLooper(20, TimeUnit.SECONDS)
        assertFalse("prepare" in player.calls)
    }

    @Test fun failureSheetFocusesRetryWhichRestartsTheOriginalModeAtTheSamePosition() = withPlayer {
        set("item", Json.parseToJsonElement("""{"Id":"item","Type":"Movie","MediaSources":[{"Id":"source","Container":"mp4","MediaStreams":[]}]}""").jsonObject)
        set("loadingItemId", "item")
        set("mode", DeviceProfile.Mode.H264)
        set("transcodeBitrate", 6_000_000)
        PlayerActivity::class.java.getDeclaredMethod("fail", String::class.java).apply { isAccessible = true }.invoke(activity, "Synthetic failure")
        val row = get<LinearLayout>("sheetList").getChildAt(2) as LinearLayout
        val retry = row.getChildAt(0) as TextView
        assertEquals("Retry", retry.text.toString())
        assertEquals("Back", (row.getChildAt(1) as TextView).text.toString())
        assertTrue(retry.isFocused)
        retry.performClick()
        assertEquals(DeviceProfile.Mode.Direct, mode)
        val request = requireNotNull(server.takeRequest(8, TimeUnit.SECONDS))
        assertTrue(request.path!!.startsWith("/Items/item/PlaybackInfo"))
        val body = Json.parseToJsonElement(request.body.readUtf8()).jsonObject
        assertEquals(420_000_000L, body.long("StartTimeTicks"))
        assertTrue(body.bool("EnableDirectPlay"))
        assertEquals(View.GONE, get<View>("sheet").visibility)
    }
}

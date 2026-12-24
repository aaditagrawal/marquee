package com.mav.marquee.player

import android.app.Application
import com.mav.marquee.data.ServerStatus
import com.mav.marquee.data.Session
import java.time.Duration
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import okhttp3.mockwebserver.Dispatcher
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.RecordedRequest
import okio.Buffer
import org.junit.After
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowSystemClock

/** Prewarm against a local server with synthetic direct-play items. No codec or player is involved. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [30], application = Application::class)
class PlaybackPrewarmTest {
    private val server = MockWebServer()
    private val requests = CopyOnWriteArrayList<String>()
    private val app get() = RuntimeEnvironment.getApplication()
    @Volatile private var slowExtrasMs = 0L

    @Before fun setup() {
        PlaybackCapabilities.override = ReferenceDevices.BRAVIA_VU1
        Session::class.java.getDeclaredField("prefs").apply { isAccessible = true }.set(null, null)
        Session.init(app)
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                val path = request.path.orEmpty()
                val range = request.getHeader("Range")
                requests += "${request.method} ${path.substringBefore('?')} ${range.orEmpty()}".trim()
                return when {
                    path.contains("/PlaybackInfo") -> MockResponse().setBody("""{"PlaySessionId":"play","MediaSources":[$SOURCE]}""")
                    path.startsWith("/Users/user/Items/") -> MockResponse().setBody(
                        """{"Id":"${path.substringAfterLast("/Items/").substringBefore('?')}","Type":"Episode","MediaType":"Video","BackdropImageTags":["tag"],"MediaSources":[$SOURCE]}""")
                    path.contains("/stream") && range != null -> {
                        val (from, to) = range.removePrefix("bytes=").split('-').map(String::toLong)
                        MockResponse().setResponseCode(206).setBody(Buffer().write(ByteArray((to - from + 1).toInt())))
                            .setHeadersDelay(slowExtrasMs, TimeUnit.MILLISECONDS)
                    }
                    path.contains("/stream") -> MockResponse().setHeadersDelay(slowExtrasMs, TimeUnit.MILLISECONDS)
                    path.contains("/Images/") -> MockResponse().setResponseCode(404).setHeadersDelay(slowExtrasMs, TimeUnit.MILLISECONDS)
                    else -> MockResponse().setResponseCode(404)
                }
            }
        }
        server.start()
        Session.login(server.url("/").toString(), "synthetic-token", "user", "Demo")
    }

    @After fun cleanup() {
        PlaybackPrewarm.playbackEnded()
        PlaybackCapabilities.override = null
        Session.logout(); Session.setServer("")
        ServerStatus.reset()
        server.shutdown()
    }

    private fun take(id: String, source: String? = null) = runBlocking {
        withTimeout(8_000) { PlaybackPrewarm.take(app, id, 0, source, null, null) }
    }
    private fun seen(part: String) = requests.count { it.contains(part) }
    private fun awaitRequest(part: String) {
        val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(8)
        while (seen(part) == 0) { assertTrue("no request for $part in $requests", System.nanoTime() < deadline); Thread.sleep(5) }
    }
    /** The head read starts only after the stream details are complete. */
    private fun awaitReady() { awaitRequest("bytes=0-") }

    @Test fun nextEpisodeIsAdoptedWithItsDetailsAndSmallHeadButNoEncoder() {
        PlaybackPrewarm.prewarmNext(app, "next")
        awaitRequest("bytes=0-1048575")
        PlaybackPrewarm.playbackStarting()
        val warm = take("next")
        assertEquals("next", warm?.item?.str("Id"))
        assertEquals("DirectPlay", warm?.resolved?.playMethod)
        assertEquals(1, seen("/PlaybackInfo"))
        assertEquals("one head read, no tail", 1, seen("bytes="))
        assertEquals(0, seen("/Images/"))
        assertEquals(0, seen("stream.mkv"))
    }

    @Test fun choicesOfTheFirstEpisodeWouldMissTheNextOne() {
        PlaybackPrewarm.prewarmNext(app, "next")
        awaitReady()
        assertNull(take("next", source = "first-episode-source"))
    }

    @Test fun quickPlayDoesNotWaitForHeadIndexOrArtwork() {
        slowExtrasMs = 2_500
        PlaybackPrewarm.prewarm(app, "movie")
        val began = System.nanoTime()
        val warm = take("movie")
        val waitedMs = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - began)
        assertNotNull(warm)
        assertNull("artwork attaches later or not at all", warm?.backdrop)
        assertTrue("waited $waitedMs ms", waitedMs < 4_000)
        slowExtrasMs = 0
    }

    @Test fun directEntrySurvivesMinutesButNotForever() {
        PlaybackPrewarm.prewarm(app, "movie")
        awaitReady()
        ShadowSystemClock.advanceBy(Duration.ofMinutes(4))
        assertNotNull(take("movie"))

        requests.clear()
        PlaybackPrewarm.prewarm(app, "movie")
        awaitReady()
        ShadowSystemClock.advanceBy(Duration.ofMinutes(6))
        assertNull(take("movie"))
    }

    @Test fun focusedDirectEntryStaysValidUntilPlay() {
        PlaybackPrewarm.focus(app, "movie", focused = true)
        awaitReady()
        ShadowSystemClock.advanceBy(Duration.ofMinutes(20))
        PlaybackPrewarm.playbackStarting()
        assertNotNull(take("movie"))
        assertEquals(1, seen("/PlaybackInfo"))
    }

    private companion object {
        const val SOURCE = """{"Id":"src","Container":"mp4","Size":8388608,"RunTimeTicks":36000000000,"SupportsDirectPlay":true,"MediaStreams":[""" +
            """{"Index":0,"Type":"Video","Codec":"h264","Profile":"High","Level":41,"BitDepth":8,"Width":1920,"Height":1080},""" +
            """{"Index":1,"Type":"Audio","Codec":"aac","Channels":2,"IsDefault":true}]}"""
    }
}

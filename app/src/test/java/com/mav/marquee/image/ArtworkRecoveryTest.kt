package com.mav.marquee.image

import android.widget.FrameLayout
import androidx.activity.ComponentActivity
import androidx.compose.foundation.layout.size
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.unit.dp
import androidx.compose.ui.viewinterop.AndroidView
import com.mav.marquee.data.Item
import com.mav.marquee.data.ServerStatus
import com.mav.marquee.offline.OfflineApplication
import com.mav.marquee.offline.OfflineFixtures
import com.mav.marquee.offline.OfflineServer
import com.mav.marquee.ui.components.CardCaptionLayouts
import com.mav.marquee.ui.components.NativeCardView
import com.mav.marquee.ui.components.posterUrl
import com.mav.marquee.ui.theme.MarqueeDims
import okhttp3.HttpUrl.Companion.toHttpUrl
import org.junit.*
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

/** A failed image tries again once per server recovery; a loaded one never does. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [30], qualifiers = "sw540dp-w960dp-h540dp-land-television-xhdpi-notouch", application = OfflineApplication::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class ArtworkRecoveryTest {
    @get:Rule val compose = createAndroidComposeRule<ComponentActivity>()
    private lateinit var server: OfflineServer
    private lateinit var item: Item
    private lateinit var url: String
    private val failedTile = SemanticsMatcher.expectValue(SemanticsProperties.StateDescription, "Artwork unavailable")

    @Before fun setup() {
        ServerStatus.reset()
        server = OfflineServer(compose.activity)
        server.start()
        item = OfflineFixtures.catalog.first { posterUrl(it) != null }
        url = posterUrl(item)!!
    }
    @After fun cleanup() { server.close(); ServerStatus.reset() }

    private fun requests(): Int { val path = url.toHttpUrl().encodedPath; return server.requests.count { it == path } }
    private fun recover() { ServerStatus.unreachable(); ServerStatus.reachable() }
    private fun showsFailure() = compose.onAllNodes(failedTile, useUnmergedTree = true).fetchSemanticsNodes().isNotEmpty()
    /** Runs the main looper between checks; waitUntil alone only advances the Compose clock. */
    private fun waitFor(condition: () -> Boolean) = compose.waitUntil(10_000) { compose.waitForIdle(); condition() }
    /** Long enough for a local request that should not happen to show up. */
    private fun settle() { repeat(10) { Thread.sleep(30); compose.waitForIdle() } }

    @Test fun failedImageRetriesOncePerRecoveryAndALoadedImageNever() {
        server.failImages = true
        compose.setContent { RemoteImage(url, Modifier.size(160.dp, 240.dp)) }
        waitFor { showsFailure() }
        settle()
        Assert.assertEquals("A failed image must not poll", 1, requests())

        recover()
        waitFor { requests() == 2 }
        settle()
        Assert.assertEquals("One recovery is one attempt", 2, requests())
        Assert.assertTrue(showsFailure())

        server.failImages = false
        recover()
        waitFor { !showsFailure() }
        Assert.assertEquals(3, requests())
        Assert.assertNotNull(MarqueeImages.cached(url))

        recover()
        settle()
        Assert.assertEquals("A loaded image must not reload", 3, requests())
    }

    @Test fun nativeCardRetriesOnlyWhileAttachedAndNeverAfterRecycling() {
        lateinit var holder: FrameLayout
        lateinit var card: NativeCardView
        server.failImages = true
        compose.setContent { AndroidView({ FrameLayout(it).also { view -> holder = view } }, Modifier.size(200.dp, 280.dp)) }
        compose.runOnIdle {
            card = NativeCardView(compose.activity) {}
            holder.addView(card)
            card.bind(item, false, MarqueeDims.PosterWidth, 480f, CardCaptionLayouts.caption(item, MarqueeDims.PosterWidth.value), null)
        }
        waitFor { card.artworkFailed }
        recover()
        waitFor { requests() == 2 }
        settle()
        Assert.assertEquals("One recovery is one attempt", 2, requests())

        compose.runOnIdle { holder.removeView(card) }
        recover()
        settle()
        Assert.assertEquals("A detached card must not collect", 2, requests())

        server.failImages = false
        compose.runOnIdle { holder.addView(card) }
        waitFor { !card.artworkFailed }
        Assert.assertEquals("The missed recovery is used on return", 3, requests())
        recover()
        settle()
        Assert.assertEquals("A loaded card must not reload", 3, requests())

        compose.runOnIdle { card.clear() }
        recover()
        settle()
        Assert.assertEquals("A recycled card must not collect", 3, requests())
        compose.runOnIdle { card.release() }
    }

    @Test fun anOutageSeenOnlyByArtworkIsReported() {
        server.close()
        Assert.assertNull(kotlinx.coroutines.runBlocking { MarqueeImages.load(url) })
        Assert.assertTrue(ServerStatus.isDown)
    }

    @Test fun recycledFailedCardStopsRetrying() {
        lateinit var holder: FrameLayout
        lateinit var card: NativeCardView
        server.failImages = true
        compose.setContent { AndroidView({ FrameLayout(it).also { view -> holder = view } }, Modifier.size(200.dp, 280.dp)) }
        compose.runOnIdle {
            card = NativeCardView(compose.activity) {}
            holder.addView(card)
            card.bind(item, false, MarqueeDims.PosterWidth, 480f, CardCaptionLayouts.caption(item, MarqueeDims.PosterWidth.value), null)
        }
        waitFor { card.artworkFailed }
        compose.runOnIdle { card.clear() }
        recover()
        settle()
        Assert.assertEquals(1, requests())
        compose.runOnIdle { card.release() }
    }
}

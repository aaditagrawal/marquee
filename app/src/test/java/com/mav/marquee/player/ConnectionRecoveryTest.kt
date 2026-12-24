package com.mav.marquee.player

import android.app.Application
import android.net.Uri
import androidx.media3.common.C
import androidx.media3.common.PlaybackException
import androidx.media3.datasource.DataSpec
import androidx.media3.datasource.HttpDataSource
import androidx.media3.exoplayer.ExoPlaybackException
import java.io.IOException
import java.net.ConnectException
import java.net.SocketException
import java.net.SocketTimeoutException
import java.net.UnknownHostException
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [30], application = Application::class)
class ConnectionRecoveryTest {
    private val spec = DataSpec(Uri.parse("http://server/stream"))
    private fun source(cause: IOException, code: Int) = ExoPlaybackException.createForSource(cause, code)
    private fun status(code: Int) = source(
        HttpDataSource.InvalidResponseCodeException(code, null, null, emptyMap(), spec, ByteArray(0)),
        PlaybackException.ERROR_CODE_IO_BAD_HTTP_STATUS)

    @Test fun onlyLostConnectionsCountAsConnectionFailures() {
        assertEquals(PlaybackFailure.Connection, ConnectionRecovery.classify(
            source(ConnectException("refused"), PlaybackException.ERROR_CODE_IO_NETWORK_CONNECTION_FAILED)))
        assertEquals(PlaybackFailure.Connection, ConnectionRecovery.classify(
            source(SocketTimeoutException("timeout"), PlaybackException.ERROR_CODE_IO_NETWORK_CONNECTION_TIMEOUT)))
        // The adopted speculative remux wraps its socket failure in plain IOExceptions.
        assertEquals(PlaybackFailure.Connection, ConnectionRecovery.classify(source(
            IOException("requires recovery", IOException("unavailable", SocketException("reset"))),
            PlaybackException.ERROR_CODE_IO_UNSPECIFIED)))
        assertEquals(PlaybackFailure.Other, ConnectionRecovery.classify(
            source(IOException("bad data"), PlaybackException.ERROR_CODE_IO_UNSPECIFIED)))
    }

    @Test fun decoderAndHttpErrorsStillStepDownAtOnce() {
        assertEquals(PlaybackFailure.Decoder, ConnectionRecovery.classify(
            PlaybackException("decoder", null, PlaybackException.ERROR_CODE_DECODING_FAILED)))
        assertEquals(PlaybackFailure.Decoder, ConnectionRecovery.classify(ExoPlaybackException.createForRenderer(
            IllegalStateException("late audio"), "video", 0, null, C.FORMAT_HANDLED, false, PlaybackException.ERROR_CODE_TIMEOUT)))
        assertEquals(PlaybackFailure.ServerError, ConnectionRecovery.classify(status(500)))
        assertEquals(PlaybackFailure.Other, ConnectionRecovery.classify(status(404)))
        assertEquals(PlaybackFailure.ServerError, ConnectionRecovery.classify(source(
            IOException("unavailable", JfHttpException(503, "HTTP 503")), PlaybackException.ERROR_CODE_IO_UNSPECIFIED)))
    }

    @Test fun negotiationFailuresAreConnectionLossOnlyWithoutAnHttpAnswer() {
        assertTrue(ConnectionRecovery.isConnectionFailure(ConnectException("refused")))
        assertFalse(ConnectionRecovery.isConnectionFailure(JfHttpException(500, "HTTP 500")))
        assertFalse(ConnectionRecovery.isConnectionFailure(IllegalStateException("Server refused playback")))
        assertTrue(ConnectionRecovery.isUnreachable(IOException(UnknownHostException("server"))))
        assertTrue(ConnectionRecovery.isUnreachable(SocketTimeoutException("failed to connect to server")))
        assertFalse(ConnectionRecovery.isUnreachable(SocketTimeoutException("timeout")))
        assertFalse(ConnectionRecovery.isUnreachable(JfHttpException(500, "HTTP 500")))
    }

    @Test fun stallStepsDownOnlyWhileTheServerAnswers() {
        val step = ConnectionRecovery::step
        assertEquals(ConnectionRecovery.Step.Reconnect, step(false, true, false))
        assertEquals(ConnectionRecovery.Step.StepDown, step(true, true, false))
        // An outage never uses up the one repeat at the same level, and never steps down.
        assertEquals(ConnectionRecovery.Step.Reconnect, step(false, false, true))
        assertEquals(ConnectionRecovery.Step.RetrySameLevel, step(true, false, false))
        assertEquals(ConnectionRecovery.Step.StepDown, step(true, false, true))
    }

    @Test fun probesBackOffAndGiveUpAfterAboutTwoMinutes() = runBlocking {
        var now = 5_000L
        val waits = mutableListOf<Long>()
        assertFalse(ConnectionRecovery.awaitServer({ now }, { now += 100; false }, { waits += it; now += it }))
        assertEquals(listOf(1_000L, 2_000L, 5_000L, 10_000L, 10_000L), waits.take(5))
        assertTrue("gave up after ${now - 5_000} ms", now - 5_000 in 115_000L..135_000L)

        waits.clear()
        var probes = 0
        assertTrue(ConnectionRecovery.awaitServer({ now }, { ++probes == 3 }, { waits += it; now += it }))
        assertEquals(listOf(1_000L, 2_000L, 5_000L), waits)
    }

    @Test fun sameLevelRetryReturnsAfterThirtySecondsOfUninterruptedPlayback() {
        val steady = SteadyPlayback()
        var position = 100_000L
        fun play(from: Long, to: Long): Boolean {
            var ready = false
            for (now in from..to step 500) { position += 500; ready = steady.tick(now, true, position) }
            return ready
        }
        assertFalse(play(0, 29_500))
        assertFalse("a rebuffer starts the count again", steady.tick(30_000, false, position))
        assertFalse(play(30_500, 60_000))
        assertTrue(play(60_500, 61_000))
        assertFalse("a frozen position is not playback", steady.tick(61_500, true, position))
    }
}

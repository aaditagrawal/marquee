package com.mav.marquee.player

import androidx.media3.common.PlaybackException
import androidx.media3.common.util.UnstableApi
import androidx.media3.datasource.HttpDataSource
import androidx.media3.exoplayer.ExoPlaybackException
import androidx.media3.exoplayer.mediacodec.MediaCodecRenderer
import java.io.EOFException
import java.io.IOException
import java.net.ConnectException
import java.net.NoRouteToHostException
import java.net.ProtocolException
import java.net.SocketException
import java.net.SocketTimeoutException
import java.net.UnknownHostException
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.delay

/** Where a stream (re)starts: source position and the track choices to negotiate with. */
internal data class StartPoint(val positionMs: Long, val audio: Int?, val subtitle: Int?)

internal enum class PlaybackFailure { Connection, Decoder, ServerError, Other }

/**
 * Decides between waiting for the server and changing the stream. A lost connection says nothing
 * about the stream, so it never costs quality; decoder and HTTP errors still step down at once.
 */
@UnstableApi
internal object ConnectionRecovery {
    enum class Step { Reconnect, RetrySameLevel, StepDown }

    const val GIVE_UP_MS = 120_000L
    private const val STEADY_DELAY_MS = 10_000L
    private val firstDelaysMs = longArrayOf(1_000, 2_000, 5_000)

    fun delayMs(attempt: Int): Long = firstDelaysMs.getOrElse(attempt) { STEADY_DELAY_MS }

    fun classify(error: PlaybackException): PlaybackFailure {
        val chain = causes(error)
        val status = chain.firstNotNullOfOrNull {
            when (it) {
                is HttpDataSource.InvalidResponseCodeException -> it.responseCode
                is JfHttpException -> it.code
                else -> null
            }
        }
        val code = error.errorCode
        return when {
            status != null -> if (status >= 500) PlaybackFailure.ServerError else PlaybackFailure.Other
            code == PlaybackException.ERROR_CODE_IO_NETWORK_CONNECTION_FAILED ||
                code == PlaybackException.ERROR_CODE_IO_NETWORK_CONNECTION_TIMEOUT -> PlaybackFailure.Connection
            code in PlaybackException.ERROR_CODE_DECODER_INIT_FAILED..PlaybackException.ERROR_CODE_DECODING_RESOURCES_RECLAIMED ||
                (error as? ExoPlaybackException)?.type == ExoPlaybackException.TYPE_RENDERER ||
                chain.any { it is MediaCodecRenderer.DecoderInitializationException } -> PlaybackFailure.Decoder
            // The adopted speculative stream reports plain IOExceptions; only its cause names the socket failure.
            code == PlaybackException.ERROR_CODE_IO_UNSPECIFIED && chain.any(::isSocketFailure) -> PlaybackFailure.Connection
            else -> PlaybackFailure.Other
        }
    }

    /** A failed stream negotiation that never got an HTTP answer. */
    fun isConnectionFailure(error: Throwable): Boolean = error is TimeoutCancellationException ||
        error is IOException && causes(error).none { it is JfHttpException }

    /** Unambiguous: no connection could be opened. A slow answer does not count. */
    fun isUnreachable(error: Throwable): Boolean = causes(error).any {
        it is ConnectException || it is NoRouteToHostException || it is UnknownHostException ||
            it is SocketTimeoutException && it.message.orEmpty().contains("connect", ignoreCase = true)
    }

    /** [retriedSameLevel] limits a stream that keeps breaking on a healthy server to one repeat. */
    fun step(reachable: Boolean, stall: Boolean, retriedSameLevel: Boolean): Step = when {
        !reachable -> Step.Reconnect
        stall || retriedSameLevel -> Step.StepDown
        else -> Step.RetrySameLevel
    }

    /** True once the server answers, false after about two minutes without an answer. */
    suspend fun awaitServer(
        now: () -> Long,
        probe: suspend () -> Boolean,
        wait: suspend (Long) -> Unit = { delay(it) },
    ): Boolean {
        val began = now()
        var attempt = 0
        while (now() - began < GIVE_UP_MS) {
            wait(delayMs(attempt++))
            if (probe()) return true
        }
        return false
    }

    private fun causes(error: Throwable): List<Throwable> = generateSequence(error) { it.cause }.take(8).toList()

    private fun isSocketFailure(error: Throwable): Boolean = error is SocketException ||
        error is SocketTimeoutException || error is UnknownHostException || error is ProtocolException || error is EOFException
}

/** Reports when playback has advanced without a pause or rebuffer for [requiredMs]. */
internal class SteadyPlayback(private val requiredMs: Long = 30_000L) {
    private var since = -1L
    private var lastPositionMs = -1L

    fun tick(now: Long, playing: Boolean, positionMs: Long): Boolean {
        val advancing = playing && positionMs > lastPositionMs
        lastPositionMs = positionMs
        if (!advancing) { since = -1; return false }
        if (since < 0) since = now
        return now - since >= requiredMs
    }
}

package com.mav.marquee.image

import androidx.lifecycle.Lifecycle
import androidx.lifecycle.withStarted
import com.mav.marquee.data.ServerStatus
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.first

/**
 * Runs [attempt] now and, while it keeps failing (null or an exception), once more each time the server
 * recovers. Nothing polls: a failed caller only waits for the next [ServerStatus.recovered] value, and a
 * stopped screen waits until it is visible again. The recovery count is read before each attempt, so a
 * recovery that arrives while a request is still failing is not missed.
 */
internal suspend fun <T : Any> retryOnRecovery(lifecycle: Lifecycle, onFailed: () -> Unit = {}, attempt: suspend () -> T?): T {
    while (true) {
        val seen = ServerStatus.recovered.value
        val result = try { attempt() }
            catch (e: CancellationException) { throw e }
            catch (_: Exception) { null }
        if (result != null) return result
        onFailed()
        ServerStatus.recovered.first { it != seen }
        lifecycle.withStarted { }
    }
}

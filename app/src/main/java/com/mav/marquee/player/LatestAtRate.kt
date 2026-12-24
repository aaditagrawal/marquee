package com.mav.marquee.player

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

/**
 * Handles the newest submitted value at most once per [intervalMs]. A steady stream of submissions
 * (a held seek key) skips values but never postpones the work. Single-threaded: use from Main.
 */
internal class LatestAtRate<T : Any>(
    private val scope: CoroutineScope,
    private val intervalMs: Long,
    private val handle: suspend (T) -> Unit,
) {
    private var latest: T? = null
    private var job: Job? = null

    fun submit(value: T) {
        latest = value
        if (job?.isActive == true) return
        job = scope.launch {
            while (true) {
                val next = latest ?: break
                latest = null
                handle(next)
                delay(intervalMs)
            }
        }
    }

    fun cancel() {
        latest = null
        job?.cancel()
        job = null
    }
}

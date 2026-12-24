package com.mav.marquee.ui.home

import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.withTimeoutOrNull

/**
 * Tries again while the server is away: after about 2, 5 and 15 s, then every 30 s, and at once when the
 * network comes back. Lives as long as [keepTrying]'s caller, which cancels it when the app is not in front.
 */
internal class RecoveryLoop(
    private val delaysMs: List<Long> = listOf(2_000, 5_000, 15_000, 30_000),
    /** How often to look whether something failed. Only reads two flags. */
    private val idleMs: Long = 1_000,
    private val needed: () -> Boolean,
) {
    private val network = Channel<Unit>(Channel.CONFLATED)

    /** Any thread. Kept until the running attempt is over, which may have started without a network. */
    fun networkAvailable() { network.trySend(Unit) }

    suspend fun keepTrying(attempt: suspend () -> Unit) {
        var failures = 0
        while (true) {
            if (!needed()) {
                failures = 0
                // A network that arrives while all is well needs no attempt, so its signal is dropped here.
                withTimeoutOrNull(idleMs) { network.receive() }
                continue
            }
            val back = withTimeoutOrNull(delaysMs[minOf(failures, delaysMs.lastIndex)]) { network.receive() } != null
            if (!needed()) continue
            attempt()
            failures = if (back) 0 else failures + 1
        }
    }
}

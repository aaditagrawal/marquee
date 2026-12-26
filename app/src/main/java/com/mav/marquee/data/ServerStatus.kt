package com.mav.marquee.data

import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

/**
 * Whether the Jellyfin server is answering, shared by every screen.
 *
 * [recovered] increases once each time the server answers after a failure. Screens and images that
 * failed collect it and try again once per increase. Home owns the retry loop that drives it.
 */
object ServerStatus {
    private val _recovered = MutableStateFlow(0)
    val recovered: StateFlow<Int> = _recovered.asStateFlow()
    private var down = false

    val isDown: Boolean @Synchronized get() = down

    /** A request failed because the server could not be reached, not because it refused the request. */
    @Synchronized fun unreachable() { down = true }

    /** Any successful answer from the server. */
    @Synchronized fun reachable() {
        if (!down) return
        down = false
        _recovered.value += 1
    }

    /** Sign-out or server change: forget the old server's state. */
    @Synchronized fun reset() { down = false }
}

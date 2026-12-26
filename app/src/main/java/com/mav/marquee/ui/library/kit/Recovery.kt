package com.mav.marquee.ui.library.kit

import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.repeatOnLifecycle
import com.mav.marquee.data.ServerStatus

/**
 * Automatic tries for secondary content (rows, filter lists) before it waits for the user. One endpoint that
 * always times out marks the server down, the next answer marks it recovered, and that must not become a loop.
 */
internal const val AUTO_RETRIES = 2

/** Which server recovery a page has already acted on. Lives in the page model, so it survives leaving the page. */
internal class RecoveryGate {
    private var seen = ServerStatus.recovered.value

    /** Call as a load begins: only a later recovery is a reason to try again. */
    fun loadStarted() { seen = ServerStatus.recovered.value }

    /** Calls [retry] once per new recovery. [settle] waits for a load that was already running when the server came back. */
    suspend fun collect(settle: suspend () -> Unit, retry: () -> Unit) {
        ServerStatus.recovered.collect { count ->
            if (count != seen) { settle(); seen = count; retry() }
        }
    }
}

/** Runs [block] while the page is on screen; it stops during playback and starts again on return. */
@Composable
internal fun WhileVisible(key: Any, block: suspend () -> Unit) {
    val lifecycle = LocalLifecycleOwner.current.lifecycle
    LaunchedEffect(key, lifecycle) { lifecycle.repeatOnLifecycle(Lifecycle.State.STARTED) { block() } }
}

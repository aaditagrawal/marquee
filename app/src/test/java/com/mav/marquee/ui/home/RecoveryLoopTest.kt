package com.mav.marquee.ui.home

import com.mav.marquee.data.HomeRow
import com.mav.marquee.data.Item
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assert.*
import org.junit.Test

class RecoveryLoopTest {
    @Test fun triesUntilNothingIsNeededAndStopsWhenCancelled() = runBlocking {
        var attempts = 0
        var needed = true
        val loop = RecoveryLoop(delaysMs = listOf(5, 10), idleMs = 5) { needed }
        val job = launch { loop.keepTrying { if (++attempts == 4) needed = false } }
        withTimeout(5_000) { while (needed) delay(5) }
        delay(60)
        assertEquals(4, attempts)
        job.cancelAndJoin()
        needed = true
        delay(60)
        assertEquals("a paused app does not retry", 4, attempts)
    }

    @Test fun returningNetworkSkipsTheWait() = runBlocking {
        var attempts = 0
        var needed = true
        val loop = RecoveryLoop(delaysMs = listOf(600_000), idleMs = 5) { needed }
        val job = launch { loop.keepTrying { attempts++; needed = false } }
        delay(50)
        assertEquals(0, attempts)
        loop.networkAvailable()
        withTimeout(5_000) { while (needed) delay(5) }
        assertEquals(1, attempts)
        job.cancelAndJoin()
    }

    @Test fun contextTextIsPreparedNearFocusOnly() {
        val rows = (0 until 16).map { r -> HomeRow("row$r", "Row $r", (0 until 200).map { Item(id = "$r-$it") }) }
        val order = contextWarmOrder(rows, focusedRow = 5) { if (it == "row5") 40 else 0 }.map { it.id }
        assertEquals("5-40", order.first())
        assertTrue(order.containsAll(listOf("5-41", "5-56", "5-32", "6-0", "4-0", "7-8", "3-0")))
        assertTrue("fits the layout cache many times over", order.size <= 80)
        assertTrue(order.none { it.startsWith("8-") || it.startsWith("0-") })
    }
}

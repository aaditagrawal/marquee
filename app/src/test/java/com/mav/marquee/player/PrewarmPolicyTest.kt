package com.mav.marquee.player

import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Test

class PrewarmPolicyTest {
    @Test fun directPlayLastsWhileFocusedOrFiveMinutesAndConversionsStayShort() {
        assertTrue(PrewarmTtl.valid(31_000, direct = true, focused = false))
        assertTrue(PrewarmTtl.valid(300_000, direct = true, focused = false))
        assertFalse(PrewarmTtl.valid(300_001, direct = true, focused = false))
        assertTrue(PrewarmTtl.valid(3_600_000, direct = true, focused = true))
        assertTrue(PrewarmTtl.valid(30_000, direct = false, focused = false))
        assertFalse(PrewarmTtl.valid(30_001, direct = false, focused = true))
        assertEquals(45_000L, SpeculativeSlot.TTL_MS)
    }

    @Test fun launchChoicesApplyOnlyToTheLaunchedItem() {
        val launched = LaunchHints("source", 2, 5)
        assertEquals(launched, LaunchHints.forItem("first", "first", launched))
        assertEquals(LaunchHints.NONE, LaunchHints.forItem("second", "first", launched))
        assertEquals(LaunchHints.NONE, LaunchHints.forItem(null, null, launched))
    }

    @Test fun heldSeekKeepsShowingTheLatestThumbnail() = runBlocking {
        val shown = mutableListOf<Int>()
        val began = System.nanoTime()
        val thumbs = LatestAtRate<Int>(this, 40) { shown += it }
        repeat(40) { thumbs.submit(it); delay(10) }
        val duringHold = shown.size
        delay(200)
        val elapsedMs = (System.nanoTime() - began) / 1_000_000
        assertTrue("previews appear while the key is held", duringHold >= 2)
        assertEquals("the final position is always shown", 39, shown.last())
        assertEquals(shown.sorted(), shown)
        assertTrue("rate limit", shown.size <= elapsedMs / 40 + 2)
    }

    @Test fun cancelledThumbnailNeverAppears() = runBlocking {
        val shown = mutableListOf<Int>()
        val thumbs = LatestAtRate<Int>(this, 10) { delay(50); shown += it }
        thumbs.submit(1)
        delay(5)
        thumbs.cancel()
        delay(100)
        assertTrue(shown.isEmpty())
        thumbs.submit(2)
        delay(200)
        assertEquals(listOf(2), shown)
    }
}

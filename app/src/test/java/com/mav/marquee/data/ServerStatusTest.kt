package com.mav.marquee.data

import org.junit.Assert.*
import org.junit.Test

class ServerStatusTest {
    @Test fun signalsOncePerOutage() {
        ServerStatus.reset()
        val start = ServerStatus.recovered.value
        ServerStatus.reachable()
        assertEquals(start, ServerStatus.recovered.value)
        ServerStatus.unreachable(); ServerStatus.unreachable()
        assertTrue(ServerStatus.isDown)
        ServerStatus.reachable(); ServerStatus.reachable()
        assertFalse(ServerStatus.isDown)
        assertEquals(start + 1, ServerStatus.recovered.value)
        ServerStatus.unreachable(); ServerStatus.reset(); ServerStatus.reachable()
        assertEquals(start + 1, ServerStatus.recovered.value)
    }
}

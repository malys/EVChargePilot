package com.evsuite.chargepilot

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** MG4Link#78's state as MG4Link sends it: a transport only while connected. */
class Mg4LinkSessionTest {

    @Test
    fun `a session up then down is recorded`() {
        Mg4LinkSession.apply(connected = true, transport = "wireless", nowMs = 1L)
        assertTrue(Mg4LinkSession.connected)
        assertEquals("wireless", Mg4LinkSession.transport)

        Mg4LinkSession.apply(connected = false, transport = "wireless", nowMs = 2L)
        assertFalse(Mg4LinkSession.connected)
        assertEquals("", Mg4LinkSession.transport)
        assertEquals(2L, Mg4LinkSession.heardAtMs)
    }

    @Test
    fun `a command waits for the session and runs once it is up`() {
        Mg4LinkSession.apply(connected = false, transport = null, nowMs = 1L)
        var runs = 0
        assertFalse(Mg4LinkSession.whenConnected(10L) { runs++ })
        Mg4LinkSession.runPending(20L)
        assertEquals(0, runs)
        Mg4LinkSession.apply(connected = true, transport = "wireless", nowMs = 30L)
        Mg4LinkSession.runPending(30L)
        Mg4LinkSession.runPending(40L)
        assertEquals(1, runs)
        // Up already: now.
        assertTrue(Mg4LinkSession.whenConnected(50L) { runs++ })
        assertEquals(2, runs)
    }

    @Test
    fun `a command whose session came up too late is dropped`() {
        Mg4LinkSession.apply(connected = false, transport = null, nowMs = 1L)
        var runs = 0
        Mg4LinkSession.whenConnected(10L) { runs++ }
        Mg4LinkSession.apply(connected = true, transport = "usb", nowMs = 2L)
        Mg4LinkSession.runPending(10L + Mg4LinkSession.PENDING_MS + 1)
        assertEquals(0, runs)
    }
}

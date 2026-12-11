package com.evsuite.chargepilot

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** MG4Link#104's guidance as MG4Link sends it: a remaining distance only while a route is followed. */
class Mg4LinkGuidanceTest {

    @Test
    fun `only a route followed after the command counts`() {
        Mg4LinkGuidance.apply(totalDistanceMeters = 12_000, nowMs = 100L)
        assertFalse("guidance before the command", Mg4LinkGuidance.guidedSince(200L))
        // The cluster start and stop carry no route: -1.
        Mg4LinkGuidance.apply(totalDistanceMeters = -1, nowMs = 300L)
        assertFalse(Mg4LinkGuidance.guidedSince(200L))
        Mg4LinkGuidance.apply(totalDistanceMeters = 11_950, nowMs = 400L)
        assertTrue(Mg4LinkGuidance.guidedSince(200L))
    }
}

package com.evsuite.chargepilot

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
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

    @Test
    fun `what the phone says is left holds while it keeps saying it`() {
        Mg4LinkGuidance.apply(totalDistanceMeters = 230_400, nowMs = 1_000_000L, totalTimeSeconds = 8_430L, road = "A61")
        assertEquals(RoadLeft(230.4, 141, "A61"), Mg4LinkGuidance.routeLeft(1_005_000L))
        // One update without a route is not the end of it, half a minute without any is.
        Mg4LinkGuidance.apply(totalDistanceMeters = -1, nowMs = 1_006_000L)
        assertEquals(230.4, Mg4LinkGuidance.routeLeft(1_010_000L)!!.km, 1e-9)
        assertNull(Mg4LinkGuidance.routeLeft(1_031_000L))
        // A distance with no time and no road keeps both unknown.
        Mg4LinkGuidance.apply(totalDistanceMeters = 5_000, nowMs = 1_040_000L, road = "")
        assertEquals(RoadLeft(5.0, null, null), Mg4LinkGuidance.routeLeft(1_040_000L))
    }

    @Test
    fun `the phone's arrival charge counts only on the car's own scale`() {
        fun percent(value: Int, scale: String? = null): Int? {
            Mg4LinkGuidance.apply(5_000, nowMs = 2_000_000L, arrivalBatteryPercent = value, batteryScale = scale)
            return Mg4LinkGuidance.routeLeft(2_000_000L)!!.arrivalPercent
        }
        assertEquals(12, percent(12))
        assertEquals(12, percent(12, "car"))
        assertNull("True SOC", percent(12, "true"))
        assertNull("none", percent(-1))
        assertNull("short by an unknown amount", percent(0))
    }
}

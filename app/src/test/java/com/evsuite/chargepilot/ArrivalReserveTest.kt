package com.evsuite.chargepilot

import com.evsuite.chargepilot.route.OpenChargeMap
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** A low arrival is fine at home and not at a charger, which may be out of order. */
class ArrivalReserveTest {

    private fun at(km: Double) = Found(
        OpenChargeMap.Charger("km $km", 1.0, 44.0, 150.0, emptyList(), null, null, null, null, null), km, 10.0,
    )

    @Test fun `the stop is the last charger that has another one in reach after it`() {
        val chosen = Found.choose(listOf(at(170.0), at(190.0), at(215.0)), stopKm = 200.0, reachKm = 230.0)!!
        assertEquals(190.0, chosen.alongKm, 0.0)
        assertEquals(215.0, chosen.fallback!!.alongKm, 0.0)
    }

    @Test fun `an earlier stop wins when nothing follows the last one`() {
        val chosen = Found.choose(listOf(at(170.0), at(190.0)), stopKm = 200.0, reachKm = 230.0)!!
        assertEquals(170.0, chosen.alongKm, 0.0)
        assertEquals(190.0, chosen.fallback!!.alongKm, 0.0)
    }

    @Test fun `the same area or one out of reach is no fallback`() {
        val chosen = Found.choose(listOf(at(190.0), at(192.0), at(240.0)), stopKm = 191.0, reachKm = 230.0)!!
        assertEquals(190.0, chosen.alongKm, 0.0)
        assertNull(chosen.fallback)
        assertNull(Found.choose(listOf(at(210.0)), stopKm = 200.0, reachKm = 230.0))
    }

    @Test fun `the margin carries the car on to five percent`() {
        // 80 to 15 % over 200 km, so 10 points more are 200 / 65 * 10 km more.
        assertEquals(100.0 + 200.0 * 75.0 / 65.0, Found.reachKm(100.0, 300.0, 80.0, 15.0), 1e-9)
        assertEquals("a reserve already under 5 % adds nothing", 300.0, Found.reachKm(100.0, 300.0, 80.0, 2.0), 1e-9)
    }

    @Test fun `closing in on home reads as home after ten kilometres`() {
        val guess = HomeGuess()
        assertFalse("too early to tell", guess.update(100.0, 75.0))
        assertFalse(guess.update(96.0, 72.0))
        assertTrue(guess.update(91.5, 68.0).not())
        assertTrue(guess.update(88.0, 65.0))
    }

    @Test fun `a service area ahead is not home`() {
        val leaving = HomeGuess()
        for (km in 0..90 step 4) assertFalse(leaving.update(190.0 - km, km * 0.8))
        val onTheWay = HomeGuess()
        for (km in 0..60 step 4) assertFalse(onTheWay.update(80.0 - km, 200.0 - km * 0.8))
        assertFalse("no position, no home", HomeGuess().update(50.0, null))
    }

    @Test fun `the driver's word holds until the guidance goes elsewhere`() {
        val guess = HomeGuess()
        guess.update(50.0, 200.0)
        guess.say(true)
        assertTrue(guess.update(49.0, 199.0))
        assertTrue(guess.update(48.0, null))
        assertTrue(guess.update(47.0, 197.0))
        assertFalse(guess.update(150.0, 197.0))
    }

    @Test fun `the bar warns under the reserve and turns red under empty`() {
        assertEquals(R.color.ev_accent, SplitCompanion.reachColor(6.0, 5.0))
        assertEquals(R.color.ev_warn, SplitCompanion.reachColor(12.0, 15.0))
        assertEquals(R.color.ev_error, SplitCompanion.reachColor(-1.0, 5.0))
    }

    @Test fun `the new reserves follow one the driver already set`() {
        val raised = (VehicleSettings.parse("", "", "", "20", "") as VehicleSettings.Parsed.Ok).values
        assertEquals(5.0, raised.homeReservePercent, 0.0)
        assertEquals(20.0, raised.stopReservePercent, 0.0)
        val old = VehicleSettings.sanitized(
            VehicleSettings.Values(reservePercent = 3.0, homeReservePercent = Double.NaN, stopReservePercent = Double.NaN),
        )
        assertEquals(3.0, old.homeReservePercent, 0.0)
        assertEquals(15.0, old.stopReservePercent, 0.0)
        assertEquals(3.0, old.arrivingAt(home = true).reservePercent, 0.0)
    }

    @Test fun `home travels with the destinations`() {
        val text = """{"format":"evchargepilot-settings","destinations":[
            {"label":"A","longitude":1.0,"latitude":1.0},{"label":"B","longitude":2.0,"latitude":2.0,"home":true}]}"""
        val decoded = SettingsTransfer.decode(text)
        assertEquals("B", decoded.home)
        assertEquals("B", SettingsTransfer.decode(SettingsTransfer.encode(decoded)).home)
    }
}

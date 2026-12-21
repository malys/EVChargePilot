package com.evsuite.chargepilot

import com.evsuite.hardware.telemetry.EcoAdvice
import com.evsuite.hardware.telemetry.EcoLever
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Test

class EcoSpokenKeyTest {

    private fun cruise(from: Double, saving: Double) = EcoAdvice(
        lever = EcoLever.CRUISE_SPEED,
        savingPercent = saving,
        fromSpeedKmh = from,
        toSpeedKmh = from - 10.0,
    )

    @Test
    fun `a mean speed drifting a few km per hour is the same advice`() {
        assertEquals(EcoCoach.spokenKey(cruise(119.0, 9.0)), EcoCoach.spokenKey(cruise(121.0, 10.0)))
    }

    @Test
    fun `a proposed speed ten km per hour away is new advice`() {
        assertNotEquals(EcoCoach.spokenKey(cruise(120.0, 9.0)), EcoCoach.spokenKey(cruise(130.0, 11.0)))
    }

    @Test
    fun `the two levers never share a key`() {
        assertNotEquals(
            EcoCoach.spokenKey(cruise(120.0, 9.0)),
            EcoCoach.spokenKey(EcoAdvice(lever = EcoLever.STEADINESS, harshSharePercent = 15.0)),
        )
    }
}

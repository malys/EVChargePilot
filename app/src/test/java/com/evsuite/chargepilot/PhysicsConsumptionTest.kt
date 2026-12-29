package com.evsuite.chargepilot

import com.evsuite.hardware.telemetry.SocRate
import org.junit.Assert.assertEquals
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test

class PhysicsConsumptionTest {

    @Test
    fun `a 64 kWh MG4 at 110 km_h costs what MG4s are measured at`() {
        val warm = checkNotNull(PhysicsConsumption.kwhPer100Km(Mg4Variant.LONG_RANGE_64, 110.0, 20.0))
        assertTrue("$warm", warm in 17.0..21.0)
        val cold = checkNotNull(PhysicsConsumption.kwhPer100Km(Mg4Variant.LONG_RANGE_64, 110.0, 0.0))
        assertTrue("cold $cold warm $warm", cold > warm + 2.0)
    }

    @Test
    fun `the plan takes the larger of the driver's rate and the physics`() {
        val town = SocRate(0.20, 0.02, SocRate.Source.TRIP_HISTORY, 5)
        // 19 kWh/100 km on 61 kWh is 0.311 %/km: the motorway costs more than the town average.
        val motorway = checkNotNull(PhysicsConsumption.routeRate(town, null, 19.0, 61.0))
        assertEquals(19.0 / 61.0, motorway.percentPerKm, 1e-9)
        assertEquals(SocRate.Source.TRIP_HISTORY, motorway.source)
        // Town physics under the driver's own rate: the driver's rate stands.
        assertSame(town, PhysicsConsumption.routeRate(town, null, 8.0, 61.0))
        // The driver's fit, inside its envelope, wins over both.
        assertEquals(0.25, checkNotNull(PhysicsConsumption.routeRate(town, 25.0, 19.0, 61.0)).percentPerKm, 1e-9)
    }

    @Test
    fun `a headwind and a wet road cost, a tailwind gives back`() {
        fun cost(head: Double, wet: Boolean = false) =
            checkNotNull(PhysicsConsumption.kwhPer100Km(Mg4Variant.LONG_RANGE_64, 110.0, 15.0, head, 0.0, wet))
        assertTrue(cost(-18.0) < cost(0.0) && cost(0.0) < cost(18.0))
        assertTrue(cost(0.0, wet = true) / cost(0.0) in 1.01..1.08)
    }
}

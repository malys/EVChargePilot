package com.evsuite.chargepilot

import com.evsuite.hardware.telemetry.ChargeStopPlan
import com.evsuite.hardware.telemetry.SocRate
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class RoadTimeTest {

    private val rate = SocRate(0.3, 0.01, SocRate.Source.TRIP_HISTORY, 8)

    private fun time(chain: ChargeStopPlan.Chain) =
        RoadTime.of(300.0, chain, 15.0, 80.0, emptyList(), 10.0, Mg4Variant.LONG_RANGE_64, 61.0)

    @Test
    fun `a road without a stop takes what it takes to drive`() {
        val time = checkNotNull(time(ChargeStopPlan.chain(90.0, 200.0, rate)))
        assertEquals(300.0, time.minutes, 0.0)
        assertEquals(0, time.stops)
    }

    @Test
    fun `each stop adds the charge and getting to it`() {
        val chain = ChargeStopPlan.chain(90.0, 400.0, rate, stopReservePercent = 15.0)
        val time = checkNotNull(time(chain))
        assertEquals(chain.stops.size, time.stops)
        // 65 points of 61 kWh, 40 kWh at 100 kW at best: about half an hour, never ten minutes.
        assertTrue("${time.chargeMinutes}", time.chargeMinutes / time.stops in 28.0..50.0)
    }

    @Test
    fun `a plan that stops short has no duration`() {
        assertNull(time(ChargeStopPlan.chain(null, 400.0, rate)))
    }
}

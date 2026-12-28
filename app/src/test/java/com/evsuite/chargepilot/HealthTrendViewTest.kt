package com.evsuite.chargepilot

import com.evsuite.hardware.telemetry.MonthlyHealth
import com.evsuite.hardware.telemetry.SohEnergySource
import java.time.YearMonth
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class HealthTrendViewTest {
    @Test
    fun `one source is drawn and a month without it is a gap`() {
        val points = HealthTrendView.points(
            listOf(
                month("2026-10", 60.0),
                month("2026-11", 50.0, SohEnergySource.OBSERVED_PAIR),
                month("2026-12", 57.0),
            ),
            SohEnergySource.VEHICLE_COUNTERS,
            whenNewKwh = 60.0,
        )

        assertEquals(listOf("2026-10", "2026-11", "2026-12"), points.map { it.month.toString() })
        assertEquals(listOf(100.0, null, 95.0), points.map { it.percent })
        assertEquals(1.0, points.last().band, 1e-9)
    }

    @Test
    fun `only the last months are drawn`() {
        val months = (0L until 40L).map { month(YearMonth.of(2026, 1).plusMonths(it).toString(), 60.0) }
        val points = HealthTrendView.points(months, SohEnergySource.VEHICLE_COUNTERS, 60.0)

        assertEquals(HealthTrendView.MAX_MONTHS, points.size)
        assertEquals(months.last().month, points.last().month)
    }

    @Test
    fun `the axis holds every margin on whole steps`() {
        fun axis(vararg figures: Pair<Double, Double>) = HealthTrendView.axis(
            figures.map { HealthTrendView.Point(YearMonth.of(2026, 1), it.first, it.second) },
        )

        assertEquals(HealthTrendView.Axis(85, 100, 5), axis(97.0 to 1.0, 91.0 to 4.0))
        assertEquals(HealthTrendView.Axis(95, 105, 5), axis(97.0 to 0.5))
        assertEquals(HealthTrendView.Axis(60, 100, 20), axis(80.0 to 20.0))
        assertNull(axis())
    }

    private fun month(
        month: String,
        capacityKwh: Double,
        source: SohEnergySource = SohEnergySource.VEHICLE_COUNTERS,
    ) = MonthlyHealth(YearMonth.parse(month), source, capacityKwh, bandKwh = 0.6, windowCount = 2)
}

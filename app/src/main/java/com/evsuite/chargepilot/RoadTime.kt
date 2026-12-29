package com.evsuite.chargepilot

import com.evsuite.hardware.telemetry.ChargeDuration
import com.evsuite.hardware.telemetry.ChargeDurationResult
import com.evsuite.hardware.telemetry.ChargeEnergy
import com.evsuite.hardware.telemetry.ChargeStopPlan
import kotlin.math.roundToInt

/**
 * How long a road takes with its charging stops (CP-103).
 *
 * Every road is timed the same way, with no charger looked up: a road is not faster because it is
 * the one a charger was searched for.
 *
 * @param chargeMinutes plugged in, and getting on and off the road for it.
 */
internal data class RoadTime(val driveMinutes: Double, val chargeMinutes: Double, val stops: Int) {

    val minutes: Double get() = driveMinutes + chargeMinutes

    companion object {
        /** Leaving the road, plugging in, paying, coming back. Assumed, not measured. */
        const val STOP_OVERHEAD_MINUTES = 6.0

        /** What a motorway charger usually gives this car, until it has been watched on DC. */
        const val ASSUMED_DC_KW = 100.0

        /** Null when the plan does not reach the destination: half a trip has no duration. */
        fun of(
            driveMinutes: Double,
            chain: ChargeStopPlan.Chain,
            arrivalPercent: Double,
            departurePercent: Double,
            pastCharges: List<ChargeEnergy>,
            outsideTempCelsius: Double?,
            variant: Mg4Variant,
            packKwh: Double,
        ): RoadTime? {
            if (chain.arrival == null || !driveMinutes.isFinite()) return null
            val stops = chain.stops.size
            if (stops == 0) return RoadTime(driveMinutes, 0.0, 0)
            val dc = pastCharges.filter { it.plugged && ChargeCurve.isDc(it) }
            val own = ChargeDuration.estimate(dc, arrivalPercent, departurePercent.roundToInt(), outsideTempCelsius)
            val each = (own as? ChargeDurationResult.Ready)?.estimate?.minutes
                ?: variant.minutesAlongCurve(
                    packKwh, arrivalPercent, departurePercent, ChargeCurve.peakDcKw(dc) ?: ASSUMED_DC_KW,
                )
            return RoadTime(driveMinutes, stops * (each + STOP_OVERHEAD_MINUTES), stops)
        }
    }
}

package com.evsuite.chargepilot

import com.evsuite.hardware.telemetry.SocRate
import kotlin.math.hypot
import kotlin.math.max

/**
 * What the road and the air cost an MG4, from physics, for a speed and an outside temperature.
 *
 * F(v) = A + C·v²: rolling A = mass × g × 0.0102, divided under 20 °C by the automobile-propre
 * cold factor max(0.55, 0.72 + 0.0187·(T − 5)); air C = ½ · 1.225 · Cd 0.287 · 2.36 m², +5 %
 * as MG4Link calibrated it on real trips, scaled by air density. Battery to wheels 0.88; climate and
 * electronics by outside temperature, resistance heating (the pessimistic case). Public figures,
 * the method MG4Link documents (Mg4MapsEnergyModel, 2.2.8), written here from that description.
 *
 * Accelerations are not in it, so it is low in town; the plan therefore takes the larger of this
 * and the driver's own rate, never this alone.
 */
internal object PhysicsConsumption {

    private const val G = 9.81
    private const val ROLLING = 0.0102
    private const val AIR_C_20 = 0.445
    private const val DRIVETRAIN = 0.88
    private const val DRIVER_KG = 75

    /** Climate and electronics, W, by outside temperature, resistance heating. */
    private val AUX_W = listOf(-10.0 to 2_500.0, 0.0 to 1_800.0, 10.0 to 900.0, 20.0 to 400.0, 30.0 to 800.0, 35.0 to 1_200.0)

    fun kerbKg(variant: Mg4Variant): Int = when (variant) {
        Mg4Variant.STANDARD_51 -> 1_655
        Mg4Variant.LONG_RANGE_64 -> 1_765
        Mg4Variant.EXTENDED_77 -> 1_823
    }

    internal fun coldFactor(tempC: Double): Double =
        if (tempC >= 20.0) 1.0 else max(0.55, 0.72 + 0.0187 * (tempC - 5.0)).coerceAtMost(1.0)

    private fun airDensity(tempC: Double): Double = 293.15 / (273.15 + tempC.coerceIn(-40.0, 50.0))

    internal fun auxW(tempC: Double): Double {
        val t = tempC.coerceIn(AUX_W.first().first, AUX_W.last().first)
        val i = AUX_W.indexOfLast { it.first <= t }.coerceAtMost(AUX_W.size - 2)
        val (t0, w0) = AUX_W[i]
        val (t1, w1) = AUX_W[i + 1]
        return w0 + (w1 - w0) * (t - t0) / (t1 - t0)
    }

    /** Wind at the car's height for one forecast at 10 m: open country, logarithmic profile. */
    const val WIND_AT_CAR = 0.6

    /** Rolling on a wet road against a dry one. Assumed, not measured on this car. */
    private const val WET_ROLLING = 1.10

    /**
     * Battery kWh per 100 km at a steady [speedKmh]; null below a walking pace.
     *
     * @param headwindKmh wind at the car against its direction, negative from behind.
     * @param crosswindKmh the same across it: the air the car meets is the sum of the two.
     */
    fun kwhPer100Km(
        variant: Mg4Variant,
        speedKmh: Double,
        tempC: Double,
        headwindKmh: Double = 0.0,
        crosswindKmh: Double = 0.0,
        wet: Boolean = false,
    ): Double? {
        if (!speedKmh.isFinite() || speedKmh < 5.0 || !tempC.isFinite()) return null
        val met = (speedKmh + headwindKmh) / 3.6
        val dry = (kerbKg(variant) + DRIVER_KG) * G * ROLLING / coldFactor(tempC)
        val rolling = if (wet) dry * WET_ROLLING else dry
        val air = AIR_C_20 * airDensity(tempC) * hypot(met, crosswindKmh / 3.6) * met
        // N over 100 km is J/100 km; 3.6e6 J per kWh.
        val wheels = (rolling + air).coerceAtLeast(0.0) * 100_000.0 / 3_600_000.0
        val auxKwh = auxW(tempC) / 1000.0 * (100.0 / speedKmh)
        return wheels / DRIVETRAIN + auxKwh
    }

    /** How wrong the physics may be on a given day: wind, rain, a roof box. */
    private const val PHYSICS_RELATIVE_UNCERTAINTY = 0.15

    /**
     * The rate a route is planned with. The driver's speed-and-temperature fit wins inside its
     * envelope ([modelPercentPer100Km]); otherwise the larger of [base] (trips, or the car's range)
     * and the physics: a motorway or a cold day costs more than the town average, never less.
     */
    fun routeRate(base: SocRate?, modelPercentPer100Km: Double?, physicsKwhPer100Km: Double?, packKwh: Double): SocRate? {
        modelPercentPer100Km?.takeIf { it.isFinite() && it > 0.0 }?.let { percent ->
            val perKm = percent / 100.0
            return SocRate(
                perKm,
                max(base?.uncertaintyPercentPerKm ?: 0.0, perKm * MODEL_RELATIVE_UNCERTAINTY),
                SocRate.Source.TRIP_HISTORY,
                base?.sampleCount ?: 0,
            )
        }
        val physics = physicsKwhPer100Km?.takeIf { it.isFinite() && packKwh > 0.0 }?.let { it / packKwh }
            ?: return base
        if (base != null && base.percentPerKm >= physics) return base
        return SocRate(
            physics,
            max(base?.uncertaintyPercentPerKm ?: 0.0, physics * PHYSICS_RELATIVE_UNCERTAINTY),
            base?.source ?: SocRate.Source.VEHICLE_RANGE,
            base?.sampleCount ?: 0,
        )
    }

    private const val MODEL_RELATIVE_UNCERTAINTY = 0.10
}

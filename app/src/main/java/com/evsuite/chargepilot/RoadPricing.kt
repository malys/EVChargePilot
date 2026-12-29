package com.evsuite.chargepilot

import com.evsuite.chargepilot.route.OrsDirections
import com.evsuite.chargepilot.route.RouteGeometry
import com.evsuite.chargepilot.route.RouteWeather
import com.evsuite.hardware.telemetry.BatteryCapacityConfig
import com.evsuite.hardware.telemetry.ChargeStopPlan
import com.evsuite.hardware.telemetry.GradeMeter
import com.evsuite.hardware.telemetry.KnownRoute
import com.evsuite.hardware.telemetry.KnownRoutes
import com.evsuite.hardware.telemetry.RouteForecast
import com.evsuite.hardware.telemetry.RouteGrade
import com.evsuite.hardware.telemetry.RoutePoint
import com.evsuite.hardware.telemetry.SocCurve
import com.evsuite.hardware.telemetry.SocRate
import kotlin.math.atan2
import kotlin.math.cos
import kotlin.math.max
import kotlin.math.roundToInt
import kotlin.math.sin

/**
 * What a planned road costs.
 *
 * @param rate per kilometre over the whole road, the climb not in it.
 * @param grade the climb; null when unknown, and when [drives] carry it already.
 * @param curve where along the road the charge goes, climb included.
 * @param drives past drives of this same road behind the figures, 0 when a model made them.
 */
internal class RoadPrice(
    val rate: SocRate?,
    val grade: RouteGrade.Cost?,
    val curve: SocCurve?,
    val drives: Int = 0,
    val weather: RoadWeather? = null,
)

/**
 * What the forecast makes of a road (CP-103).
 *
 * @param kwhPer100Km the physics' cost of the road in that weather, climb not in it.
 * @param windAndRain that cost over the same road, as cold, in still dry air.
 */
internal data class RoadWeather(
    val minTempC: Double,
    val maxTempC: Double,
    val meanTempC: Double,
    val kwhPer100Km: Double,
    val windAndRain: Double,
)

internal object RoadPricing {

    /** Degrees to the hundredths [RoutePoint] places are kept in. */
    fun e2(degrees: Double): Int = (degrees * 100.0).roundToInt()

    /**
     * @param rate what the model makes of this road, flat.
     * @param tempC today's, for the known drives; the shape of the curve needs it only roughly.
     */
    fun price(
        route: OrsDirections.Route,
        rate: SocRate?,
        tempC: Double?,
        variant: Mg4Variant,
        pack: BatteryCapacityConfig,
        known: List<KnownRoute>,
        thermalPercentPer100KmPerDegree: Double,
        weather: RouteWeather? = null,
        departMs: Long = 0L,
    ): RoadPrice {
        val grade = RouteGrade.of(route.ascentMetres, route.descentMetres, pack)
        val shape = shape(route, tempC ?: MILD_CELSIUS, variant, weather, departMs)
            ?: return RoadPrice(rate, grade, null)
        val past = KnownRoutes.likeToday(KnownRoutes.sameRoad(known, shape.points), tempC)
            .map { it.curve(tempC, thermalPercentPer100KmPerDegree) }
        val km = shape.points.map { it.km }
        RouteForecast.arrival(FULL, route.distanceKm, past, measured = true, 0.0, 0.0)?.let { arrival ->
            // Past drives met their own wind, unknown and on average none: today's is added when it
            // costs, and never counted on when it helps.
            val spent = (FULL - arrival.percent) * max(1.0, shape.weather?.windAndRain ?: 1.0)
            val curve = SocCurve(km, km.map { at -> past.map { it.at(at / route.distanceKm * it.totalKm) }.average() })
            return RoadPrice(
                SocRate(
                    spent / route.distanceKm, arrival.bandPercent / route.distanceKm,
                    SocRate.Source.TRIP_HISTORY, past.size,
                ),
                grade = null,
                curve = curve.scaledTo(spent),
                drives = past.size,
                weather = shape.weather,
            )
        }
        if (rate == null) return RoadPrice(null, grade, null)
        val flat = rate.percentPerKm * route.distanceKm / shape.flatKwh.last()
        val curve = SocCurve(km, km.indices.map { shape.flatKwh[it] * flat + shape.gradeKwh[it] / pack.effectiveUsableKwh * FULL })
        // The planner's own total: the curve says where it is spent, never a second how much.
        val total = ChargeStopPlan.effectiveRate(rate, route.distanceKm, grade).percentPerKm * route.distanceKm
        return RoadPrice(rate, grade, curve.scaledTo(total), weather = shape.weather)
    }

    /** What [weather] makes of [route] left at [departMs]; null where the forecast says nothing. */
    fun weather(
        route: OrsDirections.Route,
        tempC: Double?,
        variant: Mg4Variant,
        weather: RouteWeather?,
        departMs: Long,
    ): RoadWeather? =
        if (weather == null) null
        else shape(route, tempC ?: MILD_CELSIUS, variant, weather, departMs)?.weather

    private class Shape(
        val points: List<RoutePoint>,
        val flatKwh: List<Double>,
        val gradeKwh: List<Double>,
        val weather: RoadWeather?,
    )

    /** The way from one point to the next, degrees from north. */
    private fun bearing(from: OrsDirections.Point, to: OrsDirections.Point): Double = Math.toDegrees(
        atan2(
            (to.longitude - from.longitude) * cos(Math.toRadians(from.latitude)),
            to.latitude - from.latitude,
        )
    )

    /** The road every [KnownRoutes.STEP_KM]: the router's pace, the physics' cost of it, the climb. */
    private fun shape(
        route: OrsDirections.Route,
        tempC: Double,
        variant: Mg4Variant,
        weather: RouteWeather? = null,
        departMs: Long = 0L,
    ): Shape? {
        val along = RouteGeometry.cumulativeKm(route.points)
        val drawnKm = along.lastOrNull()?.takeIf { it > 0.0 } ?: return null
        val sections = route.sections.filter { it.impliedSpeedKmh != null }
        val ends = sections.runningFold(0.0) { km, section -> km + section.distanceKm }.drop(1)
        val whole = if (route.durationMinutes > 0.0) route.distanceKm / (route.durationMinutes / 60.0) else return null
        fun speedAt(km: Double): Double {
            val at = ends.indexOfFirst { it >= km }
            return sections.getOrNull(at)?.impliedSpeedKmh ?: whole
        }
        val points = ArrayList<RoutePoint>()
        val flat = ArrayList<Double>()
        val climb = ArrayList<Double>()
        val meter = GradeMeter()
        var flatKwh = 0.0
        var before = 0.0
        var markKm = 0.0
        var hours = 0.0
        var drivenHours = 0.0
        var calmKwh = 0.0
        var air: RouteWeather.Hour? = null
        var airKm = Double.NEGATIVE_INFINITY
        var forecastKm = 0.0
        var tempKm = 0.0
        var minTemp = Double.MAX_VALUE
        var maxTemp = -Double.MAX_VALUE
        fun mark(km: Double, point: OrsDirections.Point) {
            points += RoutePoint(
                km, 0.0, if (hours > 0.0) (km - markKm) / hours else 0.0, e2(point.latitude), e2(point.longitude),
            )
            flat += flatKwh
            climb += meter.kwh ?: 0.0
            markKm = km
            hours = 0.0
        }
        meter.add(0.0, 0.0, route.points.first().altitudeMetres)
        mark(0.0, route.points.first())
        for (i in 1..route.points.lastIndex) {
            val km = along[i] / drawnKm * route.distanceKm
            val step = km - before
            before = km
            val speed = speedAt(km - step / 2.0)
            if (weather != null && km - airKm >= KnownRoutes.STEP_KM) {
                val here = route.points[i]
                air = weather.at(here.longitude, here.latitude, departMs + (drivenHours * MILLIS_PER_HOUR).toLong())
                airKm = km
            }
            val now = air
            val temp = now?.tempC ?: tempC
            val calm = (PhysicsConsumption.kwhPer100Km(variant, speed, temp) ?: 0.0) * step / 100.0
            calmKwh += calm
            flatKwh += if (now == null) calm else {
                val wind = now.windKmh * PhysicsConsumption.WIND_AT_CAR
                val against = Math.toRadians(now.windFromDegrees - bearing(route.points[i - 1], route.points[i]))
                forecastKm += step
                minTemp = minOf(minTemp, temp)
                maxTemp = maxOf(maxTemp, temp)
                (PhysicsConsumption.kwhPer100Km(
                    variant, speed, temp, wind * cos(against), wind * sin(against), now.rainMm >= WET_FROM_MM,
                ) ?: 0.0) * step / 100.0
            }
            tempKm += temp * step
            hours += step / speed
            drivenHours += step / speed
            meter.add(step, step / speed, route.points[i].altitudeMetres)
            if (km - markKm >= KnownRoutes.STEP_KM || (i == route.points.lastIndex && km > markKm)) mark(km, route.points[i])
        }
        // Half a forecast is not one: the plan then says it had none, and is made without it.
        val forecast = if (calmKwh > 0.0 && forecastKm >= route.distanceKm * MIN_FORECAST_SHARE) {
            RoadWeather(
                minTemp, maxTemp, tempKm / route.distanceKm, flatKwh / route.distanceKm * 100.0, flatKwh / calmKwh,
            )
        } else if (weather != null) {
            return shape(route, tempC, variant)
        } else {
            null
        }
        return Shape(points, flat, climb, forecast).takeIf { flatKwh > 0.0 && points.size >= 2 }
    }

    private const val FULL = 100.0
    private const val MILD_CELSIUS = 15.0
    private const val MILLIS_PER_HOUR = 3_600_000.0

    /** Rain in an hour from which the road is wet rather than damp. */
    private const val WET_FROM_MM = 0.3
    private const val MIN_FORECAST_SHARE = 0.9
}

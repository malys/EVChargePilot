package com.evsuite.chargepilot.route

import android.content.Context
import com.google.gson.JsonArray
import com.google.gson.JsonObject
import com.google.gson.JsonParser
import java.util.Locale
import kotlin.math.abs
import kotlin.math.ceil
import kotlin.math.roundToInt

/**
 * The weather a planned road goes through: hour by hour, at a few places along it.
 *
 * @param stations at most [OpenMeteo.MAX_STATIONS] of them, about fifty kilometres apart.
 */
class RouteWeather(private val stations: List<Station>) {

    data class Station(val longitude: Double, val latitude: Double, val hours: List<Hour>)

    /** @param windFromDegrees where the wind comes from, 0 = north, as every forecast says it. */
    data class Hour(
        val atMs: Long,
        val tempC: Double,
        val windKmh: Double,
        val windFromDegrees: Double,
        val rainMm: Double,
    )

    /** The nearest place's forecast for the nearest hour; null too far from either. */
    fun at(longitude: Double, latitude: Double, atMs: Long): Hour? {
        fun away(station: Station) =
            RouteGeometry.distanceKm(longitude, latitude, station.longitude, station.latitude)
        val station = stations.minByOrNull(::away)?.takeIf { away(it) <= MAX_AWAY_KM } ?: return null
        return station.hours.minByOrNull { abs(it.atMs - atMs) }?.takeIf { abs(it.atMs - atMs) <= HOUR_MS }
    }

    private companion object {
        /** A road without motorways may run this far from the one the forecast was asked for. */
        const val MAX_AWAY_KM = 80.0
        const val HOUR_MS = 3_600_000L
    }
}

/**
 * Open-Meteo's forecast, asked once per plan and only when the driver switched it on (CP-103).
 *
 * It takes no key, so there is none to store or leak. What it is sent is a handful of places along
 * the road, rounded to a tenth of a degree (about ten kilometres): the forecast's own grid is no
 * finer, and an address is not needed to know the wind. The ends of the trip are among them, which
 * is why the switch is off until the driver turns it on.
 */
object OpenMeteo {

    const val PATH = "/v1/forecast"
    const val MAX_STATIONS = 10
    private const val STATION_EVERY_KM = 50.0
    private const val MAX_HOURS = 48

    /** No key and no header to carry one: [RoutingTransport] lets exactly this shape through. */
    val SERVICE = RoutingCredentials.Values(apiKey = "", baseUrl = "https://api.open-meteo.com", header = "")

    /** Far under the 10 000 a day the free service allows everyone behind one address. */
    fun quota(): RoutingQuota = RoutingQuota(dayLimit = 200, minuteLimit = 10)

    fun query(route: OrsDirections.Route): Map<String, String> {
        val inside = (ceil(route.distanceKm / STATION_EVERY_KM).toInt() - 1).coerceIn(0, MAX_STATIONS - 2)
        val places = (
            listOf(route.points.first()) +
                RouteGeometry.evenlySpaced(route.points, inside).map { it.point } +
                route.points.last()
            ).map { tenth(it.latitude) to tenth(it.longitude) }.distinct()
        // Two hours over the drive: the charging stops are not in the router's duration.
        val hours = (ceil(route.durationMinutes / 60.0).toInt() + 3).coerceIn(3, MAX_HOURS)
        return linkedMapOf(
            "latitude" to places.joinToString(",") { it.first },
            "longitude" to places.joinToString(",") { it.second },
            "hourly" to "temperature_2m,wind_speed_10m,wind_direction_10m,precipitation",
            "forecast_hours" to hours.toString(),
            "timeformat" to "unixtime",
            "timezone" to "GMT",
        )
    }

    private fun tenth(degrees: Double): String =
        String.format(Locale.ROOT, "%.1f", (degrees * 10.0).roundToInt() / 10.0)

    /** The forecast, or null when nothing in the answer can be used. One place is not an array. */
    fun parse(json: String): RouteWeather? = runCatching {
        val root = JsonParser.parseString(json)
        val places = (root as? JsonArray)?.toList() ?: listOf(root)
        places.mapNotNull { (it as? JsonObject)?.let(::station) }
    }.getOrNull()?.takeIf { it.isNotEmpty() }?.let(::RouteWeather)

    private fun station(place: JsonObject): RouteWeather.Station? {
        val latitude = place.get("latitude")?.asDouble?.takeIf { it in -90.0..90.0 } ?: return null
        val longitude = place.get("longitude")?.asDouble?.takeIf { it in -180.0..180.0 } ?: return null
        val hourly = place.getAsJsonObject("hourly") ?: return null
        fun value(name: String, index: Int, range: ClosedFloatingPointRange<Double>): Double? =
            (hourly.get(name) as? JsonArray)?.takeIf { index < it.size() }?.get(index)
                ?.takeIf { it.isJsonPrimitive }?.asDouble?.takeIf { it in range }
        val times = hourly.getAsJsonArray("time") ?: return null
        val hours = (0 until minOf(times.size(), MAX_HOURS)).mapNotNull { index ->
            // An hour with a hole in it is an hour not known, never a calm or a dry one.
            RouteWeather.Hour(
                atMs = times[index].asLong * 1000L,
                tempC = value("temperature_2m", index, -60.0..60.0) ?: return@mapNotNull null,
                windKmh = value("wind_speed_10m", index, 0.0..250.0) ?: return@mapNotNull null,
                windFromDegrees = value("wind_direction_10m", index, 0.0..360.0) ?: return@mapNotNull null,
                rainMm = value("precipitation", index, 0.0..500.0) ?: return@mapNotNull null,
            )
        }
        return if (hours.isEmpty()) null else RouteWeather.Station(longitude, latitude, hours)
    }

    /** The driver's switch. Off by default: it sends places to a host they did not configure. */
    fun enabled(context: Context): Boolean = prefs(context).getBoolean(PREF_ENABLED, false)

    fun storeEnabled(context: Context, enabled: Boolean) =
        prefs(context).edit().putBoolean(PREF_ENABLED, enabled).apply()

    private fun prefs(context: Context) = context.applicationContext
        .getSharedPreferences("route_weather", Context.MODE_PRIVATE)

    private const val PREF_ENABLED = "enabled"
}

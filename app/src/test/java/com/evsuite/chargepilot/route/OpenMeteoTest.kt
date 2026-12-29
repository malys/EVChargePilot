package com.evsuite.chargepilot.route

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class OpenMeteoTest {

    private fun route(km: Int) = OrsDirections.Route(
        distanceKm = km.toDouble(),
        durationMinutes = km * 0.6,
        points = (0..km).map { OrsDirections.Point(2.123456, 43.654321 + it / 111.195, null) },
        attribution = null,
    )

    private fun place(lat: Double, temps: String = "[5.0,6.0]") =
        """{"latitude":$lat,"longitude":2.1,"hourly":{"time":[1000000,1003600],"temperature_2m":$temps,
            "wind_speed_10m":[30.0,20.0],"wind_direction_10m":[360,350],"precipitation":[0.0,1.2]}}"""

    @Test
    fun `places are rounded to a tenth of a degree and few`() {
        val query = OpenMeteo.query(route(700))
        val latitudes = query.getValue("latitude").split(",")
        assertEquals(latitudes.size, query.getValue("longitude").split(",").size)
        assertTrue(latitudes.size in 5..OpenMeteo.MAX_STATIONS)
        assertTrue(latitudes.all { Regex("""-?\d+\.\d""").matches(it) })
        assertFalse(query.values.any { it.contains("43.65") || it.contains("2.12") })
    }

    @Test
    fun `a short trip asks for its two ends at most`() {
        assertTrue(OpenMeteo.query(route(5)).getValue("latitude").split(",").size <= 2)
    }

    @Test
    fun `several places and one place both read, at the hour asked for`() {
        val weather = checkNotNull(OpenMeteo.parse("[${place(43.6)},${place(45.0)}]"))
        val hour = checkNotNull(weather.at(2.1, 43.7, 1_003_000_000L))
        assertEquals(6.0, hour.tempC, 0.0)
        assertEquals(1.2, hour.rainMm, 0.0)
        assertNotNull(OpenMeteo.parse(place(43.6)))
    }

    @Test
    fun `too far or too late is not known`() {
        val weather = checkNotNull(OpenMeteo.parse(place(43.6)))
        assertNull(weather.at(2.1, 46.0, 1_000_000_000L))
        assertNull(weather.at(2.1, 43.6, 1_000_000_000L + 6 * 3_600_000L))
    }

    @Test
    fun `an hour with a hole is dropped and an error is no forecast`() {
        val weather = checkNotNull(OpenMeteo.parse(place(43.6, "[null,6.0]")))
        assertEquals(6.0, checkNotNull(weather.at(2.1, 43.6, 1_000_000_000L)).tempC, 0.0)
        assertNull(OpenMeteo.parse("""{"error":true,"reason":"x"}"""))
        assertNull(OpenMeteo.parse("not json"))
    }
}

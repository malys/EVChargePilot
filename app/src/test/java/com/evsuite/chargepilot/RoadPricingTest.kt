package com.evsuite.chargepilot

import com.evsuite.chargepilot.route.OrsDirections
import com.evsuite.chargepilot.route.RouteWeather
import com.evsuite.hardware.telemetry.BatteryCapacityConfig
import com.evsuite.hardware.telemetry.ChargeStopPlan
import com.evsuite.hardware.telemetry.KnownRoute
import com.evsuite.hardware.telemetry.RoutePoint
import com.evsuite.hardware.telemetry.SocRate
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class RoadPricingTest {

    private val pack = BatteryCapacityConfig(60.0, 100.0)
    private val rate = SocRate(0.25, 0.025, SocRate.Source.TRIP_HISTORY, 10)

    /** Due north, a point a kilometre: 50 km at 60, then 150 at 110; the last 100 climb 600 m. */
    private val route = OrsDirections.Route(
        distanceKm = 200.0,
        durationMinutes = 50.0 + 150.0 / 110.0 * 60.0,
        points = (0..200).map {
            OrsDirections.Point(3.0, 43.0 + it / 111.195, (it - 100).coerceAtLeast(0) * 6.0)
        },
        attribution = null,
        sections = listOf(
            OrsDirections.Section(50.0, 50.0, null),
            OrsDirections.Section(150.0, 150.0 / 110.0 * 60.0, null),
        ),
    )

    private fun price(known: List<KnownRoute> = emptyList(), rate: SocRate? = this.rate) =
        RoadPricing.price(route, rate, 15.0, Mg4Variant.LONG_RANGE_64, pack, known, 0.0)

    @Test
    fun `the charge goes where the speed and the climb are, for the planner's own total`() {
        val price = price()
        val curve = checkNotNull(price.curve)
        val total = ChargeStopPlan.effectiveRate(rate, 200.0, price.grade).percentPerKm * 200.0
        assertEquals(total, curve.totalPercent, 1e-6)
        assertEquals(200.0, curve.totalKm, 1e-6)
        val slow = curve.at(50.0) / 50.0
        val fast = (curve.at(100.0) - curve.at(50.0)) / 50.0
        val climb = (curve.at(200.0) - curve.at(100.0)) / 100.0
        assertTrue("$slow $fast $climb", slow < fast * 0.85 && fast < climb * 0.95)
        assertEquals(0, price.drives)
    }

    @Test
    fun `a road driven before is costed on what it cost, the climb already in it`() {
        val driven = (0..100).map {
            RoutePoint(it * 2.0, it * 0.7, 0.0.takeIf { _ -> it == 0 } ?: 90.0, 4300 + (it * 2 * 100 / 111.195).toInt(), 300)
        }
        val price = price(listOf(KnownRoute(1L, 2L, 15.0, driven)), rate = null)
        assertEquals(1, price.drives)
        assertNull(price.grade)
        assertEquals(0.35, checkNotNull(price.rate).percentPerKm, 1e-3)
        assertEquals(70.0, checkNotNull(price.curve).totalPercent, 0.2)
        // Another road of the same length.
        val elsewhere = driven.map { it.copy(lonE2 = 500) }
        assertEquals(0, price(listOf(KnownRoute(1L, 2L, 15.0, elsewhere))).drives)
    }

    @Test
    fun `no rate and no known road is no curve`() {
        assertNull(price(rate = null).curve)
    }

    /** The road runs due north: wind from the north is against it. */
    private fun air(windKmh: Double, from: Double, tempC: Double = 15.0, places: List<Double> = listOf(43.0, 43.6, 44.2, 44.8)) =
        RouteWeather(places.map { lat ->
            RouteWeather.Station(3.0, lat, (0..5).map { RouteWeather.Hour(it * 3_600_000L, tempC, windKmh, from, 0.0) })
        })

    private fun effect(weather: RouteWeather) =
        RoadPricing.weather(route, 15.0, Mg4Variant.LONG_RANGE_64, weather, 0L)

    @Test
    fun `wind costs by the way the road goes`() {
        assertEquals(1.0, checkNotNull(effect(air(0.0, 0.0))).windAndRain, 1e-9)
        val against = checkNotNull(effect(air(30.0, 0.0))).windAndRain
        val across = checkNotNull(effect(air(30.0, 90.0))).windAndRain
        val behind = checkNotNull(effect(air(30.0, 180.0))).windAndRain
        assertTrue("$against $across $behind", against > 1.10 && across in 1.0..1.05 && behind < 0.95)
    }

    @Test
    fun `cold on the way is priced though it is mild here`() {
        val mild = checkNotNull(effect(air(0.0, 0.0)))
        val cold = checkNotNull(effect(air(0.0, 0.0, tempC = -5.0)))
        assertEquals(-5.0, cold.meanTempC, 1e-9)
        assertTrue(cold.kwhPer100Km > mild.kwhPer100Km * 1.1)
    }

    @Test
    fun `a forecast for part of the road is none`() {
        assertNull(effect(air(30.0, 0.0, places = listOf(43.0))))
    }

    @Test
    fun `a known road pays for a headwind and is not promised a tailwind`() {
        val driven = (0..100).map { RoutePoint(it * 2.0, it * 0.7, 90.0, 4300 + (it * 2 * 100 / 111.195).toInt(), 300) }
        fun total(weather: RouteWeather?) = checkNotNull(
            RoadPricing.price(
                route, rate, 15.0, Mg4Variant.LONG_RANGE_64, pack, listOf(KnownRoute(1L, 2L, 15.0, driven)), 0.0, weather,
            ).curve,
        ).totalPercent
        assertTrue(total(air(30.0, 0.0)) > total(null) * 1.05)
        assertEquals(total(null), total(air(30.0, 180.0)), 1e-6)
    }
}

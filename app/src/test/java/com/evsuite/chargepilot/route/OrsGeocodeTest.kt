package com.evsuite.chargepilot.route

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class OrsGeocodeTest {

    private val response = """
        {
          "type": "FeatureCollection",
          "features": [
            {
              "properties": { "label": "Lyon, Auvergne-Rhône-Alpes, France" },
              "geometry": { "type": "Point", "coordinates": [4.8357, 45.7640] }
            },
            {
              "properties": { "label": "Lyon-Saint-Exupéry Airport, France" },
              "geometry": { "type": "Point", "coordinates": [5.0811, 45.7256] }
            }
          ]
        }
    """.trimIndent()

    @Test
    fun `a search answers with places the driver can choose between`() {
        val places = OrsGeocode.parse(response)
        assertEquals(2, places.size)
        assertEquals("Lyon, Auvergne-Rhône-Alpes, France", places.first().label)
        assertEquals(4.8357, places.first().longitude, 1e-9)
        assertEquals(45.7640, places.first().latitude, 1e-9)
    }

    @Test
    fun `a place off the planet is not a place`() {
        assertTrue(
            OrsGeocode.parse(
                """{"features":[{"properties":{"label":"nowhere"},
                   "geometry":{"coordinates":[999.0,45.0]}}]}"""
            ).isEmpty()
        )
        assertTrue(
            OrsGeocode.parse(
                """{"features":[{"properties":{"label":"unnamed"},
                   "geometry":{"coordinates":[4.0]}}]}"""
            ).isEmpty()
        )
        assertTrue(OrsGeocode.parse("not json").isEmpty())
        assertTrue(OrsGeocode.parse("").isEmpty())
    }

    @Test
    fun `the list is capped at what a driver reads on a head unit`() {
        val many = (1..20).joinToString(",") {
            """{"properties":{"label":"place $it"},"geometry":{"coordinates":[4.0,45.0]}}"""
        }
        assertEquals(
            OrsGeocode.MAX_RESULTS,
            OrsGeocode.parse("""{"features":[$many]}""").size,
        )
    }

    @Test
    fun `the query carries the place and, when known, where the car is`() {
        val plain = OrsGeocode.query("Lyon", null)
        assertEquals("Lyon", plain["text"])
        assertFalse(plain.containsKey("focus.point.lon"))

        val focused = OrsGeocode.query("  Lyon  ", LocationSource.Fix(4.8357, 45.7640, 170.0, 0L))
        assertEquals("Lyon", focused["text"])
        assertEquals("4.8357", focused["focus.point.lon"])
        assertEquals("45.764", focused["focus.point.lat"])
    }

    @Test
    fun `a suggestion is worth a request only for new text long enough to mean something`() {
        assertFalse(OrsGeocode.shouldSuggest("ly", null))
        assertFalse(OrsGeocode.shouldSuggest("  ly  ", null))
        assertTrue(OrsGeocode.shouldSuggest("lyo", null))
        // The text already asked about, however the cursor moved or the shift key landed.
        assertFalse(OrsGeocode.shouldSuggest("lyon", "lyon"))
        assertFalse(OrsGeocode.shouldSuggest("Lyon ", "lyon"))
        assertTrue(OrsGeocode.shouldSuggest("lyon g", "lyon"))
    }

    @Test
    fun `the saved list narrows to what is being typed, accents and word order aside`() {
        val saved = listOf(
            OrsGeocode.Place("Écully, Rhône, France", 4.77, 45.77),
            OrsGeocode.Place("Lyon Part-Dieu, France", 4.86, 45.76),
            OrsGeocode.Place("Gap, Hautes-Alpes, France", 6.08, 44.56),
        )
        assertEquals(saved, OrsGeocode.matching(saved, "   "))
        assertEquals(listOf(saved[0]), OrsGeocode.matching(saved, "ecully"))
        assertEquals(listOf(saved[0]), OrsGeocode.matching(saved, "ÉCULLY"))
        assertEquals(listOf(saved[1]), OrsGeocode.matching(saved, "dieu lyon"))
        assertTrue(OrsGeocode.matching(saved, "marseille").isEmpty())
    }

    @Test
    fun `what the driver typed is encoded, never pasted into a URL`() {
        assertEquals(
            "?text=Caf%C3%A9+%26+Co&size=5",
            RoutingTransport.encodeQuery(linkedMapOf("text" to "Café & Co", "size" to "5")),
        )
        assertEquals("", RoutingTransport.encodeQuery(emptyMap()))
    }

    @Test
    fun `the address is spoken without the country the phone is already in, and without pauses`() {
        assertEquals("12 Rue Garance Labège", OrsGeocode.spoken("12 Rue Garance, Labège, France"))
        assertEquals("Calle Mayor 1 Madrid Spain", OrsGeocode.spoken("Calle Mayor 1, Madrid, Spain"))
    }

    @Test
    fun `the reverse answer is spoken with its postcode before the town`() {
        val json = """{"features":[{"properties":{"label":"12 Rue des Lilas, Toulouse, France",
            "postalcode":"31000","locality":"Toulouse"},"geometry":{"coordinates":[1.44,43.60]}}]}"""
        assertEquals("12 Rue des Lilas 31000 Toulouse", OrsGeocode.spokenAddress(json))
        val noPostcode = """{"features":[{"properties":{"label":"12 Rue des Lilas, Toulouse, France"}}]}"""
        assertEquals("12 Rue des Lilas Toulouse", OrsGeocode.spokenAddress(noPostcode))
        assertEquals(null, OrsGeocode.spokenAddress("""{"features":[]}"""))
    }

    @Test
    fun `a reverse query asks for the one nearest address at the point`() {
        val q = OrsGeocode.reverseQuery(43.6045, 1.4442)
        assertEquals("43.6045", q["point.lat"])
        assertEquals("1.4442", q["point.lon"])
        assertEquals("1", q["size"])
        assertEquals(null, q["layers"])
        assertEquals("address", OrsGeocode.reverseQuery(43.6045, 1.4442, housesOnly = true)["layers"])
    }
}

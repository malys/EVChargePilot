package com.evsuite.chargepilot

import com.evsuite.hardware.BatteryPowerEvidence
import com.evsuite.hardware.FirmwareInfo
import com.evsuite.hardware.telemetry.EnergyTripSummary
import com.evsuite.hardware.telemetry.StoredTrip
import com.evsuite.hardware.telemetry.TripSample
import com.evsuite.hardware.telemetry.UnavailableReason
import com.google.gson.JsonParser
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import java.io.File
import java.nio.file.Files

class TripExporterTest {
    private lateinit var root: File

    @Before
    fun setUp() {
        root = Files.createTempDirectory("trip-export-test").toFile()
    }

    @After
    fun tearDown() {
        root.deleteRecursively()
    }

    @Test
    fun csvKeepsMissingPowerAsEmptyCells() {
        val trip = trip(
            startedAtMs = 1_700_000_000_000L,
            consumedKwh = null,
            regeneratedKwh = null,
        )

        val exported = exporter().export(listOf(trip), TripExporter.Format.CSV, true).getOrThrow()
        val cells = exported.file.readLines()[1].split(",", ignoreCase = false, limit = 12)

        assertEquals("12.5", cells[3])
        assertEquals("", cells[6])
        assertEquals("", cells[7])
        assertEquals("", cells[8])
        assertEquals("", cells[9])
        assertEquals("", cells[10])
        assertFalse(exported.file.readText().contains(",0,0,0"))
    }

    @Test
    fun csvKeepsUnavailableDistanceEmpty() {
        val trip = trip(startedAtMs = 1L, distanceAvailable = false)

        val exported = exporter().export(listOf(trip), TripExporter.Format.CSV, true).getOrThrow()
        val cells = exported.file.readLines()[1].split(",", ignoreCase = false, limit = 10)

        assertEquals("", cells[3])
        assertEquals("", cells[8])
    }

    @Test
    fun jsonIncludesTrackAndExplicitNulls() {
        val trip = trip(
            startedAtMs = 1L,
            consumedKwh = null,
            regeneratedKwh = null,
            samples = listOf(sample(atMs = 2L)),
        )

        val exported = exporter().export(listOf(trip), TripExporter.Format.JSON, true).getOrThrow()
        val document = JsonParser.parseString(exported.file.readText()).asJsonObject
        val exportedTrip = document.getAsJsonArray("trips")[0].asJsonObject
        val exportedSummary = exportedTrip.getAsJsonObject("summary")
        val exportedSample = exportedTrip.getAsJsonArray("samples")[0].asJsonObject

        assertEquals(3, document.get("schemaVersion").asInt)
        assertEquals("2023-11-14T22:13:20Z", document.get("exportedAtUtc").asString)
        assertEquals(setOf("schemaVersion", "exportedAtUtc", "trips"), document.keySet())
        assertEquals(
            setOf(
                "startedAtMs", "endedAtMs", "durationMs", "distanceKm",
                "startSocPercent", "endSocPercent", "consumedKwh", "regeneratedKwh",
                "distanceAvailable", "batteryPowerEvidence",
            ),
            exportedSummary.keySet(),
        )
        assertEquals(
            setOf(
                "atMs", "speedKmh", "batteryPowerKw", "socPercent", "outsideTempCelsius",
                "cabinTempCelsius", "batteryTempCelsius", "climatePowerOn", "climateAcOn",
                "climateFanLevel", "widestWindowPercent",
            ),
            exportedSample.keySet(),
        )
        assertTrue(exportedTrip.get("ecoReview").isJsonNull)
        assertTrue(exportedSummary.get("consumedKwh").isJsonNull)
        assertTrue(exportedSummary.get("batteryPowerEvidence").isJsonNull)
        assertTrue(exportedSample.get("speedKmh").isJsonNull)
        assertEquals(2L, exportedSample.get("atMs").asLong)
    }

    @Test
    fun jsonCarriesTheReviewTheScreenShows() {
        // The shared file answers "was that drive efficient" with the screen's own lines, and a
        // refusal travels as a refusal rather than as an absent key.
        val trip = trip(startedAtMs = 1L)
        val review = EcoTripReview.Unavailable(UnavailableReason.INSUFFICIENT_SAMPLES)

        val exported = exporter()
            .export(listOf(trip), TripExporter.Format.JSON, true, mapOf(1L to review))
            .getOrThrow()
        val document = JsonParser.parseString(exported.file.readText()).asJsonObject
        val lines = document.getAsJsonArray("trips")[0].asJsonObject.getAsJsonArray("ecoReview")

        assertEquals(EcoTripReviewer.describe(review), lines.map { it.asString })
    }

    @Test
    fun trustedPowerEvidenceSurvivesCsvAndJsonExports() {
        val evidence = BatteryPowerEvidence(
            FirmwareInfo.Gen.SWI68,
            BatteryPowerEvidence.OUTPUT_POSITIVE_MW_V1,
        )
        val trusted = trip(startedAtMs = 1L, batteryPowerEvidence = evidence)

        val csv = exporter().export(listOf(trusted), TripExporter.Format.CSV, true)
            .getOrThrow().file.readLines()[1].split(",", ignoreCase = false, limit = 12)
        assertEquals("SWI68", csv[9])
        assertEquals(evidence.conversionVersion.toString(), csv[10])

        val json = exporter().export(listOf(trusted), TripExporter.Format.JSON, true)
            .getOrThrow().file.readText()
        val exportedEvidence = JsonParser.parseString(json).asJsonObject
            .getAsJsonArray("trips")[0].asJsonObject
            .getAsJsonObject("summary")
            .getAsJsonObject("batteryPowerEvidence")
        assertEquals("SWI68", exportedEvidence.get("firmware").asString)
        assertEquals(evidence.conversionVersion, exportedEvidence.get("conversionVersion").asInt)
    }

    @Test
    fun exportsTheFullLedgerWithinTheBound() {
        val trips = (0 until TripExporter.MAX_TRIPS).map { index ->
            trip(
                startedAtMs = 1_700_000_000_000L + index * 60_000L,
                samples = listOf(sample(atMs = index.toLong())),
            )
        }

        val exported = exporter().export(trips, TripExporter.Format.JSON, false).getOrThrow()

        assertEquals(TripExporter.MAX_TRIPS, exported.tripCount)
        assertTrue(exported.file.length() in 1..TripExporter.MAX_EXPORT_BYTES.toLong())
        assertTrue(root.listFiles().orEmpty().none { it.extension == "tmp" })
    }

    @Test
    fun oversizedExportLeavesNoTargetOrTemporaryFile() {
        val result = TripExporter(root, nowMs = { 1L }, maxBytes = 16)
            .export(listOf(trip(startedAtMs = 1L)), TripExporter.Format.JSON, true)

        assertTrue(result.isFailure)
        assertTrue(root.listFiles().orEmpty().isEmpty())
    }

    @Test
    fun repeatedExportsRetainOnlyTheNewestBoundedSet() {
        val exporter = exporter()
        repeat(TripExporter.MAX_EXPORT_FILES + 2) {
            exporter.export(listOf(trip(startedAtMs = it.toLong())), TripExporter.Format.CSV, true)
                .getOrThrow()
        }

        assertEquals(TripExporter.MAX_EXPORT_FILES, root.listFiles().orEmpty().size)
        assertTrue(root.listFiles().orEmpty().all { it.extension == "csv" })
    }

    @Test
    fun noExportCarriesAPlace() {
        val placed = sample(atMs = 2L).copy(latE2 = 4377, lonE2 = 391)
        val trip = trip(startedAtMs = 1L, samples = listOf(placed))
        for (format in TripExporter.Format.entries) {
            val text = exporter().export(listOf(trip), format, true).getOrThrow().file.readText()
            assertFalse(text.contains("4377") || text.contains("latE2") || text.contains("lonE2"))
        }
    }

    private fun exporter() = TripExporter(root, nowMs = { 1_700_000_000_000L })

    private fun trip(
        startedAtMs: Long,
        consumedKwh: Double? = 2.5,
        regeneratedKwh: Double? = 0.25,
        distanceAvailable: Boolean? = true,
        batteryPowerEvidence: BatteryPowerEvidence? = null,
        samples: List<TripSample>? = null,
    ) = StoredTrip(
        summary = EnergyTripSummary(
            startedAtMs = startedAtMs,
            endedAtMs = startedAtMs + 3_600_000L,
            durationMs = 3_600_000L,
            distanceKm = 12.5,
            startSocPercent = 80f,
            endSocPercent = 75.5f,
            consumedKwh = consumedKwh,
            regeneratedKwh = regeneratedKwh,
            distanceAvailable = distanceAvailable,
            batteryPowerEvidence = batteryPowerEvidence,
        ),
        samples = samples,
    )

    private fun sample(atMs: Long) = TripSample(
        atMs = atMs,
        speedKmh = null,
        batteryPowerKw = 12.5f,
        socPercent = 80f,
        outsideTempCelsius = null,
        cabinTempCelsius = null,
        batteryTempCelsius = null,
        climatePowerOn = false,
        climateAcOn = null,
        climateFanLevel = null,
    )
}

package com.evsuite.chargepilot

import android.content.Context
import com.evsuite.hardware.FirmwareInfo
import com.evsuite.hardware.saic.SaicNav
import com.evsuite.hardware.saic.SaicNavGuidance
import com.evsuite.hardware.telemetry.EnergySnapshot
import com.evsuite.hardware.telemetry.EnergyTripHistoryStore
import com.evsuite.hardware.telemetry.EnergyTripSession
import com.evsuite.hardware.telemetry.KnownRoute
import com.evsuite.hardware.telemetry.KnownRouteStore
import com.evsuite.hardware.telemetry.KnownRoutes
import com.evsuite.hardware.telemetry.RouteForecast
import com.evsuite.hardware.telemetry.SocRate
import com.evsuite.hardware.telemetry.SocRateEstimator
import com.evsuite.hardware.telemetry.StoredTrip
import com.evsuite.hardware.telemetry.model.SocConsumptionFitResult
import com.evsuite.hardware.telemetry.model.SocConsumptionFitter
import com.evsuite.hardware.telemetry.model.SocConsumptionModel
import java.io.File
import kotlin.math.abs
import kotlin.math.max

/**
 * What the map being followed says is left.
 *
 * @param arrivalPercent the charge the phone expects at the end of [km], when it says one.
 */
internal data class RoadLeft(
    val km: Double,
    val minutes: Int?,
    val road: String?,
    val arrivalPercent: Int? = null,
) {
    companion object {
        /**
         * The car's own guidance, else the phone's as MG4Link relays it: on 2026-12-27 the car had
         * no network to plan with while Google Maps was guiding beside it. Binder reads: call off
         * the main thread.
         */
        fun readNow(nowMs: Long = System.currentTimeMillis()): RoadLeft? {
            val car = runCatching { SaicNavGuidance.readNow() }.getOrNull()
            val km = car?.remainingDistanceKm(FirmwareInfo.getGeneration())?.takeIf { it > 0.0 }
            return if (km != null) RoadLeft(km, car.remainingMinutes, car.road) else Mg4LinkGuidance.routeLeft(nowMs)
        }
    }
}

/**
 * What the rest of the road costs, from the best evidence there is of it.
 *
 * In order: past drives of this same road, the phone's own forecast, the plan being followed, the
 * driver's own fit at the pace the guidance expects. The kilometres already driven are not on the list: a flat start
 * says nothing about the climb at the end of the road, and pricing the rest like them promised
 * 39 % after a sixth of a drive that ended at 8 %.
 */
internal class RoadAhead(context: Context) {

    /** What is behind a figure, as far as the driver is told. */
    enum class Source { KNOWN_ROAD, PHONE, MODEL }

    data class Estimate(val rate: SocRate, val source: Source)

    private class History(
        val trips: List<StoredTrip>,
        val routes: List<KnownRoute>,
        val base: SocRate?,
        val model: SocConsumptionModel?,
    )

    private val app = context.applicationContext

    @Volatile private var loaded: History? = null

    /** Forget the kept trips, after a save added one. */
    fun invalidate() {
        loaded = null
    }

    private fun history(): History = loaded ?: run {
        val trips = EnergyTripHistoryStore(File(app.filesDir, HISTORY_FILE)).read()
        val generation = FirmwareInfo.getGeneration()
        History(
            trips = trips,
            routes = KnownRouteStore(File(app.filesDir, KnownRouteStore.FILE_NAME)).read(),
            base = SocRateEstimator.fromTrips(trips.map { it.summary }, generation),
            model = (SocConsumptionFitter().fit(trips, generation) as? SocConsumptionFitResult.Ready)?.model,
        ).also { loaded = it }
    }

    /** This drive with the ones a short stop paused before it, oldest first; empty once it is over. */
    fun journey(nowMs: Long): List<StoredTrip> {
        val current = EnergyTripSession.currentTrip(nowMs)
        val last = KnownRoutes.journeys(listOfNotNull(current) + history().trips).lastOrNull() ?: return emptyList()
        val goingOn = current != null || nowMs - last.last().summary.endedAtMs <= KnownRoutes.MAX_PAUSE_MS
        return if (goingOn) last else emptyList()
    }

    /**
     * The rate of the [km] left, or null when nothing speaks for them. Call on a worker thread.
     *
     * @param guidance what the map says, when it counts to the same place as [km]; null when it
     *   counts to a waypoint.
     */
    fun estimate(value: EnergySnapshot, km: Double, guidance: RoadLeft?): Estimate? {
        val soc = value.socPercent?.toDouble() ?: return null
        if (km <= 0.0) return null
        val temp = value.outsideTempCelsius?.toDouble()
        val history = history()
        val hours = guidance?.minutes?.takeIf { it > 0 }?.let { it / 60.0 }

        val today = KnownRoutes.trace(journey(value.timestampMs))
        // The drives before a pause are remembered already: today does not predict itself.
        val before = history.routes.filter { today == null || it.endedAtMs < today.startedAtMs }
        val past = KnownRoutes.likeToday(
            KnownRoutes.ahead(before, today, km, hours, value.latE2, value.lonE2), temp,
        )
        val thermal = history.model?.thermalPercentPer100KmPerDegree ?: 0.0
        RouteForecast.arrival(
            soc, km, past.map { it.curve(temp, thermal) }, measured = true,
            drivenKm = today?.totalKm ?: 0.0, spentPercent = today?.totalPercent ?: 0.0,
        )?.let { return Estimate(rate(soc, km, it, past.size), Source.KNOWN_ROAD) }

        // Google Maps knows this road's climbs and traffic; nothing here does without a past drive.
        guidance?.arrivalPercent?.toDouble()?.takeIf { it <= soc }?.let {
            val arrival = RouteForecast.Arrival(it, (soc - it) * RouteForecast.MODEL_BAND)
            return Estimate(rate(soc, km, arrival, 0), Source.PHONE)
        }

        planned(soc, km)?.let {
            return Estimate(rate(soc, km, it, history.base?.sampleCount ?: 0), Source.MODEL)
        }

        if (hours == null || temp == null) return null
        val settings = VehicleSettings.read(app)
        val percent = history.model?.predict(km / hours, temp)?.value
        val physics = PhysicsConsumption.kwhPer100Km(
            Mg4Variant.of(settings.usableCapacityKwhWhenNew, null), km / hours, temp,
        )
        if (percent == null && physics == null) return null
        return PhysicsConsumption.routeRate(history.base, percent, physics, settings.pack.effectiveUsableKwh)
            ?.let { Estimate(it, Source.MODEL) }
    }

    /** The followed plan's own costing, while the map leads to where the plan ends. */
    private fun planned(soc: Double, km: Double): RouteForecast.Arrival? {
        val plan = FollowedPlan.read(app) ?: return null
        val curve = plan.curve ?: return null
        SaicNav.connect(app)
        val odometer = runCatching { SaicNav.totalMileageKm() }.getOrNull()?.toDouble() ?: return null
        val driven = (odometer - plan.odometerAtDepartureKm).takeIf { it >= 0.0 } ?: return null
        val slack = max(MIN_PLAN_SLACK_KM, plan.drift.legKm * PLAN_SLACK_SHARE)
        if (abs(plan.drift.legKm - driven - km) > slack) return null
        return RouteForecast.arrival(
            soc, km, listOf(curve), plan.curveMeasured, driven, plan.drift.socAtDeparturePercent - soc,
        )
    }

    private fun rate(soc: Double, km: Double, arrival: RouteForecast.Arrival, drives: Int) = SocRate(
        (soc - arrival.percent) / km, arrival.bandPercent / km, SocRate.Source.TRIP_HISTORY, drives,
    )

    private companion object {
        const val HISTORY_FILE = "trips.json"
        const val MIN_PLAN_SLACK_KM = 5.0
        const val PLAN_SLACK_SHARE = 0.1
    }
}

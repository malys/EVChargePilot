package com.evsuite.chargepilot

import android.content.Context
import android.content.Intent
import android.os.Handler
import android.os.Looper
import android.text.format.DateFormat
import android.view.View
import android.view.ViewGroup
import android.widget.LinearLayout
import android.widget.TextView
import androidx.annotation.ColorRes
import com.evsuite.chargepilot.databinding.ActivityNavSplitBinding
import com.evsuite.chargepilot.route.RouteGeometry
import com.evsuite.chargepilot.route.OrsGeocode
import com.evsuite.chargepilot.route.DestinationFavorites
import com.evsuite.hardware.telemetry.EcoBand
import com.evsuite.hardware.telemetry.EnergySnapshot
import com.evsuite.hardware.telemetry.EnergyTripSession
import com.evsuite.hardware.telemetry.SocRate
import java.util.Date
import java.util.Locale
import java.util.concurrent.Executors

/**
 * CP-094: the companion quarter beside the car's map. Glance-only while moving: charge and range,
 * the destination against the range, the drive's eco score, the recent consumption and the other
 * roads the plan offered.
 *
 * Drawn by [MapCompanionOverlay] over MG4 Navigator on the car, and by [NavSplitActivity] in the
 * emulator preview, from the extras [intent] builds.
 *
 * The guidance is [RoadLeft]: the car's through the synchronous getters, like the arrival screen
 * reads it, else the phone's. This never registers with the adapter's listener.
 */
internal class SplitCompanion(
    private val context: Context,
    private val binding: ActivityNavSplitBinding,
    private val extras: Intent,
    private val preview: Boolean,
    private val recorder: () -> TripRecordingService?,
) {

    /** One road the plan offered, as the split screen draws it. */
    data class SplitRoad(
        val name: String,
        val km: Double,
        val minutes: Double,
        /** Charge against the routed road, signed as cost; null on the routed road itself. */
        val chargeLow: Double?,
        val chargeHigh: Double?,
    )

    private val main = Handler(Looper.getMainLooper())
    private val worker = Executors.newSingleThreadExecutor { runnable ->
        Thread(runnable, "chargepilot-split")
    }
    private var closed = false
    private var guidanceReadAtMs = 0L
    private var remainingKm: Double? = null
    private var toStopKm: Double? = null
    private var drivenBaselineKm: Double? = null
    private var traceReadAtMs = 0L
    private val consumption by lazy { RecentConsumption(context) }
    private val roadAhead by lazy { RoadAhead(context) }
    private var estimate: RoadAhead.Estimate? = null
    private val homeGuess = HomeGuess()

    /** Whether home is assumed at the end; null when the plan knows, or no home is marked. */
    private var guessedHome: Boolean? = null
    private var stopReservePercent = VehicleSettings.DEFAULT_STOP_RESERVE_PERCENT
    private var reservePercent = VehicleSettings.DEFAULT_STOP_RESERVE_PERCENT
    private var historyRevision: Int? = null
    private val harsh = HarshPulse()

    init {
        renderRoads(
            roads(extras).ifEmpty { if (preview) PREVIEW_ROADS else emptyList() },
            extras.getIntExtra(EXTRA_CHOSEN, 0),
        )
    }

    /** Stops the reads; what is still queued is dropped. */
    fun close() {
        closed = true
        worker.shutdownNow()
    }

    private fun onUi(block: () -> Unit) {
        main.post { if (!closed) block() }
    }

    /** The preview has no car behind it: a charge and a range, for the reach and its line to draw. */
    private fun seen(value: EnergySnapshot): EnergySnapshot =
        if (preview) value.copy(socPercent = PREVIEW_SOC, rangeKm = PREVIEW_RANGE_KM) else value

    fun render(live: EnergySnapshot) {
        val value = seen(live)
        val unavailable = context.getString(R.string.value_unavailable)
        val soc = value.socPercent?.let { String.format(Locale.getDefault(), "%.0f %%", it) } ?: unavailable
        binding.splitSocRing.show(value.socPercent?.div(PERCENT), soc)
        binding.splitSocRing.contentDescription = context.getString(R.string.nav_split_battery, soc)
        val range = value.rangeKm?.let { String.format(Locale.getDefault(), PATTERN_DISTANCE_WHOLE, it) } ?: unavailable
        binding.splitRange.text = smallUnits(range)
        // The label is gone from the screen, not from a screen reader.
        binding.splitRange.contentDescription = context.getString(R.string.nav_split_range_label) + " " + range
        renderReach(value)
        renderEco(value)
        renderConsumption(value)
        // Several binder reads per refresh: every few seconds is enough for a remaining distance.
        if (value.timestampMs - guidanceReadAtMs < GUIDANCE_REFRESH_MS) return
        guidanceReadAtMs = value.timestampMs
        worker.execute {
            val guidance = if (preview) PREVIEW_LEFT else RoadLeft.readNow()
            val km = guidance?.km
            val minutes = guidance?.minutes
            val road = guidance?.road
            val toStop = extras.getBooleanExtra(EXTRA_TO_STOP, false)
            val routeKm = extras.getDoubleExtra(EXTRA_ROUTE_KM, Double.NaN).takeUnless(Double::isNaN)
            val shaped = extras.getBooleanExtra(EXTRA_SHAPED, false)
            val stopKm = extras.getDoubleExtra(EXTRA_STOP_KM, Double.NaN).takeUnless(Double::isNaN)
            val driven = drivenKm(value)
            val left = destinationKm(toStop || shaped, km, routeKm, driven)
            refreshHistory()
            val ahead = if (preview) PREVIEW_ESTIMATE else left?.let {
                // To a waypoint, the minutes and the charge are not the destination's.
                runCatching { roadAhead.estimate(value, it, guidance.takeUnless { toStop || shaped }) }.getOrNull()
            }
            val settings = VehicleSettings.read(context)
            val home = if (preview || routeKm != null || left == null) null else DestinationFavorites.home(context)
            val guess = if (preview) true else home?.let { homeGuess.update(left ?: 0.0, straightKm(value, it)) }
            onUi {
                remainingKm = left
                estimate = ahead
                guessedHome = guess
                reservePercent = when {
                    // Guidance alone does not say whether a charger waits at the end.
                    routeKm == null -> if (guess == true) settings.homeReservePercent else settings.stopReservePercent
                    else -> settings.arrivingAt(extras.getBooleanExtra(EXTRA_HOME, false)).reservePercent
                }
                stopReservePercent = settings.stopReservePercent
                toStopKm = if (toStop) stopKmLeft(shaped, km, stopKm, driven) else null
                binding.splitDestination.visibility = if (left == null) View.VISIBLE else View.GONE
                binding.splitRoute.visibility = if (left == null) View.GONE else View.VISIBLE
                binding.splitRoute.text = smallUnits(when {
                    left == null -> context.getString(R.string.nav_split_no_guidance)
                    toStop -> context.getString(
                        R.string.nav_split_route_stop,
                        String.format(Locale.getDefault(), "%.0f", left),
                        toStopKm?.let { String.format(Locale.getDefault(), "%.1f", it) } ?: unavailable,
                    )
                    // With shape points the car's minutes are to the next one, not to the end.
                    minutes != null && !shaped -> context.getString(
                        R.string.nav_split_route_eta,
                        String.format(Locale.getDefault(), "%.1f", left),
                        minutes.toString(),
                        arrivalClock(minutes),
                    )
                    else -> context.getString(
                        R.string.nav_split_route,
                        String.format(Locale.getDefault(), "%.1f", left),
                        unavailable,
                    )
                })
                binding.splitRoad.text = road.orEmpty()
                renderReach(recorder()?.latest?.let(::seen))
            }
        }
    }

    private fun straightKm(value: EnergySnapshot, home: OrsGeocode.Place): Double? {
        val lat = value.latE2 ?: return null
        val lon = value.lonE2 ?: return null
        return RouteGeometry.distanceKm(lon / 100.0, lat / 100.0, home.longitude, home.latitude)
    }

    /** The clock time the car's minutes left come to, in the head unit's own 12/24 h format. */
    private fun arrivalClock(minutes: Int): String =
        DateFormat.getTimeFormat(context).format(Date(System.currentTimeMillis() + minutes * 60_000L))

    /**
     * Distance driven since the companion opened, which is the tap.
     *
     * shortcut: a trip that ends and restarts mid-route resets the count, so the destination reads
     * further than it is; the adapter's odometer would survive that, at a whole kilometre per step.
     */
    private fun drivenKm(value: EnergySnapshot): Double {
        val trip = EnergyTripSession.current(value.timestampMs)?.recordedDistanceKm ?: 0.0
        val baseline = drivenBaselineKm ?: trip.also { drivenBaselineKm = it }
        return (trip - baseline).coerceAtLeast(0.0)
    }

    /** A drive saved while the companion is up is part of the journey, and maybe of a known road. */
    private fun refreshHistory() {
        val revision = recorder()?.historyRevision ?: return
        if (historyRevision != null && historyRevision != revision) {
            consumption.invalidate()
            roadAhead.invalidate()
        }
        historyRevision = revision
    }

    /** The trip's share of the charge on the bar, and what is left of the range and charge on arriving. */
    private fun renderReach(value: EnergySnapshot?) {
        val rangeKm = value?.rangeKm?.toDouble()
        val soc = value?.socPercent?.toDouble()
        val km = remainingKm
        val road = estimate
        // The road's own cost where something knows it, else the car's range, spread evenly.
        val arrival = if (km == null || soc == null) null
        else road?.let { soc - it.rate.percentPerKm * km } ?: rangeKm?.takeIf { it > 0.0 }?.let { arrivalSoc(soc, it, km) }
        if (km == null || soc == null || soc <= 0.0 || arrival == null) {
            binding.splitReach.show(emptyList())
            binding.splitMargin.text = ""
            binding.splitMargin.visibility = View.GONE
            return
        }
        // A planned stop ends this leg: what matters is the charge left there, not past it.
        val stopKm = toStopKm?.takeIf { it < km - SAME_PLACE_KM }
        val atEnd = if (stopKm == null) arrival else soc - (soc - arrival) / km * stopKm
        val short = atEnd < 0.0
        val color = reachColor(atEnd, if (stopKm == null) reservePercent else stopReservePercent)
        binding.splitReach.show(
            listOf(
                BarGaugeView.Span(0f, (1.0 - atEnd / soc).toFloat(), color),
            ),
        )
        binding.splitMargin.visibility = View.VISIBLE
        val percent = String.format(Locale.getDefault(), "%.0f", atEnd)
        val line = when {
            short -> context.getString(R.string.nav_split_margin_short)
            stopKm != null -> context.getString(R.string.nav_split_margin_stop, percent)
            road?.source == RoadAhead.Source.KNOWN_ROAD -> context.getString(R.string.nav_split_margin_known, percent)
            road?.source == RoadAhead.Source.PHONE -> context.getString(R.string.nav_split_margin_phone, percent)
            else -> context.getString(
                R.string.nav_split_margin,
                rangeKm?.let { String.format(Locale.getDefault(), "%.0f", it * arrival / soc) }
                    ?: context.getString(R.string.value_unavailable),
                percent,
            )
        }
        val guess = guessedHome
        binding.splitMargin.text = if (guess == null) line else line + " \u00b7 " +
            context.getString(if (guess) R.string.nav_split_end_home else R.string.nav_split_end_charger)
        // The whole block, not the one line: a target the driver can hit.
        val block = binding.splitMargin.parent as View
        if (guess == null) {
            block.setOnClickListener(null)
            block.isClickable = false
        } else {
            block.setOnClickListener {
                homeGuess.say(!guess)
                guidanceReadAtMs = 0L
                recorder()?.latest?.let(::render)
            }
        }
    }

    /**
     * The last kilometres as the trip screen draws them: the line is the glance, the average the
     * figure. [RecentConsumption] is shared with the energy dashboard.
     */
    private fun renderConsumption(value: EnergySnapshot) {
        if (value.timestampMs - traceReadAtMs < TRACE_REFRESH_MS) return
        traceReadAtMs = value.timestampMs
        worker.execute {
            refreshHistory()
            val recent = consumption.read(value.timestampMs)
            val journey = if (preview) emptyList()
            else runCatching { roadAhead.journey(value.timestampMs) }.getOrDefault(emptyList())
            val wholeKwh = if (preview) PREVIEW_TRIP_KWH
            else TripOverview.totals(journey.map { it.summary }).consumptionKwhPer100Km
            val wholeEco = if (preview) PREVIEW_TRIP_ECO
            else recorder()?.eco?.whole(journey, value.outsideTempCelsius)?.total
            onUi {
                val none = context.getString(R.string.value_unavailable)
                binding.splitConsumptionTrip.text = context.getString(
                    R.string.nav_split_trip,
                    wholeKwh?.let { String.format(Locale.getDefault(), "%.1f", it) } ?: none,
                )
                binding.splitEcoTrip.text = context.getString(R.string.nav_split_trip, wholeEco?.toString() ?: none)
                val average = recent.consumptionKwhPer100Km
                val reference = recent.referenceKwhPer100Km
                binding.splitArc.show(
                    average,
                    reference,
                    arcScale(average, reference),
                    if (average != null && average > reference) R.color.ev_warn else R.color.ev_accent,
                )
                binding.splitConsumption.text = average
                    ?.let { String.format(Locale.getDefault(), "%.1f", it) }
                    ?: context.getString(R.string.value_unavailable)
                binding.splitArc.contentDescription = average
                    ?.let { context.getString(R.string.nav_split_consumption_value, it) }
                binding.splitConsumptionSpan.text = if (recent.consumptionKwhPer100Km == null) {
                    ""
                } else {
                    context.getString(R.string.nav_split_consumption_span, recent.coveredKm)
                }
            }
        }
    }

    /** Twice the reference, or more when the average runs past it: the tick sits mid-arc. */
    private fun arcScale(average: Double?, reference: Double): Double {
        val top = maxOf(reference * 2.0, (average ?: 0.0) * 1.2)
        return kotlin.math.ceil(top / ARC_STEP) * ARC_STEP
    }

    /** CP-093's score, live, over the same last kilometres as the consumption beside it. */
    private fun renderEco(value: EnergySnapshot) {
        // CP-097: fed on every frame, so a hard second is caught even before the score exists.
        val pulse = harsh.add(value.timestampMs, value.speedKmh)
        val eco = recorder()?.eco
        val recent = EnergyTripSession.current(value.timestampMs)?.let { eco?.recent(it) }
        if (preview) {
            val color = ecoColor(PREVIEW_ECO, false)
            binding.splitEcoRing.show(PREVIEW_ECO / PERCENT, PREVIEW_ECO.toString(), color, color)
            binding.splitEcoBand.setText(ecoBandRes(EcoBand.TYPICAL))
            return
        }
        if (eco == null || recent == null) {
            binding.splitEcoRing.show(null, context.getString(R.string.value_unavailable))
            binding.splitEcoBand.text = context.getString(R.string.nav_split_eco_waiting)
            return
        }
        val (score, verdict) = recent
        binding.splitEcoBand.text = eco.band(verdict)
        // The figure takes the arc's colour: the glance reads the score's level without the arc.
        val color = ecoColor(score.total, pulse != null)
        binding.splitEcoRing.show(score.total / PERCENT, score.total.toString(), color, color)
    }

    /**
     * One line and one bar per road other than [chosen], which the destination block already
     * shows; the bar's length is the road's time against the longest.
     */
    private fun renderRoads(roads: List<SplitRoad>, chosen: Int) {
        if (roads.size < 2) return
        val fastest = roads.minOf { it.minutes }
        val longest = roads.maxOf { it.minutes }.takeIf { it > 0.0 } ?: return
        val density = context.resources.displayMetrics.density
        roads.forEachIndexed { at, road ->
            if (at == chosen) return@forEachIndexed
            val delta = road.minutes - fastest
            val line = context.getString(
                R.string.route_choices_road,
                road.name,
                String.format(Locale.getDefault(), "%.0f", road.km),
                String.format(Locale.getDefault(), "%.0f", road.minutes),
                if (delta < 0.5) context.getString(R.string.route_choices_delta_fastest)
                else context.getString(R.string.route_choices_delta_slower, String.format(Locale.getDefault(), "%.0f", delta)),
            )
            binding.splitRoads.addView(
                TextView(context).apply {
                    setTextAppearance(R.style.Text_EV_Secondary)
                    text = if (road.chargeLow == null || road.chargeHigh == null) line else line + "\n" + context.getString(
                        R.string.nav_split_road_charge,
                        String.format(Locale.getDefault(), "%+.1f", road.chargeLow),
                        String.format(Locale.getDefault(), "%+.1f", road.chargeHigh),
                    )
                    setPadding(0, (SPACING_DP * density).toInt(), 0, 0)
                },
            )
            binding.splitRoads.addView(
                BarGaugeView(context).apply {
                    show(
                        listOf(
                            BarGaugeView.Span(
                                0f,
                                (road.minutes / longest).toFloat(),
                                R.color.ev_accent,
                                BarGaugeView.LIGHT,
                            ),
                        ),
                    )
                },
                LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, (ROAD_BAR_DP * density).toInt()),
            )
        }
        binding.splitRoads.visibility = View.VISIBLE
    }

    companion object {
        private const val GUIDANCE_REFRESH_MS = 5_000L
        private const val PERCENT = 100f
        private const val ARC_STEP = 5.0
        private const val ECO_WARN_BELOW = 50
        private const val ECO_GOOD_FROM = 70

        /** Green from [ECO_GOOD_FROM], orange under [ECO_WARN_BELOW], the accent between. */
        @ColorRes
        internal fun ecoColor(score: Int, harsh: Boolean): Int = when {
            // Red either way: a low score is already orange, and the cue must stand out from it.
            harsh -> R.color.ev_error
            score < ECO_WARN_BELOW -> R.color.ev_warn
            score >= ECO_GOOD_FROM -> R.color.ev_ok
            else -> R.color.ev_accent
        }
        /** Under this, the car's figure is to the destination, the stop being behind. */
        private const val SAME_PLACE_KM = 2.0

        /** Red when the car does not get there, orange when it gets there under the reserve. */
        @ColorRes
        internal fun reachColor(arrivalPercent: Double, reservePercent: Double): Int = when {
            arrivalPercent < 0.0 -> R.color.ev_error
            arrivalPercent < reservePercent -> R.color.ev_warn
            else -> R.color.ev_accent
        }
        private const val SPACING_DP = 8f
        private const val ROAD_BAR_DP = 8f
        private const val TRACE_REFRESH_MS = 10_000L

        private val PREVIEW_LEFT = RoadLeft(42.3, 37, "A64")
        private const val PREVIEW_SOC = 62f
        private const val PREVIEW_RANGE_KM = 190f
        private const val PREVIEW_ECO = 82
        private val PREVIEW_ESTIMATE = RoadAhead.Estimate(
            SocRate(0.31, 0.03, SocRate.Source.TRIP_HISTORY, 3), RoadAhead.Source.KNOWN_ROAD,
        )
        private const val PREVIEW_TRIP_KWH = 17.4
        private const val PREVIEW_TRIP_ECO = 78
        private val PREVIEW_ROADS = listOf(
            SplitRoad("A64", 42.3, 37.0, null, null),
            SplitRoad("D817", 39.8, 52.0, -2.0, -0.5),
        )

        private const val EXTRA_NAMES = "split.road.names"
        private const val EXTRA_KM = "split.road.km"
        private const val EXTRA_MINUTES = "split.road.minutes"
        private const val EXTRA_CHARGE_LOW = "split.road.charge_low"
        private const val EXTRA_CHARGE_HIGH = "split.road.charge_high"
        private const val EXTRA_CHOSEN = "split.road.chosen"
        private const val EXTRA_TO_STOP = "split.to_stop"
        private const val EXTRA_ROUTE_KM = "split.route_km"
        private const val EXTRA_SHAPED = "split.shaped"
        private const val EXTRA_STOP_KM = "split.stop_km"
        private const val EXTRA_HOME = "split.home"

        /**
         * Kilometres left to the destination.
         *
         * Without a waypoint the car's figure is it. With one — a stop or a shape point — the car
         * counts to that waypoint, so the destination is the planned road's length less what has
         * been driven.
         */
        internal fun destinationKm(viaWaypoint: Boolean, carKm: Double?, routeKm: Double?, drivenKm: Double): Double? =
            if (!viaWaypoint) carKm else routeKm?.let { (it - drivenKm).coerceAtLeast(0.0) }

        /**
         * Kilometres left to the charging stop. The car's figure when the stop is its next
         * waypoint; with shape points the next one may be a point on the road before it, so the
         * stop's place along the planned road less what has been driven.
         */
        internal fun stopKmLeft(shaped: Boolean, carKm: Double?, stopKm: Double?, drivenKm: Double): Double? =
            if (!shaped) carKm else stopKm?.let { (it - drivenKm).coerceAtLeast(0.0) }

        /**
         * The charge left on arriving, on the car's own range: the range is what the charge
         * drives, so the trip takes the same share of both.
         *
         * shortcut: linear in the car's estimate and zero at 0 %, so a buffer the car keeps below
         * its range or a hilly road shows here as error; the plan's arrival model would cover both.
         */
        internal fun arrivalSoc(socPercent: Double, rangeKm: Double, km: Double): Double =
            socPercent * (rangeKm - km) / rangeKm

        /** The companion's extras: the roads the plan offered and the one being driven. */
        fun intent(
            roads: List<SplitRoad>,
            chosen: Int,
            toStop: Boolean,
            routeKm: Double?,
            shaped: Boolean = false,
            stopKm: Double? = null,
            home: Boolean = false,
        ): Intent =
            Intent()
                .putExtra(EXTRA_HOME, home)
                .putExtra(EXTRA_TO_STOP, toStop)
                .putExtra(EXTRA_SHAPED, shaped)
                .putExtra(EXTRA_STOP_KM, stopKm ?: Double.NaN)
                .putExtra(EXTRA_ROUTE_KM, routeKm ?: Double.NaN)
                .putExtra(EXTRA_NAMES, roads.map { it.name }.toTypedArray())
                .putExtra(EXTRA_KM, roads.map { it.km }.toDoubleArray())
                .putExtra(EXTRA_MINUTES, roads.map { it.minutes }.toDoubleArray())
                // NaN stands for "no comparison": a bundle carries no nullable double array.
                .putExtra(EXTRA_CHARGE_LOW, roads.map { it.chargeLow ?: Double.NaN }.toDoubleArray())
                .putExtra(EXTRA_CHARGE_HIGH, roads.map { it.chargeHigh ?: Double.NaN }.toDoubleArray())
                .putExtra(EXTRA_CHOSEN, chosen)

        internal fun roads(intent: Intent): List<SplitRoad> {
            val names = intent.getStringArrayExtra(EXTRA_NAMES) ?: return emptyList()
            val km = intent.getDoubleArrayExtra(EXTRA_KM) ?: return emptyList()
            val minutes = intent.getDoubleArrayExtra(EXTRA_MINUTES) ?: return emptyList()
            val low = intent.getDoubleArrayExtra(EXTRA_CHARGE_LOW) ?: return emptyList()
            val high = intent.getDoubleArrayExtra(EXTRA_CHARGE_HIGH) ?: return emptyList()
            if (setOf(names.size, km.size, minutes.size, low.size, high.size).size != 1) return emptyList()
            return names.indices.map {
                SplitRoad(
                    names[it],
                    km[it],
                    minutes[it],
                    low[it].takeUnless(Double::isNaN),
                    high[it].takeUnless(Double::isNaN),
                )
            }
        }
    }
}

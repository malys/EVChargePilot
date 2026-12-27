package com.evsuite.chargepilot

import android.content.Context
import com.evsuite.hardware.FirmwareInfo
import com.evsuite.hardware.telemetry.EcoAdvice
import com.evsuite.hardware.telemetry.EcoDrivingMonitor
import com.evsuite.hardware.telemetry.EcoLever
import com.evsuite.hardware.telemetry.EcoScore
import com.evsuite.hardware.telemetry.EcoVerdict
import com.evsuite.hardware.telemetry.EnergySnapshot
import com.evsuite.hardware.telemetry.EnergyTripSession
import com.evsuite.hardware.telemetry.EnergyTripSummary
import com.evsuite.hardware.telemetry.Provenanced
import com.evsuite.hardware.telemetry.StoredTrip
import com.evsuite.hardware.telemetry.TripJoin
import com.evsuite.hardware.telemetry.UnavailableReason
import com.evsuite.hardware.telemetry.model.SocConsumptionFitResult
import com.evsuite.hardware.telemetry.model.SocConsumptionFitter
import com.evsuite.hardware.telemetry.model.SocConsumptionModel
import kotlin.math.roundToInt

/**
 * Whether this drive is a careful one, said on the energy screen and — if asked — out loud.
 *
 * **The physics is not here.** [EcoDrivingMonitor] holds all of it, in EVHardware, where CP-075
 * replays the same class over a finished track. This file is the app's half: the fit loaded off
 * the main thread, the once-a-gate recomputation, the sentences, and the voice.
 *
 * **The boundary this crosses, and the conditions.** CP-058 wrote that this app states facts and
 * gives no instructions. A coach gives advice, so CP-074 moved that line deliberately and narrowly:
 * every line is a consequence with a number in it and never an imperative, the advice is off until
 * the driver turns it on, the voice is off until they turn it on again, and nothing interrupts —
 * no dialog, no chime, no overlay, and the tile carries its meaning in words rather than colour.
 *
 * **The voice speaks changes, not minutes.** A coach that talks on a timer is a coach the driver
 * switches off in a week. It speaks when the advice becomes different advice, at most once per
 * [SPEAK_COOLDOWN_MS], and never while the car is stopped — a stationary car needs no cruising
 * speed and a passenger reading the screen is not being talked over.
 * The one spoken line a stopped car gets is the end-of-trip review, said once when the trip closes
 * in P ([EcoTripAdvice]); the speaking itself is [EcoVoice], the car's own voice first.
 */
class EcoCoach(context: Context) {

    private val app = context.applicationContext
    private val monitor = EcoDrivingMonitor()

    @Volatile
    private var model: SocConsumptionModel? = null

    @Volatile
    private var kwhPerSocPercent: Double? = null

    /** This drive as it stood every [RECOMPUTE_MS], the first one [RecentConsumption.WINDOW_KM] back. */
    private val marks = ArrayDeque<EnergyTripSummary>()
    private var recentVerdict = EcoVerdict(Provenanced.unavailable(UnavailableReason.MODEL_NOT_TRAINED))

    private var lastComputedAtMs = 0L
    private var verdict = EcoVerdict(Provenanced.unavailable(UnavailableReason.MODEL_NOT_TRAINED))

    private var spokenKey: String? = null
    private var lastSpokeAtMs = 0L

    /** Fits CP-052's model from the current bounded history. Call on a worker thread. */
    fun load(trips: List<StoredTrip>) {
        val fit = SocConsumptionFitter().fit(trips, FirmwareInfo.getGeneration())
        model = (fit as? SocConsumptionFitResult.Ready)?.model
        kwhPerSocPercent = scaleOf(trips)
    }

    /**
     * Feeds the frame and returns the verdict to draw.
     *
     * Every frame goes into the speed window — that is the measurement — and the verdict itself
     * is recomputed on [RECOMPUTE_MS], because a band that changes under the driver's eyes at
     * 1 Hz is a band nobody believes.
     */
    @Synchronized
    fun update(snapshot: EnergySnapshot): EcoVerdict {
        monitor.add(snapshot.timestampMs, snapshot.speedKmh)
        if (snapshot.timestampMs - lastComputedAtMs >= RECOMPUTE_MS) {
            lastComputedAtMs = snapshot.timestampMs
            val trip = EnergyTripSession.current(snapshot.timestampMs)
            verdict = monitor.verdict(
                model,
                trip,
                snapshot.outsideTempCelsius,
                kwhPerSocPercent = kwhPerSocPercent,
            )
            if (trip != null) {
                marks += trip
                while (marks.size > 1 && trip.distanceKm - marks[1].distanceKm >= RecentConsumption.WINDOW_KM) {
                    marks.removeFirst()
                }
                recentVerdict = monitor.verdict(
                    model, lastKm(trip), snapshot.outsideTempCelsius, kwhPerSocPercent = kwhPerSocPercent,
                )
            }
        }
        return verdict
    }

    /** The end of [trip] the consumption gauge covers, or all of it while it is shorter. */
    private fun lastKm(trip: EnergyTripSummary): EnergyTripSummary = marks.firstOrNull()
        ?.takeIf { trip.distanceKm - it.distanceKm >= RecentConsumption.WINDOW_KM }
        ?.let(trip::since) ?: trip

    /** How the last kilometres of [trip] were driven: what the gauge shows while driving. */
    @Synchronized
    fun recent(trip: EnergyTripSummary): Pair<EcoScore, EcoVerdict>? =
        EcoScore.of(lastKm(trip), recentVerdict)?.let { it to recentVerdict }

    /** How a whole journey was driven, the drives a short stop paused taken as one. */
    fun whole(journey: List<StoredTrip>, outsideTempCelsius: Float?): EcoScore? {
        val trip = journey.map { it.copy(samples = null) }.reduceOrNull(TripJoin::join)?.summary ?: return null
        return EcoScore.of(
            trip,
            EcoDrivingMonitor().verdict(model, trip, outsideTempCelsius, kwhPerSocPercent = kwhPerSocPercent),
        )
    }

    /** The trip ended: the next drive is judged on its own, not on the last one's window. */
    @Synchronized
    fun reset() {
        monitor.reset()
        marks.clear()
        lastComputedAtMs = 0L
        verdict = EcoVerdict(Provenanced.unavailable(UnavailableReason.MODEL_NOT_TRAINED))
        recentVerdict = verdict
        spokenKey = null
    }

    /** The band, as a word. An em dash when the model refused, never a cheerful default. */
    fun band(verdict: EcoVerdict): String {
        val band = verdict.band.value ?: return DASH
        return app.getString(ecoBandRes(band))
    }

    /** How far off the expectation, signed, under the band word. */
    fun delta(verdict: EcoVerdict): String {
        val delta = verdict.deltaPercent ?: return DASH
        return app.getString(R.string.eco_delta, delta.roundToInt())
    }

    /**
     * The advice sentence, or null when the driver never asked for one or no lever applies.
     *
     * A driver who turned the switch on and reads nothing cannot tell an app with no advice from
     * an app that ignored the switch, so the enabled-but-silent case still shows something —
     * CP-084: the smoothness gauge, drawn from [harshShare], instead of a sentence about having
     * nothing to say.
     */
    @Synchronized
    fun line(verdict: EcoVerdict): String? {
        if (!adviceEnabled(app)) return null
        return verdict.advice?.let(::sentence)
    }

    /** The share of harsh acceleration the gauge draws; null before a minute of movement. */
    @Synchronized
    fun harshShare(): Double? = monitor.harshSharePercent()

    /**
     * Says the line when the advice has become different advice.
     *
     * Different advice, not a different sentence: the speeds in the sentence are a three-minute
     * mean, so on a motorway they drift by a km/h or two every recompute and the old text test
     * let the voice repeat the same advice at every cooldown (owner, long trip 2026-12-21).
     *
     * It speaks advice and nothing else: the waiting line [line] draws is there to be read, and
     * a voice announcing that it has nothing to announce is the coach drivers switch off.
     *
     * @param speedKmh the car's own speed, re-read here rather than trusted from the verdict:
     *   the gate is "the car is moving", and it is checked at the moment of speaking.
     */
    @Synchronized
    fun speak(verdict: EcoVerdict, speedKmh: Float?, nowMs: Long) {
        val advice = verdict.advice ?: return
        val line = sentence(advice, spoken = true)
        if (line == null || !voiceEnabled(app) || !adviceEnabled(app)) return
        if (speedKmh == null || speedKmh <= MOVING_KMH) return
        val key = spokenKey(advice)
        if (key == spokenKey || nowMs - lastSpokeAtMs < SPEAK_COOLDOWN_MS) return
        spokenKey = key
        lastSpokeAtMs = nowMs
        EcoVoice.say(app, line, EcoVoice.Origin.COACH)
    }

    /**
     * Consequence with a number in it. No imperative is written here, in any language.
     * [spoken] picks the few-word form: a driver takes in a short line, not a sentence.
     */
    private fun sentence(advice: EcoAdvice, spoken: Boolean = false): String? {
        return when (advice.lever) {
            EcoLever.CRUISE_SPEED -> app.getString(
                if (spoken) R.string.eco_voice_cruise else R.string.eco_advice_cruise,
                advice.toSpeedKmh?.roundToInt() ?: return null,
                advice.fromSpeedKmh?.roundToInt() ?: return null,
                advice.savingPercent?.roundToInt() ?: return null,
            )
            EcoLever.STEADINESS -> app.getString(
                if (spoken) R.string.eco_voice_steadiness else R.string.eco_advice_steadiness,
                advice.harshSharePercent?.roundToInt() ?: return null,
            )
        }
    }

    companion object {
        /** A trip is recording or it is not; the tile has nothing to say about a parked car. */
        private const val MOVING_KMH = 1f

        /** The drift line's cadence, for the same reason: a figure that moves is a figure ignored. */
        private const val RECOMPUTE_MS = 30_000L

        /**
         * Ten minutes between two spoken lines, however often the advice changes. Two minutes
         * was too talkative on a long trip (owner, 2026-12-21). A calibration knob.
         */
        private const val SPEAK_COOLDOWN_MS = 600_000L

        /** The cruise advice counts as new only when its proposed speed moves by this step. */
        private const val SPOKEN_SPEED_STEP_KMH = 10.0

        /**
         * What the voice compares to decide the advice changed: the lever and, for a cruise, the
         * proposed speed rounded to [SPOKEN_SPEED_STEP_KMH]. The saving is left out on purpose:
         * it moves with the mean speed and the temperature, and is not new advice.
         */
        fun spokenKey(advice: EcoAdvice): String = when (advice.lever) {
            EcoLever.CRUISE_SPEED ->
                "cruise:" + ((advice.toSpeedKmh ?: 0.0) / SPOKEN_SPEED_STEP_KMH).roundToInt()
            EcoLever.STEADINESS -> "steadiness"
        }

        private const val DASH = "—"

        private const val PREFERENCES = "eco_coach"
        private const val PREF_ADVICE = "advice_enabled"
        private const val PREF_VOICE = "voice_enabled"

        /**
         * How far the Energy page leans towards the warning colour: nothing up to half the
         * advice mark, all the way at twice it. A ramp rather than a switch, so the page warms
         * as the driving hardens instead of flipping on one sample; null (not a minute of
         * movement yet) is no tint, never a guess.
         */
        fun harshTint(share: Double?): Float {
            val mark = EcoDrivingMonitor.MIN_HARSH_SHARE_PERCENT
            share ?: return 0f
            return ((share - mark / 2) / (mark * 1.5)).coerceIn(0.0, 1.0).toFloat()
        }

        fun adviceEnabled(context: Context): Boolean =
            prefs(context).getBoolean(PREF_ADVICE, EcoCoachDefaults.ADVICE_ENABLED)

        fun voiceEnabled(context: Context): Boolean = prefs(context).getBoolean(PREF_VOICE, false)

        fun storeAdviceEnabled(context: Context, enabled: Boolean) =
            prefs(context).edit().putBoolean(PREF_ADVICE, enabled).apply()

        fun storeVoiceEnabled(context: Context, enabled: Boolean) =
            prefs(context).edit().putBoolean(PREF_VOICE, enabled).apply()

        private fun prefs(context: Context) = context.applicationContext
            .getSharedPreferences(PREFERENCES, Context.MODE_PRIVATE)
    }
}

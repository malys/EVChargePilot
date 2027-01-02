package com.evsuite.chargepilot

import android.annotation.SuppressLint
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.content.pm.ServiceInfo
import android.content.res.Configuration
import android.os.Binder
import android.os.Handler
import android.os.IBinder
import android.os.LocaleList
import android.os.Looper
import androidx.appcompat.app.AppCompatDelegate
import androidx.core.app.NotificationCompat
import androidx.core.app.ServiceCompat
import androidx.core.content.ContextCompat
import com.evsuite.chargepilot.route.LocationSource
import com.evsuite.hardware.AppLogger
import com.evsuite.hardware.EVHardware
import com.evsuite.hardware.telemetry.BatteryLedgerRecorder
import com.evsuite.hardware.telemetry.BatteryLedgerStore
import com.evsuite.hardware.telemetry.EcoScore
import com.evsuite.hardware.telemetry.EnergySnapshot
import com.evsuite.hardware.telemetry.EnergyTelemetryReader
import com.evsuite.hardware.telemetry.EnergyTripHistoryStore
import com.evsuite.hardware.telemetry.EnergyTripSession
import com.evsuite.hardware.telemetry.KnownRouteStore
import com.evsuite.hardware.telemetry.StoredTrip
import com.evsuite.hardware.telemetry.TripDetector
import java.io.File
import java.util.Locale
import java.util.concurrent.Executors
import java.util.concurrent.ScheduledFuture
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

/**
 * Owns the sampler, so a trip survives the driver looking at something else.
 *
 * Recording used to live in the activity: sampling ran between `onStart` and `onStop`, and
 * switching to the media app for ten minutes left a hole in the middle of the drive. The
 * trip accumulator refuses to integrate across a gap longer than five seconds — correctly,
 * since it has no idea what the car did in between — so the trip came back with its distance
 * and energy quietly missing the part where the driver was not watching. A log that only
 * works while you stare at it is not a log.
 *
 * The service samples whenever something needs it: while a dashboard is bound, while a trip
 * is recording, or while automatic detection is enabled. Automatic monitoring keeps only the
 * latest sample in memory; it does not write to disk until a completed trip is stored. When no
 * consumer remains it stops itself, because background reads with no purpose waste resources.
 */
class TripRecordingService : Service() {

    /** Delivered on the main thread, so a listener can render without hopping again. */
    fun interface Listener {
        fun onSample(snapshot: EnergySnapshot)
    }

    inner class LocalBinder : Binder() {
        val service: TripRecordingService get() = this@TripRecordingService
    }

    private val binder = LocalBinder()
    private val main = Handler(Looper.getMainLooper())
    private val sampler = Executors.newSingleThreadScheduledExecutor { runnable ->
        Thread(runnable, "chargepilot-sampler")
    }
    private lateinit var reader: EnergyTelemetryReader
    private lateinit var tripStore: EnergyTripHistoryStore
    private lateinit var tripDrivers: TripDriverStore
    private lateinit var batteryLedger: BatteryLedgerRecorder
    private lateinit var batteryAdvisor: BatteryAdvisor

    /**
     * CP-083: the coach lives here, not in the dashboard. In the activity it stopped hearing the
     * car the moment the map came to the front, and a companion that falls silent behind the
     * navigation is no companion. The dashboard draws what this one computed.
     */
    lateinit var eco: EcoCoach
        private set
    private val detector = TripDetector()
    private val pendingHistoryWrites = AtomicInteger()
    private val historyRevisionCounter = AtomicInteger()
    private val batteryRevisionCounter = AtomicInteger()
    private val missingSpeedSamples = AtomicInteger()

    private var samplingTask: ScheduledFuture<*>? = null
    @Volatile private var boundClients = 0
    private var listenerOwner: Any? = null
    private var listener: Listener? = null
    private var samplesSinceNotification = 0
    @Volatile var automaticDetectionEnabled: Boolean = true
        private set
    @Volatile private var automaticMonitoringSuspended = false

    @Volatile private var latestSnapshot: EnergySnapshot? = null

    /** The last reading, for a client that binds mid-drive and needs something to draw now. */
    val latest: EnergySnapshot? get() = latestSnapshot

    val isRecording: Boolean get() = EnergyTripSession.isRecording
    val isAutomaticMonitorSuspended: Boolean get() = automaticMonitoringSuspended
    val missingSpeedSampleCount: Int get() = missingSpeedSamples.get()
    val boundClientCount: Int get() = boundClients
    val pendingHistoryWriteCount: Int get() = pendingHistoryWrites.get()
    val historyRevision: Int get() = historyRevisionCounter.get()
    val batteryRevision: Int get() = batteryRevisionCounter.get()

    override fun onCreate() {
        super.onCreate()
        reader = EnergyTelemetryReader(applicationContext)
        tripStore = EnergyTripHistoryStore(File(filesDir, "trips.json"))
        tripDrivers = TripDriverStore(File(filesDir, TripDriverStore.FILE_NAME))
        batteryLedger = BatteryLedgerRecorder(
            BatteryLedgerStore(File(filesDir, BatteryLedgerStore.FILE_NAME))
        )
        batteryAdvisor = BatteryAdvisor(this, ::inAppLanguage)
        automaticDetectionEnabled = isAutomaticDetectionEnabled(this)
        eco = EcoCoach(this)
        sampler.execute {
            runCatching {
                val trips = tripStore.read()
                eco.load(trips)
                rememberRoads(trips)
            }.onFailure { AppLogger.w(TAG, "eco model load failed: ${it.message}") }
        }
        createNotificationChannel()
        AppLogger.i(TAG, "service created; automatic=$automaticDetectionEnabled")
    }

    override fun onBind(intent: Intent?): IBinder {
        boundClients++
        AppLogger.i(TAG, "client bound; clients=$boundClients")
        ensureSampling()
        return binder
    }

    /** True so a returning dashboard gets [onRebind] rather than a fresh [onBind]. */
    override fun onUnbind(intent: Intent?): Boolean {
        boundClients--
        AppLogger.i(TAG, "client unbound; clients=$boundClients")
        stopWhenNobodyNeedsIt()
        return true
    }

    override fun onRebind(intent: Intent?) {
        boundClients++
        AppLogger.i(TAG, "client rebound; clients=$boundClients")
        ensureSampling()
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            ACTION_START_TRIP -> startTrip()
            ACTION_MONITOR_AUTOMATIC -> setAutomaticDetectionEnabled(true)
        }
        // Not sticky: a restarted process has no accumulator and no samples, and resuming a
        // trip it cannot account for would produce a record with a hole in it.
        return START_NOT_STICKY
    }

    // Same lock as `ensureSampling`: the sampler's own thread can be starting a task while
    // this runs, and cancelling the handle it has not yet published cancels nothing.
    @Synchronized
    override fun onDestroy() {
        samplingTask?.cancel(false)
        samplingTask = null
        sampler.shutdownNow()
        LocationSource.untrack(this)
        AppLogger.i(TAG, "service destroyed")
        ValidationProbe.monitor(latestSnapshot) { "service destroyed" }
        super.onDestroy()
    }

    /** One visible screen owns delivery; a stopping predecessor cannot clear its successor. */
    fun setListener(owner: Any, listener: Listener) {
        listenerOwner = owner
        this.listener = listener
    }

    fun clearListener(owner: Any) {
        if (listenerOwner !== owner) return
        listenerOwner = null
        listener = null
    }

    val detectorState: TripDetector.State get() = detector.state

    fun setAutomaticDetectionEnabled(enabled: Boolean) {
        if (automaticDetectionEnabled == enabled) {
            if (enabled) startAutomaticMonitor()
            return
        }
        automaticDetectionEnabled = enabled
        AppLogger.i(TAG, "automatic detection changed; enabled=$enabled")
        if (enabled) {
            if (EnergyTripSession.isRecording) detector.markRecording() else detector.reset()
            startAutomaticMonitor()
        } else {
            detector.reset()
            automaticMonitoringSuspended = false
            missingSpeedSamples.set(0)
            if (EnergyTripSession.isRecording) {
                updateNotification()
            } else {
                ServiceCompat.stopForeground(this, ServiceCompat.STOP_FOREGROUND_REMOVE)
                stopWhenNobodyNeedsIt()
            }
        }
    }

    /**
     * `startForegroundService` promised a notification within five seconds, so that promise is
     * kept before anything else can decide the trip cannot start — a service that returns from
     * `onStartCommand` without it is killed by the platform.
     *
     * The type mask is derived from what is actually held, never from what the manifest
     * declares: the two-argument `startForeground` claims every declared type, and an unbacked
     * claim is a SecurityException in this service's own `onCreate`.
     */
    private fun startTrip() {
        ServiceCompat.startForeground(
            this, NOTIFICATION_ID, notification(forceRecording = true), foregroundTypes()
        )
        val sample = latestSnapshot
        if (sample == null) {
            AppLogger.w(TAG, "trip start ignored: no vehicle sample yet")
            if (!automaticDetectionEnabled) {
                ServiceCompat.stopForeground(this, ServiceCompat.STOP_FOREGROUND_REMOVE)
            } else {
                updateNotification()
            }
            stopWhenNobodyNeedsIt()
            return
        }
        beginTrip(sample)
    }

    private fun beginTrip(sample: EnergySnapshot) {
        if (!EnergyTripSession.isRecording) EnergyTripSession.start(sample)
        LocationSource.track(this)
        detector.markRecording()
        samplesSinceNotification = 0
        AppLogger.i(TAG, "trip recording started; sample_epoch_ms=${sample.timestampMs}")
        // CP-080: without it the journal shows a drive's odometer move and no trip, and cannot
        // say whether the trip never started or started and died before its end.
        ValidationProbe.monitor(sample) { "trip start" }
        ensureSampling()
        updateNotification()
    }

    /** Called through the binder: the dashboard is on screen whenever a trip can be stopped. */
    fun stopTrip(onSaved: (() -> Unit)? = null) = finishTrip(false, onSaved)

    private fun stopAutomaticTrip() = finishTrip(true, null)

    private fun finishTrip(automaticallyDetected: Boolean, onSaved: (() -> Unit)?) {
        val endedAt = latestSnapshot?.timestampMs ?: System.currentTimeMillis()
        val recorded = EnergyTripSession.stop(endedAt)
        LocationSource.untrack(this)
        detector.reset()
        // The next drive is judged on its own window, not on the one that just ended.
        eco.reset()
        if (!automaticDetectionEnabled) {
            ServiceCompat.stopForeground(this, ServiceCompat.STOP_FOREGROUND_REMOVE)
        }
        if (recorded == null) {
            ValidationProbe.monitor(latestSnapshot) {
                "trip end automatic=$automaticallyDetected nothing recorded"
            }
            if (automaticDetectionEnabled) updateNotification()
            stopWhenNobodyNeedsIt()
            return
        }
        TripAverageEvidence.record(recorded.summary)
        if (!AutomaticTripRetention.shouldStore(automaticallyDetected, recorded.summary)) {
            ValidationProbe.monitor(latestSnapshot) {
                "trip end automatic=$automaticallyDetected " +
                    "km=${recorded.summary.recordedDistanceKm} stored=false " +
                    "historyRevision=${historyRevisionCounter.get()}"
            }
            AppLogger.i(
                TAG,
                "automatic trip not stored; distance_km=${recorded.summary.recordedDistanceKm}",
            )
            updateNotification()
            stopWhenNobodyNeedsIt()
            return
        }
        // Appending rewrites the history file, and the tap that triggers it arrives on the main
        // thread, so the write goes to the sampler's thread — which has nothing else to do
        // between two one-second reads. Shutting the service down waits for that write: this
        // service stops itself the moment nobody needs it, and a stopSelf() racing the append
        // would drop the trip the driver just finished.
        pendingHistoryWrites.incrementAndGet()
        runCatching {
            sampler.execute {
                // A stop of a few minutes with no charge in it rejoins the drive it paused:
                // the head unit is off ten seconds after P, so the trip had to be saved there.
                // Never across a Trip A reset, or the drive leaves the count it began in.
                val tripAFromMs = getSharedPreferences(TripHistoryActivity.OVERVIEW_FILE, MODE_PRIVATE)
                    .getLong(TripHistoryActivity.KEY_TRIP_A, 0L)
                val storedStartMs = runCatching {
                    tripStore.appendOrJoin(recorded.summary, recorded.samples, tripAFromMs)
                }.onFailure {
                    AppLogger.w(TAG, "trip history write failed: ${it.message}")
                }.getOrNull()
                val saved = storedStartMs != null
                if (saved && storedStartMs != recorded.summary.startedAtMs) {
                    AppLogger.i(TAG, "trip joined onto the one started at $storedStartMs")
                }
                if (!saved) AppLogger.w(TAG, "trip history could not be saved")
                if (saved) {
                    // CP-098: before the advice, so its score compares this driver with themselves.
                    runCatching {
                        val driver = DriverSource.forTrip(
                            this@TripRecordingService,
                            recorded.summary.startedAtMs,
                            recorded.summary.endedAtMs,
                        )
                        tripDrivers.attributeSaved(
                            checkNotNull(storedStartMs),
                            joined = storedStartMs != recorded.summary.startedAtMs,
                            driver = driver,
                        )
                    }.onFailure { AppLogger.w(TAG, "trip driver not filed: ${it.message}") }
                    runCatching {
                        val trips = tripStore.read()
                        val evidence = trips.firstNotNullOfOrNull {
                            it.summary.batteryPowerEvidence
                        }
                        LocalEnergyModel.loadOrTrain(filesDir, trips, evidence)
                        eco.load(trips)
                        rememberRoads(trips)
                    }.onFailure {
                        AppLogger.w(TAG, "local energy model refresh failed: ${it.message}")
                    }
                    historyRevisionCounter.incrementAndGet()
                    // A join re-closes a drive that was already advised. A creep across the car
                    // park (19 m on 2026-10-29, 9 min after the drive) said the same line twice.
                    val joined = storedStartMs != recorded.summary.startedAtMs
                    val leg = recorded.summary.recordedDistanceKm ?: 0.0
                    if (!joined || leg >= EcoScore.MIN_DISTANCE_KM) {
                        runCatching { speakTripAdvice(checkNotNull(storedStartMs)) }
                            .onFailure { AppLogger.w(TAG, "trip advice failed: ${it.message}") }
                    }
                    AppLogger.i(
                        TAG,
                        "trip recording saved; started_epoch_ms=${recorded.summary.startedAtMs}; " +
                            "ended_epoch_ms=${recorded.summary.endedAtMs}",
                    )
                }
                ValidationProbe.monitor(latestSnapshot) {
                    "trip end automatic=$automaticallyDetected " +
                        "km=${recorded.summary.recordedDistanceKm} stored=true saved=$saved " +
                        "historyRevision=${historyRevisionCounter.get()}"
                }
                pendingHistoryWrites.decrementAndGet()
                main.post {
                    runCatching { onSaved?.invoke() }
                        .onFailure { AppLogger.w(TAG, "trip saved callback failed: ${it.message}") }
                    if (automaticDetectionEnabled) updateNotification()
                    stopWhenNobodyNeedsIt()
                }
            }
        }.onFailure {
            pendingHistoryWrites.decrementAndGet()
            AppLogger.w(TAG, "trip history write could not be scheduled: ${it.message}")
            stopWhenNobodyNeedsIt()
        }
    }

    /**
     * The trip just closed in P: say what it cost against the driver's own average, and what
     * would have made it cheaper. Once per trip, only when the advice switch is on, and only
     * with the car stopped. The line goes to the advice history; it is spoken — the one spoken
     * line a parked car gets — only when the voice switch is on too. Runs on the sampler thread.
     */
    private fun speakTripAdvice(startedAtMs: Long) {
        if (!EcoCoach.adviceEnabled(this)) return
        val speed = latestSnapshot?.speedKmh
        if (speed != null && speed > STOPPED_KMH) return
        val trips = tripStore.read()
        val trip = trips.firstOrNull { it.summary.startedAtMs == startedAtMs } ?: return
        // The mode the car is parked in is the mode it was driven in, unless changed at a stop.
        val mode = runCatching { EVHardware.getDriveMode() }.getOrNull()
        val advice = EcoTripAdvice.advise(trip, reviewTrip(filesDir, trips, trip), mode)
        val text = EcoAdviceText(inAppLanguage())
        // CP-098: a known driver is scored against their own trips; an unknown one against all.
        val drivers = tripDrivers.read()
        val driver = drivers[startedAtMs]
        val progress = runCatching {
            ecoProgress(trips, System.currentTimeMillis()) {
                driver == null || DriverAttribution.matches(drivers, it.summary.startedAtMs, driver)
            }
        }.getOrNull()
        // CP-090: the same voice, gate and journal carry the pack-stress clause.
        val line = listOfNotNull(
            progress?.let(text::scoreLine),
            text.spoken(advice, scored = progress?.score != null),
            text.stress(trip.samples.orEmpty()),
        ).joinToString(" ")
        // CP-087: kept whether or not it is said out loud.
        batteryAdvisor.record(AdviceKind.TRIP_END, line, trip.summary.endedAtMs)
        // Spoken short: headline and one lever; the stress clause stays in the journal.
        val voice = text.voice(advice, progress)
        if (EcoCoach.voiceEnabled(this) && voice.isNotEmpty()) {
            EcoVoice.say(this, voice, EcoVoice.Origin.TRIP_END)
        }
    }

    /**
     * CP-077's language, which AppCompat applies to activities only: a service keeps the head
     * unit's, and the line would be written in one language and read in another.
     */
    private fun inAppLanguage(): Context {
        val locales = AppCompatDelegate.getApplicationLocales()
        if (locales.isEmpty) return this
        val config = Configuration(resources.configuration)
        config.setLocales(LocaleList.forLanguageTags(locales.toLanguageTags()))
        return createConfigurationContext(config)
    }

    // Reached from both threads — the binder callbacks arrive on the main one, and automatic
    // detection starts a trip from inside `sample()` on the sampler's own. Unsynchronised, two
    // callers could each find no task and schedule one, leaving the vehicle read at 2 Hz with
    // one handle to cancel.
    @Synchronized
    private fun ensureSampling() {
        if (samplingTask != null) return
        samplingTask = sampler.scheduleWithFixedDelay(::sample, 0L, 1L, TimeUnit.SECONDS)
        AppLogger.i(TAG, "telemetry sampler started; period_ms=1000")
    }

    /** Before the history drops their tracks: that file keeps them a few weeks. A count is logged, never a place. */
    private fun rememberRoads(trips: List<StoredTrip>) {
        val store = KnownRouteStore(File(filesDir, KnownRouteStore.FILE_NAME))
        if (store.remember(trips)) AppLogger.i(TAG, "known roads: ${store.read().size}")
    }

    /** The reading with the height and the coarse place the vehicle does not publish. */
    private fun located(value: EnergySnapshot): EnergySnapshot {
        val fix = LocationSource.tracked() ?: return value
        return value.copy(
            altitudeMetres = fix.altitudeMetres?.toFloat(),
            latE2 = RoadPricing.e2(fix.latitude),
            lonE2 = RoadPricing.e2(fix.longitude),
        )
    }

    /** Garage mode came on while this was running: the trip so far is saved, then it stops. */
    private fun enterGarageMode() {
        if (!automaticDetectionEnabled || !GarageMode.isOn(this)) return
        setAutomaticDetectionEnabled(false)
        if (EnergyTripSession.isRecording) stopAutomaticTrip()
    }

    private fun sample() {
        val garage = GarageMode.isOn(this)
        if (garage && automaticDetectionEnabled) main.post(::enterGarageMode)
        val read = runCatching { reader.read() }
            .onFailure { AppLogger.w(TAG, "telemetry sample failed: ${it.message}") }
            .getOrNull()
        if (read == null) {
            if (automaticDetectionEnabled) updateAutomaticMonitorAvailability(null)
            return
        }
        // The power reading is kept even where no drive has yet proven the property. What
        // stops a model from training on it is the evidence stamped on the trip summary,
        // which stays null until CP-003 says otherwise; stripping the number here only
        // blanked the screen, and left the driver with three empty energy tiles instead.
        val value = located(read)
        latestSnapshot = value
        EnergyTripSession.add(value)
        // Every sample, whoever is on screen: the verdict is recomputed on the coach's own
        // cadence, and it speaks only when the advice changes. An exception thrown here would
        // stop the fixed-delay schedule for good, so it is caught like its neighbours.
        runCatching {
            val verdict = eco.update(value)
            DashboardFrame.publish(verdict)
            eco.speak(verdict, value.speedKmh, value.timestampMs)
        }.onFailure { AppLogger.w(TAG, "eco coach failed: ${it.message}") }
        // The battery ledger spans what trips cannot: the parking, the overnight standing and
        // the charge that happens between two drives, which is where a health estimate's
        // windows begin and end. It writes only when the sample earned an entry — a point of
        // charge, a change of charging state, or a quarter of an hour — so this costs one
        // comparison on all the other samples. It runs on the sampler thread, which is the
        // thread that already owns this file's neighbours.
        val batteryEntryWritten = runCatching { batteryLedger.observe(value) }
            .onFailure { AppLogger.w(TAG, "battery ledger write failed: ${it.message}") }
            .getOrDefault(false)
        if (batteryEntryWritten) {
            if (ChargeLearningDefaults.AUTO_REFRESH) {
                runCatching {
                    val settings = VehicleSettings.read(this)
                    LocalBatteryLearning.refresh(
                        filesDir,
                        settings.usableCapacityKwhWhenNew,
                        value.timestampMs,
                    )
                }.onFailure {
                    AppLogger.w(TAG, "battery learning refresh failed: ${it.message}")
                }
            }
            val revision = batteryRevisionCounter.incrementAndGet()
            ValidationProbe.monitor(value) {
                "ledger entry soc=${value.socPercent} charging=${value.chargingStatus} " +
                    "revision=$revision"
            }
        }
        // CP-087. The daily digest and the parked notification; both cost one comparison on
        // every other sample.
        batteryAdvisor.onSample(value)
        // CP-055: once every validation question has answered, ask the parked driver to export.
        EvidenceCaptureHook.onSample(this, ::inAppLanguage, value)
        if (automaticDetectionEnabled && !garage) {
            updateAutomaticMonitorAvailability(value)
            val previousState = detector.state
            val result = detector.add(value)
            when (result.event) {
                TripDetector.Event.START -> beginTrip(value)
                TripDetector.Event.STOP -> stopAutomaticTrip()
                null -> Unit
            }
            if (result.event == null && result.state != previousState) {
                main.post { updateNotification() }
            }
        }
        if (EnergyTripSession.isRecording && ++samplesSinceNotification >= NOTIFICATION_SAMPLES) {
            samplesSinceNotification = 0
            main.post { updateNotification() }
        }
        main.post { listener?.onSample(value) }
        // A plan handed over leg by leg needs somewhere to be watched from, and this is already
        // a worker thread waking once a second with nothing else to do. Cheap when no chain is
        // armed, and it must not run on the main thread: the adapter's fan-out holds a lock.
        // An armed chain waits for the end of Garage mode.
        if (!garage) runCatching { NavLegs.tick() }
            .onFailure { AppLogger.w(TAG, "leg chain tick failed: ${it.message}") }
    }

    /** No dashboard, recording, or automatic monitor: sampling has no consumer to keep. */
    @Synchronized
    private fun stopWhenNobodyNeedsIt() {
        val automaticMonitorNeeded = automaticDetectionEnabled && !automaticMonitoringSuspended
        if (boundClients > 0 || EnergyTripSession.isRecording || automaticMonitorNeeded ||
            pendingHistoryWrites.get() > 0
        ) return
        samplingTask?.cancel(false)
        samplingTask = null
        AppLogger.i(TAG, "telemetry sampler stopped; no active consumer")
        ValidationProbe.monitor(latestSnapshot) {
            "service stopping itself, suspended=$automaticMonitoringSuspended"
        }
        stopSelf()
    }

    /**
     * Unsupported firmware must not leave a one-hertz foreground poll running indefinitely.
     * A bound dashboard still receives its normal samples; only idle background monitoring is
     * suspended, and opening the dashboard later performs one bounded retry.
     */
    private fun updateAutomaticMonitorAvailability(value: EnergySnapshot?) {
        if (EnergyTripSession.isRecording) {
            missingSpeedSamples.set(0)
            return
        }
        val speed = value?.speedKmh
        val usableSpeed = speed != null && speed.isFinite() && speed >= 0f
        if (usableSpeed) {
            missingSpeedSamples.set(0)
            if (automaticMonitoringSuspended) {
                automaticMonitoringSuspended = false
                main.post {
                    if (automaticDetectionEnabled && !EnergyTripSession.isRecording) {
                        startAutomaticMonitor()
                    }
                }
            }
            return
        }
        val missing = missingSpeedSamples.incrementAndGet()
        if (missing == MISSING_SPEED_SAMPLE_LIMIT) {
            automaticMonitoringSuspended = true
            AppLogger.w(TAG, "automatic trip monitor suspended: speed unavailable")
            ValidationProbe.monitor(value) {
                "monitor suspended: speed unavailable, missing=$missing"
            }
            main.post {
                ServiceCompat.stopForeground(this, ServiceCompat.STOP_FOREGROUND_REMOVE)
                stopWhenNobodyNeedsIt()
            }
        }
    }

    private fun foregroundTypes(): Int {
        val held = ContextCompat.checkSelfPermission(
            this, "android.permission.FOREGROUND_SERVICE_SPECIAL_USE"
        ) == PackageManager.PERMISSION_GRANTED
        return if (held) ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE else 0
    }

    /**
     * Lint asks for POST_NOTIFICATIONS here, and the app deliberately does not hold it. The
     * target head unit runs API 28, where that permission does not exist; declaring it without
     * ever requesting it on a screen the driver reaches would grant nothing and only widen the
     * manifest. On a platform that does enforce it and has not granted it, the notification is
     * dropped and the recording continues — a missing status line, not a missing trip.
     */
    @SuppressLint("NotificationPermission")
    private fun updateNotification() {
        if (!EnergyTripSession.isRecording && !automaticDetectionEnabled) return
        val manager = getSystemService(NotificationManager::class.java) ?: return
        manager.notify(NOTIFICATION_ID, notification())
    }

    private fun startAutomaticMonitor() {
        automaticMonitoringSuspended = false
        missingSpeedSamples.set(0)
        ValidationProbe.monitor(latestSnapshot) { "monitor started" }
        ServiceCompat.startForeground(this, NOTIFICATION_ID, notification(), foregroundTypes())
        ensureSampling()
    }

    private fun notification(forceRecording: Boolean = false): Notification {
        val recording = forceRecording || EnergyTripSession.isRecording
        val summary = EnergyTripSession.current(System.currentTimeMillis())
        val distance = summary?.distanceKm?.let {
            String.format(Locale.getDefault(), PATTERN_DISTANCE, it)
        }
        val intent = Intent(this, MainActivity::class.java)
            .addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP)
        val pending = android.app.PendingIntent.getActivity(
            this, 0, intent,
            android.app.PendingIntent.FLAG_UPDATE_CURRENT or
                android.app.PendingIntent.FLAG_IMMUTABLE,
        )
        return NotificationCompat.Builder(this, CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_launcher_monochrome)
            .setContentTitle(
                getString(
                    if (recording) R.string.notification_recording_title
                    else R.string.notification_automatic_title
                )
            )
            .setContentText(
                if (recording) {
                    distance?.let { getString(R.string.notification_recording_distance, it) }
                        ?: getString(R.string.notification_recording_waiting)
                } else {
                    getString(
                        when (detector.state) {
                            TripDetector.State.ARMED -> R.string.trip_automatic_confirming_motion
                            else -> R.string.trip_automatic_waiting
                        }
                    )
                }
            )
            .setContentIntent(pending)
            .setOngoing(true)
            .setShowWhen(false)
            // Low importance: it states that recording is running and asks for nothing. A
            // driver-facing interruption while the car is moving is not permitted.
            .setPriority(NotificationCompat.PRIORITY_LOW)
            .build()
    }

    private fun createNotificationChannel() {
        val manager = getSystemService(NotificationManager::class.java) ?: return
        val channel = NotificationChannel(
            CHANNEL_ID,
            getString(R.string.notification_channel_recording),
            NotificationManager.IMPORTANCE_LOW,
        ).apply {
            description = getString(R.string.notification_channel_recording_description)
            setShowBadge(false)
        }
        manager.createNotificationChannel(channel)
    }

    companion object {
        const val ACTION_START_TRIP = "com.evsuite.chargepilot.START_TRIP"
        const val ACTION_MONITOR_AUTOMATIC =
            "com.evsuite.chargepilot.MONITOR_AUTOMATIC_TRIPS"

        private const val TAG = "EVChargePilot"
        private const val CHANNEL_ID = "trip_recording"
        private const val NOTIFICATION_ID = 1
        private const val PREFERENCES = "trip_detection"
        private const val PREF_AUTOMATIC = "automatic_enabled"
        /** One notification update per ten samples: the text changes slowly, the sampler does not. */
        private const val NOTIFICATION_SAMPLES = 10
        /** Ten one-second misses allow startup settling, then end unsupported background polling. */
        private const val MISSING_SPEED_SAMPLE_LIMIT = 10
        /** The trip-end line is for a stopped car; the live coach owns a moving one. */
        private const val STOPPED_KMH = 1f

        /**
         * Starting is an intent rather than a binder call: it is what makes the service a
         * *started* service, which is what lets it outlive the dashboard that asked for it.
         */
        fun start(context: Context) {
            val intent = Intent(context, TripRecordingService::class.java)
                .setAction(ACTION_START_TRIP)
            ContextCompat.startForegroundService(context, intent)
        }

        fun monitorAutomaticTrips(context: Context) {
            val intent = Intent(context, TripRecordingService::class.java)
                .setAction(ACTION_MONITOR_AUTOMATIC)
            ContextCompat.startForegroundService(context, intent)
        }

        /** What the driver chose, held back while Garage mode is on. */
        fun isAutomaticDetectionEnabled(context: Context): Boolean =
            !GarageMode.isOn(context) && context.getSharedPreferences(PREFERENCES, Context.MODE_PRIVATE)
                .getBoolean(PREF_AUTOMATIC, true)

        fun storeAutomaticDetectionEnabled(context: Context, enabled: Boolean) {
            context.getSharedPreferences(PREFERENCES, Context.MODE_PRIVATE)
                .edit()
                .putBoolean(PREF_AUTOMATIC, enabled)
                .apply()
            // Asking for automatic trips is asking to leave Garage mode.
            if (enabled) GarageMode.set(context, false)
        }
    }
}

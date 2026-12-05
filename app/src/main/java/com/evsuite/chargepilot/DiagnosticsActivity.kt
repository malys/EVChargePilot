package com.evsuite.chargepilot

import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.ServiceConnection
import android.content.res.Configuration
import android.os.Build
import android.os.Bundle
import android.os.IBinder
import android.view.View
import android.view.WindowInsets
import android.widget.EditText
import android.widget.Toast
import androidx.appcompat.app.AlertDialog
import com.evsuite.chargepilot.databinding.ActivityDiagnosticsBinding
import com.evsuite.chargepilot.update.UpdateHook
import com.evsuite.hardware.saic.SaicTts
import com.evsuite.hardware.AppLogger
import com.evsuite.hardware.CarPropertyEvidence
import com.evsuite.hardware.EVHardware
import com.evsuite.hardware.FirmwareInfo
import com.evsuite.hardware.diag.CrashLogger
import com.evsuite.hardware.diag.DiagnosticInbox
import com.evsuite.hardware.telemetry.BatteryExposure
import com.evsuite.hardware.telemetry.BatteryDigestStore
import com.evsuite.hardware.telemetry.BatteryLedgerStore
import com.evsuite.hardware.telemetry.ChargeEnergyAnalyzer
import com.evsuite.hardware.telemetry.EnergySnapshot
import com.evsuite.hardware.telemetry.EnergyTripSession
import com.evsuite.hardware.telemetry.EnergyTripHistoryStore
import java.io.File
import java.util.concurrent.Executors

/**
 * The diagnostics report as a page of its own.
 *
 * It used to be a dialog raised from the dashboard, which cost the trip rail a permanent button
 * and hid a long report behind a scroll inside a scroll. As a page it is reachable from every
 * screen through the navigation bar, and the report has the room it always needed.
 *
 * The recorder is bound here for the same reason the dashboard binds it: binding is what makes
 * the service sample, and the export gate needs a speed reading no older than five seconds.
 */
class DiagnosticsActivity : PrimaryNavigationActivity() {
    override val primaryPage = PrimaryPage.DIAGNOSTICS

    private lateinit var binding: ActivityDiagnosticsBinding
    private lateinit var provenance: ProvenanceText

    /** Property probes, the crash file and the log tail are disk and binder work, never main. */
    private val background = Executors.newSingleThreadExecutor { runnable ->
        Thread(runnable, "chargepilot-diagnostics")
    }

    private var recorder: TripRecordingService? = null

    private val connection = object : ServiceConnection {
        override fun onServiceConnected(name: ComponentName?, service: IBinder?) {
            recorder = (service as? TripRecordingService.LocalBinder)?.service
            // The first report was built before the service answered; rebuild it now that the
            // [service] section has something to say.
            renderReport()
        }

        override fun onServiceDisconnected(name: ComponentName?) {
            recorder = null
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        binding = ActivityDiagnosticsBinding.inflate(layoutInflater)
        setContentView(binding.root)
        provenance = ProvenanceText(this)
        binding.diagnosticsExportAction.setOnClickListener { exportDiagnostics() }
        binding.diagnosticsSendAction.setOnClickListener { askInboxAddress() }
        binding.diagnosticsEvidenceAction.visibility =
            if (EvidenceCaptureHook.IS_SUPPORTED) View.VISIBLE else View.GONE
        binding.diagnosticsEvidenceAction.setOnClickListener { chooseEvidenceScenario() }
    }

    override fun onStart() {
        super.onStart()
        renderReport()
        bindService(
            Intent(this, TripRecordingService::class.java), connection, Context.BIND_AUTO_CREATE
        )
    }

    override fun onStop() {
        recorder = null
        unbindService(connection)
        super.onStop()
    }

    override fun onDestroy() {
        background.shutdownNow()
        super.onDestroy()
    }

    /** The report reads ten vehicle properties over binder and the crash file off disk. */
    private fun renderReport() {
        background.execute {
            val body = diagnosticsReport()
            runOnUiThread {
                if (isFinishing || isDestroyed) return@runOnUiThread
                binding.diagnosticsReport.text = body
            }
        }
    }

    /** Export remains a parked, explicit action; missing speed fails closed with a reason. */
    private fun exportDiagnostics() {
        if (showDiagnosticExportRefusal(diagnosticExportDecision(recorder?.latest))) return
        val appContext = applicationContext
        background.execute {
            val roots = DiagnosticUsbStorage.roots(appContext)
            // As MG4Link: one tap writes to the stick, its root or this app's folder on it.
            // The stick sorts first; the browser is only for when that one refuses.
            val stick = DiagnosticUsbStorage.stick(appContext)
                ?.takeIf { DiagnosticUsbStorage.writableTarget(appContext, it) != null }
            runOnUiThread {
                if (isFinishing || isDestroyed) return@runOnUiThread
                when {
                    roots.isEmpty() -> toastLong(R.string.diagnostics_export_no_usb)
                    stick != null -> writeDiagnostic(stick)
                    else -> chooseDiagnosticDestination(roots)
                }
            }
        }
    }

    /** Browsed, not listed: the bundle lands in the folder the driver will go looking in. */
    private fun chooseDiagnosticDestination(roots: List<File>) {
        StorageBrowserDialog.pickFolder(this, roots, R.string.diagnostics_export_pick_usb) {
            writeDiagnostic(it)
        }
    }

    private fun writeDiagnostic(directory: File) {
        val appContext = applicationContext
        val service = recorder
        background.execute {
            // Root discovery and the user's choice can take arbitrarily long. Re-read the
            // volatile latest sample at the last responsible moment so parking cannot go stale.
            val decision = diagnosticExportDecision(service?.latest)
            val file = if (decision == DiagnosticExportPolicy.Decision.ALLOWED) {
                // Every always-on probe writes its current artifact first, so one export
                // carries the guidance trace, the signal statistics and the trip record
                // without anyone having remembered to save them during the drive.
                EvidenceCaptureHook.saveProbeArtifacts(appContext)
                // Rebuild after USB selection so timestamps, logs and last sample match export.
                DiagnosticExporter.export(appContext, diagnosticsReport(), directory)
            } else null
            runOnUiThread {
                if (isFinishing || isDestroyed) return@runOnUiThread
                if (showDiagnosticExportRefusal(decision)) {
                    Unit
                } else if (file == null) {
                    toastLong(R.string.diagnostics_export_failed)
                } else {
                    Toast.makeText(
                        this,
                        getString(R.string.diagnostics_export_ok, file.absolutePath),
                        Toast.LENGTH_LONG,
                    ).show()
                }
            }
        }
    }

    private fun diagnosticExportDecision(sample: EnergySnapshot?): DiagnosticExportPolicy.Decision =
        DiagnosticExportPolicy.decide(
            speedKmh = sample?.speedKmh,
            sampledAtMs = sample?.timestampMs,
            nowMs = System.currentTimeMillis(),
        )

    /** @return true when a visible refusal was shown. */
    private fun showDiagnosticExportRefusal(decision: DiagnosticExportPolicy.Decision): Boolean =
        when (decision) {
            DiagnosticExportPolicy.Decision.SPEED_UNAVAILABLE -> {
                toastLong(R.string.diagnostics_export_speed_unavailable)
                true
            }
            DiagnosticExportPolicy.Decision.VEHICLE_MOVING -> {
                toastLong(R.string.diagnostics_export_park_vehicle)
                true
            }
            DiagnosticExportPolicy.Decision.ALLOWED -> false
        }

    /**
     * The address, shown every time: this is both where it is set and the confirmation that the
     * bundle is about to leave the car. Parked only, like the USB export.
     */
    private fun askInboxAddress() {
        if (showDiagnosticExportRefusal(diagnosticExportDecision(recorder?.latest))) return
        val prefs = getSharedPreferences(INBOX_PREFS, MODE_PRIVATE)
        val input = EditText(this).apply {
            setSingleLine()
            hint = getString(R.string.diagnostics_send_hint)
            setText(prefs.getString(INBOX_URL, ""))
        }
        AlertDialog.Builder(this)
            .setTitle(R.string.diagnostics_send)
            .setMessage(R.string.diagnostics_send_message)
            .setView(input)
            .setNegativeButton(R.string.action_cancel, null)
            .setPositiveButton(R.string.diagnostics_send_confirm) { _, _ ->
                val url = input.text.toString().trim()
                val refused = DiagnosticInbox.refuse(url)
                if (refused != null) {
                    Toast.makeText(this, getString(R.string.diagnostics_send_refused, refused), Toast.LENGTH_LONG).show()
                } else {
                    prefs.edit().putString(INBOX_URL, url).apply()
                    sendDiagnostic(url)
                }
            }
            .show()
    }

    private fun sendDiagnostic(url: String) {
        val appContext = applicationContext
        val service = recorder
        background.execute {
            val decision = diagnosticExportDecision(service?.latest)
            val outcome = if (decision == DiagnosticExportPolicy.Decision.ALLOWED) {
                EvidenceCaptureHook.saveProbeArtifacts(appContext)
                // The same zip the stick would get, built in the cache and gone once sent.
                val staging = File(cacheDir, "inbox").apply { mkdirs() }
                val bundle = DiagnosticExporter.writeBundle(
                    diagnosticsReport(), File(appContext.filesDir, "evidence"), staging,
                    DiagnosticExporter.ledgerFile(appContext),
                )
                try {
                    bundle?.let {
                        DiagnosticInbox.send(
                            url,
                            DiagnosticInbox.Artifact(
                                app = "EVChargePilot",
                                version = packageManager.getPackageInfo(packageName, 0).versionName.orEmpty(),
                                name = it.name,
                                createdAtMs = System.currentTimeMillis(),
                                content = it.readBytes(),
                            ),
                        )
                    } ?: DiagnosticInbox.Outcome.Failed("bundle not written")
                } finally {
                    bundle?.delete()
                }
            } else null
            runOnUiThread {
                if (isFinishing || isDestroyed) return@runOnUiThread
                when (outcome) {
                    null -> showDiagnosticExportRefusal(decision)
                    is DiagnosticInbox.Outcome.Sent -> toastLong(R.string.diagnostics_send_ok)
                    is DiagnosticInbox.Outcome.Failed -> {
                        AppLogger.w(TAG, "diagnostic send failed; reason=${outcome.reason}")
                        Toast.makeText(this, getString(R.string.diagnostics_send_failed, outcome.reason), Toast.LENGTH_LONG).show()
                    }
                }
            }
        }
    }

    private fun toastLong(message: Int) =
        Toast.makeText(this, message, Toast.LENGTH_LONG).show()

    private fun chooseEvidenceScenario() {
        val scenarios = VehicleTestContextStore.Scenario.entries
        val labels = scenarios.map { getString(it.labelResource()) }.toTypedArray()
        AlertDialog.Builder(this)
            .setTitle(R.string.evidence_scenario_title)
            .setItems(labels) { _, which ->
                val scenario = scenarios[which]
                if (VehicleTestContextStore(filesDir).write(scenario)) {
                    AppLogger.i(TAG, "vehicle test scenario selected; scenario=${scenario.id}")
                    EvidenceCaptureHook.open(this)
                } else {
                    toastLong(R.string.evidence_scenario_write_failed)
                }
            }
            .setNegativeButton(R.string.action_cancel, null)
            .show()
    }

    private fun VehicleTestContextStore.Scenario.labelResource(): Int = when (this) {
        VehicleTestContextStore.Scenario.STATIONARY_HVAC_OFF ->
            R.string.evidence_scenario_stationary_hvac_off
        VehicleTestContextStore.Scenario.STATIONARY_HVAC_MAX ->
            R.string.evidence_scenario_stationary_hvac_max
        VehicleTestContextStore.Scenario.URBAN_ACCEL_REGEN ->
            R.string.evidence_scenario_urban_accel_regen
        VehicleTestContextStore.Scenario.MOTORWAY_110 -> R.string.evidence_scenario_motorway_110
        VehicleTestContextStore.Scenario.MOTORWAY_130 -> R.string.evidence_scenario_motorway_130
        VehicleTestContextStore.Scenario.GRADE_UPHILL -> R.string.evidence_scenario_grade_uphill
        VehicleTestContextStore.Scenario.GRADE_DOWNHILL -> R.string.evidence_scenario_grade_downhill
        VehicleTestContextStore.Scenario.CHARGING -> R.string.evidence_scenario_charging
        VehicleTestContextStore.Scenario.OTHER -> R.string.evidence_scenario_other
    }

    private fun diagnosticsReport(): String {
        val crash = CrashLogger.read(applicationContext, CRASH_MAX_AGE_MS)
        val logEntries = AppLogger.entries
        val recentLog = DiagnosticExporter.boundedTail(logEntries.joinToString("\n") {
            "[${it.time}] ${it.level}/${it.tag}: ${it.msg.take(MAX_LOG_MESSAGE_CHARS)}" +
                if (it.msg.length > MAX_LOG_MESSAGE_CHARS) " [message truncated]" else ""
        }, MAX_LOG_SECTION_BYTES, "[older log entries omitted]\n")
        val snapshot = recorder?.latest
        val nowMs = System.currentTimeMillis()
        val service = recorder
        val testContext = VehicleTestContextStore(filesDir).read()
        return DiagnosticExporter.bounded(buildString {
            appendLine("[report]")
            appendLine("schema=2")
            appendLine("producer=EVChargePilot/Codex")
            appendLine("purpose=real-vehicle-validation")
            appendLine()
            appendLine("[runtime]")
            DiagnosticRuntimeContext.collect(applicationContext, nowMs).forEach(::appendLine)
            appendLine()
            appendLine("[firmware]")
            appendLine(getString(R.string.diagnostics_firmware, FirmwareInfo.getGeneration().name))
            appendLine("detected_firmware=${FirmwareInfo.getDetectedString()}")
            appendLine("compatibility_forced=${FirmwareInfo.isForced(applicationContext)}")
            appendLine(
                "battery_power_evidence=" +
                    (CarPropertyEvidence.batteryPowerEvidence(FirmwareInfo.getGeneration())
                        ?.toString() ?: "unvalidated")
            )
            appendLine(getString(R.string.diagnostics_read_only))
            appendLine()
            appendLine("[vehicle_test_context]")
            appendLine("scenario=${testContext?.scenario?.id ?: "unclassified"}")
            appendLine("selected_epoch_ms=${testContext?.selectedAtMs ?: "unavailable"}")
            appendLine()
            appendLine("[service]")
            appendLine("bound=${service != null}")
            appendLine("recording=${service?.isRecording ?: EnergyTripSession.isRecording}")
            appendLine("automatic_detection=${service?.automaticDetectionEnabled ?: "unavailable"}")
            appendLine("detector_state=${service?.detectorState?.name ?: "unavailable"}")
            appendLine("automatic_monitor_suspended=${service?.isAutomaticMonitorSuspended ?: "unavailable"}")
            appendLine("missing_speed_samples=${service?.missingSpeedSampleCount ?: "unavailable"}")
            appendLine("bound_clients=${service?.boundClientCount ?: 0}")
            appendLine("pending_history_writes=${service?.pendingHistoryWriteCount ?: "unavailable"}")
            appendLine("latest_sample_age_ms=${snapshot?.timestampMs?.let(nowMs::minus) ?: "unavailable"}")
            appendLine("app_log_total_since_start=${AppLogger.totalCount}")
            appendLine("app_log_retained=${logEntries.size}")
            appendLine()
            appendLine("[panel]")
            panelReport().forEach(::appendLine)
            appendLine()
            appendLine("[internal_storage_artifacts]")
            diagnosticFileInventory().forEach(::appendLine)
            appendLine()
            appendLine("[latest_normalized_snapshot]")
            DiagnosticSnapshotFormatter.format(snapshot).forEach(::appendLine)
            appendLine()
            // RI-002 asks two things a desk cannot answer: whether the car's own kWh counters
            // move across a charge, and which way the pack voltage-current pair signs one. Both
            // are recorded in the battery ledger already; this is where a returned bundle says
            // what they did.
            appendLine("[charge_energy]")
            appendLine(getString(R.string.diagnostics_charge_energy))
            chargeEnergyLines().forEach(::appendLine)
            appendLine()
            // A field showing an em dash says the signal is unusable but not why. This says why:
            // unsupported, declared and never published, or unreachable on this runtime.
            // CP-098. Whether EVTasker's driver reaches this app, and how many trips are filed
            // under one. Never the names: they are personal data.
            appendLine("[drivers]")
            val published = DriverSource.current(this@DiagnosticsActivity)
            appendLine("published=${if (published == null) "none" else "yes"} set_at_ms=${published?.setAtMs}")
            val filed = runCatching {
                TripDriverStore(File(filesDir, TripDriverStore.FILE_NAME)).read()
            }.getOrNull()
            appendLine("trips_filed=${filed?.size} drivers=${filed?.values?.toSet()?.size}")
            appendLine()
            // CP-074. What the coach concluded and, when it concluded nothing, which refusal
            // it made: no fit yet, a speed the fit never saw, too little distance or too little
            // charge drop. The verdict is the published one, not a refit — a report that
            // disagreed with the screen would be worse than no report.
            appendLine("[eco_driving]")
            appendLine(getString(R.string.diagnostics_eco_driving))
            appendLine("advice_enabled=${EcoCoach.adviceEnabled(this@DiagnosticsActivity)}")
            appendLine("voice_enabled=${EcoCoach.voiceEnabled(this@DiagnosticsActivity)}")
            // CP-081: whether the SAIC voice service is bound. False with the voice on means
            // every line fell back to an Android engine the car does not have.
            appendLine("vehicle_voice_bound=${SaicTts.isAvailable}")
            // CP-081/083: the last outcomes, in memory since this process started. path=vehicle is
            // the car's voice service accepting the line, not proof it was heard.
            EcoVoice.recentEvents().forEach { appendLine(it.line()) }
            DashboardFrame.eco.describe().forEach(::appendLine)
            appendLine()
            // CP-075. The same verdict the trip screen shows for the newest drive, so a bundle
            // sent from the car answers "was that drive efficient" without the app to hand.
            appendLine("[eco_trip_review]")
            appendLine(getString(R.string.diagnostics_eco_trip_review))
            latestTripReviewLines().forEach(::appendLine)
            appendLine()
            // CP-087. The last week of daily battery digests and the newest advice as it was
            // given, so a bundle shows what the companion concluded and what it told the driver.
            appendLine("[battery_advice]")
            appendLine("notifications_enabled=${BatteryAdvisor.notificationsEnabled(this@DiagnosticsActivity)}")
            // Digests count Ready windows only; this shows Provisional and Unavailable as well.
            appendLine("health_now=${LocalBatteryLearning.refresh(filesDir, VehicleSettings.read(this@DiagnosticsActivity).usableCapacityKwhWhenNew).health}")
            BatteryDigestStore(File(filesDir, BatteryDigestStore.FILE_NAME)).read().takeLast(7)
                .forEach { appendLine("digest=$it") }
            AdviceJournal.of(filesDir).read().takeLast(20)
                .forEach {
                    appendLine(
                        "advice=${it.atMs} ${it.kind} notified=${it.notified} " +
                            "notified_at_ms=${it.notifiedAtMs} ${it.text}"
                    )
                }
            appendLine()
            // CP-094. Whether the car's map can share the screen with the companion (embedded,
            // 2/3) or only its guidance can (strip, 1/3). Read-only; the verdict is the last line.
            appendLine("[split_screen]")
            SplitScreenProbe.report(this@DiagnosticsActivity).forEach(::appendLine)
            appendLine()
            appendLine("[property_probe]")
            appendLine(getString(R.string.diagnostics_properties))
            appendLine(getString(R.string.diagnostics_properties_hint))
            EVHardware.probeTelemetryProperties().forEach { appendLine(it.toString()) }
            appendLine()
            // The dashboard has room for an em dash and not for a sentence. The report is
            // where the sentence goes: per field, what kind of value it is and why it is
            // missing when it is.
            appendLine("[provenance]")
            appendLine(getString(R.string.diagnostics_provenance))
            provenance.describeAll(DashboardFrame.readings).forEach { appendLine(it) }
            appendLine()
            // The update channel answers for itself: which channel this APK is, and what the
            // last pass over the pipeline concluded. A head unit has no adb, so this section
            // and the USB export are the only way that verdict leaves the car.
            appendLine("[update]")
            UpdateHook.diagnosis(applicationContext).forEach(::appendLine)
            appendLine()
            appendLine("[app_log]")
            appendLine(getString(R.string.diagnostics_recent_log))
            append(recentLog.ifBlank { getString(R.string.diagnostics_no_log) })
            appendLine()
            appendLine()
            appendLine("[previous_crash]")
            appendLine(crash ?: "none")
        })
    }

    /** The newest stored trip, reviewed on this background thread. */
    private fun latestTripReviewLines(): List<String> = runCatching {
        val trips = EnergyTripHistoryStore(File(filesDir, HISTORY_FILE)).read()
        val latest = trips.maxByOrNull { it.summary.startedAtMs }
            ?: return listOf("no_trip_recorded")
        val history = reviewHistory(filesDir, trips)
        val review = history.reviews[latest.summary.startedAtMs]
            ?: return listOf("no_trip_recorded")
        listOf("started_at_epoch_ms=${latest.summary.startedAtMs}") +
            EcoTripReviewer.describe(review) +
            // CP-086: whether or not a finding was made, so "never open" and "not
            // distinguishable" read apart.
            EcoTripReviewer.describeWindows(
                latest,
                history.attributions[latest.summary.startedAtMs],
            )
    }.getOrElse { listOf("unavailable: ${it.javaClass.simpleName}") }

    /**
     * The charge side of the battery ledger, read off disk on this background thread.
     *
     * Nothing is sampled for it: [TripRecordingService] has been writing these entries since the
     * battery page shipped, and the sessions are the ones [BatteryExposure] already cuts — the
     * report and the screen must not disagree about what counts as a charge.
     */
    private fun chargeEnergyLines(): List<String> = runCatching {
        val entries = BatteryLedgerStore(File(filesDir, BatteryLedgerStore.FILE_NAME)).read()
        val sessions = BatteryExposure().analyse(entries)?.sessions.orEmpty()
        ChargeEnergyAnalyzer().analyse(entries, sessions).describe()
    }.getOrElse { listOf("unavailable: ${it.javaClass.simpleName}") }

    /**
     * Exactly what the resource system sees, so a layout no longer has to guess the panel.
     *
     * The car draws no system bars and its per-app DPI is the driver's to set, so neither the
     * pixel size nor the density is knowable from a desk — and a screen sized for the emulator
     * came out squashed in the vehicle. `screen_height_dp` is the figure a `-hXXXdp` qualifier
     * matches on, and `window_*` is what an activity is actually handed once the insets the
     * platform reserves are taken out. Reported rather than adapted to: one capture settles it.
     */
    private fun panelReport(): List<String> {
        val config = resources.configuration
        val metrics = resources.displayMetrics
        val lines = mutableListOf(
            "screen_width_dp=${config.screenWidthDp}",
            "screen_height_dp=${config.screenHeightDp}",
            "smallest_screen_width_dp=${config.smallestScreenWidthDp}",
            "density_dpi=${config.densityDpi}",
            "density=${metrics.density}",
            "scaled_density=${metrics.scaledDensity}",
            "font_scale=${config.fontScale}",
            "display_px=${metrics.widthPixels}x${metrics.heightPixels}",
            "xdpi=${metrics.xdpi};ydpi=${metrics.ydpi}",
            "ui_mode_night=${
                config.uiMode and Configuration.UI_MODE_NIGHT_MASK ==
                    Configuration.UI_MODE_NIGHT_YES
            }",
            "orientation=${config.orientation}",
        )
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.R) {
            lines += "window_metrics=unavailable below API 30"
            return lines
        }
        val window = windowManager.currentWindowMetrics
        val bounds = window.bounds
        val insets = window.windowInsets.getInsets(
            WindowInsets.Type.systemBars() or WindowInsets.Type.displayCutout(),
        )
        lines += "window_px=${bounds.width()}x${bounds.height()}"
        lines += "system_bar_insets_px=l${insets.left};t${insets.top};r${insets.right};b${insets.bottom}"
        // What a full-screen layout really has, in the unit the layouts are written in.
        val usableHeightDp = (bounds.height() - insets.top - insets.bottom) / metrics.density
        val usableWidthDp = (bounds.width() - insets.left - insets.right) / metrics.density
        lines += "usable_dp=${usableWidthDp.toInt()}x${usableHeightDp.toInt()}"
        return lines
    }

    /** Metadata only: no trip contents, location, VIN or other user data enters diagnostics. */
    private fun diagnosticFileInventory(): List<String> {
        val files = runCatching {
            filesDir.walkTopDown().filter(File::isFile).toList()
        }.getOrDefault(emptyList())
        val lines = files.sortedBy { it.relativeTo(filesDir).path }.take(MAX_INVENTORY_FILES).map {
            "${it.relativeTo(filesDir).path};bytes=${it.length()};modified_epoch_ms=${it.lastModified()}"
        }.toMutableList()
        if (files.size > MAX_INVENTORY_FILES) {
            lines += "inventory_truncated=${files.size - MAX_INVENTORY_FILES}"
        }
        if (lines.isEmpty()) lines += "none"
        return lines
    }

    private companion object {
        const val TAG = "EVChargePilot"
        const val MAX_LOG_MESSAGE_CHARS = 1_024
        const val MAX_LOG_SECTION_BYTES = 32 * 1_024
        const val MAX_INVENTORY_FILES = 64
        /** A crash older than this was fixed by a later build; it no longer heads the report. */
        private const val CRASH_MAX_AGE_MS = 7L * 24 * 60 * 60 * 1000
        private const val INBOX_PREFS = "diagnostic_inbox"
        private const val INBOX_URL = "url"
        const val HISTORY_FILE = "trips.json"
    }
}

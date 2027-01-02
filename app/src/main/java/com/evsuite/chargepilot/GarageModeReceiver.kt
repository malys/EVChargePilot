package com.evsuite.chargepilot

import android.annotation.SuppressLint
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import com.evsuite.hardware.AppLogger

/**
 * Garage mode shared by the MG4 apps (MG4Control#346): while it is on, no trip is detected, the
 * coach is silent, no route leg is handed over and the map companion stays closed.
 *
 * Any app can send this, so a request can only pause this app or give back what the driver had
 * already chosen. It is never forwarded, and the driver can always leave from the Energy page.
 */
class GarageModeReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent?) {
        if (intent?.action != GarageMode.ACTION) return
        // Extras this process cannot unparcel must not crash the app.
        val command = runCatching { intent.getStringExtra(GarageMode.EXTRA_COMMAND) }.getOrNull()
        val on = GarageMode.after(command, GarageMode.isOn(context))
        GarageMode.set(context, on)
        if (isOrderedBroadcast) resultCode = if (on) GarageMode.ON else GarageMode.OFF
    }
}

internal object GarageMode {
    const val ACTION = "mg4.intent.action.GARAGE_MODE"
    const val EXTRA_COMMAND = "command"
    const val ON = 1
    const val OFF = 2

    private const val TAG = "EVChargePilot"
    private const val PREFERENCES = "garage_mode"
    private const val KEY_ON = "on"

    /** The state after [command]; `status` and unknown commands change nothing. */
    fun after(command: String?, now: Boolean): Boolean = when (command) {
        "enter" -> true
        "exit" -> false
        else -> now
    }

    fun isOn(context: Context): Boolean =
        context.getSharedPreferences(PREFERENCES, Context.MODE_PRIVATE).getBoolean(KEY_ON, false)

    /**
     * Saved before anything stops or starts, so the answer and a restart agree. A running
     * recorder sees the flag at its next sample ([TripRecordingService]) and saves its trip.
     */
    @SuppressLint("ApplySharedPref")
    fun set(context: Context, on: Boolean) {
        if (on == isOn(context)) return
        context.getSharedPreferences(PREFERENCES, Context.MODE_PRIVATE)
            .edit().putBoolean(KEY_ON, on).commit()
        AppLogger.i(TAG, "garage mode ${if (on) "on" else "off"}")
        if (on) {
            MapCompanionOverlay.close("garage mode")
        } else if (TripRecordingService.isAutomaticDetectionEnabled(context)) {
            runCatching { TripRecordingService.monitorAutomaticTrips(context) }
                .onFailure { AppLogger.w(TAG, "garage mode: monitor failed: ${it.message}") }
        }
    }
}

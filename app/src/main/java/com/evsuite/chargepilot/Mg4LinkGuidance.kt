package com.evsuite.chargepilot

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import androidx.core.content.ContextCompat
import com.evsuite.hardware.AppLogger

/**
 * Whether the phone's map is guiding over Android Auto, the one proof that an assistant command
 * (MG4Link#71) started anything. MG4Link relays Android Auto's guidance as `NAVIGATION_UPDATE`
 * about every second; `total_distance_meters` is set only while a route is followed. The
 * broadcast requires a permission MG4Link's release manifest does not declare (MG4Link#104),
 * so this app declares it too: both carry the platform key on the car.
 */
internal object Mg4LinkGuidance {

    const val ACTION = "com.andrerinas.headunitrevived.NAVIGATION_UPDATE"
    const val EXTRA_TOTAL_DISTANCE_METERS = "total_distance_meters"

    /** When the phone last said it follows a route; null until it has in this process. */
    @Volatile var guidingAtMs: Long? = null
        private set

    private var registered = false

    internal fun apply(totalDistanceMeters: Int, nowMs: Long) {
        if (totalDistanceMeters > 0) guidingAtMs = nowMs
    }

    /**
     * The phone has guided since [sinceMs].
     *
     * shortcut: a route the phone was already following when the command went also reads as
     * started; compare the remaining distance with the target's if that case shows up on the car.
     */
    fun guidedSince(sinceMs: Long): Boolean = guidingAtMs?.let { it >= sinceMs } == true

    @Synchronized
    fun listen(context: Context) {
        if (registered) return
        registered = runCatching {
            ContextCompat.registerReceiver(
                context.applicationContext,
                object : BroadcastReceiver() {
                    override fun onReceive(context: Context, intent: Intent) {
                        val before = guidingAtMs
                        apply(intent.getIntExtra(EXTRA_TOTAL_DISTANCE_METERS, -1), System.currentTimeMillis())
                        if (before == null && guidingAtMs != null) AppLogger.i(TAG, "phone guidance heard")
                    }
                },
                IntentFilter(ACTION),
                // Exported: the guidance comes from another app.
                ContextCompat.RECEIVER_EXPORTED,
            )
        }.isSuccess
    }

    private const val TAG = "CP_MG4LINK"
}

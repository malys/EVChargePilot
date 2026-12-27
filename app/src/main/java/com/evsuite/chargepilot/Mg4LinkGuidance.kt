package com.evsuite.chargepilot

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import androidx.core.content.ContextCompat
import com.evsuite.hardware.AppLogger
import kotlin.math.roundToInt

/**
 * The phone's guidance over Android Auto: the one proof that an assistant command (MG4Link#71)
 * started anything, and the distance, time and arrival charge left when the car's own map has no route.
 * MG4Link relays it as `NAVIGATION_UPDATE` about every second; `total_distance_meters` is set only
 * while a route is followed, and counts to the next stop when Google Maps has one. The
 * broadcast requires a permission MG4Link's release manifest does not declare (MG4Link#104),
 * so this app declares it too: both carry the platform key on the car.
 */
internal object Mg4LinkGuidance {

    const val ACTION = "com.andrerinas.headunitrevived.NAVIGATION_UPDATE"
    const val EXTRA_TOTAL_DISTANCE_METERS = "total_distance_meters"
    private const val EXTRA_TOTAL_TIME_SECONDS = "total_time_seconds"
    private const val EXTRA_ROAD = "road"
    private const val EXTRA_ARRIVAL_BATTERY_PERCENT = "arrival_battery_percent"
    private const val EXTRA_BATTERY_SCALE = "battery_scale"

    /** MG4Link's setting that counts the whole pack: not the percentage this app shows. */
    private const val SCALE_TRUE_SOC = "true"

    /** Thirty of its updates missed: the route ended, or the phone left. */
    private const val FRESH_MS = 30_000L

    /** When the phone last said it follows a route; null until it has in this process. */
    @Volatile var guidingAtMs: Long? = null
        private set

    @Volatile private var left: RoadLeft? = null

    private var registered = false

    internal fun apply(
        totalDistanceMeters: Int,
        nowMs: Long,
        totalTimeSeconds: Long = -1L,
        road: String? = null,
        arrivalBatteryPercent: Int = -1,
        batteryScale: String? = null,
    ) {
        if (totalDistanceMeters <= 0) return
        left = RoadLeft(
            totalDistanceMeters / 1000.0,
            totalTimeSeconds.takeIf { it >= 0L }?.let { (it / 60.0).roundToInt() },
            road?.takeIf { it.isNotBlank() },
            // 0 is also what it says of any shortfall: no figure to subtract from.
            arrivalBatteryPercent.takeIf { it in 1..100 && batteryScale != SCALE_TRUE_SOC },
        )
        guidingAtMs = nowMs
    }

    /** What the phone says is left, while it is saying it. */
    fun routeLeft(nowMs: Long): RoadLeft? =
        left?.takeIf { guidingAtMs?.let { nowMs - it in 0..FRESH_MS } == true }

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
                        apply(
                            intent.getIntExtra(EXTRA_TOTAL_DISTANCE_METERS, -1),
                            System.currentTimeMillis(),
                            intent.getLongExtra(EXTRA_TOTAL_TIME_SECONDS, -1L),
                            intent.getStringExtra(EXTRA_ROAD),
                            intent.getIntExtra(EXTRA_ARRIVAL_BATTERY_PERCENT, -1),
                            intent.getStringExtra(EXTRA_BATTERY_SCALE),
                        )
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

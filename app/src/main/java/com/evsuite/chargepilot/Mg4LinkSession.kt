package com.evsuite.chargepilot

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.os.Handler
import android.os.Looper
import androidx.core.content.ContextCompat
import com.evsuite.hardware.AppLogger

/**
 * Whether MG4Link has an Android Auto session running (MG4Link#78, 2.2.8-beta6+). MG4Link
 * broadcasts every change behind its signature permission and answers a query by broadcasting
 * the state again. An older MG4Link, or one installed after this app (API 28 grants a signature
 * permission at install only), never answers and [connected] stays false: the Bluetooth link in
 * [MapApps.androidAutoMap] is the fallback.
 */
internal object Mg4LinkSession {

    const val ACTION_STATE = "${MapApps.MG4LINK_PACKAGE}.SESSION_STATE"
    const val ACTION_QUERY = "${MapApps.MG4LINK_PACKAGE}.QUERY_SESSION_STATE"
    const val PERMISSION = "${MapApps.MG4LINK_PACKAGE}.permission.SESSION_STATE"
    const val EXTRA_CONNECTED = "connected"
    const val EXTRA_TRANSPORT = "transport"

    @Volatile var connected = false
        private set

    /** "wireless", "usb", or empty while not connected; for the diagnostic only. */
    @Volatile var transport = ""
        private set

    /** Null until MG4Link has answered once in this process. */
    @Volatile var heardAtMs: Long? = null
        private set

    private var registered = false

    internal fun apply(connected: Boolean, transport: String?, nowMs: Long) {
        this.connected = connected
        this.transport = if (connected) transport.orEmpty() else ""
        heardAtMs = nowMs
    }

    /** Registers once per process and asks MG4Link for its current state. */
    @Synchronized
    fun listen(context: Context) {
        val app = context.applicationContext
        if (!registered) {
            registered = runCatching {
                ContextCompat.registerReceiver(
                    app,
                    object : BroadcastReceiver() {
                        override fun onReceive(context: Context, intent: Intent) {
                            apply(
                                intent.getBooleanExtra(EXTRA_CONNECTED, false),
                                intent.getStringExtra(EXTRA_TRANSPORT),
                                System.currentTimeMillis(),
                            )
                            AppLogger.i(TAG, "session connected=$connected transport=${transport.ifEmpty { "-" }}")
                            // 2026-12-11 12:49: a command sent 30 ms after the session came up found
                            // the phone's channels still opening and MG4Link's voice failed. Let it settle.
                            if (connected) main.postDelayed({ runPending(System.currentTimeMillis()) }, SETTLE_MS)
                        }
                    },
                    IntentFilter(ACTION_STATE),
                    // No sender permission: MG4Link defines it but does not hold it, so asking for
                    // it would drop every answer. MG4Link sends only to holders; a spoofed state
                    // can at worst pick the Android Auto split.
                    null,
                    null,
                    // Exported: the state comes from another app.
                    ContextCompat.RECEIVER_EXPORTED,
                )
            }.isSuccess
        }
        query(app)
    }

    /** MG4Link answers by broadcasting [ACTION_STATE] again. Dropped when it is not there. */
    fun query(context: Context) {
        runCatching {
            context.sendBroadcast(Intent(ACTION_QUERY).setPackage(MapApps.MG4LINK_PACKAGE), PERMISSION)
        }
    }

    private val main by lazy { Handler(Looper.getMainLooper()) }

    // Main thread only: the receiver and the activity that queues both run there.
    private var pending: (() -> Unit)? = null
    private var pendingUntilMs = 0L

    /**
     * Runs [block] now when the session is up or MG4Link never said (an older MG4Link: try anyway),
     * otherwise once the session comes up within [PENDING_MS]. MG4Link drops an assistant command
     * while no session runs ("no Android Auto session - ignored"), so a Navigate tapped while the
     * phone is still connecting would be lost. A newer request replaces the waiting one.
     * Returns true when it ran now.
     */
    fun whenConnected(nowMs: Long, block: () -> Unit): Boolean {
        if (connected || heardAtMs == null) {
            block()
            return true
        }
        pending = block
        pendingUntilMs = nowMs + PENDING_MS
        AppLogger.i(TAG, "assistant command waits for the Android Auto session")
        return false
    }

    internal fun runPending(nowMs: Long) {
        val block = pending ?: return
        if (!connected) return
        pending = null
        if (nowMs > pendingUntilMs) {
            AppLogger.i(TAG, "session came up too late: waiting assistant command dropped")
            return
        }
        block()
    }

    /** One diagnostic line: what MG4Link last said, or that it never did. */
    fun describe(): String =
        heardAtMs?.let { "connected=$connected transport=${transport.ifEmpty { "-" }} heard_at_ms=$it" }
            ?: "never answered (MG4Link older than 2.2.8-beta6, absent, or installed after this app)"

    internal const val PENDING_MS = 3 * 60_000L
    /** The phone opens its audio and mic channels within ~1 s of the session (car, 2026-12-11). */
    private const val SETTLE_MS = 4_000L
    private const val TAG = "CP_MG4LINK"
}

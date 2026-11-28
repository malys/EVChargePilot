package com.evsuite.chargepilot

import android.app.Activity
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.PackageManager
import androidx.core.content.ContextCompat
import com.evsuite.hardware.AppLogger

/**
 * Whether MG4Link has an Android Auto session up (MG4Link#78, 2.2.8-beta8). MG4Link broadcasts
 * [ACTION_STATE] on every change to holders of [PERMISSION], and answers an ordered [ACTION_QUERY]
 * with result code 1 and the same extras. An older MG4Link has no receiver: [connected] stays null
 * and [androidAutoUp] falls back to the Bluetooth proxy.
 */
internal object Mg4LinkSession {

    const val ACTION_STATE = "${MapApps.MG4LINK_PACKAGE}.SESSION_STATE"
    const val ACTION_QUERY = "${MapApps.MG4LINK_PACKAGE}.QUERY_SESSION_STATE"
    const val PERMISSION = "${MapApps.MG4LINK_PACKAGE}.permission.SESSION_STATE"
    const val EXTRA_CONNECTED = "connected"
    private const val ANSWERED = 1

    /** Null until MG4Link has said anything in this process. */
    @Volatile var connected: Boolean? = null
        private set

    /** MG4Link's answer when it gave one, the linked phone otherwise. Unknown is never "up". */
    fun androidAutoUp(session: Boolean?, phoneLinked: () -> Boolean): Boolean = session ?: phoneLinked()

    // ponytail: any app can forge SESSION_STATE; it only picks which map the split raises.
    // Require the sender's permission if that ever decides more than that.
    private val receiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context, intent: Intent) {
            if (intent.action == ACTION_STATE) record(intent.getBooleanExtra(EXTRA_CONNECTED, false), "broadcast")
            else if (resultCode == ANSWERED) record(getResultExtras(true).getBoolean(EXTRA_CONNECTED, false), "query")
        }
    }

    /** Listens for the state and asks for the current one; once per process. */
    fun start(context: Context) {
        val app = context.applicationContext
        if (app.checkSelfPermission(PERMISSION) != PackageManager.PERMISSION_GRANTED) {
            AppLogger.i(TAG, "session state not followed: permission missing (MG4Link 2.2.8-beta8 installed after this app?)")
            return
        }
        runCatching {
            ContextCompat.registerReceiver(app, receiver, IntentFilter(ACTION_STATE), ContextCompat.RECEIVER_EXPORTED)
            app.sendOrderedBroadcast(
                Intent(ACTION_QUERY).setPackage(MapApps.MG4LINK_PACKAGE),
                null, receiver, null, Activity.RESULT_CANCELED, null, null,
            )
        }.onFailure { AppLogger.w(TAG, "session state not followed: ${it.javaClass.simpleName}: ${it.message}") }
    }

    private fun record(up: Boolean, from: String) {
        if (connected != up) AppLogger.i(TAG, "android auto ${if (up) "up" else "down"} ($from)")
        connected = up
    }

    private const val TAG = "CP_MG4LINK"
}

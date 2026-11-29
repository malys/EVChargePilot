package com.evsuite.chargepilot

import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import com.evsuite.hardware.AppLogger
import java.util.Locale

/**
 * Hands a destination to the phone over Android Auto (MG4Link#71, 2.2.8-beta5). Android Auto
 * takes no place from the head unit, so MG4Link opens the phone's assistant and speaks
 * "Navigate to …" into it, unheard in the car. An explicit broadcast behind MG4Link's signature
 * permission; an older MG4Link has no receiver and drops it.
 *
 * Used only when the driver chose the Android Auto split: MG4 Navigator's offline handoff is a
 * separate path this never touches.
 */
internal object Mg4LinkAssistant {

    const val ACTION = "${MapApps.MG4LINK_PACKAGE}.ASSISTANT_COMMAND"
    const val PERMISSION = "${MapApps.MG4LINK_PACKAGE}.permission.ASSISTANT_COMMAND"

    /**
     * The address when there is one, never a charger's name: MG4Link speaks a label in preference
     * to coordinates (AssistantCommand.phraseFor), a charger's name is the part the assistant
     * mishears (MG4Link#71), and spoken coordinates come back corrupted ("41.1001" heard as
     * "41,10 feet", 2026-11-29). Coordinates stay on the intent, MG4Link's fallback without a
     * label. The assistant's answer is played so the driver hears what it understood.
     */
    fun request(latitude: Double, longitude: Double, language: String, address: String? = null): Intent =
        Intent(ACTION)
            .setPackage(MapApps.MG4LINK_PACKAGE)
            .putExtra("lat", latitude)
            .putExtra("lon", longitude)
            .putExtra("lang", language)
            .putExtra("speakReply", true)
            .apply { address?.takeIf { it.isNotBlank() }?.let { putExtra("label", it) } }

    /** False when the permission is missing: MG4Link 2.2.8-beta5 must be installed before this app. */
    fun navigate(context: Context, latitude: Double, longitude: Double, address: String? = null): Boolean {
        val language = Locale.getDefault().language
        if (context.checkSelfPermission(PERMISSION) != PackageManager.PERMISSION_GRANTED) {
            AppLogger.i(TAG, "assistant command not sent: permission missing (MG4Link 2.2.8-beta5 installed after this app?)")
            return false
        }
        // No place in the log: a destination is personal data, the bundle keeps only the outcome.
        return runCatching { context.sendBroadcast(request(latitude, longitude, language, address)) }
            .onSuccess {
                AppLogger.i(TAG, "assistant command sent: lang=$language ${if (address.isNullOrBlank()) "coordinates" else "address"}, reply spoken")
            }
            .onFailure { AppLogger.w(TAG, "assistant command failed: ${it.javaClass.simpleName}: ${it.message}") }
            .isSuccess
    }

    private const val TAG = "CP_MG4LINK"
}

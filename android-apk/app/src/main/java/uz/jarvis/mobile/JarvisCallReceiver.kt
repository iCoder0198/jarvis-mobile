package uz.jarvis.mobile

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.telephony.TelephonyManager

class JarvisCallReceiver : BroadcastReceiver() {

    companion object {
        @Volatile
        var onCallStateChanged: ((state: String, number: String) -> Unit)? = null

        @Volatile
        var lastState: String = "IDLE"

        @Volatile
        var lastNumber: String = ""
    }

    override fun onReceive(context: Context?, intent: Intent?) {
        if (intent?.action != TelephonyManager.ACTION_PHONE_STATE_CHANGED) return
        val state = intent.getStringExtra(TelephonyManager.EXTRA_STATE) ?: return
        @Suppress("DEPRECATION")
        val number = intent.getStringExtra(TelephonyManager.EXTRA_INCOMING_NUMBER).orEmpty()

        val norm = when (state) {
            TelephonyManager.EXTRA_STATE_RINGING -> "RINGING"
            TelephonyManager.EXTRA_STATE_OFFHOOK -> "OFFHOOK"
            else -> "IDLE"
        }
        if (number.isNotBlank()) lastNumber = number
        if (norm == lastState && number.isBlank()) return
        lastState = norm
        if (norm == "IDLE") lastNumber = ""

        try {
            onCallStateChanged?.invoke(norm, lastNumber)
        } catch (_: Exception) {}
    }
}

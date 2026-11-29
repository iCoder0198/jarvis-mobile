package uz.jarvis.mobile

import android.app.Notification
import android.app.PendingIntent
import android.app.RemoteInput
import android.content.Context
import android.content.Intent
import android.os.Bundle
import android.service.notification.NotificationListenerService
import android.service.notification.StatusBarNotification
import org.json.JSONArray
import org.json.JSONObject
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.concurrent.CopyOnWriteArrayList

data class CapturedMessage(
    val id: String,
    val pkg: String,
    val appLabel: String,
    val sender: String,
    val text: String,
    val timestamp: Long,
    val isTelegram: Boolean,
    val replyIntent: PendingIntent?,
    val remoteInput: RemoteInput?
)

class JarvisNotificationListener : NotificationListenerService() {

    companion object {
        private const val MAX_ITEMS = 50
        private val TELEGRAM_PKGS = setOf(
            "org.telegram.messenger",
            "org.telegram.messenger.web",
            "org.telegram.plus",
            "org.thunderdog.challegram",
            "nekox.messenger",
            "tw.nekomimi.nekogram",
            "app.nicegram"
        )

        @Volatile
        var isConnected: Boolean = false

        @Volatile
        var onNewMessage: ((CapturedMessage) -> Unit)? = null

        val history = CopyOnWriteArrayList<CapturedMessage>()

        fun getMessagesJson(telegramOnly: Boolean, limit: Int = 20): String {
            val arr = JSONArray()
            val fmt = SimpleDateFormat("HH:mm", Locale.getDefault())
            val items = history.filter { !telegramOnly || it.isTelegram }.take(limit)
            for (m in items) {
                arr.put(
                    JSONObject().apply {
                        put("id", m.id)
                        put("app", m.appLabel)
                        put("pkg", m.pkg)
                        put("sender", m.sender)
                        put("text", m.text)
                        put("time", fmt.format(Date(m.timestamp)))
                        put("timestamp", m.timestamp)
                        put("is_telegram", m.isTelegram)
                        put("can_reply", m.replyIntent != null && m.remoteInput != null)
                    }
                )
            }
            return arr.toString()
        }

        fun tryDirectReply(context: Context, targetQuery: String, replyText: String): Pair<Boolean, String> {
            val q = targetQuery.trim().lowercase(Locale.getDefault())
            if (q.isEmpty() || replyText.isBlank()) return false to "Maʼlumot yetarli emas"

            val match = history.firstOrNull { m ->
                m.isTelegram &&
                    m.replyIntent != null &&
                    m.remoteInput != null &&
                    (m.sender.lowercase(Locale.getDefault()).contains(q) ||
                        q.contains(m.sender.lowercase(Locale.getDefault())))
            } ?: return false to "Direct reply topilmadi"

            return try {
                val fillIn = Intent()
                val bundle = Bundle()
                bundle.putCharSequence(match.remoteInput!!.resultKey, replyText)
                RemoteInput.addResultsToIntent(arrayOf(match.remoteInput), fillIn, bundle)
                match.replyIntent!!.send(context, 0, fillIn)
                true to "Telegramda ${match.sender} ga javob yuborildi: \"$replyText\""
            } catch (e: Exception) {
                false to "Direct reply xatosi: ${e.message}"
            }
        }
    }

    override fun onListenerConnected() {
        super.onListenerConnected()
        isConnected = true
        // Seed existing active notifications on connect
        try {
            activeNotifications?.forEach { captureNotification(it, notifyLive = false) }
        } catch (_: Exception) {}
    }

    override fun onListenerDisconnected() {
        isConnected = false
        super.onListenerDisconnected()
    }

    override fun onNotificationPosted(sbn: StatusBarNotification?) {
        if (sbn == null) return
        captureNotification(sbn, notifyLive = true)
    }

    private fun captureNotification(sbn: StatusBarNotification, notifyLive: Boolean) {
        val pkg = sbn.packageName ?: return
        if (pkg == packageName || pkg == "android" || pkg == "com.android.systemui") return

        val n = sbn.notification ?: return
        if ((n.flags and Notification.FLAG_GROUP_SUMMARY) != 0) return

        val extras = n.extras ?: return
        val title = extras.getCharSequence(Notification.EXTRA_TITLE)?.toString()?.trim().orEmpty()
        val bigText = extras.getCharSequence(Notification.EXTRA_BIG_TEXT)?.toString()?.trim().orEmpty()
        val plainText = extras.getCharSequence(Notification.EXTRA_TEXT)?.toString()?.trim().orEmpty()
        val body = (if (bigText.length >= plainText.length) bigText else plainText).trim()

        if (title.isEmpty() && body.isEmpty()) return

        val isTg = TELEGRAM_PKGS.contains(pkg) || pkg.contains("telegram", ignoreCase = true)
        val appLabel = when {
            isTg -> "Telegram"
            pkg.contains("whatsapp", ignoreCase = true) -> "WhatsApp"
            pkg.contains("instagram", ignoreCase = true) -> "Instagram"
            pkg.contains("mms", ignoreCase = true) || pkg.contains("messaging", ignoreCase = true) -> "SMS"
            else -> pkg.substringAfterLast('.')
        }

        // Deduplicate rapid repeated posts of identical message
        val prev = history.firstOrNull()
        if (prev != null && prev.pkg == pkg && prev.sender == title && prev.text == body &&
            (System.currentTimeMillis() - prev.timestamp) < 4000L
        ) {
            return
        }

        // Extract Android Direct Reply RemoteInput if available (Telegram supports this!)
        var replyPi: PendingIntent? = null
        var replyRi: RemoteInput? = null
        try {
            n.actions?.forEach { act ->
                val ris = act.remoteInputs
                if (ris != null && ris.isNotEmpty() && act.actionIntent != null) {
                    replyPi = act.actionIntent
                    replyRi = ris[0]
                }
            }
        } catch (_: Exception) {}

        val msg = CapturedMessage(
            id = "${sbn.id}_${sbn.postTime}",
            pkg = pkg,
            appLabel = appLabel,
            sender = title.ifEmpty { appLabel },
            text = body.take(800),
            timestamp = sbn.postTime.takeIf { it > 0 } ?: System.currentTimeMillis(),
            isTelegram = isTg,
            replyIntent = replyPi,
            remoteInput = replyRi
        )

        history.add(0, msg)
        while (history.size > MAX_ITEMS) {
            history.removeAt(history.size - 1)
        }

        if (notifyLive) {
            try {
                onNewMessage?.invoke(msg)
            } catch (_: Exception) {}
        }
    }
}

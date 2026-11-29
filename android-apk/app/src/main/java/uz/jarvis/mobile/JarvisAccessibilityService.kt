package uz.jarvis.mobile

import android.accessibilityservice.AccessibilityService
import android.os.Build
import android.view.accessibility.AccessibilityEvent
import android.view.accessibility.AccessibilityNodeInfo

class JarvisAccessibilityService : AccessibilityService() {

    companion object {
        @Volatile
        var instance: JarvisAccessibilityService? = null

        @Volatile
        private var armedMode: String = ""

        @Volatile
        private var armedUntil: Long = 0L

        fun isRunning(): Boolean = instance != null

        fun armAutoAction(mode: String, windowMs: Long = 8000L) {
            armedMode = mode
            armedUntil = System.currentTimeMillis() + windowMs
        }

        fun runGlobalNav(action: String): Boolean {
            val svc = instance ?: return false
            val code = when (action.lowercase()) {
                "home" -> GLOBAL_ACTION_HOME
                "back" -> GLOBAL_ACTION_BACK
                "recents" -> GLOBAL_ACTION_RECENTS
                "notifications" -> GLOBAL_ACTION_NOTIFICATIONS
                "lock" -> if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) GLOBAL_ACTION_LOCK_SCREEN else return false
                else -> return false
            }
            return svc.performGlobalAction(code)
        }
    }

    override fun onServiceConnected() {
        super.onServiceConnected()
        instance = this
    }

    override fun onAccessibilityEvent(event: AccessibilityEvent?) {
        if (event == null) return
        val mode = armedMode
        if (mode.isEmpty() || System.currentTimeMillis() > armedUntil) {
            armedMode = ""
            return
        }
        val pkg = event.packageName?.toString().orEmpty()
        val root = rootInActiveWindow ?: return

        try {
            if (mode == "telegram_send" && pkg.contains("telegram", ignoreCase = true)) {
                val sendNode = findClickableByDesc(root, listOf("send", "yuborish", "отправить"))
                if (sendNode != null) {
                    sendNode.performAction(AccessibilityNodeInfo.ACTION_CLICK)
                    armedMode = ""
                }
            } else if (mode == "youtube_play" && pkg.contains("youtube", ignoreCase = true)) {
                // Click first video result container in YouTube search results
                val vidNode = findYouTubeFirstVideo(root)
                if (vidNode != null) {
                    vidNode.performAction(AccessibilityNodeInfo.ACTION_CLICK)
                    armedMode = ""
                }
            }
        } catch (_: Exception) {
        } finally {
            try {
                root.recycle()
            } catch (_: Exception) {}
        }
    }

    private fun findClickableByDesc(node: AccessibilityNodeInfo, keywords: List<String>): AccessibilityNodeInfo? {
        val desc = node.contentDescription?.toString()?.lowercase().orEmpty()
        val txt = node.text?.toString()?.lowercase().orEmpty()
        if (node.isClickable && keywords.any { k -> desc == k || desc.startsWith(k) || txt == k }) {
            return node
        }
        for (i in 0 until node.childCount) {
            val c = node.getChild(i) ?: continue
            val found = findClickableByDesc(c, keywords)
            if (found != null) return found
        }
        return null
    }

    private fun findYouTubeFirstVideo(node: AccessibilityNodeInfo): AccessibilityNodeInfo? {
        val desc = node.contentDescription?.toString()?.lowercase().orEmpty()
        if (node.isClickable && desc.length > 18 &&
            (desc.contains("minute") || desc.contains("second") || desc.contains("daqiqa") ||
                desc.contains("views") || desc.contains("tomosha") || desc.contains("просмотр") ||
                desc.contains("ago") || desc.contains("oldin"))
        ) {
            return node
        }
        for (i in 0 until node.childCount) {
            val c = node.getChild(i) ?: continue
            val found = findYouTubeFirstVideo(c)
            if (found != null) return found
        }
        return null
    }

    override fun onInterrupt() {}

    override fun onDestroy() {
        if (instance === this) instance = null
        super.onDestroy()
    }
}

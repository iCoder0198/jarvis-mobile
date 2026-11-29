package uz.jarvis.mobile

import android.Manifest
import android.annotation.SuppressLint
import android.app.Activity
import android.app.SearchManager
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Color
import android.hardware.camera2.CameraManager
import android.media.AudioAttributes
import android.media.AudioManager
import android.media.MediaPlayer
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.provider.AlarmClock
import android.provider.ContactsContract
import android.provider.Settings
import android.speech.tts.TextToSpeech
import android.telecom.TelecomManager
import android.util.Base64
import android.webkit.JavascriptInterface
import android.webkit.PermissionRequest
import android.webkit.ValueCallback
import android.webkit.WebChromeClient
import android.webkit.WebSettings
import android.webkit.WebView
import android.webkit.WebViewClient
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.core.app.ActivityCompat
import androidx.core.content.ContextCompat
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.net.URLEncoder
import java.util.Locale

class MainActivity : AppCompatActivity(), TextToSpeech.OnInitListener {

    private lateinit var webView: WebView
    private var tts: TextToSpeech? = null
    private var ttsReady = false
    private var mediaPlayer: MediaPlayer? = null
    private var fileCallback: ValueCallback<Array<Uri>>? = null
    private var torchOn = false

    private val prefs by lazy { getSharedPreferences("jarvis_device_prefs", Context.MODE_PRIVATE) }

    private val filePicker = registerForActivityResult(
        ActivityResultContracts.StartActivityForResult()
    ) { result ->
        val uris = if (result.resultCode == Activity.RESULT_OK) {
            val data = result.data
            when {
                data?.data != null -> arrayOf(data.data!!)
                data?.clipData != null -> Array(data.clipData!!.itemCount) { i ->
                    data.clipData!!.getItemAt(i).uri
                }
                else -> null
            }
        } else null
        fileCallback?.onReceiveValue(uris)
        fileCallback = null
    }

    @SuppressLint("SetJavaScriptEnabled")
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        window.statusBarColor = Color.parseColor("#030812")
        window.navigationBarColor = Color.parseColor("#030812")

        tts = TextToSpeech(this, this)

        webView = WebView(this)
        webView.setLayerType(android.view.View.LAYER_TYPE_HARDWARE, null)
        setContentView(webView)

        webView.setBackgroundColor(Color.parseColor("#030812"))
        webView.settings.apply {
            javaScriptEnabled = true
            domStorageEnabled = true
            databaseEnabled = true
            mediaPlaybackRequiresUserGesture = false
            allowFileAccess = true
            allowContentAccess = true
            mixedContentMode = WebSettings.MIXED_CONTENT_ALWAYS_ALLOW
            useWideViewPort = true
            loadWithOverviewMode = true
        }

        webView.addJavascriptInterface(AndroidBridge(), "JarvisAndroid")
        webView.webViewClient = WebViewClient()
        webView.webChromeClient = object : WebChromeClient() {
            override fun onPermissionRequest(request: PermissionRequest) {
                runOnUiThread { request.grant(request.resources) }
            }

            override fun onShowFileChooser(
                view: WebView?,
                callback: ValueCallback<Array<Uri>>?,
                params: FileChooserParams?
            ): Boolean {
                fileCallback?.onReceiveValue(null)
                fileCallback = callback
                val intent = params?.createIntent() ?: Intent(Intent.ACTION_GET_CONTENT).apply {
                    addCategory(Intent.CATEGORY_OPENABLE)
                    type = "image/*"
                }
                return try {
                    filePicker.launch(intent)
                    true
                } catch (_: Exception) {
                    fileCallback = null
                    false
                }
            }
        }

        // Register live incoming call & Telegram notification hooks
        JarvisCallReceiver.onCallStateChanged = { state, number ->
            if (prefs.getBoolean("enabled_calls", true)) {
                val caller = resolveContactName(number)
                val payload = JSONObject().apply {
                    put("state", state)
                    put("number", number)
                    put("name", caller)
                    put("announce", prefs.getBoolean("announce_calls", true))
                }
                pushJsEvent("window.onJarvisIncomingCall && window.onJarvisIncomingCall(${JSONObject.quote(payload.toString())})")
                if (state == "RINGING" && prefs.getBoolean("announce_calls", true)) {
                    val who = caller.ifBlank { number.ifBlank { "nomaʼlum raqam" } }
                    speakImmediate("Dilshod aka, $who qoʻngʻiroq qilyapti! Javob beraymi?")
                }
            }
        }

        JarvisNotificationListener.onNewMessage = { msg ->
            if (prefs.getBoolean("enabled_telegram", true)) {
                val payload = JSONObject().apply {
                    put("id", msg.id)
                    put("app", msg.appLabel)
                    put("sender", msg.sender)
                    put("text", msg.text)
                    put("is_telegram", msg.isTelegram)
                    put("can_reply", msg.replyIntent != null && msg.remoteInput != null)
                    put("announce", prefs.getBoolean("announce_telegram", true))
                }
                pushJsEvent("window.onJarvisNotification && window.onJarvisNotification(${JSONObject.quote(payload.toString())})")
            }
        }

        requestBasicPermissions()
        webView.loadUrl("file:///android_asset/www/index.html")
    }

    override fun onResume() {
        super.onResume()
        pushJsEvent("window.onJarvisPermissionsChanged && window.onJarvisPermissionsChanged()")
    }

    override fun onRequestPermissionsResult(
        requestCode: Int,
        permissions: Array<out String>,
        grantResults: IntArray
    ) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults)
        pushJsEvent("window.onJarvisPermissionsChanged && window.onJarvisPermissionsChanged()")
    }

    private fun pushJsEvent(script: String) {
        runOnUiThread {
            try {
                webView.evaluateJavascript(script, null)
            } catch (_: Exception) {}
        }
    }

    private fun hasPerm(p: String): Boolean =
        ContextCompat.checkSelfPermission(this, p) == PackageManager.PERMISSION_GRANTED

    private fun isNotificationListenerEnabled(): Boolean {
        val enabled = Settings.Secure.getString(contentResolver, "enabled_notification_listeners") ?: ""
        val cn = ComponentName(this, JarvisNotificationListener::class.java).flattenToString()
        return enabled.contains(cn) || enabled.contains(packageName) || JarvisNotificationListener.isConnected
    }

    private fun isAccessibilityEnabled(): Boolean {
        if (JarvisAccessibilityService.isRunning()) return true
        val enabled = Settings.Secure.getString(contentResolver, Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES) ?: ""
        val cn = ComponentName(this, JarvisAccessibilityService::class.java).flattenToString()
        return enabled.contains(cn) || enabled.contains(packageName)
    }

    private fun requestBasicPermissions() {
        val needed = mutableListOf<String>()
        for (p in listOf(Manifest.permission.RECORD_AUDIO, Manifest.permission.CAMERA)) {
            if (!hasPerm(p)) needed.add(p)
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU &&
            !hasPerm(Manifest.permission.POST_NOTIFICATIONS)
        ) {
            needed.add(Manifest.permission.POST_NOTIFICATIONS)
        }
        if (needed.isNotEmpty()) {
            ActivityCompat.requestPermissions(this, needed.toTypedArray(), 1001)
        }
    }

    private fun resolveContactName(phoneNumber: String): String {
        val clean = phoneNumber.trim()
        if (clean.isEmpty() || !hasPerm(Manifest.permission.READ_CONTACTS)) return ""
        return try {
            val uri = Uri.withAppendedPath(ContactsContract.PhoneLookup.CONTENT_FILTER_URI, Uri.encode(clean))
            contentResolver.query(uri, arrayOf(ContactsContract.PhoneLookup.DISPLAY_NAME), null, null, null)?.use { c ->
                if (c.moveToFirst()) c.getString(0).orEmpty() else ""
            } ?: ""
        } catch (_: Exception) {
            ""
        }
    }

    private fun findPhoneByContactName(query: String): Pair<String, String>? {
        val q = query.trim()
        if (q.isEmpty() || !hasPerm(Manifest.permission.READ_CONTACTS)) return null
        return try {
            val uri = ContactsContract.CommonDataKinds.Phone.CONTENT_URI
            val proj = arrayOf(
                ContactsContract.CommonDataKinds.Phone.DISPLAY_NAME,
                ContactsContract.CommonDataKinds.Phone.NUMBER
            )
            contentResolver.query(
                uri,
                proj,
                "${ContactsContract.CommonDataKinds.Phone.DISPLAY_NAME} LIKE ?",
                arrayOf("%$q%"),
                null
            )?.use { c ->
                if (c.moveToFirst()) {
                    c.getString(0).orEmpty() to c.getString(1).orEmpty()
                } else null
            }
        } catch (_: Exception) {
            null
        }
    }

    private fun speakImmediate(text: String) {
        if (!ttsReady) return
        runOnUiThread {
            try {
                stopNativeAudio()
                tts?.speak(text.take(500), TextToSpeech.QUEUE_FLUSH, null, "jarvis-live")
            } catch (_: Exception) {}
        }
    }

    override fun onInit(status: Int) {
        if (status == TextToSpeech.SUCCESS) {
            val uz = Locale("uz", "UZ")
            val res = tts?.setLanguage(uz)
            if (res == TextToSpeech.LANG_MISSING_DATA || res == TextToSpeech.LANG_NOT_SUPPORTED) {
                val ru = tts?.setLanguage(Locale("ru", "RU"))
                if (ru == TextToSpeech.LANG_MISSING_DATA || ru == TextToSpeech.LANG_NOT_SUPPORTED) {
                    tts?.setLanguage(Locale.getDefault())
                }
            }
            ttsReady = true
        }
    }

    private fun stopNativeAudio() {
        try {
            mediaPlayer?.stop()
        } catch (_: Exception) {}
        try {
            mediaPlayer?.release()
        } catch (_: Exception) {}
        mediaPlayer = null
    }

    private fun okJson(text: String, extra: JSONObject? = null): String {
        val o = JSONObject().apply {
            put("ok", true)
            put("text", text)
            if (extra != null) put("data", extra)
        }
        return o.toString()
    }

    private fun errJson(text: String, needPerm: String = ""): String {
        val o = JSONObject().apply {
            put("ok", false)
            put("text", text)
            if (needPerm.isNotEmpty()) put("need_permission", needPerm)
        }
        return o.toString()
    }

    private fun launchAppByName(rawQuery: String): Pair<Boolean, String> {
        val q = rawQuery.trim().lowercase(Locale.getDefault())
        if (q.isEmpty()) return false to "Ilova nomi koʻrsatilmadi."

        // Common Uzbek/English aliases -> preferred package names
        val aliasPkgs = mapOf(
            "youtube" to listOf("com.google.android.youtube"),
            "yutub" to listOf("com.google.android.youtube"),
            "telegram" to listOf("org.telegram.messenger", "org.telegram.messenger.web", "org.thunderdog.challegram"),
            "whatsapp" to listOf("com.whatsapp"),
            "instagram" to listOf("com.instagram.android"),
            "chrome" to listOf("com.android.chrome"),
            "brauzer" to listOf("com.android.chrome"),
            "xarita" to listOf("com.google.android.apps.maps"),
            "maps" to listOf("com.google.android.apps.maps"),
            "sozlamalar" to listOf("com.android.settings"),
            "settings" to listOf("com.android.settings"),
            "kamera" to listOf("com.android.camera", "com.sec.android.app.camera", "com.google.android.GoogleCamera"),
            "camera" to listOf("com.android.camera", "com.sec.android.app.camera", "com.google.android.GoogleCamera"),
            "kalkulyator" to listOf("com.google.android.calculator", "com.sec.android.app.popupcalculator", "com.miui.calculator"),
            "galereya" to listOf("com.google.android.apps.photos", "com.sec.android.gallery3d", "com.miui.gallery"),
            "spotify" to listOf("com.spotify.music"),
            "play market" to listOf("com.android.vending")
        )

        val pm = packageManager
        aliasPkgs[q]?.forEach { pkg ->
            val launch = pm.getLaunchIntentForPackage(pkg)
            if (launch != null) {
                launch.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                startActivity(launch)
                return true to "✅ ${rawQuery.trim()} ilovasi ochildi."
            }
        }

        // Fuzzy search all installed launcher apps
        val mainIntent = Intent(Intent.ACTION_MAIN, null).addCategory(Intent.CATEGORY_LAUNCHER)
        val apps = pm.queryIntentActivities(mainIntent, 0)
        val best = apps.firstOrNull { ri ->
            val label = ri.loadLabel(pm)?.toString()?.lowercase(Locale.getDefault()).orEmpty()
            val pkg = ri.activityInfo.packageName.lowercase(Locale.getDefault())
            label == q || label.contains(q) || pkg.contains(q)
        }
        if (best != null) {
            val launch = pm.getLaunchIntentForPackage(best.activityInfo.packageName)
            if (launch != null) {
                launch.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                startActivity(launch)
                val appTitle = best.loadLabel(pm)?.toString() ?: rawQuery
                return true to "✅ $appTitle ilovasi ochildi."
            }
        }
        return false to "Telefonda '$rawQuery' ilovasi topilmadi."
    }

    private fun playYouTube(query: String): Pair<Boolean, String> {
        val q = query.trim()
        if (q.isEmpty()) {
            return launchAppByName("youtube")
        }
        return try {
            if (prefs.getBoolean("enabled_accessibility", true) && JarvisAccessibilityService.isRunning()) {
                JarvisAccessibilityService.armAutoAction("youtube_play", 9000L)
            }
            val ytIntent = Intent(Intent.ACTION_SEARCH).apply {
                setPackage("com.google.android.youtube")
                putExtra(SearchManager.QUERY, q)
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            }
            if (ytIntent.resolveActivity(packageManager) != null) {
                startActivity(ytIntent)
            } else {
                val url = "https://www.youtube.com/results?search_query=" + URLEncoder.encode(q, "UTF-8")
                startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(url)).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
            }
            val extra = if (JarvisAccessibilityService.isRunning()) " (birinchi video avtomatik yoqiladi)" else ""
            true to "🎬 YouTube'da \"$q\" ochildi$extra!"
        } catch (e: Exception) {
            false to "YouTube ochishda xatolik: ${e.message}"
        }
    }

    private fun sendTelegram(arg: String): Pair<Boolean, String> {
        val parts = arg.split("|", limit = 2)
        val target = parts.getOrNull(0)?.trim().orEmpty()
        val msg = parts.getOrNull(1)?.trim().orEmpty()

        // 1. If user recently received a Telegram notification from this person, reply directly in background!
        if (target.isNotEmpty() && msg.isNotEmpty() && prefs.getBoolean("enabled_telegram", true) && isNotificationListenerEnabled()) {
            val (replied, replyInfo) = JarvisNotificationListener.tryDirectReply(this, target, msg)
            if (replied) return true to "✅ $replyInfo"
        }

        // 2. Otherwise open Telegram directly with username or share-message intent
        return try {
            val encMsg = URLEncoder.encode(msg, "UTF-8")
            val cleanUser = target.removePrefix("@").trim()
            val isUsername = cleanUser.matches(Regex("^[A-Za-z0-9_]{4,40}$"))

            if (prefs.getBoolean("enabled_accessibility", true) && JarvisAccessibilityService.isRunning() && isUsername && msg.isNotEmpty()) {
                JarvisAccessibilityService.armAutoAction("telegram_send", 8000L)
            }

            val uri = when {
                isUsername && msg.isNotEmpty() -> Uri.parse("https://t.me/$cleanUser?text=$encMsg")
                isUsername -> Uri.parse("tg://resolve?domain=$cleanUser")
                msg.isNotEmpty() -> Uri.parse("tg://msg?text=$encMsg")
                else -> Uri.parse("tg://")
            }
            val intent = Intent(Intent.ACTION_VIEW, uri).apply {
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            }
            startActivity(intent)
            val note = when {
                isUsername && msg.isNotEmpty() -> "📨 Telegramda @$cleanUser bilan chat ochildi va xabar tayyorlandi: \"$msg\""
                msg.isNotEmpty() -> "📨 Telegram ochildi — qabul qiluvchini tanlang (matn tayyor: \"$msg\")"
                isUsername -> "📨 Telegramda @$cleanUser chati ochildi."
                else -> "📨 Telegram ilovasi ochildi."
            }
            true to note
        } catch (e: Exception) {
            false to "Telegram ochilmadi: ${e.message}"
        }
    }

    @SuppressLint("MissingPermission")
    private fun answerIncomingCall(): String {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.O) {
            return errJson("Android 8+ talab qilinadi.")
        }
        if (!hasPerm(Manifest.permission.ANSWER_PHONE_CALLS)) {
            return errJson(
                "Qoʻngʻiroqqa javob berish uchun 📞 Qoʻngʻiroqlar ruxsati kerak.",
                needPerm = "calls"
            )
        }
        return try {
            val tm = getSystemService(Context.TELECOM_SERVICE) as TelecomManager
            @Suppress("DEPRECATION")
            tm.acceptRingingCall()
            okJson("📞 Goʻshak koʻtarildi! Suhbatlashishingiz mumkin, Dilshod aka.")
        } catch (e: Exception) {
            errJson("Goʻshakni koʻtarib boʻlmadi: ${e.message}")
        }
    }

    @SuppressLint("MissingPermission")
    private fun endActiveCall(): String {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.P) {
            return errJson("Android 9+ talab qilinadi.")
        }
        if (!hasPerm(Manifest.permission.ANSWER_PHONE_CALLS)) {
            return errJson(
                "Qoʻngʻiroqni oʻchirish uchun 📞 Qoʻngʻiroqlar ruxsati kerak.",
                needPerm = "calls"
            )
        }
        return try {
            val tm = getSystemService(Context.TELECOM_SERVICE) as TelecomManager
            @Suppress("DEPRECATION")
            val ended = tm.endCall()
            if (ended) okJson("📵 Qoʻngʻiroq yakunlandi.") else okJson("Hozir faol qoʻngʻiroq yoʻq.")
        } catch (e: Exception) {
            errJson("Qoʻngʻiroqni oʻchirib boʻlmadi: ${e.message}")
        }
    }

    @SuppressLint("MissingPermission")
    private fun makePhoneCall(raw: String): String {
        val q = raw.trim()
        if (q.isEmpty()) return errJson("Kimga yoki qaysi raqamga qoʻngʻiroq qilay?")

        var number = q
        var label = q
        if (!q.matches(Regex("^[+0-9\\s()-]{3,}$"))) {
            if (!hasPerm(Manifest.permission.READ_CONTACTS)) {
                return errJson(
                    "Kontaktlar ichidan '$q' ni topish uchun 👥 Kontaktlar ruxsati kerak.",
                    needPerm = "calls"
                )
            }
            val found = findPhoneByContactName(q)
                ?: return errJson("Kontaktlar orasida '$q' topilmadi.")
            label = "${found.first} (${found.second})"
            number = found.second
        }

        val cleanNum = number.replace(Regex("[^+0-9*#]"), "")
        val action = if (hasPerm(Manifest.permission.CALL_PHONE)) Intent.ACTION_CALL else Intent.ACTION_DIAL
        return try {
            val intent = Intent(action, Uri.parse("tel:$cleanNum")).apply {
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            }
            startActivity(intent)
            okJson(if (action == Intent.ACTION_CALL) "📞 $label ga qoʻngʻiroq qilinmoqda…" else "📲 $label raqami terish oynasida ochildi.")
        } catch (e: Exception) {
            errJson("Qoʻngʻiroq qilib boʻlmadi: ${e.message}")
        }
    }

    private fun setPhoneVolume(arg: String): String {
        val am = getSystemService(Context.AUDIO_SERVICE) as AudioManager
        val stream = AudioManager.STREAM_MUSIC
        val max = am.getStreamMaxVolume(stream).coerceAtLeast(1)
        val cur = am.getStreamVolume(stream)
        val low = arg.trim().lowercase(Locale.getDefault())
        val target = when {
            low in listOf("up", "+", "baland", "koʻtar", "kotar") -> (cur + max / 5).coerceAtMost(max)
            low in listOf("down", "-", "past", "pasaytir") -> (cur - max / 5).coerceAtLeast(0)
            low in listOf("mute", "0", "ochir", "oʻchir", "jim") -> 0
            low in listOf("max", "100", "full") -> max
            low.toIntOrNull() != null -> ((low.toInt().coerceIn(0, 100) * max) / 100)
            else -> cur
        }
        am.setStreamVolume(stream, target, AudioManager.FLAG_SHOW_UI)
        val pct = (target * 100) / max
        return okJson("🔊 Telefon ovozi: $pct%")
    }

    private fun toggleFlashlight(arg: String): String {
        return try {
            val cm = getSystemService(Context.CAMERA_SERVICE) as CameraManager
            val camId = cm.cameraIdList.firstOrNull() ?: return errJson("Kamera chirogʻi topilmadi.")
            val low = arg.trim().lowercase(Locale.getDefault())
            val next = when (low) {
                "on", "yoq", "1", "true" -> true
                "off", "ochir", "oʻchir", "0", "false" -> false
                else -> !torchOn
            }
            cm.setTorchMode(camId, next)
            torchOn = next
            okJson(if (next) "🔦 Telefon fonari YOQILDI." else "🔦 Telefon fonari OʻCHIRILDI.")
        } catch (e: Exception) {
            errJson("Fonar boshqarilmadi: ${e.message}")
        }
    }

    private fun setAlarmOrTimer(isTimer: Boolean, arg: String): String {
        return try {
            val raw = arg.trim()
            if (isTimer) {
                val mins = Regex("\\d+").find(raw)?.value?.toIntOrNull() ?: 5
                val intent = Intent(AlarmClock.ACTION_SET_TIMER).apply {
                    putExtra(AlarmClock.EXTRA_LENGTH, mins * 60)
                    putExtra(AlarmClock.EXTRA_MESSAGE, "J.A.R.V.I.S Taymer")
                    putExtra(AlarmClock.EXTRA_SKIP_UI, false)
                    addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                }
                startActivity(intent)
                okJson("⏱ $mins daqiqalik taymer oʻrnatildi!")
            } else {
                val m = Regex("(\\d{1,2})[:.](\\d{2})").find(raw)
                val h = m?.groupValues?.get(1)?.toIntOrNull()?.coerceIn(0, 23) ?: 7
                val min = m?.groupValues?.get(2)?.toIntOrNull()?.coerceIn(0, 59) ?: 0
                val intent = Intent(AlarmClock.ACTION_SET_ALARM).apply {
                    putExtra(AlarmClock.EXTRA_HOUR, h)
                    putExtra(AlarmClock.EXTRA_MINUTES, min)
                    putExtra(AlarmClock.EXTRA_MESSAGE, "J.A.R.V.I.S Budilnik")
                    addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                }
                startActivity(intent)
                okJson("⏰ Budilnik soat %02d:%02d ga oʻrnatildi!".format(h, min))
            }
        } catch (e: Exception) {
            errJson("Vaqt oʻrnatishda xatolik: ${e.message}")
        }
    }

    inner class AndroidBridge {

        @JavascriptInterface
        fun getPermissionsJson(): String {
            return JSONObject().apply {
                put("is_android", true)
                put("sdk_int", Build.VERSION.SDK_INT)
                put("mic", hasPerm(Manifest.permission.RECORD_AUDIO))
                put("camera", hasPerm(Manifest.permission.CAMERA))
                put("phone_state", hasPerm(Manifest.permission.READ_PHONE_STATE))
                put(
                    "answer_calls",
                    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O)
                        hasPerm(Manifest.permission.ANSWER_PHONE_CALLS)
                    else true
                )
                put("call_phone", hasPerm(Manifest.permission.CALL_PHONE))
                put("contacts", hasPerm(Manifest.permission.READ_CONTACTS))
                put(
                    "post_notifications",
                    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU)
                        hasPerm(Manifest.permission.POST_NOTIFICATIONS)
                    else true
                )
                put("notification_listener", isNotificationListenerEnabled())
                put("accessibility", isAccessibilityEnabled())
                put("enabled_media", prefs.getBoolean("enabled_media", true))
                put("enabled_calls", prefs.getBoolean("enabled_calls", true))
                put("enabled_telegram", prefs.getBoolean("enabled_telegram", true))
                put("enabled_accessibility", prefs.getBoolean("enabled_accessibility", true))
                put("announce_calls", prefs.getBoolean("announce_calls", true))
                put("announce_telegram", prefs.getBoolean("announce_telegram", true))
                put("call_state", JarvisCallReceiver.lastState)
            }.toString()
        }

        @JavascriptInterface
        fun setDevicePrefs(announceCalls: Boolean, announceTelegram: Boolean) {
            prefs.edit()
                .putBoolean("announce_calls", announceCalls)
                .putBoolean("announce_telegram", announceTelegram)
                .apply()
        }

        @JavascriptInterface
        fun revokePermission(which: String, openSystem: Boolean) {
            runOnUiThread {
                val k = which.lowercase(Locale.getDefault())
                val ed = prefs.edit()
                when (k) {
                    "media", "mic", "camera" -> {
                        ed.putBoolean("enabled_media", false)
                    }
                    "calls", "phone", "contacts" -> {
                        ed.putBoolean("enabled_calls", false)
                        ed.putBoolean("announce_calls", false)
                    }
                    "notification_listener", "telegram" -> {
                        ed.putBoolean("enabled_telegram", false)
                        ed.putBoolean("announce_telegram", false)
                        JarvisNotificationListener.history.clear()
                    }
                    "accessibility", "apps" -> {
                        ed.putBoolean("enabled_accessibility", false)
                        try {
                            JarvisAccessibilityService.instance?.disableSelf()
                        } catch (_: Exception) {}
                    }
                    "all" -> {
                        ed.putBoolean("enabled_media", false)
                        ed.putBoolean("enabled_calls", false)
                        ed.putBoolean("enabled_telegram", false)
                        ed.putBoolean("enabled_accessibility", false)
                        ed.putBoolean("announce_calls", false)
                        ed.putBoolean("announce_telegram", false)
                        JarvisNotificationListener.history.clear()
                        try {
                            JarvisAccessibilityService.instance?.disableSelf()
                        } catch (_: Exception) {}
                    }
                }
                ed.apply()

                if (openSystem) {
                    val intent = when (k) {
                        "notification_listener", "telegram" ->
                            Intent(Settings.ACTION_NOTIFICATION_LISTENER_SETTINGS)
                        "accessibility", "apps" ->
                            Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS)
                        else ->
                            Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS).apply {
                                data = Uri.parse("package:$packageName")
                            }
                    }.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                    try {
                        startActivity(intent)
                    } catch (_: Exception) {}
                }
                pushJsEvent("window.onJarvisPermissionsChanged && window.onJarvisPermissionsChanged()")
            }
        }

        @JavascriptInterface
        fun requestPermission(which: String) {
            runOnUiThread {
                val k = which.lowercase(Locale.getDefault())
                when (k) {
                    "mic", "camera", "media" -> {
                        prefs.edit().putBoolean("enabled_media", true).apply()
                        val perms = mutableListOf(Manifest.permission.RECORD_AUDIO, Manifest.permission.CAMERA)
                        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                            perms.add(Manifest.permission.POST_NOTIFICATIONS)
                        }
                        val missing = perms.filter { !hasPerm(it) }
                        if (missing.isNotEmpty()) {
                            ActivityCompat.requestPermissions(this@MainActivity, missing.toTypedArray(), 2001)
                        } else {
                            pushJsEvent("window.onJarvisPermissionsChanged && window.onJarvisPermissionsChanged()")
                        }
                    }
                    "calls", "phone", "contacts" -> {
                        prefs.edit().putBoolean("enabled_calls", true).putBoolean("announce_calls", true).apply()
                        val perms = mutableListOf(
                            Manifest.permission.READ_PHONE_STATE,
                            Manifest.permission.READ_CALL_LOG,
                            Manifest.permission.CALL_PHONE,
                            Manifest.permission.READ_CONTACTS
                        )
                        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                            perms.add(Manifest.permission.ANSWER_PHONE_CALLS)
                        }
                        val missing = perms.filter { !hasPerm(it) }
                        if (missing.isNotEmpty()) {
                            ActivityCompat.requestPermissions(this@MainActivity, missing.toTypedArray(), 2002)
                        } else {
                            pushJsEvent("window.onJarvisPermissionsChanged && window.onJarvisPermissionsChanged()")
                        }
                    }
                    "all" -> {
                        prefs.edit()
                            .putBoolean("enabled_media", true)
                            .putBoolean("enabled_calls", true)
                            .putBoolean("enabled_telegram", true)
                            .putBoolean("enabled_accessibility", true)
                            .putBoolean("announce_calls", true)
                            .putBoolean("announce_telegram", true)
                            .apply()
                        val perms = mutableListOf(
                            Manifest.permission.RECORD_AUDIO,
                            Manifest.permission.CAMERA,
                            Manifest.permission.READ_PHONE_STATE,
                            Manifest.permission.READ_CALL_LOG,
                            Manifest.permission.CALL_PHONE,
                            Manifest.permission.READ_CONTACTS
                        )
                        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                            perms.add(Manifest.permission.ANSWER_PHONE_CALLS)
                        }
                        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                            perms.add(Manifest.permission.POST_NOTIFICATIONS)
                        }
                        ActivityCompat.requestPermissions(this@MainActivity, perms.toTypedArray(), 2003)
                    }
                    "notification_listener", "telegram" -> {
                        prefs.edit().putBoolean("enabled_telegram", true).putBoolean("announce_telegram", true).apply()
                        if (!isNotificationListenerEnabled()) {
                            startActivity(
                                Intent(Settings.ACTION_NOTIFICATION_LISTENER_SETTINGS)
                                    .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                            )
                        } else {
                            pushJsEvent("window.onJarvisPermissionsChanged && window.onJarvisPermissionsChanged()")
                        }
                    }
                    "accessibility", "apps" -> {
                        prefs.edit().putBoolean("enabled_accessibility", true).apply()
                        if (!isAccessibilityEnabled()) {
                            startActivity(
                                Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS)
                                    .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                            )
                        } else {
                            pushJsEvent("window.onJarvisPermissionsChanged && window.onJarvisPermissionsChanged()")
                        }
                    }
                    else -> {
                        startActivity(
                            Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS).apply {
                                data = Uri.parse("package:$packageName")
                                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                            }
                        )
                    }
                }
            }
        }

        @JavascriptInterface
        fun deviceAction(action: String, arg: String): String {
            return try {
                when (action.lowercase(Locale.getDefault())) {
                    "play_youtube" -> {
                        val (ok, txt) = playYouTube(arg)
                        if (ok) okJson(txt) else errJson(txt)
                    }
                    "open_app" -> {
                        val (ok, txt) = launchAppByName(arg)
                        if (ok) okJson(txt) else errJson(txt)
                    }
                    "send_telegram" -> {
                        val (ok, txt) = sendTelegram(arg)
                        if (ok) okJson(txt) else errJson(txt)
                    }
                    "answer_call" -> {
                        if (!prefs.getBoolean("enabled_calls", true)) {
                            errJson("Qoʻngʻiroqlar ruxsati panelda oʻchirilgan.", needPerm = "calls")
                        } else answerIncomingCall()
                    }
                    "end_call" -> {
                        if (!prefs.getBoolean("enabled_calls", true)) {
                            errJson("Qoʻngʻiroqlar ruxsati panelda oʻchirilgan.", needPerm = "calls")
                        } else endActiveCall()
                    }
                    "make_call" -> {
                        if (!prefs.getBoolean("enabled_calls", true)) {
                            errJson("Qoʻngʻiroqlar ruxsati panelda oʻchirilgan.", needPerm = "calls")
                        } else makePhoneCall(arg)
                    }
                    "get_telegram_messages" -> {
                        if (!prefs.getBoolean("enabled_telegram", true) || !isNotificationListenerEnabled()) {
                            return errJson(
                                "Telegram xabarlarini oʻqish va tahlil qilish uchun 📩 Bildirishnoma ruxsatini yoqing.",
                                needPerm = "notification_listener"
                            )
                        }
                        val lim = arg.trim().toIntOrNull()?.coerceIn(1, 50) ?: 20
                        val rawJson = JarvisNotificationListener.getMessagesJson(telegramOnly = true, limit = lim)
                        okJson("OK", JSONObject().put("messages", JSONArray(rawJson)))
                    }
                    "get_notifications" -> {
                        if (!prefs.getBoolean("enabled_telegram", true) || !isNotificationListenerEnabled()) {
                            return errJson(
                                "Bildirishnomalarni oʻqish uchun 📩 Bildirishnoma ruxsatini yoqing.",
                                needPerm = "notification_listener"
                            )
                        }
                        val lim = arg.trim().toIntOrNull()?.coerceIn(1, 50) ?: 20
                        val rawJson = JarvisNotificationListener.getMessagesJson(telegramOnly = false, limit = lim)
                        okJson("OK", JSONObject().put("messages", JSONArray(rawJson)))
                    }
                    "set_volume" -> setPhoneVolume(arg)
                    "flashlight" -> {
                        if (!prefs.getBoolean("enabled_media", true)) {
                            errJson("Kamera/Fonar ruxsati panelda oʻchirilgan.", needPerm = "media")
                        } else toggleFlashlight(arg)
                    }
                    "set_alarm" -> setAlarmOrTimer(false, arg)
                    "set_timer" -> setAlarmOrTimer(true, arg)
                    "open_url" -> {
                        val u = arg.trim().let { if (it.startsWith("http")) it else "https://$it" }
                        startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(u)).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
                        okJson("🌐 Ochildi: $u")
                    }
                    "open_settings" -> {
                        val act = when (arg.trim().lowercase(Locale.getDefault())) {
                            "wifi" -> Settings.ACTION_WIFI_SETTINGS
                            "bluetooth" -> Settings.ACTION_BLUETOOTH_SETTINGS
                            "notifications" -> Settings.ACTION_NOTIFICATION_LISTENER_SETTINGS
                            "accessibility" -> Settings.ACTION_ACCESSIBILITY_SETTINGS
                            else -> Settings.ACTION_SETTINGS
                        }
                        startActivity(Intent(act).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
                        okJson("⚙ Telefon sozlamalari ochildi.")
                    }
                    "system_nav" -> {
                        if (!prefs.getBoolean("enabled_accessibility", true) || !JarvisAccessibilityService.isRunning()) {
                            return errJson(
                                "Tizim tugmalarini boshqarish uchun 🤖 Ilovalarni boshqarish (Accessibility) ruxsatini yoqing.",
                                needPerm = "accessibility"
                            )
                        }
                        val ok = JarvisAccessibilityService.runGlobalNav(arg.trim())
                        if (ok) okJson("✅ Tizim buyrugʻi bajarildi ($arg).") else errJson("Tizim buyrugʻi bajarilmadi.")
                    }
                    else -> errJson("Nomaʼlum qurilma buyrugʻi: $action")
                }
            } catch (e: Exception) {
                errJson("Qurilma buyrugʻi xatosi: ${e.message}")
            }
        }

        @JavascriptInterface
        fun speak(text: String): Boolean {
            if (!ttsReady) return false
            runOnUiThread {
                stopNativeAudio()
                tts?.speak(text.take(700), TextToSpeech.QUEUE_FLUSH, null, "jarvis-utterance")
            }
            return true
        }

        @JavascriptInterface
        fun playBase64Audio(b64: String, ext: String): Boolean {
            Thread {
                try {
                    val bytes = Base64.decode(b64, Base64.DEFAULT)
                    val safeExt = if (ext == "mp3" || ext == "ogg") ext else "wav"
                    val tmp = File(cacheDir, "jarvis_reply.$safeExt")
                    tmp.writeBytes(bytes)
                    runOnUiThread {
                        try {
                            tts?.stop()
                            stopNativeAudio()
                            val mp = MediaPlayer()
                            mp.setAudioAttributes(
                                AudioAttributes.Builder()
                                    .setUsage(AudioAttributes.USAGE_MEDIA)
                                    .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
                                    .build()
                            )
                            mp.setDataSource(tmp.absolutePath)
                            mp.setOnPreparedListener { it.start() }
                            mp.setOnCompletionListener { stopNativeAudio() }
                            mp.setOnErrorListener { _, _, _ -> stopNativeAudio(); true }
                            mp.prepareAsync()
                            mediaPlayer = mp
                        } catch (_: Exception) {
                            stopNativeAudio()
                        }
                    }
                } catch (_: Exception) {}
            }.start()
            return true
        }

        @JavascriptInterface
        fun stopSpeaking() {
            runOnUiThread {
                tts?.stop()
                stopNativeAudio()
            }
        }
    }

    override fun onDestroy() {
        JarvisCallReceiver.onCallStateChanged = null
        JarvisNotificationListener.onNewMessage = null
        tts?.stop()
        tts?.shutdown()
        stopNativeAudio()
        super.onDestroy()
    }
}

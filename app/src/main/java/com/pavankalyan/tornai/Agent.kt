package com.pavankalyan.tornai

import android.app.AlarmManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.media.AudioManager
import android.net.Uri
import android.os.Build
import android.provider.AlarmClock
import android.provider.CalendarContract
import android.provider.ContactsContract
import android.view.KeyEvent
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONArray
import org.json.JSONObject
import java.util.Calendar
import java.util.concurrent.TimeUnit

data class PlannedAction(val action: String, val label: String, val risk: Risk, val payload: String)

object Language {
    fun detect(text: String): String {
        val t = text.lowercase()
        if (text.any { it in '\u0C00'..'\u0C7F' }) return "te"
        if (text.any { it in '\u0900'..'\u097F' }) return "hi"
        val romanTelugu = listOf("nenu", "meeru", "cheyyali", "cheppu", "gurthu", "erraju", "eroju", "em ", "enti", "kavali", "cheyyi", "pettuko", "undhi", "leda")
        if (romanTelugu.any { t.contains(it) }) return "te-roman"
        val french = listOf("bonjour", "merci", "ouvre", "cherche", "rappelle", "souviens", "quel", "comment", "s'il")
        if (french.any { t.contains(it) }) return "fr"
        val hindiRoman = listOf("mera", "mujhe", "yaad rakho", "kya", "hai", "karo", "batao")
        if (hindiRoman.any { t.contains(it) }) return "hi-roman"
        return "en"
    }
    fun ttsLocale(lang: String): java.util.Locale = when (lang) {
        "te", "te-roman" -> java.util.Locale("te", "IN")
        "hi", "hi-roman" -> java.util.Locale("hi", "IN")
        "fr" -> java.util.Locale.FRENCH
        else -> java.util.Locale("en", "IN")
    }
    fun recognitionTag(lang: String): String = when (lang) {
        "te", "te-roman" -> "te-IN"; "hi", "hi-roman" -> "hi-IN"; "fr" -> "fr-FR"; else -> "en-IN"
    }
}

/**
 * Local multi-action planner. Deterministic handlers execute concrete supported
 * actions only; open-ended reasoning is delegated to the configured AI provider
 * (see ProviderClient) and is never faked with canned replies.
 */
object Planner {
    fun parse(raw: String): List<PlannedAction> {
        val text = raw.trim().removePrefix("Torn,").removePrefix("torn,").removePrefix("Hey Torn").trim()
        val parts = text.split(Regex("(?i)\\s+(?:and then|then|and also|;|\\band\\b)\\s+"))
            .map { it.trim() }.filter { it.isNotBlank() }
        val actions = parts.mapNotNull { parseOne(it) }
        return if (actions.isEmpty()) listOf(PlannedAction("CHAT", "Ask AI provider", Risk.LOW, text)) else actions
    }

    private fun parseOne(s: String): PlannedAction? {
        val t = s.lowercase()
        // Memory
        Regex("(?i)(?:remember that|remember|gurthu pettuko|yaad rakho|souviens-toi que|souviens-toi de)\\s+(.+)").find(s)?.let {
            return PlannedAction("SAVE_MEMORY", "Save to memory", Risk.MEDIUM, it.groupValues[1].trim())
        }
        // Reminder relative
        Regex("(?i)(?:remind me|rappelle-moi|gurthu cheyyi)(?:\\s+in\\s+(\\d+)\\s*(minutes?|mins?|hours?|hrs?))?(?:\\s+to\\s+|\\s+de\\s+|\\s+)(.+)").find(s)?.let { m ->
            val n = m.groupValues[1].toLongOrNull()
            val unit = m.groupValues[2]
            val what = m.groupValues[3].trim()
            if (n != null && what.isNotBlank()) {
                val mins = if (unit.startsWith("h")) n * 60 else n
                return PlannedAction("REMINDER", "Reminder in $mins min: $what", Risk.MEDIUM, "$mins|$what")
            }
        }
        Regex("(?i)(?:remind me|rappelle-moi)\\s+at\\s+(\\d{1,2})[:.](\\d{2})\\s+(?:to\\s+)?(.+)").find(s)?.let { m ->
            return PlannedAction("REMINDER_AT", "Reminder at ${m.groupValues[1]}:${m.groupValues[2]}", Risk.MEDIUM,
                "${m.groupValues[1]}:${m.groupValues[2]}|${m.groupValues[3].trim()}")
        }
        // Timer
        Regex("(?i)(?:set )?(?:a )?timer (?:for )?(\\d+)\\s*(seconds?|secs?|minutes?|mins?)").find(s)?.let { m ->
            val n = m.groupValues[1].toInt()
            val secs = if (m.groupValues[2].startsWith("m")) n * 60 else n
            return PlannedAction("TIMER", "Timer $secs seconds", Risk.LOW, secs.toString())
        }
        // Alarm
        Regex("(?i)(?:set )?(?:an )?alarm (?:for |at )?(\\d{1,2})[:.](\\d{2})").find(s)?.let { m ->
            return PlannedAction("ALARM", "Alarm ${m.groupValues[1]}:${m.groupValues[2]}", Risk.MEDIUM,
                "${m.groupValues[1]}:${m.groupValues[2]}")
        }
        // Notifications
        if (t.contains("notification") || t.contains("notifications")) {
            return PlannedAction("NOTIFICATIONS", "Summarize authorized notifications", Risk.LOW, "")
        }
        // Screen
        Regex("(?i)(?:click|tap|press)\\s+(.+?)\\s+on (?:the )?screen").find(s)?.let {
            return PlannedAction("SCREEN_CLICK", "Tap '${it.groupValues[1]}' on screen", Risk.HIGH, it.groupValues[1].trim())
        }
        if (t.contains("screen") && (t.contains("explain") || t.contains("what") || t.contains("read") || t.contains("displayed"))) {
            return PlannedAction("SCREEN_TEXT", "Read visible screen text", Risk.LOW, "")
        }
        // Message / email drafts (HIGH: prepared only sends)
        Regex("(?i)(?:prepare|draft|write|send)?\\s*(?:a )?(?:message|text|sms)(?:\\s+to\\s+(.+?))?(?:\\s+saying\\s+|:\\s*)(.+)").find(s)?.let { m ->
            val to = m.groupValues[1].trim(); val body = m.groupValues[2].trim()
            if (body.isNotBlank()) return PlannedAction("SMS_DRAFT", "Prepare message draft", Risk.HIGH, "$to|$body")
        }
        Regex("(?i)(?:prepare|draft|write|send)?\\s*(?:an )?email(?:\\s+to\\s+(\\S+))?(?:\\s+saying\\s+|\\s+about\\s+|:\\s*)(.+)").find(s)?.let { m ->
            val to = m.groupValues[1].trim(); val body = m.groupValues[2].trim()
            if (body.isNotBlank()) return PlannedAction("EMAIL_DRAFT", "Prepare email draft", Risk.HIGH, "$to|$body")
        }
        // Calendar
        Regex("(?i)(?:add|create|schedule)\\s+(?:a\\s+)?(?:calendar\\s+)?event\\s+(.+)").find(s)?.let {
            return PlannedAction("CALENDAR", "Create calendar event", Risk.MEDIUM, it.groupValues[1].trim())
        }
        // Contacts
        Regex("(?i)(?:find|search)\\s+(?:contact\\s+)?(.+?)\\s+in contacts").find(s)?.let {
            return PlannedAction("CONTACT_SEARCH", "Search contacts", Risk.LOW, it.groupValues[1].trim())
        }
        // Media
        if (t.contains("pause") && (t.contains("music") || t.contains("media") || t.contains("song"))) return PlannedAction("MEDIA", "Pause media", Risk.LOW, "pause")
        if (t.contains("next song") || t.contains("next track")) return PlannedAction("MEDIA", "Next track", Risk.LOW, "next")
        if (t.contains("previous song") || t.contains("previous track")) return PlannedAction("MEDIA", "Previous track", Risk.LOW, "prev")
        if (t == "play" || t.contains("resume music") || t.contains("play music")) return PlannedAction("MEDIA", "Play media", Risk.LOW, "play")
        // Web search
        Regex("(?i)(?:search for|search|google|cherche|find)\\s+(.+)").find(s)?.let { m ->
            val q = m.groupValues[1].trim()
            if (q.isNotBlank() && !t.contains("contact")) return PlannedAction("WEB_SEARCH", "Web search: $q", Risk.LOW, q)
        }
        // Open app / website
        Regex("(?i)(?:open|launch|ouvre)\\s+(.+)").find(s)?.let { m ->
            val target = m.groupValues[1].trim().removeSuffix(" app")
            if (target.isNotBlank()) return PlannedAction("OPEN", "Open $target", Risk.LOW, target)
        }
        return null
    }
}

class Executor(private val context: Context, private val store: Store, private val settings: SecureSettings) {

    /** Returns a human result. Throws IllegalStateException with a clear reason when blocked. */
    fun execute(action: PlannedAction, confirmed: Boolean): String {
        // Permission enforcement
        when (settings.securityMode) {
            "guest" -> if (action.risk != Risk.LOW)
                throw IllegalStateException("Blocked: guest mode allows LOW actions only.")
            "privacy" -> if (action.action == "SAVE_MEMORY" || action.action == "NOTIFICATIONS" || action.action == "SCREEN_TEXT")
                throw IllegalStateException("Blocked: privacy mode is on. Turn it off in Security Center to allow this.")
            "high" -> if (action.risk == Risk.MEDIUM && !confirmed)
                throw IllegalStateException("Confirmation required: high-security mode confirms MEDIUM actions too.")
        }
        if (action.risk == Risk.HIGH && !confirmed)
            throw IllegalStateException("Confirmation required for this HIGH-risk action.")

        val result = when (action.action) {
            "SAVE_MEMORY" -> {
                if (Security.credentialLike(action.payload))
                    throw IllegalStateException("Refused: Torn AI never stores passwords, OTPs or credentials in memory.")
                store.addMemory("Personal", action.payload)
                "Saved to memory: ${action.payload}"
            }
            "REMINDER" -> {
                val (mins, what) = action.payload.split("|", limit = 2)
                val at = System.currentTimeMillis() + mins.toLong() * 60_000
                scheduleReminder(what, at)
                "Reminder set for ${mins} minute(s) from now: $what"
            }
            "REMINDER_AT" -> {
                val (time, what) = action.payload.split("|", limit = 2)
                val (h, m) = time.split(":").map { it.toInt() }
                val cal = Calendar.getInstance().apply {
                    set(Calendar.HOUR_OF_DAY, h); set(Calendar.MINUTE, m); set(Calendar.SECOND, 0)
                    if (timeInMillis <= System.currentTimeMillis()) add(Calendar.DAY_OF_YEAR, 1)
                }
                scheduleReminder(what, cal.timeInMillis)
                "Reminder set for $time: $what"
            }
            "TIMER" -> {
                val secs = action.payload.toInt()
                val intent = Intent(AlarmClock.ACTION_SET_TIMER).apply {
                    putExtra(AlarmClock.EXTRA_LENGTH, secs)
                    putExtra(AlarmClock.EXTRA_MESSAGE, "Torn AI timer")
                    putExtra(AlarmClock.EXTRA_SKIP_UI, false)
                    addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                }
                context.startActivity(intent)
                "Timer of $secs seconds handed to the Clock app."
            }
            "ALARM" -> {
                val (h, m) = action.payload.split(":").map { it.toInt() }
                val intent = Intent(AlarmClock.ACTION_SET_ALARM).apply {
                    putExtra(AlarmClock.EXTRA_HOUR, h); putExtra(AlarmClock.EXTRA_MINUTES, m)
                    putExtra(AlarmClock.EXTRA_MESSAGE, "Torn AI alarm")
                    addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                }
                context.startActivity(intent)
                "Alarm $h:${m.toString().padStart(2, '0')} handed to the Clock app."
            }
            "OPEN" -> openTarget(action.payload)
            "WEB_SEARCH" -> {
                val url = "https://www.google.com/search?q=" + Uri.encode(action.payload)
                context.startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(url)).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
                "Opened web search for '${action.payload}'."
            }
            "SMS_DRAFT" -> {
                val (to, body) = action.payload.split("|", limit = 2)
                val uri = if (to.isBlank()) Uri.parse("smsto:") else Uri.parse("smsto:" + Uri.encode(to))
                val intent = Intent(Intent.ACTION_SENDTO, uri).apply {
                    putExtra("sms_body", body); addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                }
                context.startActivity(intent)
                "Message draft prepared in your messaging app. Nothing was sent — you press send."
            }
            "EMAIL_DRAFT" -> {
                val (to, body) = action.payload.split("|", limit = 2)
                val intent = Intent(Intent.ACTION_SENDTO, Uri.parse("mailto:" + Uri.encode(to))).apply {
                    putExtra(Intent.EXTRA_TEXT, body); addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                }
                context.startActivity(intent)
                "Email draft prepared. Nothing was sent — you press send."
            }
            "CALENDAR" -> {
                val intent = Intent(Intent.ACTION_INSERT).apply {
                    data = CalendarContract.Events.CONTENT_URI
                    putExtra(CalendarContract.Events.TITLE, action.payload)
                    addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                }
                context.startActivity(intent)
                "Calendar event form opened with title '${action.payload}'. Confirm the time there to save it."
            }
            "CONTACT_SEARCH" -> searchContacts(action.payload)
            "MEDIA" -> media(action.payload)
            "NOTIFICATIONS" -> NotificationStore.summary()
            "SCREEN_TEXT" -> AccessibilityStore.snapshotText()
            "SCREEN_CLICK" -> AccessibilityStore.clickByText(action.payload)
            else -> throw IllegalStateException("Unsupported action ${action.action}.")
        }
        store.audit("action.${action.action.lowercase()}", "${action.label} -> $result".take(300))
        return result
    }

    private fun scheduleReminder(text: String, atMillis: Long) {
        val id = store.addReminder(text, atMillis)
        val intent = Intent(context, ReminderReceiver::class.java).apply {
            putExtra("id", id); putExtra("text", text)
        }
        val pi = PendingIntent.getBroadcast(
            context, id.toInt(), intent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
        val am = context.getSystemService(Context.ALARM_SERVICE) as AlarmManager
        val canExact = Build.VERSION.SDK_INT < 31 || am.canScheduleExactAlarms()
        if (canExact) {
            am.setExactAndAllowWhileIdle(AlarmManager.RTC_WAKEUP, atMillis, pi)
        } else {
            am.setAndAllowWhileIdle(AlarmManager.RTC_WAKEUP, atMillis, pi)
        }
        store.audit("reminder.schedule", "$text at $atMillis exact=$canExact")
    }

    fun installedApps(): List<Pair<String, String>> {
        val pm = context.packageManager
        val intent = Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_LAUNCHER)
        return pm.queryIntentActivities(intent, 0)
            .map { it.loadLabel(pm).toString() to it.activityInfo.packageName }
            .distinctBy { it.second }.sortedBy { it.first.lowercase() }
    }

    private fun openTarget(target: String): String {
        val t = target.trim()
        if (t.contains(".") && !t.contains(" ")) {
            val url = if (t.startsWith("http")) t else "https://$t"
            context.startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(url)).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
            return "Opened $url."
        }
        val match = installedApps().firstOrNull { it.first.equals(t, ignoreCase = true) }
            ?: installedApps().firstOrNull { it.first.contains(t, ignoreCase = true) }
            ?: throw IllegalStateException("I could not find an installed app matching '$t'. Check Phone Control for the app list.")
        val launch = context.packageManager.getLaunchIntentForPackage(match.second)
            ?: throw IllegalStateException("App '${match.first}' has no launchable screen.")
        context.startActivity(launch.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
        return "Opened ${match.first}."
    }

    private fun searchContacts(query: String): String {
        val uri = Uri.withAppendedPath(ContactsContract.Contacts.CONTENT_FILTER_URI, Uri.encode(query))
        val names = mutableListOf<String>()
        context.contentResolver.query(uri, arrayOf(ContactsContract.Contacts.DISPLAY_NAME), null, null, null)?.use { c ->
            while (c.moveToNext() && names.size < 10) names += c.getString(0) ?: ""
        } ?: throw IllegalStateException("Contacts permission not granted yet. Grant it in Phone Control.")
        return if (names.isEmpty()) "No contacts matching '$query'."
        else "Contacts matching '$query': " + names.joinToString(", ")
    }

    private fun media(cmd: String): String {
        val am = context.getSystemService(Context.AUDIO_SERVICE) as AudioManager
        val key = when (cmd) {
            "pause" -> KeyEvent.KEYCODE_MEDIA_PAUSE
            "play" -> KeyEvent.KEYCODE_MEDIA_PLAY
            "next" -> KeyEvent.KEYCODE_MEDIA_NEXT
            "prev" -> KeyEvent.KEYCODE_MEDIA_PREVIOUS
            else -> KeyEvent.KEYCODE_MEDIA_PLAY_PAUSE
        }
        am.dispatchMediaKeyEvent(KeyEvent(KeyEvent.ACTION_DOWN, key))
        am.dispatchMediaKeyEvent(KeyEvent(KeyEvent.ACTION_UP, key))
        return "Media command sent: $cmd."
    }
}

/**
 * Genuine AI provider client. Key comes from Keystore-backed encrypted storage,
 * is sent only to the configured HTTPS endpoint, and is never logged or hardcoded.
 * Unconfigured => honest error; local actions still work.
 */
object ProviderClient {
    private val http = OkHttpClient.Builder()
        .connectTimeout(20, TimeUnit.SECONDS).readTimeout(60, TimeUnit.SECONDS).build()

    fun isConfigured(settings: SecureSettings): Boolean =
        settings.hasProviderKey() && settings.providerModel.isNotBlank()

    fun chat(settings: SecureSettings, history: List<ChatMsg>, memories: List<MemoryItem>, userText: String): String {
        if (!isConfigured(settings)) {
            throw IllegalStateException(
                "AI provider not configured yet. Add your provider, model and API key in Settings " +
                "(the key stays in Android Keystore-backed encrypted storage). Local actions — reminders, " +
                "timers, memory, opening apps/sites, drafts — work without it."
            )
        }
        val lang = Language.detect(userText)
        val system = buildString {
            append("You are Torn AI, the personal AI assistant of ${settings.ownerName}. ")
            if (settings.addressAs.isNotBlank()) append("Address them as \"${settings.addressAs}\". ")
            append("Reply in the language they used (detected: $lang). Support English, Telugu, Hindi, French, mixed language and Romanized Telugu. ")
            append("Be genuinely helpful, concise and honest. Never claim an action was completed unless a tool result says so. ")
            append("If they ask for phone actions you cannot perform directly, say what Torn AI can prepare and that they must confirm HIGH-risk actions. ")
            if (memories.isNotEmpty()) {
                append("\nOwner-approved memory:\n")
                memories.take(30).forEach { append("- [${it.category}] ${it.text}\n") }
            } else {
                append("\nMemory is empty. Do not assume any routine, schedule or preference; ask when needed.")
            }
        }
        return when (settings.provider) {
            "gemini" -> gemini(settings, system, history, userText)
            else -> openAiCompatible(settings, system, history, userText)
        }
    }

    private fun openAiCompatible(settings: SecureSettings, system: String, history: List<ChatMsg>, userText: String): String {
        val endpoint = settings.providerEndpoint.ifBlank { "https://api.openai.com/v1/chat/completions" }
        require(endpoint.startsWith("https://") || endpoint.contains("localhost") || endpoint.contains("192.168.")) {
            "Provider endpoint must be HTTPS."
        }
        val messages = JSONArray().put(JSONObject().put("role", "system").put("content", system))
        history.takeLast(20).forEach {
            messages.put(JSONObject().put("role", if (it.role == "user") "user" else "assistant").put("content", it.text))
        }
        messages.put(JSONObject().put("role", "user").put("content", userText))
        val body = JSONObject().put("model", settings.providerModel).put("messages", messages).toString()
        val request = Request.Builder().url(endpoint)
            .header("Authorization", "Bearer " + settings.providerKey())
            .post(body.toRequestBody("application/json".toMediaType())).build()
        http.newCall(request).execute().use { resp ->
            val text = resp.body?.string() ?: ""
            if (!resp.isSuccessful) throw IllegalStateException("Provider error HTTP ${resp.code}. Check model/endpoint/key in Settings.")
            val json = JSONObject(text)
            return json.getJSONArray("choices").getJSONObject(0).getJSONObject("message").getString("content").trim()
        }
    }

    private fun gemini(settings: SecureSettings, system: String, history: List<ChatMsg>, userText: String): String {
        val endpoint = settings.providerEndpoint.ifBlank {
            "https://generativelanguage.googleapis.com/v1beta/models/${settings.providerModel}:generateContent"
        }
        val contents = JSONArray()
        history.takeLast(20).forEach {
            contents.put(JSONObject().put("role", if (it.role == "user") "user" else "model")
                .put("parts", JSONArray().put(JSONObject().put("text", it.text))))
        }
        contents.put(JSONObject().put("role", "user")
            .put("parts", JSONArray().put(JSONObject().put("text", userText))))
        val body = JSONObject()
            .put("systemInstruction", JSONObject().put("parts", JSONArray().put(JSONObject().put("text", system))))
            .put("contents", contents).toString()
        val request = Request.Builder().url(endpoint)
            .header("x-goog-api-key", settings.providerKey())
            .post(body.toRequestBody("application/json".toMediaType())).build()
        http.newCall(request).execute().use { resp ->
            val text = resp.body?.string() ?: ""
            if (!resp.isSuccessful) throw IllegalStateException("Gemini error HTTP ${resp.code}. Check model/key in Settings.")
            val json = JSONObject(text)
            return json.getJSONArray("candidates").getJSONObject(0)
                .getJSONObject("content").getJSONArray("parts").getJSONObject(0).getString("text").trim()
        }
    }
}

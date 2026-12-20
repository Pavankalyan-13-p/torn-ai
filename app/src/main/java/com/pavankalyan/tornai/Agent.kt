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
        val text = raw.trim()
            .removePrefix("Torn AI,").removePrefix("torn ai,")
            .removePrefix("Hey Torn AI").removePrefix("hey torn ai")
            .removePrefix("Torn,").removePrefix("torn,")
            .removePrefix("Hey Torn").removePrefix("hey torn")
            .trim()
        val parts = text.split(Regex("(?i)\\s+(?:and then|then|and also|;|\\band\\b)\\s+"))
            .map { it.trim() }.filter { it.isNotBlank() }
        val actions = parts.mapNotNull { parseOne(it) }
        return if (actions.isEmpty()) listOf(PlannedAction("CHAT", "Ask AI provider", Risk.LOW, text)) else actions
    }

    private fun parseOne(s: String): PlannedAction? {
        val t = s.lowercase()
        // Memory retrieval (natural-language questions about saved memories)
        if (Regex("(?i)(what|which|show|list|tell|do you|did i|recall).*(remember|memor(?:y|ies)|saved|gurthu|yaad)").containsMatchIn(s) ||
            Regex("(?i)^(?:remember|memories|my memories)\\??$").matches(t)
        ) {
            return PlannedAction("MEMORY_QUERY", "Search saved memories", Risk.LOW, s)
        }
        // Memory save
        Regex("(?i)(?:remember that|remember|gurthu pettuko|yaad rakho|souviens-toi que|souviens-toi de)\\s+(.+)").find(s)?.let {
            return PlannedAction("SAVE_MEMORY", "Save to memory", Risk.MEDIUM, it.groupValues[1].trim())
        }
        // List reminders
        if (Regex("(?i)(?:what|show|list|my).*(reminders?)").containsMatchIn(s)) {
            return PlannedAction("LIST_REMINDERS", "List reminders", Risk.LOW, "")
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
        // YouTube search / play on YouTube
        Regex("(?i)(?:play|search|find)\\s+(.+?)\\s+on\\s+youtube").find(s)?.let { m ->
            val q = m.groupValues[1].trim()
            if (q.isNotBlank()) return PlannedAction("YOUTUBE_SEARCH", "Search YouTube: $q", Risk.LOW, q)
        }
        Regex("(?i)search\\s+youtube\\s+(?:for\\s+)?(.+)").find(s)?.let { m ->
            val q = m.groupValues[1].trim()
            if (q.isNotBlank()) return PlannedAction("YOUTUBE_SEARCH", "Search YouTube: $q", Risk.LOW, q)
        }
        // Media
        if (t.contains("pause") && (t.contains("music") || t.contains("media") || t.contains("song"))) return PlannedAction("MEDIA", "Pause media", Risk.LOW, "pause")
        if (t.contains("next song") || t.contains("next track")) return PlannedAction("MEDIA", "Next track", Risk.LOW, "next")
        if (t.contains("previous song") || t.contains("previous track")) return PlannedAction("MEDIA", "Previous track", Risk.LOW, "prev")
        if (t == "play" || t.contains("resume music") || t.contains("resume playback") ||
            Regex("(?i)^play\\s+(?:a\\s+)?(?:song|music|track|media)$").matches(t)
        ) {
            return PlannedAction("MEDIA", "Play media", Risk.LOW, "play")
        }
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
            "MEMORY_QUERY" -> MemorySearch.answer(store.memories(), action.payload)
            "LIST_REMINDERS" -> {
                val active = store.reminders().filter { !it.done }
                if (active.isEmpty()) "You have no active reminders."
                else "Active reminders:\n" + active.take(10).joinToString("\n") { "- ${it.text}" }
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
            "YOUTUBE_SEARCH" -> {
                val url = "https://www.youtube.com/results?search_query=" + Uri.encode(action.payload)
                context.startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(url)).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
                "Opened YouTube search for '${action.payload}'."
            }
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
        return "Media command '$cmd' dispatched to system (requires an active media player)."
    }
}

/**
 * Pure on-device memory retrieval for natural-language questions without an API key.
 */
object MemorySearch {
    private val stopWords = setOf(
        "what", "did", "i", "you", "to", "remember", "about", "my", "the", "a", "an",
        "is", "are", "was", "were", "do", "does", "have", "any", "memories", "memory",
        "saved", "show", "list", "tell", "me", "ask", "for", "of", "in", "on", "please",
        "recall", "which", "who", "when", "where", "gurthu", "yaad", "nenu"
    )

    fun answer(memories: List<MemoryItem>, query: String): String {
        if (memories.isEmpty()) {
            return "Your Personal Memory is currently empty. Say \"remember that ...\" or add an entry in the Memory tab."
        }
        val tokens = query.lowercase().split(Regex("[^a-z0-9\\u0C00-\\u0C7F\\u0900-\\u097F]+"))
            .filter { it.length > 1 && it !in stopWords }
        if (tokens.isEmpty()) {
            return "Here are your saved memories (${memories.size}):\n" +
                memories.take(10).joinToString("\n") { "- [${it.category}] ${it.text}" }
        }
        val scored = memories.map { m ->
            val hay = "${m.category} ${m.text}".lowercase()
            val score = tokens.count { hay.contains(it) }
            m to score
        }.filter { it.second > 0 }.sortedByDescending { it.second }

        if (scored.isEmpty()) {
            return "I couldn't find a saved memory matching '${tokens.joinToString(" ")}'. " +
                "You currently have ${memories.size} saved memory item(s) in the Memory tab."
        }
        return "From your saved memory:\n" +
            scored.take(5).joinToString("\n") { "- [${it.first.category}] ${it.first.text}" }
    }
}

/**
 * Genuine AI provider client.
 * - `local`: Works offline on-device (memory Q&A, reminders, local actions) with no API key,
 *   OR connects to a user-configured local OpenAI-compatible server (e.g., Ollama/llama.cpp)
 *   without requiring a paid API key.
 * - `openai` / `gemini` / `compatible`: Key comes from Keystore-backed encrypted storage,
 *   is sent only to the configured HTTPS endpoint, and is never logged or hardcoded.
 */
object ProviderClient {
    private val http = OkHttpClient.Builder()
        .connectTimeout(20, TimeUnit.SECONDS).readTimeout(60, TimeUnit.SECONDS).build()

    fun isConfigured(settings: SecureSettings): Boolean = when (settings.provider) {
        "local" -> true
        else -> settings.hasProviderKey() && settings.providerModel.isNotBlank()
    }

    fun hasRemoteLlm(settings: SecureSettings): Boolean = when (settings.provider) {
        "local" -> settings.providerEndpoint.isNotBlank() && settings.providerModel.isNotBlank()
        else -> settings.hasProviderKey() && settings.providerModel.isNotBlank()
    }

    fun localOfflineReply(memories: List<MemoryItem>, reminders: List<ReminderItem>, userText: String): String {
        val t = userText.lowercase().trim()
        val lang = Language.detect(userText)

        if (Regex("(?i)^(hi|hello|hey|namaste|bonjour|vanakkam|hola)\\b.*").matches(t)) {
            return when (lang) {
                "fr" -> "Bonjour ! Je suis Torn AI en mode hors ligne local. Je peux gérer vos souvenirs, rappels, minuteurs, alarmes et applications, ou vous pouvez configurer un serveur local (Ollama) ou une clé cloud dans Settings."
                "te", "te-roman" -> "Namaskaram! Nenu Torn AI (offline local mode). Mee memories, reminders, timers, apps mariyu drafts ni manage cheyyagalanu. Full AI chat kosam Settings lo local Ollama server leda cloud key ivvandi."
                "hi", "hi-roman" -> "Namaste! Main Torn AI hoon (offline local mode). Main aapki memories, reminders, timers aur apps manage kar sakta hoon. Full AI chat ke liye Settings mein local Ollama ya cloud key configure karein."
                else -> "Hello! Torn AI is running in on-device offline mode (no API key required). I can search your saved memories, set reminders/timers/alarms, open apps, search the web, and prepare drafts. For full open-ended AI reasoning, add a local Ollama/llama.cpp endpoint or a cloud API key in Settings."
            }
        }
        if (t.contains("help") || t.contains("what can you do") || t.contains("capabilities")) {
            return "Offline capabilities available without any API key:\n" +
                "- Save & search Personal Memory (\"remember that ...\", \"what did I ask you to remember?\")\n" +
                "- Open apps & websites, YouTube search, media keys (\"Open YouTube and play a song\")\n" +
                "- Reminders, timers, alarms, calendar events, contacts search\n" +
                "- SMS/Email drafts (prepared only, never auto-sent)\n" +
                "For open-ended AI chat, configure a local LLM URL (e.g. Ollama) or OpenAI/Gemini in Settings."
        }
        if (memories.isNotEmpty() && Regex("(?i)(what|who|where|when|which|my|favorite|prefer|like|name|note)").containsMatchIn(t)) {
            val memAnswer = MemorySearch.answer(memories, userText)
            if (memAnswer.startsWith("From your saved memory:")) return memAnswer
        }
        if (reminders.isNotEmpty() && (t.contains("reminder") || t.contains("schedule") || t.contains("todo"))) {
            val active = reminders.filter { !it.done }
            return if (active.isEmpty()) "You have no active reminders."
            else "Active reminders:\n" + active.take(5).joinToString("\n") { "- ${it.text}" }
        }
        return "Running in on-device offline mode (no local LLM server or cloud API key configured). " +
            "I can still search your saved memories, set reminders/timers/alarms, open apps, search the web, and prepare drafts. " +
            "To answer open-ended questions with an LLM, configure a local server (e.g. Ollama on http://127.0.0.1:11434/v1/chat/completions) or an OpenAI/Gemini API key in Settings."
    }

    fun testConnection(settings: SecureSettings): String {
        if (settings.provider == "local" && settings.providerEndpoint.isBlank()) {
            return "On-device offline mode is active (no API key required). Add a local LLM endpoint (e.g. Ollama) + model to test a local model server."
        }
        if (settings.provider == "local" && settings.providerModel.isBlank()) {
            throw IllegalStateException("Enter a local model name (e.g. llama3.2) to test your local LLM endpoint.")
        }
        if (settings.provider != "local" && (!settings.hasProviderKey() || settings.providerModel.isBlank())) {
            throw IllegalStateException("Enter both a model name and API key before testing ${settings.provider}.")
        }
        val reply = when (settings.provider) {
            "gemini" -> gemini(settings, "Reply with OK only.", emptyList(), "OK")
            else -> openAiCompatible(settings, "Reply with OK only.", emptyList(), "OK")
        }
        return "Connection verified (${settings.provider} / ${settings.providerModel}): ${reply.take(80)}"
    }

    fun chat(
        settings: SecureSettings,
        history: List<ChatMsg>,
        memories: List<MemoryItem>,
        userText: String,
        reminders: List<ReminderItem> = emptyList()
    ): String {
        if (settings.provider == "local" && settings.providerEndpoint.isBlank()) {
            return localOfflineReply(memories, reminders, userText)
        }
        if (settings.provider == "local" && settings.providerModel.isBlank()) {
            throw IllegalStateException("Local endpoint is set, but model name is blank. Enter a model (e.g. llama3.2) in Settings.")
        }
        if (settings.provider != "local" && !isConfigured(settings)) {
            throw IllegalStateException(
                "Cloud provider '${settings.provider}' needs a model and API key in Settings " +
                "(or switch provider to 'local' for zero-key on-device/local-server mode)."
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
        val isLoopback = endpoint.startsWith("http://127.0.0.1") || endpoint.startsWith("http://localhost")
        require(endpoint.startsWith("https://") || (settings.provider == "local" && isLoopback)) {
            "Remote provider endpoints must use HTTPS (only local loopback http://127.0.0.1 or http://localhost is permitted)."
        }
        val messages = JSONArray().put(JSONObject().put("role", "system").put("content", system))
        history.takeLast(20).forEach {
            messages.put(JSONObject().put("role", if (it.role == "user") "user" else "assistant").put("content", it.text))
        }
        messages.put(JSONObject().put("role", "user").put("content", userText))
        val body = JSONObject().put("model", settings.providerModel).put("messages", messages).toString()
        val reqBuilder = Request.Builder().url(endpoint)
            .post(body.toRequestBody("application/json".toMediaType()))
        val key = settings.providerKey()
        if (key.isNotBlank()) reqBuilder.header("Authorization", "Bearer $key")
        http.newCall(reqBuilder.build()).execute().use { resp ->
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
        require(endpoint.startsWith("https://")) { "Gemini endpoint must use HTTPS." }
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

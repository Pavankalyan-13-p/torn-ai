package com.pavankalyan.tornai

import android.app.AlarmManager
import android.app.Application
import android.app.PendingIntent
import android.content.ContentValues
import android.content.Context
import android.content.Intent
import android.content.SharedPreferences
import android.database.sqlite.SQLiteDatabase
import android.database.sqlite.SQLiteOpenHelper
import android.net.Uri
import android.os.Build
import android.provider.AlarmClock
import android.provider.CalendarContract
import android.provider.ContactsContract
import androidx.security.crypto.EncryptedSharedPreferences
import androidx.security.crypto.MasterKey
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONArray
import org.json.JSONObject
import java.security.MessageDigest
import java.security.SecureRandom
import java.util.Calendar
import java.util.concurrent.TimeUnit

class TornAiApp : Application()

enum class Risk { LOW, MEDIUM, HIGH }

data class MemoryItem(val id: Long, val category: String, val text: String, val createdAt: Long)
data class ChatMsg(val id: Long, val role: String, val text: String, val createdAt: Long)
data class TaskItem(val id: Long, val objective: String, val status: String, val createdAt: Long)
data class StepItem(
    val id: Long, val taskId: Long, val seq: Int, val action: String, val label: String,
    val risk: Risk, val payload: String, val status: String, val result: String
)
data class ReminderItem(val id: Long, val text: String, val atMillis: Long, val done: Boolean)
data class AuditItem(val id: Long, val action: String, val detail: String, val createdAt: Long)
data class DeviceItem(val id: Long, val name: String, val host: String, val port: Int, val deviceId: String, val status: String)

/**
 * Persistent storage. Room was the first choice; this build deliberately uses
 * SQLiteOpenHelper (documented fallback) to keep the toolchain small and the
 * build reliable on low-memory machines. The schema is simple and migratable
 * to Room later without changing call sites. Starts EMPTY: no seeded personal
 * data of any kind.
 */
class Store(context: Context) : SQLiteOpenHelper(context, "torn_ai.db", null, 1) {
    override fun onCreate(db: SQLiteDatabase) {
        db.execSQL("CREATE TABLE memories(id INTEGER PRIMARY KEY AUTOINCREMENT, category TEXT, text TEXT, created INTEGER)")
        db.execSQL("CREATE TABLE messages(id INTEGER PRIMARY KEY AUTOINCREMENT, role TEXT, text TEXT, created INTEGER)")
        db.execSQL("CREATE TABLE tasks(id INTEGER PRIMARY KEY AUTOINCREMENT, objective TEXT, status TEXT, created INTEGER)")
        db.execSQL("CREATE TABLE steps(id INTEGER PRIMARY KEY AUTOINCREMENT, task_id INTEGER, seq INTEGER, action TEXT, label TEXT, risk TEXT, payload TEXT, status TEXT, result TEXT)")
        db.execSQL("CREATE TABLE reminders(id INTEGER PRIMARY KEY AUTOINCREMENT, text TEXT, at INTEGER, done INTEGER)")
        db.execSQL("CREATE TABLE audit(id INTEGER PRIMARY KEY AUTOINCREMENT, action TEXT, detail TEXT, created INTEGER)")
        db.execSQL("CREATE TABLE devices(id INTEGER PRIMARY KEY AUTOINCREMENT, name TEXT, host TEXT, port INTEGER, device_id TEXT, status TEXT)")
    }
    override fun onUpgrade(db: SQLiteDatabase, old: Int, new: Int) {}

    private fun now() = System.currentTimeMillis()

    fun audit(action: String, detail: String) {
        writableDatabase.insert("audit", null, ContentValues().apply {
            put("action", action); put("detail", detail.take(500)); put("created", now())
        })
    }
    fun auditLog(limit: Int = 100): List<AuditItem> {
        val out = mutableListOf<AuditItem>()
        readableDatabase.rawQuery("SELECT id,action,detail,created FROM audit ORDER BY id DESC LIMIT ?", arrayOf(limit.toString())).use { c ->
            while (c.moveToNext()) out += AuditItem(c.getLong(0), c.getString(1), c.getString(2), c.getLong(3))
        }
        return out
    }

    fun addMemory(category: String, text: String): Long {
        val id = writableDatabase.insert("memories", null, ContentValues().apply {
            put("category", category); put("text", text); put("created", now())
        })
        audit("memory.save", text.take(120))
        return id
    }
    fun updateMemory(id: Long, category: String, text: String) {
        writableDatabase.update("memories", ContentValues().apply { put("category", category); put("text", text) }, "id=?", arrayOf(id.toString()))
        audit("memory.update", text.take(120))
    }
    fun deleteMemory(id: Long) {
        writableDatabase.delete("memories", "id=?", arrayOf(id.toString()))
        audit("memory.delete", "id=$id")
    }
    fun memories(): List<MemoryItem> {
        val out = mutableListOf<MemoryItem>()
        readableDatabase.rawQuery("SELECT id,category,text,created FROM memories ORDER BY id DESC", null).use { c ->
            while (c.moveToNext()) out += MemoryItem(c.getLong(0), c.getString(1), c.getString(2), c.getLong(3))
        }
        return out
    }

    fun addMessage(role: String, text: String): Long =
        writableDatabase.insert("messages", null, ContentValues().apply {
            put("role", role); put("text", text); put("created", now())
        })
    fun messages(limit: Int = 200): List<ChatMsg> {
        val out = mutableListOf<ChatMsg>()
        readableDatabase.rawQuery("SELECT id,role,text,created FROM messages ORDER BY id DESC LIMIT ?", arrayOf(limit.toString())).use { c ->
            while (c.moveToNext()) out += ChatMsg(c.getLong(0), c.getString(1), c.getString(2), c.getLong(3))
        }
        return out.reversed()
    }
    fun clearMessages() { writableDatabase.delete("messages", null, null); audit("chat.clear", "") }

    fun addTask(objective: String): Long =
        writableDatabase.insert("tasks", null, ContentValues().apply {
            put("objective", objective); put("status", "running"); put("created", now())
        })
    fun setTaskStatus(id: Long, status: String) {
        writableDatabase.update("tasks", ContentValues().apply { put("status", status) }, "id=?", arrayOf(id.toString()))
    }
    fun tasks(limit: Int = 50): List<TaskItem> {
        val out = mutableListOf<TaskItem>()
        readableDatabase.rawQuery("SELECT id,objective,status,created FROM tasks ORDER BY id DESC LIMIT ?", arrayOf(limit.toString())).use { c ->
            while (c.moveToNext()) out += TaskItem(c.getLong(0), c.getString(1), c.getString(2), c.getLong(3))
        }
        return out
    }
    fun addStep(taskId: Long, seq: Int, action: String, label: String, risk: Risk, payload: String): Long =
        writableDatabase.insert("steps", null, ContentValues().apply {
            put("task_id", taskId); put("seq", seq); put("action", action); put("label", label)
            put("risk", risk.name); put("payload", payload); put("status", "pending"); put("result", "")
        })
    fun setStep(id: Long, status: String, result: String) {
        writableDatabase.update("steps", ContentValues().apply { put("status", status); put("result", result.take(1000)) }, "id=?", arrayOf(id.toString()))
    }
    fun steps(taskId: Long): List<StepItem> {
        val out = mutableListOf<StepItem>()
        readableDatabase.rawQuery(
            "SELECT id,task_id,seq,action,label,risk,payload,status,result FROM steps WHERE task_id=? ORDER BY seq",
            arrayOf(taskId.toString())
        ).use { c ->
            while (c.moveToNext()) out += StepItem(
                c.getLong(0), c.getLong(1), c.getInt(2), c.getString(3), c.getString(4),
                runCatching { Risk.valueOf(c.getString(5)) }.getOrDefault(Risk.LOW),
                c.getString(6), c.getString(7), c.getString(8)
            )
        }
        return out
    }
    fun cancelActiveTasks(): Int {
        val db = writableDatabase
        var n = 0
        db.rawQuery("SELECT id FROM tasks WHERE status IN ('running','paused','awaiting_confirmation')", null).use { c ->
            while (c.moveToNext()) { setTaskStatus(c.getLong(0), "cancelled"); n++ }
        }
        db.execSQL("UPDATE steps SET status='cancelled' WHERE status IN ('pending','running','awaiting_confirmation')")
        audit("emergency_stop", "cancelled $n task(s)")
        return n
    }

    fun addReminder(text: String, at: Long): Long =
        writableDatabase.insert("reminders", null, ContentValues().apply {
            put("text", text); put("at", at); put("done", 0)
        })
    fun reminders(): List<ReminderItem> {
        val out = mutableListOf<ReminderItem>()
        readableDatabase.rawQuery("SELECT id,text,at,done FROM reminders ORDER BY at", null).use { c ->
            while (c.moveToNext()) out += ReminderItem(c.getLong(0), c.getString(1), c.getLong(2), c.getInt(3) == 1)
        }
        return out
    }
    fun setReminderDone(id: Long, done: Boolean) =
        writableDatabase.update("reminders", ContentValues().apply { put("done", if (done) 1 else 0) }, "id=?", arrayOf(id.toString()))
    fun deleteReminder(id: Long) { writableDatabase.delete("reminders", "id=?", arrayOf(id.toString())); audit("reminder.delete", "id=$id") }

    fun addDevice(name: String, host: String, port: Int, deviceId: String): Long =
        writableDatabase.insert("devices", null, ContentValues().apply {
            put("name", name); put("host", host); put("port", port); put("device_id", deviceId); put("status", "paired-not-connected")
        })
    fun setDeviceStatus(id: Long, status: String) =
        writableDatabase.update("devices", ContentValues().apply { put("status", status) }, "id=?", arrayOf(id.toString()))
    fun deleteDevice(id: Long) { writableDatabase.delete("devices", "id=?", arrayOf(id.toString())); audit("device.revoke", "id=$id") }
    fun devices(): List<DeviceItem> {
        val out = mutableListOf<DeviceItem>()
        readableDatabase.rawQuery("SELECT id,name,host,port,device_id,status FROM devices ORDER BY id DESC", null).use { c ->
            while (c.moveToNext()) out += DeviceItem(c.getLong(0), c.getString(1), c.getString(2), c.getInt(3), c.getString(4), c.getString(5))
        }
        return out
    }

    fun exportJson(): String {
        val root = JSONObject()
        root.put("app", "Torn AI Mobile"); root.put("exportedAt", now())
        root.put("memories", JSONArray().apply {
            memories().forEach { put(JSONObject().put("category", it.category).put("text", it.text).put("created", it.createdAt)) }
        })
        root.put("reminders", JSONArray().apply {
            reminders().forEach { put(JSONObject().put("text", it.text).put("at", it.atMillis).put("done", it.done)) }
        })
        return root.toString(2)
    }
    fun importJson(json: String): Int {
        val root = JSONObject(json)
        var n = 0
        val mems = root.optJSONArray("memories") ?: JSONArray()
        for (i in 0 until mems.length()) {
            val m = mems.getJSONObject(i)
            val text = m.optString("text")
            if (text.isNotBlank() && !Security.credentialLike(text)) {
                addMemory(m.optString("category", "Imported"), text); n++
            }
        }
        audit("data.import", "$n memories")
        return n
    }
}

object Security {
    private val credentialPattern = Regex(
        "(?i)(password|passwd|otp|one[- ]time code|api[_ ]?key|secret key|private key|pin\\s*(is|:|=)|card number|cvv|bank account|iban)"
    )
    fun credentialLike(text: String): Boolean = credentialPattern.containsMatchIn(text)

    fun newSalt(): String {
        val b = ByteArray(16); SecureRandom().nextBytes(b)
        return java.util.Base64.getEncoder().encodeToString(b)
    }
    fun hashPin(pin: String, saltB64: String): String {
        val salt = java.util.Base64.getDecoder().decode(saltB64)
        var digest = MessageDigest.getInstance("SHA-256").digest(salt + pin.toByteArray(Charsets.UTF_8))
        repeat(10_000) { digest = MessageDigest.getInstance("SHA-256").digest(digest + salt) }
        return java.util.Base64.getEncoder().encodeToString(digest)
    }
    fun verifyPin(pin: String, saltB64: String, expectedB64: String): Boolean {
        val actual = hashPin(pin, saltB64)
        return MessageDigest.isEqual(actual.toByteArray(), expectedB64.toByteArray())
    }
}

/** Settings: non-secret values in plain prefs; provider API key, PIN hash and
 *  Windows pairing secrets ONLY in Keystore-backed EncryptedSharedPreferences. */
class SecureSettings(context: Context) {
    private val plain: SharedPreferences = context.getSharedPreferences("torn_ai_settings", Context.MODE_PRIVATE)
    private val secure: SharedPreferences = run {
        val masterKey = MasterKey.Builder(context).setKeyScheme(MasterKey.KeyScheme.AES256_GCM).build()
        EncryptedSharedPreferences.create(
            context, "torn_ai_secure", masterKey,
            EncryptedSharedPreferences.PrefKeyEncryptionScheme.AES256_SIV,
            EncryptedSharedPreferences.PrefValueEncryptionScheme.AES256_GCM
        )
    }
    var ownerName: String
        get() = plain.getString("ownerName", "User") ?: "User"
        set(v) = plain.edit().putString("ownerName", v).apply()
    var addressAs: String
        get() = plain.getString("addressAs", "") ?: ""
        set(v) = plain.edit().putString("addressAs", v).apply()
    var language: String
        get() = plain.getString("language", "auto") ?: "auto"
        set(v) = plain.edit().putString("language", v).apply()
    var theme: String
        get() = plain.getString("theme", "dark") ?: "dark"
        set(v) = plain.edit().putString("theme", v).apply()
    var securityMode: String // owner | guest | privacy | high
        get() = plain.getString("securityMode", "owner") ?: "owner"
        set(v) = plain.edit().putString("securityMode", v).apply()
    var provider: String // openai | gemini | compatible | local
        get() = plain.getString("provider", "openai") ?: "openai"
        set(v) = plain.edit().putString("provider", v).apply()
    var providerEndpoint: String
        get() = plain.getString("providerEndpoint", "") ?: ""
        set(v) = plain.edit().putString("providerEndpoint", v).apply()
    var providerModel: String
        get() = plain.getString("providerModel", "") ?: ""
        set(v) = plain.edit().putString("providerModel", v).apply()
    var voiceRate: Float
        get() = plain.getFloat("voiceRate", 1f)
        set(v) = plain.edit().putFloat("voiceRate", v).apply()
    var voiceVolume: Float
        get() = plain.getFloat("voiceVolume", 1f)
        set(v) = plain.edit().putFloat("voiceVolume", v).apply()
    var ttsEnabled: Boolean
        get() = plain.getBoolean("ttsEnabled", true)
        set(v) = plain.edit().putBoolean("ttsEnabled", v).apply()
    var wakePhrase: Boolean
        get() = plain.getBoolean("wakePhrase", false)
        set(v) = plain.edit().putBoolean("wakePhrase", v).apply()
    var biometricEnabled: Boolean
        get() = plain.getBoolean("biometricEnabled", false)
        set(v) = plain.edit().putBoolean("biometricEnabled", v).apply()

    fun setProviderKey(key: String) = secure.edit().putString("providerKey", key).apply()
    fun providerKey(): String = secure.getString("providerKey", "") ?: ""
    fun hasProviderKey(): Boolean = providerKey().isNotBlank()
    fun clearProviderKey() = secure.edit().remove("providerKey").apply()

    fun setPin(pin: String) {
        val salt = Security.newSalt()
        secure.edit().putString("pinSalt", salt).putString("pinHash", Security.hashPin(pin, salt)).apply()
    }
    fun clearPin() = secure.edit().remove("pinSalt").remove("pinHash").apply()
    fun hasPin(): Boolean = secure.getString("pinHash", null) != null
    fun verifyPin(pin: String): Boolean {
        val salt = secure.getString("pinSalt", null) ?: return false
        val hash = secure.getString("pinHash", null) ?: return false
        return Security.verifyPin(pin, salt, hash)
    }
    fun setDeviceSecret(deviceId: String, secret: String) =
        secure.edit().putString("deviceSecret:$deviceId", secret).apply()
    fun deviceSecret(deviceId: String): String = secure.getString("deviceSecret:$deviceId", "") ?: ""
    fun clearDeviceSecret(deviceId: String) = secure.edit().remove("deviceSecret:$deviceId").apply()

    fun setDeviceCertFingerprint(deviceId: String, fingerprint: String) =
        secure.edit().putString("deviceCertFp:$deviceId", fingerprint).apply()
    fun deviceCertFingerprint(deviceId: String): String = secure.getString("deviceCertFp:$deviceId", "") ?: ""
    fun clearDeviceCertFingerprint(deviceId: String) = secure.edit().remove("deviceCertFp:$deviceId").apply()
}

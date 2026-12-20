package com.pavankalyan.tornai

import android.app.ActivityManager
import android.content.Context
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import android.os.BatteryManager
import android.os.Build
import android.os.StatFs
import com.google.mediapipe.tasks.genai.llminference.LlmInference
import okhttp3.OkHttpClient
import okhttp3.Request
import java.io.File
import java.util.concurrent.TimeUnit

data class LocalModelSpec(
    val id: String,
    val displayName: String,
    val fileName: String,
    val url: String,
    val approxSizeMb: Int,
    val minRamGb: Double,
    val minFreeStorageMb: Long
)

data class DeviceCapabilities(
    val isArm64: Boolean,
    val abis: List<String>,
    val totalRamGb: Double,
    val availRamMb: Long,
    val freeStorageMb: Long,
    val batteryPct: Int,
    val isCharging: Boolean,
    val onUnmeteredWifi: Boolean
)

data class LlmMetrics(
    val modelId: String = "none",
    val loaded: Boolean = false,
    val modelLoadMs: Long = 0L,
    val lastLatencyMs: Long = 0L,
    val lastPromptChars: Int = 0,
    val lastResponseChars: Int = 0,
    val totalInferences: Int = 0,
    val failedInferences: Int = 0,
    val appRamMb: Long = 0L,
    val deviceAvailRamMb: Long = 0L,
    val batteryPct: Int = -1,
    val isCharging: Boolean = false
)

object LocalModelCatalog {
    val models = listOf(
        LocalModelSpec(
            id = "qwen2.5-1.5b",
            displayName = "Qwen 2.5 1.5B Instruct (Q8)",
            fileName = "Qwen2.5-1.5B-Instruct_multi-prefill-seq_q8_ekv1280.task",
            url = "https://huggingface.co/litert-community/Qwen2.5-1.5B-Instruct/resolve/main/Qwen2.5-1.5B-Instruct_multi-prefill-seq_q8_ekv1280.task",
            approxSizeMb = 1524,
            minRamGb = 5.5,
            minFreeStorageMb = 2200
        ),
        LocalModelSpec(
            id = "qwen2.5-0.5b",
            displayName = "Qwen 2.5 0.5B Instruct (Q8)",
            fileName = "Qwen2.5-0.5B-Instruct_multi-prefill-seq_q8_ekv1280.task",
            url = "https://huggingface.co/litert-community/Qwen2.5-0.5B-Instruct/resolve/main/Qwen2.5-0.5B-Instruct_multi-prefill-seq_q8_ekv1280.task",
            approxSizeMb = 521,
            minRamGb = 3.5,
            minFreeStorageMb = 900
        ),
        LocalModelSpec(
            id = "smollm-135m",
            displayName = "SmolLM 135M Instruct (Q8)",
            fileName = "SmolLM-135M-Instruct_multi-prefill-seq_q8_ekv1280.task",
            url = "https://huggingface.co/litert-community/SmolLM-135M-Instruct/resolve/main/SmolLM-135M-Instruct_multi-prefill-seq_q8_ekv1280.task",
            approxSizeMb = 159,
            minRamGb = 2.5,
            minFreeStorageMb = 350
        )
    )

    fun recommend(caps: DeviceCapabilities): Pair<LocalModelSpec?, String> {
        if (!caps.isArm64) {
            return null to "Device ABI (${caps.abis.joinToString()}) is not arm64-v8a; on-device MediaPipe LLM requires arm64-v8a."
        }
        val match = models.firstOrNull {
            caps.totalRamGb >= it.minRamGb && caps.freeStorageMb >= it.minFreeStorageMb
        }
        return if (match != null) {
            match to "Recommended ${match.displayName} (${match.approxSizeMb} MB) for ${"%.1f".format(caps.totalRamGb)} GB RAM and ${caps.freeStorageMb} MB free storage."
        } else {
            null to "Insufficient RAM (${"%.1f".format(caps.totalRamGb)} GB) or free storage (${caps.freeStorageMb} MB) for on-device LLM (needs >= 2.5 GB RAM and >= 350 MB free storage)."
        }
    }
}

class LocalLlmEngine(private val context: Context) {
    private val modelsDir = File(context.filesDir, "models").apply { mkdirs() }
    private val http = OkHttpClient.Builder()
        .connectTimeout(30, TimeUnit.SECONDS)
        .readTimeout(120, TimeUnit.SECONDS)
        .build()

    @Volatile private var inference: LlmInference? = null
    @Volatile private var loadedModelId: String? = null
    @Volatile var metrics: LlmMetrics = LlmMetrics()
        private set

    fun capabilities(): DeviceCapabilities {
        val am = context.getSystemService(Context.ACTIVITY_SERVICE) as ActivityManager
        val mi = ActivityManager.MemoryInfo()
        am.getMemoryInfo(mi)
        val totalRamGb = mi.totalMem.toDouble() / (1024.0 * 1024.0 * 1024.0)
        val availRamMb = mi.availMem / (1024L * 1024L)
        val stat = StatFs(context.filesDir.absolutePath)
        val freeStorageMb = stat.availableBytes / (1024L * 1024L)
        val bm = context.getSystemService(Context.BATTERY_SERVICE) as BatteryManager
        val batteryPct = bm.getIntProperty(BatteryManager.BATTERY_PROPERTY_CAPACITY)
        val isCharging = bm.isCharging
        val cm = context.getSystemService(Context.CONNECTIVITY_SERVICE) as ConnectivityManager
        val netCaps = cm.getNetworkCapabilities(cm.activeNetwork)
        val wifi = netCaps?.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) == true &&
            netCaps.hasCapability(NetworkCapabilities.NET_CAPABILITY_NOT_METERED)
        val abis = Build.SUPPORTED_ABIS.toList()
        return DeviceCapabilities(
            isArm64 = abis.any { it.equals("arm64-v8a", ignoreCase = true) },
            abis = abis,
            totalRamGb = totalRamGb,
            availRamMb = availRamMb,
            freeStorageMb = freeStorageMb,
            batteryPct = batteryPct,
            isCharging = isCharging,
            onUnmeteredWifi = wifi
        )
    }

    fun installedModel(): LocalModelSpec? =
        LocalModelCatalog.models.firstOrNull { File(modelsDir, it.fileName).let { f -> f.exists() && f.length() > 50_000_000L } }

    fun isReady(): Boolean = installedModel() != null

    fun downloadModel(spec: LocalModelSpec, onProgress: (Int, String) -> Unit): File {
        val caps = capabilities()
        if (!caps.isArm64) throw IllegalStateException("On-device LLM requires arm64-v8a CPU.")
        if (caps.freeStorageMb < spec.minFreeStorageMb) {
            throw IllegalStateException("Not enough free storage (${caps.freeStorageMb} MB free, need ${spec.minFreeStorageMb} MB).")
        }
        val dest = File(modelsDir, spec.fileName)
        if (dest.exists() && dest.length() > 50_000_000L) {
            onProgress(100, "${spec.displayName} already downloaded.")
            return dest
        }
        val part = File(modelsDir, spec.fileName + ".part")
        val req = Request.Builder().url(spec.url).build()
        http.newCall(req).execute().use { resp ->
            if (!resp.isSuccessful) throw IllegalStateException("Download failed: HTTP ${resp.code}")
            val body = resp.body ?: throw IllegalStateException("Empty download response")
            val total = body.contentLength()
            var readTotal = 0L
            var lastPct = -1
            body.byteStream().use { input ->
                part.outputStream().use { out ->
                    val buf = ByteArray(64 * 1024)
                    while (true) {
                        val n = input.read(buf)
                        if (n <= 0) break
                        out.write(buf, 0, n)
                        readTotal += n
                        if (total > 0) {
                            val pct = ((readTotal * 100) / total).toInt().coerceIn(0, 100)
                            if (pct != lastPct) {
                                lastPct = pct
                                onProgress(pct, "Downloading ${spec.displayName}: $pct% (${readTotal / (1024 * 1024)} MB)")
                            }
                        }
                    }
                }
            }
        }
        if (dest.exists()) dest.delete()
        if (!part.renameTo(dest)) throw IllegalStateException("Failed to finalize model file.")
        onProgress(100, "${spec.displayName} ready.")
        return dest
    }

    fun deleteInstalledModels() {
        runCatching { inference?.close() }
        inference = null
        loadedModelId = null
        modelsDir.listFiles()?.forEach { it.delete() }
        metrics = metrics.copy(modelId = "none", loaded = false)
    }

    @Synchronized
    private fun ensureLoaded(spec: LocalModelSpec): LlmInference {
        inference?.let { if (loadedModelId == spec.id) return it }
        runCatching { inference?.close() }
        val modelFile = File(modelsDir, spec.fileName)
        if (!modelFile.exists()) throw IllegalStateException("Model file not found: ${spec.fileName}")
        val t0 = System.currentTimeMillis()
        val options = LlmInference.LlmInferenceOptions.builder()
            .setModelPath(modelFile.absolutePath)
            .setMaxTokens(512)
            .build()
        val engine = LlmInference.createFromOptions(context, options)
        val loadMs = System.currentTimeMillis() - t0
        inference = engine
        loadedModelId = spec.id
        metrics = metrics.copy(modelId = spec.id, loaded = true, modelLoadMs = loadMs)
        return engine
    }

    fun generate(systemPrompt: String, history: List<ChatMsg>, userText: String): String {
        val spec = installedModel()
            ?: throw IllegalStateException("No on-device LLM model downloaded yet.")
        val t0 = System.currentTimeMillis()
        return try {
            val engine = ensureLoaded(spec)
            val prompt = buildString {
                append("<|im_start|>system\n").append(systemPrompt).append("<|im_end|>\n")
                history.takeLast(6).forEach { m ->
                    val role = if (m.role == "user") "user" else "assistant"
                    append("<|im_start|>").append(role).append("\n").append(m.text.take(400)).append("<|im_end|>\n")
                }
                append("<|im_start|>user\n").append(userText).append("<|im_end|>\n<|im_start|>assistant\n")
            }
            val raw = engine.generateResponse(prompt).trim()
                .removeSuffix("<|im_end|>").trim()
            val dt = System.currentTimeMillis() - t0
            updateHardwareMetrics(spec.id, dt, prompt.length, raw.length, ok = true)
            if (raw.isBlank()) "I could not generate a response for that input." else raw
        } catch (t: Throwable) {
            val dt = System.currentTimeMillis() - t0
            updateHardwareMetrics(spec.id, dt, userText.length, 0, ok = false)
            throw IllegalStateException("On-device LLM error: ${t.message ?: t.javaClass.simpleName}")
        }
    }

    private fun updateHardwareMetrics(modelId: String, latencyMs: Long, promptChars: Int, respChars: Int, ok: Boolean) {
        val rt = Runtime.getRuntime()
        val appRamMb = (rt.totalMemory() - rt.freeMemory()) / (1024L * 1024L)
        val caps = capabilities()
        metrics = metrics.copy(
            modelId = modelId,
            loaded = true,
            lastLatencyMs = latencyMs,
            lastPromptChars = promptChars,
            lastResponseChars = respChars,
            totalInferences = metrics.totalInferences + 1,
            failedInferences = metrics.failedInferences + if (ok) 0 else 1,
            appRamMb = appRamMb,
            deviceAvailRamMb = caps.availRamMb,
            batteryPct = caps.batteryPct,
            isCharging = caps.isCharging
        )
    }
}

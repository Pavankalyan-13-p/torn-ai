package com.pavankalyan.tornai

import android.Manifest
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Bundle
import android.speech.RecognitionListener
import android.speech.RecognizerIntent
import android.speech.SpeechRecognizer
import android.speech.tts.TextToSpeech
import android.speech.tts.UtteranceProgressListener
import androidx.activity.compose.setContent
import androidx.biometric.BiometricManager
import androidx.biometric.BiometricPrompt
import androidx.compose.animation.core.LinearEasing
import androidx.compose.animation.core.RepeatMode
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.infiniteRepeatable
import androidx.compose.animation.core.rememberInfiniteTransition
import androidx.compose.animation.core.tween
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.core.content.ContextCompat
import androidx.fragment.app.FragmentActivity
import kotlinx.coroutines.*
import java.util.Locale
import kotlin.math.cos
import kotlin.math.sin

val Cyan = Color(0xFF00E5FF)
val Navy = Color(0xFF050B18)
val Panel = Color(0xFF0B1730)

class AppState(val activity: FragmentActivity) {
    val store = Store(activity)
    val settings = SecureSettings(activity)
    val executor = Executor(activity, store, settings)
    val windows = WindowsClient(store, settings)
    val localLlm = LocalLlmEngine(activity)
    val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main)

    var tick by mutableStateOf(0)
    var status by mutableStateOf("Standby")
    var listening by mutableStateOf(false)
    var speaking by mutableStateOf(false)
    var unlocked by mutableStateOf(false)
    var notice by mutableStateOf<String?>(null)
    var pendingConfirmation by mutableStateOf<Pair<Long, StepItem>?>(null) // taskId to step
    var modelDownloadProgress by mutableStateOf<Int?>(null)
    var modelStatus by mutableStateOf<String?>(null)
    private var taskJob: Job? = null
    private var downloadJob: Job? = null
    private var tts: TextToSpeech? = null
    private var recognizer: SpeechRecognizer? = null

    fun startModelDownload(spec: LocalModelSpec? = null) {
        if (downloadJob?.isActive == true) return
        val caps = localLlm.capabilities()
        val (rec, reason) = LocalModelCatalog.recommend(caps)
        val target = spec ?: rec
        if (target == null) {
            notice = reason
            modelStatus = reason
            return
        }
        downloadJob = scope.launch {
            modelDownloadProgress = 0
            modelStatus = "Starting download: ${target.displayName}…"
            val res = withContext(Dispatchers.IO) {
                runCatching {
                    localLlm.downloadModel(target) { pct, msg ->
                        scope.launch {
                            modelDownloadProgress = pct
                            modelStatus = msg
                        }
                    }
                }
            }
            modelDownloadProgress = null
            res.onSuccess {
                modelStatus = "${target.displayName} ready for offline AI."
                notice = "${target.displayName} downloaded and ready."
                store.audit("llm.download", target.id)
                refresh()
            }.onFailure {
                modelStatus = it.message ?: "Model download failed."
                notice = modelStatus
                refresh()
            }
        }
    }

    fun refresh() { tick++ }
    fun say(text: String) {
        if (!settings.ttsEnabled) return
        val engine = tts ?: TextToSpeech(activity) { st ->
            if (st == TextToSpeech.SUCCESS) {
                tts?.setOnUtteranceProgressListener(object : UtteranceProgressListener() {
                    override fun onStart(id: String?) { speaking = true }
                    override fun onDone(id: String?) { speaking = false }
                    @Deprecated("deprecated") override fun onError(id: String?) { speaking = false }
                })
                speakNow(text)
            }
        }.also { tts = it }
        if (engine != null && speaking.not()) speakNow(text)
    }
    private fun speakNow(text: String) {
        val engine = tts ?: return
        engine.language = Language.ttsLocale(Language.detect(text))
        engine.setSpeechRate(settings.voiceRate)
        val params = Bundle().apply { putFloat(TextToSpeech.Engine.KEY_PARAM_VOLUME, settings.voiceVolume) }
        engine.speak(text.take(900), TextToSpeech.QUEUE_FLUSH, params, "torn_ai")
    }
    fun stopSpeaking() { tts?.stop(); speaking = false }

    fun startListening(onText: (String) -> Unit) {
        if (ContextCompat.checkSelfPermission(activity, Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED) {
            activity.requestPermissions(arrayOf(Manifest.permission.RECORD_AUDIO), 41)
            notice = "Microphone permission requested. Torn AI only listens after you tap the mic."
            return
        }
        if (!SpeechRecognizer.isRecognitionAvailable(activity)) {
            notice = "Speech recognition is not available on this device. Text input still works."
            return
        }
        stopSpeaking()
        recognizer?.destroy()
        val rec = SpeechRecognizer.createSpeechRecognizer(activity)
        recognizer = rec
        rec.setRecognitionListener(object : RecognitionListener {
            override fun onReadyForSpeech(p: Bundle?) { listening = true; status = "Listening" }
            override fun onBeginningOfSpeech() {}
            override fun onRmsChanged(v: Float) {}
            override fun onBufferReceived(b: ByteArray?) {}
            override fun onEndOfSpeech() { listening = false }
            override fun onError(error: Int) {
                listening = false; status = "Standby"
                notice = "Voice recognition stopped (code $error). Try again or type."
            }
            override fun onResults(results: Bundle?) {
                listening = false; status = "Standby"
                val text = results?.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION)?.firstOrNull().orEmpty()
                if (text.isNotBlank()) onText(text)
            }
            override fun onPartialResults(p: Bundle?) {}
            override fun onEvent(t: Int, p: Bundle?) {}
        })
        val lang = if (settings.language == "auto") "en-IN" else Language.recognitionTag(settings.language)
        val intent = Intent(RecognizerIntent.ACTION_RECOGNIZE_SPEECH).apply {
            putExtra(RecognizerIntent.EXTRA_LANGUAGE_MODEL, RecognizerIntent.LANGUAGE_MODEL_FREE_FORM)
            putExtra(RecognizerIntent.EXTRA_LANGUAGE, lang)
            putExtra(RecognizerIntent.EXTRA_PARTIAL_RESULTS, true)
        }
        rec.startListening(intent)
    }
    fun stopListening() { recognizer?.stopListening(); listening = false; status = "Standby" }

    fun send(raw: String) {
        val text = raw.trim()
        if (text.isBlank()) return
        store.addMessage("user", text)
        refresh()
        val actions = Planner.parse(text)
        if (actions.size == 1 && actions[0].action == "CHAT") {
            status = "Thinking"
            scope.launch {
                val reply = withContext(Dispatchers.IO) {
                    runCatching {
                        ProviderClient.chat(settings, store.messages(), store.memories(), text, store.reminders(), localLlm)
                    }.getOrElse { it.message ?: "Something went wrong." }
                }
                store.addMessage("assistant", reply)
                status = "Standby"; refresh(); say(reply)
            }
            return
        }
        val taskId = store.addTask(text)
        val stepIds = actions.mapIndexed { i, a -> store.addStep(taskId, i, a.action, a.label, a.risk, a.payload) }
        refresh()
        runTask(taskId, actions, stepIds, startIndex = 0)
    }

    private fun runTask(taskId: Long, actions: List<PlannedAction>, stepIds: List<Long>, startIndex: Int) {
        status = "Executing"
        taskJob = scope.launch {
            val results = mutableListOf<String>()
            var i = startIndex
            while (i < actions.size) {
                val task = store.tasks().firstOrNull { it.id == taskId }
                if (task?.status == "cancelled") { status = "Standby"; refresh(); return@launch }
                if (task?.status == "paused") { status = "Paused"; refresh(); return@launch }
                val action = actions[i]
                val needsConfirm = action.risk == Risk.HIGH ||
                    (settings.securityMode == "high" && action.risk == Risk.MEDIUM)
                if (needsConfirm) {
                    store.setStep(stepIds[i], "awaiting_confirmation", "")
                    store.setTaskStatus(taskId, "awaiting_confirmation")
                    pendingConfirmation = taskId to store.steps(taskId).first { it.id == stepIds[i] }
                    status = "Awaiting confirmation"; refresh()
                    return@launch
                }
                store.setStep(stepIds[i], "running", ""); refresh()
                val outcome = withContext(Dispatchers.IO) {
                    runCatching { executor.execute(action, confirmed = false) }
                }
                outcome.onSuccess {
                    store.setStep(stepIds[i], "done", it); results += it
                }.onFailure {
                    store.setStep(stepIds[i], "failed", it.message ?: "Failed")
                    results += (it.message ?: "That step failed.")
                }
                refresh()
                i++
            }
            store.setTaskStatus(taskId, "completed")
            val reply = results.joinToString("\n").ifBlank { "Done." }
            store.addMessage("assistant", reply)
            status = "Standby"; refresh(); say(reply)
        }
    }

    fun confirmPending(approved: Boolean) {
        val (taskId, step) = pendingConfirmation ?: return
        pendingConfirmation = null
        val actions = store.steps(taskId).map { PlannedAction(it.action, it.label, it.risk, it.payload) }
        val stepIds = store.steps(taskId).map { it.id }
        val idx = stepIds.indexOf(step.id)
        if (!approved) {
            store.setStep(step.id, "cancelled", "Declined by user")
            store.setTaskStatus(taskId, "cancelled")
            store.addMessage("assistant", "Understood. I did not perform: ${step.label}")
            store.audit("confirmation.declined", step.label)
            status = "Standby"; refresh()
            return
        }
        store.audit("confirmation.approved", step.label)
        store.setTaskStatus(taskId, "running")
        status = "Executing"
        taskJob = scope.launch {
            store.setStep(step.id, "running", ""); refresh()
            val outcome = withContext(Dispatchers.IO) {
                runCatching { executor.execute(actions[idx], confirmed = true) }
            }
            outcome.onSuccess {
                store.setStep(step.id, "done", it)
                store.addMessage("assistant", it); say(it)
            }.onFailure {
                store.setStep(step.id, "failed", it.message ?: "Failed")
                store.addMessage("assistant", it.message ?: "That step failed.")
            }
            refresh()
            // Continue with any remaining steps.
            if (idx + 1 < actions.size) runTask(taskId, actions, stepIds, idx + 1)
            else { store.setTaskStatus(taskId, "completed"); status = "Standby"; refresh() }
        }
    }

    fun pauseTask(taskId: Long) { store.setTaskStatus(taskId, "paused"); store.audit("task.pause", "$taskId"); refresh() }
    fun resumeTask(taskId: Long) {
        store.setTaskStatus(taskId, "running"); store.audit("task.resume", "$taskId")
        val steps = store.steps(taskId)
        val actions = steps.map { PlannedAction(it.action, it.label, it.risk, it.payload) }
        val next = steps.indexOfFirst { it.status == "pending" }
        if (next >= 0) runTask(taskId, actions, steps.map { it.id }, next) else refresh()
    }
    fun cancelTask(taskId: Long) {
        store.setTaskStatus(taskId, "cancelled")
        store.steps(taskId).filter { it.status in setOf("pending", "running", "awaiting_confirmation") }
            .forEach { store.setStep(it.id, "cancelled", "Cancelled by user") }
        if (pendingConfirmation?.first == taskId) pendingConfirmation = null
        store.audit("task.cancel", "$taskId"); status = "Standby"; refresh()
    }

    fun emergencyStop() {
        taskJob?.cancel()
        stopSpeaking(); stopListening()
        AccessibilityStore.actionsEnabled = false
        pendingConfirmation = null
        val n = store.cancelActiveTasks()
        status = "Stopped"
        notice = "Emergency stop. Cancelled $n task(s), halted speech, and disabled screen actions. Re-enable screen actions in Security Center when ready."
        refresh()
    }
}

class MainActivity : FragmentActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val state = AppState(this)
        if (state.settings.provider == "local" && !state.localLlm.isReady()) {
            val caps = state.localLlm.capabilities()
            if (caps.onUnmeteredWifi) {
                state.startModelDownload()
            }
        }
        setContent { TornAiRoot(state) }
    }
}

@Composable
fun TornAiRoot(state: AppState) {
    val dark = state.settings.theme != "light"
    val colors = if (dark) darkColorScheme(
        primary = Cyan, background = Navy, surface = Panel, onBackground = Color(0xFFE6F4FF),
        onSurface = Color(0xFFE6F4FF), secondary = Color(0xFF7DD3FC)
    ) else lightColorScheme(primary = Color(0xFF0284C7))
    MaterialTheme(colorScheme = colors) {
        Surface(Modifier.fillMaxSize(), color = MaterialTheme.colorScheme.background) {
            val needsLock = (state.settings.hasPin() || state.settings.biometricEnabled) && !state.unlocked
            if (needsLock) LockScreen(state) else MainScaffold(state)
        }
    }
}

@Composable
fun LockScreen(state: AppState) {
    var pin by remember { mutableStateOf("") }
    var error by remember { mutableStateOf<String?>(null) }
    Column(
        Modifier.fillMaxSize().padding(24.dp),
        verticalArrangement = Arrangement.Center, horizontalAlignment = Alignment.CenterHorizontally
    ) {
        AiCore(state, size = 150)
        Spacer(Modifier.height(16.dp))
        Text("Torn AI is locked", fontSize = 20.sp)
        Spacer(Modifier.height(16.dp))
        if (state.settings.biometricEnabled) {
            Button(onClick = { biometricUnlock(state) { ok -> if (ok) state.unlocked = true else error = "Biometric not recognized." } }) {
                Icon(Icons.Default.Fingerprint, null); Spacer(Modifier.width(8.dp)); Text("Unlock with biometrics")
            }
            Spacer(Modifier.height(12.dp))
        }
        if (state.settings.hasPin()) {
            OutlinedTextField(
                pin, { pin = it.filter { c -> c.isDigit() }.take(8) },
                label = { Text("PIN") }, visualTransformation = PasswordVisualTransformation(),
                singleLine = true
            )
            Spacer(Modifier.height(12.dp))
            Button(onClick = {
                if (state.settings.verifyPin(pin)) { state.unlocked = true; state.store.audit("unlock.pin", "ok") }
                else { error = "Wrong PIN."; state.store.audit("unlock.pin", "failed") }
            }) { Text("Unlock") }
        }
        error?.let { Spacer(Modifier.height(8.dp)); Text(it, color = MaterialTheme.colorScheme.error) }
    }
}

fun biometricUnlock(state: AppState, done: (Boolean) -> Unit) {
    val manager = BiometricManager.from(state.activity)
    if (manager.canAuthenticate(BiometricManager.Authenticators.BIOMETRIC_WEAK) != BiometricManager.BIOMETRIC_SUCCESS) {
        state.notice = "Biometrics not available/enrolled on this device."
        done(false); return
    }
    val prompt = BiometricPrompt(state.activity, ContextCompat.getMainExecutor(state.activity),
        object : BiometricPrompt.AuthenticationCallback() {
            override fun onAuthenticationSucceeded(result: BiometricPrompt.AuthenticationResult) {
                state.store.audit("unlock.biometric", "ok"); done(true)
            }
            override fun onAuthenticationError(code: Int, msg: CharSequence) { done(false) }
            override fun onAuthenticationFailed() { done(false) }
        })
    prompt.authenticate(
        BiometricPrompt.PromptInfo.Builder()
            .setTitle("Unlock Torn AI")
            .setSubtitle("Confirm it's you")
            .setNegativeButtonText("Use PIN")
            .build()
    )
}

val Screens = listOf(
    "Assistant" to Icons.Default.SmartToy,
    "Tasks" to Icons.Default.TaskAlt,
    "Phone" to Icons.Default.PhoneAndroid,
    "Memory" to Icons.Default.Psychology,
    "Dashboard" to Icons.Default.Dashboard,
    "Devices" to Icons.Default.Devices,
    "Security" to Icons.Default.Security,
    "Settings" to Icons.Default.Settings
)

@Composable
fun MainScaffold(state: AppState) {
    var screen by remember { mutableStateOf(0) }
    Scaffold(
        topBar = {
            Row(
                Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 10.dp),
                verticalAlignment = Alignment.CenterVertically
            ) {
                Column(Modifier.weight(1f)) {
                    Text("Torn AI", fontSize = 20.sp, color = Cyan)
                    Text(
                        "${state.status} • ${state.settings.ownerName}" +
                            if (AccessibilityStore.connected) " • Screen access ON" else "",
                        fontSize = 12.sp
                    )
                }
                Button(
                    onClick = { state.emergencyStop() },
                    colors = ButtonDefaults.buttonColors(containerColor = Color(0xFFB91C1C))
                ) { Icon(Icons.Default.StopCircle, null); Spacer(Modifier.width(4.dp)); Text("STOP") }
            }
        },
        bottomBar = {
            Row(
                Modifier.fillMaxWidth().horizontalScroll(rememberScrollState())
                    .background(MaterialTheme.colorScheme.surface).padding(6.dp),
                horizontalArrangement = Arrangement.spacedBy(4.dp)
            ) {
                Screens.forEachIndexed { i, (label, icon) ->
                    val selected = screen == i
                    TextButton(onClick = { screen = i }) {
                        Column(horizontalAlignment = Alignment.CenterHorizontally) {
                            Icon(icon, label, tint = if (selected) Cyan else MaterialTheme.colorScheme.onSurface)
                            Text(label, fontSize = 10.sp, color = if (selected) Cyan else MaterialTheme.colorScheme.onSurface)
                        }
                    }
                }
            }
        }
    ) { padding ->
        Box(Modifier.padding(padding).fillMaxSize()) {
            when (screen) {
                0 -> AssistantScreen(state)
                1 -> TasksScreen(state)
                2 -> PhoneScreen(state)
                3 -> MemoryScreen(state)
                4 -> DashboardScreen(state)
                5 -> DevicesScreen(state)
                6 -> SecurityScreen(state)
                else -> SettingsScreen(state)
            }
        }
    }
    state.notice?.let { msg ->
        AlertDialog(
            onDismissRequest = { state.notice = null },
            title = { Text("Torn AI") }, text = { Text(msg) },
            confirmButton = { TextButton(onClick = { state.notice = null }) { Text("OK") } }
        )
    }
    state.pendingConfirmation?.let { (_, step) ->
        AlertDialog(
            onDismissRequest = { state.confirmPending(false) },
            title = { Text("Confirm HIGH-risk action") },
            text = { Text("${step.label}\n\nTorn AI will only prepare/hand off this action; sending stays under your control.") },
            confirmButton = { Button(onClick = { state.confirmPending(true) }) { Text("Confirm") } },
            dismissButton = { TextButton(onClick = { state.confirmPending(false) }) { Text("Cancel") } }
        )
    }
}

@Composable
fun AiCore(state: AppState, size: Int = 190) {
    val transition = rememberInfiniteTransition(label = "core")
    val angle by transition.animateFloat(
        0f, 360f,
        infiniteRepeatable(tween(if (state.listening || state.speaking) 2500 else 9000, easing = LinearEasing)),
        label = "angle"
    )
    val pulse by transition.animateFloat(
        0.92f, 1.05f,
        infiniteRepeatable(tween(1400, easing = LinearEasing), RepeatMode.Reverse),
        label = "pulse"
    )
    Canvas(Modifier.size(size.dp)) {
        val c = Offset(this.size.width / 2, this.size.height / 2)
        val r = this.size.minDimension / 2
        drawCircle(Cyan.copy(alpha = 0.12f), r * pulse, c)
        drawCircle(Cyan, r * 0.78f, c, style = Stroke(3f))
        drawCircle(Cyan.copy(alpha = 0.55f), r * 0.58f, c, style = Stroke(2f))
        drawCircle(Cyan.copy(alpha = 0.9f), r * 0.30f * pulse, c)
        for (i in 0 until 24) {
            val a = Math.toRadians((angle + i * 15).toDouble())
            val inner = r * 0.84f
            val outer = r * (if (state.listening || state.speaking) 0.84f + 0.12f * ((i % 5) / 4f) else 0.92f)
            drawLine(
                Cyan.copy(alpha = 0.75f),
                Offset(c.x + (inner * cos(a)).toFloat(), c.y + (inner * sin(a)).toFloat()),
                Offset(c.x + (outer * cos(a)).toFloat(), c.y + (outer * sin(a)).toFloat()),
                strokeWidth = 3f
            )
        }
    }
}

@Composable
fun AssistantScreen(state: AppState) {
    var input by remember { mutableStateOf("") }
    val messages = remember(state.tick) { state.store.messages() }
    Column(Modifier.fillMaxSize().padding(16.dp)) {
        Box(Modifier.fillMaxWidth(), contentAlignment = Alignment.Center) { AiCore(state) }
        Text(
            when {
                state.listening -> "Listening…"
                state.speaking -> "Speaking. Tap STOP or mic to interrupt."
                else -> "At your service, ${state.settings.addressAs}. Ask, or give me multiple actions at once."
            },
            Modifier.align(Alignment.CenterHorizontally), fontSize = 13.sp
        )
        if (!ProviderClient.isConfigured(state.settings)) {
            Text(
                "AI provider not configured yet — local actions work; open-ended chat needs your key in Settings.",
                fontSize = 12.sp, color = MaterialTheme.colorScheme.secondary,
                modifier = Modifier.align(Alignment.CenterHorizontally).padding(top = 4.dp)
            )
        }
        Spacer(Modifier.height(8.dp))
        LazyColumn(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            if (messages.isEmpty()) item {
                Text("No conversation yet. Try: “remind me in 10 minutes to stretch and remember that I like morning briefings”, or ask me anything once your AI provider is configured.")
            }
            items(messages) { m ->
                val mine = m.role == "user"
                Row(Modifier.fillMaxWidth(), horizontalArrangement = if (mine) Arrangement.End else Arrangement.Start) {
                    Surface(
                        shape = RoundedCornerShape(14.dp),
                        color = if (mine) Cyan.copy(alpha = 0.22f) else MaterialTheme.colorScheme.surface,
                        modifier = Modifier.widthIn(max = 320.dp)
                    ) { Text(m.text, Modifier.padding(10.dp), fontSize = 14.sp) }
                }
            }
        }
        Row(Modifier.fillMaxWidth().padding(top = 8.dp), verticalAlignment = Alignment.CenterVertically) {
            OutlinedTextField(
                input, { input = it }, Modifier.weight(1f),
                placeholder = { Text("Message Torn AI…") }, maxLines = 3
            )
            Spacer(Modifier.width(6.dp))
            IconButton(onClick = {
                if (state.listening) state.stopListening()
                else state.startListening { text ->
                    val cleaned = if (state.settings.wakePhrase) text.removePrefix("Hey Torn").trim() else text
                    if (cleaned.isNotBlank()) state.send(cleaned)
                }
            }) {
                Icon(
                    if (state.listening) Icons.Default.MicOff else Icons.Default.Mic,
                    "Voice", tint = if (state.listening) Color.Red else Cyan
                )
            }
            IconButton(onClick = { state.send(input); input = "" }) {
                Icon(Icons.Default.Send, "Send", tint = Cyan)
            }
        }
        Row {
            TextButton(onClick = { state.stopSpeaking() }) { Text("Stop speaking") }
            TextButton(onClick = { state.store.clearMessages(); state.refresh() }) { Text("Clear conversation") }
        }
    }
}

package com.pavankalyan.tornai

import android.Manifest
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.provider.Settings
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.core.content.ContextCompat
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.json.JSONObject
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

fun fmtTime(ms: Long): String = SimpleDateFormat("EEE d MMM HH:mm", Locale.getDefault()).format(Date(ms))

@Composable
fun SectionCard(title: String, content: @Composable ColumnScope.() -> Unit) {
    Card(Modifier.fillMaxWidth().padding(vertical = 6.dp)) {
        Column(Modifier.padding(14.dp)) {
            Text(title, fontSize = 16.sp, color = Cyan)
            Spacer(Modifier.height(8.dp))
            content()
        }
    }
}

@Composable
fun TasksScreen(state: AppState) {
    val tasks = remember(state.tick) { state.store.tasks() }
    LazyColumn(Modifier.fillMaxSize().padding(16.dp)) {
        item { Text("Agent Tasks", fontSize = 20.sp, color = Cyan); Spacer(Modifier.height(8.dp)) }
        if (tasks.isEmpty()) item { Text("No tasks yet. Give Torn AI an instruction on the Assistant screen and its plan will appear here with per-step verification.") }
        items(tasks) { task ->
            val steps = remember(state.tick, task.id) { state.store.steps(task.id) }
            SectionCard(task.objective) {
                Text("Status: ${task.status} • ${fmtTime(task.createdAt)}", fontSize = 12.sp)
                steps.forEach { s ->
                    Text(
                        "${s.seq + 1}. [${s.risk}] ${s.label} — ${s.status}" +
                            if (s.result.isNotBlank()) "\n   ${s.result}" else "",
                        fontSize = 13.sp, modifier = Modifier.padding(vertical = 2.dp)
                    )
                }
                Row {
                    if (task.status == "running") TextButton(onClick = { state.pauseTask(task.id) }) { Text("Pause") }
                    if (task.status == "paused") TextButton(onClick = { state.resumeTask(task.id) }) { Text("Resume") }
                    if (task.status in setOf("running", "paused", "awaiting_confirmation"))
                        TextButton(onClick = { state.cancelTask(task.id) }) { Text("Cancel", color = Color(0xFFF87171)) }
                }
            }
        }
    }
}

@Composable
fun PhoneScreen(state: AppState) {
    val context = LocalContext.current
    var query by remember { mutableStateOf("") }
    var contactQuery by remember { mutableStateOf("") }
    var timerMins by remember { mutableStateOf("5") }
    val apps = remember(state.tick) { runCatching { state.executor.installedApps() }.getOrDefault(emptyList()) }
    val filtered = apps.filter { it.first.contains(query, ignoreCase = true) }.take(40)
    Column(Modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(16.dp)) {
        Text("Phone Control", fontSize = 20.sp, color = Cyan)
        Text(
            "Everything here uses official Android APIs/intents and your permission. Torn AI never accesses mic, camera, screen, contacts or location secretly.",
            fontSize = 12.sp
        )
        SectionCard("Installed apps (${apps.size})") {
            OutlinedTextField(query, { query = it }, label = { Text("Search apps") }, singleLine = true, modifier = Modifier.fillMaxWidth())
            filtered.forEach { (label, pkg) ->
                Row(Modifier.fillMaxWidth().padding(vertical = 2.dp), verticalAlignment = Alignment.CenterVertically) {
                    Text(label, Modifier.weight(1f), fontSize = 14.sp)
                    TextButton(onClick = {
                        runCatching {
                            val intent = context.packageManager.getLaunchIntentForPackage(pkg)
                                ?: error("No launchable screen")
                            context.startActivity(intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
                            state.store.audit("app.launch", label)
                        }.onFailure { state.notice = "Could not open $label: ${it.message}" }
                    }) { Text("Open") }
                }
            }
            if (filtered.isEmpty()) Text("No matching apps.")
        }
        SectionCard("Timer & media") {
            Row(verticalAlignment = Alignment.CenterVertically) {
                OutlinedTextField(timerMins, { timerMins = it.filter { c -> c.isDigit() } }, label = { Text("Minutes") }, singleLine = true, modifier = Modifier.width(110.dp))
                Spacer(Modifier.width(8.dp))
                Button(onClick = {
                    val mins = timerMins.toIntOrNull() ?: return@Button
                    runCatching { state.executor.execute(PlannedAction("TIMER", "Timer", Risk.LOW, (mins * 60).toString()), false) }
                        .onFailure { state.notice = it.message }
                }) { Text("Start timer") }
            }
            Row {
                listOf("play" to "Play", "pause" to "Pause", "next" to "Next", "prev" to "Previous").forEach { (cmd, label) ->
                    TextButton(onClick = {
                        runCatching { state.executor.execute(PlannedAction("MEDIA", label, Risk.LOW, cmd), false) }
                            .onFailure { state.notice = it.message }
                    }) { Text(label) }
                }
            }
        }
        SectionCard("Contacts search") {
            val granted = ContextCompat.checkSelfPermission(context, Manifest.permission.READ_CONTACTS) == PackageManager.PERMISSION_GRANTED
            if (!granted) {
                Text("Contacts permission not granted. Torn AI only searches contacts when you ask.", fontSize = 13.sp)
                Button(onClick = { state.activity.requestPermissions(arrayOf(Manifest.permission.READ_CONTACTS), 42) }) {
                    Text("Grant contacts permission")
                }
            } else {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    OutlinedTextField(contactQuery, { contactQuery = it }, label = { Text("Name") }, singleLine = true, modifier = Modifier.weight(1f))
                    Spacer(Modifier.width(8.dp))
                    Button(onClick = {
                        state.notice = runCatching {
                            state.executor.execute(PlannedAction("CONTACT_SEARCH", "Search", Risk.LOW, contactQuery), false)
                        }.getOrElse { it.message }
                    }) { Text("Search") }
                }
            }
        }
        SectionCard("Notifications & screen (opt-in in Android Settings)") {
            Text(
                "Notification access: ${if (NotificationStore.connected) "ON" else "OFF"} • " +
                    "Screen assistance: ${if (AccessibilityStore.connected) "ON (indicator in header)" else "OFF"}",
                fontSize = 13.sp
            )
            Text(
                "Both are off until you enable them in Android Settings. Screen assistance only reads visible text when you ask, never password fields or secure windows, and Emergency Stop disables its actions.",
                fontSize = 12.sp
            )
            Row {
                TextButton(onClick = {
                    runCatching { context.startActivity(Intent(Settings.ACTION_NOTIFICATION_LISTENER_SETTINGS)) }
                        .onFailure { state.notice = "Open Android Settings > Notifications > Device & app notifications." }
                }) { Text("Notification settings") }
                TextButton(onClick = {
                    runCatching { context.startActivity(Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS)) }
                        .onFailure { state.notice = "Open Android Settings > Accessibility." }
                }) { Text("Accessibility settings") }
            }
            Row {
                TextButton(onClick = {
                    state.notice = runCatching {
                        state.executor.execute(PlannedAction("NOTIFICATIONS", "Notifications", Risk.LOW, ""), false)
                    }.getOrElse { it.message }
                }) { Text("Summarize notifications") }
                TextButton(onClick = {
                    state.notice = runCatching {
                        state.executor.execute(PlannedAction("SCREEN_TEXT", "Screen", Risk.LOW, ""), false)
                    }.getOrElse { it.message }
                }) { Text("Explain screen") }
            }
        }
        SectionCard("Quick intents") {
            Row {
                TextButton(onClick = {
                    context.startActivity(Intent(Intent.ACTION_VIEW, Uri.parse("https://www.google.com")).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
                }) { Text("Open browser") }
                TextButton(onClick = {
                    runCatching { state.executor.execute(PlannedAction("CALENDAR", "Event", Risk.MEDIUM, "New event"), false) }
                        .onFailure { state.notice = it.message }
                }) { Text("New calendar event") }
                TextButton(onClick = {
                    runCatching { context.startActivity(Intent(Settings.ACTION_SETTINGS).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)) }
                }) { Text("Android Settings") }
            }
            Text("Message/email drafts are prepared from the Assistant screen and always need your confirmation; Torn AI never auto-sends.", fontSize = 12.sp)
        }
    }
}

@Composable
fun MemoryScreen(state: AppState) {
    val context = LocalContext.current
    var category by remember { mutableStateOf("Personal") }
    var text by remember { mutableStateOf("") }
    var editing by remember { mutableStateOf<MemoryItem?>(null) }
    var deleting by remember { mutableStateOf<MemoryItem?>(null) }
    val memories = remember(state.tick) { state.store.memories() }

    val exportLauncher = rememberLauncherForActivityResult(ActivityResultContracts.CreateDocument("application/json")) { uri ->
        if (uri != null) {
            runCatching {
                context.contentResolver.openOutputStream(uri)?.use { it.write(state.store.exportJson().toByteArray()) }
                state.store.audit("data.export", "json")
                state.notice = "Memory exported."
            }.onFailure { state.notice = "Export failed: ${it.message}" }
        }
    }
    val importLauncher = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        if (uri != null) {
            runCatching {
                val json = context.contentResolver.openInputStream(uri)?.bufferedReader()?.readText() ?: error("Empty file")
                val n = state.store.importJson(json)
                state.notice = "Imported $n memories. Credential-like items were refused."
                state.refresh()
            }.onFailure { state.notice = "Import failed: ${it.message}" }
        }
    }

    Column(Modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(16.dp)) {
        Text("Personal Memory", fontSize = 20.sp, color = Cyan)
        Text(
            "Starts empty — only what you add lives here. Passwords, OTPs and credentials are refused. " +
                "Say “remember that …” or add below.",
            fontSize = 12.sp
        )
        SectionCard(if (editing == null) "Add memory" else "Edit memory") {
            OutlinedTextField(category, { category = it }, label = { Text("Category (Profile, Routine, Goal, Preference…)") }, singleLine = true, modifier = Modifier.fillMaxWidth())
            Spacer(Modifier.height(6.dp))
            OutlinedTextField(text, { text = it }, label = { Text("What should Torn AI remember?") }, modifier = Modifier.fillMaxWidth())
            Spacer(Modifier.height(8.dp))
            Row {
                Button(onClick = {
                    if (text.isBlank()) return@Button
                    if (Security.credentialLike(text)) {
                        state.notice = "Refused: Torn AI never stores passwords, OTPs or credentials in memory."
                        return@Button
                    }
                    val e = editing
                    if (e == null) state.store.addMemory(category.ifBlank { "Personal" }, text.trim())
                    else state.store.updateMemory(e.id, category.ifBlank { "Personal" }, text.trim())
                    text = ""; editing = null; state.refresh()
                }) { Text(if (editing == null) "Save memory" else "Save changes") }
                if (editing != null) TextButton(onClick = { editing = null; text = "" }) { Text("Cancel") }
            }
        }
        Row {
            TextButton(onClick = { exportLauncher.launch("torn-ai-memory.json") }) { Text("Export JSON") }
            TextButton(onClick = { importLauncher.launch(arrayOf("application/json", "text/plain")) }) { Text("Import JSON") }
        }
        if (memories.isEmpty()) Text("Memory is empty. Add your profile, routines and goals when you're ready — Torn AI assumes nothing.")
        memories.forEach { m ->
            SectionCard("[${m.category}]") {
                Text(m.text, fontSize = 14.sp)
                Text(fmtTime(m.createdAt), fontSize = 11.sp)
                Row {
                    TextButton(onClick = { editing = m; category = m.category; text = m.text }) { Text("Edit") }
                    TextButton(onClick = { deleting = m }) { Text("Delete", color = Color(0xFFF87171)) }
                }
            }
        }
    }
    deleting?.let { m ->
        AlertDialog(
            onDismissRequest = { deleting = null },
            title = { Text("Delete this memory?") },
            text = { Text("HIGH-risk action. This cannot be undone.\n\n${m.text}") },
            confirmButton = {
                Button(onClick = { state.store.deleteMemory(m.id); deleting = null; state.refresh() }) { Text("Delete") }
            },
            dismissButton = { TextButton(onClick = { deleting = null }) { Text("Cancel") } }
        )
    }
}

@Composable
fun DashboardScreen(state: AppState) {
    val memories = remember(state.tick) { state.store.memories() }
    val reminders = remember(state.tick) { state.store.reminders().filter { !it.done } }
    val tasks = remember(state.tick) { state.store.tasks() }
    var briefing by remember { mutableStateOf<String?>(null) }
    Column(Modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(16.dp)) {
        Text("Daily Dashboard", fontSize = 20.sp, color = Cyan)
        SectionCard("Today") {
            if (reminders.isEmpty() && tasks.none { it.status in setOf("running", "paused", "awaiting_confirmation") }) {
                Text("Nothing scheduled yet. Add a reminder or a routine in Memory and your briefing will be built from your own data only — Torn AI assumes no schedule.")
            }
            reminders.take(10).forEach { r ->
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Text("• ${r.text} — ${fmtTime(r.atMillis)}", Modifier.weight(1f), fontSize = 14.sp)
                    TextButton(onClick = { state.store.setReminderDone(r.id, true); state.refresh() }) { Text("Done") }
                    TextButton(onClick = { state.store.deleteReminder(r.id); state.refresh() }) { Text("Delete") }
                }
            }
            tasks.filter { it.status in setOf("running", "paused", "awaiting_confirmation") }.forEach {
                Text("• Task ${it.status}: ${it.objective}", fontSize = 14.sp)
            }
        }
        SectionCard("Morning briefing / evening review") {
            Text(
                if (ProviderClient.isConfigured(state.settings))
                    "Generated by your AI provider from your confirmed memory, tasks and reminders only."
                else
                    "Needs your AI provider configured in Settings. The local summary below works without it.",
                fontSize = 12.sp
            )
            Row {
                Button(onClick = {
                    briefing = buildString {
                        append("Local summary:\n")
                        append("- ${reminders.size} upcoming reminder(s)\n")
                        append("- ${tasks.count { it.status == "completed" }} completed task(s), ")
                        append("${tasks.count { it.status in setOf("running", "paused", "awaiting_confirmation") }} active\n")
                        append("- ${memories.size} memory item(s) stored")
                        if (memories.isEmpty()) append("\nMemory is empty, so I have no routine or goals to brief you on yet.")
                    }
                }) { Text("Local summary") }
                Spacer(Modifier.width(8.dp))
                Button(onClick = {
                    state.scope.launch {
                        briefing = withContext(Dispatchers.IO) {
                            runCatching {
                                ProviderClient.chat(
                                    state.settings, emptyList(), memories,
                                    "Give me a short morning briefing and today's priorities from my memory, " +
                                        "reminders (${reminders.joinToString { it.text }}) and tasks. " +
                                        "If memory is empty, say so and ask what to add."
                                )
                            }.getOrElse { it.message }
                        }
                    }
                }) { Text("AI briefing") }
            }
            briefing?.let { Spacer(Modifier.height(8.dp)); Text(it, fontSize = 14.sp) }
        }
        SectionCard("Your memory at a glance") {
            if (memories.isEmpty()) Text("Empty. Add profile, routines and goals in Personal Memory.")
            memories.groupBy { it.category }.forEach { (cat, items) ->
                Text("$cat: ${items.size} item(s)", fontSize = 14.sp)
            }
        }
    }
}

@Composable
fun DevicesScreen(state: AppState) {
    var name by remember { mutableStateOf("Windows Torn AI") }
    var host by remember { mutableStateOf("") }
    var port by remember { mutableStateOf("8765") }
    var code by remember { mutableStateOf("") }
    var certFp by remember { mutableStateOf("") }
    var busy by remember { mutableStateOf(false) }
    var confirmHigh by remember { mutableStateOf<Pair<String, JSONObject>?>(null) }
    val devices = remember(state.tick) { state.store.devices() }
    val memories = remember(state.tick) { state.store.memories() }

    fun run(label: String, block: () -> String) {
        busy = true
        state.scope.launch {
            val result = withContext(Dispatchers.IO) { runCatching(block) }
            busy = false
            state.notice = result.getOrElse { it.message ?: "$label failed." }
            state.refresh()
        }
    }

    Column(Modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(16.dp)) {
        Text("Connected Devices", fontSize = 20.sp, color = Cyan)
        Text(
            "Windows Torn AI companion: run it on your PC (see windows-companion/README), it prints a pairing code and TLS SHA-256 fingerprint. " +
                "Connects over encrypted wss:// and claims “Connected” only after a verified HMAC handshake. Commands are allowlisted; HIGH ones need confirmation here.",
            fontSize = 12.sp
        )
        SectionCard("Pair Windows Torn AI") {
            OutlinedTextField(name, { name = it }, label = { Text("Device name") }, singleLine = true, modifier = Modifier.fillMaxWidth())
            OutlinedTextField(host, { host = it }, label = { Text("PC IP / host (same Wi-Fi)") }, singleLine = true, modifier = Modifier.fillMaxWidth())
            Row {
                OutlinedTextField(port, { port = it.filter { c -> c.isDigit() } }, label = { Text("Port") }, singleLine = true, modifier = Modifier.width(110.dp))
                Spacer(Modifier.width(8.dp))
                OutlinedTextField(code, { code = it.uppercase() }, label = { Text("Pairing code from PC") }, singleLine = true, modifier = Modifier.weight(1f))
            }
            OutlinedTextField(
                certFp, { certFp = it },
                label = { Text("TLS SHA-256 fingerprint (blank = system CA)") },
                singleLine = true, modifier = Modifier.fillMaxWidth()
            )
            Spacer(Modifier.height(8.dp))
            Button(enabled = !busy && host.isNotBlank() && code.isNotBlank(), onClick = {
                run("Pairing") {
                    state.windows.pair(name.ifBlank { "Windows Torn AI" }, host.trim(), port.toIntOrNull() ?: 8765, code, certFp)
                    "Paired over wss://. Now tap Connect — connected status requires the verified handshake."
                }
            }) { Text(if (busy) "Working…" else "Pair") }
        }
        if (devices.isEmpty()) Text("No paired devices.")
        devices.forEach { d ->
            SectionCard(d.name) {
                Text("${d.host}:${d.port} • ${d.status}", fontSize = 13.sp)
                Row {
                    if (state.windows.connectedDeviceId == d.deviceId) {
                        TextButton(onClick = { state.windows.disconnect(); state.store.setDeviceStatus(d.id, "paired-not-connected"); state.refresh() }) { Text("Disconnect") }
                    } else {
                        TextButton(enabled = !busy, onClick = {
                            run("Connect") { state.windows.connect(d); "Connected and verified: ${d.name}" }
                        }) { Text("Connect (verified)") }
                    }
                    TextButton(onClick = {
                        state.settings.clearDeviceSecret(d.deviceId)
                        state.settings.clearDeviceCertFingerprint(d.deviceId)
                        state.store.deleteDevice(d.id)
                        state.notice = "Device revoked on this phone. Also revoke it in the Windows companion config."
                        state.refresh()
                    }) { Text("Revoke", color = Color(0xFFF87171)) }
                }
            }
        }
        SectionCard("Windows commands (allowlist)") {
            if (!state.windows.isConnected) {
                Text("Connect a device first.", fontSize = 13.sp)
            } else {
                Row {
                    TextButton(enabled = !busy, onClick = { run("Status") { state.windows.command("status") } }) { Text("Status") }
                    TextButton(enabled = !busy, onClick = {
                        run("Media") { state.windows.command("media", JSONObject().put("action", "play_pause")) }
                    }) { Text("Play/Pause PC") }
                    TextButton(enabled = !busy, onClick = {
                        run("Sync") {
                            if (memories.isEmpty()) "Memory is empty — nothing to sync."
                            else state.windows.syncApprovedMemories(memories)
                        }
                    }) { Text("Sync memory (${memories.size})") }
                }
                Row {
                    TextButton(enabled = !busy, onClick = {
                        confirmHigh = "open_app" to JSONObject().put("app", "notepad")
                    }) { Text("Open Notepad on PC (HIGH)") }
                }
                Text("Only memories you stored are synced, only when you tap Sync. File transfer and open-URL are available via the protocol with limits; see PROTOCOL.md.", fontSize = 12.sp)
            }
        }
    }
    confirmHigh?.let { (cmd, args) ->
        AlertDialog(
            onDismissRequest = { confirmHigh = null },
            title = { Text("Confirm HIGH Windows command") },
            text = { Text("Run '$cmd' on your Windows PC?") },
            confirmButton = {
                Button(onClick = {
                    confirmHigh = null
                    run(cmd) { state.windows.command(cmd, args, confirmed = true) }
                }) { Text("Confirm") }
            },
            dismissButton = { TextButton(onClick = { confirmHigh = null }) { Text("Cancel") } }
        )
    }
}

@Composable
fun SecurityScreen(state: AppState) {
    var pin by remember { mutableStateOf("") }
    val audit = remember(state.tick) { state.store.auditLog(60) }
    Column(Modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(16.dp)) {
        Text("Security Center", fontSize = 20.sp, color = Cyan)
        SectionCard("Emergency stop") {
            Text("Cancels active tasks, halts speech/listening, disables screen actions.", fontSize = 13.sp)
            Button(
                onClick = { state.emergencyStop() },
                colors = ButtonDefaults.buttonColors(containerColor = Color(0xFFB91C1C))
            ) { Icon(Icons.Default.StopCircle, null); Spacer(Modifier.width(6.dp)); Text("EMERGENCY STOP") }
            if (!AccessibilityStore.actionsEnabled) {
                Spacer(Modifier.height(6.dp))
                TextButton(onClick = {
                    AccessibilityStore.actionsEnabled = true
                    state.store.audit("screen.actions", "re-enabled by user")
                    state.refresh()
                }) { Text("Re-enable screen actions") }
            }
        }
        SectionCard("Security mode") {
            listOf(
                "owner" to "Owner — normal; HIGH actions need confirmation",
                "guest" to "Guest — LOW actions only",
                "privacy" to "Privacy — no memory saves, notifications or screen reads",
                "high" to "High-security — MEDIUM and HIGH need confirmation"
            ).forEach { (mode, label) ->
                Row(verticalAlignment = Alignment.CenterVertically) {
                    RadioButton(
                        selected = state.settings.securityMode == mode,
                        onClick = {
                            state.settings.securityMode = mode
                            state.store.audit("security.mode", mode)
                            state.refresh()
                        }
                    )
                    Text(label, fontSize = 13.sp)
                }
            }
        }
        SectionCard("PIN & biometrics") {
            Text(
                "PIN: ${if (state.settings.hasPin()) "set (salted hash only)" else "not set"} • " +
                    "Biometric unlock: ${if (state.settings.biometricEnabled) "on" else "off"}",
                fontSize = 13.sp
            )
            Row(verticalAlignment = Alignment.CenterVertically) {
                OutlinedTextField(
                    pin, { pin = it.filter { c -> c.isDigit() }.take(8) },
                    label = { Text("New PIN (4–8 digits)") },
                    visualTransformation = PasswordVisualTransformation(), singleLine = true,
                    modifier = Modifier.weight(1f)
                )
                Spacer(Modifier.width(8.dp))
                Button(onClick = {
                    if (pin.length < 4) { state.notice = "PIN must be at least 4 digits."; return@Button }
                    state.settings.setPin(pin); pin = ""
                    state.store.audit("pin.set", "")
                    state.notice = "PIN set. It will be required on next launch."
                    state.refresh()
                }) { Text("Set PIN") }
            }
            Row {
                if (state.settings.hasPin()) TextButton(onClick = {
                    state.settings.clearPin(); state.store.audit("pin.clear", ""); state.refresh()
                }) { Text("Remove PIN") }
                TextButton(onClick = {
                    state.settings.biometricEnabled = !state.settings.biometricEnabled
                    state.store.audit("biometric.toggle", state.settings.biometricEnabled.toString())
                    state.refresh()
                }) { Text(if (state.settings.biometricEnabled) "Disable biometric unlock" else "Enable biometric unlock") }
                TextButton(onClick = { state.unlocked = false }) { Text("Lock now") }
            }
        }
        SectionCard("Permission dashboard") {
            val context = LocalContext.current
            fun granted(p: String) =
                ContextCompat.checkSelfPermission(context, p) == PackageManager.PERMISSION_GRANTED
            Text("Microphone: ${if (granted(Manifest.permission.RECORD_AUDIO)) "granted (only on mic tap)" else "not granted"}", fontSize = 13.sp)
            Text("Contacts: ${if (granted(Manifest.permission.READ_CONTACTS)) "granted (search on request)" else "not granted"}", fontSize = 13.sp)
            Text("Notifications listener: ${if (NotificationStore.connected) "enabled by you in Android Settings" else "off"}", fontSize = 13.sp)
            Text("Screen assistance: ${if (AccessibilityStore.connected) "enabled by you in Android Settings" else "off"}", fontSize = 13.sp)
            Text("Camera/location: Torn AI does not request them.", fontSize = 13.sp)
            Text("LOW: read/answer/open • MEDIUM: settings, calendar, files, memory • HIGH: send, delete, purchase, share — always confirmed. Financial transactions stay under your direct control.", fontSize = 12.sp)
        }
        SectionCard("Audit log") {
            if (audit.isEmpty()) Text("No audited actions yet.")
            audit.forEach { a ->
                Text("${fmtTime(a.createdAt)} • ${a.action} ${if (a.detail.isNotBlank()) "— ${a.detail}" else ""}", fontSize = 12.sp)
            }
        }
    }
}

@Composable
fun SettingsScreen(state: AppState) {
    var owner by remember { mutableStateOf(state.settings.ownerName) }
    var address by remember { mutableStateOf(state.settings.addressAs) }
    var provider by remember { mutableStateOf(state.settings.provider) }
    var endpoint by remember { mutableStateOf(state.settings.providerEndpoint) }
    var model by remember { mutableStateOf(state.settings.providerModel) }
    var key by remember { mutableStateOf("") }
    var language by remember { mutableStateOf(state.settings.language) }
    var rate by remember { mutableStateOf(state.settings.voiceRate) }
    var volume by remember { mutableStateOf(state.settings.voiceVolume) }
    Column(Modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(16.dp)) {
        Text("Settings", fontSize = 20.sp, color = Cyan)
        SectionCard("Owner") {
            OutlinedTextField(owner, { owner = it }, label = { Text("Owner name") }, singleLine = true, modifier = Modifier.fillMaxWidth())
            OutlinedTextField(address, { address = it }, label = { Text("Address as") }, singleLine = true, modifier = Modifier.fillMaxWidth())
            Button(onClick = {
                state.settings.ownerName = owner.trim().ifBlank { "User" }
                state.settings.addressAs = address.trim()
                state.notice = if (state.settings.addressAs.isNotBlank()) "Saved, ${state.settings.addressAs}." else "Saved."
                state.refresh()
            }) { Text("Save") }
        }
        SectionCard("AI provider (local & optional cloud)") {
            val statusLabel = when {
                state.settings.provider == "local" && state.settings.providerEndpoint.isBlank() ->
                    "local offline mode (no API key needed; memory Q&A & local actions active)"
                ProviderClient.hasRemoteLlm(state.settings) ->
                    "configured (${state.settings.provider} / ${state.settings.providerModel})"
                else -> "incomplete (${state.settings.provider} needs model" +
                    if (state.settings.provider != "local") " & API key)" else " & endpoint)"
            }
            Text(
                "Status: $statusLabel. API keys stay only in Android Keystore-backed encrypted storage, are sent only to your endpoint, and are never hardcoded or logged.",
                fontSize = 12.sp
            )
            Text(
                "• local: Leave endpoint blank for zero-key offline memory Q&A, OR set an Ollama/llama.cpp URL (e.g. http://127.0.0.1:11434/v1/chat/completions) + model (e.g. llama3.2).\n" +
                    "• openai / gemini / compatible: Enter model (e.g. gpt-4o-mini or gemini-2.0-flash) and your own API key.",
                fontSize = 11.sp
            )
            Row {
                listOf("local", "openai", "gemini", "compatible").forEach { p ->
                    FilterChip(selected = provider == p, onClick = { provider = p }, label = { Text(p) }, modifier = Modifier.padding(end = 4.dp))
                }
            }
            OutlinedTextField(model, { model = it }, label = { Text("Model (e.g. llama3.2, gpt-4o-mini, gemini-2.0-flash)") }, singleLine = true, modifier = Modifier.fillMaxWidth())
            OutlinedTextField(
                endpoint, { endpoint = it },
                label = { Text("Endpoint (blank = default; HTTPS or local loopback)") },
                singleLine = true, modifier = Modifier.fillMaxWidth()
            )
            OutlinedTextField(
                key, { key = it },
                label = { Text(if (state.settings.hasProviderKey()) "API key (saved — enter to replace)" else "API key (not required for local)") },
                visualTransformation = PasswordVisualTransformation(), singleLine = true, modifier = Modifier.fillMaxWidth()
            )
            var testing by remember { mutableStateOf(false) }
            Row {
                Button(onClick = {
                    state.settings.provider = provider
                    state.settings.providerModel = model.trim()
                    state.settings.providerEndpoint = endpoint.trim()
                    if (key.isNotBlank()) { state.settings.setProviderKey(key.trim()); key = "" }
                    state.store.audit("provider.config", provider)
                    state.notice = "Provider saved securely."
                    state.refresh()
                }) { Text("Save provider") }
                Spacer(Modifier.width(8.dp))
                OutlinedButton(enabled = !testing, onClick = {
                    state.settings.provider = provider
                    state.settings.providerModel = model.trim()
                    state.settings.providerEndpoint = endpoint.trim()
                    if (key.isNotBlank()) { state.settings.setProviderKey(key.trim()); key = "" }
                    testing = true
                    state.scope.launch {
                        val res = withContext(Dispatchers.IO) { runCatching { ProviderClient.testConnection(state.settings, state.localLlm) } }
                        testing = false
                        state.notice = res.getOrElse { it.message ?: "Connection test failed." }
                        state.refresh()
                    }
                }) { Text(if (testing) "Testing…" else "Test connection") }
                if (state.settings.hasProviderKey()) TextButton(onClick = {
                    state.settings.clearProviderKey(); state.refresh()
                    state.notice = "API key removed."
                }) { Text("Remove key") }
            }
        }
        SectionCard("On-Device LLM & Benchmarks") {
            val caps = remember(state.tick) { state.localLlm.capabilities() }
            val (rec, recReason) = remember(state.tick) { LocalModelCatalog.recommend(caps) }
            val installed = remember(state.tick) { state.localLlm.installedModel() }
            val metrics = state.localLlm.metrics
            Text(
                "Device: ${if (caps.isArm64) "arm64-v8a" else caps.abis.joinToString()} • " +
                    "RAM: ${"%.1f".format(caps.totalRamGb)} GB (${caps.availRamMb} MB free) • " +
                    "Storage: ${caps.freeStorageMb} MB free • Battery: ${caps.batteryPct}%${if (caps.isCharging) " (charging)" else ""}",
                fontSize = 12.sp
            )
            Text(recReason, fontSize = 12.sp)
            Text(
                "Installed model: ${installed?.displayName ?: "none (offline assistant + calculator + memory Q&A active)"}",
                fontSize = 12.sp, color = if (installed != null) Cyan else MaterialTheme.colorScheme.onSurface
            )
            state.modelDownloadProgress?.let { pct ->
                LinearProgressIndicator(progress = { pct / 100f }, modifier = Modifier.fillMaxWidth().padding(vertical = 4.dp))
            }
            state.modelStatus?.let { Text(it, fontSize = 11.sp) }
            Row {
                if (installed == null && rec != null) {
                    Button(enabled = state.modelDownloadProgress == null, onClick = { state.startModelDownload(rec) }) {
                        Text(if (state.modelDownloadProgress != null) "Downloading…" else "Download ${rec.displayName} (${rec.approxSizeMb} MB)")
                    }
                } else if (installed != null) {
                    TextButton(onClick = {
                        state.localLlm.deleteInstalledModels()
                        state.modelStatus = "Local model deleted."
                        state.refresh()
                    }) { Text("Delete local model", color = Color(0xFFF87171)) }
                }
            }
            if (metrics.totalInferences > 0 || metrics.loaded) {
                Text(
                    "Measured telemetry — Load: ${metrics.modelLoadMs} ms • Last latency: ${metrics.lastLatencyMs} ms • " +
                        "Runs: ${metrics.totalInferences} (errors: ${metrics.failedInferences}) • " +
                        "App RAM: ${metrics.appRamMb} MB • Battery: ${metrics.batteryPct}%",
                    fontSize = 11.sp
                )
            }
        }
        SectionCard("Voice & language") {
            Row {
                listOf("auto" to "Auto", "en" to "English", "te" to "Telugu", "hi" to "Hindi", "fr" to "French").forEach { (code, label) ->
                    FilterChip(
                        selected = language == code,
                        onClick = { language = code; state.settings.language = code },
                        label = { Text(label) }, modifier = Modifier.padding(end = 4.dp)
                    )
                }
            }
            Text("Speech rate: ${"%.2f".format(rate)}", fontSize = 13.sp)
            Slider(rate, { rate = it; state.settings.voiceRate = it }, valueRange = 0.5f..1.8f)
            Text("Voice volume: ${"%.2f".format(volume)}", fontSize = 13.sp)
            Slider(volume, { volume = it; state.settings.voiceVolume = it }, valueRange = 0f..1f)
            Row(verticalAlignment = Alignment.CenterVertically) {
                Switch(state.settings.ttsEnabled, { state.settings.ttsEnabled = it; state.refresh() })
                Text(" Spoken replies", fontSize = 13.sp)
                Spacer(Modifier.width(16.dp))
                Switch(state.settings.wakePhrase, { state.settings.wakePhrase = it; state.refresh() })
                Text(" “Hey Torn” strip (in-app only)", fontSize = 13.sp)
            }
            Text("Background wake word needs a native foreground service and is not claimed here; tap the mic.", fontSize = 12.sp)
            TextButton(onClick = {
                val greeting = if (state.settings.addressAs.isNotBlank()) "At your service, ${state.settings.addressAs}. " else ""
                state.say("${greeting}Torn AI voice check complete.")
            }) {
                Text("Test voice")
            }
        }
        SectionCard("Appearance") {
            Row {
                FilterChip(selected = state.settings.theme == "dark", onClick = { state.settings.theme = "dark"; state.refresh() }, label = { Text("Dark navy") })
                Spacer(Modifier.width(8.dp))
                FilterChip(selected = state.settings.theme == "light", onClick = { state.settings.theme = "light"; state.refresh() }, label = { Text("Light") })
            }
        }
        SectionCard("About Torn AI") {
            Text("Torn AI v1.0.0-beta.4 (com.pavankalyan.tornai)", fontSize = 13.sp, color = Cyan)
            Text(
                "Created and Built by PavanKalyan (Pavan Kalyan Sankranthi)\n" +
                    "Founder & Lead Maintainer: PavanKalyan\n" +
                    "GitHub: github.com/Pavankalyan-13-p",
                fontSize = 12.sp
            )
            Text(
                "Memory, tasks, and reminders persist in on-device SQLite; API keys, PIN hashes, and companion secrets are stored in Android Keystore-backed encrypted storage.",
                fontSize = 12.sp
            )
            Text(
                "Open-source software built with Kotlin, Jetpack Compose, Material 3, AndroidX Security & Biometric, and OkHttp. Includes AI-assisted development acknowledgments (see CREDITS.md).",
                fontSize = 12.sp
            )
        }
    }
}

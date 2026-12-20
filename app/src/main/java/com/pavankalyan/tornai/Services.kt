package com.pavankalyan.tornai

import android.accessibilityservice.AccessibilityService
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.os.Build
import android.service.notification.NotificationListenerService
import android.service.notification.StatusBarNotification
import android.view.accessibility.AccessibilityEvent
import android.view.accessibility.AccessibilityNodeInfo
import androidx.core.app.NotificationCompat

/** Reminder notifications fired by AlarmManager. */
class ReminderReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        val text = intent.getStringExtra("text") ?: "Reminder"
        val id = intent.getLongExtra("id", System.currentTimeMillis())
        val nm = context.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        if (Build.VERSION.SDK_INT >= 26) {
            nm.createNotificationChannel(
                NotificationChannel("torn_ai_reminders", "Torn AI Reminders", NotificationManager.IMPORTANCE_HIGH)
            )
        }
        val open = PendingIntent.getActivity(
            context, 0, Intent(context, MainActivity::class.java),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
        val notif = NotificationCompat.Builder(context, "torn_ai_reminders")
            .setSmallIcon(android.R.drawable.ic_dialog_info)
            .setContentTitle("Torn AI reminder")
            .setContentText(text)
            .setStyle(NotificationCompat.BigTextStyle().bigText(text))
            .setContentIntent(open)
            .setAutoCancel(true)
            .build()
        runCatching { nm.notify((id % Int.MAX_VALUE).toInt(), notif) }
        Store(context).apply { setReminderDone(id, true); audit("reminder.fired", text) }
    }
}

/**
 * Authorized notifications only. This listener does nothing until the user enables
 * Torn AI in Android Settings > Notifications > Device & app notifications.
 * Summaries are produced on request from the currently active notifications;
 * nothing is uploaded anywhere.
 */
object NotificationStore {
    @Volatile var connected: Boolean = false
    @Volatile var listener: TornNotificationListener? = null

    fun summary(): String {
        val l = listener
        if (!connected || l == null) {
            throw IllegalStateException(
                "Notification access is not enabled yet. Enable Torn AI in Android Settings > " +
                "Notifications > Device & app notifications, then ask again. I never read notifications secretly."
            )
        }
        val active = runCatching { l.activeNotifications?.toList() ?: emptyList() }.getOrDefault(emptyList())
        if (active.isEmpty()) return "No active notifications right now."
        val lines = active.take(20).map { sbn ->
            val extras = sbn.notification.extras
            val title = extras.getCharSequence("android.title")?.toString().orEmpty()
            val text = extras.getCharSequence("android.text")?.toString().orEmpty()
            "- ${sbn.packageName.substringAfterLast('.')}: ${title.ifBlank { "(no title)" }} ${if (text.isNotBlank()) "— $text" else ""}"
        }
        return "You have ${active.size} active notification(s):\n" + lines.joinToString("\n")
    }
}

class TornNotificationListener : NotificationListenerService() {
    override fun onListenerConnected() {
        NotificationStore.connected = true
        NotificationStore.listener = this
    }
    override fun onListenerDisconnected() {
        NotificationStore.connected = false
        NotificationStore.listener = null
    }
    override fun onNotificationPosted(sbn: StatusBarNotification?) { /* summary is on-request only */ }
    override fun onNotificationRemoved(sbn: StatusBarNotification?) {}
}

/**
 * Screen assistance, opt-in via Android Settings > Accessibility.
 * - Only acts when the user explicitly asks (snapshot) or confirms a HIGH tap.
 * - Password fields are never read; FLAG_SECURE windows expose nothing.
 * - Emergency Stop sets [actionsEnabled] false until the user re-enables in-app.
 * - The app UI shows a persistent indicator while [connected] is true.
 */
object AccessibilityStore {
    @Volatile var service: TornAccessibilityService? = null
    @Volatile var actionsEnabled: Boolean = true
    val connected: Boolean get() = service != null

    fun snapshotText(): String {
        val svc = service ?: throw IllegalStateException(
            "Screen assistance is not enabled yet. Enable 'Torn AI Screen Assistance' in " +
            "Android Settings > Accessibility, then ask again. I never read your screen secretly."
        )
        if (!actionsEnabled) throw IllegalStateException("Screen actions are stopped. Re-enable them in Security Center.")
        val root = svc.rootInActiveWindow
            ?: return "I cannot see the current screen. It may be a secure window, which Android rightly hides from me."
        val texts = mutableListOf<String>()
        collect(root, texts, 0)
        root.recycle()
        if (texts.isEmpty()) return "The visible screen exposes no readable text."
        return "Visible screen text:\n" + texts.distinct().take(60).joinToString("\n") { "- $it" }
    }

    private fun collect(node: AccessibilityNodeInfo?, out: MutableList<String>, depth: Int) {
        if (node == null || depth > 25 || out.size > 200) return
        if (!node.isPassword) {
            node.text?.toString()?.takeIf { it.isNotBlank() }?.let { out += it.trim() }
            node.contentDescription?.toString()?.takeIf { it.isNotBlank() }?.let { out += it.trim() }
        }
        for (i in 0 until node.childCount) collect(node.getChild(i), out, depth + 1)
    }

    fun clickByText(target: String): String {
        val svc = service ?: throw IllegalStateException(
            "Screen assistance is not enabled yet. Enable it in Android Settings > Accessibility first."
        )
        if (!actionsEnabled) throw IllegalStateException("Screen actions are stopped. Re-enable them in Security Center.")
        val root = svc.rootInActiveWindow
            ?: throw IllegalStateException("I cannot see the current screen (it may be a secure window).")
        val matches = root.findAccessibilityNodeInfosByText(target)
        var clicked = false
        for (node in matches) {
            var n: AccessibilityNodeInfo? = node
            var hops = 0
            while (n != null && hops < 6) {
                if (n.isClickable && n.performAction(AccessibilityNodeInfo.ACTION_CLICK)) { clicked = true; break }
                n = n.parent; hops++
            }
            if (clicked) break
        }
        root.recycle()
        if (!clicked) throw IllegalStateException("I could not find a tappable element labelled '$target'. Nothing was tapped.")
        return "Tapped '$target' as you confirmed. Please verify the result on screen."
    }
}

class TornAccessibilityService : AccessibilityService() {
    override fun onServiceConnected() {
        AccessibilityStore.service = this
        AccessibilityStore.actionsEnabled = true
    }
    override fun onAccessibilityEvent(event: AccessibilityEvent?) {
        // Deliberately passive: Torn AI does not watch or record screen activity.
        // It only reads a snapshot when the user explicitly asks.
    }
    override fun onInterrupt() {}
    override fun onDestroy() {
        if (AccessibilityStore.service === this) AccessibilityStore.service = null
        super.onDestroy()
    }
}

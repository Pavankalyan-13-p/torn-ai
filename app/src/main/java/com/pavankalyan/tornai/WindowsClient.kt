package com.pavankalyan.tornai

import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import org.json.JSONArray
import org.json.JSONObject
import java.security.SecureRandom
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import javax.crypto.Mac
import javax.crypto.spec.SecretKeySpec

/**
 * Windows Torn AI companion client. Protocol: see PROTOCOL.md.
 * - Pairing: short code shown on the PC -> server issues device_id + secret
 *   (secret stored only in Keystore-backed encrypted prefs).
 * - Auth: HMAC-SHA256 challenge-response. "Connected" is claimed ONLY after
 *   auth_ok from a verified handshake.
 * - Commands: allowlist only; HIGH commands require confirmed=true from an
 *   explicit on-phone confirmation. No arbitrary shell, ever.
 */
class WindowsClient(private val store: Store, private val settings: SecureSettings) {

    @Volatile var connectedDeviceId: String? = null
        private set
    private var socket: WebSocket? = null
    private val http = OkHttpClient.Builder().pingInterval(20, TimeUnit.SECONDS).build()
    private val pending = ConcurrentHashMap<String, (JSONObject) -> Unit>()

    val isConnected: Boolean get() = connectedDeviceId != null && socket != null

    private fun hmacHex(secret: String, message: String): String {
        val mac = Mac.getInstance("HmacSHA256")
        mac.init(SecretKeySpec(secret.toByteArray(Charsets.UTF_8), "HmacSHA256"))
        return mac.doFinal(message.toByteArray(Charsets.UTF_8)).joinToString("") { "%02x".format(it) }
    }
    private fun randomHex(bytes: Int): String {
        val b = ByteArray(bytes); SecureRandom().nextBytes(b)
        return b.joinToString("") { "%02x".format(it) }
    }

    /** Blocking pair call; run off the main thread. Returns device row id. */
    fun pair(name: String, host: String, port: Int, code: String): Long {
        val latch = CountDownLatch(1)
        var resultId = -1L
        var error: String? = null
        val request = Request.Builder().url("ws://$host:$port/torn").build()
        val ws = http.newWebSocket(request, object : WebSocketListener() {
            override fun onOpen(webSocket: WebSocket, response: Response) {
                webSocket.send(
                    JSONObject().put("type", "pair").put("code", code.trim().uppercase())
                        .put("device_name", name).toString()
                )
            }
            override fun onMessage(webSocket: WebSocket, text: String) {
                val msg = runCatching { JSONObject(text) }.getOrNull() ?: return
                when (msg.optString("type")) {
                    "pair_ok" -> {
                        val deviceId = msg.optString("device_id")
                        val secret = msg.optString("secret")
                        if (deviceId.isBlank() || secret.isBlank()) {
                            error = "Pairing reply was incomplete."
                        } else {
                            settings.setDeviceSecret(deviceId, secret)
                            resultId = store.addDevice(name, host, port, deviceId)
                            store.audit("device.paired", "$name $host:$port")
                        }
                        webSocket.close(1000, "paired"); latch.countDown()
                    }
                    "pair_rejected" -> {
                        error = "Pairing rejected: " + msg.optString("detail", "wrong or expired code")
                        webSocket.close(1000, "rejected"); latch.countDown()
                    }
                }
            }
            override fun onFailure(webSocket: WebSocket, t: Throwable, response: Response?) {
                error = "Could not reach the Windows companion at $host:$port. Is it running on the same network?"
                latch.countDown()
            }
        })
        if (!latch.await(15, TimeUnit.SECONDS)) {
            ws.cancel()
            throw IllegalStateException("Pairing timed out. Check the companion is running and the code is fresh.")
        }
        error?.let { throw IllegalStateException(it) }
        return resultId
    }

    /** Blocking authenticated connect; run off the main thread. */
    fun connect(device: DeviceItem) {
        disconnect()
        val secret = settings.deviceSecret(device.deviceId)
        if (secret.isBlank()) throw IllegalStateException("No pairing secret for this device. Pair again.")
        val latch = CountDownLatch(1)
        var error: String? = null
        val clientNonce = randomHex(16)
        val request = Request.Builder().url("ws://${device.host}:${device.port}/torn").build()
        socket = http.newWebSocket(request, object : WebSocketListener() {
            override fun onOpen(webSocket: WebSocket, response: Response) {
                webSocket.send(
                    JSONObject().put("type", "auth").put("device_id", device.deviceId)
                        .put("nonce_client", clientNonce).toString()
                )
            }
            override fun onMessage(webSocket: WebSocket, text: String) {
                val msg = runCatching { JSONObject(text) }.getOrNull() ?: return
                when (msg.optString("type")) {
                    "challenge" -> {
                        val serverNonce = msg.optString("nonce_server")
                        val proof = hmacHex(secret, "$clientNonce:$serverNonce")
                        webSocket.send(JSONObject().put("type", "auth_response").put("hmac", proof).toString())
                    }
                    "auth_ok" -> {
                        connectedDeviceId = device.deviceId
                        store.setDeviceStatus(device.id, "connected-verified")
                        store.audit("device.connected", device.name)
                        latch.countDown()
                    }
                    "auth_rejected" -> {
                        error = "Windows companion rejected authentication: " +
                            msg.optString("detail", "device may be revoked")
                        store.setDeviceStatus(device.id, "auth-rejected")
                        latch.countDown()
                    }
                    "result" -> {
                        pending.remove(msg.optString("id"))?.invoke(msg)
                    }
                }
            }
            override fun onClosed(webSocket: WebSocket, code: Int, reason: String) {
                if (connectedDeviceId == device.deviceId) {
                    connectedDeviceId = null
                    store.setDeviceStatus(device.id, "paired-not-connected")
                }
            }
            override fun onFailure(webSocket: WebSocket, t: Throwable, response: Response?) {
                if (connectedDeviceId == device.deviceId) connectedDeviceId = null
                if (latch.count > 0) {
                    error = "Could not reach ${device.name} at ${device.host}:${device.port}."
                    latch.countDown()
                }
            }
        })
        if (!latch.await(15, TimeUnit.SECONDS)) {
            disconnect()
            throw IllegalStateException("Connection timed out. The companion did not complete the verified handshake.")
        }
        error?.let { disconnect(); throw IllegalStateException(it) }
    }

    fun disconnect() {
        runCatching { socket?.close(1000, "bye") }
        socket = null
        connectedDeviceId = null
    }

    /**
     * Send an allowlisted command. HIGH commands (open_app, file_receive)
     * require confirmed=true, set only after the user confirms on the phone.
     * Blocking; run off the main thread.
     */
    fun command(name: String, args: JSONObject = JSONObject(), confirmed: Boolean = false): String {
        val ws = socket ?: throw IllegalStateException("Not connected to Windows Torn AI. Connect first (verified handshake).")
        if (connectedDeviceId == null) throw IllegalStateException("Not authenticated yet.")
        val allowlist = setOf("status", "open_url", "open_app", "media", "file_receive", "sync_memory", "revoke_self")
        if (name !in allowlist) throw IllegalStateException("Command '$name' is not on the allowlist.")
        val high = name in setOf("open_app", "file_receive")
        if (high && !confirmed) throw IllegalStateException("Confirmation required for HIGH Windows command '$name'.")
        val id = randomHex(8)
        val latch = CountDownLatch(1)
        var reply: JSONObject? = null
        pending[id] = { reply = it; latch.countDown() }
        ws.send(
            JSONObject().put("type", "command").put("id", id).put("name", name)
                .put("args", args).put("confirmed", confirmed).toString()
        )
        if (!latch.await(20, TimeUnit.SECONDS)) {
            pending.remove(id)
            throw IllegalStateException("Windows companion did not reply in time.")
        }
        val r = reply ?: throw IllegalStateException("Empty reply from Windows companion.")
        store.audit("windows.command", "$name ok=${r.optBoolean("ok")}")
        if (!r.optBoolean("ok")) throw IllegalStateException("Windows companion refused '$name': " + r.optString("detail"))
        return r.optString("detail", "Done.")
    }

    fun syncApprovedMemories(items: List<MemoryItem>): String {
        val arr = JSONArray()
        items.forEach { arr.put(JSONObject().put("category", it.category).put("text", it.text)) }
        return command("sync_memory", JSONObject().put("items", arr), confirmed = true)
    }
}

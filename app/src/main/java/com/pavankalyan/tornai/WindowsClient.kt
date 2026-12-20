package com.pavankalyan.tornai

import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import org.json.JSONArray
import org.json.JSONObject
import java.security.MessageDigest
import java.security.SecureRandom
import java.security.cert.CertificateException
import java.security.cert.X509Certificate
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import javax.crypto.Mac
import javax.crypto.spec.SecretKeySpec
import javax.net.ssl.HostnameVerifier
import javax.net.ssl.SSLContext
import javax.net.ssl.SSLException
import javax.net.ssl.X509TrustManager

/**
 * Windows Torn AI companion client over encrypted wss://. Protocol: see PROTOCOL.md.
 * - Transport: TLS (wss://) with either system CA + hostname verification or
 *   strict SHA-256 certificate fingerprint pinning for self-signed LAN certs.
 * - Pairing: short code shown on the PC -> server issues device_id + secret
 *   (secret & pinned cert fingerprint stored only in Keystore-backed encrypted prefs).
 * - Auth: HMAC-SHA256 challenge-response. "Connected" is claimed ONLY after
 *   auth_ok from a verified handshake.
 * - Commands: allowlist only; HIGH commands require confirmed=true from an
 *   explicit on-phone confirmation. No arbitrary shell, ever.
 */
class WindowsClient(private val store: Store, private val settings: SecureSettings) {

    @Volatile var connectedDeviceId: String? = null
        private set
    private var socket: WebSocket? = null
    private val defaultHttp = OkHttpClient.Builder().pingInterval(20, TimeUnit.SECONDS).build()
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

    private fun normalizeFingerprint(raw: String): String =
        raw.replace(":", "").replace(" ", "").trim().uppercase()

    private fun certSha256Hex(cert: X509Certificate): String =
        MessageDigest.getInstance("SHA-256").digest(cert.encoded).joinToString("") { "%02X".format(it) }

    /**
     * Build an OkHttpClient for wss://:
     * - If [certFingerprint] is blank, uses standard Android system CA + strict hostname verification.
     * - If [certFingerprint] is provided, enforces exact SHA-256 leaf certificate pinning + validity dates.
     */
    private fun clientFor(certFingerprint: String): OkHttpClient {
        val expected = normalizeFingerprint(certFingerprint)
        if (expected.isBlank()) return defaultHttp
        require(expected.matches(Regex("^[0-9A-F]{64}$"))) {
            "TLS certificate fingerprint must be a 64-character SHA-256 hex string."
        }
        val trustManager = object : X509TrustManager {
            override fun checkClientTrusted(chain: Array<X509Certificate>, authType: String) {
                throw CertificateException("Client certificates are not supported")
            }
            override fun checkServerTrusted(chain: Array<X509Certificate>, authType: String) {
                val leaf = chain.firstOrNull() ?: throw CertificateException("Empty server certificate chain")
                leaf.checkValidity()
                val actual = certSha256Hex(leaf)
                if (!MessageDigest.isEqual(actual.toByteArray(), expected.toByteArray())) {
                    throw CertificateException("TLS certificate fingerprint mismatch")
                }
            }
            override fun getAcceptedIssuers(): Array<X509Certificate> = emptyArray()
        }
        val sslContext = SSLContext.getInstance("TLS")
        sslContext.init(null, arrayOf(trustManager), SecureRandom())
        val verifier = HostnameVerifier { _, session ->
            val leaf = session.peerCertificates.firstOrNull() as? X509Certificate ?: return@HostnameVerifier false
            MessageDigest.isEqual(certSha256Hex(leaf).toByteArray(), expected.toByteArray())
        }
        return OkHttpClient.Builder()
            .pingInterval(20, TimeUnit.SECONDS)
            .sslSocketFactory(sslContext.socketFactory, trustManager)
            .hostnameVerifier(verifier)
            .build()
    }

    /** Blocking pair call over wss://; run off the main thread. Returns device row id. */
    fun pair(name: String, host: String, port: Int, code: String, certFingerprint: String = ""): Long {
        val normalizedFp = normalizeFingerprint(certFingerprint)
        val http = clientFor(normalizedFp)
        val latch = CountDownLatch(1)
        var resultId = -1L
        var error: String? = null
        val request = Request.Builder().url("wss://$host:$port/torn").build()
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
                            if (normalizedFp.isNotBlank()) settings.setDeviceCertFingerprint(deviceId, normalizedFp)
                            resultId = store.addDevice(name, host, port, deviceId)
                            store.audit("device.paired", "$name wss://$host:$port")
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
                error = if (t is SSLException) {
                    "TLS certificate validation failed for $host:$port. Check the SHA-256 certificate fingerprint printed by the Windows companion."
                } else {
                    "Could not reach the Windows companion at wss://$host:$port. Is it running on the same network?"
                }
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

    /** Blocking authenticated connect over wss://; run off the main thread. */
    fun connect(device: DeviceItem) {
        disconnect()
        val secret = settings.deviceSecret(device.deviceId)
        if (secret.isBlank()) throw IllegalStateException("No pairing secret for this device. Pair again.")
        val fp = settings.deviceCertFingerprint(device.deviceId)
        val http = clientFor(fp)
        val latch = CountDownLatch(1)
        var error: String? = null
        val clientNonce = randomHex(16)
        val request = Request.Builder().url("wss://${device.host}:${device.port}/torn").build()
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
                    error = if (t is SSLException) {
                        "TLS certificate validation failed for ${device.name} (${device.host}:${device.port})."
                    } else {
                        "Could not reach ${device.name} at wss://${device.host}:${device.port}."
                    }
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

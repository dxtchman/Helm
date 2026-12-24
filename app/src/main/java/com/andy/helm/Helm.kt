package com.andy.helm

import android.graphics.BitmapFactory
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import android.os.Build
import android.util.Base64
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.asImageBitmap
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import okio.ByteString
import org.json.JSONArray
import org.json.JSONObject
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.InetAddress
import java.net.Socket
import javax.net.SocketFactory
import java.util.concurrent.TimeUnit
import javax.crypto.Mac
import javax.crypto.spec.SecretKeySpec

data class PcApp(val id: String, val name: String, val icon: ImageBitmap?)
data class PcCommand(val id: String, val name: String, val icon: String)

enum class Status { Idle, Connecting, Connected, Unpaired, Offline }

data class ConnState(
    val status: Status = Status.Idle,
    val message: String = "",
    val via: String = "",
)

/** The connection to the Helm agent on the PC. */
object Helm {
    val state = MutableStateFlow(ConnState())
    val stats = MutableStateFlow<JSONObject?>(null)
    val media = MutableStateFlow<JSONObject?>(null)
    val volume = MutableStateFlow<Pair<Float, Boolean>?>(null)
    val apps = MutableStateFlow<List<PcApp>?>(null)
    val commands = MutableStateFlow<List<PcCommand>>(emptyList())
    val frame = MutableStateFlow<ImageBitmap?>(null)
    val screenError = MutableStateFlow<String?>(null)
    val events = MutableSharedFlow<String>(extraBufferCapacity = 16)
    val clipboard = MutableSharedFlow<String>(extraBufferCapacity = 4)
    val cmdResult = MutableSharedFlow<Pair<String, String>>(extraBufferCapacity = 4)

    private val http = OkHttpClient.Builder()
        // No Nagle: tiny mouse messages go out at once instead of waiting
        // for the PC's (delayed) ACK, which made the pointer trail behind.
        .socketFactory(NoDelaySocketFactory)
        .connectTimeout(4, TimeUnit.SECONDS)
        .pingInterval(15, TimeUnit.SECONDS)
        .readTimeout(0, TimeUnit.SECONDS)
        .build()

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private var loop: Job? = null
    @Volatile private var ws: WebSocket? = null
    private var wantStats = false
    private var wantMedia = false
    private var screenReq: JSONObject? = null
    private val frames = Channel<ByteString>(Channel.UNLIMITED)

    init {
        scope.launch(Dispatchers.Default) {
            for (first in frames) {
                // Only decode the newest frame; older ones are already stale.
                var bytes = first
                while (true) bytes = frames.tryReceive().getOrNull() ?: break
                val arr = bytes.toByteArray()
                val bmp = BitmapFactory.decodeByteArray(arr, 0, arr.size)
                if (bmp != null && screenReq != null) frame.value = bmp.asImageBitmap()
            }
        }
    }

    // ------------------------------------------------------------ connection

    fun connect() {
        if (loop?.isActive == true) return
        if (!Prefs.paired) {
            state.value = ConnState(Status.Unpaired, "Pair with your PC in Settings")
            return
        }
        loop = scope.launch {
            var backoff = 1000L
            while (isActive) {
                // Off Wi-Fi the home address can't answer, so go through the VPS first instead of waiting on it
                val local = onLocalNetwork()
                val urls = listOf("Home" to Prefs.home, "Away" to Prefs.away).filter { it.second.isNotBlank() }
                    .let { if (local) it else it.reversed() }
                if (urls.isEmpty()) {
                    state.value = ConnState(Status.Unpaired, "Add your PC's address in Settings")
                    return@launch
                }
                state.value = ConnState(Status.Connecting, "Connecting…")
                var connected = false
                var denied: String? = null
                for ((label, url) in urls) {
                    val r = attempt(label, url, if (label == "Home") 3000 else 9000)
                    if (r.denied != null) { denied = r.denied; break }
                    if (r.connected) { connected = true; break }
                }
                if (denied != null) {
                    state.value = ConnState(Status.Unpaired, denied)
                    return@launch
                }
                if (connected) backoff = 1000L
                state.value = ConnState(Status.Offline, when {
                    Prefs.away.isBlank() && !local ->
                        "You're off your home Wi-Fi and Helm has no away address. Add it in Settings (or connect at home once)."
                    Prefs.away.isBlank() -> "Can't reach your PC at home. Retrying…"
                    else -> "Can't reach your PC. Retrying…"
                })
                delay(backoff)
                backoff = (backoff * 2).coerceAtMost(10_000L)
            }
        }
    }

    /** On Wi-Fi, Ethernet or a VPN, where the home address may answer. */
    private fun onLocalNetwork(): Boolean = runCatching {
        val cm = Prefs.app.getSystemService(ConnectivityManager::class.java)
        val caps = cm.getNetworkCapabilities(cm.activeNetwork) ?: return@runCatching false
        caps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) || caps.hasTransport(NetworkCapabilities.TRANSPORT_ETHERNET) ||
            caps.hasTransport(NetworkCapabilities.TRANSPORT_VPN)
    }.getOrDefault(true)

    fun disconnect() {
        loop?.cancel()
        loop = null
        ws?.close(1000, null)
        ws = null
        if (state.value.status != Status.Unpaired) state.value = ConnState(Status.Idle)
    }

    fun reconnect() {
        disconnect()
        connect()
    }

    private class Result(val connected: Boolean, val denied: String? = null)

    private suspend fun attempt(label: String, base: String, timeoutMs: Long): Result {
        val authed = CompletableDeferred<Boolean>()
        val closed = CompletableDeferred<Unit>()
        var deniedMsg: String? = null
        val listener = object : WebSocketListener() {
            override fun onMessage(webSocket: WebSocket, text: String) {
                val m = runCatching { JSONObject(text) }.getOrNull() ?: return
                when (m.optString("t")) {
                    "hello" -> {
                        val mac = hmac(Prefs.token, m.optString("nonce"))
                        webSocket.send(JSONObject().put("t", "auth").put("mac", mac).toString())
                    }
                    "ok" -> {
                        Prefs.updateFromPc(m.optString("name"), m.optString("mac"))
                        Prefs.updateAway(m.optString("away"))
                        m.optJSONArray("commands")?.let { Prefs.saveCommands(it.toString()) }
                        commands.value = m.optJSONArray("commands").objects().map {
                            PcCommand(it.optString("id"), it.optString("name"), it.optString("icon"))
                        }
                        authed.complete(true)
                    }
                    "denied" -> {
                        deniedMsg = m.optString("msg", "This phone isn't paired")
                        authed.complete(false)
                    }
                    else -> handle(m)
                }
            }

            override fun onMessage(webSocket: WebSocket, bytes: ByteString) {
                // Ack on arrival so the PC sends the next frame while this one decodes.
                webSocket.send("""{"t":"ack"}""")
                frames.trySend(bytes)
            }

            override fun onFailure(webSocket: WebSocket, t: Throwable, response: Response?) {
                authed.complete(false); closed.complete(Unit)
            }

            override fun onClosing(webSocket: WebSocket, code: Int, reason: String) {
                webSocket.close(1000, null)
            }

            override fun onClosed(webSocket: WebSocket, code: Int, reason: String) {
                authed.complete(false); closed.complete(Unit)
            }
        }
        val socket = try {
            http.newWebSocket(Request.Builder().url(wsUrl(base)).build(), listener)
        } catch (e: IllegalArgumentException) {
            return Result(false)
        }
        val ok = withTimeoutOrNull(timeoutMs) { authed.await() } ?: false
        if (!ok) {
            socket.cancel()
            return Result(false, deniedMsg?.let { if (it.contains("paired")) "$it. Pair again in Settings." else it })
        }
        ws = socket
        state.value = ConnState(Status.Connected, via = label)
        resubscribe()
        try {
            closed.await()
        } finally {
            if (ws === socket) ws = null
            socket.cancel()
        }
        return Result(true)
    }

    private fun resubscribe() {
        send(JSONObject().put("t", "sub").put("stats", wantStats).put("media", wantMedia))
        screenReq?.let { send(it) }
    }

    private fun handle(m: JSONObject) {
        when (m.optString("t")) {
            "stats" -> stats.value = m
            "media" -> media.value = m
            "vol" -> volume.value = m.optDouble("level", 0.0).toFloat() to m.optBoolean("muted")
            "apps" -> apps.value = m.optJSONArray("list").objects().map {
                PcApp(it.optString("id"), it.optString("name"), decodeImage(it.optString("icon")))
            }
            "screen_error" -> screenError.value = m.optString("msg")
            "screeninfo" -> screenError.value = null
            "toast" -> events.tryEmit(m.optString("msg"))
            "error" -> events.tryEmit(m.optString("msg"))
            "clip" -> clipboard.tryEmit(m.optString("s"))
            "cmd_result" -> cmdResult.tryEmit(m.optString("id") to
                    (m.optString("out").ifBlank { "(no output, exit code ${m.optInt("code")})" }))
        }
    }

    // ------------------------------------------------------------ sending

    fun send(obj: JSONObject) {
        ws?.send(obj.toString())
    }

    private fun msg(t: String) = JSONObject().put("t", t)

    fun move(dx: Float, dy: Float) = send(msg("move").put("dx", dx.toDouble()).put("dy", dy.toDouble()))
    fun moveAbs(x: Float, y: Float) = send(msg("abs").put("x", x.toDouble()).put("y", y.toDouble()))
    fun button(b: String, s: String = "click") = send(msg("btn").put("b", b).put("s", s))
    fun scroll(dx: Float, dy: Float, finish: Boolean = false) =
        send(msg("scroll").put("dx", dx.toDouble()).put("dy", dy.toDouble()).put("finish", finish))

    fun key(k: String, mods: List<String> = emptyList()) =
        send(msg("key").put("k", k).put("mods", JSONArray(mods)))

    fun combo(vararg keys: String) = send(msg("combo").put("keys", JSONArray(keys.toList())))
    fun text(s: String) = send(msg("text").put("s", s))
    fun mediaAction(a: String) = send(msg("media").put("a", a))
    fun vol(a: String) = send(msg("vol").put("a", a))
    fun volSet(v: Float) = send(msg("vol").put("set", v.toDouble()))
    fun power(a: String) = send(msg("power").put("a", a))
    fun killswitch() = send(msg("killswitch"))
    fun requestApps() = send(msg("apps"))
    fun launch(id: String) = send(msg("launch").put("id", id))
    fun runCommand(id: String) = send(msg("run").put("id", id))
    fun clipSet(s: String) = send(msg("clip_set").put("s", s))
    fun clipGet() = send(msg("clip_get"))
    fun approve() = send(msg("approve"))

    fun subscribeStats(on: Boolean) {
        wantStats = on; send(msg("sub").put("stats", on))
    }

    fun subscribeMedia(on: Boolean) {
        wantMedia = on; send(msg("sub").put("media", on))
    }

    fun screen(on: Boolean, quality: Int = Prefs.quality) {
        if (on) {
            val (w, q, fps) = when (quality) {
                0 -> Triple(960, 40, 20)
                2 -> Triple(1920, 70, 60)
                else -> Triple(1280, 55, 30)
            }
            val req = msg("screen").put("on", true).put("w", w).put("q", q).put("fps", fps)
            screenReq = req
            send(req)
        } else {
            screenReq = null
            send(msg("screen").put("on", false))
            frame.value = null
        }
    }

    // ------------------------------------------------------------ pairing / wake

    suspend fun pair(home: String, code: String): String? = withContext(Dispatchers.IO) {
        val body = JSONObject().put("code", code.filter { it.isDigit() })
            .put("name", "${Build.MANUFACTURER} ${Build.MODEL}".trim())
        val url = httpBase(home) + "/pair"
        try {
            http.newCall(Request.Builder().url(url)
                .post(body.toString().toRequestBody("application/json".toMediaType())).build())
                .execute().use { r ->
                    val j = JSONObject(r.body?.string() ?: "{}")
                    if (!r.isSuccessful) return@withContext j.optString("error", "Pairing failed (${r.code})")
                    Prefs.setPairing(j.getString("token"), j.optString("name"), j.optString("mac"))
                    Prefs.updateAway(j.optString("away"))
                    null
                }
        } catch (e: Exception) {
            "Couldn't reach $url. Is the phone on the same Wi-Fi and the address right? (${e.message})"
        }
    }

    suspend fun wake(): String = withContext(Dispatchers.IO) {
        val mac = Prefs.mac
        if (mac.isBlank()) return@withContext "Connect to the PC once so Helm learns its network address"
        val bytes = mac.split(":", "-").map { it.toInt(16).toByte() }
        if (bytes.size != 6) return@withContext "Bad MAC address $mac"
        val packet = ByteArray(6) { 0xFF.toByte() } + List(16) { bytes }.flatten()
        try {
            DatagramSocket().use { s ->
                s.broadcast = true
                for (port in listOf(9, 7)) {
                    s.send(DatagramPacket(packet, packet.size, InetAddress.getByName("255.255.255.255"), port))
                }
            }
            "Wake signal sent. Works on your home Wi-Fi if Wake-on-LAN is enabled."
        } catch (e: Exception) {
            "Couldn't send wake signal: ${e.message}"
        }
    }

    // ------------------------------------------------------------ helpers

    fun httpBase(addr: String): String {
        var a = addr.trim().trimEnd('/')
        if (!a.startsWith("http://") && !a.startsWith("https://")) {
            val host = a.substringBefore('/').substringBefore(':')
            val local = host.matches(Regex("""\d+\.\d+\.\d+\.\d+""")) || host.endsWith(".local") || !host.contains('.')
            a = (if (local) "http://" else "https://") + a
        }
        return a.removeSuffix("/ws")
    }

    fun wsUrl(addr: String) = httpBase(addr) + "/ws"

    fun hmac(key: String, data: String): String {
        val mac = Mac.getInstance("HmacSHA256")
        mac.init(SecretKeySpec(key.toByteArray(), "HmacSHA256"))
        return mac.doFinal(data.toByteArray()).joinToString("") { "%02x".format(it) }
    }

    fun decodeImage(b64: String?): ImageBitmap? {
        if (b64.isNullOrEmpty() || b64 == "null") return null
        return runCatching {
            val bytes = Base64.decode(b64, Base64.DEFAULT)
            BitmapFactory.decodeByteArray(bytes, 0, bytes.size)?.asImageBitmap()
        }.getOrNull()
    }

    suspend fun fetchImage(url: String): ImageBitmap? = withContext(Dispatchers.IO) {
        runCatching {
            http.newCall(Request.Builder().url(url).build()).execute().use { r ->
                val bytes = r.body?.bytes() ?: return@use null
                BitmapFactory.decodeByteArray(bytes, 0, bytes.size)?.asImageBitmap()
            }
        }.getOrNull()
    }
}

fun JSONArray?.objects(): List<JSONObject> {
    if (this == null) return emptyList()
    return (0 until length()).mapNotNull { optJSONObject(it) }
}

/** Plain sockets with TCP_NODELAY on (TLS wraps these, so HTTPS gets it too). */
private object NoDelaySocketFactory : SocketFactory() {
    private val base: SocketFactory = getDefault()
    private fun Socket.noDelay(): Socket = apply { tcpNoDelay = true }
    override fun createSocket(): Socket = base.createSocket().noDelay()
    override fun createSocket(host: String?, port: Int): Socket = base.createSocket(host, port).noDelay()
    override fun createSocket(host: String?, port: Int, localHost: InetAddress?, localPort: Int): Socket =
        base.createSocket(host, port, localHost, localPort).noDelay()
    override fun createSocket(host: InetAddress?, port: Int): Socket = base.createSocket(host, port).noDelay()
    override fun createSocket(address: InetAddress?, port: Int, localAddress: InetAddress?, localPort: Int): Socket =
        base.createSocket(address, port, localAddress, localPort).noDelay()
}

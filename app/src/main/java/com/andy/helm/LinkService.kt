package com.andy.helm

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.net.ConnectivityManager
import android.net.Network
import android.os.Build
import android.os.PowerManager
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import okio.ByteString
import okio.ByteString.Companion.toByteString
import org.json.JSONObject
import java.net.InetSocketAddress
import java.net.Socket
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.TimeUnit
import kotlin.concurrent.thread

/**
 * Lets the PC open this phone when it isn't at home. Wireless debugging only works on Wi-Fi, so instead this keeps
 * one quiet connection to the PC (through the away address) and, when the PC asks, carries its adb connection
 * to this phone's own adbd. adbd still checks the PC's key itself; this only moves bytes.
 */
class LinkService : Service() {
    companion object {
        private const val ADB_PORT = 5555
        private const val CHANNEL = "link"

        /** The PC gives the battery exemption when you allow this there, so that doubles as the go-ahead. */
        fun wanted(ctx: Context) = Mirror.permitted(ctx) && Prefs.mirror && Prefs.mirrorAway && Prefs.paired &&
            Prefs.away.isNotBlank() && allowed(ctx)

        fun allowed(ctx: Context) =
            ctx.getSystemService(PowerManager::class.java).isIgnoringBatteryOptimizations(ctx.packageName)

        fun sync(ctx: Context) {
            val i = Intent(ctx, LinkService::class.java)
            if (wanted(ctx)) runCatching { ctx.startForegroundService(i) } else ctx.stopService(i)
        }
    }

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val kick = Channel<Unit>(Channel.CONFLATED)
    private val relays: MutableSet<Socket> = ConcurrentHashMap.newKeySet()
    @Volatile private var link: WebSocket? = null
    private val http = OkHttpClient.Builder()
        .connectTimeout(15, TimeUnit.SECONDS)
        .readTimeout(0, TimeUnit.SECONDS)
        .pingInterval(4, TimeUnit.MINUTES) // often enough to keep the connection, rare enough for the battery
        .build()

    private val netCallback = object : ConnectivityManager.NetworkCallback() {
        private var last: Network? = null
        override fun onAvailable(network: Network) {
            // The old connection is dead after a switch between Wi-Fi and mobile data, but nobody says so
            if (last != null && last != network) link?.cancel()
            last = network
            kick.trySend(Unit)
        }
    }

    override fun onBind(intent: Intent?) = null

    override fun onCreate() {
        super.onCreate()
        Prefs.init(applicationContext)
        getSystemService(NotificationManager::class.java).createNotificationChannel(
            NotificationChannel(CHANNEL, "Ready for your PC", NotificationManager.IMPORTANCE_MIN))
        val open = PendingIntent.getActivity(this, 0, Intent(this, MainActivity::class.java), PendingIntent.FLAG_IMMUTABLE)
        val note = Notification.Builder(this, CHANNEL).setSmallIcon(R.drawable.w_screen)
            .setContentTitle("Your PC can open this phone").setContentIntent(open).setOngoing(true).build()
        if (Build.VERSION.SDK_INT >= 34) startForeground(1, note, ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE)
        else startForeground(1, note)
        getSystemService(ConnectivityManager::class.java).registerDefaultNetworkCallback(netCallback)
        scope.launch { stayConnected() }
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (!wanted(this)) stopSelf()
        return START_STICKY
    }

    override fun onDestroy() {
        runCatching { getSystemService(ConnectivityManager::class.java).unregisterNetworkCallback(netCallback) }
        link?.cancel()
        relays.forEach { runCatching { it.close() } }
        scope.cancel()
        super.onDestroy()
    }

    private suspend fun stayConnected() {
        var wait = 5_000L
        while (scope.isActive) {
            val began = System.currentTimeMillis()
            val closed = CompletableDeferred<Unit>()
            val socket = open("link", null, closed, onText = { m ->
                if (m.optString("t") == "relay") relay(m.optString("id"))
            })
            if (socket != null) {
                link = socket
                closed.await()
                link = null
            }
            wait = if (System.currentTimeMillis() - began > 60_000) 5_000L else (wait * 2).coerceAtMost(300_000L)
            withTimeoutOrNull(wait) { kick.receive() }
        }
    }

    /** One authenticated connection to the PC. [onText] also gets the "ok" that says it's through. */
    private fun open(role: String, id: String?, closed: CompletableDeferred<Unit>, onText: WebSocket.(JSONObject) -> Unit,
                     onBytes: (ByteString) -> Unit = {}): WebSocket? {
        val listener = object : WebSocketListener() {
            override fun onMessage(webSocket: WebSocket, text: String) {
                val m = runCatching { JSONObject(text) }.getOrNull() ?: return
                if (m.optString("t") == "hello") {
                    webSocket.send(JSONObject().put("t", "auth").put("role", role).put("id", id ?: "")
                        .put("mac", Helm.hmac(Prefs.token, m.optString("nonce"))).toString())
                } else webSocket.onText(m)
            }

            override fun onMessage(webSocket: WebSocket, bytes: ByteString) = onBytes(bytes)
            override fun onClosing(webSocket: WebSocket, code: Int, reason: String) {
                webSocket.close(1000, null); closed.complete(Unit)
            }
            override fun onClosed(webSocket: WebSocket, code: Int, reason: String) { closed.complete(Unit) }
            override fun onFailure(webSocket: WebSocket, t: Throwable, response: Response?) { closed.complete(Unit) }
        }
        return runCatching {
            http.newWebSocket(Request.Builder().url(Helm.wsUrl(Prefs.away) + "?raw=1").build(), listener)
        }.getOrNull()
    }

    private fun relay(id: String) {
        scope.launch {
            val awake = getSystemService(PowerManager::class.java)
                .newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "helm:relay")
            val adb = Socket()
            relays += adb
            var ws: WebSocket? = null
            try {
                @Suppress("WakelockTimeout") // released below, when the PC lets go
                awake.acquire()
                adb.tcpNoDelay = true
                adb.connect(InetSocketAddress("127.0.0.1", ADB_PORT), 3000)
                val out = adb.getOutputStream()
                val closed = CompletableDeferred<Unit>()
                ws = open("relay", id, closed, onText = { m ->
                    if (m.optString("t") == "ok") thread { pump(adb, this) } else cancel()
                }, onBytes = { b ->
                    runCatching { out.write(b.toByteArray()) }.onFailure { closed.complete(Unit) }
                })
                if (ws != null) closed.await()
            } catch (_: java.io.IOException) {
                // adbd isn't listening (the phone restarted): the PC sees the request time out
            } finally {
                ws?.cancel()
                relays -= adb
                runCatching { adb.close() }
                if (awake.isHeld) awake.release()
            }
        }
    }

    private fun pump(adb: Socket, ws: WebSocket) {
        val buf = ByteArray(64 * 1024)
        runCatching {
            val from = adb.getInputStream()
            while (true) {
                val n = from.read(buf)
                if (n < 0) break
                // Hold back when mobile data can't keep up, so the picture stays live instead of queueing up
                while (ws.queueSize() > 128 * 1024) Thread.sleep(4)
                if (!ws.send(buf.toByteString(0, n))) break
            }
        }
        ws.close(1000, null)
    }
}

class BootReceiver : BroadcastReceiver() {
    override fun onReceive(ctx: Context, intent: Intent) {
        if (intent.action != Intent.ACTION_BOOT_COMPLETED && intent.action != Intent.ACTION_MY_PACKAGE_REPLACED) return
        Prefs.init(ctx.applicationContext)
        Mirror.sync(ctx.applicationContext)
    }
}

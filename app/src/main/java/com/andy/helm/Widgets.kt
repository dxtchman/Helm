package com.andy.helm

import android.app.PendingIntent
import android.appwidget.AppWidgetManager
import android.appwidget.AppWidgetProvider
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import android.os.Handler
import android.os.Looper
import android.util.Base64
import android.widget.RemoteViews
import android.widget.Toast
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import org.json.JSONObject
import java.io.File
import java.text.DateFormat
import java.util.Date
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.TimeUnit
import javax.crypto.Mac
import javax.crypto.spec.SecretKeySpec

/**
 * A short-lived connection for widgets: connect, log in, send a few messages,
 * collect the replies we care about, hang up. Separate from the app's own
 * connection so widgets work while the app is closed.
 */
object PcLink {
    class Reply(val ok: Boolean, val error: String = "", val msgs: Map<String, JSONObject> = emptyMap())

    private val http = OkHttpClient.Builder()
        .connectTimeout(3, TimeUnit.SECONDS)
        .readTimeout(0, TimeUnit.SECONDS)
        .build()

    suspend fun exchange(
        ctx: Context,
        send: List<JSONObject>,
        want: Set<String> = emptySet(),
        settleMs: Long = 0,
        waitMs: Long = 2000,
    ): Reply {
        Prefs.init(ctx.applicationContext)
        if (!Prefs.paired) return Reply(false, "Open Helm and pair with your PC")
        val onWifi = isOnWifi(ctx)
        val urls = buildList {
            if (onWifi && Prefs.home.isNotBlank()) add(Prefs.home to 2500L)
            if (Prefs.away.isNotBlank()) add(Prefs.away to 6000L)
            if (!onWifi && Prefs.away.isBlank() && Prefs.home.isNotBlank()) add(Prefs.home to 2500L)
        }
        if (urls.isEmpty()) return Reply(false, "Add an away address in Helm to use this off Wi-Fi")
        var last = Reply(false, "Can't reach your PC")
        for ((url, timeout) in urls) {
            last = attempt(url, timeout, send, want, settleMs, waitMs)
            if (last.ok || last.error.contains("paired")) return last
        }
        return last
    }

    private suspend fun attempt(
        base: String, timeoutMs: Long, send: List<JSONObject>,
        want: Set<String>, settleMs: Long, waitMs: Long,
    ): Reply {
        val authed = CompletableDeferred<String?>()  // null = ok, else error
        val got = ConcurrentHashMap<String, JSONObject>()
        val allIn = CompletableDeferred<Unit>()
        val listener = object : WebSocketListener() {
            override fun onMessage(webSocket: WebSocket, text: String) {
                val m = runCatching { JSONObject(text) }.getOrNull() ?: return
                when (val t = m.optString("t")) {
                    "hello" -> webSocket.send(JSONObject().put("t", "auth")
                        .put("mac", hmac(Prefs.token, m.optString("nonce"))).toString())
                    "ok" -> {
                        Prefs.updateFromPc(m.optString("name"), m.optString("mac"))
                        authed.complete(null)
                    }
                    "denied" -> authed.complete(m.optString("msg", "This phone isn't paired"))
                    else -> {
                        got[t] = m
                        if (t == "error" || (want.isNotEmpty() && got.keys.containsAll(want))) allIn.complete(Unit)
                    }
                }
            }

            override fun onFailure(webSocket: WebSocket, t: Throwable, response: Response?) {
                authed.complete("Can't reach your PC"); allIn.complete(Unit)
            }

            override fun onClosed(webSocket: WebSocket, code: Int, reason: String) {
                authed.complete("Can't reach your PC"); allIn.complete(Unit)
            }
        }
        val ws = try {
            http.newWebSocket(Request.Builder().url(Helm.httpBase(base) + "/ws").build(), listener)
        } catch (e: IllegalArgumentException) {
            return Reply(false, "Bad address $base")
        }
        try {
            val err = withTimeoutOrNull(timeoutMs) { authed.await() } ?: "Can't reach your PC"
            if (err != null) return Reply(false, err)
            for ((i, m) in send.withIndex()) {
                ws.send(m.toString())
                if (i < send.size - 1 && settleMs > 0) delay(settleMs)
            }
            if (want.isNotEmpty()) withTimeoutOrNull(waitMs) { allIn.await() }
            else delay(150)  // let the last message leave before closing
            return Reply(true, msgs = HashMap(got))
        } finally {
            ws.close(1000, null)
        }
    }

    private fun isOnWifi(ctx: Context): Boolean {
        val cm = ctx.getSystemService(ConnectivityManager::class.java) ?: return true
        val caps = cm.getNetworkCapabilities(cm.activeNetwork) ?: return false
        return caps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) ||
            caps.hasTransport(NetworkCapabilities.TRANSPORT_ETHERNET)
    }

    private fun hmac(key: String, data: String): String {
        val mac = Mac.getInstance("HmacSHA256")
        mac.init(SecretKeySpec(key.toByteArray(), "HmacSHA256"))
        return mac.doFinal(data.toByteArray()).joinToString("") { "%02x".format(it) }
    }

    fun msg(t: String) = JSONObject().put("t", t)

    fun fetchBitmap(url: String): Bitmap? = runCatching {
        http.newCall(Request.Builder().url(url).build()).execute().use { r ->
            val bytes = r.body?.bytes() ?: return@use null
            BitmapFactory.decodeByteArray(bytes, 0, bytes.size)
        }
    }.getOrNull()
}

/** Shared plumbing for the three widgets. */
abstract class HelmWidget : AppWidgetProvider() {
    protected val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    abstract fun render(ctx: Context, busy: Boolean = false): RemoteViews

    /** Fetch fresh state from the PC and store it; return an error to show, or null. */
    abstract suspend fun fetch(ctx: Context): String?

    override fun onUpdate(ctx: Context, mgr: AppWidgetManager, ids: IntArray) {
        mgr.updateAppWidget(ids, render(ctx))
        refresh(ctx)
    }

    protected fun refresh(ctx: Context, before: (suspend () -> String?)? = null) {
        val pending = goAsync()
        push(ctx, render(ctx, busy = true))
        scope.launch {
            try {
                val err = if (before != null) before() else fetch(ctx)
                if (err != null) store(ctx).edit().putString("error", err).apply()
                else store(ctx).edit().remove("error").apply()
                push(ctx, render(ctx))
            } finally {
                pending.finish()
            }
        }
    }

    protected fun push(ctx: Context, views: RemoteViews) {
        val mgr = AppWidgetManager.getInstance(ctx)
        val ids = mgr.getAppWidgetIds(ComponentName(ctx, javaClass))
        if (ids.isNotEmpty()) mgr.updateAppWidget(ids, views)
    }

    protected fun store(ctx: Context) =
        ctx.getSharedPreferences("widget_" + javaClass.simpleName, Context.MODE_PRIVATE)

    protected fun action(ctx: Context, a: String, code: Int): PendingIntent =
        PendingIntent.getBroadcast(
            ctx, code,
            Intent(ctx, javaClass).setAction(ACTION).putExtra("a", a),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
        )

    protected fun openApp(ctx: Context, tab: Int, code: Int): PendingIntent =
        PendingIntent.getActivity(
            ctx, code,
            Intent(ctx, MainActivity::class.java)
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP)
                .putExtra(MainActivity.EXTRA_TAB, tab),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
        )

    protected fun toast(ctx: Context, text: String) {
        Handler(Looper.getMainLooper()).post {
            Toast.makeText(ctx.applicationContext, text, Toast.LENGTH_SHORT).show()
        }
    }

    companion object {
        const val ACTION = "com.andy.helm.WIDGET_ACTION"

        fun refreshAll(ctx: Context) {
            for (cls in listOf(MediaWidget::class.java, StatusWidget::class.java)) {
                val mgr = AppWidgetManager.getInstance(ctx)
                val ids = mgr.getAppWidgetIds(ComponentName(ctx, cls))
                if (ids.isEmpty()) continue
                ctx.sendBroadcast(Intent(ctx, cls).setAction(AppWidgetManager.ACTION_APPWIDGET_UPDATE)
                    .putExtra(AppWidgetManager.EXTRA_APPWIDGET_IDS, ids))
            }
        }
    }
}

// ------------------------------------------------------------------ media

class MediaWidget : HelmWidget() {
    override fun onReceive(ctx: Context, intent: Intent) {
        if (intent.action != ACTION) return super.onReceive(ctx, intent)
        val a = intent.getStringExtra("a") ?: return
        if (a == "refresh") return refresh(ctx)
        val cmd = when (a) {
            "vol_up" -> PcLink.msg("vol").put("a", "up")
            "vol_down" -> PcLink.msg("vol").put("a", "down")
            else -> PcLink.msg("media").put("a", a)
        }
        refresh(ctx) {
            // send the action, give the player a moment, then read the new state
            val r = PcLink.exchange(ctx, listOf(cmd, PcLink.msg("sub").put("media", true), PcLink.msg("vol")),
                want = setOf("media", "vol"), settleMs = 350, waitMs = 2500)
            if (r.ok) save(ctx, r.msgs) else r.error
        }
    }

    override suspend fun fetch(ctx: Context): String? {
        val r = PcLink.exchange(ctx, listOf(PcLink.msg("sub").put("media", true), PcLink.msg("vol")),
            want = setOf("media", "vol"), waitMs = 2500)
        return if (r.ok) save(ctx, r.msgs) else r.error
    }

    private suspend fun save(ctx: Context, msgs: Map<String, JSONObject>): String? {
        msgs["error"]?.let { return it.optString("msg") }
        val e = store(ctx).edit()
        msgs["media"]?.let { m ->
            e.putString("player", m.optString("player").takeIf { !m.isNull("player") } ?: "")
                .putString("status", m.optString("status"))
                .putString("title", m.optString("title"))
                .putString("artist", m.optString("artist"))
            saveArt(ctx, m.optString("art").takeIf { !m.isNull("art") } ?: "")
        }
        msgs["vol"]?.let { v ->
            e.putInt("vol", (v.optDouble("level", 0.0) * 100).toInt()).putBoolean("muted", v.optBoolean("muted"))
        }
        e.putLong("at", System.currentTimeMillis()).apply()
        return null
    }

    private suspend fun saveArt(ctx: Context, art: String) {
        val sp = store(ctx)
        if (art == sp.getString("artKey", null)) return
        val file = File(ctx.cacheDir, "widget_art.png")
        val bmp: Bitmap? = runCatching {
            when {
                art.isBlank() -> null
                art.startsWith("http") -> PcLink.fetchBitmap(art)
                else -> Base64.decode(art, Base64.DEFAULT).let { BitmapFactory.decodeByteArray(it, 0, it.size) }
            }
        }.getOrNull()
        if (bmp != null) {
            val scaled = Bitmap.createScaledBitmap(bmp, 192, (192 * bmp.height / bmp.width.coerceAtLeast(1)).coerceAtLeast(1), true)
            file.outputStream().use { scaled.compress(Bitmap.CompressFormat.PNG, 100, it) }
        } else file.delete()
        sp.edit().putString("artKey", art).apply()
    }

    override fun render(ctx: Context, busy: Boolean): RemoteViews {
        val sp = store(ctx)
        val v = RemoteViews(ctx.packageName, R.layout.widget_media)
        val player = sp.getString("player", "") ?: ""
        val err = sp.getString("error", null)
        val playing = sp.getString("status", "") == "Playing"
        when {
            player.isBlank() && err == null -> {
                v.setTextViewText(R.id.title, if (sp.contains("at")) "Nothing playing" else "PC media")
                v.setTextViewText(R.id.artist, "Tap to refresh")
            }
            else -> {
                v.setTextViewText(R.id.title, sp.getString("title", "")?.ifBlank { player } ?: player)
                v.setTextViewText(R.id.artist, sp.getString("artist", "") ?: "")
            }
        }
        val vol = sp.getInt("vol", -1)
        val sub = when {
            busy -> "Updating…"
            err != null -> err
            else -> listOfNotNull(
                player.ifBlank { null },
                if (vol < 0) null else if (sp.getBoolean("muted", false)) "muted" else "vol $vol%",
            ).joinToString(" · ")
        }
        v.setTextViewText(R.id.sub, sub)
        v.setTextColor(R.id.sub, if (err != null && !busy) 0xFFF87171.toInt() else 0xFF8B7CFF.toInt())
        v.setImageViewResource(R.id.play, if (playing) R.drawable.w_pause else R.drawable.w_play)
        val art = File(ctx.cacheDir, "widget_art.png")
        val bmp = if (art.exists() && player.isNotBlank()) BitmapFactory.decodeFile(art.path) else null
        if (bmp != null) v.setImageViewBitmap(R.id.art, bmp) else v.setImageViewResource(R.id.art, R.drawable.w_note)

        v.setOnClickPendingIntent(R.id.prev, action(ctx, "prev", 11))
        v.setOnClickPendingIntent(R.id.play, action(ctx, "play_pause", 12))
        v.setOnClickPendingIntent(R.id.next, action(ctx, "next", 13))
        v.setOnClickPendingIntent(R.id.vol_down, action(ctx, "vol_down", 14))
        v.setOnClickPendingIntent(R.id.vol_up, action(ctx, "vol_up", 15))
        v.setOnClickPendingIntent(R.id.info, action(ctx, "refresh", 16))
        v.setOnClickPendingIntent(R.id.art, openApp(ctx, MainActivity.TAB_MEDIA, 17))
        return v
    }
}

// ------------------------------------------------------------------ quick actions

class ActionsWidget : HelmWidget() {
    override fun onUpdate(ctx: Context, mgr: AppWidgetManager, ids: IntArray) {
        mgr.updateAppWidget(ids, render(ctx))  // nothing to fetch
    }

    override suspend fun fetch(ctx: Context): String? = null

    override fun onReceive(ctx: Context, intent: Intent) {
        if (intent.action != ACTION) return super.onReceive(ctx, intent)
        val a = intent.getStringExtra("a") ?: return
        val pending = goAsync()
        scope.launch {
            try {
                if (a == "wake") {
                    Prefs.init(ctx.applicationContext)
                    toast(ctx, Helm.wake())
                    return@launch
                }
                val (cmd, done) = when (a) {
                    "lock" -> PcLink.msg("power").put("a", "lock") to "PC locked"
                    "mute" -> PcLink.msg("vol").put("a", "mute") to null
                    else -> PcLink.msg("media").put("a", "play_pause") to "Play/pause sent"
                }
                // the agent handles messages in order, so the pong means the command ran
                val r = PcLink.exchange(ctx, listOf(cmd, PcLink.msg("ping")), want = setOf("pong"))
                val text = when {
                    !r.ok -> r.error
                    r.msgs["error"] != null -> r.msgs["error"]!!.optString("msg")
                    a == "mute" -> if (r.msgs["vol"]?.optBoolean("muted") == true) "PC muted" else "PC unmuted"
                    else -> done!!
                }
                toast(ctx, text)
                if (a != "lock") refreshAll(ctx)
            } finally {
                pending.finish()
            }
        }
    }

    override fun render(ctx: Context, busy: Boolean): RemoteViews {
        val v = RemoteViews(ctx.packageName, R.layout.widget_actions)
        v.setOnClickPendingIntent(R.id.a_wake, action(ctx, "wake", 21))
        v.setOnClickPendingIntent(R.id.a_lock, action(ctx, "lock", 22))
        v.setOnClickPendingIntent(R.id.a_play, action(ctx, "play", 23))
        v.setOnClickPendingIntent(R.id.a_mute, action(ctx, "mute", 24))
        v.setOnClickPendingIntent(R.id.a_screen, openApp(ctx, MainActivity.TAB_SCREEN, 25))
        return v
    }
}

// ------------------------------------------------------------------ status

class StatusWidget : HelmWidget() {
    override fun onReceive(ctx: Context, intent: Intent) {
        if (intent.action == ACTION) refresh(ctx) else super.onReceive(ctx, intent)
    }

    override suspend fun fetch(ctx: Context): String? {
        val r = PcLink.exchange(ctx, listOf(PcLink.msg("sub").put("stats", true)), want = setOf("stats"))
        val e = store(ctx).edit().putLong("at", System.currentTimeMillis())
        if (!r.ok) {
            e.putBoolean("online", false).apply()
            return r.error
        }
        val s = r.msgs["stats"]
        e.putBoolean("online", true).putString("stats", s?.toString()).apply()
        return null
    }

    override fun render(ctx: Context, busy: Boolean): RemoteViews {
        Prefs.init(ctx.applicationContext)
        val sp = store(ctx)
        val v = RemoteViews(ctx.packageName, R.layout.widget_status)
        val online = sp.getBoolean("online", false)
        val known = sp.contains("at")
        val s = sp.getString("stats", null)?.let { runCatching { JSONObject(it) }.getOrNull() }
        v.setTextViewText(R.id.name, Prefs.pcName.ifBlank { "Your PC" })
        v.setTextViewText(R.id.state, when {
            busy -> "Checking…"
            !known -> ""
            online -> "Online"
            else -> "Offline"
        })
        v.setInt(R.id.dot, "setColorFilter", when {
            !known -> 0xFF9A9BA8.toInt()
            online -> 0xFF4ADE80.toInt()
            else -> 0xFFF87171.toInt()
        })
        fun pct(x: Double) = "${x.toInt()}%"
        fun gb(b: Long) = "%.1f".format(b / 1e9)
        val show = online && s != null
        v.setTextViewText(R.id.cpu, if (show && s!!.has("cpu")) pct(s.getDouble("cpu")) else "–")
        v.setTextViewText(R.id.ram, if (show && s!!.has("mem_total"))
            pct(100.0 * s.getLong("mem_used") / s.getLong("mem_total")) else "–")
        v.setTextViewText(R.id.gpu, if (show && s!!.has("gpu")) pct(s.getDouble("gpu")) else "–")
        v.setTextViewText(R.id.temp, if (show && s!!.has("gpu_temp")) "${s.getDouble("gpu_temp").toInt()}°" else "–")
        val err = sp.getString("error", null)
        val foot = when {
            busy -> ""
            show -> buildList {
                if (s!!.has("mem_total")) add("RAM ${gb(s.getLong("mem_used"))}/${gb(s.getLong("mem_total"))} GB")
                if (s.has("cpu_temp")) add("CPU ${s.getDouble("cpu_temp").toInt()}°")
                if (s.has("uptime")) add("up ${uptime(s.getDouble("uptime"))}")
                add(DateFormat.getTimeInstance(DateFormat.SHORT).format(Date(sp.getLong("at", 0))))
            }.joinToString(" · ")
            err != null -> err
            else -> "Tap to check"
        }
        v.setTextViewText(R.id.foot, foot)
        v.setOnClickPendingIntent(R.id.refresh, action(ctx, "refresh", 31))
        v.setOnClickPendingIntent(R.id.root, openApp(ctx, MainActivity.TAB_SYSTEM, 32))
        return v
    }

    private fun uptime(sec: Double): String {
        val m = (sec / 60).toLong()
        return when {
            m < 60 -> "${m}m"
            m < 60 * 24 -> "${m / 60}h ${m % 60}m"
            else -> "${m / 1440}d ${(m % 1440) / 60}h"
        }
    }
}

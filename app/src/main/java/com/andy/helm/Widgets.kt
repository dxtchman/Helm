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
import android.view.View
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
import org.json.JSONArray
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

    private const val OK = "\u0000ok"

    val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    private val http = OkHttpClient.Builder()
        .connectTimeout(3, TimeUnit.SECONDS)
        .readTimeout(0, TimeUnit.SECONDS)
        .build()

    suspend fun exchange(
        ctx: Context,
        send: List<JSONObject>,
        want: Set<String> = emptySet(),
        settleMs: Long = 0,
        waitMs: Long = 2500,
    ): Reply {
        Prefs.init(ctx.applicationContext)
        if (!Prefs.paired) return Reply(false, "Open Helm and pair with your PC")
        val cellularOnly = isCellularOnly(ctx)
        val urls = buildList {
            if (Prefs.home.isNotBlank() && !cellularOnly) add("home" to Prefs.home)
            if (Prefs.away.isNotBlank()) add("away" to Prefs.away)
        }
        if (urls.isEmpty()) {
            return Reply(false, if (cellularOnly) "Set an away address in Helm to use this off Wi-Fi"
                                else "Add your PC's address in Helm")
        }
        val errors = mutableListOf<String>()
        for ((label, url) in urls) {
            val r = attempt(url, if (label == "home") 2500 else 7000, send, want, settleMs, waitMs)
            if (r.ok || r.error.contains("paired")) return r
            errors += "$label: ${r.error}"
        }
        return Reply(false, "Can't reach your PC (" + errors.joinToString("; ") + ")")
    }

    private suspend fun attempt(
        base: String, timeoutMs: Long, send: List<JSONObject>,
        want: Set<String>, settleMs: Long, waitMs: Long,
    ): Reply {
        val authed = CompletableDeferred<String>()  // OK, or the reason it failed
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
                        m.optJSONArray("commands")?.let { Prefs.saveCommands(it.toString()) }
                        authed.complete(OK)
                    }
                    "denied" -> authed.complete(m.optString("msg", "This phone isn't paired"))
                    else -> {
                        got[t] = m
                        if (t == "error" || (want.isNotEmpty() && got.keys.containsAll(want))) allIn.complete(Unit)
                    }
                }
            }

            override fun onFailure(webSocket: WebSocket, t: Throwable, response: Response?) {
                authed.complete(t.message?.take(60) ?: t.javaClass.simpleName); allIn.complete(Unit)
            }

            override fun onClosed(webSocket: WebSocket, code: Int, reason: String) {
                authed.complete("closed"); allIn.complete(Unit)
            }
        }
        val ws = try {
            http.newWebSocket(Request.Builder().url(Helm.httpBase(base) + "/ws").build(), listener)
        } catch (e: IllegalArgumentException) {
            return Reply(false, "bad address")
        }
        try {
            val res = withTimeoutOrNull(timeoutMs) { authed.await() } ?: "timed out"
            if (res != OK) return Reply(false, res)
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

    /** Ack-style send: the agent handles messages in order, so a pong means the command ran. */
    suspend fun command(ctx: Context, cmd: JSONObject, alsoWant: String? = null): Reply =
        exchange(ctx, listOf(cmd, msg("ping")), want = setOfNotNull("pong", alsoWant), waitMs = 4000)

    private fun isCellularOnly(ctx: Context): Boolean {
        val cm = ctx.getSystemService(ConnectivityManager::class.java) ?: return false
        val caps = cm.getNetworkCapabilities(cm.activeNetwork) ?: return false
        return caps.hasTransport(NetworkCapabilities.TRANSPORT_CELLULAR) &&
            !caps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) &&
            !caps.hasTransport(NetworkCapabilities.TRANSPORT_ETHERNET)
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

    fun toast(ctx: Context, text: String) {
        Handler(Looper.getMainLooper()).post {
            Toast.makeText(ctx.applicationContext, text, Toast.LENGTH_SHORT).show()
        }
    }

    fun errorOf(r: Reply): String? = when {
        !r.ok -> r.error
        r.msgs["error"] != null -> r.msgs["error"]!!.optString("msg")
        else -> null
    }
}

/** Shared plumbing for the widgets. */
abstract class HelmWidget : AppWidgetProvider() {
    abstract fun render(ctx: Context, busy: Boolean = false): RemoteViews

    /** Fetch fresh state from the PC and store it; return an error to show, or null. */
    open suspend fun fetch(ctx: Context): String? = null

    open val fetchOnUpdate = true

    override fun onUpdate(ctx: Context, mgr: AppWidgetManager, ids: IntArray) {
        Prefs.init(ctx.applicationContext)
        mgr.updateAppWidget(ids, render(ctx))
        if (fetchOnUpdate) refresh(ctx)
    }

    override fun onReceive(ctx: Context, intent: Intent) {
        if (intent.action == ACTION) {
            Prefs.init(ctx.applicationContext)
            onAction(ctx, intent.getStringExtra("a") ?: return, intent)
        } else super.onReceive(ctx, intent)
    }

    open fun onAction(ctx: Context, a: String, intent: Intent) {
        if (a == "refresh") refresh(ctx)
    }

    protected fun refresh(ctx: Context, before: (suspend () -> String?)? = null) {
        val pending = goAsync()
        push(ctx, render(ctx, busy = true))
        PcLink.scope.launch {
            try {
                val err = if (before != null) before() else fetch(ctx)
                if (err != null) store(ctx).edit().putString("error", err).apply()
                else store(ctx).edit().remove("error").apply()
            } catch (e: Exception) {
                store(ctx).edit().putString("error", e.message ?: e.javaClass.simpleName).apply()
            } finally {
                push(ctx, render(ctx))
                pending.finish()
            }
        }
    }

    /** Run something in the background without the busy/refresh cycle. */
    protected fun background(block: suspend () -> Unit) {
        val pending = goAsync()
        PcLink.scope.launch {
            try { block() } finally { pending.finish() }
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

    protected fun dialog(ctx: Context, code: Int, build: Intent.() -> Unit): PendingIntent =
        PendingIntent.getActivity(
            ctx, code,
            Intent(ctx, WidgetDialog::class.java)
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_MULTIPLE_TASK or
                    Intent.FLAG_ACTIVITY_EXCLUDE_FROM_RECENTS)
                .apply(build),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
        )

    protected fun time(at: Long): String = DateFormat.getTimeInstance(DateFormat.SHORT).format(Date(at))

    companion object {
        const val ACTION = "com.andy.helm.WIDGET_ACTION"

        private val LIVE = listOf(MediaWidget::class.java, StatusWidget::class.java,
            ScreenWidget::class.java, CommandsWidget::class.java)

        fun refreshAll(ctx: Context, only: List<Class<out HelmWidget>> = LIVE) {
            val mgr = AppWidgetManager.getInstance(ctx)
            for (cls in only) {
                val ids = mgr.getAppWidgetIds(ComponentName(ctx, cls))
                if (ids.isEmpty()) continue
                ctx.sendBroadcast(Intent(ctx, cls).setAction(AppWidgetManager.ACTION_APPWIDGET_UPDATE)
                    .putExtra(AppWidgetManager.EXTRA_APPWIDGET_IDS, ids))
            }
        }
    }
}

// ------------------------------------------------------------------ now playing

class MediaWidget : HelmWidget() {
    override fun onAction(ctx: Context, a: String, intent: Intent) {
        if (a == "refresh") return refresh(ctx)
        val cmd = when (a) {
            "vol_up" -> PcLink.msg("vol").put("a", "up")
            "vol_down" -> PcLink.msg("vol").put("a", "down")
            else -> PcLink.msg("media").put("a", a)
        }
        refresh(ctx) {
            // send the action, give the player a moment, then read the new state
            val r = PcLink.exchange(ctx, listOf(cmd, PcLink.msg("sub").put("media", true), PcLink.msg("vol")),
                want = setOf("media", "vol"), settleMs = 350)
            PcLink.errorOf(r) ?: save(ctx, r.msgs)
        }
    }

    override suspend fun fetch(ctx: Context): String? {
        val r = PcLink.exchange(ctx, listOf(PcLink.msg("sub").put("media", true), PcLink.msg("vol")),
            want = setOf("media", "vol"))
        return PcLink.errorOf(r) ?: save(ctx, r.msgs)
    }

    private fun save(ctx: Context, msgs: Map<String, JSONObject>): String? {
        val e = store(ctx).edit()
        msgs["media"]?.let { m ->
            e.putString("player", if (m.isNull("player")) "" else m.optString("player"))
                .putString("status", m.optString("status"))
                .putString("title", m.optString("title"))
                .putString("artist", m.optString("artist"))
            saveArt(ctx, if (m.isNull("art")) "" else m.optString("art"))
        }
        msgs["vol"]?.let { v ->
            e.putInt("vol", (v.optDouble("level", 0.0) * 100).toInt()).putBoolean("muted", v.optBoolean("muted"))
        }
        e.putLong("at", System.currentTimeMillis()).apply()
        return null
    }

    private fun saveArt(ctx: Context, art: String) {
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
            val h = (192 * bmp.height / bmp.width.coerceAtLeast(1)).coerceAtLeast(1)
            file.outputStream().use { Bitmap.createScaledBitmap(bmp, 192, h, true).compress(Bitmap.CompressFormat.PNG, 100, it) }
        } else file.delete()
        sp.edit().putString("artKey", art).apply()
    }

    override fun render(ctx: Context, busy: Boolean): RemoteViews {
        val sp = store(ctx)
        val v = RemoteViews(ctx.packageName, R.layout.widget_media)
        val player = sp.getString("player", "") ?: ""
        val err = sp.getString("error", null)
        val playing = sp.getString("status", "") == "Playing"
        if (player.isBlank()) {
            v.setTextViewText(R.id.title, if (sp.contains("at")) "Nothing playing" else "Your PC's music")
            v.setTextViewText(R.id.artist, err ?: "Tap to refresh")
        } else {
            v.setTextViewText(R.id.title, sp.getString("title", "")?.ifBlank { player } ?: player)
            v.setTextViewText(R.id.artist, err ?: sp.getString("artist", "") ?: "")
        }
        v.setTextColor(R.id.artist, if (err != null) 0xFFF87171.toInt() else 0xFF9A9BA8.toInt())
        val vol = sp.getInt("vol", -1)
        v.setTextViewText(R.id.sub, when {
            busy -> "updating…"
            else -> listOfNotNull(
                player.ifBlank { null },
                if (vol < 0) null else if (sp.getBoolean("muted", false)) "muted" else "$vol%",
            ).joinToString(" · ")
        })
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
    override val fetchOnUpdate = false

    override fun onAction(ctx: Context, a: String, intent: Intent) = background {
        if (a == "wake") {
            PcLink.toast(ctx, Helm.wake())
            return@background
        }
        val r = when (a) {
            "lock" -> PcLink.command(ctx, PcLink.msg("power").put("a", "lock"))
            "mute" -> PcLink.command(ctx, PcLink.msg("vol").put("a", "mute"), alsoWant = "vol")
            else -> PcLink.command(ctx, PcLink.msg("media").put("a", "play_pause"))
        }
        PcLink.toast(ctx, PcLink.errorOf(r) ?: when (a) {
            "lock" -> "PC locked"
            "mute" -> if (r.msgs["vol"]?.optBoolean("muted") == true) "PC muted" else "PC unmuted"
            else -> "Play/pause sent"
        })
        if (a != "lock") refreshAll(ctx, listOf(MediaWidget::class.java))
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

// ------------------------------------------------------------------ power

class PowerWidget : HelmWidget() {
    override val fetchOnUpdate = false

    override fun onAction(ctx: Context, a: String, intent: Intent) = background {
        if (a == "wake") {
            PcLink.toast(ctx, Helm.wake())
            return@background
        }
        val r = PcLink.command(ctx, PcLink.msg("power").put("a", "lock"))
        PcLink.toast(ctx, PcLink.errorOf(r) ?: "PC locked")
    }

    override fun render(ctx: Context, busy: Boolean): RemoteViews {
        val v = RemoteViews(ctx.packageName, R.layout.widget_power)
        v.setOnClickPendingIntent(R.id.p_wake, action(ctx, "wake", 41))
        v.setOnClickPendingIntent(R.id.p_lock, action(ctx, "lock", 42))
        // anything that ends the session asks first
        v.setOnClickPendingIntent(R.id.p_sleep, dialog(ctx, 43) { putExtra("power", "sleep") })
        v.setOnClickPendingIntent(R.id.p_restart, dialog(ctx, 44) { putExtra("power", "restart") })
        v.setOnClickPendingIntent(R.id.p_off, dialog(ctx, 45) { putExtra("power", "shutdown") })
        return v
    }
}

// ------------------------------------------------------------------ status

class StatusWidget : HelmWidget() {
    override suspend fun fetch(ctx: Context): String? {
        val r = PcLink.exchange(ctx, listOf(PcLink.msg("sub").put("stats", true)), want = setOf("stats"))
        val e = store(ctx).edit().putLong("at", System.currentTimeMillis())
        val s = r.msgs["stats"]
        if (!r.ok || s == null) {
            e.putBoolean("online", r.ok).apply()
            return if (r.ok) "The PC didn't send stats" else r.error
        }
        e.putBoolean("online", true).putString("stats", s.toString()).apply()
        return null
    }

    override fun render(ctx: Context, busy: Boolean): RemoteViews {
        val sp = store(ctx)
        val v = RemoteViews(ctx.packageName, R.layout.widget_status)
        val online = sp.getBoolean("online", false)
        val known = sp.contains("at")
        val err = sp.getString("error", null)
        val s = if (online) sp.getString("stats", null)?.let { runCatching { JSONObject(it) }.getOrNull() } else null
        v.setTextViewText(R.id.head, Prefs.pcName.ifBlank { "Your PC" })
        val (pill, bg, col) = when {
            busy -> Triple("CHECKING", R.drawable.w_pill_idle, 0xFF9A9BA8.toInt())
            !known -> Triple("TAP ↻", R.drawable.w_pill_idle, 0xFF9A9BA8.toInt())
            online -> Triple("ONLINE", R.drawable.w_pill_on, 0xFF4ADE80.toInt())
            else -> Triple("OFFLINE", R.drawable.w_pill_off, 0xFFF87171.toInt())
        }
        v.setTextViewText(R.id.pill, pill)
        v.setTextColor(R.id.pill, col)
        v.setInt(R.id.pill, "setBackgroundResource", bg)

        fun bar(barId: Int, valId: Int, pct: Double?, text: String) {
            v.setProgressBar(barId, 100, (pct ?: 0.0).toInt().coerceIn(0, 100), false)
            v.setTextViewText(valId, if (pct == null) "–" else text)
        }
        fun gb(b: Long) = if (b >= 10e9) "%.0f".format(b / 1e9) else "%.1f".format(b / 1e9)
        val cpu = if (s != null && s.has("cpu")) s.optDouble("cpu") else null
        bar(R.id.bar_cpu, R.id.val_cpu, cpu, "${cpu?.toInt()}%")
        val memT = s?.optLong("mem_total") ?: 0L
        val memU = s?.optLong("mem_used") ?: 0L
        bar(R.id.bar_ram, R.id.val_ram, if (memT > 0) 100.0 * memU / memT else null, "${gb(memU)}/${gb(memT)}G")
        val gpu = if (s != null && s.has("gpu")) s.optDouble("gpu") else null
        bar(R.id.bar_gpu, R.id.val_gpu, gpu, "${gpu?.toInt()}%")
        val vT = s?.optLong("vram_total") ?: 0L
        val vU = s?.optLong("vram_used") ?: 0L
        bar(R.id.bar_vram, R.id.val_vram, if (vT > 0) 100.0 * vU / vT else null, "${gb(vU)}/${gb(vT)}G")

        v.setTextViewText(R.id.foot, when {
            busy -> "Checking your PC…"
            s != null -> buildList {
                if (s.has("cpu_temp")) add("CPU ${s.getDouble("cpu_temp").toInt()}°")
                if (s.has("gpu_temp")) add("GPU ${s.getDouble("gpu_temp").toInt()}°")
                if (s.has("uptime")) add("up ${uptime(s.getDouble("uptime"))}")
                add(time(sp.getLong("at", 0)))
            }.joinToString("  ·  ")
            err != null -> err
            else -> "Tap ↻ to check"
        })
        v.setOnClickPendingIntent(R.id.refresh, action(ctx, "refresh", 31))
        v.setOnClickPendingIntent(R.id.pill, action(ctx, "refresh", 33))
        v.setOnClickPendingIntent(R.id.bars, openApp(ctx, MainActivity.TAB_SYSTEM, 32))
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

// ------------------------------------------------------------------ screen peek

class ScreenWidget : HelmWidget() {
    override suspend fun fetch(ctx: Context): String? {
        val r = PcLink.exchange(ctx, listOf(PcLink.msg("snap")), want = setOf("snap"), waitMs = 8000)
        PcLink.errorOf(r)?.let { return it }
        val b64 = r.msgs["snap"]?.optString("jpg") ?: return "The PC didn't send a picture (update the PC agent)"
        val bytes = Base64.decode(b64, Base64.DEFAULT)
        val bmp = BitmapFactory.decodeByteArray(bytes, 0, bytes.size) ?: return "Couldn't read the picture"
        val w = 720
        val h = (w * bmp.height / bmp.width.coerceAtLeast(1)).coerceAtLeast(1)
        File(ctx.cacheDir, "widget_screen.jpg").outputStream().use {
            Bitmap.createScaledBitmap(bmp, w, h, true).compress(Bitmap.CompressFormat.JPEG, 80, it)
        }
        store(ctx).edit().putLong("at", System.currentTimeMillis()).apply()
        return null
    }

    override fun render(ctx: Context, busy: Boolean): RemoteViews {
        val sp = store(ctx)
        val v = RemoteViews(ctx.packageName, R.layout.widget_screen)
        val file = File(ctx.cacheDir, "widget_screen.jpg")
        val bmp = if (file.exists()) BitmapFactory.decodeFile(file.path) else null
        val err = sp.getString("error", null)
        v.setTextViewText(R.id.head, Prefs.pcName.ifBlank { "Screen" })
        v.setTextViewText(R.id.`when`, when {
            busy -> "updating…"
            sp.contains("at") -> time(sp.getLong("at", 0))
            else -> ""
        })
        if (bmp != null) {
            v.setImageViewBitmap(R.id.shot, bmp)
            v.setViewVisibility(R.id.msg, if (err != null && !busy) View.VISIBLE else View.GONE)
            v.setTextViewText(R.id.msg, err ?: "")
        } else {
            v.setViewVisibility(R.id.msg, View.VISIBLE)
            v.setTextViewText(R.id.msg, when {
                busy -> "Grabbing your PC screen…"
                err != null -> err
                else -> "Tap ↻ to see your PC screen"
            })
        }
        v.setOnClickPendingIntent(R.id.refresh, action(ctx, "refresh", 51))
        v.setOnClickPendingIntent(R.id.open, openApp(ctx, MainActivity.TAB_SCREEN, 52))
        v.setOnClickPendingIntent(R.id.shot, openApp(ctx, MainActivity.TAB_SCREEN, 53))
        v.setOnClickPendingIntent(R.id.msg, action(ctx, "refresh", 54))
        return v
    }
}

// ------------------------------------------------------------------ my buttons

class CommandsWidget : HelmWidget() {
    private val slots = listOf(
        Triple(R.id.c0, R.id.c0_icon, R.id.c0_name), Triple(R.id.c1, R.id.c1_icon, R.id.c1_name),
        Triple(R.id.c2, R.id.c2_icon, R.id.c2_name), Triple(R.id.c3, R.id.c3_icon, R.id.c3_name),
        Triple(R.id.c4, R.id.c4_icon, R.id.c4_name), Triple(R.id.c5, R.id.c5_icon, R.id.c5_name),
    )

    // logging in refreshes the saved list of buttons
    override suspend fun fetch(ctx: Context): String? = PcLink.errorOf(PcLink.command(ctx, PcLink.msg("ping")))

    override fun render(ctx: Context, busy: Boolean): RemoteViews {
        val v = RemoteViews(ctx.packageName, R.layout.widget_commands)
        val cmds = runCatching { JSONArray(Prefs.commandsJson) }.getOrNull().objects()
        v.setViewVisibility(R.id.empty, if (cmds.isEmpty()) View.VISIBLE else View.GONE)
        v.setViewVisibility(R.id.grid, if (cmds.isEmpty()) View.GONE else View.VISIBLE)
        store(ctx).getString("error", null)?.let { if (cmds.isEmpty() && !busy) v.setTextViewText(R.id.empty, it) }
        v.setViewVisibility(R.id.row2, if (cmds.size > 3) View.VISIBLE else View.GONE)
        for ((i, slot) in slots.withIndex()) {
            val (box, icon, name) = slot
            val c = cmds.getOrNull(i)
            if (c == null) {
                v.setViewVisibility(box, View.INVISIBLE)
                continue
            }
            v.setViewVisibility(box, View.VISIBLE)
            v.setTextViewText(name, c.optString("name"))
            v.setImageViewResource(icon, when (c.optString("icon")) {
                "terminal" -> R.drawable.w_terminal
                "info" -> R.drawable.w_info
                "power" -> R.drawable.w_power
                "music" -> R.drawable.w_note
                "screen", "monitor" -> R.drawable.w_screen
                else -> R.drawable.w_bolt
            })
            v.setOnClickPendingIntent(box, dialog(ctx, 60 + i) {
                putExtra("run", c.optString("id")).putExtra("name", c.optString("name"))
            })
        }
        v.setOnClickPendingIntent(R.id.refresh, action(ctx, "refresh", 70))
        return v
    }
}

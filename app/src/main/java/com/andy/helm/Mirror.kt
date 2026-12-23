package com.andy.helm

import android.Manifest
import android.app.PendingIntent
import android.app.job.JobInfo
import android.app.job.JobParameters
import android.app.job.JobScheduler
import android.app.job.JobService
import android.content.BroadcastReceiver
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import android.net.NetworkRequest
import android.os.Build
import android.provider.Settings
import java.net.HttpURLConnection
import java.net.URL
import kotlin.concurrent.thread

/**
 * Lets Helm Phone on the PC open this phone without any taps here. Android switches wireless debugging off
 * whenever the phone leaves Wi-Fi or restarts, so this switches it back on, but only on Wi-Fi where the PC
 * answers at its home address. Only computers paired in Android's own settings can connect.
 *
 * Needs a permission that only a paired computer can give (Helm Phone offers it).
 */
object Mirror {
    private const val WIRELESS_DEBUGGING = "adb_wifi_enabled"
    private const val PERIODIC = 41
    private const val NOW = 42

    fun permitted(ctx: Context) =
        ctx.checkSelfPermission(Manifest.permission.WRITE_SECURE_SETTINGS) == PackageManager.PERMISSION_GRANTED

    /** Safe to call often: starts or stops the background checks to match the setting. */
    fun sync(ctx: Context) {
        val app = ctx.applicationContext
        val jobs = app.getSystemService(JobScheduler::class.java)
        val net = app.getSystemService(ConnectivityManager::class.java)
        LinkService.sync(app)
        if (!permitted(app) || !Prefs.mirror) {
            jobs.cancel(PERIODIC)
            runCatching { net.unregisterNetworkCallback(wifiIntent(app)) }
            return
        }
        if (jobs.getPendingJob(PERIODIC) == null) {
            jobs.schedule(job(app, PERIODIC).setPeriodic(15 * 60_000L).setPersisted(true).build())
        }
        // Tells us right away when the phone comes home, even with Helm closed
        val wifi = NetworkRequest.Builder().addTransportType(NetworkCapabilities.TRANSPORT_WIFI).build()
        runCatching { net.registerNetworkCallback(wifi, wifiIntent(app)) }
        checkSoon(app)
    }

    fun checkSoon(ctx: Context) {
        ctx.getSystemService(JobScheduler::class.java).schedule(job(ctx, NOW).build())
    }

    fun turnOff(ctx: Context) {
        if (permitted(ctx)) runCatching { Settings.Global.putInt(ctx.contentResolver, WIRELESS_DEBUGGING, 0) }
    }

    private fun job(ctx: Context, id: Int) = JobInfo.Builder(id, ComponentName(ctx, MirrorJob::class.java))
        .setRequiredNetworkType(JobInfo.NETWORK_TYPE_ANY)

    private fun wifiIntent(ctx: Context): PendingIntent = PendingIntent.getBroadcast(
        ctx, 0, Intent(ctx, MirrorWifiReceiver::class.java),
        // The system adds the network to it, so it has to be mutable; it only ever reaches our own receiver
        PendingIntent.FLAG_UPDATE_CURRENT or (if (Build.VERSION.SDK_INT >= 31) PendingIntent.FLAG_MUTABLE else 0))

    /** Turns wireless debugging on if it's off and the PC is on this Wi-Fi. Uses the network: not for the main thread. */
    @Synchronized
    fun check(ctx: Context) {
        if (!permitted(ctx) || !Prefs.mirror || Prefs.home.isBlank()) return
        if (Settings.Global.getInt(ctx.contentResolver, WIRELESS_DEBUGGING, 0) == 1) {
            Prefs.wifiAsked = 0 // it was allowed, so next time there's no question to repeat
            return
        }
        if (System.currentTimeMillis() - Prefs.wifiAsked in 0 until 12 * 3_600_000L) return
        val cm = ctx.getSystemService(ConnectivityManager::class.java)
        @Suppress("DEPRECATION")
        val wifi = cm.allNetworks.firstOrNull {
            val c = cm.getNetworkCapabilities(it)
            c != null && c.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) &&
                !c.hasTransport(NetworkCapabilities.TRANSPORT_VPN)
        } ?: return
        val home = runCatching {
            val c = wifi.openConnection(URL(Helm.httpBase(Prefs.home) + "/")) as HttpURLConnection
            c.connectTimeout = 3000
            c.readTimeout = 3000
            c.instanceFollowRedirects = false
            try {
                c.responseCode == 200 && c.inputStream.bufferedReader().readLine().orEmpty().startsWith("Helm ")
            } finally {
                c.disconnect()
            }
        }.getOrDefault(false)
        if (!home || runCatching { Settings.Global.putInt(ctx.contentResolver, WIRELESS_DEBUGGING, 1) }.isFailure) return
        // On a Wi-Fi that isn't trusted yet, Android switches it off again and asks. Don't keep asking after a "no".
        Thread.sleep(1500)
        val on = Settings.Global.getInt(ctx.contentResolver, WIRELESS_DEBUGGING, 0) == 1
        Prefs.wifiAsked = if (on) 0 else System.currentTimeMillis()
    }
}

class MirrorJob : JobService() {
    override fun onStartJob(params: JobParameters): Boolean {
        Prefs.init(applicationContext)
        thread {
            Mirror.check(applicationContext)
            LinkService.sync(applicationContext)
            jobFinished(params, false)
        }
        return true
    }

    override fun onStopJob(params: JobParameters) = false
}

class MirrorWifiReceiver : BroadcastReceiver() {
    override fun onReceive(ctx: Context, intent: Intent) = Mirror.checkSoon(ctx.applicationContext)
}

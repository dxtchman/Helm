package com.andy.helm

import android.content.Context
import android.content.SharedPreferences
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue

/** Settings, kept in SharedPreferences and mirrored as Compose state. */
object Prefs {
    private lateinit var sp: SharedPreferences

    /** The application context, for system services that don't need an activity. */
    lateinit var app: Context
        private set

    var home by mutableStateOf("")
        private set
    var away by mutableStateOf("")
        private set
    var token by mutableStateOf("")
        private set
    var pcName by mutableStateOf("")
        private set
    var mac by mutableStateOf("")
        private set
    var sensitivity by mutableFloatStateOf(1.2f)
        private set
    var scrollSpeed by mutableFloatStateOf(1.0f)
        private set
    var naturalScroll by mutableStateOf(true)
        private set
    var haptics by mutableStateOf(true)
        private set
    var keepAwake by mutableStateOf(false)
        private set
    var quality by mutableIntStateOf(1)
        private set
    var touchMode by mutableStateOf(true)
        private set
    var screenPad by mutableStateOf(true)
        private set
    var mirror by mutableStateOf(true)
        private set
    var mirrorAway by mutableStateOf(true)
        private set

    fun init(ctx: Context) {
        app = ctx.applicationContext
        sp = ctx.getSharedPreferences("helm", Context.MODE_PRIVATE)
        home = sp.getString("home", "")!!
        away = sp.getString("away", "")!!
        token = sp.getString("token", "")!!
        pcName = sp.getString("pcName", "")!!
        mac = sp.getString("mac", "")!!
        sensitivity = sp.getFloat("sensitivity", 1.2f)
        scrollSpeed = sp.getFloat("scrollSpeed", 1.0f)
        naturalScroll = sp.getBoolean("naturalScroll", true)
        haptics = sp.getBoolean("haptics", true)
        keepAwake = sp.getBoolean("keepAwake", false)
        quality = sp.getInt("quality", 1)
        touchMode = sp.getBoolean("touchMode", true)
        screenPad = sp.getBoolean("screenPad", true)
        mirror = sp.getBoolean("mirror", true)
        mirrorAway = sp.getBoolean("mirrorAway", true)
    }

    val paired get() = token.isNotEmpty()

    /** The PC's own buttons (JSON array of {id, name, icon}), for the widget. */
    val commandsJson: String get() = sp.getString("commands", "[]")!!

    fun saveCommands(json: String) {
        if (json != commandsJson) sp.edit().putString("commands", json).apply()
    }

    fun setAddresses(h: String, a: String) {
        home = h.trim(); away = a.trim()
        sp.edit().putString("home", home).putString("away", away).apply()
    }

    fun setPairing(t: String, name: String, m: String) {
        token = t; pcName = name; if (m.isNotEmpty()) mac = m
        sp.edit().putString("token", t).putString("pcName", name).putString("mac", mac).apply()
    }

    fun updateFromPc(name: String, m: String) {
        if (name.isNotEmpty() && name != pcName) { pcName = name; sp.edit().putString("pcName", name).apply() }
        if (m.isNotEmpty() && m != mac) { mac = m; sp.edit().putString("mac", m).apply() }
    }

    /** The PC knows its own away address, so the phone follows when that moves to another server. */
    fun updateAway(a: String) {
        if (a.isNotBlank() && a != away) { away = a; sp.edit().putString("away", a).apply() }
    }

    fun unpair() {
        token = ""
        sp.edit().remove("token").apply()
    }

    fun saveSensitivity(v: Float) { sensitivity = v; sp.edit().putFloat("sensitivity", v).apply() }
    fun saveScrollSpeed(v: Float) { scrollSpeed = v; sp.edit().putFloat("scrollSpeed", v).apply() }
    fun saveNaturalScroll(v: Boolean) { naturalScroll = v; sp.edit().putBoolean("naturalScroll", v).apply() }
    fun saveHaptics(v: Boolean) { haptics = v; sp.edit().putBoolean("haptics", v).apply() }
    fun saveKeepAwake(v: Boolean) { keepAwake = v; sp.edit().putBoolean("keepAwake", v).apply() }
    fun saveQuality(v: Int) { quality = v; sp.edit().putInt("quality", v).apply() }
    fun saveTouchMode(v: Boolean) { touchMode = v; sp.edit().putBoolean("touchMode", v).apply() }
    /** When Android last asked whether to trust this Wi-Fi for wireless debugging (0: it didn't need to). */
    var wifiAsked: Long
        get() = sp.getLong("wifiAsked", 0)
        set(v) = sp.edit().putLong("wifiAsked", v).apply()

    fun saveMirror(v: Boolean) { mirror = v; wifiAsked = 0; sp.edit().putBoolean("mirror", v).apply() }
    fun saveMirrorAway(v: Boolean) { mirrorAway = v; sp.edit().putBoolean("mirrorAway", v).apply() }
    fun saveScreenPad(v: Boolean) { screenPad = v; sp.edit().putBoolean("screenPad", v).apply() }
}

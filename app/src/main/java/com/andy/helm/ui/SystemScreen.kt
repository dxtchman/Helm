@file:OptIn(ExperimentalMaterial3Api::class)

package com.andy.helm.ui

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.Logout
import androidx.compose.material.icons.filled.Bedtime
import androidx.compose.material.icons.filled.ContentPaste
import androidx.compose.material.icons.filled.Dangerous
import androidx.compose.material.icons.filled.Download
import androidx.compose.material.icons.filled.GraphicEq
import androidx.compose.material.icons.filled.Lock
import androidx.compose.material.icons.filled.Memory
import androidx.compose.material.icons.filled.PowerSettingsNew
import androidx.compose.material.icons.filled.RestartAlt
import androidx.compose.material.icons.filled.Schedule
import androidx.compose.material.icons.filled.DeveloperBoard
import androidx.compose.material.icons.filled.Speed
import androidx.compose.material.icons.filled.Storage
import androidx.compose.material.icons.filled.SwapVert
import androidx.compose.material.icons.filled.Thermostat
import androidx.compose.material.icons.filled.Upload
import androidx.compose.material.icons.filled.VerifiedUser
import androidx.compose.material.icons.filled.WbSunny
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.LocalClipboardManager
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.andy.helm.Helm
import com.andy.helm.Status
import kotlinx.coroutines.launch
import java.util.Locale

private fun bytes(b: Double): String {
    if (b.isNaN()) return "–"
    val units = listOf("B", "KB", "MB", "GB", "TB")
    var v = b
    var i = 0
    while (v >= 1024 && i < units.size - 1) { v /= 1024; i++ }
    return String.format(Locale.US, if (v >= 100 || i == 0) "%.0f %s" else "%.1f %s", v, units[i])
}

private fun uptime(sec: Double): String {
    val s = sec.toLong()
    val d = s / 86400
    val h = (s % 86400) / 3600
    val m = (s % 3600) / 60
    return if (d > 0) "${d}d ${h}h" else "${h}h ${m}m"
}

private fun tempColor(t: Double) = when {
    t.isNaN() -> Muted
    t >= 85 -> Bad
    t >= 70 -> Warn
    else -> Good
}

@Composable
fun SystemScreen(toast: (String) -> Unit) {
    val stats by Helm.stats.collectAsState()
    val conn by Helm.state.collectAsState()
    val clip = LocalClipboardManager.current
    val haptic = LocalHapticFeedback.current
    val scope = rememberCoroutineScope()
    var confirm by remember { mutableStateOf<Pair<String, String>?>(null) }
    var confirmKill by remember { mutableStateOf(false) }

    DisposableEffect(conn.status) {
        if (conn.status == Status.Connected) Helm.subscribeStats(true)
        onDispose { Helm.subscribeStats(false) }
    }
    LaunchedEffect(Unit) {
        Helm.clipboard.collect { clip.setText(AnnotatedString(it)); toast("PC clipboard copied to your phone") }
    }

    val s = stats
    fun d(k: String) = if (s != null && s.has(k) && !s.isNull(k)) s.optDouble(k) else Double.NaN

    @Composable
    fun Stats(modifier: Modifier) = Column(modifier) {
        SectionTitle("Right now")
        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            StatCard(Icons.Filled.Speed, "CPU", if (d("cpu").isNaN()) "–" else "${d("cpu").toInt()}%",
                if (d("cpu_temp").isNaN()) "" else "${d("cpu_temp").toInt()}°C", Modifier.weight(1f))
            StatCard(Icons.Filled.GraphicEq, "GPU", if (d("gpu").isNaN()) "–" else "${d("gpu").toInt()}%",
                if (d("gpu_temp").isNaN()) "" else "${d("gpu_temp").toInt()}°C", Modifier.weight(1f))
        }
        Row(Modifier.fillMaxWidth().padding(top = 8.dp), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            StatCard(Icons.Filled.Memory, "RAM", bytes(d("mem_used")), "of ${bytes(d("mem_total"))}", Modifier.weight(1f))
            StatCard(Icons.Filled.DeveloperBoard, "VRAM", bytes(d("vram_used")), "of ${bytes(d("vram_total"))}", Modifier.weight(1f))
        }
        Row(Modifier.fillMaxWidth().padding(top = 8.dp), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            StatCard(Icons.Filled.Storage, "Disk /", bytes(d("disk_used")), "of ${bytes(d("disk_total"))}", Modifier.weight(1f))
            StatCard(Icons.Filled.SwapVert, "Network", "↓ ${bytes(d("net_rx"))}/s", "↑ ${bytes(d("net_tx"))}/s", Modifier.weight(1f))
        }
        Row(Modifier.fillMaxWidth().padding(top = 8.dp), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            StatCard(Icons.Filled.Schedule, "Uptime", if (d("uptime").isNaN()) "–" else uptime(d("uptime")), modifier = Modifier.weight(1f))
            StatCard(Icons.Filled.Thermostat, "Hottest", run {
                val t = maxOf(d("cpu_temp").takeUnless { it.isNaN() } ?: -1.0, d("gpu_temp").takeUnless { it.isNaN() } ?: -1.0)
                if (t < 0) "–" else "${t.toInt()}°C"
            }, "load ${if (d("load").isNaN()) "–" else String.format(Locale.US, "%.1f", d("load"))}", Modifier.weight(1f))
        }
    }

    @Composable
    fun Actions(modifier: Modifier) = Column(modifier) {
        SectionTitle("Power")
        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            PowerButton(Icons.Filled.Lock, "Lock", Modifier.weight(1f)) { Helm.power("lock"); haptic.tick() }
            PowerButton(Icons.Filled.Bedtime, "Sleep", Modifier.weight(1f)) { confirm = "sleep" to "Put the PC to sleep?" }
            PowerButton(Icons.AutoMirrored.Filled.Logout, "Log out", Modifier.weight(1f)) { confirm = "logout" to "Log out of the PC?" }
        }
        Row(Modifier.fillMaxWidth().padding(top = 8.dp), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            PowerButton(Icons.Filled.RestartAlt, "Restart", Modifier.weight(1f), Warn) { confirm = "restart" to "Restart the PC? Unsaved work may be lost." }
            PowerButton(Icons.Filled.PowerSettingsNew, "Shut down", Modifier.weight(1f), Bad) {
                confirm = "shutdown" to "Shut down the PC? You can only wake it again from your home Wi-Fi (if Wake-on-LAN is on)."
            }
            PowerButton(Icons.Filled.WbSunny, "Wake PC", Modifier.weight(1f), Good) {
                scope.launch { toast(Helm.wake()) }
            }
        }

        Surface(color = Card, shape = RoundedCornerShape(14.dp), onClick = { confirmKill = true },
            modifier = Modifier.fillMaxWidth().padding(top = 8.dp)) {
            Row(Modifier.fillMaxWidth().padding(14.dp), verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                Icon(Icons.Filled.Dangerous, null, tint = Bad)
                Column {
                    Text("Killswitch", color = Bad)
                    Text("Lock, wipe keys from memory, close the encrypted drives and power off now.",
                        color = Muted, fontSize = 12.sp)
                }
            }
        }

        SectionTitle("Clipboard")
        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            PowerButton(Icons.Filled.Upload, "Phone → PC", Modifier.weight(1f)) {
                val text = clip.getText()?.text
                if (text.isNullOrEmpty()) toast("Your phone's clipboard is empty") else Helm.clipSet(text)
            }
            PowerButton(Icons.Filled.Download, "PC → Phone", Modifier.weight(1f)) { Helm.clipGet() }
        }

        SectionTitle("PC permission")
        Surface(color = Card, shape = RoundedCornerShape(14.dp), onClick = { Helm.approve() }) {
            Row(Modifier.fillMaxWidth().padding(14.dp), verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                Icon(Icons.Filled.VerifiedUser, null, tint = Accent)
                Column {
                    Text("Ask the PC for control permission")
                    Text("Use this at the PC if mouse or screen stopped working. KDE will show a prompt.",
                        color = Muted, fontSize = 12.sp)
                }
            }
        }
    }

    Column(Modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(horizontal = 12.dp)) {
        if (isRoomy()) Row(horizontalArrangement = Arrangement.spacedBy(16.dp)) {
            Stats(Modifier.weight(1f))
            Actions(Modifier.weight(1f))
        } else {
            Stats(Modifier)
            Actions(Modifier)
        }
        androidx.compose.foundation.layout.Spacer(Modifier.size(24.dp))
    }

    confirm?.let { (action, text) ->
        AlertDialog(
            onDismissRequest = { confirm = null },
            title = { Text(text) },
            confirmButton = { TextButton(onClick = { Helm.power(action); haptic.thunk(); confirm = null }) { Text("Yes") } },
            dismissButton = { TextButton(onClick = { confirm = null }) { Text("Cancel") } }
        )
    }

    if (confirmKill) {
        AlertDialog(
            onDismissRequest = { confirmKill = false },
            icon = { Icon(Icons.Filled.Dangerous, null, tint = Bad) },
            title = { Text("Trigger the killswitch?") },
            text = {
                Text("The PC locks, forgets SSH, GPG and wallet keys, kills whatever is using the encrypted " +
                    "drives, closes them and powers off. Unsaved work is lost. Only Wake from home turns it back on, " +
                    "and you'll need the disk password at the PC.")
            },
            confirmButton = {
                TextButton(onClick = { Helm.killswitch(); haptic.thunk(); confirmKill = false }) {
                    Text("Wipe and power off", color = Bad)
                }
            },
            dismissButton = { TextButton(onClick = { confirmKill = false }) { Text("Cancel") } }
        )
    }
}

@Composable
private fun PowerButton(icon: ImageVector, label: String, modifier: Modifier, tint: Color = Accent, onClick: () -> Unit) {
    Surface(color = Card, shape = RoundedCornerShape(14.dp), onClick = onClick, modifier = modifier) {
        Column(Modifier.padding(vertical = 14.dp).fillMaxWidth(), horizontalAlignment = Alignment.CenterHorizontally) {
            Icon(icon, null, tint = tint)
            Text(label, fontSize = 12.sp, color = Muted, modifier = Modifier.padding(top = 4.dp))
        }
    }
}

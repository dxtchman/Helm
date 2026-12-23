@file:OptIn(ExperimentalMaterial3Api::class)

package com.andy.helm.ui

import androidx.compose.foundation.layout.wrapContentWidth
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.SegmentedButton
import androidx.compose.material3.SegmentedButtonDefaults
import androidx.compose.material3.SingleChoiceSegmentedButtonRow
import androidx.compose.material3.Slider
import androidx.compose.material3.Surface
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LifecycleEventEffect
import com.andy.helm.Helm
import com.andy.helm.LinkService
import com.andy.helm.Mirror
import com.andy.helm.Prefs
import kotlinx.coroutines.launch
import java.util.Locale

@Composable
fun SettingsScreen(toast: (String) -> Unit) {
    val scope = rememberCoroutineScope()
    val ctx = LocalContext.current
    var canMirror by remember { mutableStateOf(Mirror.permitted(ctx)) }
    LifecycleEventEffect(Lifecycle.Event.ON_RESUME) { canMirror = Mirror.permitted(ctx) }
    var home by remember { mutableStateOf(Prefs.home) }
    var away by remember { mutableStateOf(Prefs.away) }
    var code by remember { mutableStateOf("") }
    var busy by remember { mutableStateOf(false) }
    var pairError by remember { mutableStateOf<String?>(null) }

    Column(Modifier.fillMaxSize().verticalScroll(rememberScrollState()).wrapContentWidth().widthIn(max = 640.dp)
        .padding(horizontal = 16.dp)) {
        SectionTitle(if (Prefs.paired) "Paired with ${Prefs.pcName.ifBlank { "your PC" }}" else "Pair with your PC")
        Surface(color = Card, shape = RoundedCornerShape(16.dp)) {
            Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                if (!Prefs.paired) {
                    Text("On the PC, run the installer (or `helm pair`). It shows a home address and a 6-digit code. " +
                        "Your phone must be on the same Wi-Fi.", color = Muted, fontSize = 13.sp)
                }
                OutlinedTextField(home, { home = it }, Modifier.fillMaxWidth(), singleLine = true,
                    label = { Text("Home address") }, placeholder = { Text("http://192.168.1.20:8765") },
                    keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Uri))
                OutlinedTextField(away, { away = it }, Modifier.fillMaxWidth(), singleLine = true,
                    label = { Text("Away address (through your VPS)") }, placeholder = { Text("https://helm.yourdomain.com") },
                    keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Uri))
                OutlinedTextField(code, { code = it.filter(Char::isDigit).take(6) }, Modifier.fillMaxWidth(), singleLine = true,
                    label = { Text(if (Prefs.paired) "Pairing code (only to re-pair)" else "Pairing code") },
                    keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.NumberPassword))
                pairError?.let { Text(it, color = Bad, fontSize = 13.sp) }
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    Button(enabled = !busy && home.isNotBlank() && (code.length == 6 || Prefs.paired), onClick = {
                        Prefs.setAddresses(home, away)
                        if (code.length == 6) {
                            busy = true; pairError = null
                            scope.launch {
                                val err = Helm.pair(home, code)
                                busy = false
                                if (err == null) { code = ""; away = Prefs.away; toast("Paired!"); Helm.reconnect() } else pairError = err
                            }
                        } else {
                            toast("Saved"); Helm.reconnect()
                        }
                    }) { Text(if (code.length == 6) "Pair" else "Save") }
                    if (Prefs.paired) OutlinedButton(onClick = { Prefs.unpair(); Helm.disconnect(); toast("Unpaired") }) {
                        Text("Unpair")
                    }
                }
            }
        }

        SectionTitle("This phone on your PC")
        Surface(color = Card, shape = RoundedCornerShape(16.dp)) {
            Column(Modifier.padding(16.dp)) {
                if (canMirror) {
                    ToggleRow("Let my PC open this phone", "Turns on wireless debugging by itself at home. " +
                        "Only computers you paired can connect.", Prefs.mirror) {
                        Prefs.saveMirror(it)
                        if (!it) Mirror.turnOff(ctx)
                        Mirror.sync(ctx)
                    }
                    if (Prefs.mirror && LinkService.allowed(ctx)) {
                        ToggleRow("Also away from home", "Keeps a small connection to your PC through your VPS.",
                            Prefs.mirrorAway) { Prefs.saveMirrorAway(it); Mirror.sync(ctx) }
                    }
                } else {
                    Text("Open Helm Phone on your PC to see and use this phone there. It shows you how to set it up.",
                        color = Muted, fontSize = 13.sp)
                }
            }
        }

        SectionTitle("Touchpad")
        Surface(color = Card, shape = RoundedCornerShape(16.dp)) {
            Column(Modifier.padding(16.dp)) {
                Text("Pointer speed: ${String.format(Locale.US, "%.1f", Prefs.sensitivity)}×")
                Slider(Prefs.sensitivity, { Prefs.saveSensitivity(it) }, valueRange = 0.4f..3f)
                Text("Scroll speed: ${String.format(Locale.US, "%.1f", Prefs.scrollSpeed)}×")
                Slider(Prefs.scrollSpeed, { Prefs.saveScrollSpeed(it) }, valueRange = 0.3f..3f)
                ToggleRow("Natural scrolling", "Content follows your fingers, like on the phone", Prefs.naturalScroll) { Prefs.saveNaturalScroll(it) }
                ToggleRow("Vibrate on clicks", null, Prefs.haptics) { Prefs.saveHaptics(it) }
                ToggleRow("Keep phone screen on", "While Helm is open", Prefs.keepAwake) { Prefs.saveKeepAwake(it) }
            }
        }

        SectionTitle("Screen view quality")
        SingleChoiceSegmentedButtonRow(Modifier.fillMaxWidth()) {
            listOf("Low", "Medium", "High").forEachIndexed { i, label ->
                SegmentedButton(Prefs.quality == i, { Prefs.saveQuality(i) }, SegmentedButtonDefaults.itemShape(i, 3)) {
                    Text(label)
                }
            }
        }
        Text("Low uses the least data when you're away from home. High looks sharpest on Wi-Fi.",
            color = Muted, fontSize = 12.sp, modifier = Modifier.padding(top = 6.dp))
        Spacer(Modifier.height(32.dp))
    }
}

@Composable
private fun ToggleRow(title: String, sub: String?, value: Boolean, onChange: (Boolean) -> Unit) {
    Row(Modifier.fillMaxWidth().padding(vertical = 6.dp), verticalAlignment = Alignment.CenterVertically) {
        Column(Modifier.weight(1f)) {
            Text(title)
            if (sub != null) Text(sub, color = Muted, fontSize = 12.sp)
        }
        Switch(value, onChange)
    }
}

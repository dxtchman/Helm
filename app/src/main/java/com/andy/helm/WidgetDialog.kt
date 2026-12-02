package com.andy.helm

import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.andy.helm.ui.Bad
import com.andy.helm.ui.HelmTheme
import com.andy.helm.ui.Muted
import kotlinx.coroutines.delay

/**
 * Small dialog opened from widgets: confirms power actions, and runs one of
 * the PC's own buttons and shows what it printed.
 */
class WidgetDialog : ComponentActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        Prefs.init(applicationContext)
        val power = intent.getStringExtra("power")
        val run = intent.getStringExtra("run")
        val name = intent.getStringExtra("name") ?: "command"
        setContent {
            HelmTheme {
                when {
                    power != null -> ConfirmPower(power)
                    run != null -> RunCommand(run, name)
                    else -> finish()
                }
            }
        }
    }

    @Composable
    private fun ConfirmPower(action: String) {
        val (title, body, verb) = when (action) {
            "sleep" -> Triple("Put the PC to sleep?", "You can wake it with Wake, but only from your home Wi-Fi.", "Sleep")
            "restart" -> Triple("Restart the PC?", "Unsaved work may be lost. Helm reconnects once you log back in.", "Restart")
            else -> Triple("Shut down the PC?", "Unsaved work may be lost. You can only turn it back on with Wake from home.", "Shut down")
        }
        var busy by remember { mutableStateOf(false) }
        var error by remember { mutableStateOf<String?>(null) }
        var go by remember { mutableStateOf(false) }
        LaunchedEffect(go) {
            if (!go) return@LaunchedEffect
            busy = true
            val r = PcLink.command(this@WidgetDialog, PcLink.msg("power").put("a", action))
            busy = false
            val err = PcLink.errorOf(r)
            if (err == null) {
                PcLink.toast(this@WidgetDialog, "$verb sent")
                finish()
            } else {
                error = err
                go = false
            }
        }
        AlertDialog(
            onDismissRequest = { if (!busy) finish() },
            title = { Text(title) },
            text = {
                if (busy) Row(verticalAlignment = Alignment.CenterVertically) {
                    CircularProgressIndicator(Modifier.size(20.dp), strokeWidth = 2.dp)
                    Text("   Sending…")
                } else Text(error ?: body, color = if (error != null) Bad else Muted)
            },
            confirmButton = {
                TextButton(onClick = { go = true }, enabled = !busy) { Text(verb, color = Bad) }
            },
            dismissButton = { TextButton(onClick = { finish() }, enabled = !busy) { Text("Cancel") } },
        )
    }

    @Composable
    private fun RunCommand(id: String, name: String) {
        var output by remember { mutableStateOf<String?>(null) }
        var error by remember { mutableStateOf<String?>(null) }
        LaunchedEffect(Unit) {
            val r = PcLink.exchange(this@WidgetDialog,
                listOf(PcLink.msg("run").put("id", id), PcLink.msg("ping")),
                want = setOf("pong"), waitMs = 35_000)
            error = PcLink.errorOf(r)
            if (error == null) {
                val res = r.msgs["cmd_result"]
                if (res != null) {
                    output = res.optString("out").ifBlank { "(no output, exit code ${res.optInt("code")})" }
                } else {
                    PcLink.toast(this@WidgetDialog, r.msgs["toast"]?.optString("msg") ?: "Started $name")
                    delay(100)
                    finish()
                }
            }
        }
        AlertDialog(
            onDismissRequest = { finish() },
            title = { Text(name) },
            text = {
                when {
                    error != null -> Text(error!!, color = Bad)
                    output != null -> Text(
                        output!!, fontFamily = FontFamily.Monospace, fontSize = 12.sp,
                        modifier = Modifier.heightIn(max = 360.dp).verticalScroll(rememberScrollState())
                    )
                    else -> Row(verticalAlignment = Alignment.CenterVertically) {
                        CircularProgressIndicator(Modifier.size(20.dp), strokeWidth = 2.dp)
                        Text("   Running on your PC…")
                    }
                }
            },
            confirmButton = { TextButton(onClick = { finish() }) { Text("Close") } },
        )
    }
}

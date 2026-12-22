@file:OptIn(ExperimentalMaterial3Api::class)

package com.andy.helm.ui

import androidx.compose.foundation.Image
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.grid.GridCells
import androidx.compose.foundation.lazy.grid.GridItemSpan
import androidx.compose.foundation.lazy.grid.LazyVerticalGrid
import androidx.compose.foundation.lazy.grid.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Apps
import androidx.compose.material.icons.filled.Info
import androidx.compose.material.icons.filled.PlayCircle
import androidx.compose.material.icons.filled.Refresh
import androidx.compose.material.icons.filled.Search
import androidx.compose.material.icons.filled.Terminal
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.andy.helm.Helm
import com.andy.helm.Status

@Composable
fun AppsScreen() {
    val apps by Helm.apps.collectAsState()
    val commands by Helm.commands.collectAsState()
    val conn by Helm.state.collectAsState()
    val haptic = LocalHapticFeedback.current
    val roomy = isRoomy()
    var query by remember { mutableStateOf("") }
    var result by remember { mutableStateOf<Pair<String, String>?>(null) }

    LaunchedEffect(conn.status) {
        if (conn.status == Status.Connected && apps == null) Helm.requestApps()
    }
    LaunchedEffect(Unit) {
        Helm.cmdResult.collect { (id, out) ->
            result = (commands.firstOrNull { it.id == id }?.name ?: id) to out
        }
    }

    val shown = apps?.filter { query.isBlank() || it.name.contains(query, ignoreCase = true) }

    LazyVerticalGrid(
        GridCells.Adaptive(if (roomy) 100.dp else 84.dp), Modifier.fillMaxSize(),
        contentPadding = PaddingValues(12.dp),
        horizontalArrangement = Arrangement.spacedBy(8.dp), verticalArrangement = Arrangement.spacedBy(8.dp)
    ) {
        if (commands.isNotEmpty()) {
            item(span = { GridItemSpan(maxLineSpan) }) { SectionTitle("Your commands") }
            items(commands, span = { GridItemSpan(if (roomy) maxLineSpan / 2 else maxLineSpan) }) { c ->
                Surface(color = Card, shape = RoundedCornerShape(14.dp), onClick = { Helm.runCommand(c.id); haptic.tick() }) {
                    Row(Modifier.fillMaxWidth().padding(14.dp), verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                        Icon(when (c.icon) { "terminal" -> Icons.Filled.Terminal; "info" -> Icons.Filled.Info; else -> Icons.Filled.PlayCircle },
                            null, tint = Accent)
                        Text(c.name)
                    }
                }
            }
        }
        item(span = { GridItemSpan(maxLineSpan) }) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                SectionTitle("Apps", Modifier.weight(1f))
                IconButton(onClick = { Helm.apps.value = null; Helm.requestApps() }) {
                    Icon(Icons.Filled.Refresh, "Refresh", tint = Muted)
                }
            }
        }
        item(span = { GridItemSpan(maxLineSpan) }) {
            OutlinedTextField(
                query, { query = it }, Modifier.fillMaxWidth(), singleLine = true,
                placeholder = { Text("Search PC apps") }, leadingIcon = { Icon(Icons.Filled.Search, null) }
            )
        }
        if (shown == null) {
            item(span = { GridItemSpan(maxLineSpan) }) {
                Column(Modifier.padding(32.dp), horizontalAlignment = Alignment.CenterHorizontally) {
                    if (conn.status == Status.Connected) CircularProgressIndicator()
                    else Text("Connect to your PC to see its apps", color = Muted)
                }
            }
        } else {
            items(shown, key = { it.id }) { app ->
                Surface(color = Card, shape = RoundedCornerShape(14.dp), onClick = { Helm.launch(app.id); haptic.tick() }) {
                    Column(Modifier.padding(vertical = 12.dp, horizontal = 6.dp), horizontalAlignment = Alignment.CenterHorizontally) {
                        val icon = app.icon
                        if (icon != null) Image(icon, null, Modifier.size(44.dp))
                        else Icon(Icons.Filled.Apps, null, tint = Muted, modifier = Modifier.size(44.dp))
                        Text(app.name, fontSize = 11.sp, textAlign = TextAlign.Center, maxLines = 2,
                            overflow = TextOverflow.Ellipsis, modifier = Modifier.padding(top = 6.dp))
                    }
                }
            }
        }
    }

    result?.let { (name, out) ->
        AlertDialog(
            onDismissRequest = { result = null },
            confirmButton = { TextButton(onClick = { result = null }) { Text("OK") } },
            title = { Text(name) },
            text = { Text(out.trim(), fontFamily = FontFamily.Monospace, fontSize = 12.sp) }
        )
    }
}

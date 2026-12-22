@file:OptIn(ExperimentalMaterial3Api::class)

package com.andy.helm.ui

import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.VolumeDown
import androidx.compose.material.icons.automirrored.filled.VolumeOff
import androidx.compose.material.icons.automirrored.filled.VolumeUp
import androidx.compose.material.icons.filled.MusicNote
import androidx.compose.material.icons.filled.Pause
import androidx.compose.material.icons.filled.PlayArrow
import androidx.compose.material.icons.filled.SkipNext
import androidx.compose.material.icons.filled.SkipPrevious
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.FilledIconButton
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.IconButtonDefaults
import androidx.compose.material3.Slider
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.andy.helm.Helm
import com.andy.helm.Status

@Composable
fun MediaScreen() {
    val media by Helm.media.collectAsState()
    val vol by Helm.volume.collectAsState()
    val conn by Helm.state.collectAsState()
    val haptic = LocalHapticFeedback.current
    var art by remember { mutableStateOf<ImageBitmap?>(null) }
    var dragging by remember { mutableStateOf(false) }
    var level by remember { mutableFloatStateOf(0.5f) }

    DisposableEffect(conn.status) {
        if (conn.status == Status.Connected) {
            Helm.subscribeMedia(true)
            Helm.vol("get")
        }
        onDispose { Helm.subscribeMedia(false) }
    }
    val artRef = media?.optString("art").orEmpty()
    LaunchedEffect(artRef) {
        art = when {
            artRef.startsWith("http") -> Helm.fetchImage(artRef)
            artRef.isNotEmpty() && artRef != "null" -> Helm.decodeImage(artRef)
            else -> null
        }
    }
    LaunchedEffect(vol) { if (!dragging) vol?.let { level = it.first } }

    val m = media
    val hasPlayer = m != null && !m.isNull("player")
    val playing = m?.optString("status") == "Playing"

    @Composable
    fun Art(modifier: Modifier) {
        Box(
            modifier.aspectRatio(1f)
                .clip(RoundedCornerShape(24.dp)).background(Card),
            contentAlignment = Alignment.Center
        ) {
            val a = art
            if (a != null) Image(a, null, contentScale = ContentScale.Crop, modifier = Modifier.fillMaxSize())
            else Icon(Icons.Filled.MusicNote, null, tint = Muted.copy(alpha = 0.4f), modifier = Modifier.size(96.dp))
        }
    }

    @Composable
    fun Controls(modifier: Modifier) = Column(modifier, horizontalAlignment = Alignment.CenterHorizontally) {
        Text(
            if (hasPlayer) m!!.optString("title").ifBlank { "Unknown title" } else "Nothing playing on the PC",
            fontSize = 22.sp, fontWeight = FontWeight.SemiBold, textAlign = TextAlign.Center,
            maxLines = 2, overflow = TextOverflow.Ellipsis
        )
        if (hasPlayer) {
            Text(m!!.optString("artist"), color = Muted, maxLines = 1, overflow = TextOverflow.Ellipsis)
            Text("on ${m.optString("player")}", color = Muted.copy(alpha = 0.6f), fontSize = 12.sp)
        }
        Spacer(Modifier.height(20.dp))
        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(20.dp)) {
            IconButton(onClick = { Helm.mediaAction("prev"); haptic.tick() }, modifier = Modifier.size(56.dp)) {
                Icon(Icons.Filled.SkipPrevious, "Previous", modifier = Modifier.size(36.dp))
            }
            FilledIconButton(
                onClick = { Helm.mediaAction("play_pause"); haptic.tick() },
                modifier = Modifier.size(76.dp), shape = CircleShape,
                colors = IconButtonDefaults.filledIconButtonColors(containerColor = Accent)
            ) {
                Icon(if (playing) Icons.Filled.Pause else Icons.Filled.PlayArrow, "Play/pause", modifier = Modifier.size(40.dp))
            }
            IconButton(onClick = { Helm.mediaAction("next"); haptic.tick() }, modifier = Modifier.size(56.dp)) {
                Icon(Icons.Filled.SkipNext, "Next", modifier = Modifier.size(36.dp))
            }
        }
        Spacer(Modifier.height(28.dp))
        SectionTitle("PC volume", Modifier.fillMaxWidth())
        Row(verticalAlignment = Alignment.CenterVertically) {
            IconButton(onClick = { Helm.vol("mute"); haptic.tick() }) {
                Icon(if (vol?.second == true) Icons.AutoMirrored.Filled.VolumeOff else Icons.AutoMirrored.Filled.VolumeDown,
                    "Mute", tint = if (vol?.second == true) Bad else Muted)
            }
            Slider(
                value = level,
                onValueChange = { dragging = true; level = it },
                onValueChangeFinished = { dragging = false; Helm.volSet(level) },
                modifier = Modifier.weight(1f)
            )
            Text("${(level * 100).toInt()}%", color = Muted, modifier = Modifier.padding(start = 8.dp).widthIn(min = 40.dp))
        }
        Row(horizontalArrangement = Arrangement.spacedBy(12.dp)) {
            FilledIconButton(onClick = { Helm.vol("down"); haptic.tick() }, colors = IconButtonDefaults.filledIconButtonColors(containerColor = CardHi)) {
                Icon(Icons.AutoMirrored.Filled.VolumeDown, "Volume down")
            }
            FilledIconButton(onClick = { Helm.vol("up"); haptic.tick() }, colors = IconButtonDefaults.filledIconButtonColors(containerColor = CardHi)) {
                Icon(Icons.AutoMirrored.Filled.VolumeUp, "Volume up")
            }
        }
    }

    BoxWithConstraints(Modifier.fillMaxSize()) {
        val height = maxHeight
        if (maxWidth >= 560.dp) {
            // Unfolded or sideways: art beside the controls, so nothing needs scrolling
            Row(
                Modifier.fillMaxSize().padding(horizontal = 20.dp),
                horizontalArrangement = Arrangement.spacedBy(28.dp), verticalAlignment = Alignment.CenterVertically
            ) {
                Box(Modifier.weight(1f), contentAlignment = Alignment.Center) {
                    Art(Modifier.widthIn(max = minOf(420.dp, height - 24.dp)).fillMaxWidth())
                }
                Controls(Modifier.weight(1f).verticalScroll(rememberScrollState()).padding(vertical = 12.dp))
            }
        } else Column(
            Modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(20.dp),
            horizontalAlignment = Alignment.CenterHorizontally
        ) {
            // Short, wide cover screens: shrink the art so the volume stays in view
            Art(Modifier.widthIn(max = minOf(340.dp, maxOf(140.dp, height - 400.dp))).fillMaxWidth())
            Spacer(Modifier.height(20.dp))
            Controls(Modifier.fillMaxWidth())
        }
    }
}

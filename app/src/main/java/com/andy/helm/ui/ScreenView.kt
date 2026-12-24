@file:OptIn(ExperimentalMaterial3Api::class, ExperimentalLayoutApi::class)

package com.andy.helm.ui

import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.layout.positionInWindow
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.height
import androidx.compose.material.icons.filled.HorizontalSplit
import androidx.compose.material.icons.filled.VerticalSplit
import androidx.compose.foundation.Image
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Fullscreen
import androidx.compose.material.icons.filled.FullscreenExit
import androidx.compose.material.icons.filled.HighQuality
import androidx.compose.material.icons.filled.Keyboard
import androidx.compose.material.icons.filled.Mouse
import androidx.compose.material.icons.filled.TouchApp
import androidx.compose.material.icons.filled.ZoomOutMap
import androidx.compose.material3.Button
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.FilterQuality
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.andy.helm.Helm
import com.andy.helm.Prefs
import com.andy.helm.Status
import kotlin.math.min

@Composable
fun ScreenTab() {
    val frame by Helm.frame.collectAsState()
    val error by Helm.screenError.collectAsState()
    val conn by Helm.state.collectAsState()
    val haptic = LocalHapticFeedback.current
    var zoom by remember { mutableFloatStateOf(1f) }
    var pan by remember { mutableStateOf(Offset.Zero) }
    var box by remember { mutableStateOf(IntSize.Zero) }
    var showKeys by remember { mutableStateOf(false) }
    var qualityMenu by remember { mutableStateOf(false) }
    val bmp by rememberUpdatedState(frame)

    DisposableEffect(Prefs.quality) {
        Helm.screen(true)
        onDispose { Helm.screen(false) }
    }

    fun clampPan(p: Offset, z: Float): Offset {
        val mx = (z - 1f) * box.width / 2f
        val my = (z - 1f) * box.height / 2f
        return Offset(p.x.coerceIn(-mx, mx), p.y.coerceIn(-my, my))
    }

    /** Converts a touch point to 0..1 coordinates on the PC screen, or null outside it. */
    fun toNorm(p: Offset): Offset? {
        val b = bmp ?: return null
        if (box.width == 0) return null
        val center = Offset(box.width / 2f, box.height / 2f)
        val q = center + (p - pan - center) / zoom
        val s0 = min(box.width.toFloat() / b.width, box.height.toFloat() / b.height)
        val w = b.width * s0
        val h = b.height * s0
        val ox = (box.width - w) / 2f
        val oy = (box.height - h) / 2f
        val nx = (q.x - ox) / w
        val ny = (q.y - oy) / h
        if (nx < -0.02f || nx > 1.02f || ny < -0.02f || ny > 1.02f) return null
        return Offset(nx.coerceIn(0f, 1f), ny.coerceIn(0f, 1f))
    }

    val handler = remember {
        object : TouchHandler {
            var dragDown = false

            override fun onTap(pos: Offset, fingers: Int) {
                if (Prefs.touchMode && fingers == 1) {
                    toNorm(pos)?.let { Helm.moveAbs(it.x, it.y); Helm.button("left") }
                } else {
                    Helm.button(when (fingers) { 1 -> "left"; 2 -> "right"; else -> "middle" })
                }
                haptic.tick()
            }

            override fun onLongPress(pos: Offset) {
                if (Prefs.touchMode) toNorm(pos)?.let { Helm.moveAbs(it.x, it.y) }
                Helm.button("right")
                haptic.thunk()
            }

            override fun onDragStart(pos: Offset, fingers: Int, held: Boolean) {
                if (fingers != 1) return
                if (Prefs.touchMode) {
                    toNorm(pos)?.let { Helm.moveAbs(it.x, it.y); Helm.button("left", "down"); dragDown = true }
                } else if (held) {
                    Helm.button("left", "down"); dragDown = true
                }
            }

            override fun onDrag(delta: Offset, fingers: Int, pos: Offset, held: Boolean) {
                if (fingers == 1) {
                    if (Prefs.touchMode) {
                        toNorm(pos)?.let { Helm.moveAbs(it.x, it.y) }
                    } else {
                        val f = Prefs.sensitivity * 1.5f / zoom
                        Helm.move(delta.x * f, delta.y * f)
                    }
                } else if (zoom > 1.01f) {
                    pan = clampPan(pan + delta, zoom)
                } else {
                    val s = Prefs.scrollSpeed * 0.6f * (if (Prefs.naturalScroll) -1f else 1f)
                    Helm.scroll(delta.x * s, delta.y * s)
                }
            }

            override fun onPinch(zoomBy: Float, centroid: Offset) {
                val nz = (zoom * zoomBy).coerceIn(1f, 5f)
                val center = Offset(box.width / 2f, box.height / 2f)
                val c = centroid - center
                pan = clampPan(c - (c - pan) * (nz / zoom), nz)
                zoom = nz
            }

            override fun onDragEnd(fingers: Int, held: Boolean, total: Offset) {
                if (dragDown) { Helm.button("left", "up"); dragDown = false }
                if (fingers >= 2 && zoom <= 1.01f) Helm.scroll(0f, 0f, true)
            }
        }
    }

    val landscape = isPhoneLandscape()
    val roomy = isRoomy()
    var top by remember { mutableFloatStateOf(0f) }
    val pad = Prefs.screenPad
    val aspect = frame?.let { it.width.toFloat() / it.height.coerceAtLeast(1) } ?: (16f / 9f)

    @Composable
    fun Toolbar(modifier: Modifier, tint: Color, wrap: Boolean = false) {
        @Composable
        fun Bar(content: @Composable () -> Unit) {
            if (wrap) FlowRow(modifier, horizontalArrangement = Arrangement.SpaceEvenly) { content() }
            else Row(modifier, verticalAlignment = Alignment.CenterVertically) { content() }
        }
        Bar {
            val b = Modifier.size(42.dp)
            IconButton(onClick = { Prefs.saveTouchMode(!Prefs.touchMode) }, b) {
                Icon(if (Prefs.touchMode) Icons.Filled.TouchApp else Icons.Filled.Mouse,
                    if (Prefs.touchMode) "Touch mode" else "Trackpad mode", tint = tint)
            }
            if (zoom > 1.01f) IconButton(onClick = { zoom = 1f; pan = Offset.Zero }, b) {
                Icon(Icons.Filled.ZoomOutMap, "Reset zoom", tint = tint)
            }
            IconButton(onClick = { showKeys = !showKeys }, b) {
                Icon(Icons.Filled.Keyboard, "Keyboard", tint = if (showKeys) Accent else tint)
            }
            IconButton(onClick = { Prefs.saveScreenPad(!pad) }, b) {
                Icon(if (landscape) Icons.Filled.VerticalSplit else Icons.Filled.HorizontalSplit,
                    if (pad) "Hide trackpad" else "Show trackpad", tint = if (pad) Accent else tint)
            }
            Box {
                IconButton(onClick = { qualityMenu = true }, b) {
                    Icon(Icons.Filled.HighQuality, "Quality", tint = tint)
                }
                DropdownMenu(qualityMenu, { qualityMenu = false }) {
                    listOf("Low (saves data)", "Medium", "High").forEachIndexed { i, label ->
                        DropdownMenuItem(
                            text = { Text(if (Prefs.quality == i) "✓ $label" else label) },
                            onClick = { Prefs.saveQuality(i); qualityMenu = false })
                    }
                }
            }
            if (!landscape) IconButton(onClick = { Ui.fullscreen = !Ui.fullscreen }, b) {
                Icon(if (Ui.fullscreen) Icons.Filled.FullscreenExit else Icons.Filled.Fullscreen,
                    "Fullscreen", tint = tint)
            }
        }
    }

    @Composable
    fun ScreenArea(modifier: Modifier, overlay: Boolean) {
        Box(modifier.background(Color.Black).onSizeChanged {
            // Folding or unfolding resizes this: keep a zoomed picture inside its new bounds
            box = it
            pan = clampPan(pan, zoom)
        }.touchGestures(handler)) {
            val f = frame
            if (f != null) {
                Image(
                    f, "PC screen", contentScale = ContentScale.Fit, filterQuality = FilterQuality.Medium,
                    modifier = Modifier.fillMaxSize().graphicsLayer {
                        scaleX = zoom; scaleY = zoom; translationX = pan.x; translationY = pan.y
                    }
                )
            } else {
                Column(
                    Modifier.align(Alignment.Center).padding(16.dp),
                    horizontalAlignment = Alignment.CenterHorizontally,
                    verticalArrangement = Arrangement.spacedBy(10.dp)
                ) {
                    if (error == null && conn.status == Status.Connected) CircularProgressIndicator()
                    Text(
                        when {
                            conn.status != Status.Connected -> "Not connected to your PC"
                            error != null -> "Screen sharing stopped: $error"
                            else -> "Waiting for the PC screen…\nIf this is the first time, approve the request on the PC."
                        },
                        color = Muted, textAlign = TextAlign.Center, fontSize = 13.sp
                    )
                    if (error != null) Button(onClick = { Helm.screen(true) }) { Text("Try again") }
                }
            }
            if (zoom > 1.01f) {
                Surface(
                    onClick = { zoom = 1f; pan = Offset.Zero },
                    color = Color.Black.copy(alpha = 0.6f), shape = RoundedCornerShape(12.dp),
                    modifier = Modifier.align(Alignment.TopStart).padding(8.dp)
                ) {
                    Row(Modifier.padding(horizontal = 10.dp, vertical = 6.dp), verticalAlignment = Alignment.CenterVertically) {
                        Icon(Icons.Filled.ZoomOutMap, null, tint = Color.White, modifier = Modifier.size(18.dp))
                        Text("  %.1f× · tap to fit".format(zoom), color = Color.White, fontSize = 12.sp)
                    }
                }
            }
            if (overlay) {
                Surface(
                    color = Color.Black.copy(alpha = 0.55f), shape = RoundedCornerShape(14.dp),
                    modifier = Modifier.align(Alignment.TopEnd).padding(8.dp)
                ) { Toolbar(Modifier, Color.White) }
                Text(
                    if (Prefs.touchMode) "Touch: tap = click, hold = right-click, drag = drag" else "Trackpad mode",
                    color = Color.White.copy(alpha = 0.5f), fontSize = 11.sp,
                    modifier = Modifier.align(Alignment.BottomStart).padding(8.dp)
                )
            }
        }
    }

    when {
        !pad -> Column(Modifier.fillMaxSize().imePadding()) {
            ScreenArea(Modifier.weight(1f).fillMaxWidth(), overlay = true)
            if (showKeys) KeyInput(Modifier.padding(8.dp), autoFocus = true)
        }

        landscape -> Row(Modifier.fillMaxSize().imePadding()) {
            ScreenArea(Modifier.weight(0.77f).fillMaxHeight(), overlay = false)
            Column(
                Modifier.fillMaxHeight().weight(0.23f).padding(6.dp),
                verticalArrangement = Arrangement.spacedBy(6.dp)
            ) {
                Toolbar(Modifier.fillMaxWidth(), Muted, wrap = true)
                Touchpad(Modifier.weight(1f).fillMaxWidth(), compact = true)
                MouseButtons(Modifier.fillMaxWidth().height(40.dp), compact = true)
                if (showKeys) KeyInput(autoFocus = true)
            }
        }

        // Unfolded: the picture on top, a wide trackpad below with the buttons beside it. Standing half
        // open like a laptop, the picture gets the upright half and the controls the flat one.
        roomy -> BoxWithConstraints(
            Modifier.fillMaxSize().imePadding().onGloballyPositioned { top = it.positionInWindow().y }
        ) {
            val hinge = Ui.hingeY?.let { with(LocalDensity.current) { (it - top).toDp() } }?.takeIf { it > 120.dp }
            val room = maxHeight - if (showKeys) KEYS_HEIGHT else 0.dp
            // With the phone keyboard up there may be no height left for a useful trackpad
            val showPad = room >= 300.dp && (hinge == null || room - hinge >= 120.dp)
            // Half for the picture, half for the controls (less if the picture is narrower than that)
            val picture = when {
                !showPad -> room
                hinge != null -> hinge
                else -> minOf(maxWidth / aspect, room * 0.5f)
            }
            // Upright and unfolded: laptop style, icons under the picture, a full-width trackpad and
            // the buttons below it. Sideways: the trackpad with icons and buttons beside it.
            val upright = maxHeight > maxWidth
            Column(Modifier.fillMaxSize()) {
                ScreenArea(Modifier.fillMaxWidth().height(picture), overlay = false)
                if (showKeys) KeyInput(Modifier.height(KEYS_HEIGHT).padding(horizontal = 12.dp), autoFocus = true)
                if (showPad && upright && hinge == null) Column(
                    Modifier.weight(1f).fillMaxWidth().padding(start = 12.dp, end = 12.dp, bottom = 12.dp),
                    verticalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    Toolbar(Modifier.fillMaxWidth().padding(top = 4.dp), Muted, wrap = true)
                    Touchpad(Modifier.weight(1f).fillMaxWidth(), compact = true)
                    MouseButtons(Modifier.fillMaxWidth().height(64.dp))
                } else if (showPad) Row(
                    Modifier.weight(1f).fillMaxWidth().padding(12.dp),
                    horizontalArrangement = Arrangement.spacedBy(12.dp)
                ) {
                    Touchpad(Modifier.weight(1f).fillMaxHeight(), compact = true)
                    Column(Modifier.width(220.dp).fillMaxHeight(), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                        Toolbar(Modifier.fillMaxWidth(), Muted, wrap = true)
                        MouseButtons(Modifier.weight(1f).fillMaxWidth(), compact = true)
                    }
                }
            }
        }

        else -> Column(Modifier.fillMaxSize().imePadding()) {
            ScreenArea(Modifier.fillMaxWidth().aspectRatio(aspect), overlay = false)
            Toolbar(Modifier.fillMaxWidth().padding(horizontal = 4.dp), Muted)
            Column(
                Modifier.weight(1f).fillMaxWidth().padding(start = 12.dp, end = 12.dp, bottom = 8.dp),
                verticalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                Touchpad(Modifier.weight(1f).fillMaxWidth(), compact = true)
                MouseButtons(Modifier.fillMaxWidth().height(52.dp))
                if (showKeys) KeyInput(autoFocus = true)
            }
        }
    }
}

private val KEYS_HEIGHT = 124.dp

object Ui {
    var fullscreen by mutableStateOf(false)

    /** Window y (px) of the hinge while a foldable stands half open like a laptop, else null. */
    var hingeY by mutableStateOf<Int?>(null)
}

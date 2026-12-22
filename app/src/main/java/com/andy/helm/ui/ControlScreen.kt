@file:OptIn(ExperimentalMaterial3Api::class)

package com.andy.helm.ui

import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.foundation.background
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.grid.GridCells
import androidx.compose.foundation.lazy.grid.LazyVerticalGrid
import androidx.compose.foundation.lazy.grid.items
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.KeyboardArrowLeft
import androidx.compose.material.icons.automirrored.filled.KeyboardArrowRight
import androidx.compose.material.icons.automirrored.filled.Undo
import androidx.compose.material.icons.filled.Apps
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.ContentCopy
import androidx.compose.material.icons.filled.ContentCut
import androidx.compose.material.icons.filled.ContentPaste
import androidx.compose.material.icons.filled.Dashboard
import androidx.compose.material.icons.filled.DesktopWindows
import androidx.compose.material.icons.filled.Fullscreen
import androidx.compose.material.icons.filled.Keyboard
import androidx.compose.material.icons.filled.Monitor
import androidx.compose.material.icons.filled.Refresh
import androidx.compose.material.icons.filled.Screenshot
import androidx.compose.material.icons.filled.SelectAll
import androidx.compose.material.icons.filled.SwapHoriz
import androidx.compose.material.icons.filled.TouchApp
import androidx.compose.material3.FilterChip
import androidx.compose.material3.Icon
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateListOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.input.key.KeyEventType
import androidx.compose.ui.input.key.key
import androidx.compose.ui.input.key.onPreviewKeyEvent
import androidx.compose.ui.input.key.type
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.text.TextRange
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.KeyboardCapitalization
import androidx.compose.ui.text.input.TextFieldValue
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.andy.helm.Helm
import com.andy.helm.Prefs
import kotlin.math.abs
import kotlin.math.min

@Composable
fun ControlScreen() {
    var showKeys by remember { mutableStateOf(false) }
    var showShortcuts by remember { mutableStateOf(false) }

    if (isRoomy()) {
        Column(Modifier.fillMaxSize().imePadding().padding(start = 4.dp, end = 12.dp, bottom = 12.dp)) {
            Row(Modifier.weight(1f).fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                BoxWithConstraints(Modifier.weight(1f).fillMaxHeight()) {
                    // With the phone keyboard up, the trackpad gets all the height that's left (tapping still clicks)
                    val short = maxHeight < 220.dp
                    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                        Touchpad(Modifier.weight(1f).fillMaxWidth(), compact = short)
                        if (!short) MouseButtons(Modifier.fillMaxWidth().height(56.dp))
                    }
                }
                Column(Modifier.width(264.dp).fillMaxHeight()) {
                    Shortcuts(Modifier.weight(1f).fillMaxWidth(), columns = 3)
                    FilterChip(showKeys, { showKeys = !showKeys }, modifier = Modifier.fillMaxWidth().padding(top = 8.dp),
                        label = { Text("Keyboard") }, leadingIcon = { Icon(Icons.Filled.Keyboard, null) })
                }
            }
            if (showKeys) KeyInput(Modifier.padding(top = 8.dp), autoFocus = true)
        }
        return
    }

    Column(Modifier.fillMaxSize().imePadding().padding(horizontal = 12.dp)) {
        Touchpad(Modifier.weight(1f).fillMaxWidth())
        Spacer(Modifier.height(8.dp))
        MouseButtons(Modifier.fillMaxWidth().height(56.dp))
        AnimatedVisibility(showShortcuts) { Shortcuts() }
        AnimatedVisibility(showKeys) { KeyInput(Modifier.padding(top = 8.dp), autoFocus = true) }
        Row(Modifier.fillMaxWidth().padding(vertical = 6.dp), horizontalArrangement = Arrangement.SpaceEvenly) {
            FilterChip(showKeys, { showKeys = !showKeys; if (showKeys) showShortcuts = false },
                label = { Text("Keyboard") }, leadingIcon = { Icon(Icons.Filled.Keyboard, null) })
            FilterChip(showShortcuts, { showShortcuts = !showShortcuts; if (showShortcuts) showKeys = false },
                label = { Text("Shortcuts") }, leadingIcon = { Icon(Icons.Filled.Dashboard, null) })
        }
    }
}

/** The trackpad: relative mouse, 2-finger scroll, 3-finger desktop swipes. */
@Composable
fun Touchpad(modifier: Modifier, compact: Boolean = false) {
    val haptic = LocalHapticFeedback.current
    val handler = remember {
        object : TouchHandler {
            override fun onTap(pos: Offset, fingers: Int) {
                Helm.button(when (fingers) { 1 -> "left"; 2 -> "right"; else -> "middle" })
                haptic.tick()
            }

            override fun onLongPress(pos: Offset) {
                Helm.button("right"); haptic.thunk()
            }

            override fun onDragStart(pos: Offset, fingers: Int, held: Boolean) {
                if (held && fingers == 1) { Helm.button("left", "down"); haptic.tick() }
            }

            override fun onDrag(delta: Offset, fingers: Int, pos: Offset, held: Boolean) {
                when (fingers) {
                    1 -> {
                        val f = Prefs.sensitivity * (1f + min(delta.getDistance() / 25f, 1.5f))
                        Helm.move(delta.x * f, delta.y * f)
                    }
                    2 -> {
                        val s = Prefs.scrollSpeed * 0.6f * (if (Prefs.naturalScroll) -1f else 1f)
                        Helm.scroll(delta.x * s, delta.y * s)
                    }
                }
            }

            override fun onDragEnd(fingers: Int, held: Boolean, total: Offset) {
                if (held) Helm.button("left", "up")
                if (fingers == 2) Helm.scroll(0f, 0f, true)
                if (fingers >= 3 && total.getDistance() > 80f) {
                    if (abs(total.y) > abs(total.x)) {
                        if (total.y < 0) Helm.combo("Super_L", "w") else Helm.combo("Super_L", "d")
                    } else {
                        Helm.combo("Control_L", "Super_L", if (total.x < 0) "Right" else "Left")
                    }
                    haptic.thunk()
                }
            }
        }
    }
    Box(
        modifier.background(Card, RoundedCornerShape(20.dp)).touchGestures(handler),
        contentAlignment = Alignment.Center
    ) {
        Column(horizontalAlignment = Alignment.CenterHorizontally) {
            Icon(Icons.Filled.TouchApp, null, tint = Muted.copy(alpha = 0.35f),
                modifier = Modifier.size(if (compact) 28.dp else 40.dp))
            Text(
                if (compact) "Trackpad · 2 fingers: scroll"
                else "Tap to click · 2 fingers: scroll, tap for right-click\n" +
                    "Double-tap and drag to drag · 3-finger swipe: ↑ overview  ↓ desktop  ← → switch desktop",
                color = Muted.copy(alpha = 0.5f), fontSize = 12.sp, textAlign = TextAlign.Center,
                modifier = Modifier.padding(if (compact) 8.dp else 16.dp)
            )
        }
    }
}

@Composable
fun MouseButtons(modifier: Modifier, compact: Boolean = false) {
    Row(modifier, horizontalArrangement = Arrangement.spacedBy(if (compact) 4.dp else 8.dp)) {
        MouseButton(if (compact) "L" else "Left", "left", Modifier.weight(1f))
        MouseButton(if (compact) "M" else "Middle", "middle", Modifier.weight(if (compact) 0.7f else 0.5f))
        MouseButton(if (compact) "R" else "Right", "right", Modifier.weight(1f))
    }
}

@Composable
fun MouseButton(label: String, button: String, modifier: Modifier) {
    val haptic = LocalHapticFeedback.current
    var down by remember { mutableStateOf(false) }
    Surface(
        color = if (down) Accent.copy(alpha = 0.35f) else CardHi, shape = RoundedCornerShape(14.dp),
        modifier = modifier.fillMaxSize().pointerInput(button) {
            detectTapGestures(onPress = {
                down = true
                Helm.button(button, "down")
                haptic.tick()
                tryAwaitRelease()
                Helm.button(button, "up")
                down = false
            })
        }
    ) {
        Box(contentAlignment = Alignment.Center) { Text(label, color = Muted, fontWeight = FontWeight.Medium, maxLines = 1) }
    }
}

private data class Shortcut(val icon: ImageVector, val label: String, val keys: Array<String>)

@Composable
fun Shortcuts(modifier: Modifier = Modifier.fillMaxWidth().height(200.dp).padding(top = 8.dp), columns: Int = 4) {
    val haptic = LocalHapticFeedback.current
    val items = remember {
        listOf(
            Shortcut(Icons.Filled.ContentCopy, "Copy", arrayOf("Control_L", "c")),
            Shortcut(Icons.Filled.ContentPaste, "Paste", arrayOf("Control_L", "v")),
            Shortcut(Icons.Filled.ContentCut, "Cut", arrayOf("Control_L", "x")),
            Shortcut(Icons.AutoMirrored.Filled.Undo, "Undo", arrayOf("Control_L", "z")),
            Shortcut(Icons.Filled.SelectAll, "Select all", arrayOf("Control_L", "a")),
            Shortcut(Icons.Filled.SwapHoriz, "Alt+Tab", arrayOf("Alt_L", "Tab")),
            Shortcut(Icons.Filled.Close, "Close", arrayOf("Alt_L", "F4")),
            Shortcut(Icons.Filled.Apps, "Launcher", arrayOf("Super_L")),
            Shortcut(Icons.Filled.Dashboard, "Overview", arrayOf("Super_L", "w")),
            Shortcut(Icons.Filled.DesktopWindows, "Desktop", arrayOf("Super_L", "d")),
            Shortcut(Icons.Filled.Screenshot, "Screenshot", arrayOf("Print")),
            Shortcut(Icons.Filled.Fullscreen, "Fullscreen", arrayOf("F11")),
            Shortcut(Icons.Filled.Refresh, "Refresh", arrayOf("F5")),
            Shortcut(Icons.Filled.Monitor, "Sys. monitor", arrayOf("Control_L", "Escape")),
            Shortcut(Icons.AutoMirrored.Filled.KeyboardArrowLeft, "Desk. left", arrayOf("Control_L", "Super_L", "Left")),
            Shortcut(Icons.AutoMirrored.Filled.KeyboardArrowRight, "Desk. right", arrayOf("Control_L", "Super_L", "Right")),
        )
    }
    LazyVerticalGrid(
        GridCells.Fixed(columns), modifier,
        horizontalArrangement = Arrangement.spacedBy(6.dp), verticalArrangement = Arrangement.spacedBy(6.dp)
    ) {
        items(items) { s ->
            Surface(color = Card, shape = RoundedCornerShape(12.dp), onClick = {
                if (s.keys.size == 1) Helm.key(s.keys[0]) else Helm.combo(*s.keys)
                haptic.tick()
            }) {
                Column(Modifier.padding(vertical = 10.dp).fillMaxWidth(), horizontalAlignment = Alignment.CenterHorizontally) {
                    Icon(s.icon, null, tint = Accent, modifier = Modifier.size(20.dp))
                    Text(s.label, fontSize = 11.sp, color = Muted, maxLines = 1)
                }
            }
        }
    }
}

private val MODS = listOf("Ctrl" to "Control_L", "Alt" to "Alt_L", "Shift" to "Shift_L", "Super" to "Super_L")
private val KEYS = listOf(
    "Esc" to "Escape", "Tab" to "Tab", "⌫" to "BackSpace", "⏎" to "Return", "Del" to "Delete",
    "←" to "Left", "↑" to "Up", "↓" to "Down", "→" to "Right", "Home" to "Home", "End" to "End",
    "PgUp" to "Page_Up", "PgDn" to "Page_Down", "Space" to "space",
) + (1..12).map { "F$it" to "F$it" }

/** Live typing into the PC plus a row of special keys with sticky modifiers. */
@Composable
fun KeyInput(modifier: Modifier = Modifier, autoFocus: Boolean = false) {
    val haptic = LocalHapticFeedback.current
    val mods = remember { mutableStateListOf<String>() }
    var tf by remember { mutableStateOf(TextFieldValue("")) }
    val focus = remember { FocusRequester() }

    fun sendKey(k: String) {
        Helm.key(k, mods.toList())
        mods.clear()
        haptic.tick()
    }

    Column(modifier) {
        LazyRow(horizontalArrangement = Arrangement.spacedBy(6.dp), verticalAlignment = Alignment.CenterVertically,
            contentPadding = PaddingValues(bottom = 6.dp)) {
            items(MODS) { (label, sym) ->
                FilterChip(sym in mods, { if (sym in mods) mods.remove(sym) else mods.add(sym); haptic.tick() },
                    label = { Text(label) })
            }
            items(KEYS) { (label, sym) ->
                Surface(color = CardHi, shape = RoundedCornerShape(8.dp), onClick = { sendKey(sym) }) {
                    Box(Modifier.padding(horizontal = 12.dp).height(32.dp), contentAlignment = Alignment.Center) {
                        Text(label, fontSize = 13.sp)
                    }
                }
            }
        }
        OutlinedTextField(
            value = tf,
            onValueChange = { new ->
                val old = tf.text
                val n = new.text
                var p = 0
                while (p < old.length && p < n.length && old[p] == n[p]) p++
                val deleted = old.length - p
                val inserted = n.substring(p)
                if (mods.isNotEmpty() && inserted.isNotEmpty()) {
                    inserted.forEach { Helm.key(it.toString(), mods.toList()) }
                    mods.clear()
                } else {
                    repeat(deleted) { Helm.key("BackSpace") }
                    if (inserted.isNotEmpty()) Helm.text(inserted)
                }
                tf = if (n.length > 100) TextFieldValue("") else new.copy(selection = TextRange(n.length))
            },
            placeholder = { Text("Type here to type on the PC") },
            singleLine = true,
            keyboardOptions = KeyboardOptions(
                capitalization = KeyboardCapitalization.None, autoCorrectEnabled = false, imeAction = ImeAction.Send
            ),
            keyboardActions = KeyboardActions(onSend = { sendKey("Return"); tf = TextFieldValue("") }),
            trailingIcon = {
                TextButton(onClick = { sendKey("Return"); tf = TextFieldValue("") }) { Text("Enter") }
            },
            modifier = Modifier.fillMaxWidth().focusRequester(focus).onPreviewKeyEvent {
                if (it.type == KeyEventType.KeyDown && it.key == Key.Backspace && tf.text.isEmpty()) {
                    Helm.key("BackSpace"); true
                } else false
            }
        )
    }
    if (autoFocus) {
        LaunchedEffect(Unit) { runCatching { focus.requestFocus() } }
    }
}


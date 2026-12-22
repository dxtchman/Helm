package com.andy.helm.ui

import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.input.pointer.PointerEvent
import androidx.compose.ui.input.pointer.pointerInput
import kotlin.math.abs
import kotlin.math.max

/** Callbacks for [touchGestures]. [held] is true for a tap-then-drag (drag with the button held). */
interface TouchHandler {
    fun onTap(pos: Offset, fingers: Int) {}
    fun onLongPress(pos: Offset) {}
    fun onDragStart(pos: Offset, fingers: Int, held: Boolean) {}
    fun onDrag(delta: Offset, fingers: Int, pos: Offset, held: Boolean) {}
    fun onPinch(zoom: Float, centroid: Offset) {}
    fun onDragEnd(fingers: Int, held: Boolean, total: Offset) {}
}

/**
 * One gesture detector for the touchpad and the screen view: taps with 1-3 fingers,
 * long press, 1-3 finger drags, pinch, and tap-then-drag.
 */
fun Modifier.touchGestures(handler: TouchHandler): Modifier = pointerInput(handler) {
    val slop = viewConfiguration.touchSlop
    var lastTapUp = 0L
    var lastTapPos = Offset.Zero
    awaitEachGesture {
        val down = awaitFirstDown(requireUnconsumed = false)
        val start = down.uptimeMillis
        val held = start - lastTapUp < 280 && (down.position - lastTapPos).getDistance() < slop * 4
        var maxFingers = 1
        var moved = false
        var dragging = false
        var longPressed = false
        var dragFingers = 1
        var lastCount = 1
        var prevCentroid = down.position
        var prevSpread = 0f
        var spreadAtChange = 0f
        var total = Offset.Zero
        var preSteps = 0
        var wentUp = false
        down.consume()

        while (true) {
            val canLongPress = !moved && !longPressed && maxFingers == 1 && !held
            val event: PointerEvent? = if (canLongPress) withTimeoutOrNull(450) { awaitPointerEvent() } else awaitPointerEvent()
            if (event == null) {
                longPressed = true
                handler.onLongPress(down.position)
                continue
            }
            val pressed = event.changes.filter { it.pressed }
            if (pressed.isEmpty()) {
                val up = event.changes.maxOf { it.uptimeMillis }
                if (dragging) {
                    handler.onDragEnd(dragFingers, held, total)
                } else if (!moved && !longPressed && up - start < 350) {
                    handler.onTap(down.position, maxFingers)
                    wentUp = maxFingers == 1
                }
                if (wentUp && !held) {
                    lastTapUp = up
                    lastTapPos = down.position
                } else {
                    lastTapUp = 0L
                }
                event.changes.forEach { it.consume() }
                break
            }
            val count = pressed.size
            maxFingers = max(maxFingers, count)
            var sum = Offset.Zero
            pressed.forEach { sum += it.position }
            val centroid = sum / count.toFloat()
            val spread = if (count >= 2) pressed.map { (it.position - centroid).getDistance() }.average().toFloat() else 0f

            if (count != lastCount) {
                lastCount = count
                prevCentroid = centroid
                prevSpread = spread
                spreadAtChange = spread
                event.changes.forEach { it.consume() }
                continue
            }
            val delta = centroid - prevCentroid
            total += delta
            if (!moved && (total.getDistance() > slop || (count >= 2 && abs(spread - spreadAtChange) > slop))) {
                moved = true
            }
            if (moved) {
                if (!dragging) {
                    dragging = true
                    dragFingers = count
                    handler.onDragStart(centroid, count, held)
                    // Replay the movement made while still inside the touch slop, at the pace it
                    // was made, so the pointer doesn't lag behind the finger at the start.
                    val pre = total - delta
                    if (preSteps > 0 && pre.getDistance() > 0f) {
                        val step = pre / preSteps.toFloat()
                        repeat(preSteps) { handler.onDrag(step, count, centroid, held) }
                    }
                }
                handler.onDrag(delta, count, centroid, held)
                if (count >= 2 && prevSpread > 1f && spread > 1f) handler.onPinch(spread / prevSpread, centroid)
            }
            if (!moved) preSteps++
            prevCentroid = centroid
            prevSpread = spread
            event.changes.forEach { it.consume() }
        }
    }
}

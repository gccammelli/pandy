// SPDX-License-Identifier: MIT
// Copyright (c) Giancarlo Cammelli
package io.github.gccammelli.pandy.studio.ui

import io.github.gccammelli.pandy.ui.*

import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.input.key.key
import androidx.compose.ui.input.key.onPreviewKeyEvent
import androidx.compose.ui.input.pointer.AwaitPointerEventScope
import androidx.compose.ui.input.pointer.PointerEventPass
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.semantics.clearAndSetSemantics

fun Modifier.graphicsLayerRotate(degrees: Float) = graphicsLayer { rotationZ = degrees }

/** The keys that press a button. */
private val pressing = setOf(Key.Enter, Key.NumPadEnter, Key.Spacebar, Key.DirectionCenter)

/**
 * While [locked], everything inside is dimmed (unless not [dimmed]: a lock too short to be seen) and its buttons can't be pressed: not by touch, a keyboard or a screen
 * reader. Other keys still move the focus on, to a way out; a slider inside has to ignore them itself.
 */
fun Modifier.locked(locked: Boolean, dimmed: Boolean = true) = if (!locked) this else alpha(if (dimmed) .4f else 1f).clearAndSetSemantics {}
    .onPreviewKeyEvent { it.key in pressing }
    .pointerInput(Unit) { awaitPointerEventScope { consumeEverything() } }

/** Takes every touch before anything inside sees it. */
private suspend fun AwaitPointerEventScope.consumeEverything() {
    while (true) {
        val event = awaitPointerEvent(PointerEventPass.Initial)
        event.changes.forEach { it.consume() }
    }
}

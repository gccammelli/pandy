// SPDX-License-Identifier: MIT
// Copyright (c) Giancarlo Cammelli
package io.github.gccammelli.pandy.studio.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawingPadding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.runtime.withFrameNanos
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.clip
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import io.github.gccammelli.pandy.ui.*
import kotlinx.coroutines.delay

/** What Studio is busy with, how far it is ([progress]) and the way out; [onCancel]: null when there is none any more. */
@Composable
internal fun BusyCard(title: String, detail: String, modifier: Modifier = Modifier, onCancel: (() -> Unit)?, progress: @Composable () -> Unit) =
    Column(modifier.width(260.dp).clip(RoundedCornerShape(16.dp)).background(C.Card).padding(20.dp), horizontalAlignment = Alignment.CenterHorizontally) {
        T(title, 17.sp, weight = FontWeight.Medium); Gap(4.dp); T(detail, 13.sp, C.Sub, maxLines = 2); Gap(14.dp)
        progress(); Gap(14.dp)
        // Its place stays, so the card doesn't jump.
        T("Cancel", 14.sp, C.Accent, FontWeight.Medium, (if (onCancel != null) Modifier.clickable(onClick = onCancel) else Modifier.alpha(0f).clearAndSetSemantics {}).padding(8.dp))
    }

/** How long a file may take to open before the screen says so: most open sooner, and a card that only flashes is noise. */
private const val OPENING_SHOWS_AFTER = 300L

/** [content], locked and its sheets closed while the file [name] is being opened (null: none is), with a card over it when that takes a moment. */
@Composable
internal fun OpeningOverlay(name: String?, onCancel: () -> Unit, content: @Composable () -> Unit) {
    var slow by remember { mutableStateOf(false) }
    LaunchedEffect(name != null) { slow = false; if (name != null) { delay(OPENING_SHOWS_AFTER); slow = true } }
    Box(Modifier.fillMaxSize()) {
        Box(Modifier.fillMaxSize().locked(name != null, dimmed = slow)) { CompositionLocalProvider(LocalScreenLocked provides (name != null), content = content) }
        if (name != null && slow) Box(Modifier.fillMaxSize().safeDrawingPadding(), contentAlignment = Alignment.Center) {
            val adding = StudioSession.adding
            DisposableEffect(Unit) { StudioSession.cardShows = true; onDispose { StudioSession.cardShows = false } }
            // The frame after the one that was made without Cancel begins once that one has been drawn.
            LaunchedEffect(adding) { if (adding != null) { repeat(2) { withFrameNanos {} }; adding.complete(Unit) } }
            BusyCard(if (adding != null) "Adding to the plate" else "Opening", name, onCancel = onCancel.takeIf { adding == null }) { CircularProgressIndicator(Modifier.size(28.dp), color = C.Accent, strokeWidth = 3.dp) }
        }
    }
}

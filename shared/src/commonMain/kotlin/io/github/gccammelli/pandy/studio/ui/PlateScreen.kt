// SPDX-License-Identifier: MIT
// Copyright (c) Giancarlo Cammelli
package io.github.gccammelli.pandy.studio.ui

import io.github.gccammelli.pandy.ui.*

import androidx.compose.animation.AnimatedVisibility
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.RotateLeft
import androidx.compose.material.icons.automirrored.filled.RotateRight
import androidx.compose.material.icons.filled.*
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Icon
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.RangeSlider
import androidx.compose.material3.Slider
import androidx.compose.material3.SliderDefaults
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import io.github.gccammelli.pandy.studio.LocalPlatform
import io.github.gccammelli.pandy.studio.gcode.Feature
import io.github.gccammelli.pandy.studio.model.Axis
import io.github.gccammelli.pandy.studio.model.Vec3
import io.github.gccammelli.pandy.studio.slicer.Setting
import io.github.gccammelli.pandy.studio.slicer.SliceJob
import io.github.gccammelli.pandy.studio.studio.PlateObject
import io.github.gccammelli.pandy.studio.studio.SliceState
import io.github.gccammelli.pandy.studio.studio.Studio
import io.github.gccammelli.pandy.studio.studio.ViewMode
import io.github.gccammelli.pandy.studio.studio.Viewport
import kotlinx.coroutines.launch

fun hexColor(s: String): Color = Color(0xFF000000 or (s.removePrefix("#").take(6).toLongOrNull(16) ?: 0xE0409C))

/** The plate editor. [p]: the connected printer, whose loaded spools the filament sheet offers. Without a default, so it can't be left out unseen. */
@Composable
fun PlateScreen(studio: Studio, nav: StudioNav, p: io.github.gccammelli.pandy.Printer?) {
    val scene = studio.scene
    val platform = LocalPlatform.current
    val scope = rememberCoroutineScope()
    var sheet by remember { mutableStateOf<String?>(null) }
    var filamentSlot by remember { mutableIntStateOf(0) }
    val state = studio.state
    // The slicer works on the plate as it was when Slice was tapped: nothing on it changes until it is done or cancelled.
    val slicing = state is SliceState.Running
    Column(Modifier.fillMaxSize().background(C.Bg)) {
        // Top bar: back, Prepare/Preview, Slice.
        Box(Modifier.fillMaxWidth().background(C.Card).statusBarsPadding().height(56.dp)) {
            BackChevron({ nav.back() }, Modifier.align(Alignment.CenterStart))
            Segmented(listOf("Prepare", "Preview"), if (scene.mode == ViewMode.PREVIEW) 1 else 0, Modifier.align(Alignment.Center),
                enabled = listOf(true, scene.preview != null)) { scene.mode = if (it == 1) ViewMode.PREVIEW else ViewMode.PREPARE; scene.touch() }
            Box(Modifier.align(Alignment.CenterEnd).padding(end = 12.dp)) {
                val canSlice = studio.canSlice && state !is SliceState.Running && scene.outside().isEmpty() && studio.sequenceProblems().isEmpty()
                Box(Modifier.height(36.dp).clip(RoundedCornerShape(18.dp)).background(if (canSlice) C.Accent else C.Track)
                    .clickable(enabled = canSlice) { studio.slice() }.padding(horizontal = 18.dp), contentAlignment = Alignment.Center) {
                    T("Slice", 15.sp, if (canSlice) C.OnAccent else C.Sub, FontWeight.Medium)
                }
            }
        }
        // Printer, nozzles, process and filaments.
        Row(Modifier.fillMaxWidth().background(C.Card).locked(slicing).horizontalScroll(rememberScrollState()).padding(horizontal = 12.dp, vertical = 8.dp),
            horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically) {
            Chip(Icons.Default.Print, printerLabel(studio) ?: "Printer") { sheet = "printer" }
            Chip(Icons.Default.Adjust, nozzleLabel(studio) ?: "Nozzle") { sheet = "nozzle" }
            Chip(Icons.Default.Layers, studio.process?.name?.substringBefore(" @") ?: "Process") { sheet = "process" }
            studio.filaments.forEachIndexed { i, (f, color) ->
                Row(Modifier.height(34.dp).clip(RoundedCornerShape(17.dp)).background(C.Fill).clickable { filamentSlot = i; sheet = "filament" }.padding(horizontal = 10.dp),
                    verticalAlignment = Alignment.CenterVertically) {
                    FilamentDot(i, color, 18.dp)
                    Spacer(Modifier.width(6.dp)); T(studio.filamentPreset(i)?.name?.let { if (it.length > 18) it.take(17) + "…" else it } ?: f.string("filament_type") ?: f.name.substringBefore(" @"), 13.sp)
                    if (studio.filamentUnsaved(i)) { Spacer(Modifier.width(6.dp)); Box(Modifier.size(8.dp).clip(CircleShape).background(C.Orange).semantics { contentDescription = "Changed settings" }) }
                }
            }
            if (studio.filaments.isNotEmpty() && studio.filaments.size < SliceJob.MAX_FILAMENTS)
                Chip(Icons.Default.Add, "Filament") { filamentSlot = studio.filaments.size; sheet = "filament" }
            Chip(Icons.Default.GridView, studio.plate.shortLabel) { sheet = "plate" }
        }
        Box(Modifier.weight(1f).fillMaxWidth()) {
            Viewport(scene, ThemeMode.dark, Modifier.fillMaxSize(), locked = slicing, onMoved = { studio.invalidate() })
            if (scene.objects.isEmpty()) Column(Modifier.align(Alignment.Center), horizontalAlignment = Alignment.CenterHorizontally) {
                T("The plate is empty", 16.sp, C.Sub); Gap(8.dp)
                OutlineButton("Add a model", C.Accent, Modifier.width(200.dp)) {
                    scope.launch { pickModels(platform, studio) }
                }
            }
            val out = scene.outside()
            val sequence = studio.sequenceProblems()
            if (scene.mode == ViewMode.PREVIEW && scene.preview != null) LayerRail(studio, Modifier.align(Alignment.CenterEnd))
            PlateStrip(studio, Modifier.align(Alignment.BottomStart).locked(slicing))
            // One under the other: a notice must not hide why the plate can't be sliced.
            Column(Modifier.align(Alignment.TopCenter), horizontalAlignment = Alignment.CenterHorizontally) {
                if (out.isNotEmpty() && scene.mode == ViewMode.PREPARE) Banner("${out.size} object${if (out.size > 1) "s are" else " is"} outside the printable area", C.Red, Modifier)
                else if (sequence.isNotEmpty() && scene.mode == ViewMode.PREPARE) Banner("Printing one object after another: " + sequence.first() +
                    (if (sequence.size > 1) " (and ${sequence.size - 1} more)" else "") + " Arrange spaces them out and prints the tallest last.", C.Red, Modifier)
                studio.notice?.let { Banner(it, C.Orange, Modifier) { studio.notice = null } }
                StudioSession.notice?.let { Banner(it, C.Red, Modifier) { StudioSession.notice = null } }
                when (state) {
                    is SliceState.Failed -> if (state.pluginUpdate) Column(Modifier.padding(12.dp)) {
                        // The plugin is too old for this slice: the update is right here.
                        UpdateSlicer(state.message, onClose = { studio.state = SliceState.Idle })
                    } else Banner(state.message, C.Red, Modifier) { studio.state = SliceState.Idle }
                    else -> {}
                }
            }
        }
        // Bottom panel.
        Column(Modifier.fillMaxWidth().clip(RoundedCornerShape(topStart = 18.dp, topEnd = 18.dp)).background(C.Card).navigationBarsPadding().locked(slicing)) {
            if (scene.mode == ViewMode.PREVIEW && state is SliceState.Done) PreviewPanel(studio, state)
            else {
                val sel = scene.selection
                if (sel != null) ObjectPanel(studio, sel) else PlatePanel(studio, nav) { scope.launch { pickModels(platform, studio) } }
            }
        }
    }
    // Over the whole screen: on a small phone held sideways the 3D view has no room for it, and Cancel is the only way out.
    if (state is SliceState.Running) {
        Box(Modifier.fillMaxSize().safeDrawingPadding(), contentAlignment = Alignment.Center) {
            SlicingCard(state, Modifier) { studio.cancel() }
        }
    }
    studio.orienter.busy?.let {
        Box(Modifier.fillMaxSize().safeDrawingPadding(), contentAlignment = Alignment.Center) { Working(it, Modifier) { studio.orienter.cancel() } }
    }
    when (sheet) {
        "printer" -> PrinterSheet(studio) { sheet = null }
        "nozzle" -> NozzleSheet(studio) { sheet = null }
        "process" -> ProcessSheet(studio) { sheet = null }
        "plate" -> PlateSheet(studio) { sheet = null }
        "filament" -> FilamentSheet(studio, filamentSlot, p, onSettings = { nav.go(StudioScreen.Filament(filamentSlot)) }) { sheet = null }
    }
}

/** Filament [slot]'s number on its colour. */
@Composable
private fun FilamentDot(slot: Int, color: String, size: Dp, selected: Boolean = false) =
    Box(Modifier.size(size).clip(CircleShape).background(hexColor(color)).border(if (selected) 3.dp else 1.dp, if (selected) C.Accent else C.Line, CircleShape), contentAlignment = Alignment.Center) {
        T("${slot + 1}", if (size > 24.dp) 13.sp else 10.sp, if (hexColor(color).luminance() > .6f) Color.Black else Color.White, FontWeight.Bold)
    }

private fun Color.luminance() = .299f * red + .587f * green + .114f * blue

@Composable
fun Segmented(items: List<String>, selected: Int, modifier: Modifier = Modifier, enabled: List<Boolean> = items.map { true }, onSelect: (Int) -> Unit) =
    Row(modifier.clip(RoundedCornerShape(10.dp)).background(C.Fill).padding(3.dp)) {
        items.forEachIndexed { i, s ->
            Box(Modifier.clip(RoundedCornerShape(8.dp)).background(if (i == selected) C.Card else Color.Transparent)
                .clickable(enabled = enabled[i]) { onSelect(i) }.padding(horizontal = 14.dp, vertical = 6.dp)) {
                T(s, 14.sp, if (!enabled[i]) C.Faint else if (i == selected) C.Text else C.Sub, if (i == selected) FontWeight.Medium else FontWeight.Normal)
            }
        }
    }

@Composable
fun Chip(icon: ImageVector?, text: String, selected: Boolean = false, onClick: () -> Unit) =
    Row(Modifier.height(34.dp).clip(RoundedCornerShape(17.dp)).background(if (selected) C.AccentBg else C.Fill).clickable(onClick = onClick).padding(horizontal = 12.dp),
        verticalAlignment = Alignment.CenterVertically) {
        if (icon != null) { Icon(icon, null, Modifier.size(16.dp), tint = if (selected) C.Accent else C.Sub); Spacer(Modifier.width(6.dp)) }
        T(text, 13.sp, if (selected) C.Accent else C.Text, maxLines = 1)
    }

@Composable
private fun Banner(text: String, color: Color, modifier: Modifier, onClose: (() -> Unit)? = null) =
    Row(modifier.padding(12.dp).clip(RoundedCornerShape(12.dp)).background(C.Card).border(1.dp, color.copy(alpha = .5f), RoundedCornerShape(12.dp))
        .padding(horizontal = 14.dp, vertical = 10.dp), verticalAlignment = Alignment.CenterVertically) {
        Icon(Icons.Default.ErrorOutline, null, Modifier.size(18.dp), tint = color); Spacer(Modifier.width(8.dp))
        T(text, 13.sp, C.Text, modifier = Modifier.weight(1f, fill = false), lh = 17.sp)
        if (onClose != null) { Spacer(Modifier.width(8.dp)); Icon(Icons.Default.Close, "Dismiss", Modifier.size(18.dp).clickable(onClick = onClose), tint = C.Sub) }
    }

@Composable
private fun SlicingCard(state: SliceState.Running, modifier: Modifier, onCancel: () -> Unit) =
    BusyCard("Slicing", state.status, modifier, onCancel) { Bar(state.progress ?: .1f, C.Accent) }

/** Says what is being worked out, once that has taken a moment: most of it is done before anyone could read it. */
@Composable
internal fun Working(what: String, modifier: Modifier, onCancel: () -> Unit) {
    var slow by remember(what) { mutableStateOf(false) }
    LaunchedEffect(what) { kotlinx.coroutines.delay(300); slow = true }
    if (slow) BusyCard(what, "A big model takes a while", modifier, onCancel) { CircularProgressIndicator(Modifier.size(28.dp), color = C.Accent, strokeWidth = 3.dp) }
}

@Composable
private fun ToolButton(icon: ImageVector, label: String, tint: Color = C.Text, enabled: Boolean = true, onClick: () -> Unit) =
    Column(Modifier.clip(RoundedCornerShape(12.dp)).clickable(enabled = enabled, onClick = onClick).padding(horizontal = 10.dp, vertical = 8.dp).widthIn(min = 56.dp),
        horizontalAlignment = Alignment.CenterHorizontally) {
        Box(Modifier.size(40.dp).clip(CircleShape).background(C.Fill), contentAlignment = Alignment.Center) { Icon(icon, label, Modifier.size(20.dp), tint = if (enabled) tint else C.Faint) }
        Gap(4.dp); T(label, 11.sp, if (enabled) C.Sub else C.Faint, maxLines = 1)
    }

/** The project's plates, as Bambu Studio lines them up beside the bed: one to edit and slice at a time. */
@Composable
private fun PlateStrip(studio: Studio, modifier: Modifier) {
    val scene = studio.scene
    Row(modifier.fillMaxWidth().horizontalScroll(rememberScrollState()).padding(horizontal = 12.dp, vertical = 10.dp),
        horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically) {
        scene.plates.forEachIndexed { i, _ -> Chip(null, "Plate ${i + 1}", i == scene.current) { studio.selectPlate(i) } }
        Chip(Icons.Default.Add, "Plate") { studio.addPlate() }
    }
}

@Composable
private fun PlatePanel(studio: Studio, nav: StudioNav, onAdd: () -> Unit) {
    val scene = studio.scene
    var confirmDelete by remember { mutableStateOf(false) }
    Column(Modifier.padding(top = 10.dp, bottom = 6.dp)) {
        if (scene.plates.size > 1) Row(Modifier.fillMaxWidth().padding(start = 16.dp, end = 12.dp, bottom = 4.dp), verticalAlignment = Alignment.CenterVertically) {
            T("Plate ${scene.current + 1} of ${scene.plates.size}", 15.sp, weight = FontWeight.Medium)
            val name = scene.plates[scene.current].name
            T(if (name.isNotBlank()) "  ·  $name" else "", 14.sp, C.Sub, modifier = Modifier.weight(1f), maxLines = 1)
            Icon(Icons.Default.Delete, "Delete plate", Modifier.size(22.dp).clickable {
                if (scene.objects.isEmpty()) studio.removePlate(scene.current) else confirmDelete = true
            }, tint = C.Red)
        }
        QuickSettings(studio, nav)
        Row(Modifier.fillMaxWidth().padding(horizontal = 8.dp).horizontalScroll(rememberScrollState()), horizontalArrangement = Arrangement.SpaceEvenly) {
            ToolButton(Icons.Default.Add, "Add", C.Accent, onClick = onAdd)
            ToolButton(Icons.Default.GridView, "Arrange", enabled = studio.scene.objects.isNotEmpty()) { studio.arrange() }
            ToolButton(Icons.Default.AutoFixHigh, "Auto orient", enabled = studio.scene.objects.isNotEmpty()) { studio.orienter.auto() }
            ToolButton(Icons.Default.Tune, "Settings") { nav.go(StudioScreen.Settings()) }
            ToolButton(Icons.Default.DeleteSweep, "Clear", C.Red, enabled = studio.scene.objects.isNotEmpty()) { studio.scene.objects.clear(); studio.scene.selected = null; studio.scene.touch(); studio.invalidate() }
        }
    }
    if (confirmDelete) Sheet({ confirmDelete = false }, "Delete plate ${scene.current + 1}?", confirm = "Delete", onConfirm = {
        confirmDelete = false; studio.removePlate(scene.current)
    }) {
        T("Its ${scene.objects.size} object${if (scene.objects.size == 1) "" else "s"} go${if (scene.objects.size == 1) "es" else ""} with it.", 15.sp, C.Sub)
    }
}

@Composable
private fun MovePlateSheet(studio: Studio, o: PlateObject, onDismiss: () -> Unit) = Sheet(onDismiss, "Move to plate", confirm = null) {
    val scene = studio.scene
    val targets = scene.plates.mapIndexedNotNull { i, plate ->
        if (i == scene.current) null else Triple(i, "Plate ${i + 1}", plate.name.ifBlank { "${plate.objects.size} object${if (plate.objects.size == 1) "" else "s"}" })
    } + Triple(scene.plates.size, "New plate", "")
    targets.forEach { (target, title, detail) ->
        Row(Modifier.fillMaxWidth().clip(RoundedCornerShape(10.dp)).clickable { studio.moveToPlate(o.id, target); onDismiss() }.padding(vertical = 14.dp, horizontal = 4.dp),
            verticalAlignment = Alignment.CenterVertically) {
            T(title, 16.sp); if (detail.isNotEmpty()) T("  ·  $detail", 14.sp, C.Sub, modifier = Modifier.weight(1f), maxLines = 1)
        }
    }
}

/** The settings people change most, as Bambu Handy's print options and Bambu Studio's basic mode show them. */
@Composable
private fun QuickSettings(studio: Studio, nav: StudioNav) {
    var editing by remember { mutableStateOf<String?>(null) }
    Row(Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()).padding(horizontal = 12.dp, vertical = 4.dp), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        val support = studio.value("enable_support")?.first == "1"
        Chip(Icons.Default.Foundation, if (support) "Supports: ${studio.schema?.get("support_type")?.labelOf(studio.value("support_type")?.first ?: "") ?: "on"}" else "No supports", support) {
            studio.set("enable_support", Setting.One(if (support) "0" else "1"))
        }
        Chip(Icons.Default.Grid4x4, "Infill ${studio.value("sparse_infill_density")?.first ?: "–"}", "sparse_infill_density" in studio.overrides) { editing = "sparse_infill_density" }
        Chip(Icons.Default.CropSquare, "Walls ${studio.value("wall_loops")?.first ?: "–"}", "wall_loops" in studio.overrides) { editing = "wall_loops" }
        val brim = studio.value("brim_type")?.first ?: "auto_brim"
        Chip(Icons.Default.BorderOuter, "Brim: ${studio.schema?.get("brim_type")?.labelOf(brim) ?: brim}", "brim_type" in studio.overrides) { editing = "brim_type" }
        Chip(Icons.Default.Tune, "All settings${if (studio.overrides.isNotEmpty()) " · ${studio.overrides.size} changed" else ""}", studio.overrides.isNotEmpty()) { nav.go(StudioScreen.Settings()) }
    }
    editing?.let { key -> OptionSheet(studio, key) { editing = null } }
}

@Composable
private fun ObjectPanel(studio: Studio, o: PlateObject) {
    val scene = studio.scene
    var moving by remember { mutableStateOf(false) }
    var layering by remember { mutableStateOf(false) }
    var turning by remember(o.id) { mutableStateOf(false) }
    fun changed() { scene.touch(); studio.invalidate() }
    fun scaleTo(percent: Float) {
        if (studio.state is SliceState.Running) return // a finger already on the slider when the plate locked, or an arrow key
        val k = percent / 100f
        o.scale = Vec3(k, k, k)
        changed()
    }
    Column(Modifier.padding(horizontal = 16.dp, vertical = 10.dp)) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Column(Modifier.weight(1f)) {
                T(o.name, 16.sp, weight = FontWeight.Medium, maxLines = 1)
                val s = o.worldBounds().size
                T("${s.x.fmt()} × ${s.y.fmt()} × ${s.z.fmt()} mm", 13.sp, C.Sub)
            }
            Spacer(Modifier.width(8.dp))
            Chip(Icons.Default.Layers, layersLabel(o.layers), !o.layers.isUniform) { layering = true }
            Spacer(Modifier.width(8.dp))
            Chip(Icons.Default.SwapHoriz, "Plate ${scene.current + 1}") { moving = true }
            Spacer(Modifier.width(10.dp))
            Icon(Icons.Default.Close, "Deselect", Modifier.size(22.dp).clickable { scene.selected = null; scene.touch() }, tint = C.Sub)
        }
        if (scene.offeredSides != null) {
            Row(Modifier.fillMaxWidth().padding(vertical = 14.dp), verticalAlignment = Alignment.CenterVertically) {
                T("Tap the blue side that should lie on the plate. Turn the view with one finger to see the others.", 14.sp, C.Sub, modifier = Modifier.weight(1f), lh = 19.sp)
                T("Cancel", 15.sp, C.Accent, FontWeight.Medium, Modifier.clickable { studio.orienter.cancel() }.padding(10.dp))
            }
            return@Column
        }
        if (turning) { TurnPanel(studio, o) { turning = false }; return@Column }
        if (studio.filaments.size > 1) {
            Gap(8.dp)
            Row(verticalAlignment = Alignment.CenterVertically) {
                T("Filament", 13.sp, C.Sub, modifier = Modifier.width(60.dp))
                Row(Modifier.weight(1f).horizontalScroll(rememberScrollState()), horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                    studio.filaments.forEachIndexed { i, (f, color) ->
                        Box(Modifier.clip(CircleShape).clickable { studio.chooseFilament(o.id, i) }.padding(4.dp).semantics {
                            contentDescription = "Filament ${i + 1}, ${f.string("filament_type") ?: f.name.substringBefore(" @")}"; selected = o.filament == i
                        }) { FilamentDot(i, color, 32.dp, o.filament == i) }
                    }
                }
            }
        }
        Gap(8.dp)
        Row(verticalAlignment = Alignment.CenterVertically) {
            T("Scale", 13.sp, C.Sub, modifier = Modifier.width(48.dp))
            val pct = o.scale.x * 100f
            Slider(
                value = pct,
                onValueChange = ::scaleTo,
                modifier = Modifier.weight(1f),
                valueRange = 10f..400f,
                colors = SliderDefaults.colors(thumbColor = C.Accent, activeTrackColor = C.Accent, inactiveTrackColor = C.Track),
            )
            T("${pct.toInt()}%", 13.sp, modifier = Modifier.width(44.dp))
        }
        Row(Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()), horizontalArrangement = Arrangement.SpaceBetween) {
            ToolButton(Icons.Default.ScreenRotation, "Rotate") { studio.orienter.cancel(); turning = true }
            ToolButton(Icons.Default.VerticalAlignBottom, "Lay on face") { studio.orienter.offerSides(o.id) }
            ToolButton(Icons.Default.AutoFixHigh, "Auto orient") { studio.orienter.auto(o.id) }
            ToolButton(Icons.Default.Restore, "Reset") { o.rotX = 0f; o.rotY = 0f; o.rotZ = 0f; o.scale = Vec3(1f, 1f, 1f); changed() }
            ToolButton(Icons.Default.ContentCopy, "Duplicate") { studio.duplicate(o.id) }
            ToolButton(Icons.Default.Delete, "Delete", C.Red) { scene.remove(o.id); studio.invalidate() }
        }
    }
    if (moving) MovePlateSheet(studio, o) { moving = false }
    if (layering) LayersSheet(studio, o) { layering = false }
}

/** Turns [o] about one of the bed's axes, from how it stood when the axis was chosen: with the slider, by quarter turns, or by a typed angle. */
@Composable
private fun TurnPanel(studio: Studio, o: PlateObject, onDone: () -> Unit) {
    var axis by remember { mutableStateOf(Axis.Z) }
    val from = remember(axis) { o.rotation }
    var angle by remember(axis) { mutableFloatStateOf(0f) }
    var typing by remember { mutableStateOf(false) }
    fun turnTo(degrees: Float) {
        if (studio.state is SliceState.Running) return // a finger already on the slider when the plate locked, or an arrow key
        angle = (if (degrees > 180f) degrees - 360f else if (degrees < -180f) degrees + 360f else degrees) + 0f // never "-0"
        studio.orienter.turn(o.id, axis, angle, from)
    }
    Gap(10.dp)
    Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
        T("Turn about", 13.sp, C.Sub); Spacer(Modifier.width(10.dp))
        Segmented(Axis.entries.map { it.name }, axis.ordinal) { axis = Axis.entries[it] }
        Spacer(Modifier.weight(1f))
        T("Done", 15.sp, C.Accent, FontWeight.Medium, Modifier.clickable(onClick = onDone).padding(10.dp))
    }
    Row(verticalAlignment = Alignment.CenterVertically) {
        Slider(angle, { turnTo(kotlin.math.round(it)) }, Modifier.weight(1f).semantics { contentDescription = "Angle" }, valueRange = -180f..180f,
            colors = SliderDefaults.colors(thumbColor = C.Accent, activeTrackColor = C.Accent, inactiveTrackColor = C.Track))
        Spacer(Modifier.width(8.dp))
        Box(Modifier.widthIn(min = 72.dp).clip(RoundedCornerShape(8.dp)).background(C.Fill).clickable { typing = true }.padding(horizontal = 10.dp, vertical = 8.dp), contentAlignment = Alignment.Center) {
            T("${angle.degrees()}°", 14.sp)
        }
    }
    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceEvenly) {
        // Up is counter-clockwise, as in the desktop slicers.
        ToolButton(Icons.AutoMirrored.Filled.RotateRight, "−90° $axis") { turnTo(angle - 90f) }
        ToolButton(Icons.AutoMirrored.Filled.RotateRight, "−45° $axis") { turnTo(angle - 45f) }
        ToolButton(Icons.AutoMirrored.Filled.RotateLeft, "+45° $axis") { turnTo(angle + 45f) }
        ToolButton(Icons.AutoMirrored.Filled.RotateLeft, "+90° $axis") { turnTo(angle + 90f) }
    }
    if (typing) AngleSheet(axis, angle, { typing = false }) { typing = false; turnTo(it) }
}

/** An angle without a needless ".0", to a tenth of a degree. */
private fun Float.degrees() = fmt(1).removeSuffix(".0")

@Composable
private fun AngleSheet(axis: Axis, angle: Float, onDismiss: () -> Unit, onAngle: (Float) -> Unit) {
    var text by remember { mutableStateOf(angle.degrees()) }
    // Many number keyboards have no minus, so the sign has a button; a comma is a decimal point in much of the world.
    val value = text.replace(',', '.').replace('−', '-').toFloatOrNull()?.takeIf { it in -360f..360f }
    fun set() { value?.let { onAngle(kotlin.math.round(it * 10) / 10) } }
    Sheet(onDismiss, "Turn about $axis", confirm = "Turn", confirmEnabled = value != null, onConfirm = ::set) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Box(Modifier.size(52.dp).clip(RoundedCornerShape(10.dp)).background(C.Fill).clickable { text = if (text.startsWith("-") || text.startsWith("−")) text.drop(1) else "-$text" }
                .semantics { contentDescription = "Turn the other way" }, contentAlignment = Alignment.Center) { T("±", 20.sp) }
            Spacer(Modifier.width(8.dp))
            OutlinedTextField(text, { t -> text = t.filter { it.isDigit() || it in "-−.," }.take(6) }, Modifier.weight(1f).testTag("angle"), singleLine = true, isError = value == null,
                trailingIcon = { T("°", 16.sp, C.Sub) },
                keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Decimal, imeAction = ImeAction.Done), keyboardActions = KeyboardActions(onDone = { set() }))
        }
        Gap(8.dp)
        T("From -360 to 360 degrees, counter-clockwise seen from ${when (axis) { Axis.X -> "the right"; Axis.Y -> "behind"; Axis.Z -> "above" }}.", 13.sp, C.Sub, lh = 18.sp)
    }
}

fun Float.fmt(d: Int = 1): String { val p = listOf(1f, 10f, 100f)[d.coerceIn(0, 2)]; val v = kotlin.math.round(this * p) / p; return if (d == 0) v.toInt().toString() else v.toString() }

@Composable
private fun LayerRail(studio: Studio, modifier: Modifier) {
    val scene = studio.scene
    val n = scene.preview?.layers?.size ?: return
    Column(modifier.padding(end = 6.dp).width(56.dp).fillMaxHeight(.8f).clip(RoundedCornerShape(16.dp)).background(C.Card.copy(alpha = .92f)).padding(vertical = 10.dp),
        horizontalAlignment = Alignment.CenterHorizontally) {
        T("${scene.layerHigh.coerceAtMost(n)}", 13.sp, weight = FontWeight.Medium)
        T("${scene.preview?.layers?.getOrNull(scene.layerHigh - 1)?.z?.fmt(2) ?: ""}", 10.sp, C.Sub)
        Box(Modifier.weight(1f).fillMaxWidth(), contentAlignment = Alignment.Center) {
            RangeSlider(scene.layerLow.toFloat()..scene.layerHigh.coerceAtMost(n).toFloat(), { r -> scene.layerLow = r.start.toInt().coerceAtLeast(1); scene.layerHigh = r.endInclusive.toInt() },
                Modifier.requiredWidth(260.dp).graphicsRotate(), valueRange = 1f..n.toFloat().coerceAtLeast(1.0001f),
                colors = SliderDefaults.colors(thumbColor = C.Accent, activeTrackColor = C.Accent, inactiveTrackColor = C.Track))
        }
        T("${scene.layerLow}", 13.sp, C.Sub)
    }
}

private fun Modifier.graphicsRotate() = this.then(Modifier.graphicsLayerRotate(-90f))

@Composable
private fun PreviewPanel(studio: Studio, done: SliceState.Done) {
    val ui = io.github.gccammelli.pandy.LocalPlatform.current
    var message by remember { mutableStateOf<String?>(null) }
    val st = done.gcode.stats
    Column(Modifier.padding(horizontal = 16.dp, vertical = 12.dp)) {
        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
            Stat("Print time", st.estimatedSeconds?.let(::duration) ?: "–")
            Stat("Filament", st.filamentGrams?.takeIf { it > 0f }?.let { "${it.fmt()} g" } ?: "–")
            Stat("Length", st.filamentLengthMm?.let { "${(it / 1000f).fmt(2)} m" } ?: "–")
            Stat("Layers", "${done.gcode.layers.size}")
        }
        Gap(10.dp)
        Row(Modifier.horizontalScroll(rememberScrollState()), horizontalArrangement = Arrangement.spacedBy(10.dp)) {
            val used = done.gcode.layers.flatMap { l -> l.features.toSet() }.toSet()
            Feature.entries.filter { it.ordinal.toByte() in used && it != Feature.TRAVEL }.forEach { f ->
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Box(Modifier.size(10.dp).clip(CircleShape).background(featureColor(f))); Spacer(Modifier.width(4.dp))
                    T(f.name.lowercase().replace('_', ' ').replaceFirstChar { it.uppercase() }, 12.sp, C.Sub)
                }
            }
        }
        if (done.warnings.isNotEmpty()) { Gap(8.dp); done.warnings.forEach { T(it, 13.sp, C.Red) } }
        SlicerWarnings(done.run.warnings)
        if (studio.value("enable_support")?.first == "1" && studio.value("support_type")?.first?.startsWith("tree") == true) {
            Gap(8.dp)
            T("Tree supports: the part matches Bambu Studio, but supports and the layers resting on them can differ slightly " +
                "from it (docs/equivalence).", 13.sp, C.Orange, lh = 17.sp)
        }
        Gap(12.dp)
        val name = "${studio.scene.objects.firstOrNull()?.name ?: "plate"}.gcode.3mf"
        Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
            // What Print hands over; null while the plate can't be printed.
            val print = done.run.sliced?.takeIf { done.warnings.isEmpty() }?.let { file ->
                val numbers = done.filaments?.map { it.id }
                studio.printer?.let { StudioPrint(file, name, it.name, studio.usedFilaments(numbers), done.nozzleVolumeTypes, done.run.warnings, studio.usedSpools(numbers),
                    done.filaments?.map { f -> f.nozzle }.orEmpty()) }
            }
            val ready = print != null
            Box(Modifier.weight(1f).height(48.dp).clip(RoundedCornerShape(24.dp)).background(if (ready) C.Accent else C.Track)
                .clickable(enabled = ready) { StudioSession.print = print },
                contentAlignment = Alignment.Center) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Icon(Icons.Default.Print, null, Modifier.size(18.dp), tint = if (ready) C.OnAccent else C.Sub); Spacer(Modifier.width(8.dp))
                    T("Print", 16.sp, if (ready) C.OnAccent else C.Sub, FontWeight.Medium)
                }
            }
            RoundIcon(Icons.Default.SaveAlt, "Save") {
                done.run.sliced?.let { bytes -> ui.saveFile(name, "application/octet-stream", bytes) { e -> if (e !is kotlinx.coroutines.CancellationException) message = e?.message ?: "Saved to Downloads." } }
            }
        }
        message?.let { Gap(6.dp); T(it, 13.sp, C.Sub) }
    }
}

@Composable
private fun RoundIcon(icon: ImageVector, label: String, onClick: () -> Unit) =
    Box(Modifier.size(48.dp).clip(CircleShape).background(C.Fill).clickable(onClick = onClick), contentAlignment = Alignment.Center) { Icon(icon, label, Modifier.size(20.dp), tint = C.Text) }

@Composable
private fun Stat(label: String, value: String) = Column {
    T(value, 17.sp, weight = FontWeight.Medium); T(label, 12.sp, C.Sub)
}

fun duration(s: Int) = if (s >= 3600) "${s / 3600}h ${(s % 3600) / 60}m" else "${s / 60}m ${s % 60}s"

fun featureColor(f: Feature): Color = hexColor(f.color)

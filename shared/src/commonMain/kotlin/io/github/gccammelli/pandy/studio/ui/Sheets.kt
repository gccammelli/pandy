// SPDX-License-Identifier: MIT
// Copyright (c) Giancarlo Cammelli
package io.github.gccammelli.pandy.studio.ui

import io.github.gccammelli.pandy.ui.*

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.KeyboardArrowRight
import androidx.compose.material.icons.filled.Check
import androidx.compose.material.icons.filled.Search
import androidx.compose.material3.Icon
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.semantics
import io.github.gccammelli.pandy.Printer
import io.github.gccammelli.pandy.colorHex
import io.github.gccammelli.pandy.nozzleFlowLabel
import io.github.gccammelli.pandy.studio.slicer.Preset
import io.github.gccammelli.pandy.studio.slicer.Setting
import io.github.gccammelli.pandy.studio.studio.BuildPlate
import io.github.gccammelli.pandy.studio.studio.Studio

/** The chosen printer without its nozzle ("X1 Carbon"), or null until the presets are loaded. */
internal fun printerLabel(studio: Studio): String? = studio.model?.displayName

/** The chosen printer's nozzle size, and its flow type unless Standard: "0.4 mm", "0.4 mm · HF left". */
internal fun nozzleLabel(studio: Studio): String? = studio.printer?.let { p ->
    "${p.nozzleDiameter} mm" + (nozzleFlowLabel(studio.nozzleVolumeTypes(), short = true)?.let { " · $it" } ?: "")
}

/** The printers of the engine in use, by product line. The nozzles are chosen in [NozzleSheet]. */
@Composable
fun PrinterSheet(studio: Studio, onDismiss: () -> Unit) = Sheet(onDismiss, "Printer", confirm = null) {
    Column(Modifier.heightIn(max = 520.dp).verticalScroll(rememberScrollState())) {
        studio.connectedModel?.let { name ->
            if (studio.connectedSupported) T("Connected: $name", 13.sp, C.Sub)
            else T("${studio.engine?.let { "${it.name} ${it.version}".trim() } ?: "This engine"} has no profile for the connected $name, " +
                "so a plate sliced here can't be printed on it.", 13.sp, C.Red, lh = 17.sp)
            Gap(12.dp)
        }
        studio.printers.groupBy { it.series }.forEach { (series, models) ->
            Choices(series, models, { it.displayName }, { it == studio.model }) { studio.chooseModel(it); onDismiss() }
        }
        Gap(8.dp)
    }
}

/** The chosen printer's nozzles: their size, and each one's flow type where the profile has a choice. */
@Composable
fun NozzleSheet(studio: Studio, onDismiss: () -> Unit) {
    val flows = studio.nozzleFlowOptions()
    Sheet(onDismiss, if (flows.size > 1) "Nozzles" else "Nozzle", confirm = "Done", onConfirm = onDismiss) {
        Column(Modifier.heightIn(max = 520.dp).verticalScroll(rememberScrollState())) {
            Choices(if (flows.size > 1) "Size of both nozzles" else "Size", studio.model?.nozzles.orEmpty(), { "${it.nozzleDiameter} mm" },
                { it == studio.printer }) { studio.chooseNozzle(it) }
            if (flows.any { it.size > 1 }) flows.forEachIndexed { i, types ->
                val title = when { flows.size == 1 -> "Type"; i == 0 -> "Left nozzle"; else -> "Right nozzle" }
                Choices(title, types, { it }, { it == studio.nozzleFlow().getOrNull(i) }) { studio.chooseNozzleFlow(i, it) }
            }
            studio.nozzleMismatch()?.let { T("The connected printer has $it. It won't print a plate sliced for other nozzles.", 13.sp, C.Red, lh = 17.sp) }
        }
    }
}

/** A titled group of chips, one of them chosen, wrapping onto as many lines as they need. */
@Composable
private fun <T> Choices(title: String, items: List<T>, label: (T) -> String, selected: (T) -> Boolean, onPick: (T) -> Unit) {
    T(title, 14.sp, C.Sub, FontWeight.Medium)
    Gap(8.dp)
    FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
        items.forEach { item -> Chip(null, label(item), selected(item)) { onPick(item) } }
    }
    Gap(16.dp)
}

@Composable
fun ProcessSheet(studio: Studio, onDismiss: () -> Unit) = Sheet(onDismiss, "Quality", confirm = null) {
    LazyColumn(Modifier.heightIn(max = 520.dp)) {
        items(studio.processes) { p ->
            val sel = studio.process?.name == p.name
            Row(Modifier.fillMaxWidth().clip(RoundedCornerShape(10.dp)).clickable { studio.chooseProcess(p); onDismiss() }.padding(vertical = 14.dp, horizontal = 4.dp),
                verticalAlignment = Alignment.CenterVertically) {
                Column(Modifier.weight(1f)) {
                    T(p.name.substringBefore(" @"), 16.sp, if (sel) C.Accent else C.Text, if (sel) FontWeight.Medium else FontWeight.Normal)
                    p.string("layer_height")?.let { T("Layer height $it mm", 13.sp, C.Sub) }
                }
                if (sel) Icon(Icons.Default.Check, null, tint = C.Accent)
            }
        }
    }
}

@Composable
fun PlateSheet(studio: Studio, onDismiss: () -> Unit) = Sheet(onDismiss, "Build plate", confirm = null) {
    LazyColumn(Modifier.heightIn(max = 520.dp)) {
        items(BuildPlate.values().toList()) { plate ->
            val sel = studio.plate == plate
            val incompatible = studio.incompatibleFilaments(plate)
            Row(Modifier.fillMaxWidth().clip(RoundedCornerShape(10.dp)).clickable { studio.choosePlate(plate); onDismiss() }.padding(vertical = 14.dp, horizontal = 4.dp),
                verticalAlignment = Alignment.CenterVertically) {
                Column(Modifier.weight(1f)) {
                    T(plate.slicerName, 16.sp, if (sel) C.Accent else C.Text, if (sel) FontWeight.Medium else FontWeight.Normal)
                    if (incompatible.isNotEmpty()) {
                        T("Not for ${incompatible.joinToString(", ") { it.string("filament_type") ?: it.name.substringBefore(" @") }}", 13.sp, C.Sub)
                    }
                }
                if (sel) Icon(Icons.Default.Check, null, tint = C.Accent)
            }
        }
    }
}

/** Bambu's filament colour swatches, as Bambu Studio's colour picker offers them. */
val SWATCHES = listOf("#FFFFFF", "#161616", "#898989", "#D3D3D3", "#C12E1F", "#F55A74", "#E0409C", "#AE006D", "#5E43B7", "#0A2989", "#0086D6",
    "#00AE42", "#164B35", "#C2E189", "#F4EE2A", "#FEC600", "#FF6A13", "#9D432C", "#8E8E8E", "#E4BD68")

/** A filament slot's colour and profile, and the way to its settings ([onSettings]). The user's own presets come before the slicer's; the spools loaded on the connected printer [p] come first, as in Bambu Studio. */
@Composable
fun FilamentSheet(studio: Studio, slot: Int, p: Printer? = null, onSettings: (() -> Unit)? = null, onDismiss: () -> Unit) {
    var query by remember { mutableStateOf("") }
    val current = studio.filaments.getOrNull(slot)
    // A new filament starts with a colour the others don't have, so the plate shows which object gets it.
    var color by remember { mutableStateOf(current?.second ?: SWATCHES.firstOrNull { s -> studio.filaments.none { it.second.equals(s, ignoreCase = true) } }) }
    var nozzle by remember { mutableStateOf(studio.chosenNozzle(slot)) }
    Sheet(onDismiss, "Filament ${slot + 1}", confirm = null) {
        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(6.dp)) {
            SWATCHES.take(10).forEach { s -> Swatch(s, color == s) { color = s; if (current != null) { studio.setColor(slot, s); nozzle = studio.chosenNozzle(slot) } } }
        }
        Gap(6.dp)
        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(6.dp)) {
            SWATCHES.drop(10).forEach { s -> Swatch(s, color == s) { color = s; if (current != null) { studio.setColor(slot, s); nozzle = studio.chosenNozzle(slot) } } }
        }
        if (studio.twoNozzles && (current == null || studio.filaments.size > 1)) {
            Gap(14.dp)
            Row(verticalAlignment = Alignment.CenterVertically) {
                T("Nozzle", 14.sp, C.Sub, modifier = Modifier.weight(1f))
                val sides = listOf(null, "left", "right")
                Segmented(listOf("Auto", "Left", "Right"), sides.indexOf(nozzle)) { nozzle = sides[it]; if (current != null) studio.chooseNozzle(slot, nozzle) }
            }
        }
        if (current != null && onSettings != null) {
            Gap(10.dp)
            Row(Modifier.fillMaxWidth().clip(RoundedCornerShape(10.dp)).clickable { onDismiss(); onSettings() }.padding(vertical = 10.dp), verticalAlignment = Alignment.CenterVertically) {
                Column(Modifier.weight(1f)) {
                    T("Filament settings", 15.sp, weight = FontWeight.Medium)
                    val changes = studio.changedFilamentSettings(slot).size
                    T((studio.filamentPreset(slot)?.name ?: current.first.name.substringBefore(" @")) + if (changes > 0) " · $changes changed" else "",
                        12.sp, if (changes > 0) C.Orange else C.Sub, maxLines = 1)
                }
                Icon(Icons.AutoMirrored.Filled.KeyboardArrowRight, null, Modifier.size(20.dp), tint = C.Faint)
            }
        }
        Gap(14.dp)
        SearchField(query, "Search filaments") { query = it }
        Gap(8.dp)
        val list = studio.filamentChoices.filter { query.isBlank() || it.name.contains(query, ignoreCase = true) }
        val all = p?.let { loadedFilaments(studio, it) }.orEmpty()
        val loaded = all.filter { f -> query.isBlank() || listOfNotNull(f.label, f.spool.name, f.spool.type, f.preset?.name).any { it.contains(query, ignoreCase = true) } }
        val from = studio.spoolOf(slot)?.takeIf { s -> all.any { it.source == s } }
        val own = studio.filamentPresets().filter { query.isBlank() || it.name.contains(query, ignoreCase = true) || it.base.contains(query, ignoreCase = true) }
        val chosen = studio.filamentPreset(slot)
        LazyColumn(Modifier.heightIn(max = 360.dp)) {
            if (p != null && loaded.isNotEmpty()) {
                item { T("Loaded on ${p.name}", 14.sp, C.Sub, FontWeight.Medium, Modifier.padding(top = 4.dp, bottom = 2.dp)) }
                items(loaded) { f ->
                    LoadedRow(studio, f, f.source == from) { preset -> studio.setFilament(slot, preset, colorHex(f.spool.color), f.source); if (f.source.nozzle == null) studio.chooseNozzle(slot, nozzle); onDismiss() } // a spool brings its own nozzle
                }
            } else if (p != null && query.isBlank()) spoolsHint(studio, p)?.let { hint ->
                item { T(hint, 13.sp, C.Sub, modifier = Modifier.padding(vertical = 6.dp), lh = 17.sp) }
            }
            if (own.isNotEmpty()) {
                item { T("Your presets", 14.sp, C.Sub, FontWeight.Medium, Modifier.padding(top = 12.dp, bottom = 2.dp)) }
                items(own) { preset ->
                    Row(Modifier.fillMaxWidth().clickable { studio.chooseFilamentPreset(slot, preset, color); if (current == null) studio.chooseNozzle(slot, nozzle); onDismiss() }.padding(vertical = 12.dp),
                        verticalAlignment = Alignment.CenterVertically) {
                        Column(Modifier.weight(1f)) {
                            T(preset.name, 15.sp, if (preset == chosen) C.Accent else C.Text, maxLines = 1)
                            T("Based on ${preset.base.substringBefore(" @")}", 12.sp, C.Sub, maxLines = 1)
                        }
                        if (preset == chosen) Icon(Icons.Default.Check, "Selected", tint = C.Accent)
                    }
                }
            }
            if (query.isBlank() && studio.otherFilamentPresets > 0) item {
                val n = studio.otherFilamentPresets
                T("$n more of your presets ${if (n == 1) "is" else "are"} for another printer or nozzle size.", 12.sp, C.Sub, modifier = Modifier.padding(vertical = 6.dp))
            }
            if (loaded.isNotEmpty() || own.isNotEmpty()) item { T("All filaments", 14.sp, C.Sub, FontWeight.Medium, Modifier.padding(top = 12.dp, bottom = 2.dp)) }
            items(list) { f ->
                val sel = from == null && chosen == null && current?.first?.name == f.name
                Row(Modifier.fillMaxWidth().clickable { studio.setFilament(slot, f, color ?: SWATCHES[6]); if (current == null) studio.chooseNozzle(slot, nozzle); onDismiss() }.padding(vertical = 12.dp),
                    verticalAlignment = Alignment.CenterVertically) {
                    Column(Modifier.weight(1f)) {
                        T(f.name.substringBefore(" @"), 15.sp, if (sel) C.Accent else C.Text)
                        T(listOfNotNull(f.string("filament_vendor"), f.string("filament_type"), f.string("nozzle_temperature")?.let { "$it °C" }).joinToString(" · "), 12.sp, C.Sub)
                    }
                    if (sel) Icon(Icons.Default.Check, null, tint = C.Accent)
                }
            }
        }
        if (current != null && studio.filaments.size > 1) {
            Gap(8.dp)
            T("Remove this filament", 15.sp, C.Red, FontWeight.Medium, Modifier.clickable { studio.removeFilament(slot); onDismiss() }.padding(vertical = 10.dp))
        }
        Gap(12.dp)
    }
}

/** One loaded spool: its colour, place and filament, and the profile it is sliced with when that isn't its own. */
@Composable
private fun LoadedRow(studio: Studio, f: LoadedFilament, selected: Boolean, onPick: (Preset) -> Unit) {
    val preset = f.preset
    Row(Modifier.fillMaxWidth().clip(RoundedCornerShape(10.dp)).clickable(enabled = preset != null) { preset?.let(onPick) }.padding(vertical = 8.dp),
        verticalAlignment = Alignment.CenterVertically) {
        SpoolDot(Color(f.spool.color), 28.dp)
        Spacer(Modifier.width(10.dp))
        T(f.label, 14.sp, if (preset == null) C.Faint else C.Text, FontWeight.Medium, Modifier.widthIn(min = 32.dp))
        Spacer(Modifier.width(8.dp))
        Column(Modifier.weight(1f)) {
            T(preset?.takeIf { f.exact }?.name?.substringBefore(" @") ?: f.spool.name.ifBlank { f.spool.type }, 15.sp,
                if (preset == null) C.Faint else if (selected) C.Accent else C.Text)
            when {
                preset == null -> T("${studio.engine?.name ?: "This engine"} has no ${f.spool.type} profile for this printer", 12.sp, C.Sub)
                f.exact -> T(listOfNotNull(f.spool.type, preset.string("nozzle_temperature")?.let { "$it °C" }).joinToString(" · "), 12.sp, C.Sub)
                else -> T("Sliced as ${preset.name.substringBefore(" @")}", 12.sp, C.Sub)
            }
        }
        if (selected) Icon(Icons.Default.Check, "Selected", tint = C.Accent)
    }
}

@Composable
private fun RowScope.Swatch(hex: String, selected: Boolean, onClick: () -> Unit) =
    Box(Modifier.weight(1f).aspectRatio(1f).clip(CircleShape).background(hexColor(hex)).border(if (selected) 3.dp else 1.dp, if (selected) C.Accent else C.Line, CircleShape)
        .clickable(onClick = onClick).semantics { contentDescription = "Colour $hex"; this.selected = selected })

@Composable
fun SearchField(value: String, hint: String, onChange: (String) -> Unit) =
    Row(Modifier.fillMaxWidth().height(42.dp).clip(RoundedCornerShape(21.dp)).background(C.Fill).padding(horizontal = 14.dp), verticalAlignment = Alignment.CenterVertically) {
        Icon(Icons.Default.Search, null, Modifier.size(18.dp), tint = C.Sub); Spacer(Modifier.width(8.dp))
        Box(Modifier.weight(1f)) {
            if (value.isEmpty()) T(hint, 15.sp, C.Faint)
            BasicTextField(value, onChange, singleLine = true, textStyle = TextStyle(fontSize = 15.sp, color = C.Text), cursorBrush = SolidColor(C.Accent), modifier = Modifier.fillMaxWidth())
        }
    }

/** Edits one option: a list of choices, a switch, or a number within Bambu's limits. */
@Composable
fun OptionSheet(studio: Studio, key: String, onDismiss: () -> Unit) = OptionSheet(remember(studio) { PrintSettings(studio) }, key, onDismiss)

@Composable
internal fun OptionSheet(settings: SettingsSource, key: String, onDismiss: () -> Unit) {
    val def = settings.option(key)
    val shown = settings.shown(key)
    val current = shown.firstOrNull()
    val title = def?.label ?: key
    when {
        def?.isEnum == true -> Sheet(onDismiss, title, confirm = null) {
            def.tooltip?.let { T(it, 13.sp, C.Sub, lh = 18.sp); Gap(8.dp) }
            LazyColumn(Modifier.heightIn(max = 460.dp)) {
                items(def.enum!!) { v ->
                    Radio(shown.singleOrNull() == v, def.labelOf(v)) { settings.set(key, v); onDismiss() }
                }
            }
            ResetRow(settings, key, onDismiss)
        }
        def?.isBool == true -> Sheet(onDismiss, title, confirm = null) {
            def.tooltip?.let { T(it, 13.sp, C.Sub, lh = 18.sp); Gap(8.dp) }
            // Without the engine's default, or with a value for each nozzle, there is no one state a switch could show.
            if (shown.size != 1) listOf("1" to "On", "0" to "Off").forEach { (v, label) -> Radio(false, label) { settings.set(key, v); onDismiss() } }
            else ToggleRow(title, current == "1") { settings.set(key, if (it) "1" else "0") }
            ResetRow(settings, key, onDismiss)
        }
        else -> {
            var text by remember { mutableStateOf(shown.singleOrNull() ?: "") }
            val error = validate(def, text)
            val untouched = text.isEmpty() && shown.size != 1 // the engine's default, which isn't known, or a value for each nozzle
            Sheet(onDismiss, title, confirm = "Apply", confirmEnabled = error == null && !untouched, onConfirm = { settings.set(key, text.trim()); onDismiss() }) {
                def?.tooltip?.let { T(it, 13.sp, C.Sub, lh = 18.sp); Gap(10.dp) }
                Row(Modifier.fillMaxWidth().height(52.dp).clip(RoundedCornerShape(12.dp)).background(C.Fill).padding(horizontal = 16.dp), verticalAlignment = Alignment.CenterVertically) {
                    BasicTextField(text, { text = it }, singleLine = true, textStyle = TextStyle(fontSize = 18.sp, color = C.Text), cursorBrush = SolidColor(C.Accent),
                        keyboardOptions = KeyboardOptions(keyboardType = if (def?.isNumber == true && !text.endsWith("%")) KeyboardType.Decimal else KeyboardType.Text), modifier = Modifier.weight(1f))
                    def?.sidetext?.let { T(it, 15.sp, C.Sub) }
                }
                Gap(6.dp)
                settings.nozzles(key)?.let { T("For the $it nozzle${if (" and " in it) "s" else ""}. Other nozzles keep their own value.", 12.sp, C.Sub, lh = 16.sp) }
                if (error == null) settings.caution(key, text)?.let { T(it, 13.sp, C.Orange, lh = 17.sp) }
                T(error?.takeIf { !untouched } ?: listOfNotNull(def?.min?.let { "Min ${it.trimNum()}" }, def?.max?.takeIf { it < 1e5 }?.let { "Max ${it.trimNum()}" },
                    settings.unchanged(key).joinToString(" / ").let { if (settings.named(key)) "Preset: $it" else "Default: ${it.ifEmpty { "the slicer's own" }}" })
                    .joinToString(" · "), 12.sp, if (error != null && !untouched) C.Red else C.Sub)
                ResetRow(settings, key, onDismiss)
            }
        }
    }
}

private fun Double.trimNum() = if (this == kotlin.math.floor(this)) toLong().toString() else toString()

/** Same shape as the preset's value: one string, or the same string for every extruder. */
fun withValue(current: Setting?, v: String): Setting = when (current) { is Setting.Many -> Setting.Many(List(current.values.size.coerceAtLeast(1)) { v }); else -> Setting.One(v) }

/** Numbers must parse and stay within the option's limits; Bambu Studio refuses other values the same way. */
fun validate(def: io.github.gccammelli.pandy.studio.slicer.OptionDef?, text: String): String? {
    if (def == null || !def.isNumber) return null
    val t = text.trim()
    val pct = t.endsWith("%")
    if (pct && def.type !in setOf("coPercent", "coPercents", "coFloatOrPercent", "coFloatsOrPercents")) return "This setting takes a number, not a percentage"
    val v = t.removeSuffix("%").toDoubleOrNull() ?: return "Enter a number"
    if (def.isInt && v != kotlin.math.floor(v)) return "Enter a whole number"
    def.min?.let { if (v < it) return "At least ${it.trimNum()}" }
    def.max?.let { if (v > it) return "At most ${it.trimNum()}" }
    return null
}

@Composable
private fun ResetRow(settings: SettingsSource, key: String, onDismiss: () -> Unit) {
    if (settings.changed(key)) {
        Gap(8.dp)
        T(if (settings.named(key)) "Reset to the preset's value" else "Reset to the default", 15.sp, C.Accent, FontWeight.Medium, Modifier.clickable { settings.reset(key); onDismiss() }.padding(vertical = 10.dp))
    }
    Gap(12.dp)
}

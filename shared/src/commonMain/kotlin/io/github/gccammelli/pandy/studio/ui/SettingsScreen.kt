// SPDX-License-Identifier: MIT
// Copyright (c) Giancarlo Cammelli
package io.github.gccammelli.pandy.studio.ui

import io.github.gccammelli.pandy.ui.*

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.KeyboardArrowRight
import androidx.compose.material3.Icon
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import io.github.gccammelli.pandy.studio.slicer.OptionDef
import io.github.gccammelli.pandy.studio.slicer.SettingsPage
import io.github.gccammelli.pandy.studio.studio.Studio

/** What a settings page lists and changes: the plate's print settings, or those of one filament. */
internal interface SettingsSource {
    val pages: List<SettingsPage>
    fun option(key: String): OptionDef?
    /** The value in use; several where the printer's nozzles have different ones, none when only the engine knows. */
    fun shown(key: String): List<String>
    /** The value without the user's change, in the same way. */
    fun unchanged(key: String): List<String>
    /** Whether the preset names it, rather than leaving it to the engine. */
    fun named(key: String): Boolean
    fun changed(key: String): Boolean
    fun set(key: String, value: String)
    fun reset(key: String)
    /** What else to know about a value being entered: it may be used all the same. */
    fun caution(key: String, value: String): String? = null
    /** Which nozzles a value is for, when each has its own. */
    fun nozzles(key: String): String? = null
}

internal class PrintSettings(private val studio: Studio) : SettingsSource {
    override val pages get() = studio.schema?.processPages { studio.process?.get(it) != null || it in studio.overrides }.orEmpty()
    override fun option(key: String) = studio.schema?.get(key)
    private fun current(key: String) = studio.value(key) ?: studio.unchanged(key)
    override fun shown(key: String) = listOfNotNull(current(key)?.first)
    override fun unchanged(key: String) = listOfNotNull(studio.unchanged(key)?.first)
    override fun named(key: String) = studio.process?.get(key) != null
    override fun changed(key: String) = key in studio.overrides
    override fun set(key: String, value: String) = studio.set(key, withValue(current(key), value))
    override fun reset(key: String) = studio.reset(key)
}

internal class FilamentSettings(private val studio: Studio, private val slot: Int) : SettingsSource {
    override val pages get() = studio.filamentPages(slot)
    override fun option(key: String) = studio.filamentOption(key)
    override fun shown(key: String) = studio.filamentShown(slot, key)
    override fun unchanged(key: String) = studio.filamentUnchanged(slot, key)
    override fun named(key: String) = studio.filamentNamed(slot, key)
    override fun changed(key: String) = key in studio.changedFilamentSettings(slot)
    override fun set(key: String, value: String) = studio.setFilamentSetting(slot, key, value)
    override fun reset(key: String) = studio.resetFilamentSetting(slot, key)
    override fun caution(key: String, value: String) = studio.filamentCaution(slot, key, value)
    override fun nozzles(key: String) = studio.filamentNozzles(slot, key)
}

/**
 * Every process setting, on Bambu Studio's own pages and groups (Quality, Strength, Speed, Support, Others), with
 * Bambu's names and limits, whether or not the preset names them: presets leave many to the engine's own defaults.
 * Changed settings carry an orange mark, as in Bambu Studio, and can be reset one by one.
 */
@Composable
fun SettingsScreen(studio: Studio, nav: StudioNav, startPage: Int) {
    Page("Print settings", { nav.back() }, action = {
        if (studio.overrides.isNotEmpty()) T("Reset all", 14.sp, C.Accent, FontWeight.Medium, Modifier.clickable { studio.overrides.clear(); studio.invalidate() }.padding(8.dp))
    }) { SettingsList(remember(studio) { PrintSettings(studio) }, startPage) }
}

/**
 * The settings of filament [slot] over the slicer's preset, with the ones people change most first, and the user's own
 * presets: what is changed here can be saved under a name and picked again for any plate.
 */
@Composable
fun FilamentSettingsScreen(studio: Studio, nav: StudioNav, slot: Int) {
    val filament = studio.filaments.getOrNull(slot)?.first
    if (filament == null) { LaunchedEffect(Unit) { nav.back() }; return }
    var naming by remember { mutableStateOf(false) }
    var deleting by remember { mutableStateOf(false) }
    val saved = studio.filamentPreset(slot)
    val unsaved = studio.filamentUnsaved(slot)
    val base = filament.name.substringBefore(" @")
    Page("Filament settings", { nav.back() }, action = {
        if (studio.changedFilamentSettings(slot).isNotEmpty()) T("Reset all", 14.sp, C.Accent, FontWeight.Medium, Modifier.clickable { studio.resetFilament(slot) }.padding(8.dp))
    }) {
        Column(Modifier.fillMaxWidth().background(C.Card).padding(start = 24.dp, end = 24.dp, top = 8.dp)) {
            T(saved?.name ?: base, 17.sp, weight = FontWeight.Medium, maxLines = 1)
            T(when {
                saved != null -> "Your preset, based on $base" + if (unsaved) " · changes not saved" else ""
                unsaved -> "Changed for this project"
                else -> "The slicer's preset"
            }, 13.sp, if (unsaved) C.Orange else C.Sub)
            if (saved != null || unsaved) Row(horizontalArrangement = Arrangement.spacedBy(20.dp)) {
                @Composable fun action(text: String, color: androidx.compose.ui.graphics.Color, onClick: () -> Unit) =
                    T(text, 14.sp, color, FontWeight.Medium, Modifier.clickable(onClick = onClick).padding(vertical = 10.dp))
                if (saved != null && unsaved) action("Save", C.Accent) { studio.updateFilamentPreset(slot) }
                if (unsaved) action(if (saved != null) "Save as new" else "Save as preset", C.Accent) { naming = true }
                if (saved != null) action("Delete preset", C.Red) { deleting = true }
            }
        }
        SettingsList(remember(studio, slot) { FilamentSettings(studio, slot) }, 0)
    }
    if (naming) PresetNameSheet(studio, slot) { naming = false }
    if (deleting && saved != null) Sheet({ deleting = false }, "Delete ${saved.name}?", confirm = "Delete", onConfirm = { deleting = false; studio.deleteFilamentPreset(slot) }) {
        T("Plates keep the settings they have now.", 15.sp, C.Sub, lh = 20.sp)
    }
}

@Composable
private fun PresetNameSheet(studio: Studio, slot: Int, onDismiss: () -> Unit) {
    var name by remember { mutableStateOf("") }
    val problem = studio.presetNameProblem(slot, name)
    Sheet(onDismiss, "Save as preset", confirm = "Save", confirmEnabled = problem == null, onConfirm = { if (studio.saveFilamentPreset(slot, name)) onDismiss() }) {
        T("You'll find it under Your presets when you choose a filament for ${studio.printer?.name?.removePrefix("Bambu Lab ") ?: "this printer"}.", 14.sp, C.Sub, lh = 19.sp)
        Gap(10.dp)
        Row(Modifier.fillMaxWidth().height(52.dp).clip(RoundedCornerShape(12.dp)).background(C.Fill).padding(horizontal = 16.dp), verticalAlignment = Alignment.CenterVertically) {
            Box(Modifier.weight(1f)) {
                if (name.isEmpty()) T("Name", 18.sp, C.Faint)
                BasicTextField(name, { name = it }, singleLine = true, textStyle = TextStyle(fontSize = 18.sp, color = C.Text), cursorBrush = SolidColor(C.Accent), modifier = Modifier.fillMaxWidth())
            }
        }
        Gap(6.dp)
        T(problem?.takeIf { name.isNotBlank() || "can't be read" in it } ?: "", 12.sp, C.Red)
        Gap(12.dp)
    }
}

/** The pages of [settings] with a search over all of them. */
@Composable
private fun ColumnScope.SettingsList(settings: SettingsSource, startPage: Int) {
    var page by remember { mutableIntStateOf(startPage) }
    var query by remember { mutableStateOf("") }
    var editing by remember { mutableStateOf<String?>(null) }
    val pages = settings.pages
    run {
        Column(Modifier.background(C.Card).padding(horizontal = 16.dp, vertical = 8.dp)) {
            SearchField(query, "Search ${pages.flatMap { p -> p.groups.flatMap { it.options } }.distinct().size} settings") { query = it }
            Gap(8.dp)
            if (query.isBlank()) Row(Modifier.horizontalScroll(rememberScrollState()), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                pages.forEachIndexed { i, p ->
                    val changed = p.groups.sumOf { g -> g.options.count { settings.changed(it) } }
                    Chip(null, p.page + if (changed > 0) " · $changed" else "", i == page) { page = i }
                }
            }
        }
        val visible: List<Pair<String, List<String>>> = if (query.isNotBlank()) {
            val q = query.trim()
            listOf("Results" to pages.flatMap { p -> p.groups.flatMap { it.options } }.distinct().filter { k ->
                val def = settings.option(k)
                listOfNotNull(k, def?.label, def?.tooltip).any { it.contains(q, ignoreCase = true) }
            })
        } else pages.getOrNull(page)?.groups?.map { it.title to it.options }.orEmpty()
        LazyColumn(Modifier.weight(1f).fillMaxWidth(), contentPadding = PaddingValues(bottom = 24.dp)) {
            for ((title, shown) in visible) {
                if (shown.isEmpty()) continue
                item(key = "h$title") { T(title, 13.sp, C.Sub, FontWeight.Medium, Modifier.padding(start = 24.dp, top = 18.dp, bottom = 6.dp)) }
                item(key = "g$title") {
                    Column(Modifier.padding(horizontal = 12.dp).clip(RoundedCornerShape(12.dp)).background(C.Card)) {
                        shown.forEachIndexed { i, k ->
                            if (i > 0) Box(Modifier.padding(start = 16.dp).fillMaxWidth().height(1.dp).background(C.Line))
                            OptionRow(settings, k) { editing = k }
                        }
                    }
                }
            }
        }
    }
    editing?.let { OptionSheet(settings, it) { editing = null } }
}

@Composable
private fun OptionRow(settings: SettingsSource, key: String, onEdit: () -> Unit) {
    val def = settings.option(key)
    val shown = settings.shown(key)
    val v = shown.firstOrNull()
    val changed = settings.changed(key)
    Row(Modifier.fillMaxWidth().clickable(onClick = onEdit).padding(horizontal = 16.dp, vertical = 14.dp), verticalAlignment = Alignment.CenterVertically) {
        if (changed) { Box(Modifier.size(8.dp).clip(CircleShape).background(C.Orange)); Spacer(Modifier.width(8.dp)) }
        Column(Modifier.weight(1f)) {
            T(def?.label ?: key, 15.sp, maxLines = 2)
            if (def?.tooltip != null) T(def.tooltip, 12.sp, C.Faint, maxLines = 1)
        }
        Spacer(Modifier.width(8.dp))
        if (def?.isBool == true && shown.size == 1) Toggle(v == "1") { on -> settings.set(key, if (on) "1" else "0") }
        else {
            val text = if (v == null) "Default" else if (def?.isEnum == true) shown.joinToString(" / ") { def.labelOf(it) }
                else if (def?.isBool == true) shown.joinToString(" / ") { if (it == "1") "On" else "Off" }
                else shown.joinToString(" / ") + (def?.sidetext?.takeIf { !v.endsWith("%") }?.let { " $it" } ?: "")
            T(text, 14.sp, if (changed) C.Orange else C.Sub, maxLines = 1, modifier = Modifier.widthIn(max = 150.dp))
            Icon(Icons.AutoMirrored.Filled.KeyboardArrowRight, null, Modifier.size(20.dp), tint = C.Faint)
        }
    }
}

@Composable
fun AboutScreen(studio: Studio, nav: StudioNav) {
    val e = studio.engine ?: io.github.gccammelli.pandy.studio.slicer.EngineInfo("", "", "")
    Page("About the engine", { nav.back() }) {
        Column(Modifier.padding(16.dp)) {
            Card {
                T("${e.name} ${e.version}", 18.sp, weight = FontWeight.Medium)
                Gap(6.dp)
                T("Studio uses ${e.name}'s command-line slicer, built from its published source with a separate set of profiles and settings. " +
                    "The engine plugin is licensed under AGPL-3.0.", 14.sp, C.Sub, lh = 19.sp)
                Gap(10.dp)
                T("Output is compared with the matching official desktop release. Test coverage and any remaining differences are documented with the engine build.", 14.sp, C.Sub, lh = 19.sp)
            }
            Gap(12.dp)
            Card {
                T("Engine SHA-256", 13.sp, C.Sub); T(e.engineSha256, 12.sp)
                Gap(8.dp)
                T("Profiles SHA-256", 13.sp, C.Sub); T(e.resourcesSha256, 12.sp)
            }
            Gap(12.dp)
            SetupNote("How Pandy slices on the phone and tests its slicing engines.", "docs/studio.md")
        }
    }
}

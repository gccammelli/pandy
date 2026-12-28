// SPDX-License-Identifier: MIT
// Copyright (c) Giancarlo Cammelli
package io.github.gccammelli.pandy.studio.ui

import io.github.gccammelli.pandy.ui.*

import io.github.gccammelli.pandy.H3C_PRINT_BLOCK
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.TextButton
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import io.github.gccammelli.pandy.ApiException
import io.github.gccammelli.pandy.PrinterStorage
import io.github.gccammelli.pandy.unmatchedFallbackTray
import io.github.gccammelli.pandy.CONTROL_BLOCKED
import io.github.gccammelli.pandy.LanConfig
import io.github.gccammelli.pandy.STANDARD_FLOW
import io.github.gccammelli.pandy.nozzleFlowLabel
import io.github.gccammelli.pandy.nozzleFlowName
import io.github.gccammelli.pandy.nozzleFlows
import io.github.gccammelli.pandy.nozzleVolumeTypes
import io.github.gccammelli.pandy.Printer
import io.github.gccammelli.pandy.Repo
import io.github.gccammelli.pandy.Spool
import io.github.gccammelli.pandy.colorDistance
import io.github.gccammelli.pandy.failureText
import io.github.gccammelli.pandy.uploadPrint
import io.github.gccammelli.pandy.loadedSpools
import io.github.gccammelli.pandy.MaterialMismatch
import io.github.gccammelli.pandy.materialMismatches
import io.github.gccammelli.pandy.mismatchText
import io.github.gccammelli.pandy.mismatchTitle
import io.github.gccammelli.pandy.unknownMaterials
import io.github.gccammelli.pandy.unknownText
import io.github.gccammelli.pandy.printerPreset
import io.github.gccammelli.pandy.printerStorage
import io.github.gccammelli.pandy.startPrint
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/** Why the plate can't be printed on [p] now, or null. G-code is made for one printer and nozzle: never sent to another. */
fun studioPrintBlock(print: StudioPrint, p: Printer): String? {
    if (p.model == "H3C") return H3C_PRINT_BLOCK
    val preset = printerPreset(p.model, p.state("sensor.nozzle_diameter"))
    return when {
        !p.online -> "${p.name} is offline."
        p.controlBlocked -> CONTROL_BLOCKED
        p.printing -> "${p.name} is busy."
        // Fail closed: a printer that hasn't said what it's doing or which nozzle it has is not assumed idle or 0.4 mm.
        p.state("sensor.print_status") == null -> "Pandy doesn't know yet what ${p.name} is doing. Try again in a moment."
        p.state("sensor.nozzle_diameter")?.toDoubleOrNull() == null -> "Pandy doesn't know ${p.name}'s nozzle size yet. Try again in a moment."
        preset != print.printer -> "This plate was sliced for ${print.printer.removePrefix("Bambu Lab ")}, and ${p.name} is a " +
            "${preset.removePrefix("Bambu Lab ")}. Choose that printer in Studio and slice again."
        else -> nozzleFlowBlock(print, p)
    }
}

/**
 * The printer compares the nozzle flow types a file was sliced for with its nozzles and refuses a mismatch: why this
 * plate's don't match [p]'s, or null. A plate for High Flow nozzles waits for the printer to say what it has; a plate
 * for Standard nozzles on a printer that doesn't report its nozzles' flow is sent, as before Pandy read it.
 */
internal fun nozzleFlowBlock(print: StudioPrint, p: Printer): String? {
    val now = nozzleVolumeTypes(p)
    val sliced = print.nozzleVolumeTypes
    if (now == null) {
        // A Standard plate goes as before, unless the nozzle that did report isn't Standard: then the printer would refuse it.
        val known = nozzleFlows(p).orEmpty().filterNotNull()
        return if (sliced == null && known.all { it == STANDARD_FLOW }) null else "Pandy doesn't know yet which nozzles ${p.name} has. Try again in a moment."
    }
    if ((sliced ?: List(now.size) { STANDARD_FLOW }) == now) return null
    return "This plate was sliced for ${nozzleFlowName(sliced)} nozzles, and ${p.name} has ${nozzleFlowName(now)} nozzles. Slice it again in Studio."
}

/** A spool chosen for a filament: its tray, and what it held then, so another spool put in that tray isn't printed from unseen. */
data class PickedSpool(val tray: Int, val type: String, val color: Long)

/**
 * The loaded spool for each filament the plate uses (in [StudioPrint.filaments] order): the one chosen in [picked]
 * (by filament index) while that same spool is still loaded, else same type, nearest colour, from an AMS before the external
 * spool (whose filament is only what was last set for it); -1 when none is loaded.
 * A printer without an AMS prints a one-filament plate from its external spool.
 */
fun studioTrays(print: StudioPrint, p: Printer, picked: Map<Int, PickedSpool> = emptyMap()): List<Int> {
    val loaded = p.loadedSpools()
    return print.filaments.mapIndexed { i, f ->
        val sameType = loaded.filter { it.second.type.equals(f["type"], ignoreCase = true) }
        picked[i]?.takeIf { c -> loaded.any { it.first == c.tray && it.second.type == c.type && it.second.color == c.color } }?.tray
            ?: (sameType.filter { it.first !in 247..255 }.ifEmpty { sameType }).minByOrNull { colorDistance(it.second.color, io.github.gccammelli.pandy.hexColor(f["color"])) }?.first
            ?: if (print.filaments.size == 1) p.unmatchedFallbackTray() else -1
    }
}

/** Whether every spool chosen in [picked] is still loaded, unchanged, and still the tray each filament prints from: a send
 *  never goes ahead on a pick that only looks right because a match or the no-AMS fallback lands on the same tray. */
fun studioPicksHold(print: StudioPrint, p: Printer, picked: Map<Int, PickedSpool>): Boolean {
    val loaded = p.loadedSpools()
    val trays = studioTrays(print, p, picked)
    val held = loaded.map { (tray, s) -> PickedSpool(tray, s.type, s.color) }
    return picked.all { (i, c) -> trays.getOrNull(i) == c.tray && c in held }
}

/** Throws the "filament has changed" error a send stops with unless [studioPicksHold]. */
fun requireStudioPicks(print: StudioPrint, p: Printer, picked: Map<Int, PickedSpool>) {
    if (!studioPicksHold(print, p, picked)) throw ApiException("The loaded filament has changed. Review the print and try again.")
}

/** The printer's tray for each of the file's filament slots (-1 for slots the plate doesn't use), or null if a spool is missing. */
fun studioMapping(print: StudioPrint, p: Printer, picked: Map<Int, PickedSpool> = emptyMap()): List<Int>? {
    val trays = studioTrays(print, p, picked)
    if (trays.isEmpty() || trays.any { it < 0 }) return null
    val ids = print.filaments.map { it["id"]?.toIntOrNull() ?: return null }
    return List(ids.max()) { slot -> ids.indexOf(slot + 1).let { if (it < 0) -1 else trays[it] } }
}

/** "AMS A2", "AMS HT A", "External spool". */
fun trayLabel(tray: Int, h3c: Boolean = false): String = when {
    tray in 8192..8200 -> "Tool ${tray - 8191}"
    h3c && tray in 247..255 -> "Ext ${256 - tray}"
    tray < 0 -> "No matching filament loaded"
    tray >= 254 -> if (tray == 254) "External spool" else "External spool 2"
    tray >= 128 -> "AMS HT ${'A' + (tray - 128)}"
    else -> "AMS ${'A' + tray / 4}${tray % 4 + 1}"
}

/** The filaments of the plate whose spool holds another material than it was sliced for. */
fun studioMismatches(print: StudioPrint, p: Printer, picked: Map<Int, PickedSpool> = emptyMap()): List<MaterialMismatch> =
    materialMismatches(p, print.filaments.map { it["type"].orEmpty() }, studioTrays(print, p, picked))

/**
 * Uploads the sliced plate and starts it, rechecking the printer and its filaments right before each step. [accepted]: the
 * spools of another material the user agreed to print from; any other one stops the print.
 */
suspend fun sendStudioPrint(print: StudioPrint, serial: String, lan: LanConfig, timelapse: Boolean, leveling: Boolean, flow: Boolean,
                            picked: Map<Int, PickedSpool> = emptyMap(), accepted: List<MaterialMismatch> = emptyList(),
                            start: (suspend (Printer, String, List<Int>) -> Unit)? = null,
                            storage: (LanConfig) -> PrinterStorage = ::printerStorage) {
    fun changed(): Nothing = throw ApiException("The loaded filament has changed. Review the print and try again.")
    fun ready(): Pair<Printer, List<Int>> {
        val live = Repo.state.value.printers?.firstOrNull { it.serial == serial } ?: throw ApiException("The printer is no longer connected.")
        studioPrintBlock(print, live)?.let { throw ApiException(it) }
        // A chosen spool that is gone or replaced is never swapped for a matched one without the user seeing it.
        requireStudioPicks(print, live, picked)
        val found = studioMismatches(print, live, picked)
        found.firstOrNull { it !in accepted }?.let {
            throw ApiException("This plate was sliced for ${it.slicedFor}, but ${trayLabel(it.tray, live.model == "H3C")} holds ${it.loaded}. Review the print and try again.")
        }
        if (!found.containsAll(accepted)) changed() // the spool the user agreed to is no longer the one reported
        return live to (studioMapping(print, live, picked) ?: throw ApiException("Load a matching filament before printing."))
    }
    /** What each tray holds, null when it isn't set: a holder can lose its spool's setting without the trays changing. */
    fun held(p: Printer) = p.loadedSpools().toMap().let { spools -> studioTrays(print, p, picked).map { tray -> spools[tray]?.let { it.type to it.color } } }
    val (before, planned) = ready()
    val filename = "pandy-${kotlin.random.Random.nextLong().toULong()}.gcode.3mf"
    val remotePath = withContext(Dispatchers.Default) { storage(lan).uploadPrint(lan.serial, filename, print.file, usbCache = lan.model == "P2S") }
    val (live, mapping) = ready()
    if (mapping != planned || held(live) != held(before)) changed()
    withContext(Dispatchers.Default) { start?.invoke(live, remotePath, mapping) ?: Repo.ha!!.startPrint(live, remotePath, 1, mapping, timelapse, leveling, flow) }
    if (start == null && Repo.lan == null) Repo.saveLan(lan)
}

/** Pandy's print sheet for a plate sliced in Studio: the printer, where each filament comes from, the print options. */
@Composable
fun StudioPrintSheet(print: StudioPrint, p: Printer, close: () -> Unit) {
    val err = errorToast()
    val scope = rememberCoroutineScope()
    var code by remember { mutableStateOf("") }
    var leveling by remember { mutableStateOf(true) }
    var flow by remember { mutableStateOf(true) } // on by default, as in Handy
    var timelapse by remember { mutableStateOf(Repo.timelapseDefault) }
    var confirm by remember { mutableStateOf(false) }
    var sending by remember { mutableStateOf(false) }
    // Home Assistant mode doesn't know the printer's access code; it's asked once, here.
    val savedLan = Repo.lan?.takeIf { it.serial.equals(p.serial, ignoreCase = true) }
    val lan = savedLan ?: if (code.length >= 6) p.state("sensor.ip_address")?.let { LanConfig(it, p.serial, code, p.model) } else null
    val block = if (Repo.demo) null else studioPrintBlock(print, p)
    val picked = remember { mutableStateMapOf<Int, PickedSpool>() }
    var picking by remember { mutableStateOf<Int?>(null) }
    val trays = studioTrays(print, p, picked)
    val spools = p.loadedSpools()
    val mismatches = studioMismatches(print, p, picked)
    val ready = Repo.demo || (block == null && lan != null && trays.none { it < 0 })
    Sheet(close, "Print", centeredTitle = true, confirm = if (sending) "Sending…" else if (Repo.demo) "Print (demo)" else "Print",
        onConfirm = { confirm = true }, confirmEnabled = ready && !sending) {
        T(print.name.removeSuffix(".gcode.3mf"), 16.sp, weight = FontWeight.Medium)
        Gap(2.dp)
        T("${p.name} · ${print.printer.removePrefix("Bambu Lab ")}" + (nozzleFlowLabel(print.nozzleVolumeTypes)?.let { " · $it" } ?: ""), 13.sp, C.Sub)
        block?.let { Gap(10.dp); T(it, 13.sp, C.Red, lh = 18.sp) }
        SlicerWarnings(print.warnings)
        Gap(14.dp)
        print.filaments.forEachIndexed { i, f ->
            val tray = trays[i]
            val spool = spools.firstOrNull { it.first == tray }?.second
            Row(Modifier.fillMaxWidth().clip(RoundedCornerShape(10.dp)).clickable(enabled = !sending && spools.isNotEmpty()) { picking = i }
                .padding(vertical = 6.dp), verticalAlignment = Alignment.CenterVertically) {
                Box(Modifier.size(22.dp).clip(CircleShape).background(hexColor(f["color"].orEmpty())).border(1.dp, C.Line, CircleShape))
                Spacer(Modifier.width(10.dp))
                T("${f["id"]} · ${f["type"]}", 15.sp, modifier = Modifier.weight(1f))
                if (spool != null) { SpoolDot(Color(spool.color)); Spacer(Modifier.width(8.dp)) }
                T(if (Repo.demo && tray < 0) "Demo spool" else trayLabel(tray, p.model == "H3C"), 14.sp, if (tray < 0 && !Repo.demo) C.Red else C.Sub)
                if (spools.isNotEmpty()) { Spacer(Modifier.width(6.dp)); T("⌄", 18.sp, C.Sub) }
            }
            // The plate's temperatures are for the sliced type: say so when the chosen spool is another one.
            if (spool != null && mismatches.any { it.filament == i }) {
                T("${trayLabel(tray, p.model == "H3C")} holds ${spool.type}; this plate was sliced for ${f["type"]}. Slice it again in Studio with that filament.", 13.sp, C.Red, lh = 18.sp)
            }
        }
        if (!Repo.demo && trays.any { it < 0 }) {
            Gap(4.dp)
            T(if (spools.isEmpty()) "Load this filament type on the printer, or pick the loaded one in Studio and slice again."
                else "Tap the filament to choose a loaded spool, or load this type on the printer.", 13.sp, C.Sub, lh = 18.sp)
        }
        if (p.model != "H3C" && !Repo.demo && savedLan == null) {
            Gap(10.dp)
            OutlinedTextField(code, { code = it.trim() }, Modifier.fillMaxWidth(), enabled = !sending, singleLine = true,
                label = { T("Printer access code", 14.sp, C.Sub) }, keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number))
        }
        Gap(10.dp)
        ToggleLine("Bed leveling", leveling, !sending) { leveling = it }
        ToggleLine("Flow dynamics calibration", flow, !sending) { flow = it }
        ToggleLine("Timelapse", timelapse, !sending) { timelapse = it }
    }
    if (confirm) AlertDialog(
        onDismissRequest = { confirm = false },
        containerColor = C.Card,
        title = { T(if (mismatches.isNotEmpty()) mismatchTitle(mismatches) else if (Repo.demo) "Start demo print?" else "Start print?", weight = FontWeight.Bold) },
        text = {
            Column {
                if (mismatches.isNotEmpty()) { T(mismatchText(mismatches, p) { trayLabel(it, p.model == "H3C") } + " Choose the loaded filament in Studio and slice again to print it properly.", 14.sp, C.Red, lh = 20.sp); Gap(12.dp) }
                val unknown = if (Repo.demo) emptyList() else unknownMaterials(p, print.filaments.map { it["type"].orEmpty() }, trays)
                if (unknown.isNotEmpty()) { T(unknownText(unknown) { trayLabel(it, p.model == "H3C") }, 14.sp, C.Orange, lh = 20.sp); Gap(12.dp) }
                T("Start ${print.name.removeSuffix(".gcode.3mf")} on ${p.name}?", 14.sp, C.Sub)
            }
        },
        confirmButton = {
            TextButton(onClick = {
                confirm = false
                val accepted = mismatches
                if (Repo.demo) {
                    Repo.act(err) { startPrint(p, "cache/${print.name}", 1, null, timelapse, leveling, flow) }
                    close(); Nav.stack.clear(); Nav.tab = 1
                } else {
                    val to = lan ?: return@TextButton err("Enter the printer's access code")
                    sending = true
                    scope.launch {
                        runCatching { sendStudioPrint(print, p.serial, to, timelapse, leveling, flow, picked.toMap(), accepted) }
                            .onSuccess { close(); Nav.stack.clear(); Nav.tab = 1 }
                            .onFailure { sending = false; err(failureText(it)) }
                    }
                }
            }) { T(if (mismatches.isNotEmpty()) "Print anyway" else "Start", color = if (mismatches.isNotEmpty()) C.Red else C.Accent, weight = FontWeight.Medium) }
        },
        dismissButton = { TextButton(onClick = { confirm = false }) { T("Cancel", color = C.Sub) } },
    )
    picking?.let { i ->
        print.filaments.getOrNull(i)?.let { f -> SpoolPicker(f, spools, trays[i], { picking = null }) { tray -> spools.firstOrNull { it.first == tray }?.second?.let { picked[i] = PickedSpool(tray, it.type, it.color) }; picking = null } }
    }
}

/** Every spool loaded on the printer, to print one of the plate's filaments from. */
@Composable
private fun SpoolPicker(filament: Map<String, String>, spools: List<Pair<Int, Spool>>, current: Int, close: () -> Unit, choose: (Int) -> Unit) =
    Sheet(close, "Please select filament", centeredTitle = true, confirm = null) {
        T("${filament["type"]} · choose a loaded spool", 13.sp, C.Sub, modifier = Modifier.padding(bottom = 8.dp))
        Column(Modifier.heightIn(max = 420.dp).verticalScroll(rememberScrollState())) {
            spools.forEach { (tray, spool) ->
                Row(Modifier.fillMaxWidth().clip(RoundedCornerShape(10.dp)).clickable { choose(tray) }.padding(vertical = 10.dp), verticalAlignment = Alignment.CenterVertically) {
                    SpoolDot(Color(spool.color), 28.dp, bordered = false)
                    Spacer(Modifier.width(10.dp)); T(trayLabel(tray, spool.externalId != null), 14.sp, modifier = Modifier.weight(1f)); T(spool.type, 13.sp, C.Sub)
                    if (tray == current) { Spacer(Modifier.width(8.dp)); T("✓", 18.sp, C.Accent, FontWeight.Bold) }
                }
            }
        }
        Gap(20.dp)
    }

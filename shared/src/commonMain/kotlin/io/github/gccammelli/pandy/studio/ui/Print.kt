// SPDX-License-Identifier: MIT
// Copyright (c) Giancarlo Cammelli
package io.github.gccammelli.pandy.studio.ui

import io.github.gccammelli.pandy.isToolRack
import io.github.gccammelli.pandy.ui.*

import io.github.gccammelli.pandy.RACK_FILE_BLOCK
import io.github.gccammelli.pandy.RACK_HA_BLOCK
import io.github.gccammelli.pandy.RACK_SENSOR
import io.github.gccammelli.pandy.RackJob
import io.github.gccammelli.pandy.RackPlan
import io.github.gccammelli.pandy.RackStart
import io.github.gccammelli.pandy.rackJob
import io.github.gccammelli.pandy.rackPlan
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
import io.github.gccammelli.pandy.isAmsTrayId
import io.github.gccammelli.pandy.isRackTray
import io.github.gccammelli.pandy.trayNozzles
import io.github.gccammelli.pandy.failureText
import io.github.gccammelli.pandy.hasUsbStorage
import io.github.gccammelli.pandy.uploadPrint
import io.github.gccammelli.pandy.holding
import io.github.gccammelli.pandy.loadedSpools
import io.github.gccammelli.pandy.MaterialMismatch
import io.github.gccammelli.pandy.alikeMaterial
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
    // An H3C's or P3C's hotends are checked one by one, against the spools chosen (see Rack.kt).
    val rack = isToolRack(p.model)
    val preset = printerPreset(p.model, p.state("sensor.nozzle_diameter"))
    return when {
        !p.online -> "${p.name} is offline."
        p.controlBlocked -> CONTROL_BLOCKED
        p.printing -> "${p.name} is busy."
        // Fail closed: a printer that hasn't said what it's doing or which nozzle it has is not assumed idle or 0.4 mm.
        p.state("sensor.print_status") == null -> "Pandy doesn't know yet what ${p.name} is doing. Try again in a moment."
        rack && p.get(RACK_SENSOR) == null -> RACK_HA_BLOCK
        rack && print.printer.startsWith("Bambu Lab ${p.model} ") -> null
        !rack && p.state("sensor.nozzle_diameter")?.toDoubleOrNull() == null -> "Pandy doesn't know ${p.name}'s nozzle size yet. Try again in a moment."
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
data class PickedSpool(val tray: Int, val type: String, val color: Long, val filamentId: String) {
    constructor(tray: Int, s: Spool) : this(tray, s.type, s.color, s.filamentId.orEmpty())
}

/**
 * Why filament [i] can't be printed from [tray], or null. On a two-nozzle printer each filament is sliced for one nozzle,
 * which an AMS may not feed. A plate with several filaments also changes them by itself, which only an AMS does, and is
 * refused when the nozzle can't be checked. A plate with one filament may print from an external spool, and goes as before
 * when the file or the printer doesn't say the nozzle.
 */
internal fun trayProblem(print: StudioPrint, p: Printer, i: Int, tray: Int): String? {
    val several = print.filaments.size > 1
    if (tray < 0 || isToolRack(p.model)) return null // the rack's hotends each take their own input: rackPlan checks them
    if (!isAmsTrayId(tray)) return if (several) "A plate with several filaments takes them all from an AMS, not from an external spool." else null
    if (!p.isDualNozzle) return null
    val nozzle = print.nozzles.getOrNull(i)
        ?: return if (several) "The sliced file doesn't say which nozzle this filament is for. Slice the plate again." else null
    val fed = p.trayNozzles(tray)
        ?: return if (several) "Pandy doesn't know which nozzle ${trayLabel(tray)} feeds, and this filament is for the $nozzle one." else null
    return if (nozzle in fed) null else "This filament was sliced for the $nozzle nozzle, and ${trayLabel(tray)} feeds the ${fed.first()} one. " +
        "Choose another spool, or set the filament's nozzle in Studio and slice again."
}

/** Why none of the loaded spools of filament [i]'s type can print it, or null when one can or none is loaded. */
internal fun noSpoolReason(print: StudioPrint, p: Printer, i: Int): String? {
    val reasons = p.loadedSpools().holding(print.filaments[i]["type"]).sortedBy { it.first in 247..255 }.map { trayProblem(print, p, i, it.first) }
    return reasons.firstOrNull()?.takeIf { null !in reasons }
}

/**
 * The loaded spool for each filament the plate uses (in [StudioPrint.filaments] order): the one chosen in [picked]
 * (by filament index) while that same spool is still loaded, else same type, nearest colour, from an AMS before the external
 * spool (whose filament is only what was last set for it); -1 when none is loaded. With several filaments each matched one
 * gets a spool of its own, closest colours first, that can print it ([trayProblem]); only a choice shares one, and the sheet says so.
 * A printer without an AMS prints a one-filament plate from its external spool.
 */
fun studioTrays(print: StudioPrint, p: Printer, picked: Map<Int, PickedSpool> = emptyMap()): List<Int> {
    val loaded = p.loadedSpools()
    if (print.filaments.size > 1) {
        val matched = IntArray(print.filaments.size) { -1 }
        val eligible = print.filaments.flatMapIndexed { i, f ->
            loaded.holding(f["type"]).filter { (tray, _) -> trayProblem(print, p, i, tray) == null }
                .map { (tray, s) -> Triple(colorDistance(s.color, io.github.gccammelli.pandy.hexColor(f["color"])), i, tray) }
        }.sortedWith(compareBy({ it.first }, { it.second }, { it.third }))
        eligible.forEach { (_, i, tray) -> if (matched[i] < 0 && tray !in matched) matched[i] = tray }
        val trays = matched.mapIndexed { i, tray -> picked[i]?.takeIf { c -> loaded.any { (t, s) -> PickedSpool(t, s) == c } }?.tray ?: tray }.toMutableList()
        // A choice can free the spool a filament was matched to before: one left without takes it.
        eligible.forEach { (_, i, tray) -> if (trays[i] < 0 && tray !in trays) trays[i] = tray }
        return trays
    }
    return print.filaments.mapIndexed { i, f ->
        // A spool feeding the other nozzle is matched only when no other holds the type, so the sheet can say why.
        val sameType = loaded.holding(f["type"]).let { all -> all.filter { trayProblem(print, p, i, it.first) == null }.ifEmpty { all } }
        picked[i]?.takeIf { c -> loaded.any { (tray, s) -> PickedSpool(tray, s) == c } }?.tray
            ?: (sameType.filter { it.first !in 247..255 }.ifEmpty { sameType }).minByOrNull { colorDistance(it.second.color, io.github.gccammelli.pandy.hexColor(f["color"])) }?.first
            ?: p.unmatchedFallbackTray()
    }
}

/** What each filament prints from: its tray and the spool there, null for a tray whose filament isn't set (or no tray). */
fun studioSources(print: StudioPrint, p: Printer, picked: Map<Int, PickedSpool> = emptyMap()): List<Pair<Int, PickedSpool?>> {
    val loaded = p.loadedSpools()
    return studioTrays(print, p, picked).map { tray -> tray to loaded.firstOrNull { it.first == tray }?.let { PickedSpool(tray, it.second) } }
}

/** The filaments (by index) whose spool in [picked] is no longer loaded, or was changed, or isn't what they print from. */
fun lostPicks(print: StudioPrint, p: Printer, picked: Map<Int, PickedSpool>): Set<Int> {
    val trays = studioTrays(print, p, picked)
    val held = p.loadedSpools().map { (tray, s) -> PickedSpool(tray, s) }
    return picked.filter { (i, c) -> trays.getOrNull(i) != c.tray || c !in held }.keys
}

/** Whether every spool chosen in [picked] is still loaded, unchanged, and still the tray each filament prints from: a send
 *  never goes ahead on a pick that only looks right because a match or the no-AMS fallback lands on the same tray. */
fun studioPicksHold(print: StudioPrint, p: Printer, picked: Map<Int, PickedSpool>): Boolean = lostPicks(print, p, picked).isEmpty()

/** Throws the "filament has changed" error a send stops with unless [studioPicksHold]. */
fun requireStudioPicks(print: StudioPrint, p: Printer, picked: Map<Int, PickedSpool>) {
    if (!studioPicksHold(print, p, picked)) throw ApiException("The loaded filament has changed. Review the print and try again.")
}

/** The printer's tray for each of the file's filament slots (-1 for slots the plate doesn't use), or null if a spool is missing. */
fun studioMapping(print: StudioPrint, p: Printer, picked: Map<Int, PickedSpool> = emptyMap()): List<Int>? {
    val trays = studioTrays(print, p, picked)
    if (trays.isEmpty() || trays.any { it < 0 } || trays.withIndex().any { (i, tray) -> trayProblem(print, p, i, tray) != null }) return null
    val ids = print.filaments.map { it["id"]?.toIntOrNull() ?: return null }
    return List(ids.max()) { slot -> ids.indexOf(slot + 1).let { if (it < 0) -1 else trays[it] } }
}

/** "AMS A2", "AMS HT A", "External spool". */
fun trayLabel(tray: Int, h3c: Boolean = false): String = when {
    isRackTray(tray) -> "Tool ${(tray and 255) + 1}"
    h3c && tray in 247..255 -> "Ext ${256 - tray}"
    tray < 0 -> "No matching filament loaded"
    tray >= 254 -> if (tray == 254) "External spool" else "External spool 2"
    tray >= 128 -> "AMS HT ${'A' + (tray - 128)}"
    else -> "AMS ${'A' + tray / 4}${tray % 4 + 1}"
}

/**
 * The filaments of the plate whose spool holds another material than it was sliced for. Not the very spool a filament was sliced
 * for when only its profile's name for a support filament differs ("PLA", not "PLA-S").
 */
fun studioMismatches(print: StudioPrint, p: Printer, picked: Map<Int, PickedSpool> = emptyMap()): List<MaterialMismatch> {
    val loaded = p.loadedSpools().toMap()
    return materialMismatches(p, print.filaments.map { it["type"].orEmpty() }, studioTrays(print, p, picked))
        .filter { m -> print.spools[m.filament].let { it == null || it != p.spoolSource(m.tray, loaded.getValue(m.tray)) } || !alikeMaterial(m.slicedFor, m.loaded) }
}

/**
 * Uploads the sliced plate and starts it, rechecking the printer and its filaments right before each step. [shown]: the
 * [studioSources] the user confirmed; the send stops if the plate would print from another tray, or if a tray holds
 * something else by then, also when no filament was set for it before. [accepted]: the spools of another material the user
 * agreed to print from; any other one stops the print.
 */
suspend fun sendStudioPrint(print: StudioPrint, serial: String, lan: LanConfig, timelapse: Boolean, leveling: Boolean, flow: Boolean,
                            picked: Map<Int, PickedSpool> = emptyMap(), accepted: List<MaterialMismatch> = emptyList(),
                            start: (suspend (Printer, String, List<Int>) -> Unit)? = null,
                            shown: List<Pair<Int, PickedSpool?>>? = null,
                            /** The hotend warnings shown to the user, of an H3C or P3C print. */
                            rackAccepted: List<String> = emptyList(),
                            storage: (LanConfig) -> PrinterStorage = ::printerStorage) {
    fun changed(): Nothing = throw ApiException("The loaded filament has changed. Review the print and try again.")
    var job: RackJob? = null
    fun ready(): Pair<Printer, List<Int>> {
        val live = Repo.state.value.printers?.firstOrNull { it.serial == serial } ?: throw ApiException("The printer is no longer connected.")
        studioPrintBlock(print, live)?.let { throw ApiException(it) }
        // A chosen spool that is gone or replaced is never swapped for a matched one without the user seeing it.
        requireStudioPicks(print, live, picked)
        if (shown != null && studioSources(print, live, picked) != shown) changed()
        studioTrays(print, live, picked).withIndex().firstNotNullOfOrNull { (i, tray) -> trayProblem(print, live, i, tray) }?.let { throw ApiException(it) }
        val found = studioMismatches(print, live, picked)
        found.firstOrNull { it !in accepted }?.let {
            throw ApiException("This plate was sliced for ${it.slicedFor}, but ${trayLabel(it.tray, isToolRack(live.model))} holds ${it.loaded}. Review the print and try again.")
        }
        if (!found.containsAll(accepted)) changed() // the spool the user agreed to is no longer the one reported
        val mapping = studioMapping(print, live, picked) ?: throw ApiException("Load a matching filament before printing.")
        if (isToolRack(live.model)) when (val plan = rackPlan(live, job ?: throw ApiException(RACK_FILE_BLOCK), mapping)) {
            is RackPlan.Refused -> throw ApiException(plan.reason)
            is RackPlan.Ready -> if (!rackAccepted.containsAll(plan.warnings)) throw ApiException("The printer's hotends or spools have changed. Review the print and try again.")
        }
        return live to mapping
    }
    if (isToolRack(lan.model)) job = withContext(Dispatchers.Default) { rackJob(print.file, 1) }
    val (before, planned) = ready()
    val filename = "pandy-${kotlin.random.Random.nextLong().toULong()}.gcode.3mf"
    val remotePath = withContext(Dispatchers.Default) { storage(lan).uploadPrint(lan.serial, filename, print.file, usbStorage = hasUsbStorage(lan.model)) }
    val (live, mapping) = ready()
    if (mapping != planned || studioSources(print, live, picked) != studioSources(print, before, picked)) changed()
    withContext(Dispatchers.Default) { start?.invoke(live, remotePath, mapping) ?: Repo.ha!!.startPrint(live, remotePath, 1, mapping, timelapse, leveling, flow, rack = job?.let { RackStart(it, rackAccepted) }) }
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
    // While "Start print?" is open: the spools to keep to (by filament index), and what the sheet showed each filament prints from.
    // It closes when the sheet gets another printer (the selected one left the list): that one was never confirmed.
    var confirm by remember(p.serial) { mutableStateOf<Pair<Map<Int, PickedSpool>, List<Pair<Int, PickedSpool?>>>?>(null) }
    var sending by remember { mutableStateOf(false) }
    // Home Assistant mode doesn't know the printer's access code; it's asked once, here.
    val savedLan = Repo.lan?.takeIf { it.serial.equals(p.serial, ignoreCase = true) }
    val lan = savedLan ?: if (code.length >= 6) p.state("sensor.ip_address")?.let { LanConfig(it, p.serial, code, p.model) } else null
    var block = if (Repo.demo) null else studioPrintBlock(print, p)
    val rackRead by produceState<Pair<Boolean, RackJob?>>(false to null, print) {
        value = true to withContext(Dispatchers.Default) { rackJob(print.file, 1) }
    }
    // What was chosen on this sheet goes before what was picked in Studio. A chosen spool that isn't loaded now (or not
    // yet, after a reconnect) keeps its filament without a tray, and the plate from printing, until it's back or replaced.
    // Null: the external holder, whose filament isn't set, so there is no spool to hold it to.
    val chosen = remember(print, p.serial) { mutableStateMapOf<Int, PickedSpool?>() }
    val picked = (studioPicks(print, p) + chosen).mapNotNull { (i, s) -> s?.let { i to it } }.toMap()
    val lost = lostPicks(print, p, picked)
    var picking by remember { mutableStateOf<Int?>(null) }
    val trays = studioTrays(print, p, picked).mapIndexed { i, tray -> if (i in lost) -1 else tray }
    val spools = p.loadedSpools()
    // A printer without an AMS prints a one-filament plate from its holder, also when no filament is set for it.
    val holder = p.unmatchedFallbackTray().takeIf { tray -> print.filaments.size == 1 && tray >= 0 && spools.none { it.first == tray } }
    val canChoose = spools.isNotEmpty() || (lost.isNotEmpty() && holder != null)
    val mismatches = studioMismatches(print, p, picked).filter { it.filament !in lost }
    val problems = if (Repo.demo) emptyList() else trays.mapIndexed { i, tray -> if (tray < 0 && i !in lost) noSpoolReason(print, p, i) else trayProblem(print, p, i, tray) }
    // What the hotends make of the spools shown here.
    val rackNow = if (Repo.demo || !isToolRack(p.model) || block != null) null else if (!rackRead.first) RackPlan.Refused("Reading the sliced file…")
        else rackRead.second?.let { rackPlan(p, it, studioMapping(print, p, picked)) } ?: RackPlan.Refused(RACK_FILE_BLOCK)
    if (rackNow is RackPlan.Refused) block = rackNow.reason
    val rackWarnings = (rackNow as? RackPlan.Ready)?.warnings.orEmpty()
    val ready = Repo.demo || (block == null && lan != null && trays.none { it < 0 } && problems.all { it == null })
    Sheet(close, "Print", centeredTitle = true, confirm = if (sending) "Sending…" else if (Repo.demo) "Print (demo)" else "Print",
        onConfirm = {
            // Each filament goes to the spool shown now, matched ones included, or the send stops.
            val sources = studioSources(print, p, picked)
            confirm = (picked + sources.withIndex().mapNotNull { (i, source) -> source.second?.let { i to it } }) to sources
        }, confirmEnabled = ready && !sending, scrolls = true) { // a plate can have more filaments than a small screen holds
        T(print.name.removeSuffix(".gcode.3mf"), 16.sp, weight = FontWeight.Medium)
        Gap(2.dp)
        T("${p.name} · ${print.printer.removePrefix("Bambu Lab ")}" + (nozzleFlowLabel(print.nozzleVolumeTypes)?.let { " · $it" } ?: ""), 13.sp, C.Sub)
        block?.let { Gap(10.dp); T(it, 13.sp, C.Red, lh = 18.sp) }
        rackWarnings.forEach { Gap(10.dp); T(it, 13.sp, C.Orange, lh = 18.sp) }
        SlicerWarnings(print.warnings)
        Gap(14.dp)
        print.filaments.forEachIndexed { i, f ->
            val tray = trays[i]
            val spool = spools.firstOrNull { it.first == tray }?.second
            Row(Modifier.fillMaxWidth().clip(RoundedCornerShape(10.dp)).clickable(enabled = !sending && canChoose) { picking = i }
                .padding(vertical = 6.dp), verticalAlignment = Alignment.CenterVertically) {
                Box(Modifier.size(22.dp).clip(CircleShape).background(hexColor(f["color"].orEmpty())).border(1.dp, C.Line, CircleShape))
                Spacer(Modifier.width(10.dp))
                T("${f["id"]} · ${f["type"]}" + (print.nozzles.getOrNull(i)?.let { " · $it nozzle" } ?: ""), 15.sp, modifier = Modifier.weight(1f))
                if (spool != null) { SpoolDot(Color(spool.color)); Spacer(Modifier.width(8.dp)) }
                T(if (i in lost) (if (canChoose) "Choose a spool" else "No spool") else if (Repo.demo && tray < 0) "Demo spool" else trayLabel(tray, isToolRack(p.model)), 14.sp, if (tray < 0 && !Repo.demo) C.Red else C.Sub)
                if (canChoose) { Spacer(Modifier.width(6.dp)); T("⌄", 18.sp, C.Sub) }
            }
            if (i in lost) T("The spool picked for this filament (${trayLabel(picked.getValue(i).tray, isToolRack(p.model))}) isn't loaded now, or was changed.${if (canChoose) "" else " Load a filament, or set it on the printer, to print."}", 13.sp, C.Orange, lh = 18.sp)
            problems.getOrNull(i)?.let { T(it, 13.sp, C.Red, lh = 18.sp) }
            val same = trays.withIndex().filter { (j, other) -> j != i && tray >= 0 && other == tray }.mapNotNull { (j, _) -> print.filaments[j]["id"] }
            if (same.isNotEmpty()) T("Filament ${same.joinToString(" and ")} prints from this spool too.", 13.sp, C.Orange, lh = 18.sp)
            // The plate's temperatures are for the sliced type: say so when the chosen spool is another one.
            if (spool != null && mismatches.any { it.filament == i }) {
                T("${trayLabel(tray, isToolRack(p.model))} holds ${spool.type}; this plate was sliced for ${f["type"]}. Slice it again in Studio with that filament.", 13.sp, C.Red, lh = 18.sp)
            }
        }
        if (!Repo.demo && trays.withIndex().any { (i, tray) -> tray < 0 && i !in lost }) {
            Gap(4.dp)
            T(if (spools.isEmpty()) "Load this filament type on the printer, or pick the loaded one in Studio and slice again."
                else "Tap the filament to choose a loaded spool, or load this type on the printer.", 13.sp, C.Sub, lh = 18.sp)
        }
        if (!isToolRack(p.model) && !Repo.demo && savedLan == null) {
            Gap(10.dp)
            OutlinedTextField(code, { code = it.trim() }, Modifier.fillMaxWidth(), enabled = !sending, singleLine = true,
                label = { T("Printer access code", 14.sp, C.Sub) }, keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number))
        }
        Gap(10.dp)
        ToggleLine("Bed leveling", leveling, !sending) { leveling = it }
        ToggleLine("Flow dynamics calibration", flow, !sending) { flow = it }
        ToggleLine("Timelapse", timelapse, !sending) { timelapse = it }
    }
    confirm?.let { (held, shown) -> AlertDialog(
        onDismissRequest = { confirm = null },
        containerColor = C.Card,
        title = { T(if (mismatches.isNotEmpty()) mismatchTitle(mismatches) else if (Repo.demo) "Start demo print?" else "Start print?", weight = FontWeight.Bold) },
        text = {
            Column {
                if (mismatches.isNotEmpty()) { T(mismatchText(mismatches, p) { trayLabel(it, isToolRack(p.model)) } + " Choose the loaded filament in Studio and slice again to print it properly.", 14.sp, C.Red, lh = 20.sp); Gap(12.dp) }
                val unknown = if (Repo.demo) emptyList() else unknownMaterials(p, print.filaments.map { it["type"].orEmpty() }, trays)
                if (unknown.isNotEmpty()) { T(unknownText(unknown) { trayLabel(it, isToolRack(p.model)) }, 14.sp, C.Orange, lh = 20.sp); Gap(12.dp) }
                rackWarnings.forEach { T(it, 14.sp, C.Orange, lh = 20.sp); Gap(12.dp) }
                T("Start ${print.name.removeSuffix(".gcode.3mf")} on ${p.name}?", 14.sp, C.Sub)
            }
        },
        confirmButton = {
            TextButton(onClick = {
                confirm = null
                val accepted = mismatches
                val warned = rackWarnings
                if (Repo.demo) {
                    Repo.act(err) { startPrint(p, "cache/${print.name}", 1, null, timelapse, leveling, flow) }
                    close(); Nav.stack.clear(); Nav.tab = 1
                } else {
                    val to = lan ?: return@TextButton err("Enter the printer's access code")
                    sending = true
                    scope.launch {
                        runCatching { sendStudioPrint(print, p.serial, to, timelapse, leveling, flow, held, accepted, shown = shown, rackAccepted = warned) }
                            .onSuccess { close(); Nav.stack.clear(); Nav.tab = 1 }
                            .onFailure { sending = false; err(failureText(it)) }
                    }
                }
            }) { T(if (mismatches.isNotEmpty()) "Print anyway" else "Start", color = if (mismatches.isNotEmpty()) C.Red else C.Accent, weight = FontWeight.Medium) }
        },
        dismissButton = { TextButton(onClick = { confirm = null }) { T("Cancel", color = C.Sub) } },
    ) }
    picking?.let { i ->
        print.filaments.getOrNull(i)?.let { f -> SpoolPicker(f, spools, holder, trays[i], { picking = null }) { tray ->
            val spool = spools.firstOrNull { it.first == tray }?.second
            if (spool != null) chosen[i] = PickedSpool(tray, spool) else if (tray == holder) chosen[i] = null
            picking = null
        } }
    }
}

/** Every spool loaded on the printer, to print one of the plate's filaments from. [holder]: an external holder without a set filament. */
@Composable
private fun SpoolPicker(filament: Map<String, String>, spools: List<Pair<Int, Spool>>, holder: Int?, current: Int, close: () -> Unit, choose: (Int) -> Unit) =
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
            holder?.let { tray ->
                Row(Modifier.fillMaxWidth().clip(RoundedCornerShape(10.dp)).clickable { choose(tray) }.padding(vertical = 10.dp), verticalAlignment = Alignment.CenterVertically) {
                    T(trayLabel(tray), 14.sp, modifier = Modifier.weight(1f)); T("Filament not set", 13.sp, C.Sub)
                }
            }
        }
        Gap(20.dp)
    }

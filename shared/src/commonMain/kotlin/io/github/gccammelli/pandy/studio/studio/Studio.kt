// SPDX-License-Identifier: MIT
// Copyright (c) Giancarlo Cammelli
package io.github.gccammelli.pandy.studio.studio

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateListOf
import androidx.compose.runtime.mutableStateMapOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import io.github.gccammelli.pandy.studio.Platform
import io.github.gccammelli.pandy.studio.gcode.GcodeModel
import io.github.gccammelli.pandy.studio.gcode.GcodeParser
import io.github.gccammelli.pandy.studio.io.Stl
import io.github.gccammelli.pandy.studio.io.ThreeMf
import io.github.gccammelli.pandy.studio.io.Zip
import io.github.gccammelli.pandy.studio.io.SceneObject
import io.github.gccammelli.pandy.studio.layers.LayerHeights
import io.github.gccammelli.pandy.studio.layers.LayerInput
import io.github.gccammelli.pandy.studio.layers.LayerLimits
import io.github.gccammelli.pandy.studio.layers.LayerPlanner
import io.github.gccammelli.pandy.studio.layers.PlateLayers
import io.github.gccammelli.pandy.studio.model.Mat4
import io.github.gccammelli.pandy.studio.slicer.ANY_NOZZLE
import io.github.gccammelli.pandy.studio.slicer.FilamentChanges
import io.github.gccammelli.pandy.studio.slicer.FilamentPreset
import io.github.gccammelli.pandy.studio.slicer.FilamentPresets
import io.github.gccammelli.pandy.studio.slicer.OptionDef
import io.github.gccammelli.pandy.studio.slicer.Preset
import io.github.gccammelli.pandy.studio.slicer.PresetLibrary
import io.github.gccammelli.pandy.studio.slicer.PrinterModel
import io.github.gccammelli.pandy.studio.slicer.Safety
import io.github.gccammelli.pandy.studio.slicer.SettingsPage
import io.github.gccammelli.pandy.studio.slicer.Setting
import io.github.gccammelli.pandy.studio.slicer.SliceJob
import io.github.gccammelli.pandy.studio.slicer.SliceRun
import io.github.gccammelli.pandy.studio.slicer.SlicedFilament
import io.github.gccammelli.pandy.studio.slicer.changedValue
import io.github.gccammelli.pandy.studio.slicer.filamentOption
import io.github.gccammelli.pandy.studio.slicer.filamentPages
import io.github.gccammelli.pandy.studio.slicer.nozzleVariants
import io.github.gccammelli.pandy.studio.slicer.offersFilament
import io.github.gccammelli.pandy.studio.slicer.perNozzle
import io.github.gccammelli.pandy.studio.slicer.sameValue
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

sealed class SliceState {
    data object Idle : SliceState()
    data class Running(val status: String, val progress: Float?) : SliceState()
    /**
     * [warnings]: why the plate must not be printed. What the slicer itself warned about is in [run]'s warnings, and doesn't stop a print.
     * [nozzleVolumeTypes]: the nozzle flow types it was sliced for ([SliceJob.nozzleVolumeTypes]; null is Standard).
     */
    class Done(val run: SliceRun, val gcode: GcodeModel, val warnings: List<String>, val nozzleVolumeTypes: List<String>? = null, val layers: PlateLayers? = null,
        /** The filaments it prints with, as the sliced file lists them; null when it doesn't. */
        val filaments: List<SlicedFilament>? = null) : SliceState()
    /** [pluginUpdate]: the slicer plugin is too old for this slice; a newer one fixes it. */
    data class Failed(val message: String, val pluginUpdate: Boolean = false) : SliceState()
}

enum class BuildPlate(val slicerName: String, val shortLabel: String, val temperatureKey: String) {
    COOL("Cool Plate", "Cool", "cool_plate_temp"),
    ENGINEERING("Engineering Plate", "Engineering", "eng_plate_temp"),
    HIGH_TEMP("High Temp Plate", "High Temp", "hot_plate_temp"),
    TEXTURED_PEI("Textured PEI Plate", "Textured PEI", "textured_plate_temp"),
}

/**
 * The spool a plate's filament was picked from: the printer (its serial), the tray, and what the tray held then.
 * [nozzle]: the only nozzle its AMS feeds on a two-nozzle printer ("left", "right"), null when that isn't known.
 */
data class SpoolSource(val printer: String, val tray: Int, val type: String, val color: Long, val filamentId: String, val nozzle: String? = null)

/** The app's state: presets, the plate, the user's setting changes and the last slice. */
class Studio(private var platform: Platform, private val scope: CoroutineScope) {
    val scene = Scene()
    /** Turning objects: by hand, onto a side, or the way they print best. */
    val orienter = Orienter(this, scope)
    var library by mutableStateOf<PresetLibrary?>(null); private set
    var schema by mutableStateOf<io.github.gccammelli.pandy.studio.slicer.Schema?>(null); private set
    var printers by mutableStateOf<List<PrinterModel>>(emptyList()); private set
    var printer by mutableStateOf<Preset?>(null); private set
    var plate by mutableStateOf(BuildPlate.TEXTURED_PEI); private set
    var processes by mutableStateOf<List<Preset>>(emptyList()); private set
    var process by mutableStateOf<Preset?>(null); private set
    var filamentChoices by mutableStateOf<List<Preset>>(emptyList()); private set
    /** The plate's filaments (AMS slots), each a system preset and a display colour. */
    val filaments = mutableStateListOf<Pair<Preset, String>>()
    /** The spool a filament slot was picked from, with the preset and colour it gave the slot. */
    private data class FromSpool(val source: SpoolSource, val preset: String, val color: String)
    private val fromSpools = mutableStateMapOf<Int, FromSpool>()
    /** The nozzle the user chose for a filament slot on a two-nozzle printer ("left", "right"). */
    private val chosenNozzles = mutableStateMapOf<Int, String>()
    /** A filament slot's changed settings, and the name of the user's preset they were taken from or saved as. */
    private data class Tuned(val changes: FilamentChanges, val preset: String? = null)
    private val tuned = mutableStateMapOf<Int, Tuned>()
    /** The user's filament presets for this engine, for every printer; null when they can't be read ([saveFilamentPreset]). */
    private var filamentPresets by mutableStateOf<List<FilamentPreset>?>(emptyList())
    /** Something the user should know that isn't about the slice: changed settings that no longer apply. */
    var notice by mutableStateOf<String?>(null)
    /** The user's process changes over the selected process preset, as Bambu Studio marks them modified. */
    val overrides = mutableStateMapOf<String, Setting>()
    var state by mutableStateOf<SliceState>(SliceState.Idle)
    var loadError by mutableStateOf<String?>(null)
    var engine by mutableStateOf<io.github.gccammelli.pandy.studio.slicer.EngineInfo?>(null); private set
    var engines by mutableStateOf<List<io.github.gccammelli.pandy.studio.slicer.EngineChoice>>(emptyList()); private set
    var loading by mutableStateOf(false); private set
    private var sliceJob: Job? = null
    /** The connected printer (its serial), its preset and the flow type of each of its nozzles (left first; null: it hasn't said), as it reports them. */
    private data class Connected(val printer: String?, val preset: String, val types: List<String?>) {
        /** [types] once every nozzle has said, else null. */
        val allTypes: List<String>? get() = types.filterNotNull().takeIf { it.isNotEmpty() && it.size == types.size }

        /** This report, with what [earlier] said for the nozzles this one leaves out. */
        fun filledFrom(earlier: Connected?): Connected = when {
            earlier == null || earlier.printer != printer || earlier.preset != preset -> this
            types.isEmpty() -> copy(types = earlier.types)
            else -> copy(types = types.mapIndexed { i, t -> t ?: earlier.types.getOrNull(i) })
        }
    }
    private var connected by mutableStateOf<Connected?>(null)
    /** The nozzle flow types the user chose for [preset] (left first), used instead of what the printer said it had then ([over]). */
    private data class ChosenFlow(val preset: String, val types: List<String>, val over: Connected?)
    private var chosenFlow by mutableStateOf<ChosenFlow?>(null)
    /** The host the tab started with keeps the engine choice, whichever engine's settings are in use. */
    private val root = platform
    private var restored = false

    /** Keep the model geometry, discard settings and preview from the previous engine. */
    fun chooseEngine(id: String, reload: Boolean = false): Job? {
        require(!loading && state !is SliceState.Running) { "Wait for the current operation to finish." }
        require(engines.any { it.id == id }) { "This engine is not installed." }
        if (engine?.id == id && !reload) return null
        val next = platform.forEngine(id)
        val preferred = printer?.name
        invalidate()
        platform = next
        library = null; schema = null; engine = null; printer = null; process = null
        scene.bed = Bed() // the previous printer's bed must not stay if the new engine fails to load
        printers = emptyList(); processes = emptyList(); filamentChoices = emptyList()
        val changed = tuned.filterValues { it.changes.isNotEmpty() }.keys.sorted().mapNotNull { i -> filamentIn(i)?.let { tuned[i]?.preset ?: shortName(it) } }.distinct()
        notice = if (changed.isEmpty()) null else "The changed filament settings (${changed.joinToString(", ")}) are not carried over to another slicer. " +
            "Your saved presets stay with the slicer they were made for."
        overrides.clear(); filaments.clear(); fromSpools.clear(); chosenNozzles.clear(); tuned.clear(); syncColors()
        scene.allObjects.forEach { it.filament = 0 }
        return load(preferred, preferRequested = true)
    }

    /** [preferredPrinter]: the preset to start with when the user hasn't chosen one (the connected printer's). */
    fun load(preferredPrinter: String? = null, preferRequested: Boolean = false) = scope.launch {
        loadError = null
        loading = true
        runCatching {
            sliceJob?.join()
            var info = platform.engineInfo()
            engines = platform.engines()
            var remembered = false
            if (!restored) {
                restored = true
                val saved = root.loadSetting("engine")
                if (saved != null && saved != info.id && engines.any { it.id == saved }) {
                    platform = platform.forEngine(saved)
                    remembered = true
                }
            }
            // A remembered engine that no longer loads must not lock the tab: open with the plugin's own
            // default instead. The choice stays saved, so the engine is back once it works again.
            val (lib, loadedPrinters, loadedSchema) = try {
                if (remembered) info = platform.engineInfo()
                open()
            } catch (e: Exception) {
                if (!remembered || e is kotlinx.coroutines.CancellationException) throw e
                platform = root
                info = platform.engineInfo()
                open()
            }
            schema = loadedSchema
            library = lib
            printers = loadedPrinters
            filamentPresets = FilamentPresets.read(platform.loadSetting(FILAMENT_PRESETS))
            plate = BuildPlate.values().firstOrNull { it.slicerName == platform.loadSetting("plate") } ?: BuildPlate.TEXTURED_PEI
            val saved = platform.loadSetting("printer")
            val requested = printers.flatMap { it.nozzles }.firstOrNull { it.name == preferredPrinter }
            val p = (if (preferRequested) requested else null)
                ?: printers.flatMap { it.nozzles }.firstOrNull { it.name == saved }
                ?: printers.flatMap { it.nozzles }.firstOrNull { it.name == preferredPrinter }
                ?: printers.flatMap { it.nozzles }.firstOrNull { it.name == "Bambu Lab X1 Carbon 0.4 nozzle" }
                ?: printers.firstOrNull()?.nozzles?.firstOrNull()
                ?: error("No printer profiles were found.")
            choosePrinter(p)
            engine = info
            if (!remembered || platform !== root) root.saveSetting("engine", info.id)
        }.onFailure { loadError = it.message ?: it.toString() }
        loading = false
    }

    private suspend fun open(): Triple<PresetLibrary, List<PrinterModel>, io.github.gccammelli.pandy.studio.slicer.Schema> {
        val source = platform.profiles()
        val (lib, loadedPrinters) = withContext(Dispatchers.Default) {
            val l = PresetLibrary(source)
            val p = l.printers()
            require(p.isNotEmpty()) { "No printer profiles were found." }
            l to p
        }
        return Triple(lib, loadedPrinters, withContext(Dispatchers.Default) { io.github.gccammelli.pandy.studio.slicer.Schema.load(source) })
    }

    fun choosePrinter(p: Preset) {
        val lib = library ?: return
        printer = p
        // Another preset, or the same one from an engine whose profile lacks a chosen type: the choice is forgotten.
        chosenFlow = chosenFlow?.takeIf { c -> c.preset == p.name && c.types.zip(nozzleFlowOptions()).all { (type, offered) -> type in offered } }
        platform.saveSetting("printer", p.name)
        scene.bed = io.github.gccammelli.pandy.studio.studio.Bed.of((p["printable_area"] as? Setting.Many)?.values, p.string("printable_height"),
            (p["bed_exclude_area"] as? Setting.Many)?.values)
        loadPlate(p)
        processes = lib.processes(p.name)
        process = processes.firstOrNull { it.name == p.string("default_print_profile") } ?: processes.firstOrNull { it.name.startsWith("0.20mm Standard") } ?: processes.firstOrNull()
        filamentChoices = lib.filaments(p.name).sortedWith(compareBy({ !it.name.startsWith("Bambu") }, { it.name }))
        val default = (p["default_filament_profile"] as? Setting.Many)?.values?.firstOrNull() ?: p.string("default_filament_profile")
        val before = filaments.map { it.first }
        val keep = filaments.map { (f, c) -> (filamentChoices.firstOrNull { it.name.substringBefore(" @") == f.name.substringBefore(" @") } ?: f) to c }
        filaments.clear()
        if (keep.isNotEmpty() && keep.all { (f, _) -> f in filamentChoices }) filaments.addAll(keep)
        else if (keep.size > 1 && filamentChoices.isNotEmpty()) {
            // The objects keep their filament numbers, so each slot stays: with its material's generic profile where this printer has one.
            val fallback = filamentChoices.firstOrNull { it.name == default } ?: filamentChoices.first()
            filaments.addAll(keep.map { (f, c) ->
                (if (f in filamentChoices) f else filamentChoices.firstOrNull { it.name.startsWith("Generic ") && it.string("filament_type") == f.string("filament_type") } ?: fallback) to c
            })
        } else {
            fromSpools.clear()
            (filamentChoices.firstOrNull { it.name == default } ?: filamentChoices.firstOrNull())?.let { filaments.add(it to colorOf(it)) }
        }
        dropForeignSettings(before)
        syncColors(); invalidate()
    }

    /** The chosen printer with its nozzle sizes. */
    val model: PrinterModel? get() = printers.firstOrNull { printer in it.nozzles }

    /** The connected printer as the slicer names it ("X1 Carbon"), or null while Pandy doesn't know its nozzle size. */
    val connectedModel: String? get() = connected?.let { modelName(it.preset) }

    /** A printer preset's name without its nozzle size: "Bambu Lab X1 Carbon 0.4 nozzle" is "X1 Carbon". */
    private fun modelName(preset: String) = preset.removePrefix("Bambu Lab ").replace(Regex(" [0-9.]+ nozzle$"), "")

    /** Whether the engine has a preset for the connected printer and its nozzle size; true while that isn't known. */
    val connectedSupported: Boolean get() = printers.isEmpty() || connected.let { c -> c == null || printers.any { m -> m.nozzles.any { it.name == c.preset } } }

    /** Switches to printer [m]: with the nozzle size it reports if it is the connected one, else the current size if it has it. */
    fun chooseModel(m: PrinterModel) {
        if (m == model) return
        choosePrinter(m.nozzles.firstOrNull { it.name == connected?.preset } ?: m.nozzle(printer?.nozzleDiameter))
    }

    /** Switches the chosen printer to another of its nozzle sizes. */
    fun chooseNozzle(p: Preset) { if (p != printer) choosePrinter(p) }

    /** The flow types each nozzle of the chosen printer can be sliced for, left first. */
    fun nozzleFlowOptions(): List<List<String>> {
        val p = printer ?: return emptyList()
        val kinds = list(p, "extruder_type"); val variants = list(p, "extruder_variant_list")
        val types = io.github.gccammelli.pandy.studio.slicer.SliceJob.NOZZLE_VOLUME_TYPES
        val profile = List(list(p, "nozzle_diameter").size.coerceAtLeast(1)) { i ->
            val own = variants.getOrElse(i) { "" }.split(',').map(String::trim)
            types.filter { "${kinds.getOrElse(i) { "Direct Drive" }} $it" in own }
        }
        return io.github.gccammelli.pandy.nozzleFlowOptions(p.name.removePrefix("Bambu Lab "), p.nozzleDiameter, profile)
    }

    /** The flow type each nozzle is sliced for, left first, Standard ones included. */
    fun nozzleFlow(): List<String> = nozzleVolumeTypes() ?: List(nozzleFlowOptions().size) { io.github.gccammelli.pandy.STANDARD_FLOW }

    /** Slices nozzle [index] (0 is the left one) for [type], whatever the connected printer reports. */
    fun chooseNozzleFlow(index: Int, type: String) {
        val p = printer ?: return
        if (type !in nozzleFlowOptions().getOrElse(index) { return }) return
        val now = nozzleFlow()
        if (now[index] == type) return
        chosenFlow = ChosenFlow(p.name, now.toMutableList().also { it[index] = type }, connected?.takeIf { it.preset == p.name })
        invalidate()
    }

    /** The connected printer's own nozzles as "0.6 mm, High Flow", when the chosen preset or flow types differ from them; else null. */
    fun nozzleMismatch(): String? {
        val c = connected ?: return null
        val p = printer ?: return null
        if (modelName(c.preset) != modelName(p.name)) return null // another printer altogether
        // A nozzle that hasn't said its type doesn't hide what the other one said.
        val flows = nozzleFlow()
        if (c.preset == p.name && c.types.withIndex().all { (i, t) -> t == null || t == flows.getOrNull(i) }) return null
        val flow = c.allTypes?.let { ", ${io.github.gccammelli.pandy.nozzleFlowName(it)}" }
            ?: listOf("left", "right").zip(c.types).firstOrNull { it.second != null }?.let { (side, t) -> ", $t $side" }.orEmpty()
        // From the name: the engine may have no preset for this size.
        return "${c.preset.removeSuffix(" nozzle").substringAfterLast(' ')} mm$flow"
    }

    private var plateJob: Job? = null

    /** Draws the printer's own plate when the plugin carries its model; the plain rectangle stays otherwise. */
    private fun loadPlate(p: Preset) {
        plateJob?.cancel()
        val host = platform
        plateJob = scope.launch {
            val mesh = runCatching {
                val model = p.string("printer_model") ?: return@runCatching null
                val file = host.profiles().read("profiles/BBL/machine/$model.json")
                    ?.let { kotlinx.serialization.json.Json.parseToJsonElement(it) as? kotlinx.serialization.json.JsonObject }
                    ?.get("bed_model")?.let { (it as? kotlinx.serialization.json.JsonPrimitive)?.content } ?: return@runCatching null
                host.plateModel(file)?.let { withContext(Dispatchers.Default) { io.github.gccammelli.pandy.studio.io.Stl.read(it) } }
            }.getOrNull()
            if (printer == p && mesh != null) scene.bed = scene.bed.copy(plate = mesh)
        }
    }

    /**
     * The printer Pandy is connected to ([printer]: its serial): its preset ([io.github.gccammelli.pandy.printerPreset], null
     * while its nozzle size is unreported) and the flow type of each nozzle ([io.github.gccammelli.pandy.nozzleFlows], null
     * for one that hasn't said). A plate for that preset is sliced for those nozzles.
     */
    fun setConnectedNozzles(preset: String?, types: List<String?>?, printer: String? = null) {
        // A printer that stops reporting (offline, reconnecting) keeps what it said last: the slice isn't thrown away for
        // it, and a nozzle that did report still counts. Another printer of the same model doesn't inherit them.
        val last = connected?.takeIf { printer != null && it.printer == printer }
        val p = preset ?: last?.preset // its nozzle size unreported: the last preset stays
        val before = nozzleVolumeTypes()
        val reported = p?.let { Connected(printer, it, types.orEmpty()).filledFrom(last) }
        if (reported != null) chosenFlow = chosenFlow?.after(reported)
        connected = reported
        if (nozzleVolumeTypes() != before) invalidate()
    }

    /**
     * This choice once the connected printer says it has [now], or null when that replaces it. A choice is for one printer:
     * the one it was chosen over, or else the first that reports its preset. It ends when that printer reports a nozzle
     * of another size or type than before, or when another printer reports the preset.
     */
    private fun ChosenFlow.after(now: Connected): ChosenFlow? = when {
        // Pandy showing a printer the choice isn't for changes nothing.
        now.preset != preset -> takeIf { over == null || over.printer != now.printer }
        over == null -> copy(over = now)
        over.printer != now.printer -> null
        // What a nozzle says first isn't a change; each counts by itself, as the other may not have said yet.
        over.types.zip(now.types).any { (was, type) -> was != null && type != null && was != type } -> null
        else -> copy(over = now.filledFrom(over))
    }

    /**
     * The nozzle flow types the plate is sliced for: the user's choice, else the connected printer's when it is the
     * chosen printer, if a nozzle isn't Standard. Null slices for Standard nozzles, as before the slicer knew about them.
     */
    fun nozzleVolumeTypes(): List<String>? = flowFor()?.second

    /** The chosen printer and the flow types its plate is sliced for ([nozzleVolumeTypes]), or null. */
    private fun flowFor(): Pair<Preset, List<String>>? {
        val p = printer ?: return null
        val wanted = chosenFlow?.takeIf { it.preset == p.name }?.types ?: connected?.takeIf { it.preset == p.name }?.allTypes
        val types = wanted?.takeIf { t -> t.any { it != io.github.gccammelli.pandy.STANDARD_FLOW } } ?: return null
        return (p to types).takeIf { types.size == list(p, "nozzle_diameter").size.coerceAtLeast(1) }
    }

    /** Why the chosen printer's profile can't slice for the connected printer's nozzles, or null. */
    fun nozzleProblem(): String? {
        val (p, types) = flowFor() ?: return null
        val kinds = list(p, "extruder_type")
        // A profile without the list (none of Bambu's 02.08 ones) leaves the choice to the slicer.
        val variants = list(p, "extruder_variant_list").ifEmpty { return null }
        val i = types.indices.firstOrNull { i ->
            types[i] != io.github.gccammelli.pandy.STANDARD_FLOW &&
                "${kinds.getOrElse(i) { "Direct Drive" }} ${types[i]}" !in variants.getOrElse(i) { "" }.split(',').map(String::trim)
        } ?: return null
        val side = when { types.size == 1 -> ""; i == 0 -> " left"; else -> " right" }
        val article = if (types[i].first() in "AEIOU") "an" else "a"
        return "${p.name.removePrefix("Bambu Lab ")} has no slicer settings for $article ${types[i]} nozzle (the$side nozzle the printer reports). " +
            "Fit a nozzle the profile supports."
    }

    private fun list(p: Preset, key: String): List<String> = when (val v = p[key]) {
        is Setting.Many -> v.values
        null -> emptyList()
        else -> listOf(v.first)
    }

    fun chooseProcess(p: Preset) { process = p; invalidate() }

    fun choosePlate(p: BuildPlate) { plate = p; platform.saveSetting("plate", p.slicerName); invalidate() }

    fun incompatibleFilaments(plate: BuildPlate): List<Preset> = filaments.indices.filter { filamentValue(it, plate.temperatureKey)?.first?.toDoubleOrNull() == 0.0 }
        .map { filaments[it].first }.distinctBy { it.name }

    // ---------- A filament's own settings ----------

    private val engineId: String? get() = engine?.id
    private fun filamentIn(slot: Int): Preset? = filaments.getOrNull(slot)?.first
    private fun changesOf(slot: Int): FilamentChanges = tuned[slot]?.changes ?: emptyMap()
    private fun perNozzle(f: Preset, key: String): Boolean = perNozzle(f, key, engineId)
    private fun offers(f: Preset, key: String): Boolean = schema?.offersFilament(key, f, printer) == true
    private fun changed(f: Preset, key: String, change: Map<String, String>): Setting = changedValue(f, key, change, engineId)

    /** Filament [slot]'s value of [key] as the slice will use it: the user's change over the slicer's preset. */
    fun filamentValue(slot: Int, key: String): Setting? {
        val f = filamentIn(slot) ?: return null
        val change = changesOf(slot)[key] ?: return f[key]
        return changed(f, key, change)
    }

    /** The nozzle variants ("Direct Drive High Flow") filament [slot] is printed with; empty when its preset doesn't tell them apart. */
    private fun variantsInUse(slot: Int, f: Preset): Set<String> {
        val p = printer ?: return emptySet()
        val own = nozzleVariants(f)
        if (own.isEmpty()) return emptySet()
        val kinds = list(p, "extruder_type")
        val nozzle = filamentMap()?.getOrNull(slot)?.minus(1)
        val used = nozzleFlow().mapIndexedNotNull { i, type -> if (nozzle == null || nozzle == i) "${kinds.getOrElse(i) { "Direct Drive" }} $type" else null }
        // A nozzle the preset has nothing for is sliced with its first values.
        return used.mapTo(LinkedHashSet()) { v -> if (v in own) v else own.first() }
    }

    /** "High Flow", "Standard and High Flow": the nozzles whose values of [key] filament [slot] shows and changes; null when it has one value for all. */
    fun filamentNozzles(slot: Int, key: String): String? {
        val f = filamentIn(slot) ?: return null
        return if (perNozzle(f, key)) variantsInUse(slot, f).joinToString(" and ") { it.removePrefix("Direct Drive ") } else null
    }

    private fun inUse(slot: Int, key: String, value: Setting?): List<String> {
        val f = filamentIn(slot) ?: return emptyList()
        val v = value ?: schema?.get(key)?.defaultSetting ?: return emptyList()
        if (v !is Setting.Many || !perNozzle(f, key)) return listOfNotNull(v.first)
        val variants = nozzleVariants(f); val used = variantsInUse(slot, f)
        return v.values.filterIndexed { i, _ -> variants[i] in used }.distinct()
    }

    /** What the slice uses for [key] of filament [slot] on the nozzles in use: one value, two where the nozzles differ, none when nobody says. */
    fun filamentShown(slot: Int, key: String): List<String> = inUse(slot, key, filamentValue(slot, key))

    /** The same without the user's changes. */
    fun filamentUnchanged(slot: Int, key: String): List<String> = inUse(slot, key, filamentIn(slot)?.get(key))

    /** Whether filament [slot]'s preset names [key], rather than leaving it to the engine. */
    fun filamentNamed(slot: Int, key: String): Boolean = filamentIn(slot)?.get(key) != null

    /** The settings of filament [slot] that the user changed for the nozzles in use. */
    fun changedFilamentSettings(slot: Int): Set<String> {
        val f = filamentIn(slot) ?: return emptySet()
        val used = variantsInUse(slot, f) + ANY_NOZZLE
        return changesOf(slot).filter { (key, change) -> !perNozzle(f, key) || change.keys.any { it in used } }.keys
    }

    /** The pages of settings for filament [slot]. */
    fun filamentPages(slot: Int): List<SettingsPage> {
        val s = schema ?: return emptyList()
        val f = filamentIn(slot) ?: return emptyList()
        return s.filamentPages(f, printer, plate.temperatureKey)
    }

    fun filamentOption(key: String): OptionDef? = schema?.filamentOption(key)

    /** Changes [key] of filament [slot] to [value] for the nozzles in use. A value that is the preset's own is no change. */
    fun setFilamentSetting(slot: Int, key: String, value: String) {
        val f = filamentIn(slot) ?: return
        if (!offers(f, key)) return
        if (!perNozzle(f, key)) {
            val same = filamentUnchanged(slot, key).any { sameValue(it, value) }
            return retune(slot, key, if (same) emptyMap() else mapOf(ANY_NOZZLE to value))
        }
        // The other nozzles keep what they have, and so do nozzles that only another version of the preset knows.
        val unknown = changesOf(slot)[key].orEmpty() - nozzleVariants(f) - ANY_NOZZLE
        val own = (f[key] as Setting.Many).values; val used = variantsInUse(slot, f)
        val now = (filamentValue(slot, key) as Setting.Many).values
        retune(slot, key, unknown + nozzleVariants(f).mapIndexed { i, v -> v to if (v in used) value else now[i] }.filterIndexed { i, (_, new) -> !sameValue(new, own[i]) }.toMap())
    }

    /** Puts [key] of filament [slot] back to the slicer's preset, for the nozzles in use. */
    fun resetFilamentSetting(slot: Int, key: String) {
        val f = filamentIn(slot) ?: return
        val change = changesOf(slot)[key] ?: return
        // A value for all nozzles, or for one the preset no longer tells apart, goes as a whole.
        retune(slot, key, if (!perNozzle(f, key) || ANY_NOZZLE in change) emptyMap() else change - variantsInUse(slot, f))
    }

    private fun retune(slot: Int, key: String, change: Map<String, String>) {
        val now = tuned[slot] ?: Tuned(emptyMap())
        val changes = if (change.isEmpty()) now.changes - key else now.changes + (key to change)
        if (changes.isEmpty() && now.preset == null) tuned.remove(slot) else tuned[slot] = now.copy(changes = changes)
        invalidate()
    }

    /** Filament [slot] as the slicer's preset has it. */
    fun resetFilament(slot: Int) { if (tuned.remove(slot) != null) invalidate() }

    /** The user's preset filament [slot] uses, or null. */
    fun filamentPreset(slot: Int): FilamentPreset? {
        val base = filamentIn(slot)?.name ?: return null
        val name = tuned[slot]?.preset ?: return null
        return savedPresets.firstOrNull { it.name == name && it.base == base }
    }

    /** Whether filament [slot] has changes that no preset of the user's holds. */
    fun filamentUnsaved(slot: Int): Boolean = changesOf(slot) != filamentPreset(slot)?.changes.orEmpty()

    private val savedPresets: List<FilamentPreset> get() = filamentPresets ?: emptyList()

    /** The user's filament presets for the chosen printer. */
    fun filamentPresets(): List<FilamentPreset> = savedPresets.filter { p -> filamentChoices.any { it.name == p.base } }

    /** How many of the user's filament presets are for other printers or nozzle sizes. */
    val otherFilamentPresets: Int get() = savedPresets.size - filamentPresets().size

    /** Why filament [slot]'s settings can't be saved as [name], or null. */
    fun presetNameProblem(slot: Int, name: String): String? {
        val base = filamentIn(slot)?.name ?: return "There is no such filament."
        val n = name.trim()
        return when {
            filamentPresets == null -> "Your saved filament presets can't be read, so nothing is saved over them."
            n.isEmpty() -> "Give the preset a name."
            n.length > FilamentPresets.MAX_NAME -> "Use at most ${FilamentPresets.MAX_NAME} characters."
            savedPresets.any { it.base == base && it.name.equals(n, ignoreCase = true) } -> "You already have a preset with this name."
            else -> null
        }
    }

    /** Saves filament [slot]'s settings as a new preset [name], which the slot then uses. False when the name won't do ([presetNameProblem]). */
    fun saveFilamentPreset(slot: Int, name: String): Boolean {
        if (presetNameProblem(slot, name) != null) return false
        val preset = FilamentPreset(name.trim(), filaments[slot].first.name, changesOf(slot))
        keep(savedPresets + preset)
        tuned[slot] = Tuned(preset.changes, preset.name)
        return true
    }

    /** Saves filament [slot]'s settings in the preset it uses. Other filaments that use it as it was follow. */
    fun updateFilamentPreset(slot: Int) {
        val old = filamentPreset(slot) ?: return
        val new = old.copy(changes = changesOf(slot))
        if (new == old) return
        val others = tuned.keys.filter { filamentPreset(it) == old && !filamentUnsaved(it) }
        keep(savedPresets - old + new)
        others.forEach { tuned[it] = Tuned(new.changes, new.name) }
        if (others.isNotEmpty()) invalidate()
    }

    /** Deletes the preset filament [slot] uses. Filaments that use it keep its settings, as changes nobody saved. */
    fun deleteFilamentPreset(slot: Int) {
        val old = filamentPreset(slot) ?: return
        val users = tuned.keys.filter { filamentPreset(it) == old }
        keep(savedPresets - old)
        users.forEach { i ->
            val changes = changesOf(i)
            if (changes.isEmpty()) tuned.remove(i) else tuned[i] = Tuned(changes)
        }
    }

    private fun keep(presets: List<FilamentPreset>) {
        val sorted = presets.sortedBy { it.name.lowercase() }
        filamentPresets = sorted
        platform.saveSetting(FILAMENT_PRESETS, FilamentPresets.write(sorted))
    }

    /** Prints filament [slot] with the user's preset [p]. A slot that has its base already keeps its spool. */
    fun chooseFilamentPreset(slot: Int, p: FilamentPreset, color: String? = null) {
        val base = filamentChoices.firstOrNull { it.name == p.base } ?: return
        val at = slot.coerceAtMost(filaments.size)
        if (filamentIn(at)?.name != base.name) setFilament(at, base, color ?: colorOf(base))
        else if (tuned[at]?.preset == p.name) return // it is in use: picking it again must not undo what was changed since
        tuned[at] = Tuned(p.changes, p.name)
        invalidate()
    }

    /**
     * After a change of printer or nozzle size, [before] being the filaments until then: changes made to a preset only fit
     * that one, so a slot that got another preset loses them, and the user is told. A preset the user saved under the same
     * name for the new one takes over.
     */
    private fun dropForeignSettings(before: List<Preset>) {
        val lost = ArrayList<String>()
        val replaced = ArrayList<String>()
        before.forEachIndexed { slot, was ->
            val now = filamentIn(slot)?.name
            val old = tuned[slot]
            if (old == null || now == was.name) return@forEachIndexed
            tuned.remove(slot)
            val same = savedPresets.firstOrNull { it.name == old.preset && it.base == now }
            if (same != null) {
                tuned[slot] = Tuned(same.changes, same.name)
                // Changes made since the preset was saved go with the old one, and the one taking over doesn't have them.
                if (savedPresets.any { it.name == old.preset && it.base == was.name && it.changes != old.changes }) replaced += same.name
            } else if (old.changes.isNotEmpty()) lost += old.preset ?: shortName(was)
        }
        val said = listOfNotNull(
            lost.takeIf { it.isNotEmpty() }?.let { "The changed filament settings (${it.distinct().joinToString(", ")}) were for the other printer or nozzle. This one uses the slicer's own." },
            replaced.takeIf { it.isNotEmpty() }?.let { "Unsaved filament changes were for the other printer or nozzle. Your saved ${it.distinct().joinToString(", ")} for this one is used." })
        if (said.isNotEmpty()) notice = said.joinToString(" ")
    }

    /**
     * What is unusual about [value] for [key] of filament [slot], or null: a nozzle temperature outside the range the
     * slicer's preset gives for the material. Bambu Studio warns about it too, and slices it.
     */
    fun filamentCaution(slot: Int, key: String, value: String): String? {
        if (key != "nozzle_temperature" && key != "nozzle_temperature_initial_layer") return null
        val f = filamentIn(slot) ?: return null
        val t = value.trim().toDoubleOrNull() ?: return null
        val (low, high) = listOf("low", "high").mapNotNull { f.string("nozzle_temperature_range_$it")?.toDoubleOrNull() }.takeIf { it.size == 2 } ?: return null
        if (high <= low || t in low..high) return null
        return "${shortName(f)} is made for ${low.toInt()} to ${high.toInt()} °C. " + if (t < low) "Colder, it may not melt and can clog the nozzle." else "Hotter, it can burn and clog the nozzle."
    }

    /** [from]: the loaded spool it was picked from, which the print sheet then offers first. */
    fun setFilament(slot: Int, preset: Preset, color: String = colorOf(preset), from: SpoolSource? = null) {
        val at = slot.coerceAtMost(filaments.size)
        // The same filament keeps the changes made to it, so picking it again loses nothing. Picking it from the list
        // while one of the user's presets is in use goes back to the slicer's own.
        if (filamentIn(at)?.name != preset.name || from == null && tuned[at]?.preset != null) tuned.remove(at)
        if (at < filaments.size) filaments[at] = preset to color else filaments.add(preset to color)
        if (from != null) fromSpools[at] = FromSpool(from, shortName(preset), color) else fromSpools.remove(at)
        chosenNozzles.remove(at).takeIf { from == null }?.let { chosenNozzles[at] = it } // a spool brings its own nozzle
        syncColors(); invalidate()
    }

    /** A preset's name without the printer it is for: the same filament keeps it when another nozzle or printer is chosen. */
    private fun shortName(p: Preset) = p.name.substringBefore(" @")

    /** The loaded spool filament [slot] was picked from, while the slot still has that spool's preset and colour. */
    fun spoolOf(slot: Int): SpoolSource? {
        val (preset, color) = filaments.getOrNull(slot) ?: return null
        return fromSpools[slot]?.takeIf { it.preset == shortName(preset) && it.color == color }?.source
    }

    fun setColor(slot: Int, color: String) {
        val (preset, before) = filaments.getOrNull(slot) ?: return
        // Another colour is no longer the spool it was picked from, but still goes through the nozzle that spool fed.
        val fed = spoolOf(slot)?.nozzle?.takeIf { before != color }
        filaments[slot] = preset to color; syncColors()
        if (fed != null && slot !in chosenNozzles) chosenNozzles[slot] = fed
        if (filaments.size > 1 && before != color) invalidate() // how much a filament change flushes depends on both colours
    }

    /** Whether the chosen printer has two nozzles, each with its own filaments. */
    val twoNozzles: Boolean get() = printer?.let { list(it, "nozzle_diameter").size == 2 } == true

    /** The nozzle chosen for filament [slot] ("left", "right"), or null while Pandy or the slicer picks it. */
    fun chosenNozzle(slot: Int): String? = chosenNozzles[slot]

    fun chooseNozzle(slot: Int, nozzle: String?) {
        if (chosenNozzles[slot] == nozzle) return
        if (nozzle == null) chosenNozzles.remove(slot) else chosenNozzles[slot] = nozzle
        invalidate()
    }

    /**
     * The nozzle each filament is printed with (1 left, 2 right) on a two-nozzle printer: the one chosen, else the one its
     * spool's AMS feeds. The rest go to the first nozzle that is known. Null leaves it to the slicer, which doesn't know
     * what is loaded where.
     */
    private fun filamentMap(): List<Int>? {
        if (!twoNozzles || filaments.size < 2) return null
        val known = filaments.indices.map { chosenNozzles[it] ?: spoolOf(it)?.nozzle }
        val rest = known.firstNotNullOfOrNull { it } ?: return null
        return known.map { if ((it ?: rest) == "left") 1 else 2 }
    }

    /** Prints object [id] with filament [slot]. */
    fun chooseFilament(id: Long, slot: Int) {
        val o = scene.allObjects.firstOrNull { it.id == id } ?: return
        if (slot !in filaments.indices || o.filament == slot) return
        o.filament = slot; scene.touch(); invalidate()
    }

    fun removeFilament(slot: Int) {
        if (filaments.size <= 1) return
        filaments.removeAt(slot)
        closeGap(fromSpools, slot); closeGap(chosenNozzles, slot); closeGap(tuned, slot)
        // Settings that name a filament by its number follow it too; one that named this filament is back to its default.
        for (key in FILAMENT_NUMBERS) {
            val number = overrides[key]?.first?.toIntOrNull() ?: continue
            if (number == slot + 1) overrides.remove(key)
            else if (number > slot + 1) set(key, Setting.One("${number - 1}"))
        }
        scene.allObjects.forEach { o ->
            if (o.filament == slot) o.filament = 0 else if (o.filament > slot) o.filament -= 1 // still the same filament
            if (o.filament >= filaments.size) o.filament = 0
        }
        syncColors(); invalidate()
    }

    private fun <T> closeGap(slots: MutableMap<Int, T>, removed: Int) {
        val later = slots.filterKeys { it > removed }.mapKeys { it.key - 1 }
        slots.keys.filter { it >= removed }.forEach { slots.remove(it) }
        slots.putAll(later)
    }

    private fun syncColors() { scene.colors = filaments.map { it.second }; scene.touch() }
    private fun colorOf(p: Preset) = p.string("default_filament_colour")?.takeIf { it.startsWith("#") } ?: "#E0409C"

    /** The value the slice will use for a process option: the user's change, else the preset's. */
    fun value(key: String): Setting? = overrides[key] ?: process?.get(key)

    /** What the user gets without a change: the preset's value, else the engine's own default where the add-on tells it. */
    fun unchanged(key: String): Setting? = process?.get(key) ?: schema?.get(key)?.defaultSetting

    fun set(key: String, value: Setting) {
        if (key in io.github.gccammelli.pandy.studio.slicer.BLOCKED_OPTIONS) return
        if (unchanged(key) == value) overrides.remove(key) else overrides[key] = value
        invalidate()
    }

    fun reset(key: String) { overrides.remove(key); invalidate() }

    /** Any change to the plate or settings makes the last slice stale. */
    fun invalidate() {
        sliceJob?.cancel()
        if (state !is SliceState.Idle) state = SliceState.Idle
        if (scene.mode == ViewMode.PREVIEW) scene.mode = ViewMode.PREPARE
        scene.preview = null
    }

    /** Puts a sample model on the plate being edited, or, with [replace], in place of everything in the editor. */
    fun addSample(name: String, mesh: io.github.gccammelli.pandy.studio.model.Mesh, replace: Boolean = false) {
        allOrNothing {
            val po = PlateObject.of(scene.newId(), SceneObject(name, mesh, Mat4.identity()))
            po.x = scene.bed.centerX; po.y = scene.bed.centerY
            if (replace) scene.replacePlates(listOf(ScenePlate()))
            scene.add(po)
            if (scene.objects.size > 1) arrangePlate()
        }
        invalidate()
    }

    /**
     * Makes a [change] to the scene all at once. When it fails on the way (out of memory), the plates, where everything
     * stands on them, the plate being edited and the selection are as they were: a project can't be got back.
     */
    private fun allOrNothing(change: () -> Unit) = androidx.compose.runtime.snapshots.Snapshot.withMutableSnapshot(change)

    fun duplicate(id: Long) {
        val o = scene.objects.firstOrNull { it.id == id } ?: return
        scene.add(o.copy(scene.newId())); arrangePlate(); invalidate()
    }

    /**
     * Puts a file's models on the plate being edited. A 3MF project (its own plates and print settings, as MakerWorld's)
     * adds its plates after the others, geometry and placement only: Studio slices them with its own settings; its
     * plate [plate] (plater id) becomes the one being edited. With [replace] the file takes the place of everything in
     * the editor instead. A file that can't be read throws before anything changes. Reading a big file takes long: on
     * the main thread, read it elsewhere with [ModelFile.read] and only add it here.
     */
    fun addFile(name: String, bytes: ByteArray, plate: Int = 1, replace: Boolean = false) = addFile(ModelFile.read(name, bytes), plate, replace)

    /**
     * Puts a file that has been read in the editor. One with parts that aren't solid is refused, unless the user agreed
     * to open it [withoutHelpers] and it keeps its shape then.
     */
    fun addFile(file: ModelFile, plate: Int, replace: Boolean, withoutHelpers: Boolean = false) {
        require(file.helpers.isEmpty || withoutHelpers && file.helpers.canBeLeftOut) { "It has ${file.helpers}, which Studio can't use yet." }
        when (file) {
            is ModelFile.Project -> addProject(file, plate, replace)
            is ModelFile.Models -> addModels(file, replace)
        }
    }

    private fun addProject(file: ModelFile.Project, plate: Int, replace: Boolean) {
        // Each plate keeps its own layout, centred on this bed.
        val plates = file.plates.map { p ->
            ScenePlate(p.name).also { sp ->
                p.models.map { it.bounds }.reduceOrNull { a, b -> a.union(b) }?.center?.let { middle ->
                    sp.objects.addAll(p.models.map { PlateObject.of(scene.newId(), it, scene.bed.centerX - middle.x, scene.bed.centerY - middle.y) })
                }
            }
        }
        val edit = file.plates.indexOfFirst { it.id == plate }.coerceAtLeast(0)
        if (replace) { allOrNothing { scene.replacePlates(plates, edit) }; invalidate(); return }
        // The project's first plate fills the plate being edited when that one is empty and last, so the plates stay in order.
        allOrNothing {
            val first = if (scene.objects.isEmpty() && scene.current == scene.plates.lastIndex) scene.current else scene.addPlate()
            scene.plates[first].name = plates[0].name; scene.plates[first].objects.addAll(plates[0].objects)
            plates.drop(1).forEach { scene.plates.add(it) }
            scene.selectPlate(first + edit); scene.touch()
        }
        invalidate()
    }

    private fun addModels(file: ModelFile.Models, replace: Boolean) {
        allOrNothing {
            if (replace) scene.replacePlates(listOf(ScenePlate()))
            file.models.forEach { model ->
                PlateObject.of(scene.newId(), model).also { po ->
                    // Drop new models in the middle of the bed when they come from a file with no placement of their own.
                    if (!file.placed || file.models.size == 1) { po.x = scene.bed.centerX; po.y = scene.bed.centerY }
                    scene.add(po)
                }
            }
            if (scene.objects.size > 1 && !file.placed) arrangePlate()
        }
        invalidate()
    }

    /** Opens a 3MF project in place of what is in the editor: all its plates, editing its plate [plate] (plater id). */
    fun openProject(bytes: ByteArray, plate: Int = 1) = addFile(ModelFile.readProject(bytes), plate, replace = true)

    /** Edits plate [index] (0-based): a slice is of one plate, so the last one no longer shows. */
    fun selectPlate(index: Int) { if (index != scene.current) { scene.selectPlate(index); invalidate() } }

    fun addPlate() { scene.selectPlate(scene.addPlate()); invalidate() }

    fun removePlate(index: Int) { scene.removePlate(index); invalidate() }

    /** Moves an object to plate [target], or to a new plate when [target] is past the last one. */
    fun moveToPlate(id: Long, target: Int) {
        require(target >= 0) { "There is no plate ${target + 1}." }
        if (scene.objects.none { it.id == id }) return
        scene.moveToPlate(id, if (target in scene.plates.indices) target else scene.addPlate())
        invalidate()
    }

    /** [layers]: the plate's layer plan, whose height profiles go into the 3MF (layerPlan() when not given). */
    fun job(layers: PlateLayers? = layerPlan()): SliceJob? {
        val p = printer ?: return null; val pr = process ?: return null
        if (filaments.isEmpty() || scene.objects.isEmpty()) return null
        // By object, the X1's first-layer scan would run between objects, moving the head where nothing checks it. It
        // goes in as a process setting (the engine takes it there; the printer's own profile must stay as it is),
        // where the engine has it at all: if not, the sliced file's check refuses a scan between objects anyway.
        val noScan = if (byObject && schema?.get("scan_first_layer") != null && "scan_first_layer" !in overrides) mapOf("scan_first_layer" to Setting.One("0")) else emptyMap()
        return SliceJob(ThreeMf.writePlain(scene.sceneObjects(), plate.slicerName, layers?.objects?.map { it.profile }.orEmpty()), p.name, pr.name,
            filaments.map { it.first.name }, overrides.toMap() + noScan,
            nozzleVolumeTypes = nozzleVolumeTypes(),
            // One filament needs neither, and a plugin that doesn't know them still slices it.
            filamentColors = if (filaments.size > 1) filaments.map { (_, color) -> color.take(7).takeIf(HEX::matches) ?: "#808080" } else null,
            filamentMap = filamentMap(),
            filamentOverrides = filamentOverrides(),
            printerIncludes = library?.includes(p.name).orEmpty())
    }

    /** Each filament's changes as the slicer takes them; empty when nothing is changed. */
    private fun filamentOverrides(): List<Map<String, Setting>> = filaments.mapIndexed { i, (f, _) ->
        changesOf(i).filterKeys { offers(f, it) }.mapValues { (key, change) -> changed(f, key, change) }
    }.takeIf { all -> all.any { it.isNotEmpty() } }.orEmpty()

    /** A setting as the slice will see it: the process's (with the user's changes), else the printer's. */
    private fun option(key: String): String? = value(key)?.first ?: printer?.string(key)

    /**
     * The layer heights this printer and process allow: the first layer and layer height from the process, the
     * limits of every nozzle from the printer. Null until presets are loaded or when they give no layer height.
     */
    fun layerLimits(): LayerLimits? {
        val p = printer ?: return null
        fun numbers(s: Setting?) = when (s) { is Setting.Many -> s.values; is Setting.One -> listOf(s.value); null -> emptyList() }
            .mapNotNull { it.trim().toDoubleOrNull() }
        val layer = option("layer_height")?.toDoubleOrNull()?.takeIf { it > 0 } ?: return null
        // Over a raft, both engines start the object with a normal layer (Slicing.cpp: first_object_layer_height =
        // layer_height), and OrcaSlicer replaces a profile that starts otherwise.
        val raft = (option("raft_layers")?.toIntOrNull() ?: 0) > 0
        val first = if (raft) layer else option("initial_layer_print_height")?.toDoubleOrNull()?.takeIf { it > 0 } ?: layer
        return LayerLimits.of(numbers(p["nozzle_diameter"]), numbers(p["min_layer_height"]), numbers(p["max_layer_height"]), layer, first)
    }

    /**
     * Whether the slice will have a prime tower: it is on, not a vase, and the plate's objects use several filaments, or
     * a smooth timelapse (or the H2D's wrapping detection) needs one. The engine leaves the tower out when every object
     * uses one filament, however many the job lists (checked against Bambu Studio's command line). A missing setting
     * counts as on, the stricter case for layer heights; the engine still refuses layers a tower can't take.
     */
    fun primeTower(): Boolean = (option("enable_prime_tower") ?: "1") == "1" && option("spiral_mode") != "1" &&
        (toolsUsed().size > 1 || option("timelapse_type") == "1" || option("enable_wrapping_detection") == "1")

    /**
     * 1-based filaments the plate prints with: each object's, and those that supports or the "Filament for
     * features" settings name for themselves (0 = the object's).
     */
    private fun toolsUsed(): Set<Int> {
        val used = scene.objects.map { it.filament + 1 }.toMutableSet()
        val support = option("enable_support") == "1" || (option("raft_layers")?.toIntOrNull() ?: 0) > 0
        for (key in FEATURE_FILAMENTS + if (support) SUPPORT_FILAMENTS else emptyList())
            option(key)?.toIntOrNull()?.takeIf { it in 1..filaments.size }?.let { used += it } // a filament the job lacks: the engine uses the object's
        return used
    }

    /** Each object's mesh as placed, from Z 0 at its bottom, and its height. */
    private fun placed(o: PlateObject): Pair<io.github.gccammelli.pandy.studio.model.Mesh, Double> {
        val world = o.mesh.transformed(o.transform())
        val b = world.bounds()
        if (b.isEmpty) return world to 0.0
        val p = world.positions
        for (i in 2 until p.size step 3) p[i] -= b.min.z
        return world to (b.max.z - b.min.z).toDouble()
    }

    /**
     * The layer plan of the plate being edited: each object's layers and engine height profile, and what stops the
     * slice. Null until presets are loaded. Objects share one stack when the plate has a prime tower.
     */
    fun layerPlan(objects: List<PlateObject> = scene.objects): PlateLayers? {
        val limits = layerLimits() ?: return if (printer != null && process != null && objects.any { !it.layers.isUniform })
            PlateLayers(emptyList(), listOf("Variable layer heights need the process's layer height, which these presets don't give."), emptyList(), false)
        else null
        val errors = ArrayList<String>()
        val inputs = objects.map { o ->
            val (mesh, height) = placed(o)
            errors += LayerPlanner.problems(o.name, o.layers, height, limits)
            val target = if (o.layers.adaptive != null) LayerPlanner.target(o.layers, height, limits, mesh.positions, mesh.indices)
                else LayerPlanner.target(o.layers, height, limits)
            LayerInput(o.name, height, target, !o.layers.isUniform, o.layers.ranges)
        }
        val plan = LayerPlanner.plate(inputs, limits, primeTower())
        if (plan.custom) {
            // OrcaSlicer's default tree style is organic (Print.cpp: "Orca: use organic as default"); a raft is support too.
            val organic = option("support_style") == "tree_organic" || engine?.id == "orca" && (option("support_style") ?: "default") == "default"
            if ((option("enable_support") == "1" || (option("raft_layers")?.toIntOrNull() ?: 0) > 0) && option("support_type")?.startsWith("tree") == true && organic)
                errors += "Variable layer heights don't work with organic tree supports: choose another support style, or uniform layers."
            if (engineId == "orca" && filaments.indices.any { !sameValue(filamentValue(it, "filament_shrinkage_compensation_z")?.first?.removeSuffix("%") ?: "100", "100") })
                errors += "Variable layer heights don't work with a filament's Z shrinkage compensation: set it to 100% or use uniform layers."
            if (plan.shared && option("independent_support_layer_height") == "1" && option("enable_support") == "1")
                errors += "The prime tower needs supports on the objects' layers: turn off independent support layer height."
            if (plan.shared && option("precise_z_height") == "1" && plan.objects.any { kotlin.math.abs(it.plan.top - it.height) > 1e-4 })
                errors += "Precise Z height would change the shared layers the prime tower needs: turn it off, or give the objects heights the layers can end on."
        }
        return if (errors.isEmpty()) plan else PlateLayers(plan.objects, errors + plan.errors, plan.notes, plan.shared)
    }

    /** Sets an object's layer heights. */
    fun setLayers(id: Long, layers: LayerHeights) {
        val o = scene.allObjects.firstOrNull { it.id == id } ?: return
        if (o.layers == layers) return
        o.layers = layers; scene.touch(); invalidate()
    }

    /** Gives an object uniform layers again, forgetting a profile from its file. */
    fun resetLayers(id: Long) {
        val o = scene.allObjects.firstOrNull { it.id == id } ?: return
        o.resetLayers(); scene.touch(); invalidate()
    }

    /** Gives every object on the plate being edited the layer settings of object [id]. */
    fun shareLayers(id: Long) {
        val from = scene.objects.firstOrNull { it.id == id } ?: return
        scene.objects.forEach { it.layers = from.layers }
        scene.touch(); invalidate()
    }

    /**
     * Why the plate's filaments can't be printed together, or null. Bambu Studio's window refuses this but its command line
     * doesn't; OrcaSlicer's refuses it itself, by the filaments' temperatures.
     */
    fun filamentProblem(): String? {
        if (engine?.id == "orca") return null
        val types = toolsUsed().sorted().mapNotNull { filaments.getOrNull(it - 1)?.first?.string("filament_type") }
        val hot = types.firstOrNull { it in HIGH_TEMP } ?: return null
        val cool = types.firstOrNull { it in LOW_TEMP } ?: return null
        return "$hot and $cool can't be printed on one plate: their temperatures are too far apart, which can clog the nozzle or damage the printer. " +
            "Use filaments of the same kind, or put the objects on separate plates."
    }

    /**
     * The plate's filaments as a print needs them: slot (from 1), type and colour of each one it prints with. [numbers]:
     * those the sliced file lists; what the plate's settings ask for until there is one.
     */
    fun usedFilaments(numbers: Collection<Int>? = null): List<Map<String, String>> =
        (numbers ?: toolsUsed()).map { it - 1 }.sorted().ifEmpty { listOf(0) }.mapNotNull { i ->
            filaments.getOrNull(i)?.let { (preset, color) ->
                mapOf("id" to "${i + 1}", "type" to (preset.string("filament_type") ?: preset.name.substringBefore(" @")), "color" to color)
            }
        }

    /** The loaded spools [usedFilaments] were picked from, by index in that list; a filament chosen any other way has none. */
    fun usedSpools(numbers: Collection<Int>? = null): Map<Int, SpoolSource> =
        usedFilaments(numbers).mapIndexedNotNull { i, f -> spoolOf(f.getValue("id").toInt() - 1)?.let { i to it } }.toMap()

    /** Whether the plate prints one object after another (the process's print sequence, or the user's change to it). */
    val byObject get() = value("print_sequence")?.first == "by object"

    private var sequenceMemo: Pair<Any, List<String>>? = null

    /**
     * Why the plate can't be printed one object after another (empty when it prints by layer): the toolhead's room
     * round each object, from the printer preset, and each object's height for its place in the print order.
     */
    fun sequenceProblems(fresh: Boolean = false): List<String> {
        if (!byObject) return emptyList()
        val p = printer ?: return emptyList()
        val key = listOf(scene.version, scene.current, p.name, process?.name, overrides.toMap())
        if (!fresh) sequenceMemo?.let { (k, v) -> if (k == key) return v }
        val objects = scene.objects.toList()
        val names = objects.map { it.name }.let { n -> n.mapIndexed { i, name -> if (n.count { it == name } > 1) "$name (${n.subList(0, i + 1).count { it == name }})" else name } }
        val footprints = objects.mapIndexed { i, o -> o.footprint().let { (hull, h) -> io.github.gccammelli.pandy.studio.slicer.Footprint(names[i], hull, h) } }
        fun setting(k: String) = value(k)?.first ?: p.string(k) ?: io.github.gccammelli.pandy.studio.slicer.SequentialPlate.ENGINE_DEFAULTS[k]
        val c = io.github.gccammelli.pandy.studio.slicer.Clearance.of(p.string("printer_model")) { p.string(it) }
        val skirt = io.github.gccammelli.pandy.studio.slicer.SequentialPlate.skirtReach(::setting)
        val brim = io.github.gccammelli.pandy.studio.slicer.SequentialPlate.brimReach(::setting)
        val out = io.github.gccammelli.pandy.studio.slicer.SequentialPlate.check(footprints, c, skirt, brim).map { it.message(names) }
        sequenceMemo = key to out
        return out
    }

    /** Arranges the plate; printing by object, far enough apart for the toolhead and in a safe print order. */
    fun arrange() { arrangePlate(); invalidate() }

    private fun arrangePlate() {
        val p = printer
        if (byObject && p != null) {
            fun setting(k: String) = value(k)?.first ?: p.string(k) ?: io.github.gccammelli.pandy.studio.slicer.SequentialPlate.ENGINE_DEFAULTS[k]
            val c = io.github.gccammelli.pandy.studio.slicer.Clearance.of(p.string("printer_model")) { p.string(it) }
            val reach = c.radius + io.github.gccammelli.pandy.studio.slicer.SequentialPlate.skirtReach(::setting) +
                io.github.gccammelli.pandy.studio.slicer.SequentialPlate.brimReach(::setting) + 1.0
            scene.orderByHeight()
            // In print order, lowest first, rows the reach apart (wider than the rod's): an object taller than the rod
            // ends its row, so nothing printed after it is level with it under the rod.
            val rod = c.heightToRod
            val last = scene.objects.lastOrNull()
            scene.arrange(reach.toFloat(), inOrder = true) { it !== last && it.worldBounds().size.z > rod }
        } else scene.arrange()
    }

    /** Whether there is something to slice (cheap: does not build the job). */
    val canSlice get() = printer != null && process != null && filaments.isNotEmpty() && scene.objects.isNotEmpty()

    /** The angle from level (degrees) under which the plate's supports would hold a surface; the slicers' usual 30 when they choose it themselves. */
    fun supportAngle(): Double = option("support_threshold_angle")?.toDoubleOrNull()?.takeIf { it > 0 } ?: 30.0

    fun slice() {
        orienter.cancel()
        nozzleProblem()?.let { sliceJob?.cancel(); state = SliceState.Failed(it); return }
        sequenceProblems(fresh = true).firstOrNull()?.let { sliceJob?.cancel(); state = SliceState.Failed("Can't print one object after another: $it"); return }
        filamentProblem()?.let { sliceJob?.cancel(); state = SliceState.Failed(it); return }
        val layers = layerPlan()
        if (layers != null && layers.errors.isNotEmpty()) { sliceJob?.cancel(); state = SliceState.Failed(layers.errors.distinct().joinToString("\n")); return }
        val job = job(layers) ?: return
        val placed = scene.sceneObjects()
        val firstLayer = layerLimits()?.first ?: 0.2
        val raft = (option("raft_layers")?.toIntOrNull() ?: 0) > 0
        sliceJob?.cancel()
        state = SliceState.Running("Preparing", null)
        sliceJob = scope.launch {
            val refusal = arrayOfNulls<String>(2) // [reason, previous line]
            val run = try {
                platform.slice(job) { line ->
                    (validateError(line) ?: refusal[1]?.takeIf { "run found error" in line }?.let { plainReason(it, ::isSetting) })?.let { refusal[0] = it }
                    refusal[1] = line
                    progressOf(line)?.let { (status, p) -> state = SliceState.Running(status, p) }
                }
            } catch (e: kotlinx.coroutines.TimeoutCancellationException) {
                // The platform's own time limit, which stops the slicer too: not the user's Cancel, so it must not leave the plate locked.
                state = SliceState.Failed("Slicing took too long and was stopped.")
                return@launch
            } catch (e: kotlinx.coroutines.CancellationException) {
                throw e
            } catch (e: Exception) {
                // A plugin up to 0.1.4 doesn't know the nozzle flow types: it refuses the job rather than slice for Standard nozzles.
                val requested = job.nozzleVolumeTypes
                val message = refusal[0]?.let(::withLabel) ?: e.message ?: e.toString()
                val oldPlugin = "Unsupported editor job field" in message
                state = if (oldPlugin && job.filamentColors != null) SliceState.Failed(OLD_PLUGIN_FILAMENTS, pluginUpdate = true)
                    // A plugin that takes several filaments, but not settings for each.
                    else if (job.filamentOverrides.distinct().size > 1 && "Invalid settings" in message) SliceState.Failed(OLD_PLUGIN_FILAMENT_SETTINGS, pluginUpdate = true)
                    else if (oldPlugin && requested != null) SliceState.Failed(oldPluginNozzles(requested), pluginUpdate = true)
                    else SliceState.Failed(message)
                return@launch
            }
            ensureActive()
            if (!run.ok) {
                state = SliceState.Failed(withLabel(failureReason(run, ::isSetting)))
                return@launch
            }
            state = SliceState.Running("Loading preview", 1f)
            var moved = false
            var used: List<SlicedFilament>? = null
            val (model, warnings, sliced) = try { withContext(Dispatchers.Default) {
                val files = Zip.read(run.sliced!!) { it.startsWith("Metadata/") } // not the copy of the models
                val text = files["Metadata/plate_1.gcode"]?.decodeToString() ?: ""
                val parsed = GcodeParser.parse(text)
                used = io.github.gccammelli.pandy.studio.slicer.slicedFilaments(files)
                moved = io.github.gccammelli.pandy.studio.slicer.PlateLayout.moved(placed, files, firstLayer)
                Triple(parsed, Safety.problems(text) + listOfNotNull(io.github.gccammelli.pandy.studio.slicer.PlateLayout.insideTower(files["Metadata/plate_1.json"], text, files["Metadata/project_settings.config"])) + (layers?.let { LayerPlanner.verify(parsed.layers.map { it.z.toDouble() }, it, raft) }.orEmpty()),
                    io.github.gccammelli.pandy.studio.slicer.slicedNozzleVolumeTypes(files))
            } } catch (e: Exception) {
                ensureActive() // a cancelled slice must not touch the state: another one may be running
                state = SliceState.Failed("The sliced file couldn't be read. Slice the plate again.")
                return@launch
            }
            // What the file tells the printer, not what was asked: a plugin that dropped the types would slice for Standard.
            val flow = sliced?.takeIf { t -> t.any { it != io.github.gccammelli.pandy.STANDARD_FLOW } }
            if (flow != job.nozzleVolumeTypes) { state = SliceState.Failed(slicedForOtherNozzles(job.nozzleVolumeTypes), pluginUpdate = true); return@launch }
            // Every object's filament must be in the file, or the plate would print in other colours or materials than it shows.
            if (job.filaments.size > 1 && used?.map { it.id }.orEmpty().let { ids -> ids.any { it > job.filaments.size } || !ids.containsAll(placed.map { it.filament + 1 }) }) {
                state = SliceState.Failed("The slicer didn't use the filaments this plate asks for, so it can't be printed. Update the Pandy slicer plugin and slice again.", pluginUpdate = true)
                return@launch
            }
            scene.preview = model
            scene.layerLow = 1; scene.layerHigh = model.layers.size
            scene.mode = ViewMode.PREVIEW
            state = SliceState.Done(if (moved) run.warned(io.github.gccammelli.pandy.studio.slicer.PlateLayout.MOVED) else run, model, warnings, flow, layers, used)
        }
    }

    fun cancel() { sliceJob?.cancel(); state = SliceState.Idle }

    private fun isSetting(key: String) = schema?.get(key) != null

    /** A refusal that starts with a setting's key, with the name the settings page has for it instead. */
    private fun withLabel(reason: String): String = schema?.get(reason.substringBefore(": "))?.label?.let { "$it: ${reason.substringAfter(": ")}" } ?: reason

    companion object {
        fun slicedForOtherNozzles(types: List<String>?) = "The slicer didn't slice this plate for your printer's " +
            "${io.github.gccammelli.pandy.nozzleFlowName(types)} nozzles. Update the Pandy slicer plugin and slice again."

        /** What a plugin that predates nozzle flow types means when it refuses a job for [types]. */
        fun oldPluginNozzles(types: List<String>) = "Your printer has ${io.github.gccammelli.pandy.nozzleFlowName(types)} " +
            "nozzles, and this version of the Pandy slicer plugin only slices for Standard ones. Update the Pandy slicer plugin and slice again."

        /** What a plugin that predates several filaments means when it refuses such a job. */
        const val OLD_PLUGIN_FILAMENTS = "This version of the Pandy slicer plugin only slices plates with one filament. " +
            "Update the Pandy slicer plugin and slice again, or remove the other filaments."

        /** What a plugin that takes no settings for each filament means when it refuses such a job. */
        const val OLD_PLUGIN_FILAMENT_SETTINGS = "This version of the Pandy slicer plugin can't change the settings of single filaments on a plate with several. " +
            "Update the Pandy slicer plugin and slice again."

        /** Where the user's filament presets are kept, for each engine. */
        private const val FILAMENT_PRESETS = "filament_presets"

        private val HEX = Regex("#[0-9A-Fa-f]{6}")

        /** Bambu Studio 02.09.02.65's resources/info/filament_info.json: one of each may not be on a plate together (Print::is_filaments_compatible). */
        private val HIGH_TEMP = setOf("ABS", "ASA", "ASA-CF", "PC", "PA", "PA-CF", "PA-GF", "PA6-CF", "PET-CF", "PPS", "PPS-CF", "PPA-CF", "PPA-GF", "ABS-GF", "ASA-AERO")
        private val LOW_TEMP = setOf("PLA", "TPU", "TPU-AMS", "PLA-CF", "PLA-AERO", "PVA", "BVOH", "PCTG", "PETG", "PETG-CF")

        /** Whether a file is a 3MF project (plates, print settings) rather than a plain model. Unpacks the file. */
        fun isProject(name: String, bytes: ByteArray) = name.lowercase().endsWith(".3mf") && runCatching { requirePlainEditorModel(bytes) }.isFailure

        /** OrcaSlicer's "Filament for features" settings: the filament each one is printed with, 0 for the object's. */
        private val FEATURE_FILAMENTS = listOf("outer_wall_filament_id", "inner_wall_filament_id", "sparse_infill_filament_id",
            "internal_solid_filament_id", "top_surface_filament_id", "bottom_surface_filament_id", "wipe_tower_filament",
            "wall_filament", "sparse_infill_filament", "solid_infill_filament") // the last three are Bambu Studio's names
        private val SUPPORT_FILAMENTS = listOf("support_filament", "support_interface_filament")
        /** Every setting whose value is a filament's number, Bambu Studio's own ones included. */
        private val FILAMENT_NUMBERS = FEATURE_FILAMENTS + SUPPORT_FILAMENTS

        /** Bambu Studio's CLI logs its steps; these map to the progress shown while slicing. */
        private val STEPS = listOf(
            "load_" to ("Reading the plate" to .05f), "Initializing StaticPrintConfigs" to ("Starting" to .02f),
            "slicing" to ("Slicing layers" to .25f), "perimeters" to ("Generating walls" to .4f), "infill" to ("Generating infill" to .55f),
            "support" to ("Generating supports" to .65f), "export_gcode" to ("Writing G-code" to .8f), "gcode" to ("Writing G-code" to .8f),
            "export_3mf" to ("Packing the file" to .95f),
        )

        /**
         * Why a slice failed. Bambu Studio's command line reports a refused plate as "There are some incorrect slicing
         * parameters in the 3mf"; its log has the real reason ("got error when validate: …", e.g. a prime tower over
         * mismatched layers, or objects too close for printing one by one), which is what the user needs.
         */
        fun failureReason(run: SliceRun, isSetting: (String) -> Boolean = { false }): String {
            val stop = run.log.indexOfLast { "run found error" in it }
            return run.log.asReversed().firstNotNullOfOrNull(::validateError)
                ?: run.log.getOrNull(stop - 1)?.takeIf { stop > 0 }?.let { plainReason(it, isSetting) } ?: run.outcome?.message?.takeIf { it.isNotBlank() && it != "Success." }
                ?: ("The slicer stopped (code ${run.exitCode})." + run.log.takeLast(3).joinToString("\n", "\n"))
        }

        /**
         * OrcaSlicer prints the reason on its own line, just before "run found error": that line, when it reads as a
         * sentence rather than a log record. The tail of a logged warning ("…, no_check=0") isn't one: the plugin's own
         * message has that reason whole. Both slicers refuse a setting's value the same way, as "setting_key: reason";
         * only a key that [isSetting] knows counts, so that "error: …" isn't taken for one.
         */
        fun plainReason(line: String, isSetting: (String) -> Boolean = { false }): String? =
            line.trim().takeIf { it.length in 8..400 && (it[0].isUpperCase() || ": " in it && isSetting(it.substringBefore(": "))) && !it.contains(", no_check=") }

        /** The reason in a log line "… got error when validate: The prime tower …", or null. */
        fun validateError(line: String): String? = line.substringAfter("got error when validate:", "").trim().takeIf { it.isNotEmpty() }

        fun progressOf(line: String): Pair<String, Float>? = STEPS.firstOrNull { line.contains(it.first, ignoreCase = true) }?.second
    }
}

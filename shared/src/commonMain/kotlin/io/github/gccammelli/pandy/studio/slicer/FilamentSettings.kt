// SPDX-License-Identifier: MIT
// Copyright (c) Giancarlo Cammelli
package io.github.gccammelli.pandy.studio.slicer

import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json

/**
 * A filament the user saved: the slicer's own preset [base] with [changes] over it. It belongs to that very preset, as a
 * user preset does in Bambu Studio, so it is offered for the printers and nozzle sizes [base] is for.
 */
@Serializable data class FilamentPreset(val name: String, val base: String, val changes: FilamentChanges)

/**
 * Changed filament settings: for each key its new value by nozzle variant ("Direct Drive High Flow"), or under
 * [ANY_NOZZLE] where the preset has one value for all. By name and not as the slicer's list, whose length and order may
 * be others in the add-on's next version.
 */
typealias FilamentChanges = Map<String, Map<String, String>>

const val ANY_NOZZLE = "*"

/** The nozzle variants filament preset [p] has values for, in the order of its lists. */
fun nozzleVariants(p: Preset): List<String> = list(p, "filament_extruder_variant")

private fun list(p: Preset, key: String): List<String> = (p[key] as? Setting.Many)?.values ?: emptyList()

/**
 * Settings that OrcaSlicer's presets, made from Bambu Studio's, list for each nozzle although it has one value for all and
 * takes the first (filament_options_with_variant in its PrintConfig.cpp).
 */
private val ONE_VALUE_IN_ORCA = setOf("slow_down_min_speed", "activate_air_filtration", "filament_flush_temp_fast")

/** Whether [engine] ("orca") has a value of [key] in [p] for each nozzle variant, not one for all. */
fun perNozzle(p: Preset, key: String, engine: String?): Boolean {
    if (engine == "orca" && key in ONE_VALUE_IN_ORCA) return false
    val variants = nozzleVariants(p).size
    return variants > 1 && list(p, key).size == variants
}

/** [p]'s value of [key] with [change], which isn't empty, over it, in the shape [engine] expects. */
fun changedValue(p: Preset, key: String, change: Map<String, String>, engine: String?): Setting {
    val any = change[ANY_NOZZLE]
    val variants = nozzleVariants(p); val own = list(p, key)
    if (perNozzle(p, key, engine)) return Setting.Many(own.mapIndexed { i, v -> change[variants[i]] ?: any ?: v })
    // Saved while the preset had a value for each nozzle: the one that has always been there counts.
    val value = any ?: change[variants.firstOrNull()] ?: change.values.first()
    return if (p[key] is Setting.One) Setting.One(value) else Setting.Many(List(own.size.coerceAtLeast(1)) { value })
}

/** Whether two values are the same to the slicer: "0.20" is 0.2, but 30 isn't 30%. */
fun sameValue(a: String, b: String): Boolean {
    if (a == b) return true
    val x = a.removeSuffix("%").toDoubleOrNull() ?: return false
    val y = b.removeSuffix("%").toDoubleOrNull() ?: return false
    return a.endsWith("%") == b.endsWith("%") && x == y
}

/** The user's filament presets as they are kept between runs. */
object FilamentPresets {
    private val json = Json { ignoreUnknownKeys = true }
    fun write(presets: List<FilamentPreset>): String = json.encodeToString(presets)

    /** Null when [text] can't be read: nothing may be written over it then. */
    fun read(text: String?): List<FilamentPreset>? = runCatching {
        json.decodeFromString<List<FilamentPreset>>(text.orEmpty().ifBlank { "[]" }).map { p -> p.copy(changes = p.changes.filterValues { it.isNotEmpty() }) }
    }.getOrNull()

    const val MAX_NAME = 40
}

/**
 * Filament settings the app doesn't offer. What the filament is (its type decides what may be printed together and which
 * spool fits, on the screens and in the checks before a print), G-code of one's own, what no Bambu printer uses
 * (OrcaSlicer's own window hides or locks it for them), and texts.
 */
private val NOT_FOR_USERS = setOf("filament_type", "filament_vendor", "filament_soluble", "filament_is_support", "filament_colour", "default_filament_colour",
    "required_nozzle_HRC", "filament_printable", "nozzle_temperature_range_low", "nozzle_temperature_range_high",
    "filament_start_gcode", "filament_end_gcode", "filament_change_extrusion_role_gcode", "filament_plugin_config_overrides", "filament_notes",
    "compatible_printers_condition", "compatible_prints_condition",
    "pellet_flow_coefficient", "idle_temperature", "filament_minimal_purge_on_wipe_tower",
    "filament_loading_speed_start", "filament_loading_speed", "filament_unloading_speed_start", "filament_unloading_speed", "filament_toolchange_delay",
    "filament_cooling_moves", "filament_cooling_initial_speed", "filament_cooling_final_speed", "filament_stamping_loading_speed", "filament_stamping_distance",
    "filament_multitool_ramming", "filament_multitool_ramming_volume", "filament_multitool_ramming_flow")

/** Settings for a part only some printers have, by the printer preset's switch for it. */
private val PRINTER_PARTS = mapOf(
    "auxiliary_fan" to setOf("close_additional_fan_first_x_layers", "first_x_layer_fan_speed", "additional_fan_full_speed_layer", "additional_cooling_fan_speed"),
    "support_air_filtration" to setOf("activate_air_filtration", "activate_air_filtration_during_print", "during_print_exhaust_fan_speed",
        "activate_air_filtration_on_completion", "complete_print_exhaust_fan_speed"),
    "support_chamber_temp_control" to setOf("chamber_temperatures", "activate_chamber_temp_control", "chamber_temperature", "chamber_minimal_temperature"),
)

/** The slicers show these only for printers with a second auxiliary fan; the presets for those are the ones that name them. */
private val SECOND_FAN = setOf("close_optional_fan_first_x_layers", "first_x_layer_optional_fan_speed", "optional_fan_full_speed_layer", "optional_cooling_fan_speed")

/** The plates' names in temperature settings. */
private val PLATES = mapOf("supertack_plate_temp" to "Cool Plate SuperTack", "cool_plate_temp" to "Cool Plate", "textured_cool_plate_temp" to "Textured Cool Plate",
    "eng_plate_temp" to "Engineering Plate", "hot_plate_temp" to "High Temp Plate", "textured_plate_temp" to "Textured PEI Plate", "effect_plate_temp" to "Effect Plate")

/** The settings that are a temperature of the nozzle, by whatever name the slicers give the moment. */
private val NOZZLE_TEMPERATURES = setOf("nozzle_temperature", "nozzle_temperature_initial_layer", "filament_flush_temp", "filament_flush_temp_fast",
    "filament_pre_cooling_temperature", "filament_pre_cooling_temperature_nc", "filament_tower_interface_print_temp")

/** Names for settings that the slicers tell apart only by where they stand in their window ("Fan speed", five times). */
private val NAMES = mapOf(
    "nozzle_temperature_initial_layer" to "Nozzle, first layer", "nozzle_temperature" to "Nozzle, other layers",
    "chamber_minimal_temperature" to "Minimum chamber temperature",
    "filament_prime_volume" to "Prime volume, filament change", "filament_prime_volume_nc" to "Prime volume, hotend change",
    "filament_change_length" to "Ramming length, extruder change", "filament_change_length_nc" to "Ramming length, hotend change",
    "filament_ramming_travel_time" to "Travel time after ramming, extruder change", "filament_ramming_travel_time_nc" to "Travel time after ramming, hotend change",
    "filament_pre_cooling_temperature" to "Pre-cooling temperature, extruder change", "filament_pre_cooling_temperature_nc" to "Pre-cooling temperature, hotend change",
    "filament_ramming_volumetric_speed" to "Ramming volumetric speed, extruder change", "filament_ramming_volumetric_speed_nc" to "Ramming volumetric speed, hotend change",
    "filament_flush_temp_fast" to "Flush temperature, fast",
    "close_fan_the_first_x_layers" to "Special fan speed for the first layers", "first_x_layer_part_fan_speed" to "Fan speed for the first layers",
    "fan_min_speed" to "Min fan speed", "fan_cooling_layer_time" to "Min fan speed at layer time",
    "fan_max_speed" to "Max fan speed", "slow_down_layer_time" to "Max fan speed at layer time",
    "close_additional_fan_first_x_layers" to "Aux fan: special speed for the first layers", "first_x_layer_fan_speed" to "Aux fan: speed for the first layers",
    "additional_fan_full_speed_layer" to "Aux fan: full speed at layer", "additional_cooling_fan_speed" to "Aux fan speed",
    "close_optional_fan_first_x_layers" to "Left aux fan: special speed for the first layers", "first_x_layer_optional_fan_speed" to "Left aux fan: speed for the first layers",
    "optional_fan_full_speed_layer" to "Left aux fan: full speed at layer", "optional_cooling_fan_speed" to "Left aux fan speed",
    "activate_air_filtration_during_print" to "Air filtration during the print", "activate_air_filtration_on_completion" to "Air filtration after the print",
    "during_print_exhaust_fan_speed" to "Exhaust fan speed during the print", "complete_print_exhaust_fan_speed" to "Exhaust fan speed after the print",
)

private fun plateOf(key: String): String? = PLATES[key.removeSuffix("_initial_layer")]

/** What the app calls filament setting [key]: by itself, without the heading it stands under in the slicer's window. */
private fun filamentName(key: String, def: OptionDef): String? {
    val plate = plateOf(key) ?: return NAMES[key] ?: def.label ?: def.full_label
    return if (key.endsWith("_initial_layer")) "$plate, first layer" else "$plate, other layers"
}

/**
 * How filament setting [key] is declared, with a name that stands by itself and no temperature above what a sliced file
 * may set ([Safety]): OrcaSlicer's own limits go up to 1500 °C.
 */
fun Schema.filamentOption(key: String): OptionDef? = this[key]?.let { def ->
    val limit = when {
        key in NOZZLE_TEMPERATURES -> Safety.MAX_NOZZLE
        plateOf(key) != null -> Safety.MAX_BED
        key.startsWith("chamber_") -> Safety.MAX_CHAMBER
        else -> null
    }?.toDouble()
    def.copy(label = filamentName(key, def),
        // The engines refuse a filament thinner than 1 mm, and no spool is thicker than 3 mm.
        min = if (key == "filament_diameter") 1.0 else def.min ?: limit?.let { 0.0 },
        max = if (key == "filament_diameter") 3.0 else listOfNotNull(def.max, limit).minOrNull(),
        // A number with one named value (-1, which the engine then refuses) is still a number.
        enum = def.enum.takeUnless { def.isNumber })
}

/**
 * OrcaSlicer's presets still have this one's old name, which wins over the new one: a change would do nothing. Bambu
 * Studio has the setting under the old name.
 */
private val OLD_NAMES = mapOf("chamber_temperature" to "chamber_temperatures")

/** Whether the app offers filament setting [key] on printer preset [printer], for the slicer's preset [filament]. */
fun Schema.offersFilament(key: String, filament: Preset, printer: Preset?): Boolean {
    val named = filament[key] != null
    if (key in BLOCKED_OPTIONS || key in NOT_FOR_USERS || key in SECOND_FAN && !named) return false
    val old = OLD_NAMES[key]
    if (old != null && this[old] == null && filament[old] != null) return false
    if (PRINTER_PARTS.any { (part, keys) -> key in keys && printer?.string(part) == "0" }) return false
    val def = this[key] ?: return false // the add-on refuses a setting it doesn't declare
    // The slicers show "develop" settings only to their own developers. Texts here are tables and G-code.
    return !def.readonly && def.mode != "comDevelop" && def.type != "coString" && def.type != "coStrings"
}

/**
 * The filament settings the app offers, on the slicer's own pages, after a page with those people change most: the
 * temperatures for the plate in use ([bedKey]), how much plastic flows and the fan.
 */
fun Schema.filamentPages(filament: Preset, printer: Preset?, bedKey: String): List<SettingsPage> {
    fun offered(keys: List<String>) = keys.filter { offersFilament(it, filament, printer) }
    val main = listOf(
        OptionGroup("Temperature", offered(listOf("nozzle_temperature_initial_layer", "nozzle_temperature", "${bedKey}_initial_layer", bedKey))),
        OptionGroup("Flow", offered(listOf("filament_flow_ratio", "filament_max_volumetric_speed", "enable_pressure_advance", "pressure_advance"))),
        OptionGroup("Cooling", offered(listOf("close_fan_the_first_x_layers", "fan_min_speed", "fan_max_speed", "overhang_fan_speed", "slow_down_layer_time", "additional_cooling_fan_speed"))),
    )
    return (listOf(SettingsPage("Main", main)) + layout.filament.map { p -> SettingsPage(p.page, p.groups.map { OptionGroup(it.title, offered(it.options)) }) })
        .map { p -> SettingsPage(p.page, p.groups.filter { it.options.isNotEmpty() }) }.filter { it.groups.isNotEmpty() }
}

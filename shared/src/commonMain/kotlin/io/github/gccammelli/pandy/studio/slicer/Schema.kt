// SPDX-License-Identifier: MIT
// Copyright (c) Giancarlo Cammelli
package io.github.gccammelli.pandy.studio.slicer

import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonElement

/** One slicing option as Bambu Studio declares it (PrintConfig.cpp, extracted by equivalence/pandy_equiv/schema.py). */
@Serializable
data class OptionDef(
    val type: String,
    val label: String? = null,
    val full_label: String? = null,
    val category: String? = null,
    val tooltip: String? = null,
    val sidetext: String? = null,
    val min: Double? = null,
    val max: Double? = null,
    val enum: List<String>? = null,
    val enum_labels: List<String>? = null,
    val mode: String? = null,
    val readonly: Boolean = false,
    /** What the engine uses when neither the preset nor the user says; add-ons up to 0.1.8 don't tell. */
    val default: JsonElement? = null,
) {
    val defaultSetting: Setting? get() = default?.toSetting()
    val isBool get() = type == "coBool" || type == "coBools"
    val isEnum get() = enum != null
    val isVector get() = type.endsWith("s") && type != "coPercents" || type == "coPercents"
    val isNumber get() = type in setOf("coInt", "coInts", "coFloat", "coFloats", "coPercent", "coPercents", "coFloatOrPercent", "coFloatsOrPercents")
    val isInt get() = type == "coInt" || type == "coInts"
    fun labelOf(value: String) = enum?.indexOf(value)?.takeIf { it >= 0 }?.let { enum_labels?.getOrNull(it) } ?: value
}

@Serializable data class OptionGroup(val title: String, val options: List<String>)
@Serializable data class SettingsPage(val page: String, val groups: List<OptionGroup>)
@Serializable data class Layout(val process: List<SettingsPage>, val filament: List<SettingsPage>)

/**
 * Settings on the slicers' own pages that change nothing, found by EngineSettingsTest: Bambu Studio is built without the
 * first two, and the old names of the last two in OrcaSlicer's own presets win over them.
 */
internal val WITHOUT_EFFECT = setOf("max_volumetric_extrusion_rate_slope_positive", "max_volumetric_extrusion_rate_slope_negative",
    "outer_wall_filament_id", "internal_solid_filament_id")

/** Bambu Studio's options and its settings pages (Tab.cpp), shipped with the engine as pandy/schema.json and pandy/layout.json. */
class Schema(val options: Map<String, OptionDef>, val layout: Layout) {
    operator fun get(key: String) = options[key]

    /** The process settings the app offers, on the slicer's own pages, with [named] the ones the chosen preset gives a value. */
    fun processPages(named: (String) -> Boolean): List<SettingsPage> = layout.process.filter { it.page != "Dependencies" }.map { p ->
        SettingsPage(p.page, p.groups.map { g -> OptionGroup(g.title, g.options.filter { offers(it, named(it)) }) }.filter { it.options.isNotEmpty() })
    }

    /**
     * Whether the app can offer [key]. One that the preset doesn't name needs its declaration, and lists of texts are
     * left out then: without the preset's list nobody knows how many entries the engine expects.
     */
    private fun offers(key: String, named: Boolean): Boolean {
        if (key in BLOCKED_OPTIONS || key in WITHOUT_EFFECT) return false
        if (named) return true
        val def = options[key] ?: return false
        return !def.readonly && def.type != "coStrings"
    }

    companion object {
        private val json = Json { ignoreUnknownKeys = true }
        fun load(source: ProfileSource) = Schema(
            json.decodeFromString<Map<String, OptionDef>>(source.read("pandy/schema.json") ?: "{}").mapValues { (_, d) ->
                d.copy(label = utf8Repaired(d.label), full_label = utf8Repaired(d.full_label), category = utf8Repaired(d.category),
                    tooltip = utf8Repaired(d.tooltip), sidetext = utf8Repaired(d.sidetext))
            },
            json.decodeFromString(source.read("pandy/layout.json") ?: """{"process":[],"filament":[]}"""),
        )
    }
}

/**
 * Engines built so far carry a schema whose texts had their UTF-8 bytes read one character each: "°" arrives as "Â°",
 * "mm²" as "mmÂ²". Text that is such bytes, and valid UTF-8 as a whole, is read back; anything else is left as it is.
 */
internal fun utf8Repaired(text: String?): String? {
    if (text == null || text.none { it.code in 0x80..0xFF } || text.any { it.code > 0xFF }) return text
    return runCatching { ByteArray(text.length) { text[it].code.toByte() }.decodeToString(throwOnInvalidSequence = true) }.getOrDefault(text)
}

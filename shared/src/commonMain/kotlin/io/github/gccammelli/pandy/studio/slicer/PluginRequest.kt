// SPDX-License-Identifier: MIT
// Copyright (c) Giancarlo Cammelli
package io.github.gccammelli.pandy.studio.slicer

import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put

/** Protocol metadata; the model itself travels separately through a file descriptor. */
fun SliceJob.pluginRequest(): String = buildJsonObject {
    put("version", 1)
    put("printer", printer)
    put("process", process)
    put("filaments", JsonArray(filaments.map(::JsonPrimitive)))
    fun settings(values: Map<String, Setting>) = JsonObject(
        values.filterKeys { it !in BLOCKED_OPTIONS }.mapValues { it.value.json }
    )
    put("process_overrides", settings(processOverrides))
    // One object for all filaments where it says everything: a plugin up to 0.1.12 takes no list with one for each.
    put("filament_overrides", if (filamentOverrides.distinct().size > 1) JsonArray(filamentOverrides.map(::settings)) else settings(filamentOverrides.firstOrNull().orEmpty()))
    put("printer_includes", settings(printerIncludes))
    // Only when set: a plugin up to 0.1.4 refuses the field rather than slicing for the wrong nozzles.
    nozzleVolumeTypes?.let { put("nozzle_volume_type", JsonArray(it.map(::JsonPrimitive))) }
    // The same for a plate with several filaments: a plugin up to 0.1.12 refuses it.
    filamentColors?.let { put("filament_colors", JsonArray(it.map(::JsonPrimitive))) }
    filamentMap?.let { put("filament_map", JsonArray(it.map { n -> JsonPrimitive("$n") })) }
}.toString()

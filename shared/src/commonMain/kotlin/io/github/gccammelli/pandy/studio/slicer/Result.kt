// SPDX-License-Identifier: MIT
// Copyright (c) Giancarlo Cammelli
package io.github.gccammelli.pandy.studio.slicer

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.int
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive

/** What the slicer reported in result.json (Bambu Studio's CLI writes it on success and on every refusal). */
data class SliceOutcome(val returnCode: Int, val message: String) {
    val ok get() = returnCode == 0

    companion object {
        fun parse(text: String?): SliceOutcome? = runCatching {
            val o = Json.parseToJsonElement(text ?: return null).jsonObject
            SliceOutcome(o["return_code"]?.jsonPrimitive?.intOrNull ?: -1, o["error_string"]?.jsonPrimitive?.content ?: "")
        }.getOrNull()
    }
}

/**
 * Checks a sliced plate before it can be sent, as Pandy Slicer does: Bambu's printer start sequence must be there
 * (homing G28, and bed levelling G29 or the M1002 calibration hooks, before the first layer), and no temperature may
 * exceed a Bambu printer's limits. A slice from the engine always passes; this guards against broken presets.
 * Nor may any move drive the toolhead into what is already printed ([SequenceGcode]), which matters when objects print
 * one after another.
 */
object Safety {
    const val MAX_NOZZLE = 350
    const val MAX_BED = 120
    const val MAX_CHAMBER = 65
    private val command = Regex("^([A-Za-z][0-9]+)\\b")
    /** A command as the move check reads it, without its line number and leading zeros, and its words. */
    private val heating = Regex("^(?:[Nn][0-9]+\\s*)?[Mm]0*([0-9]+)(?:\\.0*([0-9]+))?([^*]*)")
    private val space = Regex("\\s+")
    /** A letter with a plain number or none, as slicers write them. */
    private val word = Regex("[A-Za-z](?:[+-]?[0-9]+(?:\\.[0-9]*)?)?")

    /** [ownSlice]: a plate sliced here has the printer maker's start sequence. A file from elsewhere may have a start code of its own. */
    fun problems(gcode: CharSequence, ownSlice: Boolean = true): List<String> {
        val out = LinkedHashSet<String>() // a file may say the same thing a million times
        if (ownSlice) {
            val firstLayer = gcode.indexOf("; CHANGE_LAYER").let { if (it < 0) gcode.length else it }
            val commands = gcode.substring(0, firstLayer).lineSequence().mapNotNull { command.find(it.substringBefore(';').trim())?.groupValues?.get(1)?.uppercase() }.toSet()
            val homes = "G28" in commands
            val levels = "G29" in commands || "M1002" in commands
            if (!homes || !levels) out += "The sliced file lacks the printer's start sequence (homing, bed levelling, purge line)."
        }
        for (line in gcode.lineSequence()) {
            // Only these set a temperature. Patterns are slow on a phone, and a file has a million lines.
            val first = line.indexOfFirst { !it.isWhitespace() }
            if (first < 0 || line[first] !in "MmNn" || line[first] in "Mm" && line.getOrNull(first + 1)?.let { it !in "016" } != false) continue
            val (number, part, rest) = heating.find(line.substringBefore(';').trim())?.destructured ?: continue
            val cmd = if (part.isEmpty()) "M$number" else "M$number.$part"
            val limit = when (number) { "104", "109" -> MAX_NOZZLE; "140", "190" -> MAX_BED; "141", "191" -> MAX_CHAMBER; "620" -> if (part == "1" || part == "10") MAX_NOZZLE else continue; else -> continue }
            // M620.1 and M620.10 flush at T. R is the S that also waits for cooling.
            val letters = if (number == "620") "T" else "SR"
            // "M104S400", "T0S400", "S 400" or "S4e2": who knows what a printer reads. Without such a word, or with a bare one, it sets none.
            val words = rest.split(space).filter { it.isNotEmpty() }
            if (rest.isNotEmpty() && !rest[0].isWhitespace() || words.any { !word.matches(it) }) { out += "The sliced file sets $cmd to a temperature Pandy can't read."; continue }
            // Of several a printer may take any.
            for (w in words) { val v = w.drop(1).toDoubleOrNull() ?: continue; if (w[0].uppercaseChar() in letters && v > limit) out += "The sliced file sets $cmd ${w[0].uppercaseChar()}$v, beyond the printer's limit of $limit °C." }
        }
        out += SequenceGcode.problems(gcode)
        return out.toList()
    }
}

/** NozzleVolumeType's numbers in both engines' PrintConfig.hpp, as slice_info.config writes them. */
private val VOLUME_TYPE_NAMES = mapOf("0" to "Standard", "1" to "High Flow", "3" to "TPU High Flow", "5" to "E3D High Flow")

/**
 * The nozzle flow types a sliced file tells the printer it is for (Metadata/slice_info.config's `nozzle_volume_type`,
 * one number per extruder, left first), or null when it doesn't say. A number Pandy doesn't know reads as itself.
 */
fun slicedNozzleVolumeTypes(files: Map<String, ByteArray>): List<String>? {
    val xml = files["Metadata/slice_info.config"]?.decodeToString() ?: return null
    val value = Regex("""key="nozzle_volume_type"\s+value="([^"]*)"""").find(xml)?.groupValues?.get(1)?.trim() ?: return null
    return value.split(' ', ',').filter { it.isNotEmpty() }.map { VOLUME_TYPE_NAMES[it] ?: it }.ifEmpty { null }
}

/** A filament a sliced plate prints with: its number (from 1) and, on a two-nozzle printer, the nozzle it is for ("left", "right"). */
data class SlicedFilament(val id: Int, val nozzle: String?)

/**
 * The filaments a sliced file prints with (Metadata/slice_info.config), in number order, or null when it doesn't say. The
 * engine decides both: it leaves out a filament nothing is printed with, and puts each on a nozzle unless the job did.
 */
fun slicedFilaments(files: Map<String, ByteArray>): List<SlicedFilament>? {
    val xml = files["Metadata/slice_info.config"]?.decodeToString() ?: return null
    fun list(key: String) = Regex("""key="$key"\s+value="([^"]*)"""").find(xml)?.groupValues?.get(1).orEmpty().split(' ', ',').filter { it.isNotEmpty() }
    val nozzles = if (list("nozzle_diameters").size > 1) list("filament_maps") else null // one number per filament of the job, 1 is the left nozzle
    return Regex("""<filament\s[^>]*?\bid="(\d+)"""").findAll(xml).map { it.groupValues[1].toInt() }.distinct().sorted()
        .map { id -> SlicedFilament(id, when (nozzles?.getOrNull(id - 1)) { "1" -> "left"; "2" -> "right"; else -> null }) }.toList().ifEmpty { null }
}

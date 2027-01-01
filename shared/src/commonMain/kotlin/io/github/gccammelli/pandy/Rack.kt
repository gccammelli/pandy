// SPDX-License-Identifier: MIT
// Copyright (c) Giancarlo Cammelli
package io.github.gccammelli.pandy

/*
 * Starting a print on the H3C and P3C, as Bambu Studio 02.09.02.65 does (SelectMachine.cpp, DeviceCore/DevMapping.cpp).
 * Their one extruder takes a hotend from a rack, and slot k of the built-in AMS 3H (unit 32 on an H3C) or AMS 3P (unit 33 on a P3C), like
 * external input 255 - k, feeds hotend k: choosing the spool chooses the hotend. This file is the only place that turns
 * spools into the print command's mapping, and it refuses whatever it can't tell.
 */

import io.github.gccammelli.pandy.studio.ui.trayLabel
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.add
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put

internal const val RACK_HA_BLOCK = "To start prints on the H3C and P3C, connect Pandy to the printer directly (LAN mode). " +
    "Home Assistant's integration can't tell the printer which hotend each spool feeds."
internal const val RACK_DROPPED = "The direct connection to the printer dropped, so the print wasn't sent. Check the connection and try again."
internal const val RACK_FILE_BLOCK = "Pandy can't tell what this file needs from the hotends, so it doesn't print it on the H3C or P3C."
private const val RACK_UNKNOWN = "Pandy doesn't know the hotend rack's state yet. Try again in a moment."

/** The sensor of a directly connected H3C or P3C whose attributes are what [rackPlan] reads. */
internal const val RACK_SENSOR = "sensor.rack_state"

/**
 * "AMS 3H" or "AMS 3P" when [unit] of a report is a built-in AMS, else null. As Bambu Studio, by the type in the low four
 * bits of its "info" (6 or 7); a report without it goes by the unit numbers 32 and 33. An "info" that can't be read
 * says nothing, and so gives null.
 */
internal fun rackAmsModel(unit: JsonObject): String? {
    val type = if ("info" !in unit) when (unit.text("id")) { "32" -> 6; "33" -> 7; else -> null }
        else (unit.text("info")?.removePrefix("0x")?.removePrefix("0X")?.toLongOrNull(16) ?: return null).let { (it and 15).toInt() }
    return when (type) {
        6 -> "AMS 3H"
        7 -> "AMS 3P"
        else -> null
    }
}
internal fun rackSlots(model: String) = if (model == "P3C") 7 else 9

/** A slot of a built-in AMS as Pandy names a tray: the unit (from 32, below the AMS HTs) in the high byte. */
internal fun isRackTray(tray: Int) = tray shr 8 in 32..127 && tray and 255 < 9

/** One filament the plate uses: its number in the project (from 1) and what it was sliced for. */
data class RackFilament(val id: Int, val type: String, val diameter: Double, val flow: String, val hardness: Int,
                        /** The nozzle the slicer planned it for: filaments that share one share its purging. */
                        val group: Int)

/** What a sliced plate asks of the printer. [model] is the file's printer ("H3C"), [count] the project's filaments. */
data class RackJob(val model: String, val count: Int, val filaments: List<RackFilament>) {
    fun toJson() = buildJsonObject {
        put("model", model); put("count", count)
        put("filaments", buildJsonArray {
            filaments.forEach { f ->
                add(buildJsonObject {
                    put("id", f.id); put("type", f.type); put("diameter", f.diameter); put("flow", f.flow)
                    put("hardness", f.hardness); put("group", f.group)
                })
            }
        })
    }

    companion object {
        fun fromJson(o: JsonObject): RackJob? {
            val filaments = (o["filaments"] as? JsonArray)?.map { e ->
                val f = e as? JsonObject ?: return null
                RackFilament(f.int("id") ?: return null, f.text("type") ?: return null, f.text("diameter")?.toDoubleOrNull() ?: return null,
                    f.text("flow") ?: return null, f.int("hardness")?.takeIf { it >= 0 } ?: return null, f.int("group")?.takeIf { it >= 0 } ?: return null)
            } ?: return null
            return RackJob(o.text("model") ?: return null, o.int("count") ?: return null, filaments)
        }
    }
}

/**
 * The job of [plate] in a sliced 3MF, from its Metadata/project_settings.config and slice_info.config, or null when
 * either leaves out something the hotend checks need.
 */
fun rackJob(projectSettings: String, sliceInfo: String, plate: Int): RackJob? {
    val settings = runCatching { json.parseToJsonElement(projectSettings) as? JsonObject }.getOrNull() ?: return null
    val model = shortModel(settings.text("printer_model")) ?: return null
    fun list(key: String) = (settings[key] as? JsonArray)?.map { (it as? JsonPrimitive)?.content.orEmpty() }
    val count = list("filament_type")?.size ?: return null
    val hardness = list("required_nozzle_HRC") ?: return null
    // The file comes from the printer's storage: every scan here goes once through it, however it is broken.
    val block = plateBlocks(sliceInfo).singleOrNull { Regex("""key="index"\s+value="$plate"""").containsMatchIn(it) } ?: return null
    val filaments = Regex("""<filament\s([^<>]*)>""").findAll(block).toList().map { m ->
        val a = Regex("""\b(\w+)="([^"]*)"""").findAll(m.groupValues[1]).associate { it.groupValues[1] to it.groupValues[2] }
        val id = a["id"]?.toIntOrNull()?.takeIf { it in 1..count } ?: return null
        RackFilament(id, a["type"]?.takeIf { it.isNotBlank() } ?: return null, a["nozzle_diameter"]?.toDoubleOrNull() ?: return null,
            a["volume_type"]?.takeIf { it.isNotBlank() } ?: return null, hardness.getOrNull(id - 1)?.toIntOrNull()?.takeIf { it >= 0 } ?: return null,
            // -1 is Bambu Studio's "not set": two of those would pass for one group, and miss a purge.
            a["group_id"]?.toIntOrNull()?.takeIf { it >= 0 } ?: return null)
    }
    if (filaments.isEmpty() || filaments.map { it.id }.distinct().size != filaments.size) return null
    return RackJob(model, count, filaments)
}

/** What stands between each "<plate>" of [xml] and the next "</plate>". */
private fun plateBlocks(xml: String): List<String> {
    val found = mutableListOf<String>()
    var from = 0
    while (true) {
        val open = xml.indexOf("<plate>", from)
        val close = if (open < 0) -1 else xml.indexOf("</plate>", open)
        if (close < 0) return found
        found += xml.substring(open + "<plate>".length, close)
        from = close + "</plate>".length
    }
}

/** [rackJob] of a whole sliced file of [size] bytes, of which [fetch] reads a part. */
suspend fun rackJob(size: Long, plate: Int, fetch: suspend (offset: Long, length: Int) -> ByteArray): RackJob? {
    suspend fun text(name: String) = zipEntry(size, listOf(Regex("Metadata/$name")), fetch = fetch)?.second?.decodeToString()
    return rackJob(text("project_settings\\.config") ?: return null, text("slice_info\\.config") ?: return null, plate)
}

/** [rackJob] of a plate the phone's slicer made: by the number it has in that file, which needn't be the model's. */
suspend fun rackJob(file: ByteArray, sliced: SlicedPlate): RackJob? = rackJob(file, sliced.index)

suspend fun rackJob(file: ByteArray, plate: Int): RackJob? =
    rackJob(file.size.toLong(), plate) { offset, length -> file.copyOfRange(offset.toInt(), offset.toInt() + length) }

sealed interface RackPlan {
    data class Refused(val reason: String) : RackPlan
    /**
     * The print command's mapping: for every filament of the project the tray ([mapping], -1 for none) and the unit and
     * slot ([mapping2], 255/255 for none). [warnings] are what Bambu Studio warns of and lets the person accept.
     */
    data class Ready(val mapping: List<Int>, val mapping2: List<Pair<Int, Int>>, val useAms: Boolean, val warnings: List<String>) : RackPlan
}

private class Refusal(val reason: String) : Exception()
private fun refuse(reason: String): Nothing = throw Refusal(reason)

private class Hotend(val number: Int, val diameter: Double, val flow: String, val hardness: Int?, val stat: Int,
                     val occupant: Int?, val bound: List<Int>)

/** Where a filament comes from: [unit] and [slot] as the command names them, the tray it holds and the hotend it feeds. */
private class Source(val unit: Int, val slot: Int, val projectTray: Int, val type: String, val hotend: Int, val builtIn: Boolean = false) {
    val external get() = unit in 247..255
}

private fun JsonObject.text(k: String) = (this[k] as? JsonPrimitive)?.takeIf { it !== kotlinx.serialization.json.JsonNull }?.content
private fun JsonObject.int(k: String) = text(k)?.toIntOrNull()
private fun JsonObject.obj(k: String) = this[k] as? JsonObject
private fun JsonObject.objects(k: String) = (this[k] as? JsonArray)?.filterIsInstance<JsonObject>()

// Bambu Studio's letters for a nozzle's flow ("HS01": hardened, standard flow) and its hardness by material.
private val FLOWS = mapOf('S' to "Standard", 'A' to "Standard", 'X' to "Standard", 'H' to "High Flow", 'E' to "High Flow",
    'U' to "TPU High Flow", 'T' to "TPU285", 'B' to "E3D High Flow")
private val HARDNESS = mapOf("00" to 20, "01" to 55, "05" to 85)

/**
 * The mapping that prints [job] on the H3C or P3C [model] with [trays] (one per filament of the job, in its order, as
 * Pandy names them), as the [report] (device.nozzle, device.holder, vir_slot, ams.ams) has the printer now, or why not.
 */
fun rackPlan(report: JsonObject, model: String, job: RackJob, trays: List<Int>): RackPlan = try {
    plan(report, model, job, trays)
} catch (e: Refusal) {
    RackPlan.Refused(e.reason)
}

private fun plan(report: JsonObject, model: String, job: RackJob, trays: List<Int>): RackPlan.Ready {
    if (!isToolRack(model)) refuse(RACK_UNKNOWN)
    if (job.model != model) refuse("This file was sliced for the ${job.model}, not the $model. Slice it again for this printer.")
    if (job.filaments.isEmpty() || job.count !in 1..64 || job.filaments.any { it.id !in 1..job.count }) refuse(RACK_FILE_BLOCK)
    if (trays.size != job.filaments.size || trays.any { it < 0 }) refuse("Load a matching filament before printing.")
    val count = rackSlots(model)

    val holder = report.obj("holder") ?: refuse(RACK_UNKNOWN)
    val info2 = holder.int("info2") ?: refuse(RACK_UNKNOWN)
    if ((info2 shr 1) and 15 !in 1..2) refuse("Pandy doesn't know this hotend rack.")
    if ((holder.int("stat") ?: refuse(RACK_UNKNOWN)) != 0) refuse("The hotend rack is moving. Try again when it is done.")
    val nozzle = report.obj("nozzle") ?: refuse(RACK_UNKNOWN)
    if (((nozzle.int("state") ?: refuse(RACK_UNKNOWN)) shr 4) and 15 != 0) refuse("The printer is still reading its hotends. Try again in a moment.")
    val exist = nozzle.int("exist") ?: refuse(RACK_UNKNOWN)
    val lost = nozzle.int("hc") ?: refuse(RACK_UNKNOWN)
    val info = nozzle.objects("info") ?: refuse(RACK_UNKNOWN)
    // Address k is hotend k, in the rack (id 0x10 + k) or on the toolhead (id 0).
    val entries = info.filter { it.int("addr_id") in 0 until count }.groupBy { it.int("addr_id")!! }
    fun there(e: JsonObject) = e.int("id")?.let { it in 0..30 && (exist shr it) and 1 == 1 } == true
    for (k in 0 until count) {
        if ((lost shr k) and 1 == 1 && entries[k].orEmpty().none(::there))
            refuse("The printer has lost track of hotend ${k + 1}. Check the rack on the printer.")
    }

    fun hotend(k: Int): Hotend {
        val name = "hotend ${k + 1}"
        val e = entries[k]?.singleOrNull() ?: refuse("Pandy doesn't know what is in $name. Try again in a moment.")
        if (!there(e)) refuse("There is no $name in the printer.")
        if ((info2 shr (5 + k)) and 1 != 1) refuse("The rack isn't calibrated for $name. Calibrate it on the printer.")
        val stat = e.int("stat") ?: refuse("Pandy doesn't know the state of $name.")
        if ((stat shr 1) and 3 != 0) refuse("The printer reports a problem with $name.")
        val type = e.text("type").orEmpty()
        val flow = type.takeIf { it.length >= 4 && it[0] == 'H' }?.let { FLOWS[it[1]] } ?: refuse("Pandy doesn't know the kind of $name.")
        val diameter = e.text("diameter")?.toDoubleOrNull()?.takeIf { it > 0 } ?: refuse("Pandy doesn't know the size of $name.")
        val bound = (e["bind_ams"] as? JsonArray)?.mapNotNull { (it as? JsonPrimitive)?.content?.toIntOrNull() }.orEmpty()
        val loaded = (stat shr 5) and 1 == 1 || (stat shr 6) and 7 != 0
        val occupant = if (!loaded) null else e.int("snow")?.takeIf { it and 255 != 255 } ?: -1
        return Hotend(k + 1, diameter, flow, HARDNESS[type.substring(2, 4)], stat, occupant, bound)
    }

    val external = report.objects("vir_slot").orEmpty()
    val units = report.obj("ams")?.objects("ams").orEmpty()
    fun unit(id: Int) = units.singleOrNull { it.int("id") == id }
    val builtInUnits = units.filter { rackAmsModel(it) != null }.mapNotNull { it.int("id") }.toSet()
    val ownAms = if (model == "P3C") "AMS 3P" else "AMS 3H"
    fun loadedType(t: JsonObject?, label: String) = t?.text("tray_type")?.takeIf { it.isNotBlank() && it != "Empty" }
        ?: refuse("$label has no filament set. Load it, or choose another spool.")

    fun source(tray: Int): Source {
        if (tray in 247..255) {
            val k = 255 - tray
            val label = "External input ${k + 1}"
            if (k >= count) refuse("The $model has no ${label.lowercase()}.")
            val t = external.singleOrNull { it.int("id") == tray }
            // Bambu Studio sends -1 for 255 and 254 only, which other printers also have.
            return Source(tray, 0, if (tray >= 254) -1 else tray, loadedType(t, label), k)
        }
        fun trayOf(id: Int, slot: Int) = unit(id)?.objects("tray")?.singleOrNull { it.int("id") == slot }
        if (isRackTray(tray)) {
            val id = tray shr 8
            val slot = tray and 255
            if (unit(id)?.let(::rackAmsModel) != ownAms || slot >= count) refuse("That slot isn't one of this printer's.")
            return Source(id, slot, (if (model == "P3C") 37 else 28) + slot, loadedType(trayOf(id, slot), "Slot ${slot + 1}"), slot, builtIn = true)
        }
        // Another AMS feeds the one hotend that lists it, and none that Pandy can't read.
        val (id, slot) = when (tray) {
            in 0..103 -> tray / 4 to tray % 4
            in 128..135 -> tray to 0
            else -> refuse("Pandy doesn't know that spool.")
        }
        val label = trayLabel(tray)
        val feeds = entries.filter { (_, es) -> es.any { e -> (e["bind_ams"] as? JsonArray)?.any { (it as? JsonPrimitive)?.content == "$id" } == true } }.keys
        val k = feeds.singleOrNull() ?: refuse("Pandy doesn't know which hotend $label feeds. Use the built-in slots, or Bambu Studio.")
        return Source(id, slot, tray, loadedType(trayOf(id, slot), label), k)
    }

    val sources = trays.map(::source)
    val warnings = mutableListOf<String>()
    val hotends = sources.map { it.hotend }.distinct().associateWith(::hotend)
    job.filaments.zip(sources).forEach { (f, s) ->
        val h = hotends.getValue(s.hotend)
        val name = "Hotend ${h.number}"
        if (f.type.trim() == "?") refuse("The file doesn't say what material filament ${f.id} is. Slice it again with the filament set.")
        if (!alikeMaterial(f.type, s.type)) refuse("Filament ${f.id} was sliced for ${f.type}, and the chosen spool holds ${s.type}.")
        // Said this way round so that a size that is no number is refused too.
        if (!(kotlin.math.abs(h.diameter - f.diameter) <= 0.001)) refuse("$name is ${h.diameter} mm, and filament ${f.id} was sliced for ${f.diameter} mm.")
        if (h.flow != f.flow) refuse("$name is a ${h.flow} hotend, and filament ${f.id} was sliced for ${f.flow}.")
        // Bambu Studio leaves the built-in slot out for a TPU285 hotend on the 3H.
        if (model == "H3C" && s.builtIn && h.flow == "TPU285") refuse("The built-in slot doesn't feed a TPU285 hotend. Use its external input.")
        if (h.hardness == null) warnings += "Pandy doesn't know how hard $name is. Check that it suits ${f.type}."
        else if (h.hardness < f.hardness) warnings += "${f.type} is harder on a nozzle than $name is made for. It may wear it out."
        if (h.stat and 1 == 1) warnings += "The printer hasn't confirmed what $name is. Check that it is ${h.diameter} mm ${h.flow}."

        val here = (s.unit shl 8) + s.slot
        if (h.occupant != here) {
            val unitThere = h.occupant?.let { it shr 8 }
            if (unitThere != null && (unitThere in 247..255 || unitThere in builtInUnits))
                warnings += "$name holds filament the printer can't take out by itself. Pull it out before printing."
            else if (h.occupant == -1) warnings += "$name holds filament Pandy can't identify. Check it before printing."
            if (s.external || model == "P3C" && s.builtIn) warnings += "Load the filament into ${name.lowercase()} by hand, or the print may pause for it."
        }
    }
    job.filaments.zip(sources).groupBy { it.second.hotend }.values.filter { it.size > 1 }.forEach { shared ->
        val name = "hotend ${shared.first().second.hotend + 1}"
        val from = shared.map { it.second }.distinctBy { it.unit to it.slot }
        if (from.size > 1 && from.any { it.external }) refuse("An external spool can't share $name with another spool. Choose different spools.")
        // The slicer purges between the filaments of one nozzle only.
        if (shared.map { it.first.group }.distinct().size > 1)
            refuse("Filaments ${shared.joinToString(" and ") { "${it.first.id}" }} would share $name, but were sliced for different ones. Choose different slots.")
        if (from.size > 1 && from.any { it.builtIn }) warnings += "The built-in slot can't unload by itself, so you will have to change filament on $name by hand."
    }
    // The printer's configuration names one hotend on which TPU slips when it is swapped.
    val slips = if (model == "P3C") 4 else 6
    if (job.filaments.size > 1 && job.filaments.zip(sources).any { (_, s) -> s.hotend == slips - 1 && "TPU" in s.type.uppercase() })
        warnings += "TPU in slot $slips may slip out while the hotend is changed. Move it to another slot."

    val used = job.filaments.map { it.id }.zip(sources).toMap()
    return RackPlan.Ready(
        List(job.count) { used[it + 1]?.projectTray ?: -1 },
        List(job.count) { i -> used[i + 1]?.let { it.unit to it.slot } ?: (255 to 255) },
        sources.any { it.unit != 255 && it.unit != 254 },
        warnings.distinct(),
    )
}

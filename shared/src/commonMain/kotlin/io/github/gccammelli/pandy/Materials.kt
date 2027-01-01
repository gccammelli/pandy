package io.github.gccammelli.pandy

import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put

/**
 * A filament the file is sliced for as one material ([slicedFor]) that would print from a tray holding another ([loaded]).
 * The printer uses the file's temperatures whatever is loaded, so PETG would be printed as cold as PLA.
 */
data class MaterialMismatch(val filament: Int, val slicedFor: String, val tray: Int, val loaded: String)

/**
 * The material [type] names, or "" when it names none: "?" is Home Assistant's "spool present but not set up". A support
 * filament as Bambu Studio writes it: "PLA-S" for Home Assistant's "Sup.PLA".
 */
private fun material(type: String?) = type.orEmpty().trim().takeUnless { it == "?" }.orEmpty()
    .let { if (it.startsWith("Sup.", ignoreCase = true) && it.length > 4) it.drop(4) + "-S" else it }

/** [material] without a support filament's mark: "PLA" for "PLA-S". */
private fun plain(type: String?) = material(type).let { if (it.endsWith("-S", ignoreCase = true)) it.dropLast(2) else it }

fun sameMaterial(a: String?, b: String?) = material(a).equals(material(b), ignoreCase = true)

/** The spools that hold [type], also under its other name ("Sup.PLA" for "PLA-S"). One that names no material never matches by that alone. */
fun List<Pair<Int, Spool>>.holding(type: String?) =
    filter { (_, s) -> s.type.equals(type, ignoreCase = true) || (material(type).isNotEmpty() && sameMaterial(type, s.type)) }

/** Like [sameMaterial], but a support filament also counts as its own material, which its profile can name ("PLA" for "PLA-S"). */
fun alikeMaterial(a: String?, b: String?) = plain(a).equals(plain(b), ignoreCase = true)

/** Whether a filament the project calls [project] was sliced as itself: Bambu Studio adds "-S" to a support filament ("PLA-S"). */
fun slicedAs(project: String?, sliced: String) = sameMaterial(project, sliced) || sameMaterial(project, plain(sliced))

/** The filaments (by index in [types]) whose tray in [trays] holds another material; see [unknownMaterials] for what can't be compared. */
fun materialMismatches(p: Printer, types: List<String>, trays: List<Int>): List<MaterialMismatch> {
    val loaded = p.loadedSpools().toMap()
    return types.mapIndexedNotNull { i, type ->
        val tray = trays.getOrNull(i) ?: return@mapIndexedNotNull null
        val spool = loaded[tray] ?: return@mapIndexedNotNull null
        if (material(type).isEmpty() || material(spool.type).isEmpty() || sameMaterial(type, spool.type)) null else MaterialMismatch(i, type, tray, spool.type)
    }
}

/** The filaments that can't be compared, as the file or the printer doesn't say its material (blank then). */
fun unknownMaterials(p: Printer, types: List<String>, trays: List<Int>): List<MaterialMismatch> {
    val loaded = p.loadedSpools().toMap()
    return types.mapIndexedNotNull { i, type ->
        val tray = trays.getOrNull(i)?.takeIf { it >= 0 } ?: return@mapIndexedNotNull null
        val holds = material(loaded[tray]?.type)
        if (material(type).isNotEmpty() && holds.isNotEmpty()) null else MaterialMismatch(i, material(type), tray, holds)
    }
}

/** What to check by eye before a print Pandy can't compare; [label] names a tray. */
fun unknownText(found: List<MaterialMismatch>, label: (Int) -> String): String = found.distinctBy { it.slicedFor to it.tray }.joinToString(" ") {
    when {
        it.slicedFor.isNotEmpty() -> "Pandy doesn't know what ${label(it.tray)} holds. This print is prepared for ${it.slicedFor}: check that it's loaded."
        it.loaded.isNotEmpty() -> "The file doesn't say which material it's prepared for. Check that it's ${it.loaded}, which ${label(it.tray)} holds."
        else -> "Pandy knows neither which material this print is prepared for nor what ${label(it.tray)} holds. Check both."
    }
}

/** A loaded spool a project's filament is sliced for instead of the designer's: its material, Bambu's filament ID and its colour. */
data class SpoolProfile(val type: String, val id: String, val color: String)

/**
 * The spools the slicer is asked to slice the [found] filaments for, one entry per project filament ([count]), null where the
 * project's own stays; null altogether when one can't be told to the slicer.
 */
fun spoolProfiles(p: Printer, count: Int, found: List<MaterialMismatch>): List<SpoolProfile?>? {
    val loaded = p.loadedSpools().toMap()
    val spools = found.associate { m ->
        val s = loaded[m.tray]?.takeIf { sameMaterial(it.type, m.loaded) && Regex("[A-Za-z0-9+\\- ]{1,40}").matches(material(it.type)) } ?: return null
        m.filament to SpoolProfile(material(s.type), s.filamentId.orEmpty().takeIf { Regex("[A-Za-z0-9_\\-]{0,40}").matches(it) }.orEmpty(), colorHex(s.color))
    }
    return List(count) { spools[it] }.takeIf { spools.isNotEmpty() && spools.keys.all { i -> i in 0 until count } }
}

/** [spools] as the slicers take them. */
internal fun spoolProfilesJson(spools: List<SpoolProfile?>) = JsonArray(spools.map { s ->
    if (s == null) JsonNull else buildJsonObject { put("type", s.type); put("id", s.id); put("color", s.color) }
})

/** Whether the slicer says in [info] that it sliced for each of the [requested] spools, and only those. A slicer that doesn't know them says nothing. */
internal fun spoolsConfirmed(info: JsonObject?, requested: List<SpoolProfile?>): Boolean {
    if (requested.isEmpty()) return true
    val applied = info?.get("applied_filaments") as? JsonArray ?: return false
    return applied.size == requested.size && requested.indices.all { i ->
        val want = requested[i]; val got = applied[i] as? JsonObject
        if (want == null) applied[i] is JsonNull else got != null && sameMaterial(got.s("type"), want.type) && got.s("id") == want.id && !got.s("preset").isNullOrBlank()
    }
}

/** What happens to the [found] filaments when the slicer can slice for the loaded spools; [several]: the plate prints more than one filament. */
fun replacementText(found: List<MaterialMismatch>, several: Boolean, slicer: String = "Bambu Studio", label: (Int) -> String): String =
    found.distinctBy { it.slicedFor to it.tray }.joinToString(" ") { "${label(it.tray)} holds ${it.loaded}; the model was prepared for ${it.slicedFor}." } +
        " Pandy slices it with $slicer's ${names(found.map { it.loaded })} settings for this printer: temperatures, cooling and flow. The designer's ${names(found.map { it.slicedFor })} settings are not used." +
        if (several) " This plate prints several filaments: check that these materials hold together." else ""

/** "PETG", or "PETG and ABS". */
private fun names(all: List<String>) = all.distinct().let { if (it.size < 2) it.firstOrNull().orEmpty() else it.dropLast(1).joinToString(", ") + " and " + it.last() }

/** The question before such a print: "Print PETG with PLA settings?". */
fun mismatchTitle(found: List<MaterialMismatch>) = "Print ${names(found.map { it.loaded })} with ${names(found.map { it.slicedFor })} settings?"

/**
 * What would happen, naming both materials of every filament concerned; [label] names a tray. [profile]: the temperatures the
 * file gives a filament (by index), like "220 °C nozzle"; the spools' own nozzle range is told when the printer [p] knows it.
 */
fun mismatchText(found: List<MaterialMismatch>, p: Printer? = null, profile: (Int) -> String? = { null }, label: (Int) -> String): String {
    val temperatures = found.map { profile(it.filament) }.distinct().singleOrNull()?.let { " ($it in the model's profile)" }.orEmpty()
    val spools = p?.loadedSpools()?.toMap().orEmpty()
    val wants = found.distinctBy { it.tray }.mapNotNull { m ->
        val s = spools[m.tray] ?: return@mapNotNull null
        val min = s.nozzleMin?.takeIf { it > 0 } ?: return@mapNotNull null
        val max = s.nozzleMax?.takeIf { it >= min } ?: return@mapNotNull null
        " The ${m.loaded} in ${label(m.tray)} is set to $min to $max °C."
    }.joinToString("")
    return found.distinctBy { it.slicedFor to it.tray }.joinToString(" ") { "${label(it.tray)} holds ${it.loaded}, but this print is prepared for ${it.slicedFor}." } +
        " It would run at ${names(found.map { it.slicedFor })} temperatures$temperatures, which can ruin the print or clog the nozzle." + wants
}

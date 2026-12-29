package io.github.gccammelli.pandy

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

fun sameMaterial(a: String?, b: String?) = material(a).equals(material(b), ignoreCase = true)

/** The spools that hold [type], also under its other name ("Sup.PLA" for "PLA-S"). One that names no material never matches by that alone. */
fun List<Pair<Int, Spool>>.holding(type: String?) =
    filter { (_, s) -> s.type.equals(type, ignoreCase = true) || (material(type).isNotEmpty() && sameMaterial(type, s.type)) }

/** Like [sameMaterial], but a support filament also counts as its own material, which its profile can name ("PLA" for "PLA-S"). */
fun alikeMaterial(a: String?, b: String?) = material(a).removeSuffix("-S").equals(material(b).removeSuffix("-S"), ignoreCase = true)

/** Whether a filament the project calls [project] was sliced as itself: Bambu Studio adds "-S" to a support filament ("PLA-S"). */
fun slicedAs(project: String?, sliced: String) = sameMaterial(project, sliced) || sameMaterial(project, material(sliced).removeSuffix("-S"))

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

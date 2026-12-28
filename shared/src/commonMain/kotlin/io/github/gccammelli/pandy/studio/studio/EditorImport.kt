// SPDX-License-Identifier: MIT
// Copyright (c) Giancarlo Cammelli
package io.github.gccammelli.pandy.studio.studio

import io.github.gccammelli.pandy.studio.io.HelperParts
import io.github.gccammelli.pandy.studio.io.ThreeMf
import io.github.gccammelli.pandy.studio.io.Zip
import io.github.gccammelli.pandy.studio.io.ZipArchive

/** The editor currently imports geometry only and cannot preserve Bambu project metadata. */
fun requirePlainEditorModel(archive: ZipArchive) {
    val entries = archive.names
    val unsupported = setOf("metadata/project_settings.config", "metadata/model_settings.config", "metadata/slic3r_pe_model.config",
        "metadata/layer_config_ranges.xml", "metadata/layer_heights_profile.txt")
    require(entries.none { it.lowercase() in unsupported }) {
        "This project contains plate or profile settings that the editor cannot preserve yet."
    }
    require(entries.any { it.endsWith(".model", ignoreCase = true) }) { "This file has no 3MF model." }
}

fun requirePlainEditorModel(bytes: ByteArray) = requirePlainEditorModel(Zip.open(bytes))

/** A plate of a project: its plater id, its name (blank when it has none) and its object instances (object id, instance number). */
data class ProjectPlate(val id: Int, val name: String, val instances: Set<Pair<String, Int>>)

/**
 * A project's plates in plate order, from its plate settings; null when the project names no plates, so every object is
 * taken. One object can have instances on several plates.
 */
fun projectPlates(archive: ZipArchive): List<ProjectPlate>? {
    val config = archive.read { it.equals("Metadata/model_settings.config", ignoreCase = true) }.values.firstOrNull()?.decodeToString() ?: return null
    fun meta(block: String, key: String) = Regex("""<metadata\s+key="$key"\s+value="([^"]*)"""").findAll(block).map { it.groupValues[1] }.toList()
    val plates = Regex("""<plate>(.*?)</plate>""", RegexOption.DOT_MATCHES_ALL).findAll(config).map { it.groupValues[1] }.toList()
    if (plates.isEmpty()) return null
    return plates.mapNotNull { block ->
        val id = meta(block, "plater_id").firstOrNull()?.toIntOrNull() ?: return@mapNotNull null
        val instances = Regex("""<model_instance>(.*?)</model_instance>""", RegexOption.DOT_MATCHES_ALL).findAll(block).mapNotNull { m ->
            val inst = m.groupValues[1]
            meta(inst, "object_id").firstOrNull()?.let { it to (meta(inst, "instance_id").firstOrNull()?.toIntOrNull() ?: 0) }
        }.toSet()
        ProjectPlate(id, unescapeXml(meta(block, "plater_name").firstOrNull().orEmpty()).trim(), instances)
    }.sortedBy { it.id }
}

fun projectPlates(bytes: ByteArray): List<ProjectPlate>? = projectPlates(Zip.open(bytes))

/** The object instances a project puts on [plate]; null when the project names no plates, so every object is taken. */
fun projectPlateObjects(bytes: ByteArray, plate: Int): Set<Pair<String, Int>>? =
    projectPlates(bytes)?.let { plates -> plates.firstOrNull { it.id == plate }?.instances ?: emptySet() }

/** The helper parts of the objects on each plate of a project. */
class PlateHelpers(private val objects: Map<String, HelperParts>, private val plates: List<ProjectPlate>?) {
    /** An object that no plate names counts for each: the slicer goes by where it stands. So does every object for a plate the project doesn't name. */
    fun on(plate: Int): HelperParts {
        val here = plates?.firstOrNull { it.id == plate }
        return objects.filterKeys { id -> here == null || here.has(id) || plates.none { it.has(id) } }.values.fold(HelperParts.NONE, HelperParts::plus)
    }

    private fun ProjectPlate.has(id: String) = instances.any { it.first == id }

    companion object {
        fun read(bytes: ByteArray, onStep: () -> Unit = {}): PlateHelpers = Zip.open(bytes, onStep).let { PlateHelpers(ThreeMf.helperParts(it, onStep), projectPlates(it)) }
    }
}

private fun unescapeXml(s: String) = s.replace("&lt;", "<").replace("&gt;", ">").replace("&quot;", "\"").replace("&apos;", "'").replace("&amp;", "&")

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
    require(entries.none { it.lowercase().replace('\\', '/') in unsupported }) {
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
    val config = ThreeMf.settings(archive, "Metadata/model_settings.config") ?: return null
    fun meta(block: String, key: String) = Regex("""<metadata\s+key="$key"\s+value="([^"]*)"""").findAll(block).map { it.groupValues[1] }.toList()
    fun blocks(text: String, tag: String) = text.splitToSequence("<$tag>").drop(1).filter { "</$tag>" in it }.map { it.substringBefore("</$tag>") }.toList()
    val plates = blocks(config, "plate")
    if (plates.isEmpty()) return null
    return plates.mapNotNull { block ->
        val id = meta(block, "plater_id").firstOrNull()?.toIntOrNull() ?: return@mapNotNull null
        val instances = blocks(block, "model_instance").mapNotNull { inst ->
            meta(inst, "object_id").firstOrNull()?.let { ThreeMf.idOf(it) to (meta(inst, "instance_id").firstOrNull()?.toIntOrNull() ?: 0) }
        }.toSet()
        ProjectPlate(id, unescapeXml(meta(block, "plater_name").firstOrNull().orEmpty()).trim(), instances)
    }.sortedBy { it.id }
}

fun projectPlates(bytes: ByteArray): List<ProjectPlate>? = projectPlates(Zip.open(bytes))

/** The object instances a project puts on [plate]; null when the project names no plates, so every object is taken. */
fun projectPlateObjects(bytes: ByteArray, plate: Int): Set<Pair<String, Int>>? =
    projectPlates(bytes)?.let { plates -> plates.firstOrNull { it.id == plate }?.instances ?: emptySet() }

/** The helper parts of the objects on each plate of a project. */
class PlateHelpers(private val objects: Map<String, HelperParts>, private val plates: Map<Int, Set<String>>?) {
    /**
     * An object that no plate names counts for each: the slicer goes by where it stands. So does every object for a plate
     * the project doesn't name, and for any when a plate can't be read.
     */
    fun on(plate: Int): HelperParts {
        val here = plates?.get(plate)?.takeIf { plate != 0 } // 0: all plates
        val placed = plates?.values?.flatMapTo(HashSet()) { it }.orEmpty()
        return objects.filterKeys { id -> here == null || id in here || id !in placed }.values.fold(HelperParts.NONE, HelperParts::plus)
    }

    /** Those of the whole file, which is what Studio opens. */
    val all get() = objects.values.fold(HelperParts.NONE, HelperParts::plus)

    companion object {
        fun read(bytes: ByteArray, onStep: () -> Unit = {}): PlateHelpers = Zip.open(bytes, onStep).let { PlateHelpers(ThreeMf.helperParts(it, onStep), ThreeMf.plateObjects(it, onStep)) }
    }
}

private fun unescapeXml(s: String) = s.replace("&lt;", "<").replace("&gt;", ">").replace("&quot;", "\"").replace("&apos;", "'").replace("&amp;", "&")

// SPDX-License-Identifier: MIT
// Copyright (c) Giancarlo Cammelli
package io.github.gccammelli.pandy.studio.studio

import io.github.gccammelli.pandy.studio.io.HelperParts
import io.github.gccammelli.pandy.studio.io.Stl
import io.github.gccammelli.pandy.studio.io.ThreeMf
import io.github.gccammelli.pandy.studio.io.Zip
import io.github.gccammelli.pandy.studio.io.ZipArchive
import io.github.gccammelli.pandy.studio.model.Mat4
import io.github.gccammelli.pandy.studio.io.SceneObject

/**
 * What a model file holds, read and ready to go in the editor ([Studio.addFile]). Reading is the slow part of opening a
 * file and touches nothing the screen shows, so it can, and for the screen's sake should, run off the main thread.
 */
sealed class ModelFile {
    /** The file's parts that aren't solid. The models are without them, so the user has to agree before it opens. */
    abstract val helpers: HelperParts

    /** A plain model file's objects. [placed]: its format says where they are (an STL's doesn't). */
    class Models(val models: List<PlacedModel>, val placed: Boolean) : ModelFile() { override val helpers get() = HelperParts.NONE }

    /** A 3MF project's plates; at least one has models. */
    class Project(val plates: List<Plate>, override val helpers: HelperParts = HelperParts.NONE) : ModelFile()

    /**
     * A project's plate: its plater [id], its name (blank when it has none) and its models. In the build, Bambu Studio
     * puts plates side by side, so the models' positions only mean something within the plate.
     */
    class Plate(val id: Int, val name: String, val models: List<PlacedModel>)

    companion object {
        /** Throws when the file can't be read. [onStep] is called regularly while it is read; throwing from it stops the reading. */
        fun read(name: String, bytes: ByteArray, onStep: () -> Unit = {}): ModelFile = when {
            name.lowercase().endsWith(".3mf") -> {
                // Opened once for all that is asked of it: opening can be slow too.
                val archive = Zip.open(bytes, onStep)
                if (runCatching { requirePlainEditorModel(archive) }.isFailure) readProject(archive, onStep)
                else {
                    val objects = ThreeMf.readBuild(archive, onStep = onStep).map { it.second }
                    require(objects.isNotEmpty()) { "This file has no objects." }
                    Models(objects.map { onStep(); PlacedModel.of(it) }, placed = true)
                }
            }
            else -> Models(listOf(PlacedModel.of(SceneObject(name.substringBeforeLast('.'), Stl.read(bytes, onStep), Mat4.identity()))), placed = false)
        }

        fun readProject(bytes: ByteArray): Project = readProject(Zip.open(bytes)) {}

        private fun readProject(archive: ZipArchive, onStep: () -> Unit): Project {
            val project = projectPlates(archive)
            val items = ThreeMf.readBuild(archive, onStep = onStep)
            val plates = project?.takeIf { it.isNotEmpty() } ?: listOf(ProjectPlate(1, "", items.map { it.first }.toSet()))
            require(plates.any { p -> items.any { it.first in p.instances } }) { "This project has no objects." }
            // Only what is on a plate goes in the editor, and an object that was nothing but helper parts leaves nothing to show.
            val used = items.filter { i -> plates.any { i.first in it.instances } }
            val opened = plates.map { p ->
                Plate(p.id, p.name, used.filter { it.first in p.instances && (it.second.helpers.isEmpty || it.second.mesh.triangleCount > 0) }.map { onStep(); PlacedModel.of(it.second) })
            }
            return Project(opened, used.fold(HelperParts.NONE) { all, i -> all + i.second.helpers }.copy(alone = opened.all { p -> p.models.all { it.mesh.triangleCount == 0 } }))
        }
    }
}

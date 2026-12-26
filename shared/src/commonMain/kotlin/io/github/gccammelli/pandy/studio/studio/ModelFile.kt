// SPDX-License-Identifier: MIT
// Copyright (c) Giancarlo Cammelli
package io.github.gccammelli.pandy.studio.studio

import io.github.gccammelli.pandy.studio.io.Stl
import io.github.gccammelli.pandy.studio.io.ThreeMf
import io.github.gccammelli.pandy.studio.model.Mat4
import io.github.gccammelli.pandy.studio.io.SceneObject

/**
 * What a model file holds, read and ready to go in the editor ([Studio.addFile]). Reading is the slow part of opening a
 * file and touches nothing the screen shows, so it can, and for the screen's sake should, run off the main thread.
 */
sealed class ModelFile {
    /** A plain model file's objects. [placed]: its format says where they are (an STL's doesn't). */
    class Models(val models: List<PlacedModel>, val placed: Boolean) : ModelFile()

    /** A 3MF project's plates; at least one has models. */
    class Project(val plates: List<Plate>) : ModelFile()

    /**
     * A project's plate: its plater [id], its name (blank when it has none) and its models. In the build, Bambu Studio
     * puts plates side by side, so the models' positions only mean something within the plate.
     */
    class Plate(val id: Int, val name: String, val models: List<PlacedModel>)

    companion object {
        /** Throws when the file can't be read. [onStep] is called regularly while a 3MF is read; throwing from it stops the reading. */
        fun read(name: String, bytes: ByteArray, onStep: () -> Unit = {}): ModelFile = when {
            Studio.isProject(name, bytes) -> readProject(bytes, onStep)
            name.lowercase().endsWith(".3mf") -> {
                val objects = ThreeMf.read(bytes, onStep = onStep)
                require(objects.isNotEmpty()) { "This file has no objects." }
                Models(objects.map { PlacedModel.of(it) }, placed = true)
            }
            else -> Models(listOf(PlacedModel.of(SceneObject(name.substringBeforeLast('.'), Stl.read(bytes), Mat4.identity()))), placed = false)
        }

        fun readProject(bytes: ByteArray, onStep: () -> Unit = {}): Project {
            val project = projectPlates(bytes)
            val items = ThreeMf.readBuild(bytes, onStep = onStep)
            val plates = project?.takeIf { it.isNotEmpty() } ?: listOf(ProjectPlate(1, "", items.map { it.first }.toSet()))
            require(plates.any { p -> items.any { it.first in p.instances } }) { "This project has no objects." }
            return Project(plates.map { p -> Plate(p.id, p.name, items.filter { it.first in p.instances }.map { onStep(); PlacedModel.of(it.second) }) })
        }
    }
}

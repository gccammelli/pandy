// SPDX-License-Identifier: MIT
// Copyright (c) Giancarlo Cammelli
package io.github.gccammelli.pandy.studio.slicer

import io.github.gccammelli.pandy.studio.io.SceneObject
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.double
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive

/**
 * Compares where a sliced file prints the objects with where they stand on the plate. Slicer plugins up to 0.1.8 let the
 * engine rearrange the plate: it prints fine, but not as drawn.
 */
object PlateLayout {
    const val MOVED = "The slicer moved your objects: they print where the preview shows them, not where you put them. " +
        "Update the Pandy slicer plugin to keep them in place."

    /** How far (mm) an edge may be off before it counts: the engine's box is of the lines it prints. */
    private const val TOLERANCE = 1.5

    private class Edges(val minX: Double, val minY: Double, val maxX: Double, val maxY: Double)

    /**
     * Whether an object of [placed] prints somewhere else, or turned, given the height (mm) of its [firstLayer]. False
     * when the [sliced] 3MF's files don't tell. Not noticed: a move within a brim or within the supports (OrcaSlicer's
     * box can include them: about 29 mm past a small foot under a wide cap), a half turn, a quarter turn of something
     * square, and an object that lands where another one of the same name stood.
     */
    fun moved(placed: List<SceneObject>, sliced: Map<String, ByteArray>, firstLayer: Double): Boolean {
        val printed = sliced["Metadata/plate_1.json"]?.let(::boxes).orEmpty()
        return placed.any { o ->
            val same = printed.filter { it.first == o.name }.ifEmpty { return@any false }
            val edges = outline(o, (firstLayer / 2).toFloat()) ?: return@any false
            same.none { fits(edges, it.second) }
        }
    }

    /** The first-layer box of every object the engine lists ("bbox_objects": left, front, right, back, brim included). */
    private fun boxes(json: ByteArray): List<Pair<String, Edges>> = runCatching {
        Json.parseToJsonElement(json.decodeToString()).jsonObject.getValue("bbox_objects").jsonArray.mapNotNull { e ->
            // Each entry by itself: an odd one must not hide the others.
            runCatching {
                val b = e.jsonObject.getValue("bbox").jsonArray.map { it.jsonPrimitive.double }
                e.jsonObject.getValue("name").jsonPrimitive.contentOrNull?.takeIf { b.size == 4 }?.to(Edges(b[0], b[1], b[2], b[3]))
            }.getOrNull()
        }
    }.getOrDefault(emptyList())

    private fun fits(drawn: Edges, printed: Edges) =
        fits(printed.minX - drawn.minX, printed.maxX - drawn.maxX) && fits(printed.minY - drawn.minY, printed.maxY - drawn.maxY)

    /**
     * Along one axis, from how far the two edges are off: a brim pushes them apart and a detail too thin to print can
     * pull one in, but both going the same way is a move, and both coming in a turn.
     */
    private fun fits(low: Double, high: Double) =
        !(low > TOLERANCE && high > TOLERANCE) && !(low < -TOLERANCE && high < -TOLERANCE) && !(low > TOLERANCE && high < -TOLERANCE)

    /**
     * The box round [o] cut at height [z], or null when nothing is there. The engines cut every layer at its middle, so
     * a detail lower than half the first layer isn't printed.
     */
    private fun outline(o: SceneObject, z: Float): Edges? {
        val mesh = o.mesh.transformed(o.transform)
        val p = mesh.positions; val t = mesh.indices
        var minX = Double.MAX_VALUE; var minY = Double.MAX_VALUE; var maxX = -Double.MAX_VALUE; var maxY = -Double.MAX_VALUE
        fun add(x: Float, y: Float) { minX = minOf(minX, x.toDouble()); maxX = maxOf(maxX, x.toDouble()); minY = minOf(minY, y.toDouble()); maxY = maxOf(maxY, y.toDouble()) }
        for (i in t.indices) {
            val a = t[i] * 3; val b = t[if (i % 3 == 2) i - 2 else i + 1] * 3
            val za = p[a + 2]; val zb = p[b + 2]
            if ((za <= z) != (zb <= z)) { val f = (z - za) / (zb - za); add(p[a] + (p[b] - p[a]) * f, p[a + 1] + (p[b + 1] - p[a + 1]) * f) }
        }
        return if (minX > maxX) null else Edges(minX, minY, maxX, maxY)
    }
}

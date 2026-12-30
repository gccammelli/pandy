// SPDX-License-Identifier: MIT
// Copyright (c) Giancarlo Cammelli
package io.github.gccammelli.pandy.studio.slicer

import io.github.gccammelli.pandy.studio.io.SceneObject
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.double
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlin.math.roundToInt
import kotlin.math.roundToLong

/**
 * Compares where a sliced file prints the objects with where they stand on the plate. Slicer plugins up to 0.1.8 let the
 * engine rearrange the plate: it prints fine, but not as drawn.
 */
object PlateLayout {
    const val MOVED = "The slicer moved your objects: they print where the preview shows them, not where you put them. " +
        "Update the Pandy slicer plugin to keep them in place."

    /** How far (mm) an edge may be off before it counts: the engine's box is of the lines it prints. */
    private const val TOLERANCE = 1.5

    private class Edges(val minX: Double, val minY: Double, val maxX: Double, val maxY: Double) {
        fun within(o: Edges) = minX >= o.minX && minY >= o.minY && maxX <= o.maxX && maxY <= o.maxY
    }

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

    /**
     * What is wrong when an object of a sliced plate ([json]: its Metadata/plate_N.json) stands inside the prime tower, or
     * null. Both engines refuse one that crosses the tower's outline, but not one that is wholly within it: with several
     * filaments the two print in the same place on every layer. Of an object made of separate pieces the engine lists one
     * box round them all; with [placed], what stands on the plate, each piece counts by itself.
     */
    fun insideTower(json: ByteArray?, placed: List<SceneObject> = emptyList()): String? {
        val all = json?.let(::listed).orEmpty()
        val tower = all.firstOrNull { it.name == TOWER_NAME && it.id >= TOWER_ID }?.edges ?: return null
        val inside = all.firstOrNull { !(it.name == TOWER_NAME && it.id >= TOWER_ID) && it.edges.within(tower) }
        if (inside == null && placed.none { pieceWithin(it, tower) }) return null
        fun mm(v: Double) = v.roundToInt()
        return "${if (inside?.name.isNullOrBlank()) "An object" else "\"${inside.name}\""} stands where the prime tower prints: X ${mm(tower.minX)} to ${mm(tower.maxX)} mm, " +
            "Y ${mm(tower.minY)} to ${mm(tower.maxY)} mm. Move it away from there and slice again."
    }

    /**
     * Whether a piece of [o], seen from above and at any height, lies wholly inside [box]. Triangles that share a corner, or
     * have corners in the same spot, are one piece.
     */
    private fun pieceWithin(o: SceneObject, box: Edges): Boolean {
        val p = o.mesh.positions; val m = o.transform.m; val corners = o.mesh.indices; val count = o.mesh.vertexCount
        val inside = BooleanArray(count); var some = 0
        for (v in 0 until count) {
            val x = p[v * 3].toDouble(); val y = p[v * 3 + 1].toDouble(); val z = p[v * 3 + 2].toDouble()
            val left = m[0] * x + m[4] * y + m[8] * z + m[12]; val front = m[1] * x + m[5] * y + m[9] * z + m[13]
            if (left >= box.minX && left <= box.maxX && front >= box.minY && front <= box.maxY) { inside[v] = true; some++ }
        }
        if (some == 0) return false
        // A tree of each corner's parent: corners with the same root are one piece.
        val parent = IntArray(count) { it }
        fun root(v: Int): Int { var at = v; while (parent[at] != at) { parent[at] = parent[parent[at]]; at = parent[at] }; return at }
        fun join(a: Int, b: Int) { parent[root(a)] = root(b) }
        for (t in 0 until o.mesh.triangleCount) { join(corners[t * 3], corners[t * 3 + 1]); join(corners[t * 3 + 1], corners[t * 3 + 2]) }
        // Only corners inside the box need comparing: a piece that leaves it does so through a triangle with one of them.
        // To a millionth of a mm, as the engine gets them.
        fun spot(v: Int, axis: Int) = (p[v * 3 + axis] * 1e6).roundToLong()
        val table = IntArray(some.takeHighestOneBit() * 4) { -1 }
        for (v in 0 until count) if (inside[v]) {
            var k = ((spot(v, 0) * 31 + spot(v, 1)) * 31 + spot(v, 2)).let { h -> (h * -0x61c8864680b583ebL ushr 33).toInt() } and table.size - 1
            while (table[k] >= 0 && (0..2).any { spot(table[k], it) != spot(v, it) }) k = k + 1 and table.size - 1
            if (table[k] < 0) table[k] = v else join(table[k], v)
        }
        val leaves = BooleanArray(count)
        for (v in corners) if (!inside[v]) leaves[root(v)] = true
        return corners.any { !leaves[root(it)] }
    }

    /** What both engines call the prime tower in the list of objects, and the first number they give one. */
    private const val TOWER_NAME = "wipe_tower"
    private const val TOWER_ID = 1000

    private class Listed(val name: String, val id: Int, val edges: Edges)

    private fun boxes(json: ByteArray): List<Pair<String, Edges>> = listed(json).map { it.name to it.edges }

    /** The first-layer box of every object the engine lists ("bbox_objects": left, front, right, back, brim included). */
    private fun listed(json: ByteArray): List<Listed> = runCatching {
        Json.parseToJsonElement(json.decodeToString()).jsonObject.getValue("bbox_objects").jsonArray.mapNotNull { e ->
            // Each entry by itself: an odd one must not hide the others.
            runCatching {
                val b = e.jsonObject.getValue("bbox").jsonArray.map { it.jsonPrimitive.double }
                val id = e.jsonObject["id"]?.jsonPrimitive?.intOrNull ?: 0
                e.jsonObject.getValue("name").jsonPrimitive.contentOrNull?.takeIf { b.size == 4 }?.let { Listed(it, id, Edges(b[0], b[1], b[2], b[3])) }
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

// SPDX-License-Identifier: MIT
// Copyright (c) Giancarlo Cammelli
package io.github.gccammelli.pandy.studio.slicer

import io.github.gccammelli.pandy.studio.io.SceneObject
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.double
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlin.math.roundToInt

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
     * What is wrong when a sliced plate ([json]: its Metadata/plate_N.json, [gcode]: what it prints, [settings]: the file's
     * project_settings.config) prints something where the prime tower stands, or null. Both engines refuse an object that crosses the tower's outline, but not one that is
     * wholly within it: with several filaments the two print in the same place. Their list has one box for an object,
     * whatever its shape, so the printed lines decide ([TowerLines]). A plate with a tower that can't be checked, also for
     * want of memory, is refused, and so is one whose list can't be read or whose tower reaches past the plate's edge. The
     * same verdicts as the slicer plugin's.
     */
    fun insideTower(json: ByteArray?, gcode: CharSequence, settings: ByteArray? = null): String? {
        if (json == null) return null // no list, nothing to compare
        val tower = try { towerIn(json) } catch (_: Exception) {
            return "Pandy couldn't check whether something prints in the prime tower's place: the plate's list of objects can't be read. Slice again."
        } ?: return null
        val chosen = settings?.let { s -> runCatching { Json.parseToJsonElement(s.decodeToString()).jsonObject }.getOrNull() }
        // The tower is then printed below the layer it belongs to, and the nozzle goes down beside the print to do it.
        if (runCatching { chosen?.get("wipe_tower_no_sparse_layers")?.jsonPrimitive?.content }.getOrNull() == "1")
            return "Pandy can't check for collisions with \"No sparse layers\" on the prime tower. Turn it off and slice again."
        val place = "X ${tower.minX.roundToInt()} to ${tower.maxX.roundToInt()} mm, Y ${tower.minY.roundToInt()} to ${tower.maxY.roundToInt()} mm"
        // The tower's place is chosen before slicing: one that came out larger must not be printed off the plate.
        if (chosen?.let(::printableArea)?.let { tower.within(it) } == false) return "The prime tower reaches past the edge of the plate: $place. Use fewer filaments or a lower plate and slice again."
        val overlap = try { TowerLines(gcode, tower.minX, tower.minY, tower.maxX, tower.maxY).overlap() } catch (_: Throwable) {
            return "Pandy couldn't check whether something prints in the prime tower's place: $place. Keep that place free and slice again."
        }
        if (!overlap) return null
        val name = listed(json).firstOrNull { !it.isTower && it.edges.within(tower) }?.name.orEmpty()
        return "${if (name.isBlank()) "An object" else "\"$name\""} stands where the prime tower prints: $place. Move it away from there and slice again."
    }

    /** What both engines call the prime tower in the list of objects, and the first number they give one. */
    private const val TOWER_NAME = "wipe_tower"
    private const val TOWER_ID = 1000

    private class Listed(val name: String, val id: Int, val edges: Edges) { val isTower get() = name == TOWER_NAME && id >= TOWER_ID }

    /** The tower's box in a plate's list of objects, null when it lists none. Fails when the list can't be read. */
    private fun towerIn(json: ByteArray): Edges? = Json.parseToJsonElement(json.decodeToString()).jsonObject.getValue("bbox_objects").jsonArray.map { it.jsonObject }
        .firstOrNull { it["name"]?.jsonPrimitive?.contentOrNull == TOWER_NAME && (it["id"]?.jsonPrimitive?.intOrNull ?: 0) >= TOWER_ID }
        ?.getValue("bbox")?.jsonArray?.map { it.jsonPrimitive.double }?.let { b -> require(b.size == 4); Edges(b[0], b[1], b[2], b[3]) }

    /** The plate the file was sliced for, a hair wider, or null when its settings don't say. */
    private fun printableArea(settings: JsonObject): Edges? = runCatching {
        val corners = settings.getValue("printable_area").jsonArray.map { c -> c.jsonPrimitive.content.split('x').map { it.toDouble() } }
        Edges(corners.minOf { it[0] } - EDGE, corners.minOf { it[1] } - EDGE, corners.maxOf { it[0] } + EDGE, corners.maxOf { it[1] } + EDGE)
    }.getOrNull()
    private const val EDGE = 0.05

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

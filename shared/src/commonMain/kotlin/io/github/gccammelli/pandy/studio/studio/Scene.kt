// SPDX-License-Identifier: MIT
// Copyright (c) Giancarlo Cammelli
package io.github.gccammelli.pandy.studio.studio

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateListOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshots.Snapshot
import io.github.gccammelli.pandy.studio.gcode.GcodeModel
import io.github.gccammelli.pandy.studio.io.SceneObject
import io.github.gccammelli.pandy.studio.model.Box
import io.github.gccammelli.pandy.studio.model.D3
import io.github.gccammelli.pandy.studio.model.FlatSide
import io.github.gccammelli.pandy.studio.model.Hull
import io.github.gccammelli.pandy.studio.model.Mat4
import io.github.gccammelli.pandy.studio.model.Mesh
import io.github.gccammelli.pandy.studio.model.P2
import io.github.gccammelli.pandy.studio.model.Planar
import io.github.gccammelli.pandy.studio.model.Rotation
import io.github.gccammelli.pandy.studio.model.Vec3

/**
 * The printable area: a rectangle from (originX, originY), as Bambu presets give it ("printable_area"). [exclude] is the
 * corner nothing may be placed on ("bed_exclude_area", e.g. the X1's 18 x 28 mm cutter zone); [plate] the printer's own
 * plate model, in bed coordinates, when the slicer plugin has one.
 */
data class Bed(
    val originX: Float = 0f, val originY: Float = 0f, val width: Float = 256f, val depth: Float = 256f, val height: Float = 256f,
    val exclude: List<Pair<Float, Float>> = emptyList(), val plate: io.github.gccammelli.pandy.studio.model.Mesh? = null,
) {
    val centerX get() = originX + width / 2
    val centerY get() = originY + depth / 2
    /** The same printable volume, whatever plate model is drawn (the camera frames this). */
    val area get() = copy(plate = null)
    /** Whether the rectangle from (x0, y0) to (x1, y1) overlaps the no-go zone. */
    fun excludes(x0: Float, y0: Float, x1: Float, y1: Float): Boolean {
        if (exclude.size < 3) return false
        val ex0 = exclude.minOf { it.first }; val ey0 = exclude.minOf { it.second }; val ex1 = exclude.maxOf { it.first }; val ey1 = exclude.maxOf { it.second }
        return x0 < ex1 - 0.01f && x1 > ex0 + 0.01f && y0 < ey1 - 0.01f && y1 > ey0 + 0.01f
    }

    companion object {
        /** From a printer preset's printable_area ("0x0", "256x0", "256x256", "0x256"), printable_height and bed_exclude_area. */
        fun of(area: List<String>?, height: String?, exclude: List<String>? = null): Bed {
            fun points(list: List<String>?) = list.orEmpty().mapNotNull { p -> p.split('x').takeIf { it.size == 2 }?.let { (a, b) -> a.toFloatOrNull()?.let { x -> b.toFloatOrNull()?.let { y -> x to y } } } }
            val pts = points(area); val h = height?.toFloatOrNull() ?: 256f
            val zone = points(exclude).takeIf { it.size >= 3 }.orEmpty()
            if (pts.isEmpty()) return Bed(height = h, exclude = zone)
            val minX = pts.minOf { it.first }; val minY = pts.minOf { it.second }
            return Bed(minX, minY, pts.maxOf { it.first } - minX, pts.maxOf { it.second } - minY, h, zone)
        }
    }
}

/**
 * A model on the plate. Its mesh is kept as loaded, centred on its own footprint; the placement is a position on the
 * bed, a rotation (Z for spinning, X/Y for laying a face down) and a scale. The object always sits on the bed: its
 * lowest point after rotation and scale is at Z 0, as Bambu Studio keeps it.
 */
class PlateObject(val id: Long, name: String, val mesh: Mesh) {
    var name by mutableStateOf(name)
    var x by mutableStateOf(0f)
    var y by mutableStateOf(0f)
    var rotX by mutableStateOf(0f)
    var rotY by mutableStateOf(0f)
    var rotZ by mutableStateOf(0f)
    var scale by mutableStateOf(Vec3(1f, 1f, 1f))
    /** 0-based filament (AMS slot in the job) this object prints with. */
    var filament by mutableIntStateOf(0)
    private var ownLayers by mutableStateOf(io.github.gccammelli.pandy.studio.layers.LayerHeights.UNIFORM)
    /**
     * How this object's layer heights are made: uniform, adaptive, ranges or a profile from its file. That profile is for
     * the object as it stood in the file: tipped over, the object goes without it, and has it back when it stands up again,
     * whatever other layer settings change meanwhile. Only [resetLayers] then drops it.
     */
    var layers: io.github.gccammelli.pandy.studio.layers.LayerHeights
        get() = ownLayers.let { if (it.imported != null && (it.adaptive != null || !rotation.upright)) it.copy(imported = null) else it }
        set(value) { ownLayers = if (value.imported == null && layers.imported == null) value.copy(imported = ownLayers.imported) else value }

    /** Back to uniform layers, without the file's profile too. */
    fun resetLayers() { ownLayers = io.github.gccammelli.pandy.studio.layers.LayerHeights.UNIFORM }

    /** How the object is turned; [rotX], [rotY] and [rotZ] in one. */
    var rotation: Rotation
        get() = Rotation.of(rotX, rotY, rotZ)
        set(value) { value.degrees().let { rotX = it.x; rotY = it.y; rotZ = it.z } }

    /** Turns the object, no more than it takes, until its own direction [down] (before any rotation) faces the bed. */
    fun face(down: D3) { rotation = Rotation.between(rotation * down, D3.DOWN) * rotation }

    /** The mesh's hull once it has been worked out; its [Known.hull] is null when the mesh has none. */
    class Known(val hull: Hull?)
    var hull: Known? = null

    private fun orientation() = Mat4.rotationZ(rotZ) * Mat4.rotationY(rotY) * Mat4.rotationX(rotX) * Mat4.scale(scale.x, scale.y, scale.z)

    private var boundsMemo: Pair<List<Any>, Box>? = null

    /** Bounds after rotation and scale, before moving on the bed. Kept until the object turns or is scaled. */
    fun localBounds(): Box {
        val key = listOf(rotX, rotY, rotZ, scale)
        boundsMemo?.let { (k, v) -> if (k == key) return v }
        return mesh.bounds(orientation()).also { boundsMemo = key to it }
    }

    fun transform(): Mat4 {
        val b = localBounds()
        return Mat4.translation(x - b.center.x, y - b.center.y, -b.min.z) * orientation()
    }

    fun worldBounds(): Box {
        val b = localBounds(); if (b.isEmpty) return b
        val move = Vec3(x - b.center.x, y - b.center.y, -b.min.z)
        return Box(b.min + move, b.max + move)
    }

    private var outlineMemo: Pair<List<Any>, List<io.github.gccammelli.pandy.studio.model.P2>>? = null
    private var footprintMemo: Pair<List<Any>, Pair<List<io.github.gccammelli.pandy.studio.model.P2>, Double>>? = null

    /**
     * The object's outline on the bed (convex hull of its placed mesh) and its height. The outline's shape is kept until
     * the object turns or is scaled, and only moved with it: a drag asks for it at every frame.
     */
    fun footprint(): Pair<List<io.github.gccammelli.pandy.studio.model.P2>, Double> {
        val key = listOf(x, y, rotX, rotY, rotZ, scale)
        footprintMemo?.let { (k, v) -> if (k == key) return v }
        val b = localBounds()
        val dx = (x - b.center.x).toDouble(); val dy = (y - b.center.y).toDouble()
        val out = outline().map { io.github.gccammelli.pandy.studio.model.P2(it.x + dx, it.y + dy) } to (b.max.z - b.min.z).toDouble()
        footprintMemo = key to out
        return out
    }

    /** The outline after rotation and scale, before moving on the bed. */
    private fun outline(): List<io.github.gccammelli.pandy.studio.model.P2> {
        val key = listOf(rotX, rotY, rotZ, scale)
        outlineMemo?.let { (k, v) -> if (k == key) return v }
        val placed = mesh.transformed(orientation())
        val p = placed.positions
        val pts = (0 until placed.vertexCount).map { io.github.gccammelli.pandy.studio.model.P2(p[it * 3].toDouble(), p[it * 3 + 1].toDouble()) }
        return io.github.gccammelli.pandy.studio.model.Planar.hull(pts).also { outlineMemo = key to it }
    }

    fun copy(newId: Long) = PlateObject(newId, name, mesh).also {
        it.x = x; it.y = y; it.rotX = rotX; it.rotY = rotY; it.rotZ = rotZ; it.scale = scale; it.filament = filament; it.ownLayers = ownLayers; it.hull = hull
    }

    companion object {
        fun of(id: Long, obj: SceneObject): PlateObject = of(id, PlacedModel.of(obj))

        /** [model] in the editor, moved by ([dx], [dy]). */
        fun of(id: Long, model: PlacedModel, dx: Float = 0f, dy: Float = 0f) = PlateObject(id, model.name, model.mesh).also {
            it.x = model.bounds.center.x + dx; it.y = model.bounds.center.y + dy; it.layers = model.layers
        }
    }
}

/**
 * A model ready for a plate: its mesh re-centred on its footprint, so placement is about the object's middle, and the
 * [bounds] it had where its file placed it. Plain data, unlike [PlateObject], so it can be made off the main thread.
 */
class PlacedModel(val name: String, val mesh: Mesh, val bounds: Box, val layers: io.github.gccammelli.pandy.studio.layers.LayerHeights) {
    companion object {
        fun of(obj: SceneObject): PlacedModel {
            val moved = obj.mesh.transformed(obj.transform)
            // A mirroring turns every triangle inside out: its corners go the other way round again, so it still faces outwards.
            val m = obj.transform.m
            val mirrored = m[0] * (m[5] * m[10] - m[6] * m[9]) - m[4] * (m[1] * m[10] - m[2] * m[9]) + m[8] * (m[1] * m[6] - m[2] * m[5]) < 0
            val world = if (!mirrored) moved else Mesh(moved.positions, IntArray(moved.indices.size) { moved.indices[if (it % 3 == 0) it else if (it % 3 == 1) it + 1 else it - 1] })
            val b = world.bounds()
            return PlacedModel(obj.name, world.transformed(Mat4.translation(-b.center.x, -b.center.y, -b.min.z)), b, obj.layers)
        }
    }
}

enum class ViewMode { PREPARE, PREVIEW }

/** The [sides] [target] can be laid on, shown on it until one is tapped ([choose]). */
class OfferedSides(val target: PlateObject, val sides: List<FlatSide>, val choose: (FlatSide) -> Unit) {
    /**
     * The sides as the 3D view draws them, in the object's own coordinates: a little smaller than they are, so neighbours
     * don't run together, and just off the surface.
     */
    val mesh: Mesh = run {
        val b = target.mesh.bounds().size; val off = maxOf(b.x, b.y, b.z) * 0.002
        val p = sides.flatMap { s ->
            val middle = s.corners.reduce { a, c -> a + c } * (1.0 / s.corners.size)
            s.corners.map { c -> middle + (c - middle) * 0.94 + s.normal * off }
        }
        Mesh(FloatArray(p.size * 3) { i -> p[i / 3].let { if (i % 3 == 0) it.x else if (i % 3 == 1) it.y else it.z }.toFloat() }, IntArray(p.size) { it })
    }

    /** The side the ray from [origin] towards [direction] (on the bed) meets first, from outside. */
    fun hit(origin: Vec3, direction: Vec3): FlatSide? {
        // In the object's own coordinates, where the sides are.
        val back = target.transform().inverted() ?: return null
        val o = D3(back.transformPoint(origin)); val d = D3(back.transformDirection(direction))
        return sides.mapNotNull { s ->
            val towards = s.normal.dot(d)
            if (towards >= 0) return@mapNotNull null // seen from behind
            val at = s.normal.dot(s.corners[0] - o) / towards; if (at <= 0) return@mapNotNull null
            val p = o + d * at
            val inside = s.corners.indices.step(3).any { i -> (0..2).all { k -> (s.corners[i + (k + 1) % 3] - s.corners[i + k]).cross(p - s.corners[i + k]).dot(s.normal) >= 0 } }
            if (inside) at to s else null
        }.minByOrNull { it.first }?.second
    }
}

/** One build plate of the project: its objects, and the name the project gave it (blank when it has none). */
class ScenePlate(name: String = "") {
    var name by mutableStateOf(name)
    val objects = mutableStateListOf<PlateObject>()
}

/**
 * Everything the 3D view draws: the plate being edited ([current]) of the project's [plates], each sliced on its own as
 * in Bambu Studio. Changes bump [version], which the view watches to redraw.
 */
class Scene {
    val plates = mutableStateListOf(ScenePlate())
    var current by mutableIntStateOf(0); private set
    /** The objects of the plate being edited. */
    val objects get() = plates[current.coerceIn(0, plates.lastIndex)].objects
    /** Objects on every plate. */
    val allObjects get() = plates.flatMap { it.objects }
    var selected by mutableStateOf<Long?>(null)
    var bed by mutableStateOf(Bed())
    var mode by mutableStateOf(ViewMode.PREPARE)
    var preview by mutableStateOf<GcodeModel?>(null)
    /** Visible preview layers, 1-based inclusive. */
    var layerLow by mutableIntStateOf(1)
    var layerHigh by mutableIntStateOf(Int.MAX_VALUE)
    /** Filament colours as #RRGGBB, by filament index. */
    var colors by mutableStateOf(listOf("#E0409C"))
    var version by mutableIntStateOf(0)
    private var offered by mutableStateOf<OfferedSides?>(null)
    /** The sides being offered to lay an object on: only while that object is selected and the plate can be edited. */
    val offeredSides get() = offered?.takeIf { it.target.id == selected && it.target in objects && mode == ViewMode.PREPARE }
    private var nextId = 1L

    fun touch() {
        // Sides offered on an object that is gone must not keep its mesh in memory.
        offered?.let { o -> if (plates.none { o.target in it.objects }) offered = null }
        version++
    }
    fun newId() = nextId++
    val selection get() = objects.firstOrNull { it.id == selected }

    fun offerSides(sides: OfferedSides?) { offered = sides; touch() }

    /** A tap along a ray of the 3D view while sides are offered: lays the object on the one it meets, if any. False when none are offered. */
    fun tapSide(origin: Vec3, direction: Vec3): Boolean {
        val sides = offeredSides ?: return false
        sides.hit(origin, direction)?.let(sides.choose)
        return true
    }

    fun add(o: PlateObject) { objects.add(o); selected = o.id; touch() }
    fun remove(id: Long) { plates.forEach { p -> p.objects.removeAll { it.id == id } }; if (selected == id) selected = null; touch() }

    /** Edits plate [index] (0-based); the selection stays with the plate it was on. */
    fun selectPlate(index: Int) {
        require(index in plates.indices) { "There is no plate ${index + 1}." }
        if (index == current) return
        current = index; selected = null; touch()
    }

    /** Adds an empty plate after the others; its index. */
    fun addPlate(name: String = ""): Int { plates.add(ScenePlate(name)); return plates.lastIndex }

    /** Removes plate [index]; the last plate left is emptied instead, so there is always one to edit. */
    fun removePlate(index: Int) {
        require(index in plates.indices) { "There is no plate ${index + 1}." }
        Snapshot.withMutableSnapshot { // readers never see the list and [current] out of step
            if (plates.size == 1) { plates[0].objects.clear(); plates[0].name = "" }
            else {
                val next = if (index < current || current == plates.lastIndex) current - 1 else current
                plates.removeAt(index); current = next.coerceIn(0, plates.lastIndex)
            }
            if (plates.size == 1 || index == current || objects.none { it.id == selected }) selected = null
        }
        touch()
    }

    /** Puts these plates in place of the current ones and edits plate [select]. */
    fun replacePlates(with: List<ScenePlate>, select: Int = 0) {
        require(with.isNotEmpty()) { "A project needs a plate." }
        Snapshot.withMutableSnapshot { plates.clear(); plates.addAll(with); current = select.coerceIn(0, plates.lastIndex); selected = null }
        touch()
    }

    /** Moves object [id] from the plate being edited to plate [target], where it keeps its place on the bed. */
    fun moveToPlate(id: Long, target: Int) {
        require(target in plates.indices) { "There is no plate ${target + 1}." }
        if (target == current) return
        val o = objects.firstOrNull { it.id == id } ?: return
        objects.remove(o); plates[target].objects.add(o)
        if (selected == id) selected = null
        touch()
    }

    /**
     * Lays objects out in rows from the bed's front-left corner, [gap] mm apart (8 by default), largest first (a simple
     * arrange), then centres the layout on the bed.
     */
    fun arrange(gap: Float = 8f, inOrder: Boolean = false, rowEndsAfter: (PlateObject) -> Boolean = { false }) {
        val margin = minOf(gap, 8f)
        var cx = bed.originX + margin; var cy = bed.originY + margin; var row = 0f
        // Largest first; or in the plate's order, with a new row after each object [rowEndsAfter] picks.
        val placing = if (inOrder) objects.toList() else objects.sortedByDescending { it.localBounds().size.let { s -> s.x * s.y } }
        var breakNext = false
        for (o in placing) {
            val s = o.localBounds().size
            if ((breakNext || cx + s.x > bed.originX + bed.width - margin) && cx > bed.originX + margin) { cx = bed.originX + margin; cy += row + gap; row = 0f }
            o.x = cx + s.x / 2; o.y = cy + s.y / 2
            cx += s.x + gap; row = maxOf(row, s.y)
            breakNext = rowEndsAfter(o)
        }
        // Centre the whole layout on the bed.
        val all = objects.map { it.worldBounds() }.reduceOrNull { a, b -> a.union(b) } ?: return
        val dx = bed.centerX - all.center.x; val dy = bed.centerY - all.center.y
        objects.forEach { it.x += dx; it.y += dy }
        touch()
    }

    /**
     * Puts the plate's objects in print order for printing one after another: lowest first, so each is shorter than
     * what prints after it and the tallest prints last (the order the slicer gets them in is the order they print).
     */
    fun orderByHeight() {
        val sorted = objects.sortedBy { it.worldBounds().size.z }
        if (sorted == objects.toList()) return
        Snapshot.withMutableSnapshot { objects.clear(); objects.addAll(sorted) }
        touch()
    }

    /** Objects that stick out of the printable volume or sit on its no-go zone (they would not slice as placed). */
    fun outside(): List<PlateObject> = objects.filter { o ->
        val b = o.worldBounds()
        b.min.x < bed.originX - 0.01f || b.min.y < bed.originY - 0.01f || b.max.x > bed.originX + bed.width + 0.01f ||
            b.max.y > bed.originY + bed.depth + 0.01f || b.max.z > bed.height + 0.01f ||
            // A turned object's box has empty corners: only its outline counts.
            bed.excludes(b.min.x, b.min.y, b.max.x, b.max.y) && Planar.hullHull(o.footprint().first, Planar.hull(bed.exclude.map { (x, y) -> P2(x.toDouble(), y.toDouble()) })) == 0.0
    }

    /** The plate being edited as the slicer gets it: every object with its final placement. */
    fun sceneObjects(): List<SceneObject> = objects.map { SceneObject(it.name, it.mesh, it.transform(), it.layers, it.filament) }
}

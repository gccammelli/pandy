// SPDX-License-Identifier: MIT
// Copyright (c) Giancarlo Cammelli
package io.github.gccammelli.pandy.studio.model

import kotlin.math.abs
import kotlin.math.max
import kotlin.math.sqrt

/**
 * A flat side a model can stand on: a face of its convex hull. [normal] points out of the model, [area] is in mm², and
 * [corners] are the triangles that make it up (three points each). In the mesh's own coordinates.
 */
class FlatSide(val normal: D3, val area: Double, val corners: List<D3>)

/**
 * The convex hull of a mesh, as triangles that point outwards (quickhull). A model rests on the bed on a face of its
 * hull and on nothing else, so these are the sides it can be laid on: over a hollow or between two feet too.
 */
class Hull private constructor(private val points: FloatArray, private val faces: IntArray, private val neighbours: IntArray, private val slack: Double) {
    val triangleCount get() = faces.size / 3
    val volume: Double get() {
        val o = point(faces[0])
        return (0 until triangleCount).sumOf { t -> (corner(t, 0) - o).dot((corner(t, 1) - o).cross(corner(t, 2) - o)) } / 6
    }

    private fun point(i: Int) = D3(points[i * 3].toDouble(), points[i * 3 + 1].toDouble(), points[i * 3 + 2].toDouble())
    private fun corner(t: Int, k: Int) = point(faces[t * 3 + k])
    private fun span(t: Int) = (corner(t, 1) - corner(t, 0)).cross(corner(t, 2) - corner(t, 0))

    /**
     * The hull's sides, largest first: neighbouring triangles that lie in one plane to within [FLAT] mm count as one, and
     * those too narrow to stand on (under [MIN_WIDTH] mm, unless the whole model is small) are left out. A ball has none.
     */
    fun sides(): List<FlatSide> {
        val spans = Array(triangleCount) { span(it) }
        val areas = DoubleArray(triangleCount) { spans[it].length() / 2 }
        val total = areas.sum(); val flat = max(FLAT, slack * 4)
        val taken = BooleanArray(triangleCount)
        val out = ArrayList<FlatSide>()
        for (seed in areas.indices.sortedByDescending { areas[it] }) {
            if (taken[seed] || areas[seed] == 0.0) continue
            val n = spans[seed].normalized(); val d = n.dot(corner(seed, 0))
            val members = ArrayList<Int>(); val next = ArrayDeque(listOf(seed)); taken[seed] = true
            while (next.isNotEmpty()) {
                val t = next.removeFirst(); members += t
                for (k in 0..2) {
                    val u = neighbours[t * 3 + k]
                    // A sliver's own direction is mostly rounding, so it's the corners that count.
                    if (!taken[u] && spans[u].dot(n) >= 0 && (0..2).all { abs(n.dot(corner(u, it)) - d) <= flat }) { taken[u] = true; next += u }
                }
            }
            val area = members.sumOf { areas[it] }
            val inside = members.toSet()
            val edge = members.sumOf { t -> (0..2).sumOf { k -> if (neighbours[t * 3 + k] in inside) 0.0 else (corner(t, (k + 1) % 3) - corner(t, k)).length() } }
            // One of the many that make up a round wall is no side.
            val width = 2 * area / edge
            if (width < MIN_WIDTH && width < sqrt(total) / 40) continue
            out += FlatSide(members.fold(D3(0.0, 0.0, 0.0)) { s, t -> s + spans[t] }.normalized(), area, members.flatMap { t -> (0..2).map { corner(t, it) } })
        }
        return out.sortedByDescending { it.area }.take(MAX_SIDES)
    }

    /** Whether no point of the mesh is outside, checked on up to a few thousand of them. */
    private fun holds(): Boolean {
        val normals = Array(triangleCount) { span(it).normalized() }
        val offsets = DoubleArray(triangleCount) { normals[it].dot(corner(it, 0)) }
        // A sliver's plane is only as sure as it is wide: rounding tilts it by that much more over the model's length.
        val length = points.maxOf { abs(it) } * 4.0
        val allowed = DoubleArray(triangleCount) { t ->
            val width = span(t).length() / (0..2).maxOf { (corner(t, (it + 1) % 3) - corner(t, it)).length() }.coerceAtLeast(1e-30)
            slack * 20 * (1 + length / width.coerceAtLeast(1e-30))
        }
        val step = max(1L, points.size / 3L * triangleCount / 20_000_000).toInt()
        for (i in 0 until points.size / 3 step step) { val p = point(i); for (t in normals.indices) if (normals[t].dot(p) - offsets[t] > allowed[t]) return false }
        return true
    }

    /** Quickhull's working state: triangles in growing arrays, each with the points still outside it as a linked list. */
    private class Builder(val p: FloatArray, val eps: Double, val jitter: Double, val check: () -> Unit) {
        val n = p.size / 3
        var count = 0
        var v = IntArray(3 * 256); var nb = IntArray(3 * 256); var plane = DoubleArray(4 * 256)
        var first = IntArray(256); var far = IntArray(256); var farBy = DoubleArray(256); var alive = BooleanArray(256)
        val next = IntArray(n) { -1 }

        fun c(i: Int, k: Int): Double {
            val at = p[i * 3 + k].toDouble()
            if (jitter == 0.0) return at
            val h = (i * 3 + k) * -1640531527
            return at + ((h xor (h ushr 15)) and 0xFFFF) / 65535.0 * jitter
        }
        fun pt(i: Int) = D3(c(i, 0), c(i, 1), c(i, 2))
        fun above(t: Int, i: Int) = plane[t * 4] * c(i, 0) + plane[t * 4 + 1] * c(i, 1) + plane[t * 4 + 2] * c(i, 2) - plane[t * 4 + 3]

        fun add(a: Int, b: Int, d: Int): Int {
            val t = count++
            if (t == first.size) {
                val s = t * 2
                v = v.copyOf(s * 3); nb = nb.copyOf(s * 3); plane = plane.copyOf(s * 4); first = first.copyOf(s); far = far.copyOf(s); farBy = farBy.copyOf(s); alive = alive.copyOf(s)
            }
            v[t * 3] = a; v[t * 3 + 1] = b; v[t * 3 + 2] = d
            val o = pt(a); val normal = (pt(b) - o).cross(pt(d) - o).normalized()
            plane[t * 4] = normal.x; plane[t * 4 + 1] = normal.y; plane[t * 4 + 2] = normal.z; plane[t * 4 + 3] = normal.dot(o)
            first[t] = -1; far[t] = -1; farBy[t] = 0.0; alive[t] = true
            return t
        }

        fun give(i: Int, from: Int, until: Int) {
            for (t in from until until) {
                val h = above(t, i)
                if (h > eps) { next[i] = first[t]; first[t] = i; if (h > farBy[t]) { farBy[t] = h; far[t] = i }; return }
            }
        }

        fun start(thick: Double): Boolean {
            var a = 0; var b = 0
            for (k in 0..2) {
                var lo = 0; var hi = 0
                for (i in 1 until n) { if (c(i, k) < c(lo, k)) lo = i; if (c(i, k) > c(hi, k)) hi = i }
                if ((pt(hi) - pt(lo)).length() > (pt(b) - pt(a)).length()) { a = lo; b = hi }
            }
            val o = pt(a); val line = pt(b) - o
            if (line.length() <= thick) return false
            val along = line.normalized()
            var d = -1; var best = thick
            for (i in 0 until n) { val h = (pt(i) - o).cross(along).length(); if (h > best) { best = h; d = i } }
            if (d < 0) return false
            val normal = line.cross(pt(d) - o).normalized()
            var e = -1; best = thick
            for (i in 0 until n) { val h = abs((pt(i) - o).dot(normal)); if (h > best) { best = h; e = i } }
            if (e < 0) return false
            if ((pt(e) - o).dot(normal) > 0) { val s = b; b = d; d = s } // so the first triangle faces away from the fourth point
            add(a, b, d); add(a, e, b); add(b, e, d); add(d, e, a)
            // Across the edges a-b, b-c and c-a of each.
            intArrayOf(1, 2, 3, 3, 2, 0, 1, 3, 0, 2, 1, 0).copyInto(nb)
            for (i in 0 until n) if (i != a && i != b && i != d && i != e) give(i, 0, 4)
            return true
        }

        /** Null when rounding made the hull's surface tear. */
        fun build(): Pair<IntArray, IntArray>? {
            val edgeFrom = HashMap<Int, Int>() // a horizon edge by its first point: which triangle's which edge it was
            val stack = ArrayList<Int>(); val visible = ArrayList<Int>()
            var t = -1; var steps = 0
            while (++t < count) {
                if (!alive[t] || far[t] < 0) continue
                if (steps++ % 256 == 0) check()
                val eye = far[t]
                edgeFrom.clear(); visible.clear(); stack += t; alive[t] = false
                while (stack.isNotEmpty()) {
                    val f = stack.removeAt(stack.lastIndex); visible += f
                    for (k in 0..2) {
                        val g = nb[f * 3 + k]
                        if (alive[g] && above(g, eye) > eps) { alive[g] = false; stack += g }
                    }
                }
                for (f in visible) for (k in 0..2) if (alive[nb[f * 3 + k]] && edgeFrom.put(v[f * 3 + k], f * 3 + k) != null) return null
                if (edgeFrom.size < 3) return null
                val new = count; var at = edgeFrom.keys.first(); val from = at
                do {
                    val e = edgeFrom.remove(at) ?: return null
                    val to = v[e - e % 3 + (e % 3 + 1) % 3]
                    val other = nb[e]
                    val f = add(at, to, eye)
                    nb[f * 3] = other
                    val back = (0..2).firstOrNull { v[other * 3 + it] == to && v[other * 3 + (it + 1) % 3] == at } ?: return null
                    nb[other * 3 + back] = f
                    if (f > new) { nb[f * 3 + 2] = f - 1; nb[(f - 1) * 3 + 1] = f }
                    at = to
                } while (at != from)
                if (edgeFrom.isNotEmpty()) return null
                nb[new * 3 + 2] = count - 1; nb[(count - 1) * 3 + 1] = new
                for (f in visible) {
                    var i = first[f]; first[f] = -1
                    while (i >= 0) { val after = next[i]; next[i] = -1; if (i != eye) give(i, new, count); i = after }
                }
            }
            val number = IntArray(count); var live = 0
            for (f in 0 until count) if (alive[f]) number[f] = live++
            val faces = IntArray(live * 3); val sides = IntArray(live * 3)
            for (f in 0 until count) if (alive[f]) for (k in 0..2) { faces[number[f] * 3 + k] = v[f * 3 + k]; sides[number[f] * 3 + k] = number[nb[f * 3 + k]] }
            return faces to sides
        }
    }

    companion object {
        /** How far (mm) neighbours may be off one plane and still be one side. */
        const val FLAT = 0.01
        /** The narrowest side (mm) worth standing on: twice its area over the length of its edge, so a strip's width. */
        const val MIN_WIDTH = 1.5
        const val MAX_SIDES = 200

        /**
         * The hull of [mesh], or null when it has none (a flat sheet, a line, nothing at all). [check] is called now and
         * then, to stop by throwing. Takes seconds for a million triangles: not for the main thread. [firstTry] lets a test begin
         * with the points already moved.
         */
        fun of(mesh: Mesh, firstTry: Int = 0, check: () -> Unit = {}): Hull? {
            val p = mesh.positions
            if (mesh.vertexCount < 4 || p.any { !it.isFinite() }) return null
            val b = mesh.bounds()
            val reach = maxOf(abs(b.min.x), abs(b.min.y), abs(b.min.z)).coerceAtLeast(maxOf(abs(b.max.x), abs(b.max.y), abs(b.max.z)))
            // What single precision leaves of a flat face's flatness.
            val eps = reach * 4e-7
            for (attempt in firstTry..3) {
                // Many points in one plane can tear the surface; moved by next to nothing, they no longer lie in one.
                val jitter = if (attempt == 0) 0.0 else eps * 10 * attempt
                // Then double precision tells inside from outside, and nothing is "nearly" on a plane.
                val builder = Builder(p, if (attempt == 0) eps else reach * 1e-12, jitter, check)
                if (!builder.start(eps * 10 + jitter * 2)) return null
                val (faces, neighbours) = builder.build() ?: continue
                Hull(p, faces, neighbours, eps + jitter).takeIf { it.holds() }?.let { return it }
            }
            return null
        }
    }
}

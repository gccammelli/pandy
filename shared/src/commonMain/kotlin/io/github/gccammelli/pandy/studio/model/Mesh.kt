// SPDX-License-Identifier: MIT
// Copyright (c) Giancarlo Cammelli
package io.github.gccammelli.pandy.studio.model

import kotlin.math.sqrt

/** Axis-aligned bounds; an empty box has min greater than max on at least one axis. */
data class Box(val min: Vec3, val max: Vec3) {
    val isEmpty get() = min.x > max.x || min.y > max.y || min.z > max.z
    val size get() = if (isEmpty) Vec3(0f, 0f, 0f) else max - min
    val center get() = if (isEmpty) Vec3(0f, 0f, 0f) else (min + max) * 0.5f
    fun union(other: Box): Box = when { isEmpty -> other; other.isEmpty -> this; else -> Box(Vec3(minOf(min.x,other.min.x),minOf(min.y,other.min.y),minOf(min.z,other.min.z)), Vec3(maxOf(max.x,other.max.x),maxOf(max.y,other.max.y),maxOf(max.z,other.max.z))) }
}

/** Triangle mesh with packed XYZ positions and three indices per triangle. */
class Mesh(val positions: FloatArray, val indices: IntArray) {
    init { require(positions.size % 3 == 0) { "Positions must contain XYZ triples" }; require(indices.size % 3 == 0) { "Indices must contain triangle triples" }; requireIndices() }
    private fun requireIndices() = require(indices.all { it in 0 until vertexCount }) { "Mesh index out of range" }
    val vertexCount get() = positions.size / 3
    val triangleCount get() = indices.size / 3
    private fun vertex(i: Int) = Vec3(positions[i*3], positions[i*3+1], positions[i*3+2])

    fun bounds(): Box {
        if (vertexCount == 0) return Box(Vec3(Float.POSITIVE_INFINITY,Float.POSITIVE_INFINITY,Float.POSITIVE_INFINITY), Vec3(Float.NEGATIVE_INFINITY,Float.NEGATIVE_INFINITY,Float.NEGATIVE_INFINITY))
        var min = vertex(0); var max = min
        for (i in 1 until vertexCount) { val p=vertex(i); min=Vec3(minOf(min.x,p.x),minOf(min.y,p.y),minOf(min.z,p.z)); max=Vec3(maxOf(max.x,p.x),maxOf(max.y,p.y),maxOf(max.z,p.z)) }
        return Box(min,max)
    }
    /** The bounds of this mesh moved by [matrix] (a rotation, scale and move), without making the moved mesh. */
    fun bounds(matrix: Mat4): Box {
        requireIndices() // as making it would
        val m = matrix.m; val lo = FloatArray(3) { Float.POSITIVE_INFINITY }; val hi = FloatArray(3) { Float.NEGATIVE_INFINITY }
        for (i in positions.indices step 3) {
            val x = positions[i]; val y = positions[i + 1]; val z = positions[i + 2]
            for (k in 0..2) { val v = m[k] * x + m[4 + k] * y + m[8 + k] * z + m[12 + k]; if (v < lo[k]) lo[k] = v; if (v > hi[k]) hi[k] = v }
        }
        return Box(Vec3(lo[0], lo[1], lo[2]), Vec3(hi[0], hi[1], hi[2]))
    }
    fun transformed(matrix: Mat4): Mesh { val p=FloatArray(positions.size); for(i in 0 until vertexCount) { val v=matrix.transformPoint(vertex(i)); p[i*3]=v.x;p[i*3+1]=v.y;p[i*3+2]=v.z }; return Mesh(p,indices.copyOf()) }
    /**
     * The corners of [count] triangles from [first] on, as they are drawn: position and normal of each, six floats, into
     * [out]. All of a big mesh at once takes several times the mesh's own memory.
     */
    fun flatShaded(first: Int, count: Int, out: FloatArray) {
        var k = 0
        for (t in first until first + count) {
            val a = vertex(indices[t * 3]); val b = vertex(indices[t * 3 + 1]); val c = vertex(indices[t * 3 + 2]); val n = (b - a).cross(c - a).normalized()
            for (j in 0..2) { val v = if (j == 0) a else if (j == 1) b else c; out[k++] = v.x; out[k++] = v.y; out[k++] = v.z; out[k++] = n.x; out[k++] = n.y; out[k++] = n.z }
        }
    }
    fun flatNormals(): FloatArray { val out=FloatArray(triangleCount*3); for(t in 0 until triangleCount) { val a=vertex(indices[t*3]);val b=vertex(indices[t*3+1]);val c=vertex(indices[t*3+2]);val n=(b-a).cross(c-a).normalized();out[t*3]=n.x;out[t*3+1]=n.y;out[t*3+2]=n.z }; return out }
    fun volume(): Float { var sum=0.0; for(t in 0 until triangleCount) { val a=vertex(indices[t*3]);val b=vertex(indices[t*3+1]);val c=vertex(indices[t*3+2]);sum += a.dot(b.cross(c)).toDouble()/6.0 }; return sum.toFloat() }
    fun surfaceArea(): Float { var area=0.0; for(t in 0 until triangleCount) { val a=vertex(indices[t*3]);val b=vertex(indices[t*3+1]);val c=vertex(indices[t*3+2]);area += sqrt((b-a).cross(c-a).dot((b-a).cross(c-a))).toDouble()/2.0 }; return area.toFloat() }
    fun merged(other: Mesh): Mesh { val p=positions.copyOf(positions.size+other.positions.size);other.positions.copyInto(p,positions.size);val ix=indices.copyOf(indices.size+other.indices.size);for(i in other.indices.indices)ix[indices.size+i]=other.indices[i]+vertexCount;return Mesh(p,ix) }

    /** This mesh without the triangles in [ranges], and without the vertices only they have: those would count in [bounds]. */
    fun without(ranges: List<IntRange>): Mesh {
        if (ranges.isEmpty()) return this
        // Gone through once, side by side with the triangles: there can be many of both.
        val sorted = ranges.sortedBy { it.first }; var next = 0
        val kept = (0 until triangleCount).filter { t ->
            while (next < sorted.size && sorted[next].last < t) next++
            next == sorted.size || t < sorted[next].first
        }
        val place = IntArray(vertexCount) { -1 }; val p = FloatArray(positions.size); var count = 0
        val ix = IntArray(kept.size * 3) { i ->
            val v = indices[kept[i / 3] * 3 + i % 3]
            if (place[v] < 0) { positions.copyInto(p, count * 3, v * 3, v * 3 + 3); place[v] = count++ }
            place[v]
        }
        return Mesh(p.copyOf(count * 3), ix)
    }

    companion object {
        val empty get() = Mesh(FloatArray(0), IntArray(0))
        /** All of [meshes] in one, copied once however many there are. */
        fun merged(meshes: List<Mesh>): Mesh {
            val p = FloatArray(meshes.sumOf { it.positions.size }); val ix = IntArray(meshes.sumOf { it.indices.size }); var v = 0; var i = 0
            for (m in meshes) { m.positions.copyInto(p, v * 3); for (index in m.indices) ix[i++] = index + v; v += m.vertexCount }
            return Mesh(p, ix)
        }
    }
}

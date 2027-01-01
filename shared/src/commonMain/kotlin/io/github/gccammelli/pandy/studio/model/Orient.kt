// SPDX-License-Identifier: MIT
// Copyright (c) Giancarlo Cammelli
package io.github.gccammelli.pandy.studio.model

import kotlin.math.PI
import kotlin.math.cbrt
import kotlin.math.cos
import kotlin.math.sqrt

/**
 * Finds the way up in which a model prints with the least trouble: little support, a good footing, not taller than need
 * be. Pandy's own estimate: the desktop slicers have theirs, and don't always choose the same side.
 */
object Orient {
    /** What a way up costs, each part relative to the model's size. [down] is the model's own direction that faces the bed. */
    class Way(val down: D3, val overhang: Double, val support: Double, val contact: Double, val height: Double) {
        /**
         * Support counts by its volume and by the surface it scars. The footing counts as much: a point or an edge hardly
         * sticks, a tenth of the model's face is plenty. Height is print time, and decides between equals. With these
         * weights a set of eight test models, 3DBenchy among them, came out as with both desktop slicers but for one, an
         * L that Pandy lays on its side.
         */
        val cost get() = support + overhang + 1.0 / (1 + contact / 0.03) + 0.15 * height
    }

    /** How much better (in [Way.cost]) another way up must be to turn a model that already stands well. */
    private const val WORTH_TURNING = 0.02
    /** Sides tried, the largest ones. */
    private const val SIDES = 40
    /** A face within this of the bed (mm) is printed on it: about a first layer. */
    private const val ON_BED = 0.2

    /**
     * The direction of [mesh] (its own, as scaled by [scale]) that should face the bed. [now]: the one that does.
     * Surfaces flatter than [supportAngle] degrees from level need support, as the slicers' threshold angle. Null when
     * nothing is better than [now]. [check]: see [Hull.of].
     */
    fun best(mesh: Mesh, scale: Vec3, now: D3, supportAngle: Double, hull: Hull? = null, check: () -> Unit = {}): D3? {
        val shape = hull ?: Hull.of(mesh, check = check) ?: return null
        val sides = shape.sides().take(SIDES).map { scaled(it.normal, scale) }
        val axes = listOf(D3(0.0, 0.0, -1.0), D3(0.0, 0.0, 1.0), D3(1.0, 0.0, 0.0), D3(-1.0, 0.0, 0.0), D3(0.0, 1.0, 0.0), D3(0.0, -1.0, 0.0))
        // The way it stands comes first, and what is nearly the same way only once.
        val tried = ArrayList<D3>()
        for (d in listOf(now.normalized()) + sides + axes) if (tried.none { it.dot(d) > 1 - 1e-7 }) tried += d
        val ways = weigh(mesh, scale, tried, cbrt(shape.volume * scale.x * scale.y * scale.z), supportAngle, check)
        val best = ways.minBy { it.cost }
        return best.down.takeIf { best.cost < ways[0].cost - WORTH_TURNING }
    }

    /** A side's direction on the scaled model. */
    fun scaled(normal: D3, scale: Vec3) = D3(normal.x / scale.x, normal.y / scale.y, normal.z / scale.z).normalized()

    /** Weighs each of [directions] facing the bed; [size] is the side of a cube as big as the model. */
    fun weigh(mesh: Mesh, scale: Vec3, directions: List<D3>, size: Double, supportAngle: Double, check: () -> Unit = {}): List<Way> {
        val p = mesh.positions; val ix = mesh.indices; val n = directions.size
        val dx = DoubleArray(n) { directions[it].x }; val dy = DoubleArray(n) { directions[it].y }; val dz = DoubleArray(n) { directions[it].z }
        val bottom = DoubleArray(n) { -Double.MAX_VALUE }; val top = DoubleArray(n) { Double.MAX_VALUE }
        val sx = scale.x.toDouble(); val sy = scale.y.toDouble(); val sz = scale.z.toDouble()
        for (v in 0 until mesh.vertexCount) {
            if (v % 65536 == 0) check()
            val x = p[v * 3] * sx; val y = p[v * 3 + 1] * sy; val z = p[v * 3 + 2] * sz
            for (i in 0 until n) { val h = dx[i] * x + dy[i] * y + dz[i] * z; if (h > bottom[i]) bottom[i] = h; if (h < top[i]) top[i] = h }
        }
        val steep = cos(supportAngle.coerceIn(0.0, 90.0) * PI / 180)
        val overhang = DoubleArray(n); val support = DoubleArray(n); val contact = DoubleArray(n)
        // Some files wind every triangle inwards: which side is out then comes from the sign of the volume.
        val out = if (volume(mesh, check) < 0) -1 else 1
        for (t in 0 until mesh.triangleCount) {
            if (t % 16384 == 0) check()
            val a = ix[t * 3] * 3; val b = ix[t * 3 + 1] * 3; val c = ix[t * 3 + 2] * 3
            val ax = p[a] * sx; val ay = p[a + 1] * sy; val az = p[a + 2] * sz
            val bx = p[b] * sx; val by = p[b + 1] * sy; val bz = p[b + 2] * sz
            val cx = p[c] * sx; val cy = p[c + 1] * sy; val cz = p[c + 2] * sz
            val nx = (by - ay) * (cz - az) - (bz - az) * (cy - ay)
            val ny = (bz - az) * (cx - ax) - (bx - ax) * (cz - az)
            val nz = (bx - ax) * (cy - ay) - (by - ay) * (cx - ax)
            val twice = sqrt(nx * nx + ny * ny + nz * nz)
            if (twice == 0.0) continue
            for (i in 0 until n) {
                val facing = out * (nx * dx[i] + ny * dy[i] + nz * dz[i]) // twice the area seen from the bed
                if (facing <= steep * twice || facing <= 0) continue
                val ha = bottom[i] - (ax * dx[i] + ay * dy[i] + az * dz[i])
                val hb = bottom[i] - (bx * dx[i] + by * dy[i] + bz * dz[i])
                val hc = bottom[i] - (cx * dx[i] + cy * dy[i] + cz * dz[i])
                if (maxOf(ha, hb, hc) <= ON_BED) contact[i] += facing / 2
                else { overhang[i] += facing / 2; support[i] += facing / 2 * (ha + hb + hc) / 3 }
            }
        }
        val area = size * size
        return directions.indices.map { Way(directions[it], overhang[it] / area, support[it] / area / size, contact[it] / area, (bottom[it] - top[it]) / size) }
    }

    /** Six times what [mesh] holds, negative when its triangles face inwards; measured from its first corner. */
    private fun volume(mesh: Mesh, check: () -> Unit): Double {
        val p = mesh.positions; val ix = mesh.indices
        var sum = 0.0
        for (t in 0 until mesh.triangleCount) {
            if (t % 16384 == 0) check()
            fun at(k: Int, axis: Int) = (p[ix[t * 3 + k] * 3 + axis] - p[axis]).toDouble()
            val ax = at(0, 0); val ay = at(0, 1); val az = at(0, 2)
            val bx = at(1, 0); val by = at(1, 1); val bz = at(1, 2)
            val cx = at(2, 0); val cy = at(2, 1); val cz = at(2, 2)
            sum += ax * (by * cz - bz * cy) + ay * (bz * cx - bx * cz) + az * (bx * cy - by * cx)
        }
        return sum
    }
}

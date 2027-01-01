// SPDX-License-Identifier: MIT
// Copyright (c) Giancarlo Cammelli
package io.github.gccammelli.pandy.studio.model

import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.atan2
import kotlin.math.cos
import kotlin.math.round
import kotlin.math.sin
import kotlin.math.sqrt

/** A direction or point in double precision, for geometry that mustn't add up single precision's errors. */
data class D3(val x: Double, val y: Double, val z: Double) {
    constructor(v: Vec3) : this(v.x.toDouble(), v.y.toDouble(), v.z.toDouble())
    operator fun plus(o: D3) = D3(x + o.x, y + o.y, z + o.z)
    operator fun minus(o: D3) = D3(x - o.x, y - o.y, z - o.z)
    operator fun times(k: Double) = D3(x * k, y * k, z * k)
    fun dot(o: D3) = x * o.x + y * o.y + z * o.z
    fun cross(o: D3) = D3(y * o.z - z * o.y, z * o.x - x * o.z, x * o.y - y * o.x)
    fun length() = sqrt(dot(this))
    fun normalized(): D3 { val l = length(); return if (l == 0.0) this else this * (1 / l) }

    companion object {
        /** Towards the bed. */
        val DOWN = D3(0.0, 0.0, -1.0)
    }
}

enum class Axis { X, Y, Z }

/** A turn in space: a 3 x 3 rotation matrix, row by row. */
class Rotation private constructor(private val m: DoubleArray) {
    operator fun times(o: Rotation) = Rotation(DoubleArray(9) { i -> (0..2).sumOf { k -> m[i / 3 * 3 + k] * o.m[k * 3 + i % 3] } })
    operator fun times(v: D3) = D3(m[0] * v.x + m[1] * v.y + m[2] * v.z, m[3] * v.x + m[4] * v.y + m[5] * v.z, m[6] * v.x + m[7] * v.y + m[8] * v.z)
    fun inverse() = Rotation(DoubleArray(9) { i -> m[i % 3 * 3 + i / 3] })

    /** Whether what stood upright still does: at most a turn about the vertical (to a hundredth of a degree). */
    val upright get() = m[8] > 1 - 1e-8

    /**
     * The angles (degrees) that give this turn as X first, then Y, then Z about the bed's axes, each from -180 (not
     * included) to 180, to a ten thousandth: less than a thousandth of a millimetre at the far end of any plate.
     */
    fun degrees(): Vec3 {
        val flat = sqrt(m[0] * m[0] + m[3] * m[3])
        // Standing exactly on Y = ±90° X and Z turn about the same line: all of it goes to X.
        return if (flat < 1e-9) Vec3(tidy(atan2(-m[5], m[4])), tidy(atan2(-m[6], flat)), 0f)
        else Vec3(tidy(atan2(m[7], m[8])), tidy(atan2(-m[6], flat)), tidy(atan2(m[3], m[0])))
    }

    companion object {
        val NONE = Rotation(doubleArrayOf(1.0, 0.0, 0.0, 0.0, 1.0, 0.0, 0.0, 0.0, 1.0))

        /** By [degrees] about one of the bed's axes, counter-clockwise seen from its positive end. */
        fun about(axis: Axis, degrees: Double): Rotation = when (axis) {
            Axis.X -> about(D3(1.0, 0.0, 0.0), degrees * PI / 180)
            Axis.Y -> about(D3(0.0, 1.0, 0.0), degrees * PI / 180)
            Axis.Z -> about(D3(0.0, 0.0, 1.0), degrees * PI / 180)
        }

        /** By [x], then [y], then [z] degrees about the bed's axes, as [degrees] gives them. */
        fun of(x: Float, y: Float, z: Float) = about(Axis.Z, z.toDouble()) * about(Axis.Y, y.toDouble()) * about(Axis.X, x.toDouble())

        /** The smallest turn that takes direction [from] to direction [to]. */
        fun between(from: D3, to: D3): Rotation {
            val a = from.normalized(); val b = to.normalized()
            val axis = a.cross(b); val sin = axis.length(); val cos = a.dot(b)
            if (sin < 1e-12) {
                if (cos > 0) return NONE
                // Straight back: about X where that is square to it, as one would tip it over by hand.
                val side = if (abs(a.x) < 0.9) D3(1.0, 0.0, 0.0) else D3(0.0, 1.0, 0.0)
                return about((side - a * side.dot(a)).normalized(), PI)
            }
            return about(axis * (1 / sin), atan2(sin, cos))
        }

        private fun about(u: D3, angle: Double): Rotation {
            val c = cos(angle); val s = sin(angle); val k = 1 - c
            return Rotation(doubleArrayOf(
                c + u.x * u.x * k, u.x * u.y * k - u.z * s, u.x * u.z * k + u.y * s,
                u.y * u.x * k + u.z * s, c + u.y * u.y * k, u.y * u.z * k - u.x * s,
                u.z * u.x * k - u.y * s, u.z * u.y * k + u.x * s, c + u.z * u.z * k,
            ))
        }

        private fun tidy(radians: Double): Float {
            val d = round(radians * 180 / PI * 10_000) / 10_000
            return (if (d <= -180) d + 360 else if (d == 0.0) 0.0 else d).toFloat() // and no "-0"
        }
    }
}

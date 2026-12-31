// SPDX-License-Identifier: MIT
// Copyright (c) Giancarlo Cammelli
package io.github.gccammelli.pandy.studio.slicer

import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.atan2
import kotlin.math.ceil
import kotlin.math.cos
import kotlin.math.floor
import kotlin.math.hypot
import kotlin.math.max
import kotlin.math.min
import kotlin.math.sin

/**
 * Whether a sliced plate prints something else where it prints the prime tower. Layer by layer, the lines of both are laid
 * on a grid of [CELL] mm squares, of which only those round the tower are kept. The same rule as the slicer plugin's.
 *
 * [left], [front], [right] and [back] (mm): where the engine says the tower's first layer is, its widest.
 */
internal class TowerLines(private val gcode: CharSequence, left: Double, front: Double, right: Double, back: Double) {
    // Counted from one place on every plate, so that a line falls into the same squares wherever the tower stands.
    private val firstX = square(left) - MARGIN; private val firstY = square(front) - MARGIN
    private val columns = size(left, right); private val rows = size(front, back)
    private val minX = LOW + firstX * CELL; private val maxX = LOW + (firstX + columns) * CELL
    private val minY = LOW + firstY * CELL; private val maxY = LOW + (firstY + rows) * CELL

    /** The layer that last printed in a square: the tower's lines, and all others. */
    private val tower = IntArray(columns * rows); private val others = IntArray(columns * rows)
    private var layer = 1
    private var shared = 0
    private var towerSeen = false

    private fun square(at: Double) = floor((at - LOW) / CELL).toInt()

    private fun size(from: Double, to: Double): Int {
        require(to >= from && to - from <= WIDEST) { "Not a prime tower." }
        return ceil((to - from) / CELL).toInt() + 2 * MARGIN + 1
    }

    /** Fails when the plate has no line of the tower: then there is nothing to compare with. */
    fun overlap(): Boolean {
        val words = Words()
        var feature = ""; var inTower = false; var at = 0
        var x = 0.0; var y = 0.0; var e = 0.0; var relative = false; var relativeE = false
        while (at < gcode.length) {
            var end = at; while (end < gcode.length && gcode[end] != '\n' && gcode[end] != '\r') end++
            when (gcode[at]) {
                ';' -> when {
                    starts(at, end, CHANGE) -> { layer++; shared = 0 }
                    starts(at, end, FEATURE) -> feature = gcode.subSequence(at + FEATURE.length, end).toString().trim()
                    starts(at, end, TOWER_START) -> inTower = true
                    starts(at, end, TOWER_END) -> inTower = false
                }
                'G' -> {
                    words.read(at, end)
                    when (words.command) {
                        90 -> relative = false
                        91 -> relative = true // of X and Y; M82 and M83 are E's
                        92 -> { x = words.x.or(x); y = words.y.or(y); e = words.e.or(e) }
                        0, 1, 2, 3 -> {
                            val toX = (if (relative) x + words.x else words.x).or(x); val toY = (if (relative) y + words.y else words.y).or(y)
                            val pushed = if (relativeE) words.e else words.e - e
                            e = if (relativeE) e + words.e.or(0.0) else words.e.or(e)
                            val own = inTower || feature == TOWER
                            // A full circle names no place to go to.
                            val moves = toX != x || toY != y || words.command > 1 && (words.i.or(0.0) != 0.0 || words.j.or(0.0) != 0.0)
                            if (pushed > 0 && moves && words.command > 0 && (own || feature !in NOT_OBJECTS)) {
                                if (words.command < 2 || words.i.isNaN() && words.j.isNaN()) line(x, y, toX, toY, own) else arc(x, y, toX, toY, words.i.or(0.0), words.j.or(0.0), words.command == 2, own)
                                if (shared > MOST) return true
                            }
                            x = toX; y = toY
                        }
                    }
                }
                'M' -> if (starts(at, end, "M82")) relativeE = false else if (starts(at, end, "M83")) relativeE = true
            }
            at = end + 1
        }
        check(towerSeen) { "The plate has no line of the prime tower." }
        return false
    }

    private fun starts(at: Int, end: Int, text: String): Boolean {
        if (end - at < text.length) return false
        for (i in text.indices) if (gcode[at + i] != text[i]) return false
        return true
    }

    private fun mark(x: Double, y: Double, own: Boolean) {
        val column = square(x) - firstX; val row = square(y) - firstY
        if (column !in 0 until columns || row !in 0 until rows) return
        val at = row * columns + column; val mine = if (own) tower else others
        if (own) towerSeen = true
        if (mine[at] == layer) return
        mine[at] = layer
        if ((if (own) others else tower)[at] == layer) shared++
    }

    /** Whether something this wide and deep can reach the squares at all. */
    private fun near(left: Double, right: Double, front: Double, back: Double) = right >= minX && left <= maxX && back >= minY && front <= maxY

    private fun line(x: Double, y: Double, toX: Double, toY: Double, own: Boolean) {
        if (!near(min(x, toX), max(x, toX), min(y, toY), max(y, toY))) return
        val steps = ceil(hypot(toX - x, toY - y) / STEP).toInt().coerceIn(1, MOST_STEPS)
        repeat(steps + 1) { k -> mark(x + (toX - x) * k / steps, y + (toY - y) * k / steps, own) }
    }

    private fun arc(x: Double, y: Double, toX: Double, toY: Double, i: Double, j: Double, clockwise: Boolean, own: Boolean) {
        val centreX = x + i; val centreY = y + j; val radius = hypot(i, j)
        if (!near(centreX - radius, centreX + radius, centreY - radius, centreY + radius)) return
        val from = atan2(y - centreY, x - centreX)
        var turn = atan2(toY - centreY, toX - centreX) - from
        if (clockwise) { if (turn >= -TINY) turn -= 2 * PI } else if (turn <= TINY) turn += 2 * PI
        val steps = ceil(abs(turn) * radius / STEP).toInt().coerceIn(1, MOST_STEPS)
        repeat(steps + 1) { k -> val angle = from + turn * k / steps; mark(centreX + radius * cos(angle), centreY + radius * sin(angle), own) }
    }

    /** This number, or [other] when the line had none. */
    private fun Double.or(other: Double) = if (isNaN()) other else this

    /** The numbers of a G command, NaN for one it hasn't: nothing is made for each of a million lines. */
    private inner class Words {
        var command = -1; var x = NONE; var y = NONE; var e = NONE; var i = NONE; var j = NONE
        private var at = 0

        fun read(from: Int, end: Int) {
            x = NONE; y = NONE; e = NONE; i = NONE; j = NONE
            at = from + 1; command = number(end).let { if (it >= 0 && it < 100 && it % 1 == 0.0) it.toInt() else -1 }
            while (at < end && gcode[at] != ';') when (gcode[at++]) {
                'X' -> x = number(end); 'Y' -> y = number(end); 'E' -> e = number(end); 'I' -> i = number(end); 'J' -> j = number(end)
            }
        }

        private fun number(end: Int): Double {
            val minus = at < end && gcode[at] == '-'; if (minus || at < end && gcode[at] == '+') at++
            var value = 0.0; var scale = 0.0; var digits = 0
            while (at < end) {
                val c = gcode[at]
                if (c == '.' && scale == 0.0) scale = 1.0
                else if (c in '0'..'9') { value = value * 10 + (c - '0'); scale *= 10; digits++ }
                else break
                at++
            }
            if (digits == 0) return NONE
            if (scale > 1) value /= scale
            return if (minus) -value else value
        }
    }

    private companion object {
        const val CELL = 0.4
        const val LOW = -50.0
        /** Half a square. A line can still leave out one whose corner it only clips: lines side by side may touch. */
        const val STEP = 0.2
        /** Squares round the tower's box, for what its other layers reach further. */
        const val MARGIN = 5
        /** This many squares of a layer may have both: lines that only touch. */
        const val MOST = 3
        const val NONE = Double.NaN
        const val WIDEST = 1000.0
        const val MOST_STEPS = 100_000
        const val TINY = 1e-9
        /** The printer's own code, the line round everything, and what comes before the first feature. */
        val NOT_OBJECTS = setOf("", "Custom", "Skirt")
        const val CHANGE = "; CHANGE_LAYER"
        const val FEATURE = "; FEATURE:"
        const val TOWER = "Prime tower"
        const val TOWER_START = "; WIPE_TOWER_START"
        const val TOWER_END = "; WIPE_TOWER_END"
    }
}

// SPDX-License-Identifier: MIT
// Copyright (c) Giancarlo Cammelli
package io.github.gccammelli.pandy.studio.slicer

/**
 * A sliced plate's bytes read as text, a byte to a character, without copying them: a plate can be 100 MB, and a String of
 * it more than an app may have. G-code is ASCII; other letters stand only in names, which the checks compare with each
 * other. [alive] is asked again and again while the text is read, and can throw to stop that.
 */
class GcodeText(private val bytes: ByteArray, private val from: Int = 0, private val to: Int = bytes.size, private val alive: () -> Unit = {}) : CharSequence {
    override val length get() = to - from
    override fun get(index: Int): Char = (bytes[from + index].toInt() and 0xFF).toChar()
    override fun subSequence(startIndex: Int, endIndex: Int): CharSequence { alive(); return GcodeText(bytes, from + startIndex, from + endIndex, alive) }
    override fun toString() = bytes.decodeToString(from, to)
}

// SPDX-License-Identifier: MIT
// Copyright (c) Giancarlo Cammelli
package io.github.gccammelli.pandy.studio.io

/** Why an archive with more entries than allowed is refused. */
internal const val TOO_MANY = "The file has too many files in it"

/** An onStep whose exception, of any type, gets out of a reader as it is: readers take some types for a damaged archive. */
internal class Steps(private val onStep: () -> Unit) : () -> Unit {
    private var stopped: Throwable? = null

    override fun invoke() = try { onStep() } catch (e: Throwable) { stopped = e; throw e }

    /** Throws again what [onStep] threw, if it did. */
    fun check() { stopped?.let { throw it } }

    fun <R> reading(read: () -> R): R = try { read() } catch (e: Throwable) { check(); throw e }
}

/** The [ZipObstacle] of an entry with these [flags] and packing [method]: stored and deflated ones can be read. */
internal fun obstacle(flags: Int, method: Int) = if (flags and 1 != 0) ZipObstacle.Password else if (method != 0 && method != 8) ZipObstacle.Packing else null

/** The upper half of code page 437, the ZIP format's own alphabet for names that aren't UTF-8. */
private const val CP437 = "ÇüéâäàåçêëèïîìÄÅÉæÆôöòûùÿÖÜ¢£¥₧ƒáíóúñÑªº¿⌐¬½¼¡«»░▒▓│┤╡╢╖╕╣║╗╝╜╛┐└┴┬├─┼╞╟╚╔╩╦╠═╬╧╨╤╥╙╘╒╓╫╪┘┌█▄▌▐▀αßΓπΣσµτΦΘΩδ∞φε∩≡±≥≤⌠⌡÷≈°∙·√ⁿ²■\u00A0"

private fun utf8(raw: ByteArray): String? = try { raw.decodeToString(throwOnInvalidSequence = true) } catch (e: CharacterCodingException) { null }

/** A backslash becomes a wide one: in Japanese and Chinese names it is the second half of a letter, and no folder ends there. */
private fun cp437(raw: ByteArray) = raw.joinToString("") { b -> (if (b == '\\'.code.toByte()) '\uFF3C' else if (b >= 0) b.toInt().toChar() else CP437[b + 128]).toString() }

/**
 * An archive's entry names from their bytes: UTF-8 where they are that, marked so or not, as many programs don't. Any other name is
 * from an older program, as in ZIPs made on Windows: code page 437 gives every byte a letter of its own, so different names stay
 * different, if not always spelled right. Should two still read the same, the later one gets a number. Only the same bytes twice give
 * the same name twice, for the reader to refuse. Throwing from [onStep] stops it.
 */
internal fun entryNames(raw: List<ByteArray>, onStep: () -> Unit = {}): List<String> {
    // Either way of reading gives different bytes different names.
    val asUtf8 = HashMap<String, String>(); val asCp437 = HashMap<String, String>(); val names = UniqueNames(onStep)
    return raw.map { bytes ->
        onStep()
        val name = utf8(bytes)
        if (name != null) asUtf8.getOrPut(name) { names.next(name) } else cp437(bytes).let { asCp437.getOrPut(it) { names.next(it) } }
    }
}

/** Gives every name once: "a/lid.stl", then "a/lid (2).stl" and so on. Throwing from [onStep] stops it. */
internal class UniqueNames(private val onStep: () -> Unit) {
    private val taken = HashSet<String>(); private val last = HashMap<String, Int>()

    fun next(name: String): String {
        if (taken.add(name)) return name
        val dot = name.lastIndexOf('.').takeIf { it > name.lastIndexOf('/') } ?: name.length
        while (true) {
            onStep()
            val n = (last[name] ?: 1) + 1; last[name] = n
            val numbered = name.substring(0, dot) + " ($n)" + name.substring(dot)
            if (taken.add(numbered)) return numbered
        }
    }
}

// SPDX-License-Identifier: MIT
// Copyright (c) Giancarlo Cammelli
package io.github.gccammelli.pandy.studio.io

/** Why an archive with more entries than allowed is refused. */
internal const val TOO_MANY = "The file has too many files in it"

/** The [ZipObstacle] of an entry with these [flags] and packing [method]: stored and deflated ones can be read. */
internal fun obstacle(flags: Int, method: Int) = if (flags and 1 != 0) ZipObstacle.Password else if (method != 0 && method != 8) ZipObstacle.Packing else null

/** The upper half of code page 437, the ZIP format's own alphabet for names that aren't UTF-8. */
private const val CP437 = "ÇüéâäàåçêëèïîìÄÅÉæÆôöòûùÿÖÜ¢£¥₧ƒáíóúñÑªº¿⌐¬½¼¡«»░▒▓│┤╡╢╖╕╣║╗╝╜╛┐└┴┬├─┼╞╟╚╔╩╦╠═╬╧╨╤╥╙╘╒╓╫╪┘┌█▄▌▐▀αßΓπΣσµτΦΘΩδ∞φε∩≡±≥≤⌠⌡÷≈°∙·√ⁿ²■\u00A0"

private fun utf8(raw: ByteArray): String? = try { raw.decodeToString(throwOnInvalidSequence = true) } catch (e: CharacterCodingException) { null }
private fun cp437(raw: ByteArray) = raw.joinToString("") { b -> (if (b >= 0) b.toInt().toChar() else CP437[b + 128]).toString() }

/**
 * An archive's entry names from their bytes, each with whether the archive marks it as UTF-8. Many programs write UTF-8 without the mark,
 * so unmarked names are read as such while all of them can be. Otherwise they are from an older program, as ZIPs made on Windows
 * often are: code page 437 gives every byte a letter of its own, so different names stay different, if not always spelled right.
 * Should two still read the same, the later one gets a number. Only the same bytes twice give the same name twice, for the reader to refuse.
 */
internal fun entryNames(raw: List<Pair<ByteArray, Boolean>>): List<String> {
    val old = raw.any { (name, marked) -> !marked && utf8(name) == null }
    val taken = HashMap<String, ByteArray>()
    return raw.map { (bytes, marked) ->
        val read = (if (old && !marked) null else utf8(bytes)) ?: cp437(bytes)
        generateSequence(1) { it + 1 }.map { numbered(read, it) }.first { taken.getOrPut(it) { bytes }.contentEquals(bytes) }
    }
}

/** "a/lid.stl" as the [n]th of its name: "a/lid (2).stl", and unchanged for the first. */
internal fun numbered(name: String, n: Int): String {
    val dot = name.lastIndexOf('.').takeIf { it > name.lastIndexOf('/') } ?: name.length
    return if (n == 1) name else name.substring(0, dot) + " ($n)" + name.substring(dot)
}

// SPDX-License-Identifier: MIT
// Copyright (c) Giancarlo Cammelli
package io.github.gccammelli.pandy.studio.io

import io.github.gccammelli.pandy.zipStored
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue

/** What every platform's own ZIP reader has to refuse. */
class ZipDamageTest {
    private val file = zipStored(listOf("a.txt" to "one".encodeToByteArray(), "b.txt" to "three".encodeToByteArray(), "c.txt" to ByteArray(0)))
    private fun msg(bytes: ByteArray) = assertFailsWith<IllegalArgumentException> { Zip.read(bytes) }.message.orEmpty()
    private fun places(text: String) = file.indices.filter { i -> i + text.length <= file.size && text.indices.all { file[i + it] == text[it].code.toByte() } }
    private fun changed(at: List<Int>, to: Char) = file.copyOf().also { for (i in at) it[i] = to.code.toByte() }

    @Test fun aWholeArchiveIsRead() = assertEquals(mapOf("a.txt" to "one", "b.txt" to "three", "c.txt" to ""), Zip.read(file).mapValues { it.value.decodeToString() })

    @Test fun changedContentIsRefused() = assertTrue("b.txt is damaged" in msg(changed(places("three"), 'T')))

    @Test fun aNameThatAppearsTwiceIsRefused() = assertTrue("a.txt appears twice" in msg(changed(places("b.txt"), 'a')))

    /** [files] with ZIP64 fields everywhere, as desktop slicers write them. [length]: what the first says it has unpacked. */
    private fun zip64(vararg files: Pair<String, String>, length: Long? = null): ByteArray {
        val out = ArrayList<Byte>(); val directory = ArrayList<Byte>()
        fun ArrayList<Byte>.le(size: Int, vararg values: Long) { for (v in values) for (k in 0 until size) add((v shr (8 * k)).toByte()) }
        for ((name, text) in files) {
            val data = text.encodeToByteArray(); val at = out.size.toLong(); val crc = io.github.gccammelli.pandy.crc32(data).toLong() and 0xffffffffL
            out.le(4, 0x04034b50); out.le(2, 45, 0, 0, 0, 0x21); out.le(4, crc, 0xffffffff, 0xffffffff); out.le(2, name.length.toLong(), 0)
            out.addAll(name.encodeToByteArray().toList()); out.addAll(data.toList())
            directory.le(4, 0x02014b50); directory.le(2, 45, 45, 0, 0, 0, 0x21); directory.le(4, crc, 0xffffffff, 0xffffffff); directory.le(2, name.length.toLong(), 33, 0, 0, 0); directory.le(4, 0, 0xffffffff)
            directory.addAll(name.encodeToByteArray().toList()); directory.le(2, 0x7855, 1); directory.add(7) // another program's field comes first
            directory.le(2, 1, 24); directory.le(8, length?.takeIf { at == 0L } ?: data.size.toLong(), data.size.toLong(), at)
        }
        val offset = out.size.toLong(); out.addAll(directory); val end = out.size.toLong(); val n = files.size.toLong()
        out.le(4, 0x06064b50); out.le(8, 44); out.le(2, 45, 45); out.le(4, 0, 0); out.le(8, n, n, directory.size.toLong(), offset)
        out.le(4, 0x07064b50, 0); out.le(8, end); out.le(4, 1)
        out.le(4, 0x06054b50); out.le(2, 0, 0, 0xffff, 0xffff); out.le(4, 0xffffffff, 0xffffffff); out.le(2, 0)
        return out.toByteArray()
    }

    @Test fun anArchiveWithZip64FieldsIsRead() {
        val archive = Zip.open(zip64("a.txt" to "one", "b.txt" to "three"))
        assertEquals(listOf("a.txt", "b.txt"), archive.names.toList()); assertEquals(5L, archive.size("b.txt"))
        assertEquals("three", archive.read("b.txt")!!.decodeToString())
    }

    @Test fun falseZip64SizesAreRefused() {
        for (size in listOf(1L shl 40, Long.MAX_VALUE)) assertTrue("expands to more than" in msg(zip64("a.txt" to "one", "b.txt" to "two", length = size)))
        for (size in listOf(2L, 4L, -1L)) assertTrue(msg(zip64("a.txt" to "one", length = size)).startsWith("Malformed ZIP archive"), "$size")
    }

    @Test fun anArchiveKnowsItsEntriesSizes() { val archive = Zip.open(file); assertEquals(listOf(3L, 5L, 0L), archive.names.map(archive::size)) }

    @Test fun aNameThatDiffersBetweenTheHeadersIsRefused() = assertTrue("X.txt is damaged" in msg(changed(listOf(places("a.txt").last()), 'X')))
}

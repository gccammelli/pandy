// SPDX-License-Identifier: MIT
// Copyright (c) Giancarlo Cammelli
package io.github.gccammelli.pandy.studio.io

import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue

/** The ZIP reader and writer on archives that are empty, truncated or ask for something unsafe. */
class ZipEdgeTest {
    private fun msg(block: () -> Unit) = assertFailsWith<IllegalArgumentException> { block() }.message.orEmpty()

    @Test fun anEmptyArchiveReadsAsNoEntries() {
        val empty = byteArrayOf(0x50, 0x4b, 0x05, 0x06) + ByteArray(18)
        assertEquals(0, Zip.read(empty).size)
        assertEquals(0, Zip.read(Zip.write(emptyList())).size)
    }

    @Test fun aSpannedMarkerPassesTheSignatureCheckButTheBodyIsStillValidated() {
        val spanned = byteArrayOf(0x50, 0x4b, 0x07, 0x08, 1, 2, 3)
        assertTrue(runCatching { Zip.read(spanned) }.let { it.isSuccess || it.exceptionOrNull() is IllegalArgumentException })
        assertTrue("missing ZIP signature" in msg { Zip.read(byteArrayOf(0x50, 0x4b, 0x01, 0x02)) })
        assertTrue("missing ZIP signature" in msg { Zip.read(byteArrayOf(0x50, 0x4b, 0x03)) })
        assertTrue("missing ZIP signature" in msg { Zip.read(byteArrayOf(0x51, 0x4b, 0x03, 0x04)) })
        assertTrue("missing ZIP signature" in msg { Zip.read(byteArrayOf(0x50, 0x4c, 0x03, 0x04)) })
        assertTrue("missing ZIP signature" in msg { Zip.read(byteArrayOf(0x50, 0x4b, 0x03, 0x05)) })
    }

    @Test fun aTruncatedArchiveIsReportedAsMalformed() {
        val good = Zip.write(listOf("a.txt" to ByteArray(2000) { (it % 7).toByte() }), deflate = true)
        val m = msg { Zip.read(good.copyOf(good.size / 2)) }
        assertTrue(m.startsWith("Malformed ZIP archive"), m)
    }

    @Test fun entryNamesMustBeRelativeAndNonEmpty() {
        assertTrue("relative path" in msg { Zip.write(listOf("" to byteArrayOf(1))) })
        assertTrue("relative path" in msg { Zip.write(listOf("/abs.txt" to byteArrayOf(1))) })
    }

    @Test fun duplicateEntriesFailTheWrite() {
        val m = msg { Zip.write(listOf("a" to byteArrayOf(1), "a" to byteArrayOf(2))) }
        assertTrue(m.startsWith("Could not write ZIP archive"), m)
    }

    @Test fun storedEntriesKeepTheirBytes() {
        val data = ByteArray(300) { it.toByte() }
        assertContentEquals(data, Zip.read(Zip.write(listOf("d.bin" to data), deflate = false)).getValue("d.bin"))
    }

    /**
     * An archive whose every entry and directory use ZIP64 fields, as in a real OrcaSlicer project. The local
     * headers name an unknown compression on purpose: only a reader that follows the directory can read the archive.
     */
    private fun zip64(vararg files: Pair<String, String>, length: Long? = null, extraId: Int = 1): ByteArray {
        val out = java.io.ByteArrayOutputStream(); val dir = java.io.ByteArrayOutputStream()
        fun java.io.ByteArrayOutputStream.le(bytes: Int, vararg values: Long) { for (v in values) for (k in 0 until bytes) write((v shr (8 * k)).toInt()) }
        for ((name, text) in files) {
            val data = text.encodeToByteArray(); val at = out.size().toLong(); val crc = java.util.zip.CRC32().apply { update(data) }.value
            out.le(4, 0x04034b50); out.le(2, 45, 0, 99, 0, 0x21); out.le(4, crc, 0xffffffff, 0xffffffff); out.le(2, name.length.toLong(), 0)
            out.write(name.encodeToByteArray()); out.write(data)
            dir.le(4, 0x02014b50); dir.le(2, 45, 45, 0, 0, 0, 0x21); dir.le(4, crc, 0xffffffff, 0xffffffff); dir.le(2, name.length.toLong(), 33, 0, 0, 0); dir.le(4, 0, 0xffffffff)
            // Another program's field comes first and must be passed over.
            dir.write(name.encodeToByteArray()); dir.le(2, 0x7855, 1); dir.write(7)
            dir.le(2, extraId.toLong(), 24); dir.le(8, length ?: data.size.toLong(), data.size.toLong(), at)
        }
        val offset = out.size().toLong(); out.write(dir.toByteArray()); val end = out.size().toLong(); val n = files.size.toLong()
        out.le(4, 0x06064b50); out.le(8, 44); out.le(2, 45, 45); out.le(4, 0, 0); out.le(8, n, n, dir.size().toLong(), offset)
        out.le(4, 0x07064b50, 0); out.le(8, end); out.le(4, 1)
        out.le(4, 0x06054b50); out.le(2, 0, 0, n, n); out.le(4, dir.size().toLong(), 0xffffffff); out.le(2, 0)
        return out.toByteArray()
    }

    @Test fun aZip64ArchiveIsReadThroughItsDirectory() {
        val file = zip64("a.txt" to "one", "b.txt" to "three")
        assertEquals(mapOf("a.txt" to "one", "b.txt" to "three"), Zip.read(file).mapValues { it.value.decodeToString() })
        assertEquals(listOf("a.txt", "b.txt"), Zip.names(file).toList())
        assertEquals(setOf("b.txt"), Zip.read(file) { it == "b.txt" }.keys)
    }

    @Test fun aFalseZip64SizeIsRefused() {
        assertTrue("expands to more than" in msg { Zip.read(zip64("a.txt" to "one", length = 1L shl 40)) })
        assertTrue("expands to more than" in msg { Zip.read(zip64("a.txt" to "one", "b.txt" to "two", length = Long.MAX_VALUE)) })
        for (file in listOf(zip64("a.txt" to "one", length = -1), zip64("a.txt" to "one", extraId = 2))) assertTrue(msg { Zip.read(file) }.startsWith("Malformed ZIP archive"))
    }

    /**
     * Whatever byte of an archive is damaged, or wherever it is cut off, the reader gives back an entry as it was
     * written, leaves it out or says the archive is malformed: never other content, and no other kind of failure.
     */
    @Test fun noDamageGetsPastTheReader() {
        val written = mapOf("a.txt" to "one", "b.txt" to "three")
        val plain = Zip.write(listOf("a.txt" to "one".encodeToByteArray(), "b.txt" to "three".encodeToByteArray()))
        val stored = Zip.write(listOf("a.txt" to "one".encodeToByteArray(), "b.txt" to "three".encodeToByteArray()), deflate = false)
        for (good in listOf(plain, stored, zip64("a.txt" to "one", "b.txt" to "three"))) {
            fun check(what: String, bad: ByteArray) {
                val read = runCatching { Zip.read(bad) }
                read.onSuccess { assertTrue(it.all { (name, data) -> written[name] == data.decodeToString() }, "$what: $it") }
                read.onFailure { assertTrue(it is IllegalArgumentException, "$what: $it") }
            }
            for (n in good.indices) check("cut at $n", good.copyOf(n))
            for (at in good.indices) for (v in listOf(0, 1, 0x7f, 0xff)) check("byte $at = $v", good.copyOf().also { it[at] = v.toByte() })
            for (at in 0..good.size - 4) for (v in listOf(0, 0xff)) check("4 bytes at $at = $v", good.copyOf().also { it.fill(v.toByte(), at, at + 4) })
            for (at in 0..good.size - 8) check("8 bytes at $at", good.copyOf().also { it.fill(-1, at, at + 7); it[at + 7] = 0x7f })
        }
    }

    @Test fun entriesBeyondTheEndRecordsCountAreFoundAndCounted() {
        val five = Zip.write(List(5) { "$it.txt" to "$it".encodeToByteArray() })
        val one = five.copyOf().also { it[it.size - 14] = 1; it[it.size - 12] = 1 }
        assertEquals(List(5) { "$it.txt" }, Zip.open(one).names.toList()); assertEquals("4", Zip.open(one).read("4.txt")!!.decodeToString())
        assertEquals(TOO_MANY, msg { Zip.open(one, maxEntries = 4) })
        // Bytes after the file, and a signature between directory and end record, still don't matter.
        assertEquals(5, Zip.open(five + ByteArray(100)).names.size)
    }

    @Test fun aFalseCountOfEntriesDoesntMakeThemTooMany() {
        val two = Zip.write(listOf("a.txt" to "one".encodeToByteArray(), "b.txt" to "two".encodeToByteArray()))
        for (count in listOf(0xffff, 6000)) {
            val file = two.copyOf().also { for (at in listOf(8, 10)) { it[it.size - 22 + at] = count.toByte(); it[it.size - 22 + at + 1] = (count shr 8).toByte() } }
            assertEquals(listOf("a.txt", "b.txt"), Zip.open(file, maxEntries = 5000).names.toList())
        }
    }

    /** Without a usable directory the entries are found one after the other; what is refused with one is refused then too. */
    @Test fun anArchiveWithoutADirectoryKeepsTheRules() {
        fun cut(file: ByteArray) = file.copyOf(file.size - 22)
        val twice = Zip.write(listOf("a.txt" to "one".encodeToByteArray(), "b.txt" to "two".encodeToByteArray()))
        for (at in twice.indices) if (twice[at] == 'b'.code.toByte() && twice[at + 1] == '.'.code.toByte()) twice[at] = 'a'.code.toByte()
        assertTrue("a.txt appears twice" in msg { Zip.read(twice) }); assertTrue("a.txt appears twice" in msg { Zip.read(cut(twice)) })
        // 410 MB of zeros, written a megabyte at a time: the test must not need the room itself.
        val bomb = java.io.ByteArrayOutputStream().also { out ->
            java.util.zip.ZipOutputStream(out).use { zip -> val mb = ByteArray(1 shl 20); for (name in listOf("a", "b")) { zip.putNextEntry(java.util.zip.ZipEntry(name)); repeat(205) { zip.write(mb) } } }
        }.toByteArray()
        assertTrue("expands to more than" in msg { Zip.open(cut(bomb)) })
        // Nothing in it, folders, and more entries than the plain end record can count.
        assertEquals(0, Zip.read(byteArrayOf(0x50, 0x4b, 0x03, 0x04)).size)
        assertEquals(setOf("folder/", "folder/a.txt"), Zip.names(cut(Zip.write(listOf("folder/" to ByteArray(0), "folder/a.txt" to byteArrayOf(1))))))
        val many = Zip.write((0..0xffff).map { "$it" to byteArrayOf(it.toByte()) })
        for (file in listOf(many, cut(many))) assertEquals(TOO_MANY, msg { Zip.open(file, maxEntries = 5000) })
        for (file in listOf(many, cut(many))) { val open = Zip.open(file); assertEquals(0x10000, open.names.size); assertContentEquals(byteArrayOf(-1), open.read("65535")); assertEquals(null, open.read("65536")) }
    }

    /** A compressed entry with nothing in it ends without giving a byte: that is not a damaged one. */
    @Test fun anEmptyCompressedEntryIsReadAsEmpty() {
        val file = Zip.write(listOf("empty.txt" to ByteArray(0), "a.txt" to "one".encodeToByteArray()))
        for (archive in listOf(file, file.copyOf(file.size - 22))) assertEquals(mapOf("empty.txt" to "", "a.txt" to "one"), Zip.read(archive).mapValues { it.value.decodeToString() })
    }
}

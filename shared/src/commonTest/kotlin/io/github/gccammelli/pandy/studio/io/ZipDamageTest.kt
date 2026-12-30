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

    /** An archive whose entry names are these bytes, holding their number each. [marked]: which are marked as UTF-8. */
    private fun named(vararg names: ByteArray, marked: (Int) -> Boolean = { false }): ByteArray {
        // Written under placeholders of the same length, which are then overwritten in both headers.
        val zip = zipStored(names.mapIndexed { n, name -> "$n".padEnd(name.size, '#') to "$n".encodeToByteArray() })
        var local = 0; var central = 0
        for (i in 0..zip.size - 30) if (zip[i] == 'P'.code.toByte() && zip[i + 1] == 'K'.code.toByte()) {
            val (n, header, flags) = when (zip[i + 2].toInt()) { 3 -> Triple(local++, 30, 6); 1 -> Triple(central++, 46, 8); else -> continue }
            names[n].copyInto(zip, i + header); zip[i + flags + 1] = if (marked(n)) 8 else 0
        }
        return zip
    }
    private fun bytes(vararg values: Int) = ByteArray(values.size) { values[it].toByte() }

    @Test fun namesFromOlderWindowsProgramsStayApartAndReadable() {
        val archive = Zip.open(named(bytes(0x81, 0x2E, 0x61), bytes(0x84, 0x2E, 0x61), "b.a".encodeToByteArray())) // u and a with two dots, in code page 437
        assertEquals(listOf("\u00FC.a", "\u00E4.a", "b.a"), archive.names.toList())
        assertEquals(listOf("0", "1", "2"), archive.names.map { archive.read(it)!!.decodeToString() })
        val all = Zip.open(named(*Array(128) { bytes(0x80 + it, 0xFF, 0x2E, 0x61) }))
        assertEquals(128, all.names.size); assertTrue(all.names.none { '\uFFFD' in it })
    }

    @Test fun utf8NamesAreReadAsSuchMarkedOrNot() {
        val name = "\u00FC\u4E2D.a"; val raw = name.encodeToByteArray()
        assertEquals(setOf(name), Zip.open(named(raw)).names); assertEquals(setOf(name), Zip.open(named(raw) { true }).names)
        // Each name for itself, marked or not: another one that isn't UTF-8 doesn't spoil it. A false mark changes nothing.
        for (marked in listOf(true, false)) assertEquals(listOf(name, "\u00FC"), Zip.open(named(raw, bytes(0x81)) { it == 0 && marked }).names.toList())
        assertEquals(listOf("\u00FC", "\u00E4"), Zip.open(named(bytes(0x81), bytes(0x84)) { true }).names.toList())
        // The same letter from both kinds of name: two files, so the second gets a number.
        val both = Zip.open(named("d/\u00FC.a".encodeToByteArray(), "d/".encodeToByteArray() + bytes(0x81, 0x2E, 0x61)) { it == 0 })
        assertEquals(listOf("d/\u00FC.a", "d/\u00FC (2).a"), both.names.toList())
        assertEquals("1", both.read("d/\u00FC (2).a")!!.decodeToString())
    }

    @Test fun theSameBytesTwiceAreStillRefused() {
        for (raw in listOf(bytes(0x81), "3D/3dmodel.model".encodeToByteArray())) assertTrue("appears twice" in msg(named(raw, raw)))
    }

    @Test fun tooManyEntriesAreRefusedBeforeTheyAreAllGoneThrough() {
        var steps = 0; val many = zipStored(List(1000) { "$it" to ByteArray(0) })
        assertEquals(TOO_MANY, assertFailsWith<IllegalArgumentException> { Zip.open(many, { steps++ }, 2) }.message); assertTrue(steps < 10, "$steps")
        assertEquals(3, Zip.open(file, maxEntries = 3).names.size)
        assertEquals(TOO_MANY, assertFailsWith<IllegalArgumentException> { Zip.open(zip64("a" to "1", "b" to "2"), maxEntries = 1) }.message)
    }

    @Test fun goingThroughTheDirectoryCanBeStopped() { assertFailsWith<IllegalStateException> { Zip.open(file, { error("closed") }) } }

    @Test fun aChineseWindowsArchiveKeepsItsFilesApart() {
        val archive = Zip.open(named(bytes(0xD7, 0xF3, 0x2E, 0x61), bytes(0xD3, 0xD2, 0x2E, 0x61), "b.a".encodeToByteArray())) // left and right, in GBK
        assertEquals(3, archive.names.size); assertEquals(listOf("0", "1", "2"), archive.names.map { archive.read(it)!!.decodeToString() })
    }

    @Test fun manyNamesThatReadTheSameAreNumberedQuicklyAndThatCanBeStopped() {
        val text = "\u00FC".repeat(100); val old = ByteArray(100) { 0x81.toByte() }
        // One of each kind reads as [text]; with an ending of its own each time, all collide only where they should.
        assertEquals(listOf(text, "$text (2)"), entryNames(listOf(text.encodeToByteArray(), old)))
        var steps = 0; val names = UniqueNames { steps++ }
        repeat(5_000) { names.next(text) }
        assertEquals("$text (5001)", names.next(text)); assertTrue(steps in 5_000..10_000, "$steps")
        assertFailsWith<IllegalStateException> { UniqueNames { error("closed") }.run { next(text); next(text) } }
        assertFailsWith<IllegalStateException> { entryNames(listOf(old)) { error("closed") } }
    }

    /** [zip] with [comment], [extra] bytes after it that no field mentions, and an end record that says [count] entries. */
    private fun ended(zip: ByteArray, comment: ByteArray = ByteArray(0), extra: ByteArray = ByteArray(0), count: Int? = null): ByteArray {
        val end = zip.size - 22; val b = zip.copyOf()
        b[end + 20] = comment.size.toByte(); b[end + 21] = (comment.size shr 8).toByte()
        if (count != null) for (at in listOf(8, 10)) { b[end + at] = count.toByte(); b[end + at + 1] = (count shr 8).toByte() }
        return b + comment + extra
    }

    @Test fun anEndRecordInsideTheCommentIsPassedOver() {
        val empty = zipStored(emptyList()) // nothing but an end record
        val other = zipStored(listOf("other.txt" to "x".encodeToByteArray()))
        for (comment in listOf("x".encodeToByteArray() + empty + "y".encodeToByteArray(), "x".encodeToByteArray() + empty, empty, other, "hello".encodeToByteArray()))
            assertEquals(listOf("a.txt", "b.txt", "c.txt"), Zip.open(ended(file, comment)).names.toList())
    }

    @Test fun anEndRecordThatSaysTooFewEntriesNeverHidesAny() {
        for (count in 0..2) {
            val names = try { Zip.open(ended(file, count = count)).names.toList() } catch (e: IllegalArgumentException) { continue } // the iPhone's reader refuses it
            assertEquals(listOf("a.txt", "b.txt", "c.txt"), names, "$count")
        }
    }

    /** An end record that says there is nothing in a directory of [size] bytes at [at]. */
    private fun nothing(size: Int, at: Int) = zipStored(emptyList()).also { b -> for (k in 0..3) { b[12 + k] = (size shr (8 * k)).toByte(); b[16 + k] = (at shr (8 * k)).toByte() } }

    @Test fun anEndRecordWithoutEntriesForADirectoryThatHasSomeIsPassedOver() {
        // In the comment, it says that the bytes right before it are an empty archive's directory.
        for (size in listOf(1, 7, 22, file.size)) for (before in listOf(0, 9))
            assertEquals(listOf("a.txt", "b.txt", "c.txt"), Zip.open(ended(file, ByteArray(before) { 'x'.code.toByte() } + nothing(size, file.size + before - size))).names.toList(), "$size $before")
        assertTrue(Zip.open(zipStored(emptyList())).names.isEmpty()) // a really empty one still opens
    }

    @Test fun whateverStopsAReaderGetsOutAsItIs() {
        class Closed(message: String) : Exception(message)
        val packed = Zip.write(listOf("a.txt" to ByteArray(100_000) { (it * 7).toByte() }, "b.txt" to ByteArray(0)))
        for (archive in listOf(packed, file, packed + ByteArray(200_000), ended(packed, count = 1))) {
            var all = 0
            val opened = try { Zip.open(archive, { all++ }) } catch (e: IllegalArgumentException) { null } // the iPhone's reader refuses the last one
            assertTrue(all > 0)
            for (why in listOf(IndexOutOfBoundsException("x"), IllegalArgumentException("x"), IllegalStateException("x"), Closed("x"))) {
                for (at in 1..all) { var n = 0; assertTrue(assertFailsWith<Exception> { Zip.open(archive, { if (++n == at) throw why }) } === why, "$why at $at of $all"); assertEquals(at, n) }
                if (opened != null) assertTrue(assertFailsWith<Exception> { opened.read("a.txt") { throw why } } === why, "$why")
            }
        }
    }

    @Test fun lookingForTheEndOfAnArchiveFarFromTheEndOfTheFileCanBeStopped() {
        fun steps(bytes: ByteArray): Int { var n = 0; assertEquals(listOf("a.txt", "b.txt", "c.txt"), Zip.open(bytes, { n++ }).names.toList()); return n }
        val long = file + ByteArray(1_000_000) { -1 }; val all = steps(long)
        assertTrue(all > steps(file), "$all") // the search, or on Android going through the file instead, has steps of its own
        for (at in 1..all) { var n = 0; assertFailsWith<IllegalStateException> { Zip.open(long, { if (++n == at) error("closed") }) }; assertEquals(at, n) }
        assertFailsWith<IllegalArgumentException> { Zip.open("PK\u0003\u0004".encodeToByteArray() + ByteArray(1_000_000) { -1 }) } // not an archive at all
    }

    @Test fun aNumberThatIsTakenIsPassedOver() = UniqueNames {}.run {
        assertEquals(listOf("a (2).b", "a.b", "a (3).b", "a (2) (2).b"), listOf("a (2).b", "a.b", "a.b", "a (2).b").map(::next))
    }

    @Test fun aNameThatDiffersBetweenTheHeadersIsRefused() = assertTrue("X.txt is damaged" in msg(changed(listOf(places("a.txt").last()), 'X')))
}

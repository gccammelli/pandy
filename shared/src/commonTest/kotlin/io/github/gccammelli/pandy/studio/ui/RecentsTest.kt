package io.github.gccammelli.pandy.studio.ui

import io.github.gccammelli.pandy.studio.Platform
import kotlinx.coroutines.runBlocking
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.test.fail

class RecentsTest {
    private class Keeping(val files: MutableMap<String, ByteArray> = mutableMapOf(), var full: Boolean = false) : Platform by StudioTestHost() {
        override fun saveFile(id: String, bytes: ByteArray): Boolean { if (full) return false; files[id] = bytes; return true }
        override fun readFile(id: String) = files[id]
        override fun deleteFile(id: String) { files.remove(id) }
    }

    @Test fun keepsTheLastFiveNewestFirstAndOneCopyPerName() = runBlocking<Unit> {
        val phone = Keeping(); var clock = 1000L
        val recents = Recents(phone) { clock }
        for (n in 1..6) { clock += 10; recents.remember("part$n.stl", byteArrayOf(n.toByte())) }
        assertEquals(listOf("part6.stl", "part5.stl", "part4.stl", "part3.stl", "part2.stl"), recents.files.map { it.name })
        assertEquals(5 + 1, phone.files.size) // five copies and the list itself: the sixth-oldest copy is gone
        clock += 10; recents.remember("part3.stl", byteArrayOf(9, 9)) // opened again: moves to the top, the old copy goes
        assertEquals(listOf("part3.stl", "part6.stl", "part5.stl", "part4.stl", "part2.stl"), recents.files.map { it.name })
        assertEquals(2L, recents.files.first().size); assertEquals(6, phone.files.size)
        assertContentEquals(byteArrayOf(9, 9), recents.read(recents.files.first()))
        // The list is read back when Studio starts again.
        assertEquals(recents.files, Recents(phone) { clock }.files)
    }

    @Test fun namesBecomeSafeFileNamesAndOddOnesStillWork() = runBlocking<Unit> {
        val phone = Keeping()
        val recents = Recents(phone) { 5 }
        recents.remember("../my stand-2 (v2).3mf", byteArrayOf(1))
        val file = recents.files.single()
        assertEquals("../my stand-2 (v2).3mf", file.name) // shown as it was
        assertTrue(file.id.all { it.isLetterOrDigit() || it in "_-" }, file.id) // no folders, dots or spaces
        // Two names that clean up to the same text, opened in the same instant, keep their own copies.
        recents.remember("part (1).stl", byteArrayOf(2)); recents.remember("part_(1).stl", byteArrayOf(3))
        assertContentEquals(byteArrayOf(2), recents.read(recents.files.first { it.name == "part (1).stl" }))
        assertContentEquals(byteArrayOf(3), recents.read(recents.files.first { it.name == "part_(1).stl" }))
        assertContentEquals(byteArrayOf(1), recents.read(file))
    }

    @Test fun whatCannotBeKeptIsLeftOut() = runBlocking<Unit> {
        val phone = Keeping()
        val recents = Recents(phone) { 5 }
        recents.remember("empty.stl", ByteArray(0))
        recents.remember("huge.3mf", ByteArray(Recents.MAX_BYTES + 1))
        phone.full = true
        recents.remember("nospace.stl", byteArrayOf(1))
        assertTrue(recents.files.isEmpty())
        // The copy fits but the list can't be written: the older copies are kept, as the list on the phone still names them.
        val tight = object : Platform by StudioTestHost() {
            val files = mutableMapOf<String, ByteArray>(); var indexFails = false
            override fun saveFile(id: String, bytes: ByteArray): Boolean { if (indexFails && id == "index.json") return false; files[id] = bytes; return true }
            override fun readFile(id: String) = files[id]
            override fun deleteFile(id: String) { files.remove(id) }
        }
        var clock = 0L
        val r = Recents(tight) { clock }
        r.remember("a.stl", byteArrayOf(1)); val first = r.files.single()
        tight.indexFails = true; clock = 1; r.remember("a.stl", byteArrayOf(2))
        assertContentEquals(byteArrayOf(1), tight.readFile(first.id))
        // And it is the list as it was that counts: the copy it can't name is thrown away.
        assertEquals(listOf(first), r.files); assertEquals(setOf(first.id, "index.json"), tight.files.keys)
        // A phone that keeps nothing (the default) has no list and nothing breaks.
        val plain = StudioTestHost()
        val none = Recents(plain) { 5 }
        none.remember("a.stl", byteArrayOf(1)); assertTrue(none.files.isEmpty())
        assertNull(plain.readFile("x")); plain.deleteFile("x"); assertTrue(!plain.saveFile("x", byteArrayOf(1)))
        // A list that can't be read is an empty one.
        assertTrue(Recents(Keeping(mutableMapOf("index.json" to "not json".encodeToByteArray()))) { 5 }.files.isEmpty())
    }

    @Test fun aCopyThatIsGoneLeavesTheList() = runBlocking<Unit> {
        val phone = Keeping(); var clock = 0L
        val recents = Recents(phone) { clock }
        recents.remember("a.stl", byteArrayOf(1)); clock = 1; recents.remember("b.stl", byteArrayOf(2))
        phone.files.remove(recents.files.first { it.name == "a.stl" }.id)
        assertNull(recents.read(recents.files.first { it.name == "a.stl" }))
        assertEquals(listOf("b.stl"), recents.files.map { it.name })
    }

    @Test fun aCopyThatCannotBeReadNowStaysInTheList() = runBlocking<Unit> {
        val phone = Keeping(); var fails = false
        val host = object : Platform by phone {
            override fun readFile(id: String) = if (fails) throw OutOfMemoryError("too big") else phone.readFile(id)
            override fun deleteFile(id: String) = fail("$id was deleted")
        }
        val recents = Recents(host) { 5 }
        recents.remember("big.3mf", byteArrayOf(1)); fails = true
        assertFailsWith<OutOfMemoryError> { recents.read(recents.files.single()) }
        assertEquals(listOf("big.3mf"), recents.files.map { it.name })
        fails = false
        assertContentEquals(byteArrayOf(1), recents.read(recents.files.single()))
    }

    @Test fun aListThatCannotBeReadNowIsNotWrittenOver() = runBlocking<Unit> {
        val phone = Keeping(); Recents(phone) { 5 }.remember("old.stl", byteArrayOf(1))
        val before = phone.files.mapValues { it.value.toList() }; var fails = true
        val host = object : Platform by phone { override fun readFile(id: String) = if (fails) throw IllegalStateException("EIO") else phone.readFile(id) }
        val recents = Recents(host) { 6 }
        assertTrue(recents.files.isEmpty())
        recents.remember("new.stl", byteArrayOf(2)) // still unreadable: the list is as it was, and no copy is left behind
        assertEquals(before, phone.files.mapValues { it.value.toList() }); assertTrue(recents.files.isEmpty())
        // Once it can be read again, what was in it is back and the next file joins it.
        fails = false
        recents.remember("new.stl", byteArrayOf(2))
        assertEquals(listOf("new.stl", "old.stl"), recents.files.map { it.name }); assertEquals(3, phone.files.size)
        assertEquals(recents.files, Recents(phone) { 7 }.files)
    }

    @Test fun agesAndSizesReadPlainly() {
        val day = 86_400_000L
        assertEquals("Today", openedAgo(10 * day, 10 * day + 5)); assertEquals("Today", openedAgo(10 * day, 11 * day - 1))
        assertEquals("Yesterday", openedAgo(10 * day, 11 * day)); assertEquals("3 days ago", openedAgo(10 * day, 13 * day + 7))
        assertEquals("Today", openedAgo(10 * day, 9 * day)) // a clock set back
        assertEquals("1 KB", fileSize(12)); assertEquals("84 KB", fileSize(84_200)); assertEquals("1.2 MB", fileSize(1_240_000)); assertEquals("20.0 MB", fileSize(20_000_000))
    }
}

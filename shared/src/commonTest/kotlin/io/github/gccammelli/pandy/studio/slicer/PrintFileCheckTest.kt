// SPDX-License-Identifier: MIT
// Copyright (c) Giancarlo Cammelli
package io.github.gccammelli.pandy.studio.slicer

import io.github.gccammelli.pandy.*
import io.github.gccammelli.pandy.studio.io.Zip
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.runBlocking
import kotlin.random.Random
import kotlin.test.*

/** Print files that Pandy didn't just slice, from the printer's storage or Home Assistant. */
class PrintFileCheckTest {
    private val fine = Plates.HEADER + "; CHANGE_LAYER\nG1 X20 Y20 Z0.2\nG1 X30 Y20 E1\nG1 X30.5 Y20 ; Ä\n"
    private val crash = Plates.slice(listOf(Plates.box("a", 20.0, 20.0, 10.0, 10.0, 20.0), Plates.box("b", 70.0, 20.0, 10.0, 10.0, 10.0)))
    private fun file(vararg plates: Pair<Int, String>, padding: Int = 0) = Zip.write(plates.map { (n, g) -> "Metadata/plate_$n.gcode" to g.encodeToByteArray() } + ("Metadata/other.bin" to Random(1).nextBytes(padding)))
    private val home = object : HaBackend by FakeHomeAssistant() {
        var data = byteArrayOf(); var asked = 0
        override suspend fun bytes(path: String): ByteArray { asked++; return data }
        // Not the demo's: the interface's own.
        override suspend fun plateGcode(f: CachedFile, plate: Int) = if (f.size !in 1..MAX_WHOLE_FILE) null else bytes(f.url).let { b -> plateGcode(b.size.toLong(), plate) { o, l -> b.copyOfRange(o.toInt(), o.toInt() + l) } }
    }
    private fun check(data: ByteArray, plate: Int = 1, size: Long = data.size.toLong()) = runBlocking { home.data = data; home.checkPrintFile(CachedFile("a.3mf", "S/prints/cache/a.3mf", size, "", null), plate) }

    @Test fun theChosenPlateIsChecked() {
        val both = file(1 to fine, 2 to crash)
        assertEquals(PrintFileCheck.Fine, check(both, 1))
        val found = check(both, 2) as PrintFileCheck.Problems
        // In plain words: without the line of the file, as a sentence of its own.
        assertTrue(found.reasons.first().startsWith("The toolhead, 68 mm round the nozzle"), "$found")
        assertTrue(found.reasons.size <= 3)
    }

    @Test fun aStartCodeOfOnesOwnIsNoProblemInAFileFromElsewhere() {
        val own = "G28\nG1 Z5 F5000\n; CHANGE_LAYER\nG1 X20 Y20 Z0.2\nG1 X30 Y20 E1\n"
        assertTrue(Safety.problems(own).single().contains("start sequence"))
        assertEquals(PrintFileCheck.Fine, check(file(1 to own)))
        assertTrue((check(file(1 to own + "M104 S400\n")) as PrintFileCheck.Problems).reasons.single().contains("M104 S400"))
    }

    @Test fun whatCantBeReadIsUnknown() {
        assertEquals(PrintFileCheck.Unknown, check(file(1 to fine), 3)); assertEquals(PrintFileCheck.Unknown, check(byteArrayOf(1, 2, 3))); assertEquals(PrintFileCheck.Unknown, check(file(1 to "")))
        // Too large to fetch whole: not even asked for.
        home.asked = 0; assertEquals(PrintFileCheck.Unknown, check(file(1 to fine), size = 20_000_000)); assertEquals(0, home.asked)
        val broken = object : HaBackend by FakeHomeAssistant() { override suspend fun plateGcode(f: CachedFile, plate: Int): ByteArray = throw ApiException("gone") }
        assertEquals(PrintFileCheck.Unknown, runBlocking { broken.checkPrintFile(CachedFile("a", "a", 1, "", null), 1) })
    }

    private class Storage(val file: ByteArray, val gate: CompletableDeferred<Unit>? = null) : PrinterStorage {
        val reads = ArrayList<Pair<Long, Int>>(); val started = CompletableDeferred<Unit>()
        override suspend fun list(dir: String) = if (dir == "/cache") listOf(FileEntry("a.3mf", file.size.toLong(), "2026-10-01T08:00", false)) else emptyList()
        override suspend fun read(path: String, offset: Long, length: Int): ByteArray {
            reads += offset to length
            if (length == READ_PART) { started.complete(Unit); gate?.await() }
            return file.copyOfRange(offset.toInt(), minOf(file.size, offset.toInt() + length))
        }
        override suspend fun write(path: String, data: ByteArray, progress: (Float) -> Unit) = error("nothing is written")
    }
    private fun direct(s: Storage) = DirectPrinter(LanConfig("192.0.2.1", "SERIAL", "code", "X1C"), storageFactory = { s })
    private val cached = CachedFile("a.3mf", "SERIAL/prints/cache/a.3mf", 1, "", null)

    @Test fun thePrintersOwnFileIsReadInParts() = runBlocking {
        // Digits at random pack badly, so that the plate takes more than one part.
        val r = Random(2); val big = fine + buildString { repeat(1_000_000) { append("; ").append(r.nextLong()).append('\n') } }
        val s = Storage(file(1 to big, padding = 3_000_000)); val printer = direct(s)
        try {
            assertEquals(PrintFileCheck.Fine, printer.checkPrintFile(cached, 1))
            assertTrue(s.reads.size > 4 && s.reads.all { it.second <= READ_PART }, "${s.reads}")
            // The file's other content isn't read.
            assertTrue(s.reads.sumOf { it.second } < s.file.size - 2_000_000)
            assertEquals(PrintFileCheck.Unknown, printer.checkPrintFile(cached.copy(path = "SERIAL/prints/cache/gone.3mf"), 1))
        } finally { printer.stop() }
    }

    @Test fun aCheckNobodyWaitsForStopsBetweenTheParts() = runBlocking {
        val r = Random(3); val big = fine + buildString { repeat(1_000_000) { append("; ").append(r.nextLong()).append('\n') } }
        val gate = CompletableDeferred<Unit>(); val s = Storage(file(1 to big), gate); val printer = direct(s)
        try {
            val job = async(Dispatchers.Default) { printer.checkPrintFile(cached, 1) }
            s.started.await(); val before = s.reads.size
            job.cancelAndJoin(); assertEquals(before, s.reads.size)
        } finally { printer.stop() }
    }

    @Test fun bytesReadAsTheTextTheyAre() {
        val text = fine + "; naïve Ä\nG1 X1\n"; val g = GcodeText(text.encodeToByteArray())
        assertEquals(text, g.toString()); assertEquals(text.lines(), g.lineSequence().toList())
        for (plate in listOf(fine, crash)) assertEquals(Safety.problems(plate), Safety.problems(GcodeText(plate.encodeToByteArray())))
        assertFailsWith<IllegalStateException> { Safety.problems(GcodeText(crash.encodeToByteArray()) { error("stop") }) }
    }
}

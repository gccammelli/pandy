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

    @Test fun homeAssistantHandsOutTheWholeFileAlsoWhereThePrinterDoesNotAnswer() = runBlocking {
        class Plain(val file: ByteArray?) : HaBackend {
            override val base = "https://ha.example"
            override suspend fun get(path: String) = error("unused")
            override suspend fun post(path: String, body: String) = error("unused")
            override suspend fun ws(commands: List<kotlinx.serialization.json.JsonObject>) = error("unused")
            override suspend fun stream(subscribe: kotlinx.serialization.json.JsonObject, onEvent: (kotlinx.serialization.json.JsonObject) -> Unit) = error("unused")
            override suspend fun bytes(path: String) = file ?: throw ApiException("no answer")
        }
        val f = file(1 to fine); val both = PreferPrimaryBackend(Plain(null), Plain(f))
        assertEquals(fine, both.plateGcode(cached.copy(size = f.size.toLong()), 1)?.decodeToString()); assertFalse(both.usingPrimary)
        for (size in listOf(0L, MAX_WHOLE_FILE + 1)) assertNull(both.plateGcode(cached.copy(size = size), 1))
    }

    /** Home Assistant puts its file on the printer only if there is none of that name and size: that one is then printed. */
    @Test fun theFileThatIsOnThePrinterIsCheckedInsteadOfHomeAssistants() = runBlocking {
        val good = file(1 to fine, padding = 500); val bad = file(1 to crash)
        // The printer's files: name to content.
        class Files(val files: Map<String, ByteArray>, val fail: Boolean, val folder: String) : PrinterStorage {
            override suspend fun list(dir: String) = if (fail) throw ApiException("no answer") else if (dir == folder) files.map { (n, d) -> FileEntry(n, d.size.toLong(), "", n == "folder.3mf") } else emptyList()
            override suspend fun read(path: String, offset: Long, length: Int) = files.getValue(path.substringAfterLast('/')).copyOfRange(offset.toInt(), offset.toInt() + length)
            override suspend fun write(path: String, data: ByteArray, progress: (Float) -> Unit) = error("nothing is written")
        }
        suspend fun check(inHome: ByteArray, onPrinter: Map<String, ByteArray>, size: Int, fail: Boolean = false, name: String = "cache/$size-a.3mf"): PrintFileCheck {
            home.data = inHome; home.asked = 0
            val printer = DirectPrinter(LanConfig("192.0.2.1", "SERIAL", "code", "X1C"), storageFactory = { Files(onPrinter, fail, if ("/" in name) "/cache" else "/") })
            try { return checkWhatPrints(home, printer, CachedFile(name.substringAfterLast('/'), "SERIAL/prints/$name", size.toLong(), "", null), 1) } finally { printer.stop() }
        }
        val n = bad.size
        // Under the same name, or the name the printer gave it.
        for (name in listOf("$n-a.3mf", "a.3mf")) { assertIs<PrintFileCheck.Problems>(check(good, mapOf(name to bad), n)); assertEquals(0, home.asked) }
        // Of another size or name, or none: Home Assistant's is put there, and is the one to check.
        assertEquals(PrintFileCheck.Fine, check(good, mapOf("a.3mf" to bad), good.size)); assertEquals(1, home.asked)
        assertEquals(PrintFileCheck.Fine, check(good, mapOf("b.3mf" to bad), n)); assertEquals(PrintFileCheck.Fine, check(good, emptyMap(), n))
        assertIs<PrintFileCheck.Problems>(check(bad, mapOf("a.3mf" to good), n))
        // In the printer's top folder; and a folder is no file.
        assertIs<PrintFileCheck.Problems>(check(good, mapOf("a.3mf" to bad), n, name = "a.3mf"))
        assertEquals(PrintFileCheck.Fine, check(good, mapOf("folder.3mf" to bad), n, name = "folder.3mf"))
        // No answer from the printer: only Home Assistant's can be read.
        assertEquals(PrintFileCheck.Fine, check(good, mapOf("a.3mf" to bad), n, fail = true))
        // The printer's can't be read: Home Assistant's says nothing about it.
        val broken = ByteArray(n) { 1 }; assertEquals(PrintFileCheck.Unknown, check(good, mapOf("a.3mf" to broken), n))
        assertEquals(PrintFileCheck.Fine, checkWhatPrints(home.also { it.data = good }, null, cached.copy(size = 10), 1))
    }

    @Test fun aFileThatThePrinterCutsShortIsUnknown() = runBlocking {
        val r = Random(4); val big = fine + buildString { repeat(1_000_000) { append("; ").append(r.nextLong()).append('\n') } }
        val whole = Storage(file(1 to big))
        val printer = DirectPrinter(LanConfig("192.0.2.1", "SERIAL", "code", "X1C"), storageFactory = { object : PrinterStorage by whole {
            override suspend fun read(path: String, offset: Long, length: Int) = whole.read(path, offset, length).let { if (length == READ_PART) it.copyOf(length - 1) else it }
        } })
        try { assertEquals(PrintFileCheck.Unknown, printer.checkPrintFile(cached, 1)) } finally { printer.stop() }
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

    @Test fun aCommandOutsideAsciiIsRefusedHoweverItIsRead() {
        val text = Plates.HEADER + "; CHANGE_LAYER\nG1 X20 Y20 Z0.2\nG1 X30 Y20 E1\n"
        for (odd in listOf("G1\u00a0X40", "\u0085G1 X40", "\u2003G1 X40", "G\u0661 X40", "M\u00b2", "\uff271 X40", "\u00c4 X40",
                "M400\u00a0G1 X40", "M400 \u00a0G1 X40", "M73 P1\u2003G1", "\u0000G1 X40", "\u0008G1 X40", "G1\u001b X40", "G1 X40\u007f", "M400 \u000bG1 X40", "\u0001M117 a"))
            for (g in listOf<CharSequence>(text + odd + "\n", GcodeText((text + odd + "\n").encodeToByteArray())))
                assertTrue(Safety.problems(g).any { "is not written as slicers write it" in it }, "$odd ${g::class.simpleName}: ${Safety.problems(g)}")
        // Bytes that are no UTF-8 at all.
        for (raw in listOf(0xA0, 0x85, 0xFF)) {
            val bytes = (text + "M400").encodeToByteArray() + raw.toByte() + "G1 Z0.2\n".encodeToByteArray()
            assertTrue(Safety.problems(GcodeText(bytes)).any { "is not written as slicers write it" in it }, "$raw")
        }
        // Before the print has begun, too, in a file from elsewhere or sliced here.
        for (odd in listOf("T0 \u00c4", "G1 X5\u00a0Y5", "M400\u001b", "\u0000G28", "M104 S\u0663\u0660\u0660"))
            for (g in listOf<CharSequence>(Plates.HEADER + odd + "\n; CHANGE_LAYER\n", GcodeText((Plates.HEADER + odd + "\n; CHANGE_LAYER\n").encodeToByteArray()))) for (own in listOf(true, false))
                assertTrue(Safety.problems(g, own).any { "is not written as slicers write it" in it }, "$odd ${g::class.simpleName}")
        for (g in listOf("M117 Gr\u00f6\u00dfe", "; \u00c4", "G1Z5")) assertEquals(emptyList(), Safety.problems(Plates.HEADER + g + "\n; CHANGE_LAYER\n"), g)
        // In a comment or a message for the display it means nothing.
        for (fine in listOf("; \u00c4\u2003\u0661", "M117 Gr\u00f6\u00dfe", "G1 X40 ; \u00c4"))
            for (g in listOf<CharSequence>(text + fine + "\n", GcodeText((text + fine + "\n").encodeToByteArray()))) assertEquals(emptyList(), Safety.problems(g), fine)
    }

    @Test fun materialInALineWithoutSpacesIsRefusedInAPrintedFileToo() {
        fun plate(g: String) = Plates.HEADER + "G90\nM83\nG1 X20 Y20 Z20\n$g\nG1 X20 Y20 Z20\n; CHANGE_LAYER\nG1 X100 Y110 Z0.2\nG1 X120 E1\n"
        for (odd in listOf("G1 X110Y110Z10E100", "G1X110Y110Z10E100", "G1 X110 Y110E100", "G2 X110Y110I5J5E100", "g1x110y110z10e.5", "G1 X110Y110E-1", "G1 X110Y110E+1", "N5G1 X110 Y110 Z10 E100", "G28M104S400", "G91X0", "G1 X110Y110Z10SE100", "G1 X110 Y110 Z10 QE100"))
            for (g in listOf<CharSequence>(plate(odd), GcodeText(plate(odd).encodeToByteArray()))) for (own in listOf(true, false))
                assertTrue(Safety.problems(g, own).any { "is not written as slicers write it" in it }, "$odd ${g::class.simpleName} $own")
        for (own in listOf(true, false)) assertEquals(emptyList(), Safety.problems(plate("G1 X10Y10"), own))
    }

    @Test fun aCrAloneEndsALineToo() {
        val lines = crash.split('\n')
        for (end in listOf("\r\n", "\r")) for (g in listOf<CharSequence>(lines.joinToString(end), GcodeText(lines.joinToString(end).encodeToByteArray()))) {
            assertEquals(Safety.problems(crash), Safety.problems(g))
        }
        // In the settings as well: one mustn't hide behind another.
        for (end in listOf("\n", "\r\n", "\r")) for (block in listOf("; CONFIG_BLOCK_START\n" to "; CONFIG_BLOCK_END\n", "" to ""))
            assertEquals(mapOf("a" to "b", "extruder_clearance_max_radius" to "200", "c" to "d"), SequenceGcode.config("${block.first}; a = b$end; extruder_clearance_max_radius = 200${end}G1 X5$end; c = d$end${block.second}"))
        val text = Plates.HEADER + "; CHANGE_LAYER\nG1 X20 Y20 Z10\nG1 X30 Y20 E1\n; hello\rG1 Z0.2\rG1 X20\n"
        assertTrue(Safety.problems(text).any { it.startsWith("Line ") && "the nozzle, at Z 0.2 mm" in it }, "${Safety.problems(text)}")
    }

    @Test fun aTemperatureThatCantBeReadIsRefused() {
        val text = Plates.HEADER + "; CHANGE_LAYER\n"
        for (odd in listOf("M104 S4\u0660" + "0", "M104 S4e2", "M190 S1,5", "m109 s 400", "M140 S0x60", "M104 S -5", "M104 S4_00", "M104 S.4e3", "M104 T0S400", "M104S400", "M104 S200 S4x", "M104 S200 400", "M109.1S200", "M0104 S 400", "N5 M104S400", "N5M104 T0S400", "M620.1 E F300T400"))
            assertTrue(Safety.problems(text + odd + "\n").any { "to a temperature Pandy can't read" in it }, odd)
        for (fine in listOf("M104 S220", "M104 S", "M109 S T1", "M104 S*71", "M104 S220.", "M109 S25 H220 A", "M104 S200 S210", "M104 S50 N0 I1 C L2 G W", "M1040 S999", "M109.1 S200", "M620.1 E F523 T240", "M620.10 A1 F523 L101.089 H0.4 T350", "M620.11 S1 I0 E-18 T900", "M106 S400", "N5 M106 S400", "M109 S200 R210", "M620 S400", "M109 S+220.5 T1", "M104 S220*71", "M190 D35", "M104 O-80 A", "M104 S220 ; S400", "M1002 Sx"))
            assertEquals(emptyList(), Safety.problems(text + fine + "\n"), fine)
        for (g in listOf("M104 S200 S400", "M104 S400 S200", "M104 T1 s400", "M0104 S400", "N5 M104 S400", "n5m0104 s400")) assertTrue(Safety.problems(text + g + "\n").any { "S400.0, beyond the printer's limit" in it }, g)
        for ((g, found) in listOf("M109 R400" to "M109 R400.0", "M109 S200 R400" to "M109 R400.0", "M620.1 E F300 T400" to "M620.1 T400.0", "M620.10 A1 T360" to "M620.10 T360.0", "M620.01 T400" to "M620.1 T400.0", "M620.010 T400" to "M620.10 T400.0", "M191 R80" to "M191 R80.0", "M109.1 S400" to "M109.1 S400.0"))
            assertTrue(Safety.problems(text + g + "\n").single().contains("sets $found, beyond the printer's limit"), g)
        assertTrue(Safety.problems(text + "M104 S400.\n").single().contains("beyond the printer's limit"))
    }

    @Test fun aLookThatBlocksIsGivenUpInTime() = runBlocking<Unit> {
        val told = CompletableDeferred<Unit>()
        val began = kotlin.time.TimeSource.Monotonic.markNow()
        assertNull(within<Int>(200) { try { val end = kotlin.time.TimeSource.Monotonic.markNow(); while (end.elapsedNow().inWholeMilliseconds < 3_000) { /* like a connection that blocks */ }; kotlinx.coroutines.delay(1); 1 } finally { told.complete(Unit) } })
        assertTrue(began.elapsedNow().inWholeMilliseconds < 2_000, "${began.elapsedNow()}")
        assertEquals(2, within(5_000) { 2 }); assertNull(within<Int>(5_000) { throw ApiException("no") }); told.await()
        // Nobody waits any more: what runs is told so.
        val stopped = CompletableDeferred<Boolean>(); val started = CompletableDeferred<Unit>()
        val job = async(Dispatchers.Default) { within<Int>(60_000) { try { started.complete(Unit); kotlinx.coroutines.awaitCancellation() } finally { stopped.complete(true) } } }
        started.await(); job.cancelAndJoin(); assertTrue(stopped.await())
    }

    @Test fun bytesReadAsTheTextTheyAre() {
        val text = fine + "; naïve Ä\nG1 X1\n"; val g = GcodeText(text.encodeToByteArray())
        assertEquals(text, g.toString()); assertEquals(text.lines(), g.lineSequence().toList())
        for (plate in listOf(fine, crash)) assertEquals(Safety.problems(plate), Safety.problems(GcodeText(plate.encodeToByteArray())))
        assertFailsWith<IllegalStateException> { Safety.problems(GcodeText(crash.encodeToByteArray()) { error("stop") }) }
    }
}

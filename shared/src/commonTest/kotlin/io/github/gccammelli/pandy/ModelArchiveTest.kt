package io.github.gccammelli.pandy

import io.github.gccammelli.pandy.studio.io.Zip
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertIs
import kotlin.test.assertTrue

class ModelArchiveTest {
    private val stl = ("solid x\n" + listOf("0 0 0", "10 0 0", "0 10 0").joinToString("\n", "facet normal 0 0 1\nouter loop\n", "\nendloop\nendfacet\n") { "vertex $it" } + "endsolid x\n").encodeToByteArray()
    private val threeMf = stlTo3mf(stl)
    private fun zip(vararg files: Pair<String, ByteArray>) = zipStored(files.toList())
    private fun one(name: String, bytes: ByteArray) = assertIs<PrintableDownload.Model>(openPrintable(name, bytes))
    private fun many(bytes: ByteArray) = assertIs<PrintableDownload.Several>(openPrintable("pack.zip", bytes)).models
    private fun why(bytes: ByteArray, name: String = "pack.zip") = assertFailsWith<ApiException> { openPrintable(name, bytes) }.message.orEmpty()
    /** Overwrites [size] bytes at [at] after each [signature] ("PK" and two more) with [value], lowest first. */
    private fun patched(bytes: ByteArray, signature: Int, at: Int, size: Int, value: Long) = bytes.copyOf().also { b ->
        for (i in 0..b.size - 46) if (b[i] == 'P'.code.toByte() && b[i + 1] == 'K'.code.toByte() && b[i + 2].toInt() == signature)
            for (n in 0 until size) b[i + at + n] = (value shr (8 * n)).toByte()
    }

    @Test fun theContentDecidesNotTheName() {
        assertEquals("a.stl", one("a.stl", stl).name)
        assertEquals("a.stl", one("a.bin", stl).name)
        assertEquals("a.stl", one("a.zip", stl).name) // an STL named as a ZIP
        assertEquals("a.3mf", one("a.3mf", threeMf).name)
        assertEquals("a.3mf", one("a.zip", threeMf).name) // a 3MF is a ZIP too
        assertEquals("a.3mf", one("a.stl", threeMf).name)
        assertEquals("a.stl", one("a", stl).name)
        assertContentEquals(threeMf, one("a.bin", threeMf).bytes)
    }

    @Test fun aZipWithOneModelIsThatModel() {
        val only = one("pack.zip", zip("docs/" to ByteArray(0), "docs/read me.txt" to stl, "docs/Part.STL" to stl))
        assertEquals("Part.STL", only.name); assertContentEquals(stl, only.bytes)
        assertContentEquals(threeMf, one("pack.zip", Zip.write(listOf("project.3mf" to threeMf))).bytes)
    }

    @Test fun aZipWithSeveralListsThemByFolderAndNameWithoutHiddenFiles() {
        val pack = zip("b/lid.stl" to stl, "b/Box.3mf" to threeMf, "top.stl" to stl, "__MACOSX/b/._lid.stl" to stl, "b/._lid.stl" to stl, ".hidden/x.stl" to stl,
            "folder.stl/" to ByteArray(0), "b/more.zip" to zip("deep.stl" to stl), "../../up.stl" to stl, "win\\dows.stl" to stl, "c/na‮me\n.stl" to stl)
        val models = many(pack)
        assertEquals(listOf(" top.stl", " up.stl", "b Box.3mf", "b lid.stl", "c name.stl", "win dows.stl"), models.map { "${it.folder} ${it.name}" })
        assertEquals(stl.size.toLong(), models.first().size)
        val lid = models.single { it.name == "lid.stl" }.unpack()
        assertEquals("lid.stl", lid.name); assertContentEquals(stl, lid.bytes)
    }

    @Test fun unpackingAnStlCanBeStoppedAllAlong() {
        val big = ByteArray(84 + 50 * 60_000).also { for (k in 0..3) it[80 + k] = (60_000 shr (8 * k)).toByte() } // 3 MB
        for (pack in listOf(Zip.write(listOf("a.stl" to big, "b.stl" to stl)), Zip.write(listOf("a.stl" to big, "b.stl" to stl), deflate = false))) {
            val a = many(pack).first(); var all = 0
            assertContentEquals(big, a.unpack { all++ }.bytes); assertTrue(all >= 4, "$all")
            for (at in 1..all) {
                var n = 0
                assertFailsWith<kotlin.coroutines.cancellation.CancellationException> { a.unpack { if (++n == at) throw kotlin.coroutines.cancellation.CancellationException("closed") } }
                assertEquals(at, n)
            }
        }
    }

    @Test fun openingAModelFromTheListCanBeStopped() {
        val pack = zip("a.3mf" to threeMf, "b.stl" to stl); val a = many(pack).single { it.name == "a.3mf" }
        assertFailsWith<kotlin.coroutines.cancellation.CancellationException> { a.unpack { throw kotlin.coroutines.cancellation.CancellationException("closed") } }
        val crowded = zipStored(List(MAX_ARCHIVE_ENTRIES + 1) { "$it" to ByteArray(0) })
        assertTrue("too many files" in why(zip("a.3mf" to crowded)))
    }

    /** [files] of which those in [special] have [flags] and packing [method] in both headers. */
    private fun special(special: Set<String>, flags: Int, method: Int, vararg files: Pair<String, ByteArray>) = zipStored(files.toList()).also { b ->
        for (i in 0..b.size - 30) if (b[i] == 'P'.code.toByte() && b[i + 1] == 'K'.code.toByte() && b[i + 2].toInt() in setOf(1, 3)) {
            val (at, name) = if (b[i + 2].toInt() == 1) i + 8 to i + 46 else i + 6 to i + 30
            if (special.none { n -> name + n.length <= b.size && b.decodeToString(name, name + n.length) == n }) continue
            b[at] = flags.toByte(); b[at + 2] = method.toByte()
        }
    }

    /** [files] under names of these bytes instead, as an old Japanese or Chinese Windows writes them. */
    private fun foreign(vararg files: Pair<List<Int>, ByteArray>) = zipStored(files.mapIndexed { n, (name, data) -> "$n".padEnd(name.size + 4, '#') to data }).also { b ->
        val seen = mutableMapOf(1 to 0, 3 to 0)
        for (i in 0..b.size - 30) if (b[i] == 'P'.code.toByte() && b[i + 1] == 'K'.code.toByte()) {
            val kind = b[i + 2].toInt(); val n = seen[kind] ?: continue; seen[kind] = n + 1
            (files[n].first.map { it.toByte() }.toByteArray() + ".stl".encodeToByteArray()).copyInto(b, i + if (kind == 1) 46 else 30)
        }
    }

    @Test fun aBackslashInsideAJapaneseOrChineseLetterIsNoFolder() {
        val ability = listOf(0x90, 0xAB, 0x94, 0x5C) // Shift-JIS, ends in a backslash
        assertContentEquals(stl, one("p.zip", foreign(ability to stl)).bytes)
        val models = many(foreign(listOf(0xBB, 0x5C) to stl, listOf(0xB2, 0xB0, 0x5C) to stl)) // Big5
        assertEquals(2, models.size); assertEquals(listOf("", ""), models.map { it.folder })
        assertTrue(models.all { it.name.endsWith(".stl") && it.name.length > 4 })
        // In plain and UTF-8 names it still ends a folder.
        assertEquals(listOf("a x.stl", "\u00FC y.stl"), many(zip("a\\x.stl" to stl, "\u00FC\\y.stl" to stl)).map { "${it.folder} ${it.name}" })
    }

    @Test fun listingTheModelsCanBeStopped() {
        val pack = zip("a.stl" to stl, "b.stl" to stl); var all = 0; openPrintable("p.zip", pack) { all++ }
        for (at in 1..all) {
            var n = 0
            assertFailsWith<kotlin.coroutines.cancellation.CancellationException> { openPrintable("p.zip", pack) { if (++n == at) throw kotlin.coroutines.cancellation.CancellationException("closed") } }
        }
        assertTrue(all >= 6, "$all") // the directory, the names and the list
    }

    @Test fun oneEntryThatCantBeUnpackedLeavesTheOthersUsable() {
        for ((flags, method, reason) in listOf(Triple(1, 0, "password"), Triple(0, 12, "packed in a way"), Triple(0, 14, "packed in a way"), Triple(0, 9, "packed in a way"))) {
            val text = special(setOf("read.txt"), flags, method, "read.txt" to stl, "a.stl" to stl)
            assertContentEquals(stl, one("p.zip", text).bytes)
            val models = many(special(setOf("b.stl"), flags, method, "a.stl" to stl, "b.stl" to stl, "c.3mf" to threeMf))
            assertContentEquals(stl, models[0].unpack().bytes); assertContentEquals(threeMf, models[2].unpack().bytes)
            val message = assertFailsWith<ApiException> { models[1].unpack() }.message.orEmpty()
            assertTrue(reason in message && "b.stl" in message, message)
            assertTrue(reason in why(special(setOf("a.stl"), flags, method, "a.stl" to stl)))
        }
    }

    @Test fun a3mfWithPartsThatCantBeUnpackedSaysSoStraightAway() {
        val locked = special(setOf("3D/3dmodel.model"), 1, 0, "[Content_Types].xml" to stl, "3D/3dmodel.model" to stl)
        assertTrue("password" in why(locked, "project.3mf"))
        assertTrue("password" in why(zip("project.3mf" to locked)))
        assertTrue("packed in a way" in why(special(setOf("Metadata/x"), 0, 12, "3D/3dmodel.model" to stl, "Metadata/x" to stl), "project.3mf"))
    }

    @Test fun modelsThatWouldLookTheSameInTheListGetANumber() {
        val models = many(zip("a/x.stl" to stl, "a/x\u202E.stl" to threeMf, "a\\x.stl" to stl, "b/x.stl" to stl))
        assertEquals(listOf("a x (2).stl", "a x (3).stl", "a x.stl", "b x.stl"), models.map { "${it.folder} ${it.name}" })
        assertContentEquals(threeMf, models[0].unpack().bytes)
    }

    @Test fun messagesKeepVeryLongNamesShort() {
        val long = "n".repeat(60_000) + ".stl"; val pack = zip(long to byteArrayOf(1), "b.stl" to stl)
        val message = assertFailsWith<ApiException> { many(pack).last().unpack() }.message.orEmpty()
        assertTrue(message.length < 200 && ".stl\" isn't a model" in message, message.take(300))
        assertEquals("a.stl", shortName("a.stl")); assertEquals(76, shortName(long).length)
    }

    @Test fun anOriginalThatCantBeFetchedAgainIsKept() {
        val bytes = byteArrayOf(1)
        OriginalDownload(WebDownload(null, "a.zip", null, bytes)).run { assertEquals(false, release(null)); assertContentEquals(bytes, file.bytes) }
        OriginalDownload(WebDownload("https://x.example/a.zip", "a.zip", "c", bytes)).run {
            assertEquals(false, release(bytes)); assertContentEquals(bytes, file.bytes) // the model's own bytes free nothing
            assertEquals(true, release(null)); assertEquals(null, file.bytes); assertEquals("https://x.example/a.zip", file.url); assertEquals("c", file.cookies)
            assertEquals(false, release(null))
        }
    }

    @Test fun whatSurroundsANameDoesntHideItsEnding() {
        val names = listOf("a.stl\u200B", "b.stl ", "c.stl\r\n", "\uFEFFd.STL", "e.stl\u2028", "f.stl\u202C\u00A0", "what?.stl", " folder \u200B/g.3mf\t")
        val models = many(zipStored(names.map { it to if ("3mf" in it) threeMf else stl }))
        assertEquals(listOf(" a.stl", " b.stl", " c.stl", " d.STL", " e.stl", " f.stl", " what?.stl", "folder g.3mf"), models.map { "${it.folder} ${it.name}" })
        for (m in models) assertEquals(m.name, m.unpack().name)
        assertEquals("a.stl", one("p.zip", zip("a.stl\u200B" to stl, "._a.stl\u200B" to stl, "a.stl x" to stl)).name)
        assertEquals("a\u200Db.stl", trimmedName("a\u200Db.stl")) // inside a name, a joined emoji for one, it stays
    }

    @Test fun oddFolderPartsAreLeftOutOfWhatIsShown() {
        val models = many(zip("./a/./x.stl" to stl, "b//y.stl" to stl, "c/\u202E/z.stl" to stl, "/d/w.stl" to stl))
        assertEquals(listOf("a x.stl", "b y.stl", "c z.stl", "d w.stl"), models.map { "${it.folder} ${it.name}" })
    }

    @Test fun a3mfCanHaveItsModelInAnotherFolder() {
        val type = "http://schemas.microsoft.com/3dmanufacturing/2013/01/3dmodel"
        fun rels(target: String, type: String) = "<?xml version=\"1.0\"?><Relationships><Relationship Target='$target' Id=\"r\" Type=\"$type\"/></Relationships>".encodeToByteArray()
        fun pack(rels: ByteArray, vararg more: Pair<String, ByteArray>) = zip("_rels/.rels" to rels, "Models/main.model" to stl, *more)
        for (target in listOf("/Models/main.model", "Models/main.model", "/models/Main.model")) assertEquals("a.3mf", one("a.zip", pack(rels(target, type), "x.stl" to stl)).name, target)
        assertEquals("a.3mf", one("a.3mf", pack(rels("/Models/main.model", type).decodeToString().replace("Relationship ", "r:Relationship\n").encodeToByteArray())).name)
        val inner = pack(rels("/Models/main.model", type)); assertContentEquals(inner, one("pack.zip", zip("b/a.3mf" to inner)).bytes)
        // A .model file that no relationship names as the 3D model doesn't hide the STL beside it.
        for (other in listOf(rels("/Models/main.model", "$type/thumbnail"), rels("/Models/other.model", type), rels("/x.stl", type), "<Relationship Type=\"$type\">".encodeToByteArray(), ByteArray(0), ByteArray(20_000) + rels("/Models/main.model", type)))
            assertEquals("x.stl", one("a.zip", pack(other, "x.stl" to stl)).name)
        assertEquals("x.stl", one("a.zip", zip("Models/main.model" to stl, "x.stl" to stl)).name)
        assertEquals("x.stl", one("a.zip", special(setOf("_rels/.rels"), 1, 0, "_rels/.rels" to rels("/m.model", type), "m.model" to stl, "x.stl" to stl)).name)
        assertTrue("password" in why(special(setOf("m.model"), 1, 0, "_rels/.rels" to rels("/m.model", type), "m.model" to stl), "a.3mf"))
    }

    @Test fun onlyModelPartsMakeAZipA3mf() {
        assertEquals("x.stl", one("a.3mf", zip("3D/notes.txt" to stl, "old/3D/part.model" to stl, "x.stl" to stl)).name)
        assertEquals("a.3mf", one("a.zip", zip("/3D/3dmodel.model" to stl)).name) // some programs write a leading slash
    }

    @Test fun filesThatCantBePrintedSayWhy() {
        assertTrue("no STL or 3MF" in why(zip("a.txt" to stl, "b.zip" to zip("c.stl" to stl)))) // an archive in the archive isn't opened
        assertTrue("no STL or 3MF" in why(zip("folder/" to ByteArray(0))))
        assertTrue("RAR" in why("Rar!\u001A\u0007\u0001".encodeToByteArray()))
        assertTrue("7z" in why(byteArrayOf(0x37, 0x7A, 0xBC.toByte(), 0xAF.toByte(), 0x27, 0x1C)))
        for (other in listOf("<!doctype html><title>Sign in</title>".encodeToByteArray(), ByteArray(0), byteArrayOf(1, 2, 3), "P".encodeToByteArray())) assertTrue("only print STL and 3MF" in why(other, "a.stl"))
        assertTrue("isn't a model" in why(zip("a.stl" to "<html>".encodeToByteArray())))
        assertTrue("isn't a model" in why(zip("a.3mf" to zip("b.stl" to stl)))) // a ZIP named as a 3MF
        assertTrue("isn't a model" in why(zip("a.3mf" to ByteArray(0))))
    }

    @Test fun damagedAndLockedArchivesSayWhy() {
        val pack = Zip.write(listOf("a.stl" to stl, "b.stl" to stl))
        assertTrue("damaged" in why(pack.copyOf(20)))
        assertTrue("damaged" in why("PK and nothing else that makes sense, long enough to look for a directory".encodeToByteArray()))
        assertTrue("damaged" in why(patched(zip("a.stl" to stl), 1, 16, 4, 12345))) // a wrong checksum
        val locked = patched(patched(zip("a.stl" to stl, "b.stl" to stl), 1, 8, 1, 1), 3, 6, 1, 1)
        val message = runCatching { many(locked).first().unpack() }.exceptionOrNull()
        assertTrue(message is ApiException && "password" in message.message.orEmpty(), "$message")
    }

    @Test fun sizesAreLimitedAndADeclaredOneIsNotTrusted() {
        val big = ByteArray(3_000_000)
        val pack = Zip.write(listOf("a.stl" to big, "b.stl" to stl))
        val a = many(pack).single { it.name == "a.stl" }
        assertEquals(big.size.toLong(), a.size)
        fun declaring(size: Long) = patched(zip("a.stl" to stl), 1, 24, 4, size)
        assertTrue("too large to print" in why(declaring(MAX_ARCHIVED_MODEL_BYTES + 1)))
        assertTrue("too large to open" in why(declaring(500L shl 20)))
        for (size in listOf(0L, 10L, stl.size - 1L, stl.size + 1L, MAX_ARCHIVED_MODEL_BYTES)) assertTrue("damaged" in why(declaring(size)), "$size") // none, less or more than it holds
        // The same packed, where only unpacking shows the real size.
        for (size in listOf(0L, 10L, 2_999_999L, 3_000_001L)) assertTrue("damaged" in why(patched(Zip.write(listOf("a.stl" to big)), 1, 24, 4, size)), "$size")
        val many = zipStored(List(MAX_ARCHIVE_ENTRIES + 1) { "$it" to ByteArray(0) })
        assertTrue("too many files" in why(many))
    }
}

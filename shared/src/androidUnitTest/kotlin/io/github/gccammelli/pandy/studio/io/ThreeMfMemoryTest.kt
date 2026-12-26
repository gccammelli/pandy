// SPDX-License-Identifier: MIT
// Copyright (c) Giancarlo Cammelli
package io.github.gccammelli.pandy.studio.io

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue

/** Big projects open within what a phone gives an app, and only what is needed of an archive is unpacked. */
class ThreeMfMemoryTest {
    /** A part document with a flat grid of [side] x [side] squares, [z] high. */
    private fun part(side: Int, z: Int): ByteArray = buildString {
        append("""<model unit="millimeter"><resources><object id="1" type="model"><mesh><vertices>""")
        for (y in 0..side) for (x in 0..side) append("""<vertex x="$x.1234567" y="$y.7654321" z="$z"/>""").append('\n')
        append("</vertices><triangles>")
        for (y in 0 until side) for (x in 0 until side) {
            val a = y * (side + 1) + x; val b = a + side + 1
            append("""<triangle v1="$a" v2="${a + 1}" v3="$b"/>""").append('\n').append("""<triangle v1="${a + 1}" v2="${b + 1}" v3="$b"/>""").append('\n')
        }
        append("</triangles></mesh></object></resources><build/></model>")
    }.encodeToByteArray()

    private fun project(parts: List<ByteArray>): ByteArray {
        val objects = parts.indices.joinToString("") { """<object id="${it + 10}"><components><component p:path="/3D/Objects/o$it.model" objectid="1"/></components></object>""" }
        val root = """<model xmlns:p="x"><resources>$objects</resources><build>${parts.indices.joinToString("") { """<item objectid="${it + 10}"/>""" }}</build></model>"""
        return Zip.write(listOf("3D/3dmodel.model" to root.encodeToByteArray()) + parts.mapIndexed { i, p -> "3D/Objects/o$i.model" to p })
    }

    /**
     * Seventeen parts of 65,000 triangles, as in the MakerWorld door closer that ran a phone out of memory. This JVM's heap is
     * 512 MB (Gradle's default), like a phone's; an object for each vertex and triangle took over 1 GB.
     */
    @Test fun aProjectOfManyDensePartsOpensInAPhonesMemory() {
        assertTrue(Runtime.getRuntime().maxMemory() <= 1L shl 30, "The test needs a phone-sized heap to mean anything")
        val dense = part(180, 3)
        val objects = ThreeMf.read(project(List(17) { dense }))
        assertEquals(17, objects.size)
        for (o in objects) {
            assertEquals(181 * 181, o.mesh.vertexCount); assertEquals(180 * 180 * 2, o.mesh.triangleCount)
            assertEquals(listOf(180.12346f, 180.76543f, 3f), o.mesh.positions.takeLast(3))
            assertEquals(listOf(180 * 181 - 1, 181 * 181 - 1, 181 * 181 - 2), o.mesh.indices.takeLast(3))
        }
    }

    @Test fun onlyThePartsOfTheAskedObjectsAreRead() {
        val file = project(listOf(part(2, 1), "not a model".encodeToByteArray()))
        assertEquals(8, ThreeMf.read(file, setOf("10" to 0)).single().mesh.triangleCount)
        assertTrue(runCatching { ThreeMf.read(file) }.isFailure)
    }

    @Test fun unwantedEntriesAreLeftPacked() {
        val file = Zip.write(listOf("a.txt" to "one".encodeToByteArray(), "b.txt" to "two".encodeToByteArray(), "c.txt" to "three".encodeToByteArray()))
        assertEquals(listOf("a.txt", "b.txt", "c.txt"), Zip.names(file).toList())
        assertEquals(mapOf("b.txt" to "two"), Zip.read(file) { it == "b.txt" }.mapValues { it.value.decodeToString() })
        // Without its end record the archive is read as a stream, which must choose the same.
        val stream = file.copyOf(file.size - 22)
        assertEquals(listOf("a.txt", "b.txt", "c.txt"), Zip.names(stream).toList())
        assertEquals(mapOf("b.txt" to "two"), Zip.read(stream) { it == "b.txt" }.mapValues { it.value.decodeToString() })
    }

    @Test fun emptyMeshElementsTakeNoRoom() {
        val file = Zip.write(listOf("3D/3dmodel.model" to ("""<model><resources><object id="1"><mesh>""" + "<vertices/>".repeat(300_000) + "</mesh></object></resources><build/></model>").encodeToByteArray()))
        assertEquals(0, ThreeMf.read(file).size)
    }

    /** The names must be of the entries a read then finds, also when the directory turns out to be unusable half way. */
    @Test fun namesAndContentsComeFromTheSameReader() {
        val file = Zip.write(listOf("one.txt" to "one".encodeToByteArray(), "two.txt" to "two".encodeToByteArray()))
        val directory = file.indices.first { file.copyOfRange(it, it + 4).contentEquals(byteArrayOf(0x50, 0x4b, 1, 2)) }
        val second = directory + 46 + 7
        for (spoil in listOf(second + 8 to 1, second + 10 to 99)) { // encrypted; an unknown compression
            val bad = file.copyOf().also { it[spoil.first] = spoil.second.toByte() }
            assertEquals(listOf("one.txt", "two.txt"), Zip.names(bad).toList())
            assertEquals(Zip.names(bad), Zip.read(bad).keys)
            // Each entry is asked for once, by the reader that finds it.
            val asked = ArrayList<String>(); Zip.read(bad) { asked += it; true }
            assertEquals(listOf("one.txt", "two.txt"), asked)
        }
        val renamed = file.copyOf().also { it[directory + 46] = 'X'.code.toByte() } // not the name the entry itself has
        assertTrue("Xne.txt is damaged" in assertFailsWith<IllegalArgumentException> { Zip.names(renamed) }.message!!)
    }

    @Test fun aMissingPartIsNotFilledFromTheOnlyModelThereIs() {
        val model = """<model xmlns:p="x"><resources><object id="1"><mesh><vertices><vertex x="0" y="0" z="0"/></vertices></mesh></object>
            <object id="2"><components><component p:path="/3D/3dmodel.model" objectid="1"/></components></object></resources><build><item objectid="2"/></build></model>""".encodeToByteArray()
        assertTrue("component model not found" in assertFailsWith<IllegalArgumentException> { ThreeMf.read(Zip.write(listOf("other/part.model" to model))) }.message!!)
        assertEquals(1, ThreeMf.read(Zip.write(listOf("3D/3dmodel.model" to model))).single().mesh.vertexCount)
    }

    private fun mesh(content: String) = ThreeMf.read(Zip.write(listOf("3D/3dmodel.model" to
        """<model><resources><object id="1"><mesh>$content</mesh></object></resources><build><item objectid="1"/></build></model>""".encodeToByteArray()))).single().mesh

    /** A mesh's numbers are packed as they are read, so what is wrong with them has to be noticed there. */
    @Test fun aMeshWithWrongOrMissingNumbersIsRefusedAndAnEmptyOneIsEmpty() {
        val points = """<vertices><vertex x="0" y="0" z="0"/><vertex x="1" y="0" z="0"></vertex><vertex z="0" note="kept by nobody" y="1" x='0'/></vertices>"""
        assertEquals(1, mesh("""$points<triangles><triangle v1="0" v2="1" v3="2"/></triangles>""").triangleCount)
        assertEquals(3, mesh(points).vertexCount)
        assertEquals(0, mesh("").vertexCount)
        assertEquals(0, mesh("<note>neither</note>").vertexCount)
        fun refused(content: String) = assertFailsWith<IllegalArgumentException>(content) { mesh(content) }.message.orEmpty()
        for (x in listOf("", "one", "NaN", "Infinity")) assertTrue("vertex x coordinate" in refused(points.replace("""x="1"""", """x="$x"""")), x)
        assertTrue("vertex y coordinate" in refused(points.replace("""y="1"""", "")))
        for (v in listOf("", "1.5", "99999999999")) assertTrue("Invalid 3MF triangle index" in refused("""$points<triangles><triangle v1="0" v2="$v" v3="2"/></triangles>"""), v)
        for (v in listOf("3", "-1")) assertTrue("out of range" in refused("""$points<triangles><triangle v1="0" v2="1" v3="$v"/></triangles>"""), v)
        assertTrue("out of range" in refused("""<triangles><triangle v1="0" v2="0" v3="0"/></triangles>"""))
        // A file that stops half way says so too, wherever it stops.
        val whole = """<model><resources><object id="1"><mesh>$points</mesh></object></resources><build><item objectid="1"/></build></model>"""
        for (n in whole.indices) runCatching { ThreeMf.read(Zip.write(listOf("3D/3dmodel.model" to whole.take(n).encodeToByteArray()))) }
            .onFailure { assertTrue(it is IllegalArgumentException, "cut at $n: $it") }
    }

    /** [count] parts of one triangle each, and [extra]. */
    private fun manyParts(count: Int, extra: List<Pair<String, ByteArray>> = emptyList()): ByteArray {
        val part = """<model><resources><object id="1"><mesh><vertices><vertex x="0" y="0" z="0"/><vertex x="1" y="0" z="0"/><vertex x="0" y="1" z="0"/></vertices><triangles><triangle v1="0" v2="1" v3="2"/></triangles></mesh></object></resources><build/></model>""".encodeToByteArray()
        val objects = (0 until count).joinToString("") { """<object id="${it + 10}"><components><component p:path="/3D/Objects/o$it.model" objectid="1"/></components></object>""" }
        val root = """<model xmlns:p="x"><resources>$objects</resources><build>${(0 until count).joinToString("") { """<item objectid="${it + 10}"/>""" }}</build></model>"""
        return Zip.write(extra + ("3D/3dmodel.model" to root.encodeToByteArray()) + (0 until count).map { "3D/Objects/o$it.model" to part })
    }

    // Both take about a second when the archive is gone through once, and over a minute when it is for every part.

    @Test(timeout = 30_000) fun theDirectoryIsGoneThroughOnceForAllParts() {
        assertEquals(40_000, ThreeMf.read(manyParts(40_000)).size)
    }

    @Test(timeout = 30_000) fun anArchiveWithoutADirectoryIsUnpackedOnceForAllParts() {
        val file = manyParts(800, listOf("filler.bin" to ByteArray(60 shl 20)))
        assertEquals(800, ThreeMf.read(file.copyOf(file.size - 22)).size)
    }

    /** A mesh reserves room only for what it holds: a tiny file can open very many of them inside each other. */
    @Test fun meshesInsideEachOtherTakeLittleMemory() {
        val depth = 200_000
        val inner = """<mesh><vertices><vertex x="0" y="0" z="0"/>""".repeat(depth) + "</vertices></mesh>".repeat(depth)
        assertEquals(1, mesh("""<vertices><vertex x="0" y="0" z="0"/>$inner</vertices>""").vertexCount)
    }
}

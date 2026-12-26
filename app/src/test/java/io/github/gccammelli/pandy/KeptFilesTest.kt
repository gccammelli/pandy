package io.github.gccammelli.pandy

import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.io.IOException
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

class KeptFilesTest {
    @get:Rule val temporary = TemporaryFolder()
    private val folder by lazy { File(temporary.root, "kept") }
    private val files by lazy { KeptFiles(folder) }
    private fun text(id: String) = files.read(id)?.decodeToString()

    @Test fun aFileIsKeptReplacedAndDeleted() {
        assertNull(files.read("index.json")); files.delete("index.json")
        assertTrue(files.save("index.json", "one".encodeToByteArray())); assertEquals("one", text("index.json"))
        assertTrue(files.save("index.json", "two, longer".encodeToByteArray())); assertEquals("two, longer", text("index.json"))
        assertEquals(listOf("index.json"), folder.list()!!.toList())
        files.delete("index.json"); assertNull(files.read("index.json"))
    }

    @Test fun aWriteThatFailsHalfWayKeepsWhatWasThereAndLeavesNothingBehind() {
        files.save("index.json", "one".encodeToByteArray())
        for (failure in listOf(IOException("ENOSPC"), OutOfMemoryError("too big"))) for (id in listOf("index.json", "new.3mf")) {
            assertFalse(files.save(id, ByteArray(0)) { it.writeText("ha"); throw failure })
            assertEquals("one", text("index.json")); assertEquals(listOf("index.json"), folder.list()!!.toList())
        }
    }

    @Test fun aNameNeverLeavesTheFolder() {
        assertTrue(files.save("../../outside", byteArrayOf(1)))
        assertEquals(listOf("outside"), folder.list()!!.toList()); assertEquals(listOf("kept"), temporary.root.list()!!.toList())
    }

    @Test fun aFolderThatCannotBeMadeKeepsNothing() {
        temporary.root.resolve("kept").writeText("a file is in the way")
        assertFalse(files.save("a", byteArrayOf(1))); assertNull(files.read("a"))
    }
}

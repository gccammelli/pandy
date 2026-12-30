package io.github.gccammelli.pandy

import kotlin.coroutines.cancellation.CancellationException
import kotlin.test.Test
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue

/** Archives that take long or a lot to unpack. One without its directory is gone through step by step: that can be stopped, and running out of memory there is a message. */
class ModelArchiveStopTest {
    private val noDirectory = zipStored(listOf("a.stl" to ByteArray(1000), "b.stl" to ByteArray(1000))).let { it.copyOf(it.size - 40) }

    @Test fun goingThroughAnArchiveCanBeStopped() { assertFailsWith<CancellationException> { openPrintable("a.zip", noDirectory) { throw CancellationException("closed") } } }

    @Test fun runningOutOfMemoryIsAMessage() =
        assertTrue("more memory" in assertFailsWith<ApiException> { openPrintable("a.zip", noDirectory) { throw OutOfMemoryError() } }.message.orEmpty())

    /** [megabytes] of zeros as "a.stl", packed about a thousand to one, without ever being in memory whole. */
    private fun bomb(megabytes: Int) = java.io.ByteArrayOutputStream().also { out ->
        java.util.zip.ZipOutputStream(out).use { zip -> zip.putNextEntry(java.util.zip.ZipEntry("a.stl")); val part = ByteArray(1 shl 20); repeat(megabytes) { zip.write(part) }; zip.closeEntry() }
    }.toByteArray()
    private fun why(bytes: ByteArray) = assertFailsWith<ApiException> { openPrintable("a.zip", bytes) }.message.orEmpty()

    @Test fun aModelThatUnpacksToTooMuchIsRefusedWhateverItsHeaderSays() {
        val packed = bomb(65); assertTrue(packed.size < 200_000)
        assertTrue("too large to print" in why(packed))
        val directory = packed.indices.last { it + 4 <= packed.size && packed[it] == 'P'.code.toByte() && packed[it + 1] == 'K'.code.toByte() && packed[it + 2] == 1.toByte() && packed[it + 3] == 2.toByte() }
        assertTrue("damaged" in why(packed.copyOf().also { for (k in 0..3) it[directory + 24 + k] = (1000 shr (8 * k)).toByte() })) // says 1000 bytes
        assertTrue("too large to open" in why(bomb(401)))
        assertTrue("too large to open" in why(bomb(401).let { it.copyOf(it.size - 40) })) // no directory: what comes out is counted
    }

    @Test fun otherErrorsAreNotHidden() { assertFailsWith<StackOverflowError> { openPrintable("a.zip", noDirectory) { throw StackOverflowError() } } }
}

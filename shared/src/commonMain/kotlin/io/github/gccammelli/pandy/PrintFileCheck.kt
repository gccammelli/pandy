package io.github.gccammelli.pandy

import io.github.gccammelli.pandy.studio.slicer.GcodeText
import io.github.gccammelli.pandy.studio.slicer.Safety
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext

/** What Pandy found in a print file it didn't just slice, before it is printed again. */
sealed interface PrintFileCheck {
    data object Fine : PrintFileCheck
    /** Why the print could go wrong. The file may have printed well before, so the person decides. */
    data class Problems(val reasons: List<String>) : PrintFileCheck
    /** It couldn't be read, or is too large. */
    data object Unknown : PrintFileCheck
}

/** The most of a print file that is fetched whole, where parts can't be had. */
internal const val MAX_WHOLE_FILE = 10_000_000L
/** The largest plate that is checked: its G-code has to fit in an app's memory beside everything else. */
private const val MAX_PLATE_GCODE = 64_000_000L
/** How much of a file is read from the printer at a time. */
internal const val READ_PART = 4_000_000
private const val MAX_REASONS = 3

/** The G-code of [plate] in a print file of [size] bytes, of which [fetch] reads a part. */
internal suspend fun plateGcode(size: Long, plate: Int, fetch: suspend (offset: Long, length: Int) -> ByteArray): ByteArray? =
    zipEntry(size, listOf(Regex("Metadata/plate_$plate\\.gcode")), MAX_PLATE_GCODE, fetch)?.second?.takeIf { it.isNotEmpty() }

/** Reads [plate] of a print file and checks its moves and temperatures. */
suspend fun HaBackend.checkPrintFile(f: CachedFile, plate: Int): PrintFileCheck = withContext(Dispatchers.Default) {
    try {
        val gcode = plateGcode(f, plate) ?: return@withContext PrintFileCheck.Unknown
        val problems = Safety.problems(GcodeText(gcode) { ensureActive() }, ownSlice = false)
        if (problems.isEmpty()) PrintFileCheck.Fine
        else PrintFileCheck.Problems(problems.map { p -> p.replace(LINE, "").replaceFirstChar { it.uppercase() } }.distinct().take(MAX_REASONS))
    } catch (e: CancellationException) {
        throw e
    } catch (e: Throwable) { // also out of memory: the file is then as unknown as one that can't be read
        PrintFileCheck.Unknown
    }
}

/** Where in the file a problem is: of use to nobody who only wants to print it. */
private val LINE = Regex("^Line \\d+: ")

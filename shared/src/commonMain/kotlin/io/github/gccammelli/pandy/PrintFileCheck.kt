package io.github.gccammelli.pandy

import io.github.gccammelli.pandy.studio.slicer.GcodeText
import io.github.gccammelli.pandy.studio.slicer.Safety
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull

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

/** The G-code of [plate] in a print file of [size] bytes, of which [fetch] reads a part. [tooLarge]: see [zipEntry]. */
internal suspend fun plateGcode(size: Long, plate: Int, max: Long = MAX_PLATE_GCODE, tooLarge: () -> Unit = {}, fetch: suspend (offset: Long, length: Int) -> ByteArray): ByteArray? {
    val (_, gcode) = zipEntry(size, listOf(Regex("Metadata/plate_$plate\\.gcode")), max, tooLarge, fetch = fetch) ?: return null
    return if (gcode.isEmpty()) null else gcode
}

/** Reads [plate] of a print file and checks its moves and temperatures. */
suspend fun HaBackend.checkPrintFile(f: CachedFile, plate: Int): PrintFileCheck = withContext(Dispatchers.Default) {
    try {
        val gcode = plateGcode(f, plate) ?: return@withContext PrintFileCheck.Unknown
        val problems = Safety.problems(GcodeText(gcode) { ensureActive() }, ownSlice = false)
        if (problems.isEmpty()) PrintFileCheck.Fine
        else PrintFileCheck.Problems(problems.map { p -> p.replace(LINE, "").let { it.take(1).uppercase() + it.drop(1) } }.distinct().take(MAX_REASONS))
    } catch (e: CancellationException) {
        throw e
    } catch (e: Throwable) { // also out of memory: the file is then as unknown as one that can't be read
        PrintFileCheck.Unknown
    }
}

/** How long the printer has to say whether it has a file. */
private const val LOOK_MS = 5_000L

/**
 * Checks the copy of [f] that will be printed. Home Assistant keeps files of its own and puts one on the printer only if
 * there is none of that name and size yet. Where Pandy reaches the printer itself ([direct]), it therefore looks there
 * first; without it, or without an answer, only [files]' copy can be checked.
 */
internal suspend fun checkWhatPrints(files: HaBackend, direct: DirectPrinter?, f: CachedFile, plate: Int): PrintFileCheck {
    val there = direct?.let { d -> within(LOOK_MS) { d.copyOnPrinter(f) } } ?: return files.checkPrintFile(f, plate)
    return direct.checkPrintFile(there, plate)
}

/**
 * What [block] gives within [ms], or null: also when it fails. It runs apart from the caller, who would otherwise wait for
 * a blocked connection to give up however little time it was given; it is told to stop when the caller stops waiting.
 */
internal suspend fun <T : Any> within(ms: Long, block: suspend () -> T?): T? {
    val job = CoroutineScope(Dispatchers.Default).async { block() }
    return try { withContext(Dispatchers.Default) { withTimeoutOrNull(ms) { job.await() } } }
    catch (e: CancellationException) { throw e } catch (e: Exception) { null } finally { job.cancel() }
}

/** Where in the file a problem is: of use to nobody who only wants to print it. */
private val LINE = Regex("^Line \\d+: ")

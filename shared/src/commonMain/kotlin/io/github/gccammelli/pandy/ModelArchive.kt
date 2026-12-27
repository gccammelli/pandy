package io.github.gccammelli.pandy

import io.github.gccammelli.pandy.studio.io.Zip
import io.github.gccammelli.pandy.studio.io.ZipArchive
import io.github.gccammelli.pandy.studio.io.isOutOfMemory
import kotlin.coroutines.cancellation.CancellationException

/** The most entries an archive may have, and the most one model in it may take unpacked (as much as a model downloaded on its own). */
internal const val MAX_ARCHIVE_ENTRIES = 5_000
internal const val MAX_ARCHIVED_MODEL_BYTES = 64L * 1024 * 1024

/** A download to print, told by its content: its name and file type can be wrong or missing. */
internal sealed interface PrintableDownload {
    /** One model, ready for the print sheet. */
    class Model(val name: String, val bytes: ByteArray) : PrintableDownload

    /** An archive with several [models] to pick from. */
    class Several(val models: List<ArchivedModel>) : PrintableDownload
}

/** An STL or 3MF in a downloaded archive, still packed. [folder] is blank at the top. Both are for showing only: nothing is written under them. */
internal class ArchivedModel(private val archive: ZipArchive, private val entry: String, val folder: String, val name: String, val size: Long) {
    /** Unpacks it into memory. An [ApiException] says why it can't be printed. */
    fun unpack(source: ByteArray): PrintableDownload.Model = readingArchive(source) {
        if (size > MAX_ARCHIVED_MODEL_BYTES) throw ApiException("\"$name\" is too large to print from the phone (64 MiB maximum)")
        // The declared size is the most the reader unpacks: it stops at the first byte beyond it, so a false one can't get around the limit.
        val bytes = archive.read(entry) ?: throw ApiException(DAMAGED)
        // Only a model: an archive in the archive isn't opened.
        if (looksLikeStl(bytes) || isZip(bytes) && isThreeMf(Zip.open(bytes))) named(name, bytes) else throw ApiException("\"$name\" isn't a model Pandy can read")
    }
}

internal const val OUT_OF_MEMORY = "This file needs more memory than the phone has free"
private const val DAMAGED = "This ZIP file is damaged, or packed in a way Pandy can't open"

/**
 * What there is to print in [bytes], downloaded as [name]. An [ApiException] says why there is nothing. [onStep] is called while a
 * damaged archive is gone through; throwing from it stops that.
 */
internal fun openPrintable(name: String, bytes: ByteArray, onStep: () -> Unit = {}): PrintableDownload = when {
    looksLikeStl(bytes) -> named(name, bytes)
    startsWith(bytes, 'R'.code, 'a'.code, 'r'.code, '!'.code) -> throw ApiException("Pandy can't open RAR files. Save it, and unpack it with another app.")
    startsWith(bytes, '7'.code, 'z'.code, 0xBC, 0xAF) -> throw ApiException("Pandy can't open 7z files. Save it, and unpack it with another app.")
    !isZip(bytes) -> throw ApiException("Pandy can only print STL and 3MF files, and ZIP files with them inside")
    else -> readingArchive(bytes) {
        val archive = Zip.open(bytes, onStep)
        if (archive.names.isEmpty()) throw ApiException(DAMAGED) // cut off before its first file
        if (archive.names.size > MAX_ARCHIVE_ENTRIES) throw ApiException("This ZIP file has too many files in it to open on the phone")
        if (isThreeMf(archive)) named(name, bytes) else {
            val models = archivedModels(archive)
            when (models.size) {
                0 -> throw ApiException("There is no STL or 3MF file in this ZIP file")
                1 -> models.single().unpack(bytes)
                else -> PrintableDownload.Several(models)
            }
        }
    }
}

/** The models in [archive], by folder and name. Folders, hidden files and the copies macOS adds are left out. */
private fun archivedModels(archive: ZipArchive): List<ArchivedModel> = archive.names.mapNotNull { entry ->
    val parts = entry.split('/', '\\')
    if (!isPrintableModel(parts.last()) || parts.any { it == "__MACOSX" || it.startsWith(".") && it != "." && it != ".." }) return@mapNotNull null
    val shown = parts.map(::visibleName).filter { it.isNotBlank() && it != "." && it != ".." }
    ArchivedModel(archive, entry, shown.dropLast(1).joinToString("/"), shown.lastOrNull() ?: "model", archive.size(entry) ?: 0)
}.sortedWith(compareBy<ArchivedModel> { it.folder.lowercase() }.thenBy { it.name.lowercase() })

/** A 3MF is a ZIP too: one with 3D model parts. */
private fun isThreeMf(archive: ZipArchive) = archive.names.any { it.removePrefix("/").startsWith("3D/", ignoreCase = true) && it.endsWith(".model", ignoreCase = true) }

/** The model under a name with the ending its content has. */
private fun named(name: String, bytes: ByteArray): PrintableDownload.Model {
    val ending = if (looksLikeStl(bytes)) ".stl" else ".3mf"
    return PrintableDownload.Model(if (name.endsWith(ending, ignoreCase = true)) name else name.replace(Regex("(?i)\\.(bin|zip|stl|3mf)$"), "") + ending, bytes)
}

private fun startsWith(bytes: ByteArray, vararg start: Int) = bytes.size >= start.size && start.indices.all { bytes[it].toInt() and 0xFF == start[it] }
private fun isZip(bytes: ByteArray) = startsWith(bytes, 'P'.code, 'K'.code)

/** Runs [read] on the archive [bytes], with every way it can fail turned into a message for the person. */
private fun <R> readingArchive(bytes: ByteArray, read: () -> R): R = try { read() } catch (e: Throwable) {
    throw when {
        e is CancellationException || e is ApiException -> e
        isOutOfMemory(e) -> ApiException(OUT_OF_MEMORY)
        e !is Exception -> e
        hasPassword(bytes) -> ApiException("This ZIP file is locked with a password. Save it, and unpack it with another app.")
        "expands to more than" in e.message.orEmpty() -> ApiException("This ZIP file is too large to open on the phone once unpacked")
        else -> ApiException(DAMAGED)
    }
}

/** Whether the directory of the archive [bytes] marks an entry as encrypted. Only asked once reading has failed. */
private fun hasPassword(bytes: ByteArray) = (0..bytes.size - 46).any { i ->
    bytes[i] == 'P'.code.toByte() && bytes[i + 1] == 'K'.code.toByte() && bytes[i + 2] == 1.toByte() && bytes[i + 3] == 2.toByte() && bytes[i + 8].toInt() and 1 != 0
}

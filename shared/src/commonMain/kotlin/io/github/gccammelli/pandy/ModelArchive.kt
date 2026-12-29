package io.github.gccammelli.pandy

import io.github.gccammelli.pandy.studio.io.TOO_MANY
import io.github.gccammelli.pandy.studio.io.UniqueNames
import io.github.gccammelli.pandy.studio.io.Zip
import io.github.gccammelli.pandy.studio.io.ZipArchive
import io.github.gccammelli.pandy.studio.io.ZipObstacle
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
    /** Unpacks it into memory. An [ApiException] says why it can't be printed. Throwing from [onStep] stops it. */
    fun unpack(onStep: () -> Unit = {}): PrintableDownload.Model = readingArchive {
        archive.obstacle(entry)?.let { throw cantUnpack(name, it) }
        if (size > MAX_ARCHIVED_MODEL_BYTES) throw ApiException("\"${shortName(name)}\" is too large to print from the phone (64 MiB maximum)")
        // The declared size is the most the reader unpacks: it stops at the first byte beyond it, so a false one can't get around the limit.
        val bytes = archive.read(entry, onStep)!!
        // Only a model: an archive in the archive isn't opened.
        if (looksLikeStl(bytes) || isZip(bytes) && isThreeMf(name, Zip.open(bytes, onStep, MAX_ARCHIVE_ENTRIES), onStep)) named(name, bytes) else throw ApiException("\"${shortName(name)}\" isn't a model Pandy can read")
    }
}

internal const val OUT_OF_MEMORY = "This file needs more memory than the phone has free"
private const val DAMAGED = "This ZIP file is damaged, or packed in a way Pandy can't open"

/**
 * What there is to print in [bytes], downloaded as [name]. An [ApiException] says why there is nothing. [onStep] is called while an
 * archive is gone through; throwing from it stops that.
 */
internal fun openPrintable(name: String, bytes: ByteArray, onStep: () -> Unit = {}): PrintableDownload = when {
    looksLikeStl(bytes) -> named(name, bytes)
    startsWith(bytes, 'R'.code, 'a'.code, 'r'.code, '!'.code) -> throw ApiException("Pandy can't open RAR files. Save it, and unpack it with another app.")
    startsWith(bytes, '7'.code, 'z'.code, 0xBC, 0xAF) -> throw ApiException("Pandy can't open 7z files. Save it, and unpack it with another app.")
    !isZip(bytes) -> throw ApiException("Pandy can only print STL and 3MF files, and ZIP files with them inside")
    else -> readingArchive {
        val archive = Zip.open(bytes, onStep, MAX_ARCHIVE_ENTRIES)
        if (archive.names.isEmpty()) throw ApiException(DAMAGED) // cut off before its first file
        if (isThreeMf(name, archive, onStep)) named(name, bytes) else {
            val models = archivedModels(archive, onStep)
            when (models.size) {
                0 -> throw ApiException("There is no STL or 3MF file in this ZIP file")
                1 -> models.single().unpack(onStep)
                else -> PrintableDownload.Several(models)
            }
        }
    }
}

/** The models in [archive], by folder and name. Folders, hidden files and the copies macOS adds are left out. */
private fun archivedModels(archive: ZipArchive, onStep: () -> Unit): List<ArchivedModel> {
    val shown = UniqueNames(onStep)
    return archive.names.mapNotNull { entry ->
        onStep()
        val parts = entry.split('/', '\\')
        val shownName = trimmedName(parts.last())
        if (shownName.substringAfterLast('.', "").lowercase() !in MODEL_ENDINGS || parts.any { it == "__MACOSX" || it.startsWith(".") && it != "." && it != ".." }) return@mapNotNull null
        val folders = parts.dropLast(1).map(::trimmedName).filter { it.isNotBlank() && it != "." && it != ".." }
        val folder = folders.joinToString("/")
        // Names that differ only in what can't be seen get a number.
        val name = shown.next(folder + "/" + shownName).substringAfterLast('/')
        ArchivedModel(archive, entry, folder, name, archive.size(entry))
    }.sortedWith(compareBy<ArchivedModel> { it.folder.lowercase() }.thenBy { it.name.lowercase() })
}

/** A 3MF is a ZIP too: one with 3D model parts. An [ApiException] says when [name] is one that can't be unpacked: the print sheet needs all of it. */
private fun isThreeMf(name: String, archive: ZipArchive, onStep: () -> Unit): Boolean {
    if (archive.names.none { it.removePrefix("/").startsWith("3D/", ignoreCase = true) && it.endsWith(".model", ignoreCase = true) } && !namesItsModel(archive, onStep)) return false
    archive.names.firstNotNullOfOrNull(archive::obstacle)?.let { throw cantUnpack(name, it) }
    return true
}

private const val MAX_RELATIONSHIPS_BYTES = 16L * 1024 // a real one has a few hundred
private val RELATIONSHIP = Regex("<(?:\\w+:)?Relationship\\s([^>]*)>")

/** Whether the package's relationship file names a model part that is there: it needn't be under 3D/. A .model file alone doesn't make a 3MF. */
private fun namesItsModel(archive: ZipArchive, onStep: () -> Unit): Boolean {
    val file = archive.names.firstOrNull { it.removePrefix("/").equals("_rels/.rels", ignoreCase = true) } ?: return false
    if (archive.obstacle(file) != null || archive.size(file) > MAX_RELATIONSHIPS_BYTES) return false
    return RELATIONSHIP.findAll(archive.read(file, onStep)!!.decodeToString()).any { found ->
        val part = xmlAttr(found.groupValues[1], "Target")?.removePrefix("/")?.takeIf { it.endsWith(".model", ignoreCase = true) }
        part != null && xmlAttr(found.groupValues[1], "Type")?.endsWith("/3dmodel") == true && archive.names.any { it.removePrefix("/").equals(part, ignoreCase = true) }
    }
}

/** [name] for a message: a very long one keeps its start and its ending, so that the message stays readable. */
internal fun shortName(name: String) = if (name.length <= 80) name else name.take(60) + "…" + name.takeLast(15)

private fun cantUnpack(name: String, why: ZipObstacle) = ApiException("\"${shortName(name)}\" is " + (if (why == ZipObstacle.Password) "locked with a password" else "packed in a way Pandy can't open") +
    ". Save the file, and unpack it with another app.")

/** The model under a name with the ending its content has. */
private fun named(name: String, bytes: ByteArray): PrintableDownload.Model {
    val ending = if (looksLikeStl(bytes)) ".stl" else ".3mf"
    return PrintableDownload.Model(if (name.endsWith(ending, ignoreCase = true)) name else name.replace(Regex("(?i)\\.(bin|zip|stl|3mf)$"), "") + ending, bytes)
}

private fun startsWith(bytes: ByteArray, vararg start: Int) = bytes.size >= start.size && start.indices.all { bytes[it].toInt() and 0xFF == start[it] }
private fun isZip(bytes: ByteArray) = startsWith(bytes, 'P'.code, 'K'.code)

/** Runs [read] on an archive, with every way it can fail turned into a message for the person. */
private fun <R> readingArchive(read: () -> R): R = try { read() } catch (e: Throwable) {
    throw when {
        e is CancellationException || e is ApiException -> e
        isOutOfMemory(e) -> ApiException(OUT_OF_MEMORY)
        e !is Exception -> e
        TOO_MANY in "$e" -> ApiException("This ZIP file has too many files in it to open on the phone")
        "expands to more than" in "$e" -> ApiException("This ZIP file is too large to open on the phone once unpacked")
        else -> ApiException(DAMAGED)
    }
}

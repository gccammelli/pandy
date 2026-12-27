package io.github.gccammelli.pandy

import java.io.File

/** Files Pandy keeps in a [folder] of its own, by name. */
class KeptFiles(private val folder: File) {
    private fun file(id: String) = File(folder, File(id).name)

    /**
     * Keeps [bytes] as [id]. They are written next to it first and then take its place in one step, so a full disk leaves
     * neither half a file nor an emptied one: what was there stays, and this returns false.
     */
    fun save(id: String, bytes: ByteArray, write: (File) -> Unit = { it.writeBytes(bytes) }): Boolean {
        val whole = file(id); val part = File(folder, whole.name + ".part")
        return try {
            folder.mkdirs(); write(part)
            part.renameTo(whole) // Android's own rename(): it replaces a file that is there
        } catch (e: Throwable) { // out of memory included
            false
        } finally {
            part.delete()
        }
    }

    /** The file kept as [id]; null only when there is none. One that can't be read throws. */
    fun read(id: String): ByteArray? = file(id).takeIf { it.isFile }?.readBytes()

    fun delete(id: String) { runCatching { file(id).delete() } }
}

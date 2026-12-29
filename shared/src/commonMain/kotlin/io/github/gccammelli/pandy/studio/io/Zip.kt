// SPDX-License-Identifier: MIT
// Copyright (c) Giancarlo Cammelli
package io.github.gccammelli.pandy.studio.io

/** Whether [e] means that the app ran out of memory. */
expect fun isOutOfMemory(e: Throwable): Boolean

/** Why an entry of an archive that isn't damaged can't be unpacked: it needs a password, or is packed in a way Pandy doesn't know. */
enum class ZipObstacle { Password, Packing }

/**
 * An archive whose directory has been gone through once. Its entries stay packed until they are asked for, so a big one
 * can be read an entry at a time instead of holding all of it in memory.
 */
abstract class ZipArchive {
    /** The entries' names, in the archive's order. */
    abstract val names: Set<String>
    /** How many bytes entry [name] has unpacked, which [read] never goes past; null when the archive has none. */
    abstract fun size(name: String): Long?
    /** What keeps entry [name], one of [names], from being unpacked; null when nothing does. [read] throws for such an entry only. */
    abstract fun obstacle(name: String): ZipObstacle?
    /** Entry [name], unpacked; null when the archive has none. A damaged one throws. [onStep] is called all along; throwing from it stops that. */
    abstract fun read(name: String, onStep: () -> Unit = {}): ByteArray?
    /** The entries whose name [wanted] takes, unpacked. */
    fun read(wanted: (String) -> Boolean): Map<String, ByteArray> = names.filter(wanted).associateWith { read(it)!! }
}

/** Platform ZIP archive support. */
expect object Zip {
    /**
     * Opens an archive. To read more than once from the same one, keep what this returns. One without a usable directory
     * is gone through from its start, which can take long: [onStep] is called all along, and throwing from it stops that.
     * One with more than [maxEntries] is refused as soon as that shows.
     */
    fun open(bytes: ByteArray, onStep: () -> Unit = {}, maxEntries: Int = Int.MAX_VALUE): ZipArchive
    /** The entries whose name [wanted] takes, unpacked. */
    fun read(bytes: ByteArray, wanted: (String) -> Boolean = { true }): Map<String, ByteArray>
    fun write(entries: List<Pair<String, ByteArray>>, deflate: Boolean = true): ByteArray
}

/** The names of an archive's entries, none of which is unpacked into memory. */
fun Zip.names(bytes: ByteArray): Set<String> = open(bytes).names

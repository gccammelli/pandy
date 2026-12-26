// SPDX-License-Identifier: MIT
// Copyright (c) Giancarlo Cammelli
package io.github.gccammelli.pandy.studio.io

/** Whether [e] means that the app ran out of memory. */
expect fun isOutOfMemory(e: Throwable): Boolean

/** Platform ZIP archive support. */
expect object Zip {
    /**
     * The entries whose name [wanted] takes, unpacked. The others are left packed, so a big archive can be read one
     * entry at a time instead of holding all of it in memory.
     */
    fun read(bytes: ByteArray, wanted: (String) -> Boolean = { true }): Map<String, ByteArray>
    fun write(entries: List<Pair<String, ByteArray>>, deflate: Boolean = true): ByteArray
}

/** The names of an archive's entries, none of which is unpacked into memory. */
fun Zip.names(bytes: ByteArray): Set<String> = LinkedHashSet<String>().also { names -> read(bytes) { names.add(it); false } }

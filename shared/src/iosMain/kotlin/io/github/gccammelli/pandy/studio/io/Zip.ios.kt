// SPDX-License-Identifier: MIT
// Copyright (c) Giancarlo Cammelli
package io.github.gccammelli.pandy.studio.io

import io.github.gccammelli.pandy.crc32
import io.github.gccammelli.pandy.inflateRaw
import io.github.gccammelli.pandy.zipStored

actual fun isOutOfMemory(e: Throwable) = e is OutOfMemoryError

actual object Zip {
    /** Largest total size of a ZIP's contents the app unpacks into memory. */
    const val MAX_EXPANDED = 400L shl 20

    private fun ByteArray.u16(i: Int) = (this[i].toInt() and 0xFF) or ((this[i + 1].toInt() and 0xFF) shl 8)
    private fun ByteArray.u32(i: Int) = u16(i).toLong() or (u16(i + 2).toLong() shl 16)
    private fun ByteArray.u64(i: Int) = u32(i) or (u32(i + 4) shl 32)

    /** What a 32-bit field says when its number is in the ZIP64 fields. */
    private const val FULL = 0xffffffffL

    private fun bad(why: String): Nothing = throw IllegalArgumentException("Malformed ZIP archive: $why")

    actual fun read(bytes: ByteArray, wanted: (String) -> Boolean): Map<String, ByteArray> = open(bytes).read(wanted)

    /** An entry as the directory lists it: its [packed] bytes from [start] on. */
    private class Listed(val method: Int, val crc: Long, val start: Int, val packed: Int, val size: Long, val obstacle: ZipObstacle?)

    private class Archive(private val bytes: ByteArray, private val listed: Map<String, Listed>) : ZipArchive() {
        override val names get() = listed.keys
        override fun size(name: String) = listed.getValue(name).size
        override fun obstacle(name: String) = listed.getValue(name).obstacle
        override fun read(name: String, onStep: () -> Unit) = listed[name]?.let { e -> Steps(onStep).run { reading { unpack(name, e, this) } } }

        private fun unpack(name: String, e: Listed, onStep: () -> Unit): ByteArray {
            if (e.obstacle != null) bad("$name can't be unpacked (${e.obstacle})")
            onStep()
            val raw = bytes.copyOfRange(e.start, e.start + e.packed)
            val data = when (e.method) {
                0 -> raw.also { if (e.packed.toLong() != e.size) bad("invalid stored entry") }
                else -> runCatching { inflateRaw(raw, e.size.toInt(), onStep) }.getOrElse { if (isOutOfMemory(it)) throw it; bad("invalid data") }
            }
            if (crc32(data, onStep).toLong() and 0xffffffffL != e.crc) bad("$name is damaged")
            return data
        }
    }

    /**
     * Goes through the central directory: stored and deflated entries, with ZIP64 fields where the usual ones are full (desktop slicers write them even in small projects).
     * Unlike Android's reader this one needs a sound directory: it refuses an archive without one, and one that gives a wrong count or
     * place for its entries.
     */
    actual fun open(bytes: ByteArray, onStep: () -> Unit, maxEntries: Int): ZipArchive = Steps(onStep).run { reading { listed(bytes, this, maxEntries) } }

    private fun listed(bytes: ByteArray, onStep: () -> Unit, maxEntries: Int): ZipArchive {
        val e = endRecord(bytes, onStep)
        if (e < 0) bad("missing ZIP signature")
        var count = bytes.u16(e + 10).toLong(); var length = bytes.u32(e + 12); var directory = bytes.u32(e + 16)
        // ZIP64: a locator just before the end record points to a longer one.
        val long = if (e >= 20 && bytes.u32(e - 20) == 0x07064b50L) bytes.u64(e - 12) else -1
        if (long in 0..e - 76L && bytes.u32(long.toInt()) == 0x06064b50L) { count = bytes.u64(long.toInt() + 32); length = bytes.u64(long.toInt() + 40); directory = bytes.u64(long.toInt() + 48) }
        if (directory !in 0..bytes.size.toLong() || count !in 0..(bytes.size - directory) / 46) bad("directory out of range")
        if (count == 0L && length != 0L) bad("no entries in a directory that isn't empty") // they would go missing unseen
        var i = directory.toInt()
        val entries = ArrayList<Listed>(); val names = ArrayList<ByteArray>()
        var total = 0L
        repeat(count.toInt()) {
            onStep()
            if (i + 46 > bytes.size || bytes.u32(i) != 0x02014b50L) bad("broken directory")
            require(entries.size < maxEntries) { TOO_MANY } // the entries that are there count, not what the end record says
            val method = bytes.u16(i + 10); val crc = bytes.u32(i + 16); var comp = bytes.u32(i + 20); var size = bytes.u32(i + 24)
            val n = bytes.u16(i + 28); val x = bytes.u16(i + 30); val c = bytes.u16(i + 32); var local = bytes.u32(i + 42)
            if (i + 46L + n + x + c > bytes.size) bad("broken directory")
            if (size == FULL || comp == FULL || local == FULL) {
                // The numbers that don't fit are in the ZIP64 extra field, in this order.
                var at = i + 46 + n; val last = at + x
                while (at + 4 <= last && bytes.u16(at) != 1) at += 4 + bytes.u16(at + 2)
                if (at + 4 > last) bad("broken directory")
                val stop = at + 4 + bytes.u16(at + 2); at += 4
                if (stop > last) bad("broken directory")
                fun next(): Long { if (at + 8 > stop) bad("broken directory"); return bytes.u64(at).also { at += 8; if (it < 0) bad("broken directory") } }
                if (size == FULL) size = next()
                if (comp == FULL) comp = next()
                if (local == FULL) local = next()
                if (comp > bytes.size) bad("entry out of range")
            }
            if (local > bytes.size - 30) bad("broken directory")
            val name = bytes.copyOfRange(i + 46, i + 46 + n).decodeToString()
            // A small archive can expand to gigabytes (a ZIP bomb): stop well before the phone runs out of memory.
            require(size <= MAX_EXPANDED - total) { "The file expands to more than ${MAX_EXPANDED shr 20} MB" }
            total += size
            val l = local.toInt()
            val start = l + 30L + bytes.u16(l + 26) + bytes.u16(l + 28)
            if (start + comp > bytes.size) bad("entry out of range")
            // Both headers name the entry; a difference means that one of them is damaged.
            if (bytes.u16(l + 26) != n || (0 until n).any { bytes[l + 30 + it] != bytes[i + 46 + it] }) bad("$name is damaged")
            entries += Listed(method, crc, start.toInt(), comp.toInt(), size, obstacle(bytes.u16(i + 8), method))
            names += bytes.copyOfRange(i + 46, i + 46 + n)
            i += 46 + n + x + c
        }
        if (i + 4 <= bytes.size && bytes.u32(i) == 0x02014b50L) bad("more entries than its end record says") // they would go missing unseen
        val listed = LinkedHashMap<String, Listed>()
        entryNames(names, onStep).forEachIndexed { at, name -> if (listed.put(name, entries[at]) != null) bad("$name appears twice") }
        return Archive(bytes, listed)
    }

    /**
     * Where the end record is, -1 without one. Its comment may hold something that looks like one: the record whose comment ends with
     * the file and which comes right after the directory it describes goes first, then one that at least ends with the file. Failing
     * both, as when bytes were added to the file, it is the last one there is.
     */
    private fun endRecord(bytes: ByteArray, onStep: () -> Unit): Int {
        var ending = -1
        for (e in bytes.size - 22 downTo maxOf(0, bytes.size - 22 - 0xffff)) if (bytes.u32(e) == 0x06054b50L && e + 22 + bytes.u16(e + 20) == bytes.size) {
            onStep()
            if (bytes.u16(e + 10) == 0 && bytes.u32(e + 12) != 0L) continue // no entries in a directory that isn't empty: not one
            if (bytes.u32(e + 12) + bytes.u32(e + 16) == e.toLong() || e >= 20 && bytes.u32(e - 20) == 0x07064b50L) return e
            if (ending < 0) ending = e
        }
        var last = bytes.size - 22
        while (ending < 0 && last >= 0 && bytes.u32(last) != 0x06054b50L) { if (last and 0xFFFF == 0) onStep(); last-- }
        return if (ending >= 0) ending else last
    }

    /** Always stored: nothing here needs the archives small. */
    actual fun write(entries: List<Pair<String, ByteArray>>, deflate: Boolean): ByteArray {
        for ((name, _) in entries) require(name.isNotEmpty() && !name.startsWith("/")) { "ZIP entry name must be a non-empty relative path" }
        return zipStored(entries)
    }
}

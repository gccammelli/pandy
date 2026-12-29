// SPDX-License-Identifier: MIT
// Copyright (c) Giancarlo Cammelli
package io.github.gccammelli.pandy.studio.io

import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.util.zip.CRC32
import java.util.zip.DataFormatException
import java.util.zip.Deflater
import java.util.zip.Inflater
import java.util.zip.ZipEntry
import java.util.zip.ZipInputStream
import java.util.zip.ZipOutputStream
import kotlin.coroutines.cancellation.CancellationException

actual fun isOutOfMemory(e: Throwable) = e is OutOfMemoryError

actual object Zip {
    /** Largest total size of a ZIP's contents the app unpacks into memory. */
    const val MAX_EXPANDED = 400L shl 20

    actual fun read(bytes: ByteArray, wanted: (String) -> Boolean): Map<String, ByteArray> = open(bytes).read(wanted)

    actual fun open(bytes: ByteArray, onStep: () -> Unit, maxEntries: Int): ZipArchive {
        val validSignature = bytes.size >= 4 && bytes[0] == 0x50.toByte() && bytes[1] == 0x4b.toByte() &&
            ((bytes[2] == 0x03.toByte() && bytes[3] == 0x04.toByte()) || (bytes[2] == 0x05.toByte() && bytes[3] == 0x06.toByte()) || (bytes[2] == 0x07.toByte() && bytes[3] == 0x08.toByte()))
        require(validSignature) { "Malformed ZIP archive: missing ZIP signature" }
        val steps = Steps(onStep)
        return steps.reading {
            list(bytes, steps, maxEntries)?.let { Archive(bytes, it) } ?: run {
                // Without a directory every entry would mean going through the file from its start: once, for a copy that has one.
                val copy = copied(bytes, steps, maxEntries)
                Archive(copy, requireNotNull(list(copy, steps, maxEntries)) { "Malformed ZIP archive: no usable directory" })
            }
        }
    }

    private class Archive(private val bytes: ByteArray, private val listed: Map<String, Listed>) : ZipArchive() {
        override val names get() = listed.keys
        override fun size(name: String) = listed.getValue(name).length
        override fun obstacle(name: String) = listed.getValue(name).obstacle
        override fun read(name: String, onStep: () -> Unit) = listed[name]?.let { entry -> Steps(onStep).run { reading { unpack(bytes, entry, this) } } }
    }

    /** The entries a stream reader finds in [bytes], written to a new archive as they are read: never all of them unpacked. */
    private fun copied(bytes: ByteArray, onStep: () -> Unit, maxEntries: Int): ByteArray {
        val output = ByteArrayOutputStream(); val names = HashSet<String>()
        try {
            ZipInputStream(ByteArrayInputStream(bytes)).use { input ->
                ZipOutputStream(output).use { copy ->
                    copy.setLevel(Deflater.BEST_SPEED)
                    var total = 0L; val buf = ByteArray(1 shl 16)
                    while (true) {
                        val entry = input.nextEntry ?: break
                        require(names.add(entry.name)) { "Malformed ZIP archive: ${entry.name} appears twice" }
                        require(names.size <= maxEntries) { TOO_MANY }
                        copy.putNextEntry(ZipEntry(entry.name))
                        while (true) {
                            onStep()
                            val n = input.read(buf); if (n < 0) break
                            // A small archive can expand to gigabytes (a ZIP bomb): stop well before the phone runs out of memory.
                            total += n
                            require(total <= MAX_EXPANDED) { "The file expands to more than ${MAX_EXPANDED shr 20} MB" }
                            copy.write(buf, 0, n)
                        }
                        copy.closeEntry(); input.closeEntry()
                    }
                }
            }
        } catch(e: CancellationException) { throw e } catch(e: IllegalArgumentException) { throw e } catch(e: Exception) { throw IllegalArgumentException("Malformed ZIP archive: ${e.message ?: "invalid data"}",e) }
        return output.toByteArray()
    }

    private fun u16(b: ByteArray, i: Int) = (b[i].toInt() and 0xff) or ((b[i + 1].toInt() and 0xff) shl 8)
    private fun u32(b: ByteArray, i: Int) = u16(b, i).toLong() or (u16(b, i + 2).toLong() shl 16)
    private fun u64(b: ByteArray, i: Int) = u32(b, i) or (u32(b, i + 4) shl 32)

    /**
     * Lists the entries by the central directory. Unlike a stream reader this also takes entries stored with a data
     * descriptor (sizes after the data), which the slicers write: a stream reader drops or rejects them. ZIP64 fields are
     * read too, as the desktop slicers write them even in small projects. Null when the archive has no central directory
     * this can follow (inconsistent), so the stream reader can try.
     */
    private fun list(bytes: ByteArray, steps: Steps, maxEntries: Int): Map<String, Listed>? = try { central(bytes, steps, maxEntries) } catch (e: IndexOutOfBoundsException) { steps.check(); null }

    /** An entry as the directory lists it; [start]: where its [packed] bytes are. */
    private data class Listed(val name: String, val method: Int, val crc: Long, val start: Long, val packed: Long, val length: Long, val obstacle: ZipObstacle?)

    private fun central(bytes: ByteArray, onStep: () -> Unit, maxEntries: Int): Map<String, Listed>? {
        val size = bytes.size.toLong()
        // The end record is the last 22 bytes plus its comment, right after the central directory it describes: a
        // signature that doesn't fit both (one inside a comment) is skipped.
        var end = -1; var count = 0; var dirOffset = 0L
        var i = bytes.size - 22
        while (i >= maxOf(0, bytes.size - 22 - 0xffff)) {
            if (u32(bytes, i) == 0x06054b50L && i + 22L + u16(bytes, i + 20) == size) {
                // No entries in a directory that isn't empty is no end record either.
                if (u32(bytes, i + 16) + u32(bytes, i + 12) == i.toLong() && (u16(bytes, i + 10) != 0 || u32(bytes, i + 12) == 0L)) {
                    end = i; count = u16(bytes, i + 10); dirOffset = u32(bytes, i + 16)
                    if (count == 0xffff && maxEntries >= count) return null
                    break
                }
                // ZIP64: a locator just before the end record points to a longer one, which the directory precedes instead.
                val z = if (i >= 20 && u32(bytes, i - 20) == 0x07064b50L) u64(bytes, i - 12) else -1
                if (z in 0..i - 76L && u32(bytes, z.toInt()) == 0x06064b50L) {
                    val at = z.toInt(); val entries = u64(bytes, at + 32); val offset = u64(bytes, at + 48)
                    if (offset in 0..z && u64(bytes, at + 40) == z - offset && entries in 0..(z - offset) / 46 && (entries != 0L || z == offset)) { end = at; count = entries.toInt(); dirOffset = offset; break }
                }
            }
            i--
        }
        if (end < 0) return null
        val entries = ArrayList<Listed>(); val names = ArrayList<ByteArray>()
        var p = dirOffset; var total = 0L
        repeat(count) {
            onStep()
            if (p + 46 > end || u32(bytes, p.toInt()) != 0x02014b50L) return null
            require(entries.size < maxEntries) { TOO_MANY } // the entries that are there count, not what the end record says
            val at = p.toInt()
            val flags = u16(bytes, at + 8); val method = u16(bytes, at + 10); val crc = u32(bytes, at + 16)
            var packed = u32(bytes, at + 20); var length = u32(bytes, at + 24)
            val nameLength = u16(bytes, at + 28); val extra = u16(bytes, at + 30); val comment = u16(bytes, at + 32); var local = u32(bytes, at + 42)
            if (p + 46 + nameLength + extra > end) return null
            if (packed == 0xffffffffL || length == 0xffffffffL || local == 0xffffffffL) {
                // The numbers that don't fit are in the ZIP64 extra field, in this order.
                var x = at + 46 + nameLength; val last = x + extra
                while (x + 4 <= last && u16(bytes, x) != 1) x += 4 + u16(bytes, x + 2)
                if (x + 4 > last) return null
                val stop = x + 4 + u16(bytes, x + 2); x += 4
                if (stop > last) return null
                fun next(): Long? = if (x + 8 <= stop) u64(bytes, x).also { x += 8 }.takeIf { it >= 0 } else null
                if (length == 0xffffffffL) length = next() ?: return null
                if (packed == 0xffffffffL) packed = next() ?: return null
                if (local == 0xffffffffL) local = next() ?: return null
                if (packed > size || local > size) return null
            }
            if (local + 30 > size || u32(bytes, local.toInt()) != 0x04034b50L) return null
            // Only when the entry itself says so too: a directory that is wrong about it isn't usable.
            val obstacle = obstacle(flags, method)
            if (obstacle != null && obstacle(u16(bytes, local.toInt() + 6), u16(bytes, local.toInt() + 8)) != obstacle) return null
            val name = bytes.decodeToString(at + 46, at + 46 + nameLength)
            val start = local + 30 + u16(bytes, local.toInt() + 26) + u16(bytes, local.toInt() + 28)
            if (start + packed > size) return null
            // Both headers name the entry; a difference means that one of them is damaged.
            require(u16(bytes, local.toInt() + 26) == nameLength && (0 until nameLength).all { bytes[local.toInt() + 30 + it] == bytes[at + 46 + it] }) { "Malformed ZIP archive: $name is damaged" }
            // A small archive can expand to gigabytes (a ZIP bomb): stop well before the phone runs out of memory.
            require(length <= MAX_EXPANDED - total) { "The file expands to more than ${MAX_EXPANDED shr 20} MB" }
            total += length
            p += 46 + nameLength + extra + comment
            entries += Listed(name, method, crc, start, packed, length, obstacle)
            names += bytes.copyOfRange(at + 46, at + 46 + nameLength)
        }
        // More entries than the end record says would go missing unseen: the stream reader finds them.
        if (p + 4 <= end && u32(bytes, p.toInt()) == 0x02014b50L) return null
        val listed = LinkedHashMap<String, Listed>()
        entryNames(names, onStep).forEachIndexed { n, name -> require(listed.put(name, entries[n].copy(name = name)) == null) { "Malformed ZIP archive: $name appears twice" } }
        return listed
    }

    private fun unpack(bytes: ByteArray, entry: Listed, onStep: () -> Unit): ByteArray {
        val (name, method, crc, start, packed, length) = entry
        require(entry.obstacle == null) { "Malformed ZIP archive: $name can't be unpacked (${entry.obstacle})" }
        onStep()
        val data = when (method) {
            0 -> { require(packed == length) { "Malformed ZIP archive: $name is damaged" }; bytes.copyOfRange(start.toInt(), (start + length).toInt()) }
            else -> {
                // Inflated into a growing buffer, never past the declared size: a false size can't make it allocate.
                val inflater = Inflater(true)
                try {
                    inflater.setInput(bytes, start.toInt(), packed.toInt())
                    val out = ByteArrayOutputStream(minOf(length, 1L shl 20).toInt()); val buf = ByteArray(1 shl 16)
                    while (!inflater.finished()) {
                        onStep()
                        val r = inflater.inflate(buf)
                        require(!(r == 0 && !inflater.finished() && (inflater.needsInput() || inflater.needsDictionary())) && out.size() + r <= length) { "Malformed ZIP archive: $name is damaged" }
                        out.write(buf, 0, r)
                    }
                    require(out.size().toLong() == length && inflater.remaining == 0) { "Malformed ZIP archive: $name is damaged" }
                    out.toByteArray()
                } catch (e: DataFormatException) { throw IllegalArgumentException("Malformed ZIP archive: $name is damaged", e)
                } finally { inflater.end() }
            }
        }
        val check = CRC32()
        for (at in data.indices step (1 shl 20)) { onStep(); check.update(data, at, minOf(1 shl 20, data.size - at)) }
        require(check.value == crc) { "Malformed ZIP archive: $name is damaged" }
        return data
    }

    actual fun write(entries: List<Pair<String, ByteArray>>, deflate: Boolean): ByteArray {
        val output=ByteArrayOutputStream()
        try {
            ZipOutputStream(output).use { zip ->
                for((name,data) in entries) {
                    require(name.isNotEmpty() && !name.startsWith("/")) { "ZIP entry name must be a non-empty relative path" }
                    val entry=ZipEntry(name);entry.time=315532800000L
                    if(!deflate) { val crc=CRC32();crc.update(data);entry.method=ZipEntry.STORED;entry.size=data.size.toLong();entry.compressedSize=data.size.toLong();entry.crc=crc.value }
                    zip.putNextEntry(entry);zip.write(data);zip.closeEntry()
                }
            }
        } catch(e: IllegalArgumentException) { throw e } catch(e: Exception) { throw IllegalArgumentException("Could not write ZIP archive: ${e.message ?: "invalid data"}",e) }
        return output.toByteArray()
    }
}

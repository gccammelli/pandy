// SPDX-License-Identifier: MIT
// Copyright (c) Giancarlo Cammelli
package io.github.gccammelli.pandy.studio.ui

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import io.github.gccammelli.pandy.studio.Platform
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import kotlin.coroutines.CoroutineContext
import kotlin.time.Clock

/** A file Studio opened lately and kept a copy of: [id] names the copy, [at] is when it was opened (ms). */
@Serializable data class RecentFile(val id: String, val name: String, val at: Long, val size: Long)

/**
 * The models opened lately, newest first, kept as copies on the phone so they open again with one tap (the file a
 * picker or another app handed over can't be asked for twice). A phone that keeps no files has no list.
 */
class Recents(private val platform: Platform, private val io: CoroutineContext = Dispatchers.Default,
              private val now: () -> Long = { Clock.System.now().toEpochMilliseconds() }) {
    /** The list couldn't be read, which doesn't mean that there is none: until it can be, nothing is written over it. */
    private var unread = false
    var files by mutableStateOf(load()); private set

    private fun load(): List<RecentFile> {
        val saved = try { platform.readFile(INDEX).also { unread = false } } catch (e: Throwable) { unread = true; null }
        return runCatching { saved?.decodeToString()?.let { json.decodeFromString<List<RecentFile>>(it) } }.getOrNull().orEmpty()
    }

    private fun store(list: List<RecentFile>): Boolean {
        if (unread) return false
        files = list
        return platform.saveFile(INDEX, json.encodeToString(list).encodeToByteArray())
    }

    /** Copies are written and read one after another, in the order asked for, so the list and the copies always agree. */
    private val turn = Mutex()

    /** Keeps a copy of a file that just opened; the copy is written off the calling thread. Large files are not kept: the list is a convenience, not an archive. */
    suspend fun remember(name: String, bytes: ByteArray) = turn.withLock { keep(name, bytes) }

    private suspend fun keep(name: String, bytes: ByteArray) {
        if (bytes.isEmpty() || bytes.size > MAX_BYTES) return
        if (unread) files = load()
        if (unread) return // a copy the list can't name would only take up room
        val at = now()
        // The copy's own name: when it was opened, the name's hash (two names can clean up to the same text) and a
        // readable tail of the name, never a path.
        val tail = name.map { if (it.isLetterOrDigit() || it == '-') it else '_' }.joinToString("").takeLast(40)
        val id = "$at-${name.hashCode().toUInt().toString(16)}-$tail"
        if (!withContext(io) { platform.saveFile(id, bytes) }) return
        val (same, others) = files.partition { it.name == name }
        val kept = listOf(RecentFile(id, name, at, bytes.size.toLong())) + others
        // The list is written first: a copy is only thrown away once nothing on the phone points at it any more. When the
        // list can't be written it stays as it was, and it is the new copy that nothing points at.
        val before = files
        if (store(kept.take(MAX_FILES))) (same + kept.drop(MAX_FILES)).filter { it.id != id }.forEach { platform.deleteFile(it.id) }
        else { files = before; if (before.none { it.id == id }) platform.deleteFile(id) }
    }

    /** The kept copy, or null when it is gone (storage cleared): the entry then leaves the list. One that can't be read throws and stays. */
    suspend fun read(file: RecentFile): ByteArray? = turn.withLock {
        // While this waited, the file may have been opened again: then a newer copy has taken this one's place.
        val now = if (file in files) file else files.firstOrNull { it.name == file.name } ?: file
        withContext(io) { platform.readFile(now.id) } ?: null.also { platform.deleteFile(now.id); store(files - now) }
    }

    companion object {
        const val MAX_FILES = 5
        const val MAX_BYTES = 20 * 1024 * 1024
        private const val INDEX = "index.json"
        private val json = Json { ignoreUnknownKeys = true }
    }
}

/** "Today", "Yesterday", "3 days ago": how long ago a file was opened, in whole days. */
fun openedAgo(at: Long, now: Long): String = when (val days = ((now - at).coerceAtLeast(0) / 86_400_000L).toInt()) {
    0 -> "Today"; 1 -> "Yesterday"; else -> "$days days ago"
}

/** "84 KB", "1.2 MB". */
fun fileSize(bytes: Long): String = if (bytes < 1_000_000) "${(bytes / 1000).coerceAtLeast(1)} KB" else "${bytes / 1_000_000}.${bytes % 1_000_000 / 100_000} MB"

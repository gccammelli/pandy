package io.github.gccammelli.pandy

import java.io.ByteArrayOutputStream
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream
import kotlinx.coroutines.*
import kotlinx.serialization.json.*
import kotlin.test.*

class DirectPrinterStorageTest {
    private fun archive(): ByteArray = ByteArrayOutputStream().also { out -> ZipOutputStream(out).use { zip ->
        for ((name,bytes) in mapOf("Metadata/plate_1.png" to byteArrayOf(1,2,3), "Metadata/pick_1.png" to byteArrayOf(4,5),
            "Metadata/slice_info.config" to "<config><plate><metadata key=\"index\" value=\"1\"/><object identify_id=\"7\" name=\"Test part\"/></plate></config>".toByteArray())) {
            zip.putNextEntry(ZipEntry(name)); zip.write(bytes); zip.closeEntry()
        }
    } }.toByteArray()

    @Test fun printArchiveSuppliesJobPicturesAndCachedMetadata() = runBlocking<Unit> {
        val bytes = archive()
        val reads = mutableListOf<String>()
        val storage = object : PrinterStorage {
            override suspend fun list(dir: String) = if(dir=="/cache") listOf(FileEntry("test.3mf",bytes.size.toLong(),"2026-10-23T08:00",false)) else emptyList()
            override suspend fun read(path: String,offset: Long,length: Int): ByteArray {
                reads += path
                return bytes.copyOfRange(offset.toInt(),if(length<0) bytes.size else (offset+length).toInt().coerceAtMost(bytes.size))
            }
            override suspend fun write(path: String,data: ByteArray,progress: (Float)->Unit) = Unit
        }
        val link = object : LanLink {
            override suspend fun run(onConnected: () -> Unit,onMessage: (String)->Unit) {
                onConnected()
                onMessage("""{"print":{"command":"push_status","subtask_name":"test","gcode_file":"Metadata/plate_1.gcode","gcode_state":"RUNNING"}}""")
                awaitCancellation()
            }
            override fun publish(payload: String) = Unit
            override fun close() = Unit
        }
        val printer = DirectPrinter(LanConfig("192.0.2.1","TEST","code","X1C"),true,{link},{storage})
        try {
            printer.ws(listOf(buildJsonObject { put("type","config/entity_registry/list") }))
            withTimeout(5000) {
                while(true) {
                    val image = runCatching { printer.bytes("/api/image_proxy/job") }.getOrNull()
                    if(image != null) { assertContentEquals(byteArrayOf(1,2,3),image); break }
                    delay(10)
                }
            }
            assertContentEquals(byteArrayOf(4,5),printer.bytes("/api/image_proxy/pick_image"))
            assertContentEquals(byteArrayOf(1,2,3),printer.bytes("/api/bambu_lab/file_cache/TEST/prints/cache/test.3mf.png"))
            val before = reads.size
            printer.bytes("/api/bambu_lab/file_cache/TEST/prints/cache/test.3mf.png")
            assertEquals(before,reads.size)
            assertTrue(printer.get("/api/bambu_lab/file_cache/TEST/prints/cache/test.3mf.slice_info.config").contains("Test part"))
            assertTrue(printer.get("/api/bambu_lab/print_history").contains("test.3mf"))
        } finally { printer.stop() }
    }

    @Test fun jobPicturesFindRootCacheAndNewestArchivesAcrossFirmwareFileNames() = runBlocking<Unit> {
        val bytes=archive()
        val cases=listOf(
            Triple("test.3mf","","/test.3mf"),
            Triple("test","Metadata/plate_1.gcode","/cache/test.gcode.3mf"),
            Triple("","/sdcard/custom.3mf","/cache/custom.3mf"),
            Triple("","Metadata/plate_1.gcode","/cache/newest.3mf")
        )
        for((task,gcode,expected) in cases) {
            val reads=java.util.concurrent.ConcurrentLinkedQueue<String>()
            val paths=listOf(expected,"/old.3mf")
            val storage=object : PrinterStorage {
                override suspend fun list(dir: String)=paths.filter { it.substringBeforeLast('/').ifEmpty { "/" }==dir }.map { path ->
                    FileEntry(path.substringAfterLast('/'),bytes.size.toLong(),if(path==expected) "2026-10-23T08:00" else "2025-10-23T08:00",false)
                }
                override suspend fun read(path: String,offset: Long,length: Int): ByteArray {
                    reads+=path
                    check(path in paths)
                    return bytes.copyOfRange(offset.toInt(),if(length<0) bytes.size else (offset+length).toInt())
                }
                override suspend fun write(path: String,data: ByteArray,progress: (Float)->Unit)=Unit
            }
            val link=object : LanLink {
                override suspend fun run(onConnected: ()->Unit,onMessage: (String)->Unit) {
                    onConnected()
                    onMessage(buildJsonObject { putJsonObject("print") {
                        put("command","push_status"); put("subtask_name",task); put("gcode_file",gcode)
                    } }.toString())
                    awaitCancellation()
                }
                override fun publish(payload: String)=Unit
                override fun close()=Unit
            }
            val printer=DirectPrinter(LanConfig("192.0.2.1","TEST","code","X1C"),true,{link},{storage})
            try {
                printer.printers()
                withTimeout(3000) {
                    while(runCatching { printer.bytes("/api/image_proxy/job") }.getOrNull()==null) delay(10)
                }
                assertTrue(reads.isNotEmpty()); assertTrue(reads.all { it==expected },"$task / $gcode: $reads")
                val cachePath="/api/bambu_lab/file_cache/TEST/prints"+expected
                assertTrue(printer.get("$cachePath.slice_info.config").contains("Test part"))
            } finally { printer.stop() }
        }
    }

    @Test fun aJobWithoutAnArchiveIsLookedForThreeTimesThenLeftUntilTheJobChanges() = runBlocking<Unit> {
        val lists = java.util.concurrent.atomic.AtomicInteger()
        val storage = object : PrinterStorage {
            override suspend fun list(dir: String): List<FileEntry> { lists.incrementAndGet(); return emptyList() }
            override suspend fun read(path: String, offset: Long, length: Int): ByteArray = error("nothing to read")
            override suspend fun write(path: String, data: ByteArray, progress: (Float) -> Unit) = Unit
        }
        var task = "xyzCalibration_cube"
        val link = object : LanLink {
            override suspend fun run(onConnected: () -> Unit, onMessage: (String) -> Unit) {
                onConnected()
                while (true) { // the printer reports about once a second
                    onMessage(buildJsonObject { putJsonObject("print") { put("command", "push_status"); put("subtask_name", task); put("gcode_file", "/sdcard/$task.gcode") } }.toString())
                    delay(5)
                }
            }
            override fun publish(payload: String) = Unit
            override fun close() = Unit
        }
        val printer = DirectPrinter(LanConfig("192.0.2.1", "TEST", "code", "X1C"), true, { link }, { storage }, jobRetryMs = 20)
        try {
            printer.printers()
            withTimeout(5000) { while (lists.get() < JOB_LOOKUPS * 2) delay(5) } // each look lists /cache and /
            delay(300) // fifteen retry intervals: no more looks
            assertEquals(JOB_LOOKUPS * 2, lists.get())
            task = "next_job"
            withTimeout(5000) { while (lists.get() <= JOB_LOOKUPS * 2) delay(5) }
        } finally { printer.stop() }
    }

    @Test fun aPrinterThatCouldNotBeReachedAtFirstIsUsedOnceItAnswers() = runBlocking<Unit> {
        // The first attempt fails (the printer busy or out of connection slots); the next one gets through. The app
        // must not stay "offline" until it is restarted.
        var attempts = 0
        val printer = DirectPrinter(LanConfig("192.0.2.1", "TEST", "code", "X1C"), true, {
            object : LanLink {
                override suspend fun run(onConnected: () -> Unit, onMessage: (String) -> Unit) {
                    if (++attempts == 1) throw java.io.IOException("Connection refused")
                    onConnected()
                    onMessage("""{"print":{"command":"push_status","gcode_state":"IDLE"}}""")
                    awaitCancellation()
                }
                override fun publish(payload: String) = Unit
                override fun close() = Unit
            }
        }, { error("no storage") })
        try {
            // The first ask normally hears the failure, but on a slow runner it can arrive after the failed attempt
            // was replaced and wait for the retry instead: either way the printer must end up used.
            runCatching { printer.printers() }
            withTimeout(10_000) { while (runCatching { printer.printers() }.isFailure) delay(200) }
            assertEquals("TEST", printer.printers().single().serial)
            assertTrue(attempts >= 2)
        } finally { printer.stop() }
    }

    @Test fun checkJobToleratesNonPrintMessagesAndMissingFtpsFolders() = runBlocking<Unit> {
        val archive = java.io.ByteArrayOutputStream().apply {
            java.util.zip.ZipOutputStream(this).use { z ->
                z.putNextEntry(java.util.zip.ZipEntry("Metadata/plate_1.png")); z.write(byteArrayOf(7, 8, 9)); z.closeEntry()
            }
        }.toByteArray()
        val storage = object : PrinterStorage {
            override suspend fun list(dir: String): List<FileEntry> {
                if (dir == "/cache") throw PrinterStorageException(550, "No such directory")
                return listOf(FileEntry("MY_MODEL.3MF", archive.size.toLong(), "2026-11-17 01:02", false))
            }
            override suspend fun read(path: String, offset: Long, length: Int): ByteArray {
                val end = if (length < 0) archive.size else minOf(archive.size, offset.toInt() + length)
                return archive.copyOfRange(offset.toInt(), end)
            }
            override suspend fun write(path: String, data: ByteArray, progress: (Float) -> Unit) = Unit
        }
        val link = object : LanLink {
            override suspend fun run(onConnected: () -> Unit, onMessage: (String) -> Unit) {
                onConnected()
                onMessage("""{"info":{"command":"get_version"}}""")
                onMessage("""{"print":{"command":"push_status","subtask_name":"my model.3mf","gcode_file":"/data/other.3mf","gcode_state":"RUNNING"}}""")
                awaitCancellation()
            }
            override fun publish(payload: String) = Unit
            override fun close() = Unit
        }
        val printer = DirectPrinter(LanConfig("192.0.2.1", "TEST", "code", "X1C"), true, { link }, { storage })
        try {
            printer.printers()
            withTimeout(3000) { while (runCatching { printer.bytes("/api/image_proxy/job") }.getOrNull() == null) delay(10) }
            assertContentEquals(byteArrayOf(7, 8, 9), printer.bytes("/api/image_proxy/job"))
        } finally { printer.stop() }
    }

    private fun runningLink(task: String) = object : LanLink {
        override suspend fun run(onConnected: () -> Unit, onMessage: (String) -> Unit) {
            onConnected()
            onMessage("""{"print":{"command":"push_status","subtask_name":"$task","gcode_state":"RUNNING"}}""")
            awaitCancellation()
        }
        override fun publish(payload: String) = Unit
        override fun close() = Unit
    }

    /** A printer that keeps reporting the running job, so a missed file is looked for again. */
    private fun repeatingLink(task: String) = object : LanLink {
        override suspend fun run(onConnected: () -> Unit, onMessage: (String) -> Unit) {
            onConnected()
            while (true) { onMessage("""{"print":{"command":"push_status","subtask_name":"$task","gcode_state":"RUNNING"}}"""); delay(20) }
        }
        override fun publish(payload: String) = Unit
        override fun close() = Unit
    }

    private fun zipOf(marker: Byte) = ByteArrayOutputStream().apply {
        ZipOutputStream(this).use { z -> z.putNextEntry(ZipEntry("Metadata/plate_1.png")); z.write(byteArrayOf(marker)); z.closeEntry() }
    }.toByteArray()

    @Test fun jobFileKeepsTheExactNameWhenSimilarOnesExist() = runBlocking<Unit> {
        // "my_model.3mf" and "My Model.3mf" are other prints: only the file named like the job may supply its cover.
        val files = mapOf("/cache/My Model.3MF" to zipOf(1), "/cache/my model.3mf" to zipOf(2), "/cache/my_model.3mf" to zipOf(3))
        val storage = object : PrinterStorage {
            override suspend fun list(dir: String) = files.filterKeys { it.substringBeforeLast('/') == dir }
                .map { (p, b) -> FileEntry(p.substringAfterLast('/'), b.size.toLong(), "2026-11-17 01:02", false) }
            override suspend fun read(path: String, offset: Long, length: Int): ByteArray {
                val b = files.getValue(path); return b.copyOfRange(offset.toInt(), if (length < 0) b.size else minOf(b.size, offset.toInt() + length))
            }
            override suspend fun write(path: String, data: ByteArray, progress: (Float) -> Unit) = Unit
        }
        val printer = DirectPrinter(LanConfig("192.0.2.1", "TEST", "code", "X1C"), true, { runningLink("my model") }, { storage })
        try {
            printer.printers()
            withTimeout(3000) { while (runCatching { printer.bytes("/api/image_proxy/job") }.getOrNull() == null) delay(10) }
            assertContentEquals(byteArrayOf(2), printer.bytes("/api/image_proxy/job"))
        } finally { printer.stop() }
    }

    @Test fun aFailingListingIsNotReadAsAnEmptyPrinter() = runBlocking<Unit> {
        // A wrong access code or an FTPS outage must surface, not look like "no prints" and be remembered for 30 s.
        var down = true
        val bytes = zipOf(9)
        val storage = object : PrinterStorage {
            override suspend fun list(dir: String): List<FileEntry> {
                if (down) throw PrinterStorageException(530, "Login incorrect")
                return if (dir == "/cache") emptyList() else listOf(FileEntry("a.3mf", bytes.size.toLong(), "2026-11-17 01:02", false))
            }
            override suspend fun read(path: String, offset: Long, length: Int) = bytes
            override suspend fun write(path: String, data: ByteArray, progress: (Float) -> Unit) = Unit
        }
        val printer = DirectPrinter(LanConfig("192.0.2.1", "TEST", "code", "X1C"), true, { runningLink("") }, { storage })
        try {
            printer.printers()
            assertFails { printer.get("/api/bambu_lab/print_history") }
            down = false
            assertTrue(printer.get("/api/bambu_lab/print_history").contains("a.3mf")) // the failure was not cached
        } finally { printer.stop() }
    }

    private fun meshArchive(): ByteArray = ByteArrayOutputStream().also { out ->
        ZipOutputStream(out).use { zip ->
            val model = """
                <model><resources><object id="1"><mesh>
                  <vertices><vertex x="0" y="0" z="0"/><vertex x="20" y="0" z="0"/><vertex x="0" y="20" z="0"/><vertex x="0" y="0" z="20"/></vertices>
                  <triangles><triangle v1="0" v2="1" v3="2"/><triangle v1="0" v2="1" v3="3"/></triangles>
                </mesh></object></resources><build><item objectid="1"/></build></model>
            """.trimIndent()
            val slice = """<config><plate><metadata key="index" value="1"/><metadata key="weight" value="14.2"/><metadata key="length" value="4700"/><object identify_id="1" name="Bracket"/></plate></config>"""
            for ((name, bytes) in mapOf("Metadata/plate_1.png" to byteArrayOf(7, 8), "Metadata/slice_info.config" to slice.toByteArray(), "3D/3dmodel.model" to model.toByteArray())) {
                zip.putNextEntry(ZipEntry(name)); zip.write(bytes); zip.closeEntry()
            }
        }
    }.toByteArray()

    @Test fun loadJobMeshReadsAFileFoundOnALaterLook() = runBlocking<Unit> {
        // The printer can be too busy to list its files as a print starts: the first look misses, a retry finds the 3MF.
        val bytes = meshArchive()
        val present = java.util.concurrent.atomic.AtomicBoolean(false)
        val storage = object : PrinterStorage {
            override suspend fun list(dir: String) =
                if (dir == "/cache" && present.get()) listOf(FileEntry("bracket.3mf", bytes.size.toLong(), "2026-12-01T10:00", false)) else emptyList()
            override suspend fun read(path: String, offset: Long, length: Int) =
                bytes.copyOfRange(offset.toInt(), if (length < 0) bytes.size else (offset + length).toInt().coerceAtMost(bytes.size))
            override suspend fun write(path: String, data: ByteArray, progress: (Float) -> Unit) = Unit
        }
        val printer = DirectPrinter(LanConfig("192.0.2.1", "SN-LATE", "code", "X1C"), true, { repeatingLink("bracket") }, { storage }, jobRetryMs = 50)
        try {
            printer.printers()
            withTimeout(3000) { while (!printer.printers().first().ids.containsKey("image.cover_image")) delay(10) }
            // Not found yet, and still being looked for: that is no "this job has no model".
            assertNull(printer.loadJobMesh(1))
            assertFalse(printer.jobMeshUnavailable)
            present.set(true)
            val mesh = withTimeout(3000) { var m = printer.loadJobMesh(1); while (m == null) { delay(10); m = printer.loadJobMesh(1) }; m }
            assertEquals(mesh, printer.currentMesh)
            assertFalse(printer.jobMeshUnavailable)
            // Later looks at the same file keep the mesh.
            delay(150)
            assertEquals(mesh, printer.currentMesh)
        } finally { printer.stop() }
    }

    @Test fun loadJobMeshFetchesASmallFileOnceAndGivesUpOnAReadThatNeverEnds() = runBlocking<Unit> {
        val bytes = meshArchive()
        val reads = mutableListOf<Int>() // the length asked for: -1 is the whole file
        var hang = false
        val storage = object : PrinterStorage {
            override suspend fun list(dir: String) = if (dir == "/cache") listOf(FileEntry("bracket.3mf", bytes.size.toLong(), "2026-12-01T10:00", false)) else emptyList()
            override suspend fun read(path: String, offset: Long, length: Int): ByteArray {
                reads += length
                if (hang && length < 0) awaitCancellation()
                return bytes.copyOfRange(offset.toInt(), if (length < 0) bytes.size else (offset + length).toInt().coerceAtMost(bytes.size))
            }
            override suspend fun write(path: String, data: ByteArray, progress: (Float) -> Unit) = Unit
        }
        val printer = DirectPrinter(LanConfig("192.0.2.1", "SN-WHOLE", "code", "X1C"), true, { runningLink("bracket") }, { storage }, meshReadMs = 200)
        try {
            printer.printers()
            withTimeout(3000) { while (runCatching { printer.bytes("/api/image_proxy/job") }.getOrNull() == null) delay(10) }
            // The printer's file service stops answering mid-print: the look ends, and is not remembered as "no model".
            hang = true; reads.clear()
            assertNull(withTimeout(3000) { printer.loadJobMesh(1) })
            assertFalse(printer.jobMeshUnavailable)
            assertNull(printer.currentMesh)
            // Asked again once it answers: one read of the whole file, not one per entry.
            hang = false; reads.clear()
            assertEquals(2, assertNotNull(printer.loadJobMesh(1)).triangles.size)
            assertEquals(listOf(-1), reads)
            assertEquals(14.2, printer.jobWeightGrams); assertEquals(4.7, printer.jobLengthMeters)
        } finally { printer.stop() }
    }

    @Test fun loadJobMeshReadsALargeFileEntryByEntryRemembersAFailedReadAndForgetsACancelledOne() = runBlocking<Unit> {
        // Over 4 MiB: padded with an entry that doesn't compress, and read entry by entry, never whole.
        val big = ByteArrayOutputStream().also { out -> ZipOutputStream(out).use { zip ->
            zip.putNextEntry(ZipEntry("Metadata/padding.bin")); zip.write(java.util.Random(7).let { r -> ByteArray(4 * 1024 * 1024 + 4096).also(r::nextBytes) }); zip.closeEntry()
            java.util.zip.ZipInputStream(meshArchive().inputStream()).use { src ->
                generateSequence { src.nextEntry }.forEach { e -> zip.putNextEntry(ZipEntry(e.name)); zip.write(src.readBytes()); zip.closeEntry() }
            }
        } }.toByteArray()
        assertTrue(big.size > WHOLE_PREVIEW_3MF_BYTES)
        val lengths = mutableListOf<Int>()
        var mode = "ok"
        fun storage(bytes: ByteArray, name: String) = object : PrinterStorage {
            override suspend fun list(dir: String) = if (dir == "/cache") listOf(FileEntry(name, bytes.size.toLong(), "2026-12-01T10:00", false)) else emptyList()
            override suspend fun read(path: String, offset: Long, length: Int): ByteArray {
                lengths += length
                if (mode == "fail" && length < 0) throw PrinterStorageException(550, "busy")
                if (mode == "hang" && length < 0) awaitCancellation()
                return bytes.copyOfRange(offset.toInt(), if (length < 0) bytes.size else (offset + length).toInt().coerceAtMost(bytes.size))
            }
            override suspend fun write(path: String, data: ByteArray, progress: (Float) -> Unit) = Unit
        }
        val large = DirectPrinter(LanConfig("192.0.2.1", "SN-BIG", "code", "X1C"), true, { runningLink("bracket") }, { storage(big, "bracket.3mf") })
        try {
            assertNull(large.jobWeightGrams); assertNull(large.jobLengthMeters) // no job yet
            large.printers()
            withTimeout(5000) { while (runCatching { large.bytes("/api/image_proxy/job") }.getOrNull() == null) delay(10) }
            lengths.clear()
            assertEquals(2, assertNotNull(large.loadJobMesh(1)).triangles.size)
            assertTrue(lengths.isNotEmpty() && lengths.none { it < 0 })
        } finally { large.stop() }

        val small = meshArchive()
        val failing = DirectPrinter(LanConfig("192.0.2.1", "SN-FAIL", "code", "X1C"), true, { runningLink("bracket") }, { storage(small, "bracket.3mf") })
        try {
            failing.printers()
            withTimeout(3000) { while (runCatching { failing.bytes("/api/image_proxy/job") }.getOrNull() == null) delay(10) }
            mode = "fail"
            assertNull(failing.loadJobMesh(1))
            assertTrue(failing.jobMeshUnavailable) // read and refused: "No 3D", not asked for again
            // Leaving the screen mid-read cancels it, and nothing is remembered about the file.
            mode = "hang"
        } finally { failing.stop() }
        val left = DirectPrinter(LanConfig("192.0.2.1", "SN-LEFT", "code", "X1C"), true, { runningLink("bracket") }, { storage(small, "bracket.3mf") })
        try {
            mode = "ok"
            left.printers()
            withTimeout(3000) { while (runCatching { left.bytes("/api/image_proxy/job") }.getOrNull() == null) delay(10) }
            mode = "hang"
            val look = launch { left.loadJobMesh(1) }
            delay(100); look.cancelAndJoin()
            assertTrue(look.isCancelled)
            assertFalse(left.jobMeshUnavailable)
            mode = "ok"
            assertNotNull(left.loadJobMesh(1))
        } finally { left.stop() }
    }

    @Test fun loadJobMeshCachesHitsAndMissesAndChecksSizeBeforeReading() = runBlocking<Unit> {
        // 1. Valid archive loads mesh lazily and caches the parsed mesh on repeat calls
        val bytes = meshArchive()
        var meshReads = 0
        val storage = object : PrinterStorage {
            override suspend fun list(dir: String) = if (dir == "/cache") listOf(FileEntry("bracket.3mf", bytes.size.toLong(), "2026-12-01T10:00", false)) else emptyList()
            override suspend fun read(path: String, offset: Long, length: Int): ByteArray {
                meshReads++
                return bytes.copyOfRange(offset.toInt(), if (length < 0) bytes.size else (offset + length).toInt().coerceAtMost(bytes.size))
            }
            override suspend fun write(path: String, data: ByteArray, progress: (Float) -> Unit) = Unit
        }
        val printer = DirectPrinter(LanConfig("192.0.2.1", "SN-MESH", "code", "X1C"), true, { runningLink("bracket") }, { storage })
        try {
            printer.printers()
            withTimeout(3000) { while (runCatching { printer.bytes("/api/image_proxy/job") }.getOrNull() == null) delay(10) }
            assertNull(printer.currentMesh)
            val mesh = printer.loadJobMesh(1)
            assertNotNull(mesh)
            assertEquals(2, mesh.triangles.size)
            assertEquals(mesh, printer.currentMesh)
            assertFalse(printer.jobMeshUnavailable)
            val readsAfterFirst = meshReads
            assertEquals(mesh, printer.loadJobMesh(1))
            assertEquals(readsAfterFirst, meshReads) // cached hit: no repeat FTPS reads
        } finally { printer.stop() }

        // 2. Sliced .gcode.3mf without 3dmodel.model caches the miss so repeat calls do not re-read
        val noMeshBytes = archive()
        var missReads = 0
        val noMeshStorage = object : PrinterStorage {
            override suspend fun list(dir: String) = if (dir == "/cache") listOf(FileEntry("sliced.gcode.3mf", noMeshBytes.size.toLong(), "2026-12-01T10:00", false)) else emptyList()
            override suspend fun read(path: String, offset: Long, length: Int): ByteArray {
                missReads++
                return noMeshBytes.copyOfRange(offset.toInt(), if (length < 0) noMeshBytes.size else (offset + length).toInt().coerceAtMost(noMeshBytes.size))
            }
            override suspend fun write(path: String, data: ByteArray, progress: (Float) -> Unit) = Unit
        }
        val missPrinter = DirectPrinter(LanConfig("192.0.2.1", "SN-MISS", "code", "X1C"), true, { runningLink("sliced") }, { noMeshStorage })
        try {
            missPrinter.printers()
            withTimeout(3000) { while (runCatching { missPrinter.bytes("/api/image_proxy/job") }.getOrNull() == null) delay(10) }
            assertNull(missPrinter.loadJobMesh(1))
            assertTrue(missPrinter.jobMeshUnavailable)
            val readsAfterMiss = missReads
            assertNull(missPrinter.loadJobMesh(1))
            assertEquals(readsAfterMiss, missReads) // cached miss: zero repeat FTPS reads
        } finally { missPrinter.stop() }

        // 3. Oversized (> 16 MiB) 3MF is rejected BEFORE reading a single byte
        var oversizedReads = 0
        val oversizedStorage = object : PrinterStorage {
            override suspend fun list(dir: String) = if (dir == "/cache") listOf(FileEntry("huge.3mf", MAX_PREVIEW_3MF_BYTES + 1024, "2026-12-01T10:00", false)) else emptyList()
            override suspend fun read(path: String, offset: Long, length: Int): ByteArray {
                oversizedReads++
                return ByteArray(0)
            }
            override suspend fun write(path: String, data: ByteArray, progress: (Float) -> Unit) = Unit
        }
        val bigPrinter = DirectPrinter(LanConfig("192.0.2.1", "SN-BIG", "code", "X1C"), true, { runningLink("huge") }, { oversizedStorage })
        try {
            bigPrinter.printers()
            withTimeout(3000) { while (!bigPrinter.printers().first().ids.containsKey("image.cover_image")) delay(10) }
            val readsBeforeMesh = oversizedReads
            assertNull(bigPrinter.loadJobMesh(1))
            assertEquals(readsBeforeMesh, oversizedReads) // size check prevented any storage.read
            assertTrue(bigPrinter.jobMeshUnavailable)
        } finally { bigPrinter.stop() }

        // 4. Before any job is loaded (job == null) and when job has no file on storage (path == null)
        val emptyStorage = object : PrinterStorage {
            override suspend fun list(dir: String) = emptyList<FileEntry>()
            override suspend fun read(path: String, offset: Long, length: Int) = ByteArray(0)
            override suspend fun write(path: String, data: ByteArray, progress: (Float) -> Unit) = Unit
        }
        val noFilePrinter = DirectPrinter(LanConfig("192.0.2.1", "SN-EMPTY", "code", "X1C"), true, { runningLink("missing") }, { emptyStorage }, jobRetryMs = 5000)
        try {
            assertNull(noFilePrinter.loadJobMesh(1))
            assertFalse(noFilePrinter.jobMeshUnavailable)
            noFilePrinter.printers()
            withTimeout(3000) { while (!noFilePrinter.printers().first().ids.containsKey("image.cover_image")) delay(10) }
            // One look found no file, and two more will follow: not "no model" yet.
            assertNull(noFilePrinter.loadJobMesh(1))
            assertFalse(noFilePrinter.jobMeshUnavailable)
        } finally { noFilePrinter.stop() }
        // Once every look has ended without a file, the job has no model.
        val gaveUp = DirectPrinter(LanConfig("192.0.2.1", "SN-GONE", "code", "X1C"), true, { repeatingLink("missing") }, { emptyStorage }, jobRetryMs = 20)
        try {
            gaveUp.printers()
            withTimeout(5000) { while (!(gaveUp.loadJobMesh(1) == null && gaveUp.jobMeshUnavailable)) delay(20) }
            assertNull(gaveUp.currentMesh)
        } finally { gaveUp.stop() }
    }
}

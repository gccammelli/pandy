package io.github.gccammelli.pandy

import io.ktor.client.HttpClient
import io.ktor.client.engine.mock.MockEngine
import io.ktor.client.engine.mock.respond
import io.ktor.http.headersOf
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.put
import kotlin.test.*

class UploadFallbackTest {
    private class FakeStorage(
        private val writableDirs: MutableSet<String> = mutableSetOf("/cache"),
        private val mkdirResult: ((String) -> Unit)? = null,
        private val failWriteWith: ((String) -> Throwable?)? = null,
    ) : PrinterStorage {
        val ops = mutableListOf<String>()
        val files = mutableMapOf<String, ByteArray>()

        override suspend fun list(dir: String): List<FileEntry> {
            val prefix = if (dir == "/") "/" else "${dir.trimEnd('/')}/"
            return files.entries.mapNotNull { (path, data) ->
                val parent = path.substringBeforeLast('/').ifEmpty { "/" }
                if (parent != dir) null
                else FileEntry(path.substringAfterLast('/'), data.size.toLong(), "2026-12-01T10:00", false)
            }
        }

        override suspend fun read(path: String, offset: Long, length: Int): ByteArray =
            files.getValue(path).let {
                it.copyOfRange(offset.toInt(), if (length < 0) it.size else (offset + length).toInt().coerceAtMost(it.size))
            }

        override suspend fun write(path: String, data: ByteArray, progress: (Float) -> Unit) {
            ops += "STOR $path"
            failWriteWith?.invoke(path)?.let { throw it }
            val dir = path.substringBeforeLast('/').ifEmpty { "/" }
            if (dir !in writableDirs) throw PrinterStorageException(553, "Could not create file.")
            files[path] = data
            progress(1f)
        }

        override suspend fun mkdir(dir: String) {
            ops += "MKD $dir"
            mkdirResult?.invoke(dir) ?: throw PrinterStorageException(550, "Create directory operation failed.")
        }
    }

    private class FakeLink : LanLink {
        val sent = mutableListOf<JsonObject>()
        override suspend fun run(onConnected: () -> Unit, onMessage: (String) -> Unit) {
            onConnected()
            onMessage("""{"print":{"command":"push_status","gcode_state":"IDLE"}}""")
            awaitCancellation()
        }
        override fun publish(payload: String) { sent += json.parseToJsonElement(payload).jsonObject }
        override fun close() = Unit
    }

    private fun p2s(serial: String) = LanConfig("192.0.2.50", serial, "test-code", "P2S")
    private fun x1c(serial: String) = LanConfig("192.0.2.51", serial, "test-code", "X1C")

    @BeforeTest fun resetCaches() {
        UploadRootCache.clearAll()
        AppLog.clear()
    }

    @Test fun x1cCacheUploadRemainsUnchangedAndUsesLegacySdcardCacheUrl() = runBlocking<Unit> {
        val storage = FakeStorage(mutableSetOf("/cache"))
        val link = FakeLink()
        val printer = DirectPrinter(x1c("X1C-001"), true, { link }, { storage })
        try {
            printer.ws(listOf(buildJsonObject { put("type", "config/entity_registry/list") }))
            var progress = 0f
            val landed = printer.upload("benchy.gcode.3mf", byteArrayOf(1, 2, 3)) { progress = it }
            assertEquals("cache/benchy.gcode.3mf", landed)
            assertEquals(1f, progress)
            assertEquals(listOf("STOR /cache/benchy.gcode.3mf"), storage.ops)
            assertContentEquals(byteArrayOf(1, 2, 3), storage.files["/cache/benchy.gcode.3mf"])

            printer.post("/api/services/bambu_lab/print_project_file", buildJsonObject { put("filepath", landed) }.toString())
            val print = link.sent.last().o("print")!!
            assertEquals("file:///sdcard/cache/benchy.gcode.3mf", print.s("url"))
            assertEquals("benchy.gcode.3mf", print.s("file"))
        } finally { printer.stop() }
    }

    @Test fun missingCacheIsCreatedWithMkdAndRetriedOn553() = runBlocking<Unit> {
        val dirs = mutableSetOf<String>()
        val storage = FakeStorage(dirs, mkdirResult = { dir -> dirs += dir })
        val printer = DirectPrinter(p2s("P2S-MKD"), storageFactory = { storage })
        try {
            val landed = printer.upload("cube.gcode.3mf", byteArrayOf(4, 5))
            assertEquals("cache/cube.gcode.3mf", landed)
            assertEquals(
                listOf("STOR /cache/cube.gcode.3mf", "MKD /cache", "STOR /cache/cube.gcode.3mf"),
                storage.ops
            )
            assertContentEquals(byteArrayOf(4, 5), storage.files["/cache/cube.gcode.3mf"])
            val log = AppLog.snapshot().filter { "PandyFtp" in it }.joinToString("\n")
            assertTrue("upload STOR /cache -> 553 Could not create file." in log, log)
            assertTrue("upload MKD /cache -> ok" in log, log)
            assertTrue("upload STOR /cache (after MKD) -> ok" in log, log)
        } finally { printer.stop() }
    }

    @Test fun fallsBackToRootRemembersPerPrinterAndStartsMatchingUrl() = runBlocking<Unit> {
        val p2sStorage = FakeStorage(mutableSetOf("/"))
        val p2sLink = FakeLink()
        val p2sPrinter = DirectPrinter(p2s("P2S-ROOT"), true, { p2sLink }, { p2sStorage })

        val x1cStorage = FakeStorage(mutableSetOf("/cache"))
        val x1cPrinter = DirectPrinter(x1c("X1C-OTHER"), storageFactory = { x1cStorage })
        try {
            p2sPrinter.ws(listOf(buildJsonObject { put("type", "config/entity_registry/list") }))
            val first = p2sPrinter.upload("plate1.gcode.3mf", byteArrayOf(7, 8))
            assertEquals("plate1.gcode.3mf", first)
            assertEquals(
                listOf("STOR /cache/plate1.gcode.3mf", "MKD /cache", "STOR /plate1.gcode.3mf"),
                p2sStorage.ops
            )

            p2sPrinter.post("/api/services/bambu_lab/print_project_file", buildJsonObject { put("filepath", first) }.toString())
            val print = p2sLink.sent.last().o("print")!!
            assertEquals("file:///sdcard/plate1.gcode.3mf", print.s("url"))
            assertEquals("plate1.gcode.3mf", print.s("file"))
            assertEquals("plate1", print.s("subtask_name"))

            // Second upload to the same printer goes straight to the remembered root ("/").
            p2sStorage.ops.clear()
            val second = p2sPrinter.upload("plate2.gcode.3mf", byteArrayOf(9))
            assertEquals("plate2.gcode.3mf", second)
            assertEquals(listOf("STOR /plate2.gcode.3mf"), p2sStorage.ops)

            // Another printer still uses its own root (/cache).
            val other = x1cPrinter.upload("other.gcode.3mf", byteArrayOf(1))
            assertEquals("cache/other.gcode.3mf", other)
            assertEquals(listOf("STOR /cache/other.gcode.3mf"), x1cStorage.ops)
        } finally {
            p2sPrinter.stop()
            x1cPrinter.stop()
        }
    }

    @Test fun fallsBackToSdcardWithoutDoublingPrefix() = runBlocking<Unit> {
        val storage = FakeStorage(mutableSetOf("/sdcard"))
        val link = FakeLink()
        val printer = DirectPrinter(p2s("P2S-SD"), true, { link }, { storage })
        try {
            printer.ws(listOf(buildJsonObject { put("type", "config/entity_registry/list") }))
            val landed = printer.upload("part.gcode.3mf", byteArrayOf(1, 2))
            assertEquals("file:///sdcard/part.gcode.3mf", landed)
            assertEquals(
                listOf("STOR /cache/part.gcode.3mf", "MKD /cache", "STOR /part.gcode.3mf", "STOR /sdcard/part.gcode.3mf"),
                storage.ops
            )

            printer.post("/api/services/bambu_lab/print_project_file", buildJsonObject { put("filepath", landed) }.toString())
            val print = link.sent.last().o("print")!!
            assertEquals("file:///sdcard/part.gcode.3mf", print.s("url"))
            assertEquals("part.gcode.3mf", print.s("file"))
        } finally { printer.stop() }
    }

    @Test fun fallsBackToUsbUsesUsbUrlAndAppearsInHistory() = runBlocking<Unit> {
        val storage = FakeStorage(mutableSetOf("/usb"))
        val link = FakeLink()
        val printer = DirectPrinter(p2s("P2S-USB"), true, { link }, { storage })
        try {
            printer.ws(listOf(buildJsonObject { put("type", "config/entity_registry/list") }))
            val landed = printer.upload("usbpart.gcode.3mf", byteArrayOf(3, 4))
            assertEquals("file:///usb/usbpart.gcode.3mf", landed)
            assertEquals(
                listOf(
                    "STOR /cache/usbpart.gcode.3mf",
                    "MKD /cache",
                    "STOR /usbpart.gcode.3mf",
                    "STOR /sdcard/usbpart.gcode.3mf",
                    "STOR /usb/usbpart.gcode.3mf",
                ),
                storage.ops
            )

            printer.post("/api/services/bambu_lab/print_project_file", buildJsonObject { put("filepath", landed) }.toString())
            val print = link.sent.last().o("print")!!
            assertEquals("file:///usb/usbpart.gcode.3mf", print.s("url"))
            assertEquals("usbpart.gcode.3mf", print.s("file"))
            assertTrue(printer.get("/api/bambu_lab/print_history").contains("usbpart.gcode.3mf"))
        } finally { printer.stop() }
    }

    @Test fun staleRememberedRootIsClearedAndFallsBackToAnotherWorkingRoot() = runBlocking<Unit> {
        val dirs = mutableSetOf("/")
        val storage = FakeStorage(dirs)
        val printer = DirectPrinter(p2s("P2S-REMOUNT"), storageFactory = { storage })
        try {
            assertEquals("first.gcode.3mf", printer.upload("first.gcode.3mf", byteArrayOf(1)))
            storage.ops.clear()

            // "/" stops working and "/usb" is now the writable root.
            dirs.clear()
            dirs += "/usb"
            val landed = printer.upload("second.gcode.3mf", byteArrayOf(2))
            assertEquals("file:///usb/second.gcode.3mf", landed)
            assertEquals(
                listOf(
                    "STOR /second.gcode.3mf",
                    "STOR /cache/second.gcode.3mf",
                    "MKD /cache",
                    "STOR /sdcard/second.gcode.3mf",
                    "STOR /usb/second.gcode.3mf",
                ),
                storage.ops
            )

            // Subsequent upload uses the newly remembered "/usb".
            storage.ops.clear()
            assertEquals("file:///usb/third.gcode.3mf", printer.upload("third.gcode.3mf", byteArrayOf(3)))
            assertEquals(listOf("STOR /usb/third.gcode.3mf"), storage.ops)
        } finally { printer.stop() }
    }

    @Test fun allAttemptsFailingReportsEveryPathAndReplyAndLogsToDiagnostics() = runBlocking<Unit> {
        val storage = FakeStorage(mutableSetOf())
        val printer = DirectPrinter(p2s("P2S-RO"), storageFactory = { storage })
        try {
            val error = assertFailsWith<ApiException> { printer.upload("model.gcode.3mf", byteArrayOf(1)) }
            val message = error.message!!
            for (expected in listOf(
                "STOR /cache/model.gcode.3mf -> 553 Could not create file.",
                "MKD /cache -> 550 Create directory operation failed.",
                "STOR /model.gcode.3mf -> 553 Could not create file.",
                "STOR /sdcard/model.gcode.3mf -> 553 Could not create file.",
                "STOR /usb/model.gcode.3mf -> 553 Could not create file.",
            )) {
                assertTrue(expected in message, "Missing '$expected' in: $message")
            }
            val log = AppLog.snapshot().filter { "PandyFtp" in it }.joinToString("\n")
            assertTrue("upload STOR /cache -> 553 Could not create file." in log, log)
            assertTrue("upload MKD /cache -> 550 Create directory operation failed." in log, log)
            assertTrue("upload STOR / -> 553 Could not create file." in log, log)
            assertTrue("upload STOR /sdcard -> 553 Could not create file." in log, log)
            assertTrue("upload STOR /usb -> 553 Could not create file." in log, log)
        } finally { printer.stop() }
    }

    @Test fun nonPathErrorsFailFastWithoutTryingFallbackRoots() = runBlocking<Unit> {
        for (code in listOf(530, 522, 552, 421)) {
            val storage = FakeStorage(failWriteWith = { PrinterStorageException(code, "Fatal error $code") })
            val err = assertFailsWith<PrinterStorageException> {
                storage.uploadPrint("P2S-ERR-$code", "model.gcode.3mf", byteArrayOf(1))
            }
            assertEquals(code, err.code)
            assertEquals(listOf("STOR /cache/model.gcode.3mf"), storage.ops)
        }

        // Auth/TLS errors during MKD /cache also rethrow immediately.
        val mkdirAuthFail = FakeStorage(
            writableDirs = mutableSetOf(),
            mkdirResult = { throw PrinterStorageException(530, "Login incorrect") }
        )
        assertEquals(530, assertFailsWith<PrinterStorageException> {
            mkdirAuthFail.uploadPrint("P2S-MKD-530", "model.gcode.3mf", byteArrayOf(1))
        }.code)
        assertEquals(listOf("STOR /cache/model.gcode.3mf", "MKD /cache"), mkdirAuthFail.ops)
    }

    @Test fun storageWithoutMkdirOverrideStillFallsBackToAlternativeRoots() = runBlocking<Unit> {
        val writes = mutableListOf<String>()
        val storage = object : PrinterStorage {
            override suspend fun list(dir: String) = emptyList<FileEntry>()
            override suspend fun read(path: String, offset: Long, length: Int) = byteArrayOf()
            override suspend fun write(path: String, data: ByteArray, progress: (Float) -> Unit) {
                writes += path
                if (path.startsWith("/cache/")) throw PrinterStorageException(553, "Could not create file.")
            }
        }
        assertEquals("model.gcode.3mf", storage.uploadPrint("P2S-NOMKD", "model.gcode.3mf", byteArrayOf(1)))
        assertEquals(listOf("/cache/model.gcode.3mf", "/model.gcode.3mf"), writes)
    }

    @Test fun slicerClientReturnsFallbackPathWhereFileLanded() = runBlocking<Unit> {
        val storage = FakeStorage(mutableSetOf("/"))
        HttpClient(MockEngine {
            respond(
                byteArrayOf(1, 2, 3),
                headers = headersOf("Content-Disposition" to listOf("attachment; filename=\"result.gcode.3mf\""))
            )
        }).use { http ->
            val client = SlicerClient("slicer.local", null, http = http, storageFactory = { storage })
            val (path, _) = client.sliceAndUpload(byteArrayOf(9), 1, "model.3mf", p2s("P2S-SLICER"))
            assertEquals("result.gcode.3mf", path)
            assertContentEquals(byteArrayOf(1, 2, 3), storage.files["/result.gcode.3mf"])
        }
    }

    @Test fun projectFileUrlHandlesAllRootsAndExplicitSchemes() {
        assertEquals("file:///sdcard/cache/a.3mf", projectFileUrl("cache/a.3mf"))
        assertEquals("file:///sdcard/cache/a.3mf", projectFileUrl("/cache/a.3mf"))
        assertEquals("file:///sdcard/a.3mf", projectFileUrl("a.3mf"))
        assertEquals("file:///sdcard/a.3mf", projectFileUrl("/a.3mf"))
        assertEquals("file:///sdcard/a.3mf", projectFileUrl("sdcard/a.3mf"))
        assertEquals("file:///sdcard/a.3mf", projectFileUrl("/sdcard/a.3mf"))
        assertEquals("file:///usb/a.3mf", projectFileUrl("usb/a.3mf"))
        assertEquals("file:///usb/a.3mf", projectFileUrl("/usb/a.3mf"))
        assertEquals("file:///usb/a.3mf", projectFileUrl("file:///usb/a.3mf"))
        assertEquals("ftp:///cache/a.3mf", projectFileUrl("ftp:///cache/a.3mf"))
        assertEquals("https://files.example/a.3mf", projectFileUrl("https://files.example/a.3mf"))
    }

    @Test fun uploadPrintRejectsInvalidFileNames() = runBlocking<Unit> {
        val storage = FakeStorage(mutableSetOf("/cache"))
        for (bad in listOf("", "  ", "sub/a.3mf", "sub\\a.3mf", "a.3mf\r\nDELE /x", "a.3mf\nb")) {
            assertFailsWith<IllegalArgumentException> { storage.uploadPrint("P2S-BAD", bad, byteArrayOf(1)) }
        }
        assertTrue(storage.ops.isEmpty())
    }

    @Test fun diagnosticsSanitizesEchoedPathsFilenamesAndPasvAddresses() = runBlocking<Unit> {
        assertEquals(
            "Could not create <path>",
            sanitizeFtpReply("STOR /cache/private-part.gcode.3mf", "553 Could not create /cache/private-part.gcode.3mf")
        )
        assertEquals(
            "Cannot write <file>",
            sanitizeFtpReply("STOR /cache/private-part.gcode.3mf", "553 Cannot write private-part.gcode.3mf")
        )
        assertEquals(
            "Entering Passive Mode .",
            sanitizeFtpReply("PASV", "227 Entering Passive Mode (192,0,2,50,195,80).")
        )
        val storage = FakeStorage(
            writableDirs = mutableSetOf("/"),
            failWriteWith = { path ->
                if (path.startsWith("/cache/")) PrinterStorageException(553, "Cannot create $path") else null
            }
        )
        assertEquals("private-part.gcode.3mf", storage.uploadPrint("P2S-LOG", "private-part.gcode.3mf", byteArrayOf(1)))
        val log = AppLog.snapshot().filter { "PandyFtp" in it }.joinToString("\n")
        assertFalse("private-part" in log, log)
        assertTrue("upload STOR /cache -> 553 Cannot create <path>" in log, log)
    }
}

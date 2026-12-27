package io.github.gccammelli.pandy

import java.net.InetAddress
import java.net.SocketException
import java.security.KeyStore
import java.util.concurrent.ConcurrentLinkedQueue
import javax.net.ssl.*
import kotlin.concurrent.thread
import kotlin.test.*
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner

/** A real, loopback-only TLS control/data peer; no printer or network credentials are used. */
@RunWith(RobolectricTestRunner::class)
class FtpsStorageTest {
    private class Peer(
        val payload: ByteArray = "printer file contents".toByteArray(),
        val completion: Int = 226,
        val passwordAccepted: Boolean = true,
        val rejectTransfer: Boolean = false,
        val hangUpAfterGreeting: Boolean = false,
        val blankDenial: Boolean = false,
        /** Control connections served one after another, as the app opens one per operation. */
        val connections: Int = 1,
        /**
         * Like a P2S: a control connection's TLS session ends with it, so the next control connection never resumes an
         * earlier one and gets a new session.
         */
        val neverResumesControl: Boolean = false,
        val storRefusal: ((String) -> String?)? = null,
        val storCompletion: ((String) -> Int)? = null,
        val onMkd: ((String) -> String)? = null,
        /** A port to name for the data connection instead of the peer's own, and what to do once it is named. */
        val portOverride: Int? = null,
        val onPasv: () -> Unit = {},
    ) : AutoCloseable {
        val commands = ConcurrentLinkedQueue<String>()
        val failures = ConcurrentLinkedQueue<Throwable>()
        var uploaded = byteArrayOf()
        /** Data connections refused because they didn't resume their control connection's TLS session. */
        @Volatile var reuseRefused = 0
        /** After a refused transfer: whether the client closed the data connection it had opened (null: not checked). */
        @Volatile var dataClosedAfterRefusal: Boolean? = null
        private val context = testTlsContext()
        private val server = listen()
        val port: Int get() = server.localPort
        val factory: SSLSocketFactory get() = context.socketFactory
        @Volatile private var closing = false
        private fun listen() = (context.serverSocketFactory.createServerSocket(0, 1, InetAddress.getLoopbackAddress()) as SSLServerSocket).apply {
            enabledProtocols = arrayOf("TLSv1.2"); soTimeout = 5000
        }
        private val worker = thread(isDaemon = true, name = "test-ftps-peer") {
            try { repeat(connections) {
                (server.accept() as SSLSocket).use { socket ->
                    socket.soTimeout = 5000
                    val input = socket.inputStream.bufferedReader()
                    val output = socket.outputStream.bufferedWriter()
                    fun reply(line: String) { output.write("$line\r\n"); output.flush() }
                    var data: SSLServerSocket? = null
                    var offset = 0
                    reply("220-Test file server"); reply("220 Ready")
                    if (hangUpAfterGreeting) { input.readLine(); return@use } // takes the first command, then hangs up without answering
                    try {
                        while (true) {
                            val command = input.readLine() ?: break
                            commands.add(command)
                            when (command.substringBefore(' ')) {
                                "USER" -> reply("331 Password required")
                                "PASS" -> reply(if (passwordAccepted) "230 Welcome" else if (blankDenial) "530 " else "530 Access denied")
                                "PBSZ", "PROT", "TYPE" -> reply("200 OK")
                                "PASV" -> {
                                    data = listen()
                                    val p = portOverride ?: data.localPort
                                    reply("227 Entering passive mode (127,0,0,1,${p / 256},${p % 256})"); onPasv()
                                }
                                "REST" -> { offset = command.substringAfter(' ').toInt(); reply("350 Restart accepted") }
                                "LIST", "RETR", "STOR" -> {
                                    val refusal = if (rejectTransfer) "550 File unavailable"
                                        else if (command.startsWith("STOR ")) storRefusal?.invoke(command.substringAfter(' ')) else null
                                    if (refusal != null) {
                                        reply(refusal)
                                        (data!!.accept() as SSLSocket).use { unused ->
                                            unused.soTimeout = 2000
                                            dataClosedAfterRefusal = try { unused.inputStream.read(); true }
                                                catch (e: java.net.SocketTimeoutException) { false } catch (e: java.io.IOException) { true }
                                        }
                                        data.close(); data = null
                                        continue
                                    }
                                    reply("150 Opening protected data connection")
                                    val resumed = (data!!.accept() as SSLSocket).use { transfer ->
                                        transfer.soTimeout = 5000
                                        transfer.startHandshake()
                                        // The printer's FTP server only accepts a data connection that resumes this control connection's session.
                                        if (!transfer.session.id.contentEquals(socket.session.id)) return@use false
                                        when (command.substringBefore(' ')) {
                                            "LIST" -> transfer.outputStream.write((
                                                "drwxr-xr-x 1 printer printer 0 Jan 01 2025 cache\r\n" +
                                                "-rw-r--r-- 1 printer printer 42 Jan 02 2025 model.3mf\r\n" +
                                                "invalid listing line\r\n").toByteArray())
                                            "RETR" -> transfer.outputStream.write(payload.copyOfRange(offset, payload.size))
                                            "STOR" -> uploaded = transfer.inputStream.readBytes()
                                        }
                                        true
                                    }
                                    data.close(); data = null
                                    val replyCode = if (command.startsWith("STOR ")) storCompletion?.invoke(command.substringAfter(' ')) ?: completion else completion
                                    if (resumed) reply("$replyCode Transfer finished")
                                    else { reuseRefused++; reply("522 SSL connection failed: session reuse required") }
                                }
                                "MKD" -> reply(onMkd?.invoke(command.substringAfter(' ')) ?: "257 \"${command.substringAfter(' ')}\" created")
                                "DELE" -> reply(if (command.contains("missing")) "550 No such file" else "250 Deleted")
                                "QUIT" -> break
                                else -> error("Unexpected command: $command")
                            }
                        }
                    } finally { data?.close(); if (neverResumesControl) socket.session.invalidate() }
                }
            } } catch (error: Throwable) {
                if (!(closing && error is SocketException)) failures.add(error)
            }
        }
        fun storage() = FtpsStorage(LanConfig("127.0.0.1", "TEST-$port", "test-access-code", "X1C"), { factory }, port)
        override fun close() {
            closing = true; server.close(); worker.join(6000)
            check(!worker.isAlive) { "FTPS test peer did not stop" }
            failures.firstOrNull()?.let { throw AssertionError("FTPS test peer failed", it) }
        }
    }

    /** A read can be given up between the printer's answer with the port and the connection to it: that one must not be waited for either. */
    @Test fun aSocketOpenedAfterTheCutIsClosedToo() {
        java.net.ServerSocket(0, 1, InetAddress.getLoopbackAddress()).use { peer ->
            val before = java.net.Socket(InetAddress.getLoopbackAddress(), peer.localPort); val sockets = Sockets()
            sockets.add(before); assertFalse(before.isClosed)
            sockets.cut(); assertTrue(before.isClosed)
            val late = java.net.Socket(); sockets.add(late); assertTrue(late.isClosed)
            assertFailsWith<SocketException> { late.connect(java.net.InetSocketAddress(InetAddress.getLoopbackAddress(), peer.localPort), 10_000) }
        }
    }

    @Test fun aReadGivenUpWhenThePrinterNamesThePortEndsAtOnce() = runBlocking<Unit> {
        val opened = java.util.concurrent.atomic.AtomicInteger(); val named = kotlinx.coroutines.CompletableDeferred<Unit>()
        // The printer names a port where nothing answers: its queue is full, so the connection would wait for ten seconds.
        val silent = java.net.ServerSocket(0, 1, InetAddress.getLoopbackAddress()); val queued = List(2) { runCatching { java.net.Socket().apply { connect(silent.localSocketAddress, 300) } } }
        Peer(portOverride = silent.localPort, onPasv = { opened.incrementAndGet(); named.complete(Unit) }).use { peer ->
            val job = launch(kotlinx.coroutines.Dispatchers.IO) { peer.storage().list("/") }
            named.await(); kotlinx.coroutines.delay(300); val began = System.currentTimeMillis()
            job.cancel(); job.join(); assertTrue(System.currentTimeMillis() - began < 3_000, "${System.currentTimeMillis() - began} ms"); assertEquals(1, opened.get())
        }
        queued.forEach { it.getOrNull()?.close() }; silent.close()
    }

    @Test fun aReadNobodyWaitsForIsCutOffAtOnce() = runBlocking<Unit> {
        java.net.ServerSocket(0, 1, InetAddress.getLoopbackAddress()).use { silent ->
            val accepted = kotlinx.coroutines.CompletableDeferred<java.net.Socket>()
            thread(isDaemon = true) { runCatching { accepted.complete(silent.accept()) } }
            val storage = FtpsStorage(LanConfig("127.0.0.1", "TEST-CUT", "test-access-code", "X1C"), { testTlsContext().socketFactory }, silent.localPort, handshakeMs = 20_000)
            val job = launch(kotlinx.coroutines.Dispatchers.IO) { storage.list("/") }
            val peer = accepted.await(); val began = System.currentTimeMillis()
            job.cancel(); job.join()
            assertTrue(System.currentTimeMillis() - began < 5_000); assertTrue(job.isCancelled)
            peer.soTimeout = 3000
            assertTrue(runCatching { peer.getInputStream().let { while (it.read() >= 0) {} }; true }.getOrDefault(false))
        }
    }

    @Test fun aPrinterThatAcceptsTheConnectionButNeverAnswersGivesAClearErrorAndFreesTheSocket() = runBlocking<Unit> {
        java.net.ServerSocket(0, 1, InetAddress.getLoopbackAddress()).use { silent ->
            val accepted = java.util.concurrent.atomic.AtomicReference<java.net.Socket>()
            thread(isDaemon = true) { runCatching { accepted.set(silent.accept()) } }
            val storage = FtpsStorage(LanConfig("127.0.0.1", "TEST-SILENT", "test-access-code", "X1C"), { testTlsContext().socketFactory }, silent.localPort, handshakeMs = 500)
            val e = assertFailsWith<ApiException> { storage.list("/") }
            assertEquals(FTPS_UNAVAILABLE, e.message)
            assertTrue(AppLog.snapshot().any { "control connection failed" in it })
            // Our side closed the connection: the peer sees the end of the stream instead of a half-open slot.
            val peer = accepted.get()
            peer.soTimeout = 3000
            assertTrue(runCatching { peer.getInputStream().let { while (it.read() >= 0) {} } ; true }.getOrDefault(false))
            peer.close()
        }
    }

    @Test fun listsFilesUsingProtectedPassiveDataAndMultilineGreeting() = runBlocking {
        Peer().use { peer ->
            val files = peer.storage().list("/")
            assertEquals(listOf("cache", "model.3mf"), files.map { it.name })
            assertTrue(files[0].dir); assertEquals(42L, files[1].size)
            assertTrue(peer.commands.containsAll(listOf("USER bblp", "PASS test-access-code", "PBSZ 0", "PROT P", "TYPE I", "LIST /")))
            val log = AppLog.snapshot().filter { "PandyFtp" in it }.joinToString("\n")
            assertTrue("control TLS" in log && "data TLS" in log && "LIST -> " in log, log)
            assertTrue("test-access-code" !in log && "127,0,0,1" !in log, log)
        }
    }

    @Test fun readsFullFileAndPartialRangeAcceptingEarlyTransferCompletion() = runBlocking {
        Peer().use { peer -> assertContentEquals(peer.payload, peer.storage().read("/model.3mf", 0, -1)) }
        Peer(completion = 426).use { peer ->
            assertContentEquals(peer.payload.copyOfRange(3, 8), peer.storage().read("/model.3mf", 3, 5))
            assertTrue(peer.commands.contains("REST 3"))
        }
        Peer().use { peer -> assertContentEquals(byteArrayOf(), peer.storage().read("/empty", 0, 0)) }
    }

    @Test fun uploadsInChunksReportingProgressAndChecksFinalReply() = runBlocking {
        val payload = ByteArray(600_000) { (it % 251).toByte() }
        Peer().use { peer ->
            val progress = mutableListOf<Float>()
            peer.storage().write("/new.3mf", payload) { progress += it }
            assertContentEquals(payload, peer.uploaded)
            assertEquals(3, progress.size); assertEquals(1f, progress.last())
            assertTrue(progress.zipWithNext().all { (a, b) -> a < b })
        }
        Peer(completion = 451).use { peer ->
            val error = assertFailsWith<ApiException> { peer.storage().write("/full", byteArrayOf(1)) {} }
            assertTrue(error.message!!.contains("Transfer finished"))
        }
        // Empty payload still reports completion progress (1f).
        Peer().use { peer ->
            val progress = mutableListOf<Float>()
            peer.storage().write("/empty.3mf", byteArrayOf()) { progress += it }
            assertContentEquals(byteArrayOf(), peer.uploaded)
            assertEquals(listOf(1f), progress)
        }
        // Unexpected completion reply codes (< 200) are rejected as ApiException; 550 is reported as PrinterStorageException.
        Peer(completion = 150).use { peer ->
            val error = assertFailsWith<ApiException> { peer.storage().write("/weird.3mf", byteArrayOf(1)) {} }
            assertTrue(error.message!!.contains("Transfer finished"))
        }
        Peer(completion = 550).use { peer ->
            assertEquals(550, assertFailsWith<PrinterStorageException> { peer.storage().write("/denied.3mf", byteArrayOf(1)) {} }.code)
        }
    }

    @Test fun deletesAFileAndReportsARefusal() = runBlocking {
        Peer().use { peer ->
            peer.storage().delete("/cache/old.3mf")
            assertTrue(peer.commands.contains("DELE /cache/old.3mf"))
        }
        Peer().use { peer ->
            assertEquals(550, assertFailsWith<PrinterStorageException> { peer.storage().delete("/cache/missing.3mf") }.code)
        }
    }

    @Test fun deleteRefusesFileNamesThatCouldSmuggleAnotherCommand() = runBlocking {
        Peer().use { peer ->
            assertFailsWith<IllegalArgumentException> { peer.storage().delete("/cache/a.3mf\r\nDELE /cache/b.3mf") }
            assertFailsWith<IllegalArgumentException> { peer.storage().delete("/cache/a.3mf\nDELE /cache/b.3mf") }
            assertFalse(peer.commands.any { it.startsWith("DELE") })
        }
    }

    @Test fun mkdirCreatesFoldersRejectsCommandSmugglingAndSupports553FallbackOverRealFtps() = runBlocking {
        UploadRootCache.clearAll()
        AppLog.clear()
        // Rejects control-character injection before opening a connection.
        Peer().use { peer ->
            assertFailsWith<IllegalArgumentException> { peer.storage().mkdir("/cache\r\nDELE /x") }
            assertFailsWith<IllegalArgumentException> { peer.storage().mkdir("/cache\nDELE /x") }
            assertFailsWith<IllegalArgumentException> { peer.storage().write("/cache/a.3mf\r\nDELE /x", byteArrayOf(1)) }
            assertFailsWith<IllegalArgumentException> { peer.storage().write("/cache/a.3mf\nDELE /x", byteArrayOf(1)) }
            assertFalse(peer.commands.any { it.startsWith("MKD") || it.startsWith("STOR") })
        }
        // Session.cmd also rejects control characters before writing them on the control socket.
        Peer(connections = 2).use { peer ->
            val badCr = FtpsStorage(LanConfig("127.0.0.1", "P2S-CR-${peer.port}", "bad\r\ncode", "P2S"), { peer.factory }, peer.port)
            val badLf = FtpsStorage(LanConfig("127.0.0.1", "P2S-LF-${peer.port}", "bad\ncode", "P2S"), { peer.factory }, peer.port)
            assertEquals("Invalid FTP command", assertFailsWith<IllegalArgumentException> { badCr.list("/") }.message)
            assertEquals("Invalid FTP command", assertFailsWith<IllegalArgumentException> { badLf.list("/") }.message)
            assertFalse(peer.commands.any { it.startsWith("PASS") })
        }
        // Successful MKD over real FTPS creates the directory and returns cleanly.
        Peer().use { peer ->
            peer.storage().mkdir("/cache")
            assertTrue(peer.commands.contains("MKD /cache"))
        }
        // P2S simulation: /cache returns 553, MKD /cache returns 550, fallback to / succeeds.
        Peer(
            connections = 3,
            neverResumesControl = true,
            storRefusal = { path -> if (path.startsWith("/cache/")) "553 Could not create file." else null },
            onMkd = { "550 Create directory operation failed." },
        ).use { peer ->
            val storage = FtpsStorage(LanConfig("127.0.0.1", "P2S-FTPS-${peer.port}", "test-access-code", "P2S"), { testTlsContext().socketFactory }, peer.port)
            val landed = storage.uploadPrint("P2S-FTPS-${peer.port}", "part.gcode.3mf", byteArrayOf(10, 20, 30))
            assertEquals("part.gcode.3mf", landed)
            assertContentEquals(byteArrayOf(10, 20, 30), peer.uploaded)
            assertTrue(peer.commands.contains("STOR /cache/part.gcode.3mf"))
            assertTrue(peer.commands.contains("MKD /cache"))
            assertTrue(peer.commands.contains("STOR /part.gcode.3mf"))
            val log = AppLog.snapshot().filter { "PandyFtp" in it }.joinToString("\n")
            assertTrue("STOR -> 553 Could not create file." in log, log)
            assertTrue("MKD -> 550 Create directory operation failed." in log, log)
            assertTrue("STOR complete -> 226" in log, log)
            assertTrue("test-access-code" !in log, log)
        }
        // Post-transfer 553 completion refusal also triggers fallback on Android.
        Peer(
            connections = 3,
            neverResumesControl = true,
            storCompletion = { path -> if (path.startsWith("/cache/")) 553 else 226 },
            onMkd = { "550 Create directory operation failed." },
        ).use { peer ->
            val storage = FtpsStorage(LanConfig("127.0.0.1", "P2S-POST-${peer.port}", "test-access-code", "P2S"), { testTlsContext().socketFactory }, peer.port)
            val landed = storage.uploadPrint("P2S-POST-${peer.port}", "post.gcode.3mf", byteArrayOf(1, 2))
            assertEquals("post.gcode.3mf", landed)
            assertContentEquals(byteArrayOf(1, 2), peer.uploaded)
            assertTrue(peer.commands.contains("STOR /post.gcode.3mf"))
        }
    }

    @Test fun authenticationListingAndTransferFailuresAreReported() = runBlocking {
        Peer(passwordAccepted = false).use { peer ->
            assertEquals(530, assertFailsWith<PrinterStorageException> { peer.storage().list("/") }.code)
            assertFalse(peer.commands.contains("PASV"))
        }
        Peer(completion = 451).use { peer ->
            assertEquals(451, assertFailsWith<PrinterStorageException> { peer.storage().list("/") }.code)
        }
        Peer(rejectTransfer = true).use { peer ->
            assertEquals(550, assertFailsWith<PrinterStorageException> { peer.storage().read("/missing", 0, -1) }.code)
            peer.close()
            assertEquals(true, peer.dataClosedAfterRefusal, "the refused transfer's data connection stays open")
            assertTrue(AppLog.snapshot().any { "data connection failed" in it })
            assertTrue(AppLog.snapshot().any { "failed: PrinterStorageException" in it })
        }
    }

    @Test fun dataConnectionsResumeTheirOwnControlSessionWhenThePrinterNeverResumesTheControlConnection() = runBlocking {
        // Issue #47 (P2S): every control connection gets a new TLS session. A client session cache kept across operations
        // offers the data connection the oldest session cached for ip:990, which the printer refuses with 522 from the
        // second operation on. A fresh client context per operation makes the data connection resume the control session.
        Peer(connections = 3, neverResumesControl = true).use { peer ->
            val storage = FtpsStorage(LanConfig("127.0.0.1", "TEST-${peer.port}", "test-access-code", "P2S"), { testTlsContext().socketFactory }, peer.port)
            repeat(3) { assertEquals(listOf("cache", "model.3mf"), storage.list("/").map { it.name }) }
            assertEquals(0, peer.reuseRefused)
        }
        // A printer that does resume control sessions (X1C) keeps working with a fresh context per operation.
        Peer(connections = 3).use { peer ->
            val storage = FtpsStorage(LanConfig("127.0.0.1", "TEST-${peer.port}", "test-access-code", "X1C"), { testTlsContext().socketFactory }, peer.port)
            repeat(3) { assertEquals(listOf("cache", "model.3mf"), storage.list("/").map { it.name }) }
            assertEquals(0, peer.reuseRefused)
        }
    }

    @Test fun aSessionCacheKeptAcrossOperationsOffersAStaleSessionToTheDataConnection() = runBlocking {
        // Documents the #47 root cause on the platform's own TLS stack: what Pandy did before (one client context per printer).
        val kept = testTlsContext()
        Peer(connections = 2, neverResumesControl = true).use { peer ->
            val storage = FtpsStorage(LanConfig("127.0.0.1", "TEST-${peer.port}", "test-access-code", "P2S"), { kept.socketFactory }, peer.port)
            storage.list("/")
            assertEquals(522, assertFailsWith<PrinterStorageException> { storage.list("/") }.code)
            assertEquals(1, peer.reuseRefused)
        }
    }

    @Test fun ftpGetsAFreshTlsContextForEachOperation() = runBlocking {
        @Suppress("UNCHECKED_CAST")
        val provider = Class.forName("org.jetbrains.compose.resources.AndroidContextProvider") as Class<android.content.ContentProvider>
        org.robolectric.Robolectric.buildContentProvider(provider).create()
        val first = BambuTls.ftpFactory("COVERAGE-TEST-ONLY")
        assertNotSame(first, BambuTls.ftpFactory("COVERAGE-TEST-ONLY"))
        assertNotSame(first, BambuTls.factory("COVERAGE-TEST-ONLY"))
        // MQTT and the camera keep their one context per printer.
        assertSame(BambuTls.factory("COVERAGE-TEST-ONLY"), BambuTls.factory("COVERAGE-TEST-ONLY"))
    }

    @Test fun aServerThatHangsUpOrDeniesWithoutDetailGetsAClearError() = runBlocking {
        Peer(hangUpAfterGreeting = true).use { peer ->
            assertEquals("The printer closed the file connection", assertFailsWith<ApiException> { peer.storage().list("/") }.message)
        }
        Peer(passwordAccepted = false, blankDenial = true).use { peer ->
            assertTrue(assertFailsWith<PrinterStorageException> { peer.storage().list("/") }.message!!.endsWith("PASS failed"))
        }
    }
}

// Generate a disposable identity instead of publishing a private key, even a test key.
private val loopbackIdentity: KeyStore by lazy {
    val directory = java.nio.file.Files.createTempDirectory("pandy-tls-")
    val path = directory.resolve("identity.p12")
    try {
        val process = ProcessBuilder(
            java.io.File(System.getProperty("java.home"), "bin/keytool").path,
            "-genkeypair", "-alias", "test-peer", "-keyalg", "RSA", "-keysize", "2048",
            "-dname", "CN=pandy-test", "-validity", "365", "-storetype", "PKCS12",
            "-keystore", path.toString(), "-storepass", "test-only", "-keypass", "test-only", "-noprompt",
        ).redirectErrorStream(true).start()
        check(process.waitFor(30, java.util.concurrent.TimeUnit.SECONDS)) {
            process.destroyForcibly()
            "Timed out creating the loopback TLS identity"
        }
        check(process.exitValue() == 0) { process.inputStream.bufferedReader().readText() }
        KeyStore.getInstance("PKCS12").apply {
            java.nio.file.Files.newInputStream(path).use { load(it, "test-only".toCharArray()) }
        }
    } finally {
        java.nio.file.Files.deleteIfExists(path)
        java.nio.file.Files.deleteIfExists(directory)
    }
}

internal fun testKeyStore(): KeyStore = loopbackIdentity

internal fun testTlsContext(): SSLContext = SSLContext.getInstance("TLSv1.2").apply {
    val store = testKeyStore()
    val keys = KeyManagerFactory.getInstance(KeyManagerFactory.getDefaultAlgorithm()).apply { init(store, "test-only".toCharArray()) }
    val trust = TrustManagerFactory.getInstance(TrustManagerFactory.getDefaultAlgorithm()).apply { init(store) }
    init(keys.keyManagers, trust.trustManagers, null)
}

package io.github.gccammelli.pandy

import java.io.DataInputStream
import java.net.InetAddress
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.concurrent.ConcurrentLinkedQueue
import javax.net.ssl.SSLServerSocket
import javax.net.ssl.SSLSocket
import kotlin.concurrent.thread
import kotlin.test.*
import kotlinx.coroutines.*
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner

@RunWith(RobolectricTestRunner::class)
class LanTransportTest {
    private val config = LanConfig("127.0.0.1", "TEST-PRINTER", "test-access-code", "P1S")
    private class Peer(connections: Int = 1, block: (SSLSocket) -> Unit) : AutoCloseable {
        val context = testTlsContext()
        private val listener = (context.serverSocketFactory.createServerSocket(0, 1, InetAddress.getLoopbackAddress()) as SSLServerSocket).apply { soTimeout = 5000 }
        val port get() = listener.localPort
        private val failures = ConcurrentLinkedQueue<Throwable>()
        private val worker = thread(isDaemon = true, name = "test-printer-tls") {
            try { repeat(connections) { (listener.accept() as SSLSocket).use { it.soTimeout = 5000; block(it) } } }
            catch (error: Throwable) { failures.add(error) }
        }
        override fun close() {
            listener.close(); worker.join(6000)
            check(!worker.isAlive) { "Test peer did not stop" }
            failures.firstOrNull()?.let { throw AssertionError("Test peer failed", it) }
        }
    }

    private fun DataInputStream.packet(): Pair<Int, ByteArray> {
        val type = readUnsignedByte()
        var length = 0; var multiplier = 1
        do { val b = readUnsignedByte(); length += (b and 127) * multiplier; multiplier *= 128 } while (b and 128 != 0)
        return type to ByteArray(length).also { readFully(it) }
    }

    @Test fun mqttAuthenticatesSubscribesReceivesAndPublishesWithoutAPrinter() = runBlocking<Unit> {
        val published = CompletableDeferred<String>()
        val sent = java.util.concurrent.CountDownLatch(1)
        val peer = Peer { socket ->
            val input = DataInputStream(socket.inputStream)
            val output = socket.outputStream
            val connect = input.packet()
            assertEquals(0x10, connect.first)
            assertTrue(String(connect.second).contains("bblp"))
            assertTrue(String(connect.second).contains(config.code))
            output.write(byteArrayOf(0x20, 2, 0, 0)); output.flush()
            val subscribe = input.packet()
            assertEquals(0x82, subscribe.first)
            assertTrue(String(subscribe.second).contains("device/${config.serial}/report"))
            output.write(byteArrayOf(0x90.toByte(), 3, subscribe.second[0], subscribe.second[1], 0)); output.flush()
            val topic = "device/${config.serial}/report".toByteArray()
            val message = "{\"print\":{\"gcode_state\":\"IDLE\"}}".toByteArray()
            val bytes = byteArrayOf((topic.size shr 8).toByte(), topic.size.toByte()) + topic + message
            output.write(byteArrayOf(0x30, bytes.size.toByte()) + bytes); output.flush()
            val publish = input.packet()
            assertEquals(0x30, publish.first)
            val topicSize = ((publish.second[0].toInt() and 255) shl 8) + (publish.second[1].toInt() and 255)
            assertEquals("device/${config.serial}/request", String(publish.second, 2, topicSize))
            published.complete(String(publish.second, 2 + topicSize, publish.second.size - 2 - topicSize))
            sent.await(5, java.util.concurrent.TimeUnit.SECONDS) // closing during the send is the next test
        }
        peer.use {
            val link = PahoLink(config, { peer.context.socketFactory }, peer.port)
            val connected = CompletableDeferred<Unit>(); val received = CompletableDeferred<String>()
            val run = launch(Dispatchers.Default) { link.run({ connected.complete(Unit) }, { received.complete(it) }) }
            try {
                withTimeout(5000) { connected.await() }
                assertTrue(withTimeout(5000) { received.await() }.contains("IDLE"))
                link.publish("{\"test\":true}")
                sent.countDown()
                assertEquals("{\"test\":true}", withTimeout(5000) { published.await() })
                withTimeout(5000) { run.join() } // Peer disconnect is delivered through connectionLost.
                assertFailsWith<ApiException> { link.publish("disconnected") }
            } finally { run.cancelAndJoin(); link.close() }
        }
    }

    /** The printer closing right after a message arrives sometimes left the sender waiting forever (about one time in seven). */
    @Test fun aPrinterThatClosesDuringASendNeverLeavesTheSenderWaiting() {
        repeat(40) { round ->
            Peer { socket ->
                val input = DataInputStream(socket.inputStream); val output = socket.outputStream
                input.packet(); output.write(byteArrayOf(0x20, 2, 0, 0)); output.flush()
                val subscription = input.packet()
                output.write(byteArrayOf(0x90.toByte(), 3, subscription.second[0], subscription.second[1], 0)); output.flush()
                input.packet()
            }.use { peer ->
                val link = PahoLink(config, { peer.context.socketFactory }, peer.port, publishWaitMs = 300)
                val connected = java.util.concurrent.CountDownLatch(1)
                val scope = CoroutineScope(Dispatchers.IO)
                scope.launch { link.run({ connected.countDown() }, {}) }
                try {
                    assertTrue(connected.await(5, java.util.concurrent.TimeUnit.SECONDS), "round $round connected")
                    var outcome: Result<Unit>? = null
                    val sender = thread(isDaemon = true) { outcome = runCatching { link.publish("{}") } }
                    sender.join(5000)
                    assertFalse(sender.isAlive, "round $round is still waiting")
                    outcome!!.onFailure { assertTrue(it is ApiException, "round $round: $it") }
                } finally { scope.cancel(); link.close() }
            }
        }
    }

    @Test fun aPrinterThatNeverAnswersTheSubscriptionFailsTheConnection() = runBlocking<Unit> {
        val over = java.util.concurrent.CountDownLatch(1)
        Peer { socket ->
            val input = DataInputStream(socket.inputStream)
            input.packet(); socket.outputStream.write(byteArrayOf(0x20, 2, 0, 0)); socket.outputStream.flush()
            assertEquals(0x82, input.packet().first, "asked for the reports"); over.await(20, java.util.concurrent.TimeUnit.SECONDS)
        }.use { peer ->
            val link = PahoLink(config, { peer.context.socketFactory }, peer.port, setupWaitMs = 3000)
            try { assertFailsWith<ApiException> { withTimeout(10_000) { link.run({ fail("not subscribed") }, {}) } } }
            finally { over.countDown(); link.close() }
        }
    }

    /** A printer that went silent (power cut, lost Wi-Fi) without closing the connection: [answers] says how far it still answered.
     * No closing thread may outlive the test, nor, unless a send is [stuck], the few seconds after closing. */
    private fun silentPrinter(answers: Int, stuck: Boolean = false, use: (PahoLink) -> Unit) {
        var port = 0
        val over = java.util.concurrent.CountDownLatch(1)
        Peer { socket ->
            val input = DataInputStream(socket.inputStream); val output = socket.outputStream
            input.packet()
            if (answers > 0) { output.write(byteArrayOf(0x20, 2, 0, 0)); output.flush() }
            if (answers > 1) {
                val subscription = input.packet()
                output.write(byteArrayOf(0x90.toByte(), 3, subscription.second[0], subscription.second[1], 0)); output.flush()
            }
            over.await(20, java.util.concurrent.TimeUnit.SECONDS)
        }.use { peer ->
            val link = PahoLink(config, { peer.context.socketFactory }, peer.port, publishWaitMs = 300, setupWaitMs = 3000)
            port = peer.port
            try { use(link); if (!stuck) noClosingThreadLeft(port) } finally { over.countDown() }
        }
        noClosingThreadLeft(port)
    }

    /** Waits for the closing threads of the connection to [port], which no other test uses. */
    private fun noClosingThreadLeft(port: Int) {
        val deadline = System.nanoTime() + 5_000_000_000
        fun left() = Thread.getAllStackTraces().keys.filter { it.name == "pandy-lan-close $port" && it.isAlive }
        while (left().isNotEmpty() && System.nanoTime() < deadline) Thread.sleep(20)
        assertEquals(emptyList(), left(), "a closing thread was left behind")
    }

    /** Runs [block] on its own thread, so one that never returns fails the test instead of hanging it. */
    private fun returnsWithin(ms: Long, what: String, block: () -> Unit) {
        var result: Result<Unit>? = null
        val t = thread(isDaemon = true) { result = runCatching(block) }
        t.join(ms); assertFalse(t.isAlive, "$what didn't return; it is at ${t.stackTrace.take(14).joinToString(" < ")}")
        result!!.getOrThrow() // a failed assertion in the block fails the test too
    }

    @Test fun closingReturnsWhenASilentPrinterKeepsTheConnectionOpen() {
        for ((answers, step) in listOf(0 to "connecting", 1 to "subscribing")) silentPrinter(answers) { link ->
            returnsWithin(10_000, "the failed attempt ($step)") { assertFailsWith<ApiException> { runBlocking { link.run({}, {}) } } }
            returnsWithin(6000, "close after $step") { link.close() }
        }
    }

    @Test fun closingOrStoppingASubscribedConnectionReturnsWhenThePrinterIsSilent() {
        for (stop in listOf(false, true)) silentPrinter(2) { link ->
            val connected = java.util.concurrent.CountDownLatch(1)
            val scope = CoroutineScope(Dispatchers.IO)
            val job = scope.launch { link.run({ connected.countDown() }, {}) }
            assertTrue(connected.await(5, java.util.concurrent.TimeUnit.SECONDS))
            if (stop) returnsWithin(6000, "stopping") { runBlocking { job.cancelAndJoin() } }
            returnsWithin(6000, "close") { link.close() }
            scope.cancel()
        }
    }

    @Test fun aLinkThatNeverRanTakesNoCommandsAndCanBeClosed() {
        val link = PahoLink(config)
        assertEquals("Not connected to the printer", assertFailsWith<ApiException> { link.publish("{}") }.message)
        returnsWithin(1000, "close") { link.close() }
    }

    @Test fun noCommandGoesOutWhileTheConnectionIsStillBeingSetUp() = silentPrinter(1) { link ->
        // The login is answered, the subscription isn't: the socket is connected until the setup gives up.
        val run = thread(isDaemon = true) { runCatching { runBlocking { link.run({ fail("not set up") }, {}) } } }
        while (run.isAlive) {
            assertEquals("Not connected to the printer", assertFailsWith<ApiException> { link.publish("{}") }.message)
            Thread.sleep(5)
        }
        returnsWithin(6000, "close") { link.close() }
    }

    /** Screens call stop(): it must not wait for the printer. The connection is closed right after, on another thread. */
    @Test fun stoppingADirectPrinterReturnsAtOnceAndStillClosesTheConnection() {
        val connected = java.util.concurrent.CountDownLatch(1); val stopped = java.util.concurrent.CountDownLatch(1)
        val closed = java.util.concurrent.CountDownLatch(1)
        Peer { socket ->
            val input = DataInputStream(socket.inputStream); val output = socket.outputStream
            input.packet(); output.write(byteArrayOf(0x20, 2, 0, 0)); output.flush()
            val subscription = input.packet()
            output.write(byteArrayOf(0x90.toByte(), 3, subscription.second[0], subscription.second[1], 0)); output.flush()
            input.packet(); input.packet() // the first requests
            connected.countDown()
            stopped.await(5, java.util.concurrent.TimeUnit.SECONDS)
            runCatching { while (input.read() >= 0) Unit }.onFailure { if (it is java.net.SocketTimeoutException) throw it }
            closed.countDown()
        }.use { peer ->
            val printer = DirectPrinter(config, linkFactory = { PahoLink(it, { peer.context.socketFactory }, peer.port) })
            val scope = CoroutineScope(Dispatchers.IO)
            scope.launch { runCatching { printer.printers() } }
            try {
                assertTrue(connected.await(5, java.util.concurrent.TimeUnit.SECONDS), "connected")
                val start = System.nanoTime(); printer.stop(); val ms = (System.nanoTime() - start) / 1_000_000
                stopped.countDown()
                assertTrue(ms < 300, "stop() took $ms ms")
                assertTrue(closed.await(5, java.util.concurrent.TimeUnit.SECONDS), "the connection was left open")
            } finally { stopped.countDown(); printer.stop(); scope.cancel() }
        }
    }

    @Test fun aSendThatNeverGetsThroughFailsAndEndsTheConnection() = silentPrinter(2, stuck = true) { link ->
        val connected = java.util.concurrent.CountDownLatch(1)
        var end: Result<Unit>? = null
        val run = thread(isDaemon = true) { end = runCatching { runBlocking { link.run({ connected.countDown() }, {}) } } }
        assertTrue(connected.await(5, java.util.concurrent.TimeUnit.SECONDS))
        // More than the network buffers take, so it stays stuck on a printer that doesn't read.
        returnsWithin(6000, "the send") { assertFailsWith<ApiException> { link.publish("x".repeat(20_000_000)) } }
        // The socket is still open here, but the connection isn't used again.
        assertEquals("Not connected to the printer", assertFailsWith<ApiException> { link.publish("{}") }.message)
        run.join(3000); assertFalse(run.isAlive, "the connection was kept")
        assertTrue(end!!.exceptionOrNull() is ApiException, "$end")
        returnsWithin(6000, "close") { link.close() }
    }

    /** The printer drops the connection while the first requests are sent: one failure or a plain end, never "Already resumed". */
    @Test fun aConnectionLostWhileItIsSetUpEndsOnce() = runBlocking<Unit> {
        Peer { socket ->
            val input = DataInputStream(socket.inputStream); val output = socket.outputStream
            input.packet(); output.write(byteArrayOf(0x20, 2, 0, 0)); output.flush()
            val subscription = input.packet()
            output.write(byteArrayOf(0x90.toByte(), 3, subscription.second[0], subscription.second[1], 0)); output.flush()
        }.use { peer ->
            val link = PahoLink(config, { peer.context.socketFactory }, peer.port, publishWaitMs = 300)
            try {
                // By then the loss has been reported, so the send below fails after it.
                val end = runCatching { withTimeout(5000) { link.run({ Thread.sleep(1000); link.publish("{}") }, {}) } }
                end.onFailure { assertTrue(it is ApiException, "$it") }
            } finally { link.close() }
        }
    }

    @Test fun closingAnActiveMqttConnectionDisconnectsAndStopsFurtherPublishing() = runBlocking<Unit> {
        val disconnected = CompletableDeferred<Unit>()
        Peer { socket ->
            val input = DataInputStream(socket.inputStream)
            val output = socket.outputStream
            assertEquals(0x10, input.packet().first)
            output.write(byteArrayOf(0x20, 2, 0, 0)); output.flush()
            val subscription = input.packet()
            output.write(byteArrayOf(0x90.toByte(), 3, subscription.second[0], subscription.second[1], 0)); output.flush()
            val goodbye = input.packet()
            assertEquals(0xe0, goodbye.first)
            assertTrue(goodbye.second.isEmpty())
            disconnected.complete(Unit)
        }.use { peer ->
            val link = PahoLink(config, { peer.context.socketFactory }, peer.port)
            val connected = CompletableDeferred<Unit>()
            val job = launch(Dispatchers.Default) { link.run({ connected.complete(Unit) }, {}) }
            try {
                withTimeout(5000) { connected.await() }
                withContext(Dispatchers.IO) { link.close() }
                withTimeout(5000) { disconnected.await() }
                assertFailsWith<ApiException> { link.publish("after closing") }
            } finally { job.cancelAndJoin(); link.close() }
        }
    }

    @Test fun mqttRejectedAccessCodeHasAnActionableError() = runBlocking<Unit> {
        Peer(connections = 2) { socket ->
            DataInputStream(socket.inputStream).packet()
            socket.outputStream.write(byteArrayOf(0x20, 2, 0, 5)); socket.outputStream.flush()
        }.use { peer ->
            val link = PahoLink(config, { peer.context.socketFactory }, peer.port)
            try {
                val error = assertFailsWith<ApiException> { withTimeout(5000) { link.run({}, {}) } }
                assertEquals("The printer refused the access code", error.message)
            } finally { link.close() }
        }
    }

    @Test fun cameraReadsLittleEndianFramesAndRejectsInvalidSizes() = runBlocking<Unit> {
        val frames = mutableListOf<ByteArray>()
        val image = byteArrayOf(0xff.toByte(), 0xd8.toByte(), 1, 2, 0xff.toByte(), 0xd9.toByte())
        Peer { socket ->
            val auth = ByteArray(80); DataInputStream(socket.inputStream).readFully(auth)
            assertEquals(0x40, ByteBuffer.wrap(auth).order(ByteOrder.LITTLE_ENDIAN).int)
            assertEquals("bblp", String(auth.copyOfRange(16, 48)).trimEnd('\u0000'))
            assertEquals(config.code, String(auth.copyOfRange(48, 80)).trimEnd('\u0000'))
            val output = socket.outputStream
            output.write(ByteBuffer.allocate(16).order(ByteOrder.LITTLE_ENDIAN).putInt(image.size).array())
            output.write(image)
            output.write(ByteBuffer.allocate(16).order(ByteOrder.LITTLE_ENDIAN).putInt(5_000_001).array())
            output.flush()
        }.use { peer ->
            val error = assertFailsWith<ApiException> {
                readLanJpegStream(config, peer.context.socketFactory, peer.port) { frames += it }
            }
            assertEquals("The camera sent something unexpected", error.message)
            assertContentEquals(image, frames.single())
        }
    }

    @Test fun otherMqttRefusalsAndUnreachablePrintersAreDescribedWithoutLeakingDetails() = runBlocking<Unit> {
        Peer(connections = 2) { socket ->
            DataInputStream(socket.inputStream).packet()
            socket.outputStream.write(byteArrayOf(0x20, 2, 0, 4)); socket.outputStream.flush() // bad user name or password
        }.use { peer ->
            val link = PahoLink(config, { peer.context.socketFactory }, peer.port)
            try {
                assertEquals("The printer refused the access code", assertFailsWith<ApiException> { withTimeout(5000) { link.run({}, {}) } }.message)
            } finally { link.close() }
        }
        val closed = java.net.ServerSocket(0).use { it.localPort } // nothing listens here
        val factory = testTlsContext().socketFactory
        val unreachable = PahoLink(config, { factory }, closed)
        try {
            val message = assertFailsWith<ApiException> { withTimeout(10_000) { unreachable.run({}, {}) } }.message!!
            assertTrue(message.isNotBlank() && !message.contains("access code"))
        } finally { unreachable.close() }
        assertEquals("Not connected to the printer", assertFailsWith<ApiException> { unreachable.publish("{}") }.message)
    }

    @Test fun anEmptyCameraFrameIsRejectedLikeAnOversizedOne() = runBlocking<Unit> {
        Peer { socket ->
            DataInputStream(socket.inputStream).readFully(ByteArray(80))
            socket.outputStream.write(ByteBuffer.allocate(16).order(ByteOrder.LITTLE_ENDIAN).putInt(0).array()); socket.outputStream.flush()
        }.use { peer ->
            assertEquals("The camera sent something unexpected", assertFailsWith<ApiException> { readLanJpegStream(config, peer.context.socketFactory, peer.port) { } }.message)
        }
    }
}

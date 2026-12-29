package io.github.gccammelli.pandy

import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import java.io.BufferedReader
import java.io.InputStreamReader
import java.net.InetSocketAddress
import java.net.Socket
import java.util.Calendar
import javax.net.ssl.SSLSocket
import javax.net.ssl.SSLSocketFactory

actual fun printerStorage(c: LanConfig): PrinterStorage = FtpsStorage(c)


/** Android's TLS leaves session tickets off; the printer's FTP server resumes sessions with them. */
private fun SSLSocket.tickets() {
    runCatching { javaClass.getMethod("setUseSessionTickets", Boolean::class.javaPrimitiveType).invoke(this, true) }
        .onFailure { android.util.Log.d("PandyFtp", "no setUseSessionTickets: $it") }
}

/** Notes for Me › Settings › Export diagnostics: in memory, redacted on export. Never logs commands' arguments or the password. */
private fun ftpLog(message: String) = AppLog.log("D", "PandyFtp", message)

private fun SSLSocket.describe(): String =
    "${session.protocol} ${session.cipherSuite} id=${session.id.size}B${session.id.take(4).joinToString("") { "%02x".format(it) }}"

actual fun inflateRaw(data: ByteArray, size: Int, onStep: () -> Unit): ByteArray {
    require(size >= 0)
    val inf = java.util.zip.Inflater(true)
    inf.setInput(data)
    val out = ByteArray(size)
    var n = 0
    while (n < size && !inf.finished()) { onStep(); val r = inf.inflate(out, n, minOf(size - n, 1 shl 20)); if (r == 0 && (inf.needsInput() || inf.needsDictionary())) break; n += r }
    val complete = inf.finished()
    inf.end()
    check(complete && n == size) { "Couldn't inflate file" }
    return out
}

actual suspend fun cacheFile(name: String, bytes: ByteArray): String = withContext(Dispatchers.IO) {
    val dir = java.io.File(appContext!!.cacheDir, "printer").apply { mkdirs() }
    val f = java.io.File(dir, name.replace('/', '_'))
    f.writeBytes(bytes)
    android.net.Uri.fromFile(f).toString()
}

/**
 * A small implicit-FTPS client (TLS from the first byte on port 990), just what Pandy needs: LIST, RETR (with a start
 * offset and length), STOR. Data connections reuse the control connection's TLS session: they are wrapped as if to
 * port 990 so the session cache resumes it. One operation at a time per printer.
 */
internal const val FTPS_UNAVAILABLE = "The printer's file service is not answering. Wait a minute and try again; if it keeps failing, restart the printer."

/** The sockets of one operation. After [cut] they are closed, and so is any that is added then: its connect fails at once and holds up nobody. */
internal class Sockets {
    private val open = ArrayList<Socket>()
    private var over = false
    fun add(s: Socket) { synchronized(this) { open += s; if (over) runCatching { s.close() } } }
    fun cut() { synchronized(this) { over = true; open.forEach { runCatching { it.close() } } } }
}

internal class FtpsStorage(
    private val c: LanConfig,
    /** Called once per operation; must return a factory whose session cache holds nothing for this printer (see [BambuTls.ftpFactory]). */
    private val socketFactory: suspend (String) -> SSLSocketFactory = BambuTls::ftpFactory,
    private val controlPort: Int = 990,
    private val handshakeMs: Int = 12_000,
) : PrinterStorage {
    private val lock = locks.getOrPut(c.serial) { Mutex() }

    private class Session(val sock: SSLSocket, val factory: SSLSocketFactory, val host: String, val controlPort: Int, val opened: Sockets) {
        val r = BufferedReader(InputStreamReader(sock.inputStream, Charsets.UTF_8))
        val w = sock.outputStream

        /** Reads one reply (multi-line ones too): its code and last line. */
        fun reply(): Pair<Int, String> {
            var line = r.readLine() ?: throw ApiException("The printer closed the file connection")
            val code = line.take(3)
            if (line.getOrNull(3) == '-') while (true) { line = r.readLine() ?: break; if (line.startsWith("$code ")) break }
            return code.toInt() to line
        }

        fun cmd(c: String, ok: IntRange = 200..399): String {
            require('\r' !in c && '\n' !in c) { "Invalid FTP command" }
            w.write("$c\r\n".toByteArray()); w.flush()
            val (code, line) = reply()
            ftpLog("${c.substringBefore(' ')} -> $code ${sanitizeFtpReply(c, line)}")
            if (code !in ok) throw PrinterStorageException(code, line.drop(4).ifBlank { c.substringBefore(' ') + " failed" })
            return line
        }

        /** PASV, REST [rest] if any, then [command]; returns the data connection, TLS resumed from the control connection's session. */
        fun data(command: String, rest: Long = 0): SSLSocket {
            val pasv = cmd("PASV")
            val n = Regex("""(\d+),(\d+),(\d+),(\d+),(\d+),(\d+)""").find(pasv)!!.groupValues.drop(1).map { it.toInt() }
            // Android's TLS finds the session to resume by the socket's own port, so this one reports the control port.
            val plain = object : Socket() { override fun getPort() = controlPort }.also(opened::add).apply { connect(InetSocketAddress(host, n[4] * 256 + n[5]), 10_000); soTimeout = 30_000 }
            try {
                if (rest > 0) cmd("REST $rest", 300..399)
                cmd(command, 100..199)
                return (factory.createSocket(plain, host, controlPort, true) as SSLSocket).apply { enabledProtocols = arrayOf("TLSv1.2"); tickets(); soTimeout = 30_000; startHandshake() }
                    .also { ftpLog("data TLS ${it.describe()} (control ${sock.describe()}) resumed=${it.session.id.toList() == sock.session.id.toList()}") }
            } catch (e: Exception) {
                ftpLog("data connection failed: ${e.javaClass.simpleName} ${"${e.message}".take(120)}")
                runCatching { plain.close() } // an unused data connection must not hold one of the printer's few FTP slots
                throw e
            }
        }
    }

    /** A session that only reads: one nobody waits for any more is cut off, where a blocked read would go on for up to 30 s. */
    private suspend fun <T> reading(block: Session.() -> T): T {
        val opened = Sockets()
        return coroutineScope {
            val cut = launch(Dispatchers.IO, CoroutineStart.UNDISPATCHED) { try { awaitCancellation() } finally { opened.cut() } }
            try { session(opened, block) } catch (e: Exception) { ensureActive(); throw e } finally { cut.cancel() }
        }
    }

    private suspend fun <T> session(opened: Sockets = Sockets(), block: Session.() -> T): T = lock.withLock {
        withContext(Dispatchers.IO) {
            val f = socketFactory(c.serial)
            // Connected with host and port known, so the session is cached under ip:990 for the data connections to resume.
            // [f] is new for this operation, so that session is the only one cached there.
            // TLS 1.2: its session-ID resumption is what the printer's FTP server checks reliably.
            val plain = Socket().also(opened::add)
            val sock = try {
                ensureActive()
                plain.connect(InetSocketAddress(c.ip, controlPort), 5_000)
                // A short deadline for the handshake: a printer whose file service is stuck accepts the connection and then never answers.
                (f.createSocket(plain, c.ip, controlPort, true) as SSLSocket).apply { enabledProtocols = arrayOf("TLSv1.2"); tickets(); soTimeout = handshakeMs; startHandshake(); soTimeout = 30_000 }
            } catch (e: java.io.IOException) {
                ftpLog("control connection failed: ${e.javaClass.simpleName} ${"${e.message}".take(120)}")
                runCatching { plain.close() } // a failed handshake must not leave the printer's few FTP slots in use
                throw ApiException(FTPS_UNAVAILABLE)
            }
            ftpLog("control TLS ${sock.describe()}")
            sock.use {
                val s = Session(sock, f, c.ip, controlPort, opened)
                s.reply()
                s.cmd("USER bblp", 300..399)
                s.cmd("PASS ${c.code}", 200..299)
                s.cmd("PBSZ 0"); s.cmd("PROT P"); s.cmd("TYPE I")
                try { s.block() } catch (e: Exception) { ftpLog("failed: ${e.javaClass.simpleName} ${"${e.message}".take(120)}"); throw e } finally { runCatching { s.w.write("QUIT\r\n".toByteArray()); s.w.flush() } }
            }
        }
    }

    override suspend fun list(dir: String): List<FileEntry> = reading {
        val d = data("LIST $dir")
        val lines = d.use { it.inputStream.bufferedReader().readLines() }
        val (code, line) = reply()
        if (code !in 200..299) throw PrinterStorageException(code, line.drop(4))
        val now = Calendar.getInstance()
        parseList(lines, now.get(Calendar.YEAR), now.get(Calendar.MONTH) + 1)
    }

    override suspend fun read(path: String, offset: Long, length: Int): ByteArray = reading {
        val d = data("RETR $path", offset)
        val out = java.io.ByteArrayOutputStream(if (length > 0) length else 64 * 1024)
        d.use { s ->
            val input = s.inputStream
            val buf = ByteArray(64 * 1024)
            while (length < 0 || out.size() < length) {
                val want = if (length < 0) buf.size else minOf(buf.size, length - out.size())
                val r = input.read(buf, 0, want)
                if (r < 0) break
                out.write(buf, 0, r)
            }
        }
        // Stopping early ends the transfer with an error reply (426); either answer is fine.
        runCatching { reply() }
        out.toByteArray()
    }

    override suspend fun write(path: String, data: ByteArray, progress: (Float) -> Unit) {
        require('\r' !in path && '\n' !in path) { "Invalid file name" }
        session {
            val d = data("STOR $path")
            d.use { s ->
                val o = s.outputStream
                var sent = 0
                while (sent < data.size) {
                    val n = minOf(256 * 1024, data.size - sent)
                    o.write(data, sent, n); sent += n
                    progress(sent.toFloat() / data.size)
                }
                if (data.isEmpty()) progress(1f)
                o.flush()
            }
            val (code, line) = reply()
            ftpLog("STOR complete -> $code ${sanitizeFtpReply("STOR $path", line)}")
            if (code == 553 || code == 550) throw PrinterStorageException(code, line.drop(4))
            if (code !in 200..299) throw ApiException("Printer storage: ${line.drop(4)}")
        }
    }

    override suspend fun mkdir(dir: String) {
        require('\r' !in dir && '\n' !in dir) { "Invalid folder name" }
        session { cmd("MKD $dir", 200..299) }
    }

    override suspend fun delete(path: String) {
        require('\r' !in path && '\n' !in path) { "Invalid file name" }
        session { cmd("DELE $path", 200..299) }
    }

    companion object { private val locks = mutableMapOf<String, Mutex>() }
}

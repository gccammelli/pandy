package io.github.gccammelli.pandy

import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.ServiceConnection
import android.os.Bundle
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.os.Message
import android.os.Messenger
import android.os.ParcelFileDescriptor
import android.os.SystemClock
import io.github.gccammelli.pandy.studio.slicer.ProfileSource
import io.github.gccammelli.pandy.studio.slicer.SliceJob
import io.github.gccammelli.pandy.studio.slicer.SliceOutcome
import io.github.gccammelli.pandy.studio.slicer.SliceRun
import io.github.gccammelli.pandy.studio.slicer.StudioEngine
import io.github.gccammelli.pandy.studio.slicer.pluginRequest
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import org.json.JSONObject
import java.io.File
import java.security.MessageDigest
import java.util.UUID
import java.util.zip.ZipInputStream
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException

/** The editor talks only to a same-signature plugin; the engine is never loaded into Pandy. */
class StudioPluginClient(private val context: Context, val engineId: String = "bambu") : StudioEngine {
    init { require(engineId in setOf("bambu", "orca")) { "Unsupported slicing engine." } }
    private var advertisedResourceVersion: String? = null
    private var loadedResourceVersion: String? = null
    fun forEngine(id: String) = StudioPluginClient(context, id)
    val pkg get() = "io.github.gccammelli.pandy.slicer" + if (BuildConfig.APPLICATION_ID.endsWith(".testbed")) ".testbed" else ""
    /**
     * Installed, and signed with Pandy's own key. The plugin's permission keeps other apps from calling it; this keeps
     * Pandy from handing models to, and taking G-code from, another app that took the plugin's name.
     */
    fun available(): Boolean = context.packageManager.let { pm ->
        pm.resolveService(Intent(ACTION).setPackage(pkg), 0) != null && pm.checkSignatures(context.packageName, pkg) == android.content.pm.PackageManager.SIGNATURE_MATCH
    }

    private suspend fun request(code: Int, params: Bundle = Bundle(), progress: (String) -> Unit = {}): String = withTimeout(15 * 60 * 1000L) {
        suspendCancellableCoroutine { continuation ->
            val id = UUID.randomUUID().toString()
            var remote: Messenger? = null
            var bound = false
            lateinit var connection: ServiceConnection
            fun unbind() { if (bound) { bound = false; runCatching { context.unbindService(connection) } } }
            val listener = Messenger(Handler(Looper.getMainLooper()) { reply ->
                if (reply.data.getString("request_id") == id && continuation.isActive) {
                    val text = reply.data.getString("text").orEmpty()
                    when (reply.what) {
                        100 -> progress(text)
                        101 -> { unbind(); continuation.resume(text) }
                        102 -> { unbind(); continuation.resumeWithException(ApiException(text.ifBlank { "The slicer failed." })) }
                    }
                }
                true
            })
            connection = object : ServiceConnection {
                override fun onServiceConnected(name: ComponentName?, binder: IBinder?) {
                    if (!continuation.isActive) return
                    try {
                        remote = Messenger(binder)
                        params.putString("request_id", id)
                        params.putString("engine_id", engineId)
                        remote!!.send(Message.obtain(null, code).apply { data = params; replyTo = listener })
                    } catch (e: Exception) { unbind(); if (continuation.isActive) continuation.resumeWithException(e) }
                }
                override fun onServiceDisconnected(name: ComponentName?) { unbind(); if (continuation.isActive) continuation.resumeWithException(ApiException("The slicer plugin disconnected.")) }
                override fun onBindingDied(name: ComponentName?) = onServiceDisconnected(name)
                override fun onNullBinding(name: ComponentName?) = onServiceDisconnected(name)
            }
            try {
                if (!available()) throw ApiException("Install the Pandy slicer plugin.")
                bound = context.bindService(Intent(ACTION).setPackage(pkg), connection, Context.BIND_AUTO_CREATE)
                if (!bound && continuation.isActive) continuation.resumeWithException(ApiException("Install the Pandy slicer plugin."))
            } catch (e: Exception) { if (continuation.isActive) continuation.resumeWithException(e) }
            continuation.invokeOnCancellation {
                runCatching { remote?.send(Message.obtain(null, 3).apply { data = Bundle().apply { putString("request_id", id) }; replyTo = listener }) }
                unbind()
            }
        }
    }
    // A cancelled slice may still be exiting in the plugin. Retry only read-only discovery requests.
    private suspend fun discovery(code: Int, params: Bundle = Bundle()): String {
        repeat(20) { attempt ->
            try { return request(code, params) } catch (e: ApiException) {
                if (e.message != "Another slice request is already running." || attempt == 19) throw e
                kotlinx.coroutines.delay(250)
            }
        }
        error("Slicer is busy.")
    }
    suspend fun capabilities() = JSONObject(discovery(1)).also { metadata ->
        require(metadata.optString("engine_id", "bambu") == engineId) { "The plugin returned another engine." }
        advertisedResourceVersion = metadata.optString("resource_version").takeIf { it.isNotEmpty() }
    }

    suspend fun resources(): File {
        // Keep extracted profiles out of cacheDir so Android cannot silently evict preset files behind .complete.
        val dir = File(context.noBackupFilesDir, "studio-profiles/$engineId")
        val archive = File(context.cacheDir, "studio-resources-${UUID.randomUUID()}.zip")
        try {
            val pfd = ParcelFileDescriptor.open(archive, ParcelFileDescriptor.MODE_CREATE or ParcelFileDescriptor.MODE_TRUNCATE or ParcelFileDescriptor.MODE_READ_WRITE)
            val reply = try { discovery(4, Bundle().apply { putParcelable("output", pfd) }) } finally { pfd.close() }
            return withContext(Dispatchers.IO) {
                val metadata = JSONObject(reply)
                val digest = MessageDigest.getInstance("SHA-256")
                archive.inputStream().use { stream -> val buf = ByteArray(65536); while (true) { val n = stream.read(buf); if (n < 0) break; digest.update(buf, 0, n) } }
                val hash = digest.digest().joinToString("") { "%02x".format(it) }
                val version = studioResourceVersion(engineId, metadata, hash, advertisedResourceVersion)
                val target = File(dir, hash)
                resourceInstallLock.withLock {
                    if (!studioProfileTreeComplete(target, engineId)) {
                        val partial = File(dir, "$hash-${UUID.randomUUID()}.tmp"); partial.deleteRecursively(); partial.mkdirs()
                        try {
                            var count = 0; var total = 0L
                            ZipInputStream(archive.inputStream().buffered()).use { zip ->
                                while (true) {
                                    val entry = zip.nextEntry ?: break
                                    require(++count <= 10_000) { "Too many profile files." }
                                    val dest = File(partial, entry.name).canonicalFile
                                    require(dest.path.startsWith(partial.canonicalPath + File.separator)) { "Invalid profile path." }
                                    if (entry.isDirectory) dest.mkdirs() else {
                                        dest.parentFile?.mkdirs()
                                        dest.outputStream().use { out -> val buf = ByteArray(65536); while (true) { val n = zip.read(buf); if (n < 0) break; total += n; require(total <= 250_000_000) { "Profiles are too large." }; out.write(buf, 0, n) } }
                                    }
                                    zip.closeEntry()
                                }
                            }
                            File(partial, ".complete").writeText(hash)
                            check(studioProfileTreeComplete(partial, engineId)) { "Slicer profiles are incomplete." }
                            target.deleteRecursively(); check(partial.renameTo(target)) { "Could not install slicer profiles." }
                        } finally { partial.deleteRecursively() }
                    }
                    runCatching { File(context.cacheDir, "studio-profiles").takeIf { it.exists() }?.deleteRecursively() }
                }
                loadedResourceVersion = version
                target
            }
        } finally { archive.delete() }
    }

    override suspend fun profiles(): ProfileSource {
        val root = resources().canonicalFile
        return ProfileSource { path ->
            val file = File(root, if (path.startsWith("pandy/")) path else "${if (engineId == "orca") "pandy/editor" else "resources"}/$path").canonicalFile
            require(file.path.startsWith(root.path + File.separator)) { "Invalid profile path." }
            file.takeIf { it.isFile }?.readText()
        }
    }

    override suspend fun plateModel(file: String): ByteArray? {
        if (!Regex("bbl-3dp-[A-Za-z0-9]+\\.stl").matches(file)) return null
        val f = File(resources().canonicalFile, "resources/profiles/BBL/$file")
        return withContext(Dispatchers.IO) { f.takeIf { it.isFile && it.length() in 1..20_000_000L }?.readBytes() }
    }

    override suspend fun slice(job: SliceJob, onLog: (String) -> Unit): SliceRun {
        require(engineId == "bambu" || loadedResourceVersion != null) { "Load this engine’s profiles before slicing." }
        val started = SystemClock.elapsedRealtime()
        val log = mutableListOf<String>()
        val (bytes, response) = sliceFile("editor", job.pluginRequest(), job.model3mf) { line ->
            if (log.size < 1000) log.add(line)
            onLog(line)
        }
        val reply = JSONObject(response)
        require(reply.getInt("version") == 1) { "Unsupported slicer response." }
        // Plugins up to 0.1.5 don't pass the slicer's warnings on.
        val warnings = reply.optJSONArray("warnings")?.let { a -> List(a.length()) { a.optString(it) } }.orEmpty().filter { it.isNotBlank() }
        return SliceRun(SliceOutcome(0, "Success."), 0, bytes, SystemClock.elapsedRealtime() - started, log, null, warnings)
    }

    suspend fun serverSlice(json: String, model: ByteArray): PhoneSlicerResponse {
        require(engineId == "bambu") { "OrcaSlicer does not support server mode." }
        val (bytes, metadata) = sliceFile("server", json, model) {}
        return PhoneSlicerResponse(metadata, bytes)
    }

    private suspend fun sliceFile(mode: String, json: String, model: ByteArray, onLog: (String) -> Unit): Pair<ByteArray, String> {
        val resourceVersion = loadedResourceVersion
        require(model.size in 1..100_000_000)
        val dir = File(context.cacheDir, "studio-jobs").apply { mkdirs() }
        val id = UUID.randomUUID().toString(); val input = File(dir, "$id.input"); val output = File(dir, "$id.output")
        try {
            withContext(Dispatchers.IO) { input.writeBytes(model) }
            val inFd = ParcelFileDescriptor.open(input, ParcelFileDescriptor.MODE_READ_ONLY)
            val outFd = ParcelFileDescriptor.open(output, ParcelFileDescriptor.MODE_CREATE or ParcelFileDescriptor.MODE_TRUNCATE or ParcelFileDescriptor.MODE_READ_WRITE)
            val response = try {
                request(2, Bundle().apply { putString("resource_version", resourceVersion); putString("mode", mode); putString("request_json", json); putParcelable("input", inFd); putParcelable("output", outFd) }, onLog)
            } finally { inFd.close(); outFd.close() }
            require(JSONObject(response).optString("engine_id", "bambu") == engineId) { "The plugin returned another engine’s slice." }
            return withContext(Dispatchers.IO) { require(output.length() in 1..100_000_000L) { "Invalid sliced file." }; output.readBytes() to response }
        } finally { input.delete(); output.delete() }
    }
    companion object {
        private const val ACTION = "io.github.gccammelli.pandy.slicer.BIND_V1"
        private val resourceInstallLock = Mutex()
    }
}

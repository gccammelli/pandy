package io.github.gccammelli.pandy

import android.content.Context
import android.content.Intent
import android.content.pm.PackageInfo
import android.content.pm.PackageManager
import android.os.Build
import androidx.core.content.FileProvider
import io.github.gccammelli.pandy.studio.ui.PLUGIN_RELEASE
import io.github.gccammelli.pandy.studio.ui.PluginDownload
import io.github.gccammelli.pandy.studio.ui.pluginDownload
import io.github.gccammelli.pandy.studio.ui.pluginUpdateAvailable
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.net.HttpURLConnection
import java.net.URL
import java.security.MessageDigest
import kotlin.coroutines.coroutineContext

/** SHA-256 of each certificate that signed a package, however this Android version reports them. */
@Suppress("DEPRECATION")
fun PackageInfo.signers(): Set<String> {
    val certs = (if (Build.VERSION.SDK_INT >= 28) signingInfo?.apkContentsSigners else null)?.takeIf { it.isNotEmpty() } ?: signatures.orEmpty()
    return certs.map { c -> MessageDigest.getInstance("SHA-256").digest(c.toByteArray()).joinToString("") { "%02x".format(it) } }.toSet()
}

@Suppress("DEPRECATION")
private val SIGNER_FLAGS = PackageManager.GET_SIGNATURES or if (Build.VERSION.SDK_INT >= 28) PackageManager.GET_SIGNING_CERTIFICATES else 0

/** Whether a package (or an APK file's) signers are exactly Pandy's own: the plugin must come from Pandy's developer. */
fun sameSigners(ours: Set<String>, theirs: Set<String>) = ours.isNotEmpty() && ours == theirs

/** Gets the slicer plugin: the latest release's APK, checked against the release's SHA-256 and Pandy's own signature. */
class SlicerInstaller(private val context: Context, private val pluginPackage: String) {
    private val folder get() = File(context.cacheDir, "phone-slicer")
    private val apk get() = File(folder, "pandy-slicer-plugin.apk")
    /** What has arrived of [d] so far, kept when the connection breaks. Named after its content: never continued with another release's bytes. */
    private fun part(d: PluginDownload) = File(folder, d.sha256 + PART)
    private fun parts() = folder.listFiles { f -> f.name.endsWith(PART) }.orEmpty()

    /**
     * Removes the downloaded file (about 180 MB) once Android has installed it: not while it is being downloaded, and not
     * while it is newer than the installed plugin (the system installer may still be reading it). A download that was
     * given up goes after [PART_DAYS] days.
     */
    fun clear() {
        if (!writing.tryLock()) return
        try {
            deleteIfInstalled()
            parts().filter { System.currentTimeMillis() - it.lastModified() > PART_DAYS * 86_400_000L }.forEach { it.delete() }
        } finally { writing.unlock() }
    }

    private fun deleteIfInstalled() {
        val file = apk.takeIf { it.isFile } ?: return
        val pm = context.packageManager
        val waiting = pm.getPackageArchiveInfo(file.path, 0)?.longVersionCodeCompat() ?: -1
        val installed = runCatching { pm.getPackageInfo(pluginPackage, 0).longVersionCodeCompat() }.getOrDefault(-1)
        if (installed >= waiting) file.delete()
    }

    @Suppress("DEPRECATION")
    private fun PackageInfo.longVersionCodeCompat(): Long = if (Build.VERSION.SDK_INT >= 28) longVersionCode else versionCode.toLong()

    /** The latest release's plugin file, checked as [install] checks it (SHA-256 stated, from GitHub). */
    suspend fun latest(): PluginDownload = withContext(Dispatchers.IO) {
        val override = debugRelease.takeIf { BuildConfig.DEBUG }
        pluginDownload(text(override ?: PLUGIN_RELEASE), anyHost = override != null)
    }

    /** The installed plugin's version name, or null when it isn't installed. */
    fun installedVersion(): String? = runCatching { context.packageManager.getPackageInfo(pluginPackage, 0).versionName }.getOrNull()?.takeIf { it.isNotBlank() }

    /**
     * Installs [release], or the latest release when none was checked before. A file downloaded earlier (Android's question
     * was dismissed) is used again once it passes the same checks as a new download.
     */
    suspend fun install(release: PluginDownload? = null, progress: (Float) -> Unit) {
        val release = release ?: latest()
        var file: File
        do {
            // One attempt at a time owns the file, from the download to the check (a second update waits for the first).
            file = writing.withLock { withContext(Dispatchers.IO) {
                apk.also { if (!matches(it, release)) { it.delete(); download(release, it, progress) }; verify(it) }
            } }
            // Android drops an activity started from the background without a word: ask once Pandy is on the screen again.
            started.first { it > 0 }
            // Gone during the wait: [clear] removed it because it is installed, or Android cleared the cache (then again).
            if (!file.isFile && installedVersion()?.let { !pluginUpdateAvailable(it, release.version) } == true) return
        } while (!file.isFile)
        val uri = FileProvider.getUriForFile(context, "${context.packageName}.slicerfiles", file)
        context.startActivity(Intent(Intent.ACTION_VIEW).setDataAndType(uri, "application/vnd.android.package-archive")
            .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_ACTIVITY_NEW_TASK))
    }

    private fun open(url: String) = (URL(url).openConnection() as HttpURLConnection).apply {
        connectTimeout = 15_000; readTimeout = 30_000
        setRequestProperty("Accept", "application/vnd.github+json, application/octet-stream")
        setRequestProperty("User-Agent", "Pandy")
    }

    private suspend fun text(url: String): String {
        val c = open(url)
        return stoppable(c) {
            if (c.responseCode == 404) throw ApiException("The slicer isn't published yet.")
            if (c.responseCode != 200) throw ApiException("GitHub answered ${c.responseCode}; try again later.")
            c.inputStream.use { it.readNBytesCompat(2_000_000) }.decodeToString()
        }
    }

    /** Whether [file] is exactly the published file. */
    private suspend fun matches(file: File, d: PluginDownload): Boolean {
        if (!file.isFile || file.length() != d.size) return false
        return MessageDigest.getInstance("SHA-256").also { it.addFile(file) }.hex() == d.sha256
    }

    private suspend fun MessageDigest.addFile(file: File) = file.inputStream().use { input ->
        val buf = ByteArray(1 shl 16)
        while (true) { coroutineContext.ensureActive(); val n = input.read(buf); if (n < 0) break; update(buf, 0, n) }
    }

    private fun MessageDigest.hex() = digest().joinToString("") { "%02x".format(it) }

    /**
     * Downloads [d] to [to]. A broken connection is taken up again where it stopped. Android cuts an app off the network some
     * time after the user leaves it: then this waits until Pandy is back on the screen.
     */
    private suspend fun download(d: PluginDownload, to: File, progress: (Float) -> Unit) {
        val part = part(d)
        parts().filter { it != part }.forEach { it.delete() }
        var failures = 0
        while (true) {
            folder.mkdirs() // each time: Android may clear the cache meanwhile
            val had = part.length()
            try { downloadRest(d, part, progress); break } catch (e: IOException) {
                coroutineContext.ensureActive()
                if (freeSpace(context.cacheDir) < NO_ROOM) { // [folder] may be gone; what has arrived only takes room the phone doesn't have
                    part.delete()
                    throw ApiException("There isn't enough free space on this phone for the slicer (about ${d.size / 1_000_000} MB).")
                }
                if (part.length() > had) failures = 0
                if (++failures >= ATTEMPTS) {
                    if (started.value > 0) throw e
                    started.first { it > 0 }
                    failures = 0
                }
                delay(failures * RETRY_MS)
            }
        }
        if (!part.renameTo(to)) throw ApiException("The slicer download could not be saved.")
    }

    /** Runs [read], which blocks on [c], and closes [c] after it or as soon as it is cancelled: a silent server isn't waited for. */
    private suspend fun <T> stoppable(c: HttpURLConnection, read: suspend () -> T): T = coroutineScope {
        val watch = launch(start = CoroutineStart.UNDISPATCHED) { try { awaitCancellation() } finally { c.disconnect() } }
        try { c.connect(); ensureActive(); read() } // closing it does nothing before it is up
        catch (e: IOException) { ensureActive(); throw e } // closed because it was cancelled: not a failure
        finally { watch.cancel() }
    }

    /** One connection: adds what is missing to [part], then checks all of it. A file that isn't the published one is deleted. */
    private suspend fun downloadRest(d: PluginDownload, part: File, progress: (Float) -> Unit) {
        var total = part.length()
        if (total < d.size) {
            val c = open(d.url)
            if (total > 0) c.setRequestProperty("Range", "bytes=$total-")
            stoppable(c) {
                val code = c.responseCode
                val continues = code == 206 && c.getHeaderField("Content-Range").orEmpty().startsWith("bytes $total-")
                if (total > 0 && (code == 416 || code == 206 && !continues)) { part.delete(); throw IOException("The server can't continue the download.") }
                if (code != 200 && !continues) throw ApiException("The slicer download failed ($code).")
                if (!continues) total = 0 // the whole file again
                val end = c.contentLengthLong.takeIf { it >= 0 }?.let { total + it }
                c.inputStream.use { input -> FileOutputStream(part, continues).use { out ->
                    val buf = ByteArray(1 shl 16)
                    while (true) {
                        coroutineContext.ensureActive()
                        val n = input.read(buf); if (n < 0) break
                        total += n
                        if (total > d.size) { part.delete(); throw ApiException("The slicer download is larger than published; not installing it.") }
                        out.write(buf, 0, n)
                        progress(total.toFloat() / d.size)
                    }
                } }
                // Not every Android version reports a connection that broke off as an error.
                if (end != null && total < end) throw IOException("The connection broke off during the download.")
            }
        }
        if (!matches(part, d)) { part.delete(); throw ApiException("The slicer download doesn't match the published file; not installing it.") }
    }

    /** The file must be the plugin, signed by whoever signed this Pandy. */
    private fun verify(apk: File) {
        val pm = context.packageManager
        val theirs = pm.getPackageArchiveInfo(apk.path, SIGNER_FLAGS)
        val ours = pm.getPackageInfo(context.packageName, SIGNER_FLAGS)
        if (theirs?.packageName != pluginPackage || !sameSigners(ours.signers(), theirs.signers())) {
            apk.delete()
            throw ApiException("The downloaded slicer isn't made for this Pandy (it has a different signature); not installing it.")
        }
    }

    private fun java.io.InputStream.readNBytesCompat(max: Int): ByteArray {
        val out = java.io.ByteArrayOutputStream(); val buf = ByteArray(1 shl 14)
        while (out.size() <= max) { val n = read(buf); if (n < 0) return out.toByteArray(); out.write(buf, 0, n) }
        throw ApiException("The slicer's release could not be read.")
    }

    companion object {
        /** Debug builds: another address for the release description (`--es plugin_release http://127.0.0.1:8765/latest.json`). */
        @Volatile var debugRelease: String? = null
        /** Held while a download is written and checked: [install] attempts take turns, and [clear] leaves it alone. */
        private val writing = kotlinx.coroutines.sync.Mutex()
        /** How many of Pandy's activities are on the screen (between onStart and onStop). */
        val started = MutableStateFlow(0)
        /** Replaced in tests. */
        @Volatile internal var freeSpace: (File) -> Long = { it.usableSpace }
        private const val NO_ROOM = 1_000_000L
        private const val PART = ".part"
        private const val PART_DAYS = 7
        /** Connections in a row that brought nothing before the download is reported as failed. */
        private const val ATTEMPTS = 4
        private const val RETRY_MS = 1000L
    }
}

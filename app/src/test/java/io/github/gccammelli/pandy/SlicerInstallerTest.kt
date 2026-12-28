package io.github.gccammelli.pandy

import android.app.Application
import android.content.Intent
import android.content.pm.PackageInfo
import android.content.pm.Signature
import android.content.pm.SigningInfo
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import java.io.File
import java.net.InetAddress
import java.net.ServerSocket
import java.security.MessageDigest
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** "Get the slicer": only the published file, made for this Pandy by Pandy's own developer, reaches Android's installer. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class SlicerInstallerTest {
    private val app = org.robolectric.RuntimeEnvironment.getApplication() as Application
    private val plugin = "io.github.gccammelli.pandy.slicer.testbed"
    private val apk = ByteArray(300_000) { (it * 31).toByte() }
    private val file get() = File(app.cacheDir, "phone-slicer/pandy-slicer-plugin.apk")
    private lateinit var server: ServerSocket
    private var served = apk
    private var release = ""
    private var releaseStatus = 200
    private val progress = java.util.Collections.synchronizedList(mutableListOf<Float>())
    /** Where each request for the file started: 0, or what its Range header asked for. */
    private val asked = java.util.Collections.synchronizedList(mutableListOf<Int>())
    /** The connection breaks after this many bytes of the file, as when Android cuts Pandy off the network. */
    @Volatile private var breaksAfter: Int? = null
    /** The server takes the request for the file and never answers. */
    @Volatile private var silent = false
    /** The same for the release's description. */
    @Volatile private var silentRelease = false
    @Volatile private var releaseAsked = 0
    /** What the server does with a request for the rest of a file. */
    @Volatile private var ranges = true
    @Volatile private var rangeStart: (Int) -> Int = { it }

    private fun sha(bytes: ByteArray) = MessageDigest.getInstance("SHA-256").digest(bytes).joinToString("") { "%02x".format(it) }
    private fun signedBy(name: String, pkg: String) = PackageInfo().apply {
        packageName = pkg
        signingInfo = SigningInfo().also { shadowOf(it).setSignatures(arrayOf(Signature(name.toByteArray()))) }
    }
    private fun releaseJson(sha256: String = sha(apk), size: Int = apk.size) =
        """{"tag_name":"v1.0.0","assets":[{"name":"pandy-slicer-plugin.apk","browser_download_url":"http://127.0.0.1:${server.localPort}/plugin.apk","size":$size,"digest":"sha256:$sha256"}]}"""
    /** What Android reads from the downloaded file: its package and who signed it. */
    private fun archiveIs(pkg: String, signer: String) = shadowOf(app.packageManager).setPackageArchiveInfo(file.path, signedBy(signer, pkg))
    private fun install() = runBlocking { SlicerInstaller(app, plugin).install { progress += it } }
    private fun started(): Intent? = shadowOf(app).nextStartedActivity

    @Before fun serve() {
        shadowOf(app.packageManager).getInternalMutablePackageInfo(app.packageName).signingInfo = signedBy("pandy developer", app.packageName).signingInfo
        server = ServerSocket(0, 10, InetAddress.getByName("127.0.0.1"))
        // One request per connection: the release's description, or the file.
        Thread {
            while (true) {
                val client = runCatching { server.accept() }.getOrNull() ?: break
                client.use { c ->
                    val head = c.getInputStream().bufferedReader().let { r -> generateSequence { r.readLine()?.ifEmpty { null } }.toList() }
                    val path = head.firstOrNull().orEmpty().split(" ").getOrElse(1) { "" }
                    val isFile = path != "/latest.json"
                    val from = head.firstOrNull { it.startsWith("Range: bytes=") }?.removePrefix("Range: bytes=")?.removeSuffix("-")?.toInt()?.takeIf { isFile } ?: 0
                    if (isFile) asked += from else releaseAsked++
                    if (if (isFile) silent else silentRelease) { runCatching { c.getInputStream().read() }; return@use } // until the other side closes it
                    val start = if (ranges) rangeStart(from) else 0
                    val (status, body) = if (!isFile) releaseStatus to release.toByteArray() else (if (start > 0) 206 else 200) to served.copyOfRange(start, served.size)
                    val range = if (status == 206) "Content-Range: bytes $start-${served.size - 1}/${served.size}\r\n" else ""
                    val sent = breaksAfter?.takeIf { isFile && it < body.size } ?: body.size
                    runCatching {
                        c.getOutputStream().apply { write("HTTP/1.1 $status X\r\n${range}Content-Length: ${body.size}\r\nConnection: close\r\n\r\n".toByteArray()); write(body, 0, sent); flush() }
                    }
                }
            }
        }.apply { isDaemon = true }.start()
        release = releaseJson()
        SlicerInstaller.debugRelease = "http://127.0.0.1:${server.localPort}/latest.json"
        SlicerInstaller.started.value = 1
    }

    /** FileProvider keeps each authority's roots for the process: Robolectric gives every test another cache folder. */
    @Before fun forgetFileProviderRoots() {
        (androidx.core.content.FileProvider::class.java.getDeclaredField("sCache").apply { isAccessible = true }.get(null) as MutableMap<*, *>).clear()
    }

    @After fun stop() { server.close(); SlicerInstaller.debugRelease = null; SlicerInstaller.started.value = 0; SlicerInstaller.freeSpace = { it.usableSpace }; file.parentFile?.deleteRecursively() }

    private val part get() = File(file.parentFile, "${sha(apk)}.part")

    @Test fun aFileWhoseInstallWasDismissedIsCheckedAndUsedAgain() {
        archiveIs(plugin, "pandy developer")
        install()
        assertEquals(Intent.ACTION_VIEW, started()!!.action)
        install() // Android's question was dismissed: asked again, without another download
        assertEquals(Intent.ACTION_VIEW, started()!!.action)
        assertEquals(listOf(0), asked.toList())
        // The kept file passes the same checks as a new one: content first, then who signed it.
        file.writeBytes(apk.copyOf().also { it[5] = 1 })
        install()
        assertEquals(listOf(0, 0), asked.toList()); assertTrue(file.readBytes().contentEquals(apk)); started()
        archiveIs(plugin, "someone else")
        refused("different signature")
        assertEquals(listOf(0, 0), asked.toList())
    }

    @Test fun aBrokenConnectionIsTakenUpWhereItStopped() {
        archiveIs(plugin, "pandy developer")
        breaksAfter = 200_000
        install()
        assertEquals(listOf(0, 200_000), asked.toList())
        assertTrue(file.readBytes().contentEquals(apk)); assertFalse(part.exists())
        assertEquals(Intent.ACTION_VIEW, started()!!.action)
    }

    @Test fun aServerThatCannotContinueSendsTheWholeFileAgain() {
        archiveIs(plugin, "pandy developer")
        file.parentFile!!.mkdirs(); part.writeBytes(apk.copyOf(100_000)); ranges = false
        install()
        assertEquals(listOf(100_000), asked.toList()); assertTrue(file.readBytes().contentEquals(apk))
    }

    @Test fun aServerThatContinuesElsewhereIsNotTrusted() {
        archiveIs(plugin, "pandy developer")
        file.parentFile!!.mkdirs(); part.writeBytes(apk.copyOf(100_000)); rangeStart = { if (it > 0) it + 1 else 0 }
        install()
        assertEquals(listOf(100_000, 0), asked.toList()); assertTrue(file.readBytes().contentEquals(apk))
    }

    @Test fun aDamagedOrForeignPartNeverReachesTheInstaller() {
        archiveIs(plugin, "pandy developer")
        file.parentFile!!.mkdirs()
        val other = File(file.parentFile, "${"ab".repeat(32)}.part").apply { writeBytes(ByteArray(10)) } // of another release
        part.writeBytes(ByteArray(100_000))
        refused("doesn't match the published file")
        assertFalse(part.exists()); assertFalse(other.exists())
        install() // starts afresh
        assertEquals(listOf(100_000, 0), asked.toList())
    }

    @Test fun aConnectionThatKeepsFailingIsReportedAndWhatArrivedIsKept() {
        archiveIs(plugin, "pandy developer")
        file.parentFile!!.mkdirs(); part.writeBytes(apk.copyOf(100_000)); breaksAfter = 0
        assertFailsWith<java.io.IOException> { install() }
        assertNull(started()); assertEquals(100_000, part.length())
        breaksAfter = null
        install()
        assertEquals(100_000, asked.last()); assertEquals(Intent.ACTION_VIEW, started()!!.action)
    }

    @Test fun aFullPhoneIsSaidAndDoesNotKeepTheUnfinishedFile() {
        archiveIs(plugin, "pandy developer")
        breaksAfter = 200_000; SlicerInstaller.freeSpace = { 0 }
        refused("enough free space")
        assertFalse(part.exists()); assertEquals(listOf(0), asked.toList())
    }

    @Test fun aCacheClearedDuringTheDownloadStartsItAfresh() {
        archiveIs(plugin, "pandy developer")
        breaksAfter = 200_000
        SlicerInstaller.freeSpace = { breaksAfter = null; file.parentFile!!.deleteRecursively(); it.usableSpace } // asked once the connection broke
        install()
        assertEquals(listOf(0, 0), asked.toList()); assertTrue(file.readBytes().contentEquals(apk))
        assertEquals(Intent.ACTION_VIEW, started()!!.action)
    }

    /** Before the answer. During the file the JDK's own connection can't be closed from outside (Android's can): checked on a phone. */
    @Test fun cancellingDoesNotWaitForASilentServer() = runBlocking {
        archiveIs(plugin, "pandy developer")
        silent = true
        val job = launch(kotlinx.coroutines.Dispatchers.IO) { SlicerInstaller(app, plugin).install { progress += it } }
        kotlinx.coroutines.withTimeout(20_000) { while (asked.isEmpty()) kotlinx.coroutines.delay(20) }
        kotlinx.coroutines.delay(200) // now waiting for the answer
        job.cancel()
        kotlinx.coroutines.withTimeout(5_000) { job.join() } // the read itself would wait 30 s
        assertNull(started())
        silent = false
        kotlinx.coroutines.withTimeout(20_000) { SlicerInstaller(app, plugin).install { progress += it } } // nothing holds the next one up
        assertEquals(Intent.ACTION_VIEW, started()!!.action)
    }

    @Test fun cancellingBeforeTheConnectionIsUpDoesNotWaitForAnAnswer() = runBlocking {
        archiveIs(plugin, "pandy developer")
        ServerSocket(0, 1, InetAddress.getByName("127.0.0.1")).use { full ->
            // Nobody takes these connections: once the queue is full, the next one isn't answered.
            val queue = generateSequence { runCatching { java.net.Socket().apply { connect(full.localSocketAddress, 300) } }.getOrNull() }.take(20).toList()
            assertTrue(queue.size < 20)
            val url = "http://127.0.0.1:${full.localPort}/plugin.apk"
            val release = io.github.gccammelli.pandy.studio.ui.PluginDownload(url, sha(apk), apk.size.toLong(), "1.0.0")
            val job = launch(kotlinx.coroutines.Dispatchers.IO) { SlicerInstaller(app, plugin).install(release) { progress += it } }
            kotlinx.coroutines.delay(500) // now connecting
            job.cancel()
            kotlinx.coroutines.delay(100)
            assertFalse(job.isCompleted, "it was not connecting any more")
            repeat(queue.size) { full.accept() } // room again: the connection comes up, and nothing ever answers
            kotlinx.coroutines.withTimeout(12_000) { job.join() } // the read would wait 30 s
            queue.forEach { it.close() }
        }
        assertNull(started())
    }

    @Test fun cancellingDoesNotWaitForASilentReleaseDescription() = runBlocking {
        archiveIs(plugin, "pandy developer")
        silentRelease = true
        val job = launch(kotlinx.coroutines.Dispatchers.IO) { SlicerInstaller(app, plugin).install { progress += it } }
        kotlinx.coroutines.withTimeout(20_000) { while (releaseAsked == 0) kotlinx.coroutines.delay(20) }
        kotlinx.coroutines.delay(200) // now waiting for the answer
        job.cancel()
        kotlinx.coroutines.withTimeout(5_000) { job.join() } // the read itself would wait 30 s
        assertTrue(asked.isEmpty()); assertNull(started())
    }

    @Test fun aFileThatDisappearsWhileAwayIsDownloadedAgainUnlessItIsInstalled() = runBlocking {
        archiveIs(plugin, "pandy developer")
        suspend fun loseItWhileAway() {
            SlicerInstaller.started.value = 0
            val job = launch(kotlinx.coroutines.Dispatchers.IO) { SlicerInstaller(app, plugin).install { progress += it } }
            // Downloaded and checked, now waiting for the screen.
            kotlinx.coroutines.withTimeout(20_000) { while (SlicerInstaller.started.subscriptionCount.value == 0) kotlinx.coroutines.delay(20) }
            assertTrue(file.isFile)
            file.delete()
            SlicerInstaller.started.value = 1
            kotlinx.coroutines.withTimeout(20_000) { job.join() }
        }
        loseItWhileAway() // Android cleared the cache
        assertEquals(listOf(0, 0), asked.toList()); assertTrue(file.readBytes().contentEquals(apk))
        assertEquals(Intent.ACTION_VIEW, started()!!.action)
        file.delete(); asked.clear()
        shadowOf(app.packageManager).installPackage(PackageInfo().apply {
            packageName = plugin; versionName = "1.0.0"; applicationInfo = android.content.pm.ApplicationInfo().also { it.packageName = plugin }
        })
        loseItWhileAway() // installed meanwhile: nothing to ask
        assertEquals(listOf(0), asked.toList()); assertNull(started())
    }

    @Test fun awayFromPandyTheDownloadWaitsAndAndroidIsAskedOnceItIsBack() = runBlocking {
        archiveIs(plugin, "pandy developer")
        SlicerInstaller.started.value = 0; breaksAfter = 0
        val job = launch(kotlinx.coroutines.Dispatchers.IO) { SlicerInstaller(app, plugin).install { progress += it } }
        // Off the network, for more attempts than would be reported as failed on the screen.
        kotlinx.coroutines.withTimeout(20_000) { while (asked.size < 4) kotlinx.coroutines.delay(20) }
        kotlinx.coroutines.delay(500)
        assertTrue(job.isActive); assertEquals(4, asked.size)
        breaksAfter = null; SlicerInstaller.started.value = 1
        kotlinx.coroutines.withTimeout(20_000) { job.join() }
        assertEquals(Intent.ACTION_VIEW, started()!!.action)
        // Downloaded while away: Android would drop the question, so it waits too.
        file.delete(); SlicerInstaller.started.value = 0
        val second = launch(kotlinx.coroutines.Dispatchers.IO) { SlicerInstaller(app, plugin).install { progress += it } }
        kotlinx.coroutines.withTimeout(20_000) { while (!file.isFile) kotlinx.coroutines.delay(20) }
        kotlinx.coroutines.delay(500)
        assertNull(started()); assertTrue(second.isActive)
        SlicerInstaller.started.value = 1
        kotlinx.coroutines.withTimeout(20_000) { second.join() }
        assertEquals(Intent.ACTION_VIEW, started()!!.action)
    }

    @Test fun aDownloadThatWasGivenUpIsClearedAfterAWeek() {
        file.parentFile!!.mkdirs(); part.writeBytes(apk.copyOf(100_000))
        SlicerInstaller(app, plugin).clear()
        assertTrue(part.exists())
        part.setLastModified(System.currentTimeMillis() - 8 * 86_400_000L)
        SlicerInstaller(app, plugin).clear()
        assertFalse(part.exists())
    }

    @Test fun thePublishedPluginSignedLikePandyIsHandedToAndroidsInstaller() {
        archiveIs(plugin, "pandy developer")
        install()
        val intent = started()!!
        assertEquals(Intent.ACTION_VIEW, intent.action)
        assertEquals("application/vnd.android.package-archive", intent.type)
        assertEquals("content://${app.packageName}.slicerfiles/phone_slicer/pandy-slicer-plugin.apk", intent.data.toString())
        assertTrue(intent.flags and Intent.FLAG_GRANT_READ_URI_PERMISSION != 0)
        assertTrue(file.readBytes().contentEquals(apk))
        assertEquals(1f, progress.last())
        assertTrue(progress.zipWithNext().all { (a, b) -> a <= b })
        // The download (about 180 MB) stays while Android may still be installing it, and goes once it is installed.
        SlicerInstaller(app, plugin).clear()
        assertTrue(file.exists(), "not installed yet")
        installed(versionCode = 0)
        SlicerInstaller(app, plugin).clear()
        assertFalse(file.exists())
    }

    /** The plugin as Android has it installed. */
    private fun installed(versionCode: Long) = shadowOf(app.packageManager).installPackage(PackageInfo().apply {
        packageName = plugin; longVersionCode = versionCode; applicationInfo = android.content.pm.ApplicationInfo().also { it.packageName = plugin }
    })

    @Test fun anUpdateInstallsTheCheckedReleaseAndKeepsItsFileUntilAndroidHasIt() {
        // The release description now says something else: the update installs what was checked, without reading it again.
        release = "{}"
        val checked = io.github.gccammelli.pandy.studio.ui.pluginDownload(releaseJson(), anyHost = true)
        archiveIs(plugin, "pandy developer")
        shadowOf(app.packageManager).setPackageArchiveInfo(file.path, signedBy("pandy developer", plugin).apply { longVersionCode = 6 })
        runBlocking { SlicerInstaller(app, plugin).install(checked) { progress += it } }
        assertEquals(Intent.ACTION_VIEW, started()!!.action)
        installed(versionCode = 5)
        SlicerInstaller(app, plugin).clear()
        assertTrue(file.exists(), "newer than the installed plugin: Android may still be reading it")
        installed(versionCode = 6)
        SlicerInstaller(app, plugin).clear()
        assertFalse(file.exists())
    }

    private fun refused(why: String) {
        assertTrue(why in assertFailsWith<ApiException> { install() }.message!!, why)
        assertNull(started())
        assertFalse(file.exists())
    }

    @Test fun aDownloadThatIsNotThePublishedFileIsDeleted() {
        archiveIs(plugin, "pandy developer")
        served = apk.copyOf().also { it[1000] = 7 }
        refused("doesn't match the published file")
        served = apk + 1
        refused("larger than published")
        served = apk.copyOf(1000)
        refused("doesn't match the published file")
    }

    @Test fun aPluginSignedBySomeoneElseOrForAnotherAppIsDeleted() {
        archiveIs(plugin, "someone else")
        refused("different signature")
        archiveIs("io.github.gccammelli.pandy.slicer", "pandy developer") // the release build's plugin, not this testbed's
        refused("isn't made for this Pandy")
        shadowOf(app.packageManager).setPackageArchiveInfo(file.path, null) // not an APK at all
        refused("isn't made for this Pandy")
    }

    @Test fun aMissingOrUnusableReleaseIsReported() {
        releaseStatus = 404
        refused("isn't published yet")
        releaseStatus = 503
        refused("GitHub answered 503")
        releaseStatus = 200; release = releaseJson(sha256 = "")
        refused("no checksum")
        release = """{"assets":[]}"""
        refused("isn't published yet")
    }

    @Test fun signersMatchOnlyWhenBothAreKnownAndTheSame() {
        assertTrue(sameSigners(setOf("a"), setOf("a")))
        assertFalse(sameSigners(setOf("a"), setOf("b")))
        assertFalse(sameSigners(setOf("a"), setOf("a", "b")))
        assertFalse(sameSigners(emptySet(), emptySet()))
        assertEquals(setOf(sha("pandy developer".toByteArray())), signedBy("pandy developer", "x").signers())
        assertEquals(emptySet(), PackageInfo().signers())
    }
}

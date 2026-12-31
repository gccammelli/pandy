package io.github.gccammelli.pandy

import androidx.activity.ComponentActivity
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.getValue
import androidx.compose.runtime.setValue
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsSelected
import androidx.compose.ui.test.junit4.v2.createAndroidComposeRule
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onLast
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performTextInput
import io.github.gccammelli.pandy.studio.ui.STUDIO_TAB
import io.github.gccammelli.pandy.studio.ui.StudioPrint
import io.github.gccammelli.pandy.studio.ui.PluginDownload
import io.github.gccammelli.pandy.studio.ui.StudioPrintSheet
import io.github.gccammelli.pandy.studio.ui.spoolSource
import io.github.gccammelli.pandy.studio.ui.studioTrays
import io.github.gccammelli.pandy.studio.ui.trayLabel
import io.github.gccammelli.pandy.studio.ui.StudioScreen
import io.github.gccammelli.pandy.studio.ui.StudioSession
import io.github.gccammelli.pandy.studio.ui.StudioTab
import io.github.gccammelli.pandy.studio.ui.StudioTestHost
import io.github.gccammelli.pandy.ui.AppTheme
import io.github.gccammelli.pandy.ui.Nav
import io.github.gccammelli.pandy.ui.Tabs
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.jsonObject
import org.junit.After
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue
import kotlin.test.assertNull
import kotlinx.coroutines.launch

/** The Studio tab in Pandy's bottom bar: where it shows, getting the slicer, and the print sheet. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], qualifiers = "w411dp-h891dp")
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class StudioTabTest {
    @get:Rule(order = 0) val mainThreadState = MainThreadStateRule()
    @get:Rule(order = 1) val compose = createAndroidComposeRule<ComponentActivity>()

    private var host: StudioTestHost? = StudioTestHost()
    private var pluginInstalled = false
    private var installs = 0
    private var installError: Throwable? = null
    private var pluginVersion: String? = null
    private var latestPlugin: Result<PluginDownload> = Result.failure(ApiException("offline"))
    private var releaseReads = 0
    /** The releases updates were handed: the one Pandy checked, not another read. */
    private val updated = mutableListOf<PluginDownload>()
    /** Holds the release read or the download open until the test lets it go. */
    private var releaseGate: kotlinx.coroutines.CompletableDeferred<Unit>? = null
    private var downloadGate: kotlinx.coroutines.CompletableDeferred<Unit>? = null

    private val toasts = mutableListOf<String>()
    private val platform = object : PlatformUi {
        override val appVersion = "test"
        override fun openUrl(url: String) = Unit
        override fun toast(message: String) { toasts += message }
        override fun setDarkBars(dark: Boolean) = Unit
        override fun saveFile(name: String, mime: String, bytes: ByteArray, done: (Throwable?) -> Unit) = done(null)
        override fun openApp(androidPackage: String, storeUrl: String) = Unit
        override fun landscape(on: Boolean) = Unit
        override val canNotify = true
        override fun requestNotifications() = Unit
        override fun watchInBackground(on: Boolean) = Unit
        override fun pickImage(done: (ByteArray?) -> Unit) = done(null)
        override fun saveImage(jpeg: ByteArray, name: String, done: (Throwable?) -> Unit) = done(null)
        override val studio get() = host
        override fun phoneSlicerAvailable() = pluginInstalled
        override suspend fun installSlicerPlugin(progress: (Float) -> Unit) { installs++; progress(.5f); downloadGate?.await(); installError?.let { throw it } }
        override suspend fun updateSlicerPlugin(release: PluginDownload, progress: (Float) -> Unit) { updated += release; installSlicerPlugin(progress) }
        override fun slicerPluginVersion() = pluginVersion
        override suspend fun latestSlicerPlugin(): PluginDownload { releaseReads++; releaseGate?.await(); return latestPlugin.getOrThrow() }
    }

    private lateinit var st: UiState
    private var entities: Map<String, Entity> = emptyMap()
    private val printer get() = st.printers!!.single()

    @Before fun demo() {
        Repo.stop()
        val values = mutableMapOf("demo" to "true")
        Repo.init(PlatformStorage(object : KeyValue {
            override fun getString(key: String) = values[key]
            override fun putString(key: String, value: String?) { if (value == null) values.remove(key) else values[key] = value }
            override fun clear() = values.clear()
        }, object : SecretStore {
            private val secrets = mutableMapOf<String, String>()
            override fun get(key: String): String? = secrets[key]
            override fun set(key: String, value: String?) { if (value == null) secrets.remove(key) else secrets[key] = value }
        }, object : AppFiles {
            override fun read(name: String): ByteArray? = null
            override fun write(name: String, bytes: ByteArray) = Unit
            override fun delete(name: String) = Unit
        }))
        st = runBlocking {
            val backend = FakeHomeAssistant()
            for (field in listOf("ha", "extras")) Repo::class.java.getDeclaredField(field).apply { isAccessible = true }.set(Repo, backend)
            val infos = backend.printers()
            val states = infos.flatMap { Printer(it, emptyMap()).entityIds }.distinct().associateWith { id ->
                val e = json.parseToJsonElement(backend.get("/api/states/$id")).jsonObject
                Entity(id, e.s("state")!!, e["attributes"]!!.jsonObject)
            }
            entities = states
            UiState(on = true, printers = infos.map { Printer(it, states) }, live = true)
        }
        Repo.state.value = st
        Repo.seeModelsTip()
        StudioSession.reset(); Nav.stack.clear(); Nav.tab = 1
    }

    @After fun stop() { Repo.stop(); StudioSession.reset(); Nav.stack.clear(); Nav.tab = 1 }

    private fun show(content: @Composable () -> Unit) = compose.setContent { CompositionLocalProvider(LocalPlatform provides platform) { AppTheme(content) } }

    @Test fun pandyWithoutAPhoneSlicerHasNoStudioTab() {
        host = null
        Nav.tab = STUDIO_TAB // a tab that isn't there falls back to the last one
        show { Tabs(st, printer) }
        compose.onNodeWithText("Studio").assertDoesNotExist()
        compose.onAllNodesWithText("Me").onLast().assertExists()
    }

    @Test fun theStudioTabOffersTheSlicerUntilItIsInstalledThenOpensTheEditor() {
        show { Tabs(st, printer) }
        compose.onNodeWithText("Studio").performClick()
        compose.runOnIdle { assertEquals(STUDIO_TAB, Nav.tab) }
        compose.onNodeWithText("Get the slicer").assertExists()
        compose.onNodeWithText("What are you printing?").assertDoesNotExist()
        compose.onNodeWithText(io.github.gccammelli.pandy.studio.ui.SLICER_CONSENT).assertExists()
        compose.onNodeWithText("Download and install").assertExists() // nothing is fetched until it is tapped

        installError = ApiException("The slicer isn't published yet.")
        compose.onNodeWithText("Download and install").performClick()
        compose.waitUntil(5000) { compose.onAllNodesWithText("The slicer isn't published yet.").fetchSemanticsNodes().isNotEmpty() }
        compose.onNodeWithText("Download and install").assertIsEnabled()

        installError = null
        compose.onNodeWithText("Download and install").performClick()
        compose.waitUntil(5000) { compose.onAllNodesWithText("Install again").fetchSemanticsNodes().isNotEmpty() }
        compose.onNodeWithText("The slicer isn't published yet.").assertDoesNotExist()
        compose.onNodeWithText("Confirm the installation when Android asks. Studio opens here as soon as it is done.").assertExists()
        assertEquals(2, installs)

        pluginInstalled = true // Android finished installing it: the tab notices by itself
        compose.mainClock.advanceTimeBy(1500)
        compose.waitUntil(5000) { compose.onAllNodesWithText("What are you printing?").fetchSemanticsNodes().isNotEmpty() }
        compose.onNodeWithText("Get the slicer").assertDoesNotExist()
        // The connected printer (the demo's X1 Carbon) is the one Studio starts with.
        compose.waitUntil(5000) { compose.onAllNodesWithText("X1 Carbon").fetchSemanticsNodes().isNotEmpty() }
        compose.onNodeWithText("0.4 mm").assertExists()
        compose.onNodeWithText("Bambu Studio 02.08.02.61").assertExists()
        compose.onAllNodesWithText("Devices").onLast().assertExists() // the tab bar stays on Studio's first screen
    }

    @Test fun theSlicerDownloadGoesOnWhileAnotherTabIsOpen() {
        downloadGate = kotlinx.coroutines.CompletableDeferred()
        Nav.tab = STUDIO_TAB
        show { Tabs(st, printer) }
        compose.onNodeWithText("Download and install").performClick()
        compose.waitUntil(5000) { compose.onAllNodesWithText("Downloading… 50%").fetchSemanticsNodes().isNotEmpty() }
        evidence("get-slicer-downloading")
        compose.runOnIdle { Nav.tab = 1 }
        compose.waitUntil(5000) { compose.onAllNodesWithText("Get the slicer").fetchSemanticsNodes().isEmpty() }
        compose.runOnIdle { Nav.tab = STUDIO_TAB }
        compose.waitUntil(5000) { compose.onAllNodesWithText("Downloading… 50%").fetchSemanticsNodes().isNotEmpty() }
        assertEquals(1, installs)
        // It fails while another tab is open: said when the user comes back.
        compose.runOnIdle { Nav.tab = 1 }
        compose.waitForIdle()
        installError = ApiException("The slicer download failed (503).")
        compose.runOnIdle { downloadGate!!.complete(Unit) }
        compose.waitUntil(5000) { io.github.gccammelli.pandy.studio.ui.idleMain(); !io.github.gccammelli.pandy.studio.ui.SlicerDownload.busy }
        compose.runOnIdle { Nav.tab = STUDIO_TAB }
        compose.waitUntil(5000) { compose.onAllNodesWithText("The slicer download failed (503).").fetchSemanticsNodes().isNotEmpty() }
        compose.onNodeWithText("Download and install").assertExists()
    }

    @Test fun aFirstInstallThatEndsInAnotherTabLeavesNothingBehind() {
        val download = io.github.gccammelli.pandy.studio.ui.SlicerDownload
        Nav.tab = STUDIO_TAB
        show { Tabs(st, printer) }
        installError = ApiException("The slicer download failed (503).")
        compose.onNodeWithText("Download and install").performClick()
        compose.waitUntil(5000) { download.error != null }
        compose.runOnIdle { Nav.tab = 1 }
        compose.waitUntil(5000) { compose.onAllNodesWithText("Get the slicer").fetchSemanticsNodes().isEmpty() }
        pluginInstalled = true; pluginVersion = "0.1.5"; latestPlugin = Result.success(v015)
        compose.runOnIdle { download.handed = true; Nav.tab = STUDIO_TAB }
        compose.waitUntil(5000) { compose.onAllNodesWithText("What are you printing?").fetchSemanticsNodes().isNotEmpty() }
        compose.runOnIdle { assertNull(download.error); assertFalse(download.handed) }
    }

    @Test fun openingStudioLeavesAnUpdateBeingDownloadedAlone() {
        pluginInstalled = true; pluginVersion = "0.1.4"; latestPlugin = Result.success(v015)
        downloadGate = kotlinx.coroutines.CompletableDeferred()
        Nav.tab = STUDIO_TAB
        show { Tabs(st, printer) }
        compose.waitUntil(5000) { compose.onAllNodesWithText("Update slicer").fetchSemanticsNodes().isNotEmpty() }
        compose.onNodeWithText("Update slicer").performClick()
        compose.waitUntil(5000) { compose.onAllNodesWithText("Downloading… 50%").fetchSemanticsNodes().isNotEmpty() }
        compose.runOnIdle { Nav.tab = 1 }
        compose.waitUntil(5000) { compose.onAllNodesWithText("Update the slicer").fetchSemanticsNodes().isEmpty() }
        compose.runOnIdle { Nav.tab = STUDIO_TAB }
        compose.waitUntil(5000) { compose.onAllNodesWithText("Downloading… 50%").fetchSemanticsNodes().isNotEmpty() }
        assertEquals(1, installs)
    }

    @Test fun aFailureSaysNothingAboutALaterRelease() {
        pluginInstalled = true; pluginVersion = "0.1.4"; latestPlugin = Result.success(v015)
        downloadGate = kotlinx.coroutines.CompletableDeferred(); installError = ApiException("The slicer download failed (503).")
        Nav.tab = STUDIO_TAB
        show { Tabs(st, printer) }
        fun shown(text: String) = compose.onAllNodesWithText(text).fetchSemanticsNodes().isNotEmpty()
        compose.waitUntil(5000) { shown("Update slicer") }
        compose.onNodeWithText("Update slicer").performClick()
        compose.waitUntil(5000) { shown("Downloading… 50%") }
        // It fails while no card is there to see it.
        compose.runOnIdle { Nav.tab = 1 }
        compose.waitUntil(5000) { !shown("Update the slicer") }
        compose.runOnIdle { downloadGate!!.complete(Unit) }
        compose.waitUntil(5000) { io.github.gccammelli.pandy.studio.ui.idleMain(); !io.github.gccammelli.pandy.studio.ui.SlicerDownload.busy }
        compose.runOnIdle { Nav.tab = STUDIO_TAB }
        compose.waitUntil(5000) { shown("The slicer download failed (503).") } // still this release: said now
        compose.runOnIdle { Nav.tab = 1 }
        compose.waitUntil(5000) { !shown("Update the slicer") }
        compose.runOnIdle { StudioSession.pluginUpdate = v015.copy(version = "v0.1.6"); Nav.tab = STUDIO_TAB }
        compose.waitUntil(5000) { shown("Update the slicer") }
        assertFalse(shown("The slicer download failed (503)."))
    }

    @Test fun aSlicerDownloadCanBeCancelledAndStartedAgain() {
        downloadGate = kotlinx.coroutines.CompletableDeferred()
        Nav.tab = STUDIO_TAB
        show { Tabs(st, printer) }
        compose.onNodeWithText("Download and install").performClick()
        compose.waitUntil(5000) { compose.onAllNodesWithText("Downloading… 50%").fetchSemanticsNodes().isNotEmpty() }
        compose.onNodeWithText("Cancel").performClick()
        compose.waitUntil(5000) { compose.onAllNodesWithText("Download and install").fetchSemanticsNodes().isNotEmpty() }
        downloadGate!!.complete(Unit)
        compose.waitForIdle()
        compose.onNodeWithText("Install again").assertDoesNotExist()
        compose.onNodeWithText("Download and install").performClick()
        compose.waitUntil(5000) { compose.onAllNodesWithText("Install again").fetchSemanticsNodes().isNotEmpty() }
        assertEquals(2, installs)
    }

    @Test fun aCancelledDownloadCantChangeTheNextOne() {
        val download = io.github.gccammelli.pandy.studio.ui.SlicerDownload
        val gate = kotlinx.coroutines.CompletableDeferred<Unit>()
        var old: (Float) -> Unit = {}
        download.start { progress -> old = progress; progress(.9f); try { gate.await() } finally { progress(.95f) } }
        assertEquals(.9f, download.progress)
        download.cancel()
        download.start { progress -> progress(.1f); gate.await() }
        io.github.gccammelli.pandy.studio.ui.idleMain() // the first one ends only now
        old(.99f)
        assertTrue(download.busy); assertEquals(.1f, download.progress); assertNull(download.error)
    }

    @Test fun notNowStopsTheUpdateBeingDownloaded() {
        pluginVersion = "0.1.4"; StudioSession.pluginUpdate = v015; latestPlugin = Result.success(v015)
        downloadGate = kotlinx.coroutines.CompletableDeferred()
        var closed = 0
        show { io.github.gccammelli.pandy.studio.ui.UpdateSlicer(onClose = { closed++ }) }
        compose.onNodeWithText("Update slicer").performClick()
        compose.waitUntil(5000) { compose.onAllNodesWithText("Downloading… 50%").fetchSemanticsNodes().isNotEmpty() }
        compose.onNodeWithText("Not now").performClick()
        compose.runOnIdle { assertEquals(1, closed); assertFalse(io.github.gccammelli.pandy.studio.ui.SlicerDownload.busy) }
        downloadGate!!.complete(Unit)
        compose.waitForIdle()
        assertNull(StudioSession.pluginInstalling)
    }

    @Test fun everyScreenOfTheTabWaitsForAFileBeingOpened() {
        pluginInstalled = true
        val s = loadedStudio()
        s.addSample("cube", io.github.gccammelli.pandy.studio.model.Shapes.box(10f, 10f, 10f))
        val reads = java.util.concurrent.LinkedBlockingQueue<Runnable>()
        StudioSession.reading = object : kotlinx.coroutines.CoroutineDispatcher() {
            override fun dispatch(context: kotlin.coroutines.CoroutineContext, block: Runnable) { reads += block }
        }
        show { StudioTab(printer) }
        fun shown(text: String) = compose.onAllNodesWithText(text).fetchSemanticsNodes().isNotEmpty()
        val screens = listOf(StudioScreen.Home to "What are you printing?", StudioScreen.Plate to "Slice", StudioScreen.Settings() to "Print settings", StudioScreen.About to "About the engine")
        for ((screen, text) in screens) {
            compose.runOnIdle { if (screen != StudioScreen.Home) StudioSession.nav.go(screen) }
            compose.mainClock.advanceTimeBy(1000)
            assertTrue(shown(text), "$screen")
            compose.runOnIdle { StudioSession.offer(s, StudioSession.nav, listOf(Triple("bad.stl", byteArrayOf(1), 1))); StudioSession.answer(false) }
            compose.waitForIdle()
            compose.mainClock.advanceTimeBy(1000)
            assertTrue(shown("Opening") && shown("bad.stl"), "$screen"); assertFalse(shown(text), "$screen can still be used")
            reads.remove().run()
            compose.waitUntil(5000) { io.github.gccammelli.pandy.studio.ui.idleMain(); StudioSession.opening == null }
            compose.mainClock.advanceTimeBy(1000)
            assertTrue(shown(text), "$screen"); assertFalse(shown("Opening"), "$screen")
        }
    }

    /** The demo X1 Carbon, idle, with another nozzle type reported (the Bambu Lab integration's sensor state). */
    private fun withNozzle(type: String, entities: Map<String, Entity> = this.entities, info: PrinterInfo = printer.info): Printer {
        fun state(key: String, value: String) = info.ids.getValue(key).let { it to Entity(it, value, kotlinx.serialization.json.JsonObject(emptyMap())) }
        return Printer(info, entities + state("sensor.nozzle_type", type) + state("sensor.print_status", "idle"))
    }

    /** Saves what the screen shows for the pull request, when PANDY_FLOW_EVIDENCE names a folder. */
    private fun evidence(name: String) {
        val dir = System.getenv("PANDY_FLOW_EVIDENCE") ?: return
        compose.mainClock.advanceTimeBy(500) // the sheet slides in
        compose.runOnIdle {
            // The topmost window: a sheet is a dialog of its own.
            val view = android.view.inspector.WindowInspector.getGlobalWindowViews().last()
            val bmp = android.graphics.Bitmap.createBitmap(view.width, view.height, android.graphics.Bitmap.Config.ARGB_8888)
            view.draw(android.graphics.Canvas(bmp))
            java.io.File(dir).apply { mkdirs() }.resolve("$name.png").outputStream().use { bmp.compress(android.graphics.Bitmap.CompressFormat.PNG, 100, it) }
        }
    }

    private val v015 = PluginDownload("https://github.com/gccammelli/pandy-slicer-plugin/releases/download/v0.1.5/pandy-slicer-plugin.apk",
        "ab".repeat(32), 92_000_000, "v0.1.5")

    @Test fun studioOffersANewerSlicerAndUpdatesItThroughTheCheckedInstaller() {
        pluginInstalled = true; pluginVersion = "0.1.4"; latestPlugin = Result.success(v015)
        Nav.tab = STUDIO_TAB
        show { Tabs(st, printer) }
        compose.waitUntil(5000) { compose.onAllNodesWithText("Update the slicer").fetchSemanticsNodes().isNotEmpty() }
        compose.onNodeWithText("You have 0.1.4; 0.1.5 is available.", substring = true).assertExists()
        evidence("studio-home-update")
        compose.onNodeWithText("Update slicer").performClick()
        compose.waitUntil(5000) { installs == 1 }
        assertEquals(listOf(v015), updated, "the release that was checked is the one installed")
        compose.waitUntil(5000) { compose.onAllNodesWithText("Confirm the update when Android asks, then slice again.").fetchSemanticsNodes().isNotEmpty() }
        pluginVersion = "0.1.5" // Android installed it: the offer goes
        compose.mainClock.advanceTimeBy(1500)
        compose.waitUntil(5000) { compose.onAllNodesWithText("Update the slicer").fetchSemanticsNodes().isEmpty() }
        assertEquals(2, releaseReads, "once when Studio opens, once more when Update slicer is tapped, none for the download")
    }

    private fun noOffer(latest: Result<PluginDownload>) {
        pluginInstalled = true; pluginVersion = "0.1.5"; latestPlugin = latest
        Nav.tab = STUDIO_TAB
        show { Tabs(st, printer) }
        compose.waitUntil(5000) { compose.onAllNodesWithText("What are you printing?").fetchSemanticsNodes().isNotEmpty() }
        compose.waitForIdle()
        compose.onNodeWithText("Update the slicer").assertDoesNotExist()
        assertEquals(1, releaseReads)
    }

    @Test fun noUpdateIsOfferedOffline() = noOffer(Result.failure(ApiException("offline")))
    @Test fun noUpdateIsOfferedForTheSameVersion() = noOffer(Result.success(v015))

    @Test fun theUpdateShowsItsProgressAndWorksWithoutKnowingTheInstalledVersion() {
        pluginVersion = null; latestPlugin = Result.success(v015)
        releaseGate = kotlinx.coroutines.CompletableDeferred(); downloadGate = kotlinx.coroutines.CompletableDeferred()
        show { io.github.gccammelli.pandy.studio.ui.UpdateSlicer() }
        compose.onNodeWithText("Pandy installs the newest slicer published on GitHub. It is downloaded from GitHub", substring = true).assertExists()
        compose.onNodeWithText("Update slicer").performClick()
        compose.waitUntil(5000) { compose.onAllNodesWithText("Checking…").fetchSemanticsNodes().isNotEmpty() }
        releaseGate!!.complete(Unit)
        compose.waitUntil(5000) { compose.onAllNodesWithText("Downloading… 50%").fetchSemanticsNodes().isNotEmpty() }
        downloadGate!!.complete(Unit)
        compose.waitUntil(5000) { compose.onAllNodesWithText("Update again").fetchSemanticsNodes().isNotEmpty() }
        assertEquals(1, installs)
    }

    @Test fun theCheckRunsOncePerSessionAndNotWithoutAPlatformThatCanUpdate() = runBlocking {
        val bare = object : PlatformUi {
            override val appVersion = "test"
            override fun openUrl(url: String) = Unit
            override fun toast(message: String) = Unit
            override fun setDarkBars(dark: Boolean) = Unit
            override fun saveFile(name: String, mime: String, bytes: ByteArray, done: (Throwable?) -> Unit) = done(null)
            override fun openApp(androidPackage: String, storeUrl: String) = Unit
            override fun landscape(on: Boolean) = Unit
            override val canNotify = true
            override fun requestNotifications() = Unit
            override fun watchInBackground(on: Boolean) = Unit
            override fun pickImage(done: (ByteArray?) -> Unit) = done(null)
            override fun saveImage(jpeg: ByteArray, name: String, done: (Throwable?) -> Unit) = done(null)
        }
        assertNull(bare.slicerPluginVersion())
        assertEquals("The slicer plugin is not available on this device.", kotlin.runCatching { bare.latestSlicerPlugin() }.exceptionOrNull()?.message)
        assertEquals("The slicer plugin is not available on this device.", kotlin.runCatching { bare.updateSlicerPlugin(v015) {} }.exceptionOrNull()?.message)
        pluginVersion = "0.1.4"; latestPlugin = Result.success(v015)
        io.github.gccammelli.pandy.studio.ui.checkPluginUpdate(platform)
        io.github.gccammelli.pandy.studio.ui.checkPluginUpdate(platform)
        assertEquals(1, releaseReads); assertEquals(v015, StudioSession.pluginUpdate)
        StudioSession.reset(); pluginVersion = null
        io.github.gccammelli.pandy.studio.ui.checkPluginUpdate(platform)
        assertEquals(1, releaseReads, "no plugin installed: nothing to update"); assertNull(StudioSession.pluginUpdate)
    }

    @Test fun anUpdateHandedToAndroidIsReconciledWithoutReadingTheReleaseAgain() {
        StudioSession.pluginUpdate = v015; StudioSession.pluginInstalling = "v0.1.5"
        pluginVersion = null
        assertFalse(io.github.gccammelli.pandy.studio.ui.reconcilePluginUpdate(platform), "can't tell: not done")
        pluginVersion = "0.1.4"
        assertFalse(io.github.gccammelli.pandy.studio.ui.reconcilePluginUpdate(platform), "not installed yet")
        assertEquals(v015, StudioSession.pluginUpdate)
        pluginVersion = "0.1.5"
        assertTrue(io.github.gccammelli.pandy.studio.ui.reconcilePluginUpdate(platform))
        assertNull(StudioSession.pluginUpdate); assertNull(StudioSession.pluginInstalling)
        assertFalse(io.github.gccammelli.pandy.studio.ui.reconcilePluginUpdate(platform), "nothing waiting")
        assertEquals(0, releaseReads)
    }

    @Test fun aCheckCutShortIsDoneAgainNextTime() = runBlocking {
        pluginVersion = "0.1.4"; latestPlugin = Result.success(v015)
        releaseGate = kotlinx.coroutines.CompletableDeferred()
        val job = launch { io.github.gccammelli.pandy.studio.ui.checkPluginUpdate(platform) }
        while (releaseReads == 0) kotlinx.coroutines.yield()
        job.cancel(); job.join()
        assertFalse(StudioSession.pluginChecked, "left Studio mid-read: not counted")
        releaseGate = null
        io.github.gccammelli.pandy.studio.ui.checkPluginUpdate(platform)
        assertTrue(StudioSession.pluginChecked); assertEquals(v015, StudioSession.pluginUpdate)
    }

    @Test fun theHomeOfferCanBeDismissedAndTheWatchStopsAfterAWhile() {
        pluginInstalled = true; pluginVersion = "0.1.4"; latestPlugin = Result.success(v015)
        Nav.tab = STUDIO_TAB
        show { Tabs(st, printer) }
        compose.waitUntil(5000) { compose.onAllNodesWithText("Update the slicer").fetchSemanticsNodes().isNotEmpty() }
        compose.onNodeWithText("Not now").performClick()
        compose.waitUntil(5000) { compose.onAllNodesWithText("Update the slicer").fetchSemanticsNodes().isEmpty() }
        assertNull(StudioSession.pluginUpdate)
    }

    @Test fun theInstallWatchGivesUpWhenTheInstallerWasCancelledAndStartsAgainForARetry() {
        pluginVersion = "0.1.4"; latestPlugin = Result.success(v015)
        val s = loadedStudio()
        s.state = FAILED
        compose.mainClock.autoAdvance = false
        show { io.github.gccammelli.pandy.studio.ui.UpdateSlicer("too old", onClose = {}) }
        compose.onNodeWithText("Update slicer").performClick()
        compose.mainClock.advanceTimeBy(1000)
        compose.waitUntil(5000) { StudioSession.pluginInstalling != null }
        compose.mainClock.advanceTimeBy((io.github.gccammelli.pandy.studio.ui.INSTALL_WATCH_SECONDS + 5) * 1000L)
        assertEquals(FAILED, s.state)
        assertEquals("v0.1.5", StudioSession.pluginInstalling)
        // Update again, the same release: a new watch, which sees it once Android installs it.
        compose.mainClock.autoAdvance = true
        compose.onNodeWithText("Update again").performClick()
        compose.waitUntil(5000) { installs == 2 }
        pluginVersion = "0.1.5"
        compose.mainClock.advanceTimeBy(1500)
        compose.waitUntil(5000) { s.state == SLICE_IDLE }
        assertNull(StudioSession.pluginInstalling)
    }

    /** Studio started for the session, its profiles loaded (loading resets the slice state). */
    private fun loadedStudio(): io.github.gccammelli.pandy.studio.studio.Studio {
        val s = StudioSession.start(host!!, "Bambu Lab X1 Carbon 0.4 nozzle")
        val deadline = System.currentTimeMillis() + 10_000
        while ((s.printer == null || s.loading) && System.currentTimeMillis() < deadline) {
            org.robolectric.shadows.ShadowLooper.idleMainLooper(); Thread.sleep(10)
        }
        check(s.printer != null) { "Studio didn't load: ${s.loadError}" }
        return s
    }

    private val FAILED = io.github.gccammelli.pandy.studio.studio.SliceState.Failed("too old", pluginUpdate = true)
    private val SLICE_IDLE = io.github.gccammelli.pandy.studio.studio.SliceState.Idle

    @Test fun anInstalledUpdateLeavesARunningSliceAlone() {
        pluginVersion = "0.1.5"; StudioSession.pluginInstalling = "v0.1.5"
        val s = loadedStudio()
        val running = io.github.gccammelli.pandy.studio.studio.SliceState.Running("Slicing", null)
        s.state = running
        assertTrue(io.github.gccammelli.pandy.studio.ui.reconcilePluginUpdate(platform))
        assertEquals(running, s.state)
    }

    @Test fun tappingUpdateAfterAndroidInstalledItJustClearsTheOffer() {
        pluginVersion = "0.1.4"; StudioSession.pluginUpdate = v015; StudioSession.pluginInstalling = "v0.1.5"
        show { io.github.gccammelli.pandy.studio.ui.UpdateSlicer() }
        pluginVersion = "0.1.5"
        compose.onNodeWithText("Update again").performClick()
        compose.waitUntil(5000) { StudioSession.pluginInstalling == null }
        assertEquals(0, installs); assertEquals(0, releaseReads)
        assertNull(StudioSession.pluginUpdate)
    }

    @Test fun anInstallThatFinishesDuringTheRetrysReleaseReadIsNotDownloadedAgain() {
        pluginVersion = "0.1.4"; StudioSession.pluginUpdate = v015; StudioSession.pluginInstalling = "v0.1.5"
        latestPlugin = Result.success(v015); releaseGate = kotlinx.coroutines.CompletableDeferred()
        show { io.github.gccammelli.pandy.studio.ui.UpdateSlicer() }
        compose.onNodeWithText("Update again").performClick()
        compose.waitUntil(5000) { releaseReads == 1 }
        pluginVersion = "0.1.5" // Android finishes while the release is read
        releaseGate!!.complete(Unit)
        compose.waitUntil(5000) { StudioSession.pluginInstalling == null }
        assertEquals(0, installs)
    }

    @Test fun aNewerReleaseReplacesTheNoNewerNotice() {
        pluginVersion = "0.1.5"; StudioSession.pluginUpdate = v015.copy(version = "v0.1.6")
        latestPlugin = Result.success(v015)
        show { io.github.gccammelli.pandy.studio.ui.UpdateSlicer("too old", onClose = {}) }
        compose.onNodeWithText("Update slicer").performClick()
        compose.waitUntil(5000) { StudioSession.notice == "No newer slicer is published yet. Try again later." }
        latestPlugin = Result.success(v015.copy(version = "v0.1.6")) // published since
        StudioSession.pluginUpdate = v015.copy(version = "v0.1.6")
        compose.onNodeWithText("Update slicer").performClick()
        compose.waitUntil(5000) { installs == 1 }
        assertNull(StudioSession.notice)
    }

    @Test fun aStaleOfferSaysNothingNewerAfterItsCardGoes() {
        pluginInstalled = true; pluginVersion = "0.1.5"; StudioSession.pluginUpdate = v015; StudioSession.pluginChecked = true
        latestPlugin = Result.success(v015)
        Nav.tab = STUDIO_TAB
        show { Tabs(st, printer) }
        compose.waitUntil(5000) { compose.onAllNodesWithText("Update slicer").fetchSemanticsNodes().isNotEmpty() }
        compose.onNodeWithText("Update slicer").performClick()
        compose.waitUntil(5000) { compose.onAllNodesWithText("Update the slicer").fetchSemanticsNodes().isEmpty() }
        compose.onNodeWithText("No newer slicer is published yet. Try again later.").assertExists()
        // A newer one is offered later: its card doesn't start with the old answer.
        compose.runOnIdle { StudioSession.notice = null; StudioSession.pluginUpdate = v015.copy(version = "v0.1.6") }
        compose.waitUntil(5000) { compose.onAllNodesWithText("Update the slicer").fetchSemanticsNodes().isNotEmpty() }
        compose.onNodeWithText("No newer slicer is published yet. Try again later.").assertDoesNotExist()
    }

    @Test fun anUpdateInstalledWhileStudioWasAwayClearsItsOfferAndTheFailureItWasFor() {
        pluginInstalled = true; pluginVersion = "0.1.5"; latestPlugin = Result.success(v015)
        StudioSession.pluginUpdate = v015; StudioSession.pluginInstalling = "v0.1.5"
        val s = StudioSession.start(host!!, "Bambu Lab X1 Carbon 0.4 nozzle")
        s.state = io.github.gccammelli.pandy.studio.studio.SliceState.Failed("too old", pluginUpdate = true)
        Nav.tab = STUDIO_TAB
        show { Tabs(st, printer) }
        compose.waitUntil(5000) { s.state == io.github.gccammelli.pandy.studio.studio.SliceState.Idle }
        assertNull(StudioSession.pluginUpdate); assertNull(StudioSession.pluginInstalling)
    }

    @Test fun anUpdateFromTheFailedSliceClearsTheFailureOnceInstalled() {
        pluginVersion = "0.1.4"; latestPlugin = Result.success(v015)
        val s = loadedStudio()
        s.state = FAILED
        show { io.github.gccammelli.pandy.studio.ui.UpdateSlicer("too old", onClose = {}) }
        compose.onNodeWithText("Update slicer").performClick()
        compose.waitUntil(5000) { compose.onAllNodesWithText("Update again").fetchSemanticsNodes().isNotEmpty() }
        assertEquals(FAILED, s.state, "Android hasn't installed it yet (or the user cancelled): the offer stays")
        pluginVersion = "0.1.5"
        compose.mainClock.advanceTimeBy(1500)
        compose.waitUntil(5000) { s.state == SLICE_IDLE }
    }

    @Test fun aSliceThePluginIsTooOldForOffersTheUpdateRightThere() {
        pluginVersion = "0.1.4"; StudioSession.pluginUpdate = v015
        var closed = 0
        show { io.github.gccammelli.pandy.studio.ui.UpdateSlicer("Your printer has High Flow nozzles, and this version of the Pandy slicer " +
            "plugin only slices for Standard ones. Update the Pandy slicer plugin and slice again.", onClose = { closed++ }) }
        compose.onNodeWithText("You have 0.1.4; 0.1.5 is available.", substring = true).assertExists()
        evidence("plate-too-old-update")
        // Nothing newer published yet: the same plugin isn't downloaded again.
        latestPlugin = Result.success(v015.copy(version = "v0.1.4"))
        compose.onNodeWithText("Update slicer").performClick()
        compose.waitUntil(5000) { compose.onAllNodesWithText("No newer slicer is published yet. Try again later.").fetchSemanticsNodes().isNotEmpty() }
        assertEquals(0, installs)
        assertNull(StudioSession.pluginUpdate, "the stale offer goes")
        latestPlugin = Result.success(v015)
        installError = ApiException("The slicer download doesn't match the published file; not installing it.")
        compose.onNodeWithText("Update slicer").performClick()
        compose.waitUntil(5000) { compose.onAllNodesWithText("The slicer download doesn't match the published file; not installing it.").fetchSemanticsNodes().isNotEmpty() }
        compose.onNodeWithText("Update slicer").assertExists() // nothing installed: try again
        compose.onNodeWithText("Not now").performClick()
        assertEquals(1, closed)
    }

    @Test fun thePrintSheetSaysWhichNozzlesThePlateIsFor() {
        // The real sheet, which checks the printer. Repo keeps the storage of whichever test started it first.
        val store = Repo::class.java.getDeclaredField("store").apply { isAccessible = true }.get(Repo) as PlatformStorage
        val demo = store.settings.getString("demo")
        store.settings.putString("demo", null)
        try {
            val hf = withNozzle("high_flow_hardened_steel")
            val pla = listOf(mapOf("id" to "1", "type" to "PLA", "color" to "#00AE42"))
            Nav.tab = STUDIO_TAB
            val forHighFlow = StudioPrint(byteArrayOf(1), "Cube.gcode.3mf", "Bambu Lab X1 Carbon 0.4 nozzle", pla, listOf("High Flow"))
            var print by androidx.compose.runtime.mutableStateOf(forHighFlow)
            show { StudioPrintSheet(print, hf) {} }
            compose.onNodeWithText("${hf.name} · X1 Carbon 0.4 nozzle · High Flow").assertExists()
            compose.onNodeWithText("This plate was sliced", substring = true).assertDoesNotExist()
            evidence("print-sheet-high-flow")
            // A plate sliced for Standard nozzles (before Pandy knew about them) is not sent to a High Flow one: the printer would refuse it.
            print = StudioPrint(byteArrayOf(1), "Cube.gcode.3mf", "Bambu Lab X1 Carbon 0.4 nozzle", pla)
            compose.onNodeWithText("${hf.name} · X1 Carbon 0.4 nozzle").assertExists()
            compose.onNodeWithText("This plate was sliced for Standard nozzles, and ${hf.name} has High Flow nozzles. Slice it again in Studio.").assertExists()
            evidence("print-sheet-standard-plate-on-high-flow")
        } finally { store.settings.putString("demo", demo) }
    }

    @Test fun studioShowsTheConnectedPrintersHighFlowNozzle() {
        pluginInstalled = true
        val hf = withNozzle("high_flow_hardened_steel")
        Nav.tab = STUDIO_TAB
        show { Tabs(st.copy(printers = listOf(hf)), hf) }
        compose.waitUntil(5000) { compose.onAllNodesWithText("0.4 mm · HF").fetchSemanticsNodes().isNotEmpty() }
        evidence("studio-home-high-flow")
    }

    @Test fun thePrintSheetRepeatsWhatTheSlicerWarnedAbout() {
        val warning = "It seems object ninja has floating regions. Please re-orient the object or enable support generation."
        val pla = listOf(mapOf("id" to "1", "type" to "PLA", "color" to "#00AE42"))
        var print by androidx.compose.runtime.mutableStateOf(StudioPrint(byteArrayOf(1), "ninja.gcode.3mf", "Bambu Lab X1 Carbon 0.4 nozzle", pla))
        Nav.tab = STUDIO_TAB
        show { StudioPrintSheet(print, printer) {} }
        compose.onNodeWithText(warning).assertDoesNotExist()
        evidence("print-sheet-without-warning")
        print = StudioPrint(byteArrayOf(1), "ninja.gcode.3mf", "Bambu Lab X1 Carbon 0.4 nozzle", pla, warnings = listOf(warning))
        compose.onNodeWithText(warning).assertExists()
        evidence("print-sheet-floating-regions")
        // It informs; printing still only asks to confirm.
        compose.onNodeWithText("Print (demo)").performClick()
        compose.onNodeWithText("Start demo print?").assertExists()
    }

    @Test @Config(qualifiers = "w360dp-h640dp") fun onASmallPhoneManyWarningsLeaveThePrintSheetsButtonInReach() {
        val warnings = List(20) { "It seems object ninja $it has floating regions. Please re-orient the object or enable support generation." }
        val pla = listOf(mapOf("id" to "1", "type" to "PLA", "color" to "#00AE42"))
        Nav.tab = STUDIO_TAB
        show { StudioPrintSheet(StudioPrint(byteArrayOf(1), "ninja.gcode.3mf", "Bambu Lab X1 Carbon 0.4 nozzle", pla, warnings = warnings), printer) {} }
        evidence("print-sheet-many-warnings-small")
        compose.onNodeWithText("Print (demo)").assertIsDisplayed().performClick()
        compose.onNodeWithText("Start demo print?").assertIsDisplayed()
    }

    @Test fun thePrintSheetGivesEachFilamentItsOwnSpool() {
        val store = Repo::class.java.getDeclaredField("store").apply { isAccessible = true }.get(Repo) as PlatformStorage
        val demo = store.settings.getString("demo")
        store.settings.putString("demo", null) // the real sheet, which checks the printer
        try {
            val (first, second) = printer.loadedSpools().filter { it.second.externalId == null }.take(2)
            fun filament(id: Int, spool: Spool) = mapOf("id" to "$id", "type" to spool.type, "color" to "#%06X".format(spool.color.toInt() and 0xFFFFFF))
            val print = StudioPrint(byteArrayOf(1), "Two.gcode.3mf", "Bambu Lab X1 Carbon 0.4 nozzle", listOf(filament(1, second.second), filament(3, first.second)))
            assertEquals(listOf(second.first, first.first), studioTrays(print, printer))
            Nav.tab = STUDIO_TAB
            show { StudioPrintSheet(print, printer) {} }
            compose.onNodeWithText("1 · ${second.second.type}").assertExists(); compose.onNodeWithText("3 · ${first.second.type}").assertExists()
            compose.onNodeWithText("prints from this spool too", substring = true).assertDoesNotExist()
            evidence("several-filaments-print")
            // The first one's spool chosen for both is allowed, and said.
            compose.onNodeWithText("1 · ${second.second.type}").performClick()
            compose.onAllNodesWithText(trayLabel(first.first)).onLast().performClick()
            compose.onNodeWithText("Filament 3 prints from this spool too.").assertExists()
            compose.onNodeWithText("Filament 1 prints from this spool too.").assertExists()
        } finally { store.settings.putString("demo", demo) }
    }

    /** A spool that can't print its filament says why, and the plate can't be sent until it's replaced. */
    @Test fun thePrintSheetRefusesASpoolAPlateWithSeveralFilamentsCantPrintFrom() {
        val store = Repo::class.java.getDeclaredField("store").apply { isAccessible = true }.get(Repo) as PlatformStorage
        val demo = store.settings.getString("demo")
        store.settings.putString("demo", null)
        try {
            val idle = printer.info.ids.getValue("sensor.print_status").let { Printer(printer.info, entities + (it to Entity(it, "idle", kotlinx.serialization.json.JsonObject(emptyMap())))) }
            val (first, second) = idle.loadedSpools().filter { it.second.externalId == null }.take(2)
            fun filament(id: Int, spool: Spool) = mapOf("id" to "$id", "type" to spool.type, "color" to "#%06X".format(spool.color.toInt() and 0xFFFFFF))
            Nav.tab = STUDIO_TAB
            show { StudioPrintSheet(StudioPrint(byteArrayOf(1), "Two.gcode.3mf", "Bambu Lab X1 Carbon 0.4 nozzle", listOf(filament(1, first.second), filament(2, second.second)), nozzles = listOf("left", null)), idle) {} }
            compose.onNodeWithText("1 · ${first.second.type} · left nozzle").assertExists()
            compose.onNodeWithText("Printer access code").performTextInput("12345678")
            compose.onAllNodesWithText("Print").onLast().assertIsEnabled() // the first is the title
            compose.onNodeWithText("2 · ${second.second.type}").performClick()
            compose.onAllNodesWithText("External spool").onLast().performClick()
            compose.onNodeWithText("A plate with several filaments takes them all from an AMS, not from an external spool.").assertExists()
            compose.onAllNodesWithText("Print").onLast().assertIsNotEnabled()
        } finally { store.settings.putString("demo", demo) }
    }

    @Test fun thePrintSheetNamesTheFilamentNoSpoolIsLoadedFor() {
        val store = Repo::class.java.getDeclaredField("store").apply { isAccessible = true }.get(Repo) as PlatformStorage
        val demo = store.settings.getString("demo")
        store.settings.putString("demo", null)
        try {
            val pps = List(2) { mapOf("id" to "${it + 1}", "type" to "PPS", "color" to "#FF0000") }
            Nav.tab = STUDIO_TAB
            show { StudioPrintSheet(StudioPrint(byteArrayOf(1), "Two.gcode.3mf", "Bambu Lab X1 Carbon 0.4 nozzle", pps), printer) {} }
            assertEquals(2, compose.onAllNodesWithText("No matching filament loaded", substring = true).fetchSemanticsNodes().size)
            compose.onNodeWithText("prints from this spool too", substring = true).assertDoesNotExist()
            compose.onAllNodesWithText("Print").onLast().assertIsNotEnabled()
        } finally { store.settings.putString("demo", demo) }
    }

    @Test fun aLoadedSpoolCanBeAddedAsAnotherFilament() {
        val studio = io.github.gccammelli.pandy.studio.ui.loadedStudio(StudioTestHost(profilesWithFilamentIds()), "Bambu Lab X1 Carbon 0.4 nozzle")
        val (tray, spool) = printer.loadedSpools().first { it.second.type == "PLA" && it.second.externalId == null }
        show { io.github.gccammelli.pandy.studio.ui.FilamentSheet(studio, 1, printer) {} }
        compose.onNodeWithText("A${tray + 1}").performClick()
        compose.runOnIdle {
            assertEquals(listOf(null, tray), listOf(studio.spoolOf(0)?.tray, studio.spoolOf(1)?.tray))
            assertEquals(colorHex(spool.color), studio.filaments[1].second)
        }
    }

    /** The side of the spool's AMS goes before the one tapped on the sheet, or the print sheet would refuse the spool. */
    @Test fun aLoadedSpoolBringsItsOwnNozzleToANewFilament() {
        val profiles = profilesWithFilamentIds().entries.associate { (k, v) -> k to v.replace("X1 Carbon", "X2D").replace("\"nozzle_diameter\":[\"0.4\"]", "\"nozzle_diameter\":[\"0.4\",\"0.4\"]") }
        val ams = printer.info.ams.map { it.copy(ids = it.ids + ("sensor.connected_nozzle" to "sensor.fed_nozzle")) }
        val two = Printer(printer.info.copy(model = "X2D", ams = ams), entities + ("sensor.fed_nozzle" to Entity("sensor.fed_nozzle", "right", kotlinx.serialization.json.JsonObject(emptyMap()))))
        val studio = io.github.gccammelli.pandy.studio.ui.loadedStudio(StudioTestHost(profiles), "Bambu Lab X2D 0.4 nozzle")
        val (tray, _) = two.loadedSpools().first { it.second.type == "PLA" && it.second.externalId == null }
        show { io.github.gccammelli.pandy.studio.ui.FilamentSheet(studio, 1, two) {} }
        compose.onNodeWithText("Left").performClick()
        compose.onNodeWithText("A${tray + 1}").performClick()
        compose.runOnIdle { assertEquals("right", studio.spoolOf(1)?.nozzle); assertNull(studio.chosenNozzle(1)) }
    }

    /** A spool whose AMS doesn't say its side leaves the filament on the side chosen for it. */
    @Test fun aLoadedSpoolOfUnknownSideKeepsTheChosenNozzle() {
        val profiles = profilesWithFilamentIds().entries.associate { (k, v) -> k to v.replace("X1 Carbon", "X2D").replace("\"nozzle_diameter\":[\"0.4\"]", "\"nozzle_diameter\":[\"0.4\",\"0.4\"]") }
        val two = Printer(printer.info.copy(model = "X2D"), entities)
        val studio = io.github.gccammelli.pandy.studio.ui.loadedStudio(StudioTestHost(profiles), "Bambu Lab X2D 0.4 nozzle")
        studio.setFilament(1, studio.filaments[0].first, "#FFFFFF"); studio.chooseNozzle(1, "left")
        val (tray, _) = two.loadedSpools().first { it.second.type == "PLA" && it.second.externalId == null }
        show { io.github.gccammelli.pandy.studio.ui.FilamentSheet(studio, 1, two) {} }
        compose.onNodeWithText("A${tray + 1}").performClick()
        compose.runOnIdle { assertEquals(tray, studio.spoolOf(1)?.tray); assertNull(studio.spoolOf(1)?.nozzle); assertEquals("left", studio.chosenNozzle(1)) }
    }

    /** A new colour, and then another profile, for a filament a spool put on the right nozzle. */
    @Test fun aFilamentKeepsItsSideWhenTheSheetChangesItsColour() {
        val profiles = profilesWithFilamentIds().entries.associate { (k, v) -> k to v.replace("X1 Carbon", "X2D").replace("\"nozzle_diameter\":[\"0.4\"]", "\"nozzle_diameter\":[\"0.4\",\"0.4\"]") }
        val studio = io.github.gccammelli.pandy.studio.ui.loadedStudio(StudioTestHost(profiles), "Bambu Lab X2D 0.4 nozzle")
        val preset = studio.filaments[0].first
        studio.setFilament(1, preset, "#FFFFFF", io.github.gccammelli.pandy.studio.studio.SpoolSource("S1", 0, "PLA", 0xFFFFFFFF, "GFA00", "right"))
        var slot by androidx.compose.runtime.mutableStateOf(1)
        var closed by androidx.compose.runtime.mutableStateOf(false)
        show { if (!closed) androidx.compose.runtime.key(slot) { io.github.gccammelli.pandy.studio.ui.FilamentSheet(studio, slot) { closed = true } } }
        for (colour in listOf("#C12E1F", "#00AE42")) { // one from each row
            compose.onNodeWithContentDescription("Colour $colour").performClick().assertIsSelected()
            compose.runOnIdle { assertEquals(colour, studio.filaments[1].second); assertEquals("right", studio.chosenNozzle(1)) }
        }
        compose.onAllNodesWithText(preset.name.substringBefore(" @")).onLast().performClick()
        compose.runOnIdle { assertEquals("right", studio.chosenNozzle(1)); slot = 2; closed = false }
        // A colour tapped for a filament not added yet changes none.
        compose.onNodeWithContentDescription("Colour #FFFFFF").performClick()
        compose.onNodeWithContentDescription("Colour #00AE42").performClick()
        compose.runOnIdle { assertEquals(2, studio.filaments.size); assertEquals("#00AE42", studio.filaments[1].second) }
    }

    @Test fun thePrintSheetSaysToLoadAFilamentWhenNothingIsLoaded() {
        val store = Repo::class.java.getDeclaredField("store").apply { isAccessible = true }.get(Repo) as PlatformStorage
        val demo = store.settings.getString("demo")
        store.settings.putString("demo", null)
        try {
            val empty = Printer(printer.info.copy(ams = emptyList(), external = emptyList()), entities)
            val two = List(2) { mapOf("id" to "${it + 1}", "type" to "PLA", "color" to "#FF0000") }
            show { StudioPrintSheet(StudioPrint(byteArrayOf(1), "Two.gcode.3mf", "Bambu Lab X1 Carbon 0.4 nozzle", two), empty) {} }
            compose.onNodeWithText("Load this filament type on the printer, or pick the loaded one in Studio and slice again.").assertExists()
            compose.onNodeWithText("Printer access code").performTextInput("12345678")
            for (option in listOf("Bed leveling", "Flow dynamics calibration", "Timelapse")) compose.onNodeWithText(option).performScrollTo().performClick()
            compose.onAllNodesWithText("Print").onLast().assertIsNotEnabled()
        } finally { store.settings.putString("demo", demo) }
    }

    /** Sixteen filaments are more than a small screen holds: the last one and the button stay in reach. */
    @Test @Config(qualifiers = "w360dp-h640dp") fun onASmallPhoneAPlateWithSixteenFilamentsCanStillBePrinted() {
        val many = List(16) { mapOf("id" to "${it + 1}", "type" to "PLA", "color" to "#FFFFFF") }
        show { StudioPrintSheet(StudioPrint(byteArrayOf(1), "Many.gcode.3mf", "Bambu Lab X1 Carbon 0.4 nozzle", many), printer) {} }
        compose.onNodeWithText("16 · PLA").performScrollTo().assertIsDisplayed().performClick()
        val (tray, _) = printer.loadedSpools().first { it.second.type == "PLA" && it.second.externalId == null }
        // The picker's row: the sheet's own rows name the filament with the type.
        compose.onNode(androidx.compose.ui.test.hasText(trayLabel(tray)) and androidx.compose.ui.test.hasText("PLA")).performClick()
        compose.onNodeWithText("Filament 16 prints from this spool too.").assertExists()
        compose.onNodeWithText("Print (demo)").assertIsDisplayed().performClick()
        compose.onNodeWithText("Start demo print?").assertExists()
    }

    @Test fun aPlateSlicedForAnotherMaterialThanItsSpoolNamesBothBeforePrinting() {
        val print = StudioPrint(byteArrayOf(1), "Cube.gcode.3mf", "Bambu Lab X1 Carbon 0.4 nozzle", listOf(mapOf("id" to "1", "type" to "PLA", "color" to "#00AE42")))
        val (tray, spool) = printer.loadedSpools().first { it.second.type != "PLA" }
        Nav.tab = STUDIO_TAB
        show { StudioPrintSheet(print, printer) {} }
        compose.onNodeWithText("1 · PLA").performClick()
        compose.onNodeWithText(trayLabel(tray)).performClick()
        compose.onNodeWithText("${trayLabel(tray)} holds ${spool.type}; this plate was sliced for PLA. Slice it again in Studio with that filament.").assertExists()
        compose.onNodeWithText("Print (demo)").performClick()
        compose.onNodeWithText("Print ${spool.type} with PLA settings?").assertExists()
        compose.onNodeWithText("It would run at PLA temperatures", substring = true).assertExists()
        compose.onNodeWithText("Start").assertDoesNotExist()
        evidence("print-sheet-other-material")
        compose.onNodeWithText("Cancel").performClick()
        compose.runOnIdle { assertEquals(STUDIO_TAB, Nav.tab) }
        compose.onNodeWithText("Print (demo)").performClick()
        compose.onNodeWithText("Print anyway").performClick()
        compose.runOnIdle { assertEquals(1, Nav.tab) }
    }

    @Test fun aPlateThatDoesNotNameItsMaterialIsNotCalledSlicedForAnother() {
        val print = StudioPrint(byteArrayOf(1), "Cube.gcode.3mf", "Bambu Lab X1 Carbon 0.4 nozzle", listOf(mapOf("id" to "1", "type" to "?", "color" to "#00AE42")))
        show { StudioPrintSheet(print, printer) {} }
        compose.onNodeWithText("1 · ?").performClick()
        compose.onNodeWithText(trayLabel(printer.loadedSpools().first().first)).performClick()
        compose.onNodeWithText("this plate was sliced for", substring = true).assertDoesNotExist()
    }

    @Test fun printingAStudioPlateAsksBeforeItStarts() {
        var closed = 0
        val print = StudioPrint(byteArrayOf(1), "Cube.gcode.3mf", "Bambu Lab X1 Carbon 0.4 nozzle", listOf(mapOf("id" to "1", "type" to "PLA", "color" to "#00AE42")))
        Nav.tab = STUDIO_TAB
        show { StudioPrintSheet(print, printer) { closed++ } }
        compose.onNodeWithText("Cube").assertExists()
        compose.onNodeWithText("${printer.name} · X1 Carbon 0.4 nozzle").assertExists()
        compose.onNodeWithText("1 · PLA").assertExists()
        // The filament row opens the loaded spools; the chosen one is shown on the row.
        val auto = studioTrays(print, printer).single()
        val other = printer.loadedSpools().first { it.first != auto }.first
        compose.onNodeWithText("1 · PLA").performClick()
        compose.onNodeWithText("Please select filament").assertExists()
        compose.onNodeWithText(trayLabel(other)).performClick()
        compose.onNodeWithText("Please select filament").assertDoesNotExist()
        compose.onNodeWithText(trayLabel(other)).assertExists()
        compose.onNodeWithText("Start demo print?").assertDoesNotExist()
        compose.onNodeWithText("Print (demo)").performClick()
        compose.onNodeWithText("Start demo print?").assertExists()
        compose.onNodeWithText("Cancel").performClick()
        compose.onNodeWithText("Start demo print?").assertDoesNotExist()
        compose.runOnIdle { assertEquals(0, closed); assertEquals(STUDIO_TAB, Nav.tab) }

        compose.onNodeWithText("Print (demo)").performClick()
        compose.onNodeWithText("Start").performClick()
        compose.runOnIdle { assertEquals(1, closed); assertEquals(1, Nav.tab); assertNull(StudioSession.print) }
    }

    /** The test profiles with filaments as the slicers list them: with the id a spool is recognised by, and a generic one. */
    private fun profilesWithFilamentIds(): Map<String, String> {
        fun filament(name: String, id: String, type: String) = """{"type":"filament","name":"$name @BBL X1C","instantiation":"true","filament_id":"$id","filament_type":["$type"],
            "nozzle_temperature":["220"],"filament_vendor":["${name.substringBefore(' ')}"],"compatible_printers":["Bambu Lab X1 Carbon 0.4 nozzle"]}"""
        val base = io.github.gccammelli.pandy.studio.ui.studioTestProfiles
        return base + mapOf(
            "profiles/BBL.json" to base.getValue("profiles/BBL.json").replace("\"filament_list\":[", "\"filament_list\":[{\"name\":\"Generic PLA @BBL X1C\",\"sub_path\":\"filament/generic.json\"},"),
            "profiles/BBL/filament/generic.json" to filament("Generic PLA", "GFL99", "PLA"),
            "profiles/BBL/filament/pla.json" to filament("Bambu PLA Basic", "GFA00", "PLA"), "profiles/BBL/filament/petg.json" to filament("Bambu PETG HF", "GFG02", "PETG"))
    }

    /** The printer's loaded spools head the filament sheet; picking one takes its profile and colour. */
    @Test fun theFilamentSheetOffersTheLoadedSpools() {
        val profiles = profilesWithFilamentIds()
        val studio = io.github.gccammelli.pandy.studio.ui.loadedStudio(StudioTestHost(profiles), "Bambu Lab X1 Carbon 0.4 nozzle")
        var closed = 0
        var connected by androidx.compose.runtime.mutableStateOf<Printer?>(null)
        show { io.github.gccammelli.pandy.studio.ui.FilamentSheet(studio, 0, connected) { closed++ } }
        compose.onNodeWithText("Loaded on", substring = true).assertDoesNotExist()
        evidence("filament-sheet-before")
        compose.runOnIdle { connected = printer }
        compose.onNodeWithText("Loaded on ${printer.name}").assertExists()
        compose.onNodeWithText("A1").assertExists(); compose.onNodeWithText("A3").assertExists()
        compose.onNodeWithText("A4").assertDoesNotExist() // empty
        evidence("filament-sheet-after")
        compose.onNodeWithText("Ext").performClick()
        val ext = printer.external.first()
        compose.runOnIdle {
            assertEquals(1, closed)
            assertEquals(colorHex(ext.color), studio.filaments.single().second)
            assertEquals("Generic PLA @BBL X1C", studio.filaments.single().first.name)
            assertEquals(254, studio.spoolOf(0)?.tray)
        }
        evidence("filament-sheet-picked")
        // A slot filled from a spool marks that row; a search leaves out the spools that don't fit it.
        compose.onNodeWithContentDescription("Selected").assertExists()
        compose.onNode(androidx.compose.ui.test.hasSetTextAction()).performTextInput("PETG")
        compose.onNodeWithText("A3").assertExists(); compose.onNodeWithText("Ext").assertDoesNotExist()
    }

    /** The Studio tab hands the connected printer to the plate editor, whose filament sheet lists its spools. */
    @Test fun theStudioTabGivesThePlateItsPrintersSpools() {
        pluginInstalled = true
        loadedStudio()
        StudioSession.nav.go(io.github.gccammelli.pandy.studio.ui.StudioScreen.Plate)
        show { io.github.gccammelli.pandy.studio.ui.StudioTab(printer) }
        compose.onNodeWithText("PLA").performClick()
        compose.onNodeWithText("Loaded on ${printer.name}").assertExists()
    }

    /** With only a PLA profile and no generic ones, or another printer chosen, the sheet says why a spool can't be used. */
    @Test fun theFilamentSheetSaysWhySpoolsCannotBePicked() {
        val studio = io.github.gccammelli.pandy.studio.ui.loadedStudio(StudioTestHost(), "Bambu Lab X1 Carbon 0.4 nozzle")
        var connected by androidx.compose.runtime.mutableStateOf(printer)
        show { io.github.gccammelli.pandy.studio.ui.FilamentSheet(studio, 0, connected) { error("not picked") } }
        compose.onNodeWithText("Bambu Studio has no PETG profile for this printer").assertExists()
        compose.onNodeWithText("A3").performClick()
        compose.runOnIdle { assertNull(studio.spoolOf(0)); connected = Printer(printer.info.copy(model = "A1 mini"), entities) }
        compose.onNodeWithText("To pick from the filaments loaded on ${printer.name}, choose the A1 mini as the printer.").assertExists()
    }

    @Test fun thePrintSheetStartsWithTheSpoolPickedInStudio() {
        val ext = printer.external.first()
        val source = printer.spoolSource(254, ext)
        val pla = listOf(mapOf("id" to "1", "type" to ext.type, "color" to colorHex(ext.color)))
        Nav.tab = STUDIO_TAB
        show { StudioPrintSheet(StudioPrint(byteArrayOf(1), "Cube.gcode.3mf", "Bambu Lab X1 Carbon 0.4 nozzle", pla, spools = mapOf(0 to source)), printer) {} }
        compose.onNodeWithText("External spool").assertExists()
        evidence("print-sheet-picked-spool")
    }

    /** The sheet as a real printer gets it, not the demo's. */
    private fun withoutDemo(test: () -> Unit) {
        val store = Repo::class.java.getDeclaredField("store").apply { isAccessible = true }.get(Repo) as PlatformStorage
        val demo = store.settings.getString("demo")
        store.settings.putString("demo", null)
        try { test() } finally { store.settings.putString("demo", demo) }
    }
    private val oneFilament = listOf(mapOf("id" to "1", "type" to "PLA", "color" to "#FFFFFF"))

    @Test fun withoutAnAmsAPickedSpoolThatIsNoLongerSetLeavesTheHolderToChoose() = withoutDemo {
        val all = withNozzle("hardened_steel")
        val ext = all.external.first()
        val unset = Entity(ext.entityId, "Empty", json.parseToJsonElement("""{"type":"","empty":"true"}""").jsonObject)
        var now by androidx.compose.runtime.mutableStateOf(withNozzle("hardened_steel", entities - ext.entityId, all.info.copy(ams = emptyList(), external = listOf(ext.entityId, "sensor.ext2"))))
        show { StudioPrintSheet(StudioPrint(byteArrayOf(1), "Cube.gcode.3mf", "Bambu Lab X1 Carbon 0.4 nozzle", oneFilament, spools = mapOf(0 to all.spoolSource(254, ext))), now) {} }
        compose.onNodeWithText("Printer access code").performTextInput("12345678")
        // Two holders and neither set: nothing to offer, and the sheet says what to do.
        compose.onNodeWithText("No spool").assertExists()
        compose.onNodeWithText("Load a filament, or set it on the printer, to print.", substring = true).assertExists()
        compose.onAllNodesWithText("Print").onLast().assertIsNotEnabled()
        compose.runOnIdle { now = withNozzle("hardened_steel", entities + (ext.entityId to unset), all.info.copy(ams = emptyList())) } // one holder
        compose.onAllNodesWithText("Print").onLast().assertIsNotEnabled()
        compose.onNodeWithText("Choose a spool").performClick()
        compose.onNodeWithText("Filament not set").performClick()
        compose.onNodeWithText("External spool").assertExists()
        compose.onAllNodesWithText("Print").onLast().assertIsEnabled()
    }

    @Test fun startingFromASpoolThePrinterSaysNothingAboutWarnsFirst() = withoutDemo {
        val all = withNozzle("hardened_steel")
        val ext = all.external.first()
        val unset = Entity(ext.entityId, "Empty", json.parseToJsonElement("""{"type":"","empty":"true"}""").jsonObject)
        val bare = withNozzle("hardened_steel", entities + (ext.entityId to unset), all.info.copy(ams = emptyList()))
        show { StudioPrintSheet(StudioPrint(byteArrayOf(1), "Cube.gcode.3mf", "Bambu Lab X1 Carbon 0.4 nozzle", oneFilament), bare) {} }
        compose.onNodeWithText("Printer access code").performTextInput("12345678")
        compose.onAllNodesWithText("Print").onLast().performClick()
        compose.onNodeWithText("Start print?").assertExists()
        compose.onNodeWithText("doesn't know what", substring = true).assertExists()
    }

    @Test fun theStudioPrintSheetRefusesAToolRackWithoutAskingForItsAccessCode() = withoutDemo {
        val rack = h3cPrinter().let { Printer(it.info.copy(model = "P3C"), emptyMap()) }
        show { StudioPrintSheet(StudioPrint(byteArrayOf(1), "Cube.gcode.3mf", "Bambu Lab P3C 0.4 nozzle", oneFilament), rack) {} }
        compose.onNodeWithText(H3C_PRINT_BLOCK).assertExists()
        compose.onNodeWithText("Printer access code").assertDoesNotExist()
    }

    @Test fun theModelSiteTabTakesNoPrintForAToolRackOrAnOfflinePrinter() {
        val rack = h3cPrinter()
        val offline = printer.info.ids.getValue("binary_sensor.online").let { Printer(printer.info, entities + (it to Entity(it, "off", kotlinx.serialization.json.JsonObject(emptyMap())))) }
        var now by androidx.compose.runtime.mutableStateOf(rack)
        Nav.tab = 1
        show { Tabs(st.copy(printers = listOf(now)), now) }
        for (p in listOf(rack, offline, printer)) compose.runOnIdle { now = p; Repo.state.value = st.copy(printers = listOf(p)) }
        compose.waitForIdle()
    }

    @Test fun aSavedAccessCodeIsNotAskedForAgain() = withoutDemo {
        val store = Repo::class.java.getDeclaredField("store").apply { isAccessible = true }.get(Repo) as PlatformStorage
        val keys = listOf("lan_ip", "lan_serial", "lan_model", "lan_name", "lan_printers")
        val before = keys.associateWith { store.settings.getString(it) }
        try {
            Repo.saveLan(io.github.gccammelli.pandy.LanConfig("192.0.2.9", printer.serial, "12345678", "X1C"))
            show { StudioPrintSheet(StudioPrint(byteArrayOf(1), "Cube.gcode.3mf", "Bambu Lab X1 Carbon 0.4 nozzle", oneFilament), withNozzle("hardened_steel")) {} }
            compose.onNodeWithText("Printer access code").assertDoesNotExist()
        } finally { before.forEach { (key, value) -> store.settings.putString(key, value) } }
    }

    /** A matched spool that changes while "Start print?" is open isn't printed from. */
    @Test fun startKeepsToTheSpoolsShownWhenPrintWasTapped() = withoutDemo {
        val before = withNozzle("hardened_steel")
        val white = before.ams.first().second.first()!!
        val e = entities.getValue(white.entityId)
        val swapped = withNozzle("hardened_steel", entities + (e.id to Entity(e.id, e.state, kotlinx.serialization.json.JsonObject(e.attrs + ("filament_id" to kotlinx.serialization.json.JsonPrimitive("GFA01"))))))
        var now by androidx.compose.runtime.mutableStateOf(before)
        show { StudioPrintSheet(StudioPrint(byteArrayOf(1), "Cube.gcode.3mf", "Bambu Lab X1 Carbon 0.4 nozzle", oneFilament), now) {} }
        compose.onNodeWithText("Printer access code").performTextInput("12345678")
        compose.onNodeWithText("AMS A1").assertExists()
        compose.onAllNodesWithText("Print").onLast().performClick()
        compose.runOnIdle { now = swapped; Repo.state.value = st.copy(printers = listOf(swapped)) }
        compose.onNodeWithText("Start").performClick()
        compose.waitUntil(5000) { toasts.isNotEmpty() }
        assertEquals(listOf("The loaded filament has changed. Review the print and try again."), toasts)
    }

    /** If the sheet gets another printer while "Start print?" is open, also with the same spools, it has to be asked again. */
    @Test fun anotherPrinterIsNotStartedWithoutAsking() = withoutDemo {
        val first = withNozzle("hardened_steel")
        var now by androidx.compose.runtime.mutableStateOf(first)
        show { StudioPrintSheet(StudioPrint(byteArrayOf(1), "Cube.gcode.3mf", "Bambu Lab X1 Carbon 0.4 nozzle", oneFilament), now) {} }
        compose.onNodeWithText("Printer access code").performTextInput("12345678")
        compose.onAllNodesWithText("Print").onLast().performClick()
        compose.onNodeWithText("Start print?").assertExists()
        compose.runOnIdle { now = withNozzle("hardened_steel", info = printer.info.copy(serial = "OTHER", name = "Other")) }
        compose.onNodeWithText("Start print?").assertDoesNotExist()
        compose.onAllNodesWithText("Print").onLast().assertExists()
    }

    /** A picked spool whose state is missing (a reconnect) or that was swapped is never replaced unseen by a match. */
    @Test fun thePrintSheetWaitsForAPickedSpoolThatIsGoneOrSwapped() {
        val store = Repo::class.java.getDeclaredField("store").apply { isAccessible = true }.get(Repo) as PlatformStorage
        val demo = store.settings.getString("demo")
        store.settings.putString("demo", null) // the real sheet, which checks the printer
        try {
            val all = withNozzle("hardened_steel")
            val ext = all.external.first()
            fun withExt(e: Entity?) = withNozzle("hardened_steel", entities - ext.entityId + listOfNotNull(e).associateBy { it.id })
            val entity = entities.getValue(ext.entityId)
            val other = Entity(entity.id, entity.state, kotlinx.serialization.json.JsonObject(entity.attrs + ("filament_id" to kotlinx.serialization.json.JsonPrimitive("GFA01"))))
            var now by androidx.compose.runtime.mutableStateOf(withExt(null))
            val pla = listOf(mapOf("id" to "1", "type" to ext.type, "color" to colorHex(ext.color)))
            Nav.tab = STUDIO_TAB
            show { StudioPrintSheet(StudioPrint(byteArrayOf(1), "Cube.gcode.3mf", "Bambu Lab X1 Carbon 0.4 nozzle", pla, spools = mapOf(0 to all.spoolSource(254, ext))), now) {} }
            compose.onNodeWithText("Printer access code").performTextInput("12345678")
            val gone = "The spool picked for this filament (External spool) isn't loaded now, or was changed."
            compose.onNodeWithText(gone).assertExists(); compose.onAllNodesWithText("Print").onLast().assertIsNotEnabled()
            evidence("print-sheet-spool-gone")
            compose.runOnIdle { now = all } // its state arrives
            compose.onNodeWithText(gone).assertDoesNotExist(); compose.onNodeWithText("External spool").assertExists()
            compose.onAllNodesWithText("Print").onLast().assertIsEnabled()
            compose.runOnIdle { now = withExt(other) } // another filament of the same type and colour
            compose.onNodeWithText(gone).assertExists(); compose.onAllNodesWithText("Print").onLast().assertIsNotEnabled()
            compose.onNodeWithText("Choose a spool").performClick()
            compose.onNodeWithText("AMS A1").performClick()
            compose.onNodeWithText(gone).assertDoesNotExist(); compose.onNodeWithText("AMS A1").assertExists()
            compose.onAllNodesWithText("Print").onLast().assertIsEnabled()
        } finally { store.settings.putString("demo", demo) }
    }
}

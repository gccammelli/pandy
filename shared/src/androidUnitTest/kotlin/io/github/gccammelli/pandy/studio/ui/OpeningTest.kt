// SPDX-License-Identifier: MIT
// Copyright (c) Giancarlo Cammelli
package io.github.gccammelli.pandy.studio.ui

import android.os.Looper
import androidx.activity.ComponentActivity
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.test.junit4.v2.createAndroidComposeRule
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import io.github.gccammelli.pandy.MainThreadStateRule
import io.github.gccammelli.pandy.PlatformUi
import io.github.gccammelli.pandy.studio.LocalPlatform
import io.github.gccammelli.pandy.studio.Platform
import io.github.gccammelli.pandy.studio.io.Stl
import io.github.gccammelli.pandy.studio.io.ThreeMf
import io.github.gccammelli.pandy.studio.io.Zip
import io.github.gccammelli.pandy.studio.model.Mat4
import io.github.gccammelli.pandy.studio.io.SceneObject
import io.github.gccammelli.pandy.studio.model.Shapes
import io.github.gccammelli.pandy.studio.studio.ModelFile
import io.github.gccammelli.pandy.studio.studio.Studio
import io.github.gccammelli.pandy.ui.AppTheme
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Runnable
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import org.junit.After
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.LinkedBlockingQueue
import kotlin.coroutines.CoroutineContext
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertIs
import kotlin.test.assertNotSame
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** Files are read off the main thread, so the screen stays alive while a big one opens. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], qualifiers = "w411dp-h891dp")
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class OpeningTest {
    @get:Rule(order = 0) val mainThreadState = MainThreadStateRule()
    @get:Rule(order = 1) val compose = createAndroidComposeRule<ComponentActivity>()

    /** Reads on a background thread, each time [step] is called: until then a file is still being opened. */
    private class Gate : CoroutineDispatcher() {
        private val waiting = LinkedBlockingQueue<Runnable>()
        val threads = CopyOnWriteArrayList<Thread>()
        override fun dispatch(context: CoroutineContext, block: Runnable) { waiting += block }
        fun waits() = waiting.isNotEmpty()
        fun step() { val block = waiting.remove(); Thread { threads += Thread.currentThread(); block.run() }.apply { start(); join() } }
    }

    private val gate = Gate()
    private var picked = listOf<Pair<String, ByteArray>>()
    private val host = object : Platform by StudioTestHost() {
        override suspend fun pickModels() = picked
        override fun saveFile(id: String, bytes: ByteArray) = true
    }
    private lateinit var studio: Studio
    private val nav get() = StudioSession.nav
    private val cube = Stl.writeBinary(Shapes.box(10f, 10f, 10f))

    @Before fun gated() { StudioSession.reset(); StudioSession.reading = gate; studio = loadedStudio(host) }
    @After fun clean() { StudioSession.reset() }

    private val ui = object : PlatformUi {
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
    private fun show(content: @Composable () -> Unit) = compose.setContent {
        CompositionLocalProvider(io.github.gccammelli.pandy.LocalPlatform provides ui, LocalPlatform provides host) { AppTheme { OpeningOverlay(StudioSession.opening, StudioSession::cancelOpening, content) } }
    }
    private fun text(t: String) = compose.onNodeWithText(t)
    private fun names(studio: Studio = this.studio) = studio.scene.allObjects.map { it.name }
    private fun offer(vararg names: String) = StudioSession.offer(studio, nav, names.map { Triple(it, if (it.startsWith("bad")) byteArrayOf(1, 2, 3) else cube, 1) })

    @Test fun aFileIsReadInTheBackgroundWhileTheScreenSaysSo() {
        picked = listOf("big.stl" to cube)
        show { Home(studio, nav) }
        text("Open a file").performClick()
        compose.runOnIdle { assertEquals("big.stl", StudioSession.opening); assertTrue(names().isEmpty()) }
        compose.mainClock.advanceTimeBy(400)
        text("Opening").assertExists(); text("big.stl").assertExists()
        text("Open a file").assertDoesNotExist() // locked: no second file, sample or setting meanwhile
        gate.step()
        compose.waitForMain { nav.current == StudioScreen.Plate }
        compose.runOnIdle { assertEquals(listOf("big"), names()); assertNull(StudioSession.opening) }
        assertNotSame(Looper.getMainLooper().thread, gate.threads.single())
        text("Opening").assertDoesNotExist(); text("Continue").assertExists()
    }

    @Test fun outsideTestsFilesAreReadOnTheBackgroundDispatcher() {
        StudioSession.reset()
        assertEquals<CoroutineContext>(Dispatchers.Default, StudioSession.reading)
    }

    @Test fun aFileThatOpensAtOnceShowsNoCard() {
        show { Home(studio, nav) }
        compose.runOnIdle { offer("quick.stl") }
        compose.mainClock.advanceTimeBy(200)
        text("Opening").assertDoesNotExist()
        gate.step()
        compose.waitForMain { names().isNotEmpty() }
        compose.mainClock.advanceTimeBy(400)
        text("Opening").assertDoesNotExist()
    }

    @Test fun cancelLeavesTheProjectAsItWas() {
        studio.addSample("old", Shapes.box(10f, 10f, 10f))
        picked = listOf("one.stl" to cube, "two.stl" to cube)
        show { Home(studio, nav) }
        text("Add a model").performClick()
        compose.mainClock.advanceTimeBy(400)
        text("Cancel").performClick()
        gate.step() // the thread notices once it gets to run
        compose.waitForMain { StudioSession.opening == null }
        compose.runOnIdle { assertEquals(listOf("old"), names()); assertNull(StudioSession.notice); assertEquals(StudioScreen.Home, nav.current) }
        // And the next one opens as usual.
        picked = listOf("three.stl" to cube)
        text("Add a model").performClick()
        compose.waitForIdle(); gate.step()
        compose.waitForMain { names().size == 2 }
        compose.runOnIdle { assertEquals(listOf("old", "three"), names()) }
    }

    @Test fun aFileThatCannotBeReadIsReportedAndTheOthersOpen() {
        show { Home(studio, nav) }
        compose.runOnIdle { offer("bad.stl", "good.stl") }
        gate.step()
        compose.waitForMain { StudioSession.opening == "good.stl" }
        gate.step()
        compose.waitForMain { StudioSession.opening == null }
        compose.runOnIdle { assertEquals(listOf("good"), names()); assertTrue(StudioSession.notice!!.startsWith("Couldn't open bad.stl")) }
    }

    @Test fun leavingTheScreenDoesNotLoseAFileHalfWay() {
        picked = listOf("big.stl" to cube)
        val screen = mainScope()
        compose.runOnIdle { screen.launch { openProject(host, studio, nav) } }
        compose.waitForMain { StudioSession.opening == "big.stl" }
        compose.runOnIdle { screen.cancel() }
        gate.step()
        compose.waitForMain { StudioSession.opening == null }
        compose.runOnIdle { assertEquals(listOf("big"), names()); assertEquals(StudioScreen.Plate, nav.current) }
    }

    @Test fun filesOpenOneAtATime() {
        // Both were asked for before either opened: the second waits its turn, and joins what the first replaced.
        compose.runOnIdle { offer("first.stl"); offer("second.stl") }
        compose.runOnIdle { assertEquals("first.stl", StudioSession.opening) }
        gate.step()
        compose.waitForMain { StudioSession.opening == "second.stl" }
        compose.runOnIdle { assertEquals(listOf("first"), names()) }
        gate.step()
        compose.waitForMain { StudioSession.opening == null }
        compose.runOnIdle { assertEquals(listOf("first", "second"), names()) }
    }

    @Test fun aFileFromAnotherAppWaitsForTheOneBeingOpened() {
        compose.runOnIdle { StudioSession.start(host, null, mainScope()) }
        compose.waitForMain { StudioSession.studio!!.library != null }
        compose.runOnIdle { StudioSession.open("first.stl", cube); StudioSession.takePending(); StudioSession.open("shared.stl", cube); StudioSession.takePending() }
        compose.runOnIdle { assertEquals(listOf("shared.stl"), StudioSession.pending.map { it.first }) }
        gate.step()
        compose.waitForMain { names(StudioSession.studio!!).isNotEmpty() }
        compose.runOnIdle { assertNull(StudioSession.opening) }
        gate.step() // its copy for the recently opened list is written there too
        compose.waitForMain { StudioSession.recents!!.files.map { it.name } == listOf("first.stl") }
        compose.runOnIdle { StudioSession.takePending() }
        // By now a project is open, so it is asked about rather than put on top of it.
        compose.runOnIdle { assertTrue(StudioSession.pending.isEmpty()); assertTrue(StudioSession.asking != null) }
    }

    @Test fun readingABigThreeMfCanBeStoppedPartWay() {
        val file = ThreeMf.writePlain(listOf(SceneObject("part", Shapes.box(10f, 10f, 10f), Mat4.identity())))
        var steps = 0
        assertIs<ModelFile.Models>(ModelFile.read("part.3mf", file) { steps++ })
        assertTrue(steps > 0)
        assertFailsWith<CancellationException> { ModelFile.read("part.3mf", file) { throw CancellationException() } }
        val project = Zip.write(Zip.read(file).toList() + ("Metadata/project_settings.config" to "{}".encodeToByteArray()))
        assertFailsWith<CancellationException> { ModelFile.read("part.3mf", project) { throw CancellationException() } }
    }

    /** An archive without a directory has to be gone through from its start, which takes long: that can be stopped too, and happens once. */
    @Test fun goingThroughAnArchiveWithoutADirectoryCanBeStopped() {
        val part = ThreeMf.writePlain(listOf(SceneObject("part", Shapes.box(10f, 10f, 10f), Mat4.identity())))
        val file = Zip.write(Zip.read(part).toList() + listOf("filler.bin" to ByteArray(20 shl 20), "Metadata/project_settings.config" to "{}".encodeToByteArray())).let { it.copyOf(it.size - 22) }
        var steps = 0
        assertIs<ModelFile.Project>(ModelFile.read("part.3mf", file) { steps++ })
        assertTrue(steps in 320..600, "$steps steps") // 20 MB, 64 KB at a time
        for (stopAt in listOf(1, 200)) {
            steps = 0
            assertFailsWith<CancellationException> { ModelFile.read("part.3mf", file) { if (++steps == stopAt) throw CancellationException() } }
            assertEquals(stopAt, steps)
            steps = 0
            assertFailsWith<CancellationException> { ThreeMf.read(file, onStep = { if (++steps == stopAt) throw CancellationException() }) }
        }
    }

    @Test fun readingStopsBetweenTheObjectsOfAProject() {
        val file = ThreeMf.writePlain(List(5) { SceneObject("part$it", Shapes.box(10f, 10f, 10f), Mat4.identity()) })
        var steps = 0; ModelFile.read("part.3mf", file) { steps++ }
        assertTrue(steps >= 6, "$steps steps") // the document, then each object
        for (stopAt in 1..steps) { var n = 0; assertFailsWith<CancellationException> { ModelFile.read("part.3mf", file) { if (++n == stopAt) throw CancellationException() } } }
    }

    @Test fun cancelWhileARecentCopyIsReadIsNoFailure() {
        studio.addSample("old", Shapes.box(10f, 10f, 10f))
        var asked = 0
        val phone = object : Platform by host { override fun readFile(id: String): ByteArray? { asked++; return if (id == "index.json") null else cube }; override fun deleteFile(id: String) = error("$id was deleted") }
        val screen = mainScope()
        compose.runOnIdle { StudioSession.recents = Recents(phone, gate); asked = 0; screen.launch { openRecent(studio, nav, RecentFile("1-a", "a.stl", 1, 3)) } }
        compose.runOnIdle { StudioSession.cancelOpening() }
        gate.step()
        compose.waitForIdle(); org.robolectric.Shadows.shadowOf(Looper.getMainLooper()).idle()
        compose.runOnIdle { assertNull(StudioSession.notice); assertNull(StudioSession.opening); assertEquals(listOf("old"), names()); assertEquals(StudioScreen.Home, nav.current) }
        // The next one opens as usual.
        compose.runOnIdle { mainScope().launch { openRecent(studio, nav, RecentFile("1-a", "a.stl", 1, 3)) } }
        gate.step(); compose.waitForMain { StudioSession.opening == "a.stl" }
        gate.step(); compose.waitForMain { names() == listOf("a") }
        assertEquals(1, asked)
    }

    @Test fun leavingWhileThePickerIsOpenIsNoFailure() {
        val phone = object : Platform by host { override suspend fun pickModels(): List<Pair<String, ByteArray>> = kotlinx.coroutines.awaitCancellation() }
        for (pick in listOf<suspend () -> Unit>({ openProject(phone, studio, nav) }, { addToProject(phone, studio, nav) })) {
            val screen = mainScope()
            compose.runOnIdle { screen.launch { pick() } }
            compose.runOnIdle { screen.cancel() }
            compose.runOnIdle { assertNull(StudioSession.notice) }
        }
    }

    /** The file is open once it is in the editor: its copy for the list is written afterwards, and nobody waits for that. */
    @Test fun aSlowCopyHoldsNothingUp() {
        val copying = Gate(); var clock = 0L
        val saved = CopyOnWriteArrayList<String>()
        val phone = object : Platform by host { override fun saveFile(id: String, bytes: ByteArray) = true.also { saved += id }; override fun deleteFile(id: String) = Unit; override fun readFile(id: String) = if (id == "index.json") null else cube }
        compose.runOnIdle { StudioSession.recents = Recents(phone, copying) { ++clock } }
        val recents = StudioSession.recents!!
        show { Home(studio, nav) }
        compose.runOnIdle { offer("first.stl") }
        compose.waitForIdle(); compose.mainClock.advanceTimeBy(400); text("Opening").assertExists()
        gate.step()
        compose.waitForMain { names() == listOf("first") }
        compose.runOnIdle { assertNull(StudioSession.opening); assertEquals(StudioScreen.Plate, nav.current); assertTrue(recents.files.isEmpty()); assertTrue(saved.isEmpty()) }
        compose.mainClock.advanceTimeBy(400); text("Opening").assertDoesNotExist()
        // The next one opens meanwhile, and Cancel is about files being opened: the copies are still written, in order.
        picked = listOf("second.stl" to cube)
        compose.runOnIdle { mainScope().launch { addToProject(host, studio, nav) } }
        gate.step(); compose.waitForMain { names().size == 2 }
        compose.runOnIdle { StudioSession.cancelOpening(); assertTrue(recents.files.isEmpty()) }
        copying.step(); compose.waitForMain { recents.files.size == 1 }
        copying.step(); compose.waitForMain { recents.files.size == 2 }
        assertEquals(listOf("second.stl", "first.stl"), recents.files.map { it.name })
        // One opened from the list while a newer copy of it is written waits for that, and is read from it.
        val old = recents.files.last()
        compose.runOnIdle { mainScope().launch { recents.remember("first.stl", cube) }; mainScope().launch { openRecent(studio, nav, old) } }
        copying.step(); compose.waitForMain { recents.files.first().name == "first.stl" && recents.files.first() != old }
        copying.step(); compose.waitForMain { StudioSession.opening == "first.stl" }
        gate.step(); compose.waitForMain { names() == listOf("first") }
        compose.runOnIdle { assertNull(StudioSession.notice) }
    }

    @Test fun addingAModelShowsThePlateAlsoWhenTheScreenIsLeft() {
        picked = listOf("bad.stl" to byteArrayOf(1, 2, 3), "big.stl" to cube)
        val screen = mainScope()
        compose.runOnIdle { screen.launch { addToProject(host, studio, nav) } }
        compose.waitForMain { StudioSession.opening == "bad.stl" }
        compose.runOnIdle { screen.cancel() }
        gate.step(); compose.waitForMain { StudioSession.opening == "big.stl" }
        gate.step(); compose.waitForMain { StudioSession.opening == null }
        compose.runOnIdle { assertEquals(listOf("big"), names()); assertEquals(StudioScreen.Plate, nav.current) }
    }

    @Test fun readingAnStlCanBeStoppedAtEachStep() {
        val mesh = Shapes.box(10f, 10f, 10f)
        val many = io.github.gccammelli.pandy.studio.model.Mesh(mesh.positions, IntArray(9000 * 3) { mesh.indices[it % mesh.indices.size] })
        val ascii = buildString { append("solid big\n"); repeat(2000) { append("facet normal 0 0 1\nouter loop\nvertex 0 0 0\nvertex 1 0 0\nvertex 0 1 $it\nendloop\nendfacet\n") }; append("endsolid big") }.encodeToByteArray()
        for ((name, file, triangles) in listOf(Triple("binary", Stl.writeBinary(many), 9000), Triple("ascii", ascii, 2000))) {
            var steps = 0
            assertEquals(triangles, assertIs<ModelFile.Models>(ModelFile.read("big.stl", file) { steps++ }).models.single().mesh.triangleCount)
            assertTrue(steps >= 3, "$name: $steps steps")
            for (stopAt in 1..steps) {
                var n = 0
                assertFailsWith<CancellationException>(name) { ModelFile.read("big.stl", file) { if (++n == stopAt) throw CancellationException() } }
                assertEquals(stopAt, n)
            }
        }
    }

    /** A recently opened file can have to wait for a copy still being written: that is part of opening it, so the screen is locked and says so. */
    @Test fun aRecentFileThatHasToWaitLocksTheScreenAndCanBeCancelled() {
        studio.addSample("old", Shapes.box(10f, 10f, 10f))
        val stuck = Gate(); val entry = RecentFile("1-a", "a.stl", 1, 3); var index = """[{"id":"1-a","name":"a.stl","at":1,"size":3}]"""
        val phone = object : Platform by host {
            override suspend fun pickModels() = picked
            override fun saveFile(id: String, bytes: ByteArray) = true.also { if (id == "index.json") index = bytes.decodeToString() }
            override fun readFile(id: String) = if (id == "index.json") index.encodeToByteArray() else cube
            override fun deleteFile(id: String) = Unit
        }
        val recents = Recents(phone, stuck) { 5 }
        compose.runOnIdle { StudioSession.recents = recents; mainScope().launch { recents.remember("slow.stl", cube) } } // never gets to run
        show { Home(studio, nav) }
        fun tap() { text("a.stl").performClick(); compose.waitForIdle(); compose.onAllNodesWithText("Open another")[1].performClick(); compose.waitForIdle() } // the sheet's button
        tap()
        compose.runOnIdle { assertEquals("a.stl", StudioSession.opening) }
        compose.mainClock.advanceTimeBy(400)
        text("Opening").assertExists()
        for (locked in listOf("Add a model", "Open another", "Benchy", "Continue")) text(locked).assertDoesNotExist()
        text("Cancel").performClick()
        compose.waitForMain { StudioSession.opening == null }
        compose.runOnIdle { assertNull(StudioSession.notice); assertEquals(listOf("old"), names()); assertEquals(StudioScreen.Home, nav.current); assertEquals(listOf(entry), recents.files) }
        // Another file opens although the write is still stuck.
        picked = listOf("next.stl" to cube)
        compose.runOnIdle { mainScope().launch { openProject(phone, studio, nav) } }
        gate.step(); compose.waitForMain { names() == listOf("next") }
        compose.runOnIdle { assertNull(StudioSession.opening) }
    }

    /** From the tap to the plate there is no moment in which something else could be put in the editor and then be replaced. */
    @Test fun aRecentFileIsLockedFromTheTapToThePlate() {
        val seen = CopyOnWriteArrayList<String?>()
        val phone = object : Platform by host { override fun readFile(id: String) = if (id == "index.json") null else cube.also { seen += StudioSession.opening } }
        compose.runOnIdle { StudioSession.recents = Recents(phone, gate); mainScope().launch { openRecent(studio, nav, RecentFile("1-a", "a.stl", 1, 3)) } }
        val changes = CopyOnWriteArrayList<String?>()
        compose.setContent { androidx.compose.runtime.LaunchedEffect(Unit) { androidx.compose.runtime.snapshotFlow { StudioSession.opening }.collect { changes += it } } }
        compose.waitForIdle()
        gate.step(); compose.waitForMain { gate.waits() } // the copy is read, and now the model in it
        compose.runOnIdle { assertEquals("a.stl", StudioSession.opening) }
        gate.step(); compose.waitForMain { names() == listOf("a") }
        compose.waitForIdle()
        assertEquals(listOf<String?>("a.stl"), seen); assertEquals(listOf("a.stl", null), changes.toList())
    }

    @Test fun aRecentFileThatIsGoneOrUnreadableUnlocksTheScreen() {
        var read: () -> ByteArray? = { null }
        val phone = object : Platform by host { override fun readFile(id: String) = if (id == "index.json") null else read(); override fun deleteFile(id: String) = Unit }
        compose.runOnIdle { StudioSession.recents = Recents(phone, gate) }
        for ((how, notice) in listOf<Pair<() -> ByteArray?, String>>({ null } to "no longer kept", { throw OutOfMemoryError() } to "more memory")) {
            read = how
            compose.runOnIdle { StudioSession.notice = null; mainScope().launch { openRecent(studio, nav, RecentFile("1-a", "a.stl", 1, 3)) } }
            compose.runOnIdle { assertEquals("a.stl", StudioSession.opening) }
            gate.step(); compose.waitForMain { StudioSession.notice != null }
            compose.runOnIdle { assertTrue(notice in StudioSession.notice!!); assertNull(StudioSession.opening) }
        }
    }

    @Test fun cancelAlsoDropsTheFilesThatWait() {
        compose.runOnIdle { StudioSession.start(host, null, mainScope()) }
        compose.waitForMain { StudioSession.studio!!.library != null }
        compose.runOnIdle { StudioSession.open("first.stl", cube); StudioSession.takePending(); StudioSession.open("waits.stl", cube, plate = 2); StudioSession.takePending(); StudioSession.cancelOpening() }
        gate.step(); compose.waitForMain { StudioSession.opening == null }
        compose.runOnIdle { StudioSession.takePending(); assertNull(StudioSession.opening); assertNull(StudioSession.asking); assertTrue(names(StudioSession.studio!!).isEmpty()) }
        // One that arrives after that opens as usual.
        compose.runOnIdle { StudioSession.open("later.stl", cube); StudioSession.takePending(); assertEquals("later.stl", StudioSession.opening) }
        gate.step(); compose.waitForMain { names(StudioSession.studio!!) == listOf("later") }
    }

    /** Several files go in the editor together: cancelled while a later one is read, the ones before it haven't changed anything. */
    @Test fun cancelDuringALaterFileLeavesEverythingAsItWas() {
        studio.addSample("old", Shapes.box(10f, 10f, 10f))
        val copying = Gate(); val recents = compose.runOnIdle { Recents(host, copying).also { StudioSession.recents = it } }
        compose.runOnIdle { offer("asked.stl") }
        val question = StudioSession.asking; assertTrue(question != null)
        picked = listOf("one.stl" to cube, "two.stl" to cube)
        for (pick in listOf<suspend () -> Unit>({ openProject(host, studio, nav) }, { addToProject(host, studio, nav) })) {
            compose.runOnIdle { mainScope().launch { pick() } }
            gate.step(); compose.waitForMain { StudioSession.opening == "two.stl" }
            compose.runOnIdle { assertEquals(listOf("old"), names()); StudioSession.cancelOpening() }
            gate.step(); compose.waitForMain { StudioSession.opening == null }
            compose.runOnIdle {
                assertEquals(listOf("old"), names()); assertEquals(StudioScreen.Home, nav.current); assertNull(StudioSession.notice)
                assertTrue(StudioSession.asking === question); assertTrue(recents.files.isEmpty()); assertTrue(!copying.waits())
            }
        }
        // Not cancelled, the first replaces the project, the second joins it, and both are kept.
        compose.runOnIdle { mainScope().launch { openProject(host, studio, nav) } }
        gate.step(); compose.waitForMain { StudioSession.opening == "two.stl" }
        gate.step(); compose.waitForMain { names() == listOf("one", "two") }
        compose.runOnIdle { assertEquals(StudioScreen.Plate, nav.current) }
        copying.step(); compose.waitForMain { recents.files.size == 1 }; copying.step(); compose.waitForMain { recents.files.size == 2 }
        // The file another app shared isn't lost with the old project: the question stays, and is about the new one now.
        compose.runOnIdle { assertTrue(StudioSession.asking === question); StudioSession.answer(false) }
        gate.step(); compose.waitForMain { names() == listOf("one", "two", "asked") }
        compose.runOnIdle { mainScope().launch { openProject(host, studio, nav) }; offer("again.stl") } // shared while the picker was open
        gate.step(); compose.waitForMain { StudioSession.opening == "two.stl" }
        gate.step(); compose.waitForMain { names() == listOf("one", "two") }
        compose.runOnIdle { assertEquals(listOf("again.stl"), StudioSession.asking!!.files.map { it.first }); StudioSession.answer(true) }
        gate.step(); compose.waitForMain { names() == listOf("again") }
    }

    /** A sheet is a window above the whole screen, the card with Cancel included. */
    @Test fun anOpenSheetMakesRoomForTheCard() {
        show { Home(studio, nav) }
        text("Slicing engine").performScrollTo().performClick(); text("About this engine").assertExists()
        compose.runOnIdle { offer("big.stl") }
        compose.waitForIdle(); compose.mainClock.advanceTimeBy(1000)
        text("About this engine").assertDoesNotExist(); text("Opening").assertExists()
        text("Cancel").performClick(); gate.step()
        compose.waitForMain { StudioSession.opening == null }
        compose.waitForIdle(); assertTrue(names().isEmpty())
        // It doesn't come back by itself, and opens again as usual.
        text("About this engine").assertDoesNotExist()
        text("Slicing engine").performScrollTo().performClick(); text("About this engine").assertExists()
    }

    /** The question what a file does to the project is outside the locked screens: opening another file doesn't answer it. */
    @Test fun anOpeningDoesNotAnswerTheQuestion() {
        studio.addSample("old", Shapes.box(10f, 10f, 10f))
        compose.setContent {
            CompositionLocalProvider(io.github.gccammelli.pandy.LocalPlatform provides ui, LocalPlatform provides host) { AppTheme {
                OpeningOverlay(StudioSession.opening, StudioSession::cancelOpening) { Home(studio, nav) }
                OpenChoiceSheet(studio)
            } }
        }
        compose.runOnIdle { offer("asked.stl") }
        compose.waitForIdle(); text("Replace the project").assertExists()
        picked = listOf("other.stl" to cube)
        compose.runOnIdle { mainScope().launch { addToProject(host, studio, nav) } }
        compose.waitForIdle(); compose.mainClock.advanceTimeBy(1000)
        text("Replace the project").assertExists()
        gate.step(); compose.waitForMain { names() == listOf("old", "other") }
        compose.runOnIdle { assertTrue(StudioSession.asking != null) }
    }

    /** A file that can't be read ends with its own error, also when Cancel came first: the good one before it must not go in then. */
    @Test fun cancelWinsOverAFileThatFailsAtTheSameMoment() {
        studio.addSample("old", Shapes.box(10f, 10f, 10f))
        picked = listOf("good.stl" to cube, "bad.stl" to byteArrayOf(1, 2, 3))
        for (cancel in listOf(true, false)) {
            compose.runOnIdle { mainScope().launch { openProject(host, studio, nav) } }
            gate.step(); compose.waitForMain { StudioSession.opening == "bad.stl" }
            gate.step(); if (cancel) StudioSession.cancelOpening() // the error is on its way to the main thread
            compose.waitForMain { StudioSession.opening == null }
            compose.runOnIdle {
                assertEquals(listOf(if (cancel) "old" else "good"), names())
                if (cancel) assertNull(StudioSession.notice) else assertTrue(StudioSession.notice!!.startsWith("Couldn't open bad.stl"))
            }
        }
    }

    @Test fun cancelWinsOverARecentCopyThatFailsAtTheSameMoment() {
        val phone = object : Platform by host { override fun readFile(id: String) = if (id == "index.json") null else error("EIO") }
        compose.runOnIdle { StudioSession.recents = Recents(phone, gate) }
        for (cancel in listOf(true, false)) {
            compose.runOnIdle { mainScope().launch { openRecent(studio, nav, RecentFile("1-a", "a.stl", 1, 3)) } }
            gate.step(); if (cancel) StudioSession.cancelOpening()
            compose.waitForMain { StudioSession.opening == null }
            compose.runOnIdle { if (cancel) assertNull(StudioSession.notice) else assertEquals("Couldn't open a.stl: EIO", StudioSession.notice) }
        }
    }

    /** One answer goes for all files that waited for it, so Cancel during any of them leaves the project. */
    @Test fun filesThatWaitForTheSameAnswerGoInTogether() {
        studio.addSample("old", Shapes.box(10f, 10f, 10f))
        for (cancel in listOf(true, false)) {
            compose.runOnIdle { offer("one.stl"); offer("two.stl"); assertEquals(listOf("one.stl", "two.stl"), StudioSession.asking!!.files.map { it.first }); StudioSession.answer(true) }
            gate.step(); compose.waitForMain { StudioSession.opening == "two.stl" }
            compose.runOnIdle { assertEquals(listOf("old"), names()); if (cancel) StudioSession.cancelOpening() }
            gate.step(); compose.waitForMain { StudioSession.opening == null }
            compose.runOnIdle { assertEquals(if (cancel) listOf("old") else listOf("one", "two"), names()); assertEquals(if (cancel) StudioScreen.Home else StudioScreen.Plate, nav.current) }
        }
    }

    /** Agreeing to replace a project, or opening a file with none, says nothing about a model that comes in while the file is read. */
    @Test fun aModelThatCameMeanwhileIsNotReplacedUnasked() {
        val phone = object : Platform by host { override suspend fun pickModels() = picked; override fun readFile(id: String) = if (id == "index.json") null else cube }
        picked = listOf("big.stl" to cube)
        val box = Shapes.box(10f, 10f, 10f)
        val ways = listOf<Pair<Int, suspend () -> Unit>>(1 to { openProject(phone, studio, nav) }, 2 to { openRecent(studio, nav, RecentFile("1-a", "big.stl", 1, 3)) }, 1 to { offer("big.stl"); StudioSession.answer(true) })
        for ((reads, way) in ways) for (before in listOf(emptyList(), listOf("old"))) {
            if (before.isEmpty() && way === ways.last().second) continue // nothing to ask about then
            compose.runOnIdle {
                studio.scene.replacePlates(listOf(io.github.gccammelli.pandy.studio.studio.ScenePlate())); before.forEach { studio.addSample(it, box) }; nav.stack.clear(); nav.stack += StudioScreen.Home
                StudioSession.recents = Recents(phone, gate); mainScope().launch { way() }
            }
            repeat(reads - 1) { gate.step(); compose.waitForMain { gate.waits() } }
            compose.runOnIdle { studio.addSample("sample", box) }
            gate.step(); compose.waitForMain { StudioSession.opening == null }
            compose.runOnIdle {
                assertEquals(before + "sample", names()); assertEquals(StudioScreen.Home, nav.current)
                assertEquals(listOf("big.stl"), StudioSession.asking?.files?.map { it.first })
                StudioSession.answer(true) // now they know
            }
            gate.step(); compose.waitForMain { names() == listOf("big") }
            gate.step(); compose.waitForIdle() // its copy
        }
    }

    @Test fun everyFileThatFailsIsReported() {
        compose.runOnIdle { offer("bad1.stl", "good.stl", "bad2.stl") }
        gate.step(); compose.waitForMain { StudioSession.opening == "good.stl" }
        gate.step(); compose.waitForMain { StudioSession.opening == "bad2.stl" }
        gate.step(); compose.waitForMain { StudioSession.opening == null }
        compose.runOnIdle {
            assertEquals(listOf("good"), names())
            assertEquals(listOf("Couldn't open bad1.stl", "Couldn't open bad2.stl"), StudioSession.notice!!.lines().map { it.substringBefore(":") })
        }
    }

    /** An opening that takes long enough for the card, read to the end; the clock then stands still. */
    private fun readWithTheCard(): Unit = with(compose) {
        runOnIdle { offer("big.stl") }
        waitForIdle(); mainClock.advanceTimeBy(400); text("Cancel").assertExists()
        mainClock.autoAdvance = false
        gate.step(); idleMain()
        assertTrue(StudioSession.adding != null); assertTrue(names().isEmpty())
    }

    /** Putting a big file in the editor stops the screen for seconds: by then it must not show a Cancel that does nothing. */
    @Test fun cancelIsGoneFromTheScreenBeforeTheFilesGoIn() {
        show { Home(studio, nav) }
        readWithTheCard()
        var frames = 0
        while (names().isEmpty()) {
            assertTrue(frames++ < 20); compose.mainClock.advanceTimeByFrame(); idleMain()
            if (names().isEmpty() && frames >= 2) { text("Cancel").assertDoesNotExist(); text("Adding to the plate").assertExists(); text("big.stl").assertExists() }
        }
        assertTrue(frames >= 3, "$frames frames")
        compose.mainClock.autoAdvance = true; compose.waitForIdle()
        compose.runOnIdle { assertEquals(listOf("big"), names()); assertNull(StudioSession.adding); assertEquals(StudioScreen.Plate, nav.current) }
    }

    @Test fun cancelAtTheLastMomentStillCounts() {
        show { Home(studio, nav) }
        readWithTheCard()
        StudioSession.cancelOpening()
        compose.mainClock.autoAdvance = true
        compose.waitForMain { StudioSession.opening == null }
        compose.runOnIdle { assertTrue(names().isEmpty()); assertNull(StudioSession.adding); assertEquals(StudioScreen.Home, nav.current); assertNull(StudioSession.notice) }
    }

    /** An app in the background draws no frames: the files go in without. */
    @Test fun filesGoInAlsoWhenNothingIsDrawn() {
        show { Home(studio, nav) }
        readWithTheCard()
        org.robolectric.Shadows.shadowOf(Looper.getMainLooper()).idleFor(java.time.Duration.ofMillis(600))
        assertEquals(listOf("big"), names()); assertNull(StudioSession.opening)
        compose.mainClock.autoAdvance = true
    }

    /** With no card on the screen, because the file was quick or another tab is shown, there is nothing to wait for. */
    @Test fun withoutTheCardFilesGoInAtOnce() {
        val away = androidx.compose.runtime.mutableStateOf(false)
        compose.setContent { CompositionLocalProvider(io.github.gccammelli.pandy.LocalPlatform provides ui, LocalPlatform provides host) { AppTheme { if (!away.value) OpeningOverlay(StudioSession.opening, StudioSession::cancelOpening) { Home(studio, nav) } } } }
        compose.runOnIdle { offer("quick.stl") }
        compose.waitForIdle(); compose.mainClock.autoAdvance = false
        gate.step(); idleMain(); assertEquals(listOf("quick"), names())
        compose.mainClock.autoAdvance = true; compose.waitForIdle()
        // The card was there, then the user went to another tab.
        compose.runOnIdle { mainScope().launch { addToProject(object : Platform by host { override suspend fun pickModels() = listOf("slow.stl" to cube) }, studio, StudioNav()) } }
        compose.waitForIdle(); compose.mainClock.advanceTimeBy(400); text("Cancel").assertExists()
        compose.runOnIdle { away.value = true }; compose.waitForIdle(); compose.mainClock.autoAdvance = false
        gate.step(); idleMain(); assertEquals(listOf("quick", "slow"), names())
        compose.mainClock.autoAdvance = true
    }

    /** Two openings one right after the other, with no frame in between: the card has to be drawn without Cancel for each, and neither waits longer than that. */
    @Test fun aSecondOpeningRightAfterTheFirstIsDrawnToo() {
        show { Home(studio, nav) }
        readWithTheCard()
        val first = StudioSession.adding
        runCatching { offer("next.stl") }
        var frames = 0
        while (names().isEmpty()) { assertTrue(frames++ < 20); compose.mainClock.advanceTimeByFrame(); idleMain() }
        idleMain(); assertEquals("next.stl", StudioSession.opening)
        gate.step(); idleMain()
        assertTrue(StudioSession.adding != null && StudioSession.adding !== first); assertEquals(listOf("big"), names())
        frames = 0
        while (names().size == 1) { assertTrue(frames++ < 20, "it waits for a frame that was there"); compose.mainClock.advanceTimeByFrame(); idleMain() }
        assertEquals(listOf("big", "next"), names())
        compose.mainClock.autoAdvance = true
    }
}

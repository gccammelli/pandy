// SPDX-License-Identifier: MIT
// Copyright (c) Giancarlo Cammelli
package io.github.gccammelli.pandy.studio.ui

import io.github.gccammelli.pandy.MainThreadStateRule
import androidx.activity.ComponentActivity
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.assertIsNotSelected
import androidx.compose.ui.test.assertIsSelected
import androidx.compose.ui.test.junit4.v2.createAndroidComposeRule
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performKeyInput
import androidx.compose.ui.test.pressKey
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.test.performTouchInput
import androidx.compose.ui.test.click
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performSemanticsAction
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.onFirst
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onAllNodesWithTag
import androidx.compose.ui.test.assertCountEquals
import androidx.compose.ui.test.onRoot
import androidx.compose.ui.test.captureToImage
import androidx.compose.ui.test.performImeAction
import androidx.compose.ui.test.performTextReplacement
import androidx.compose.ui.graphics.asAndroidBitmap
import io.github.gccammelli.pandy.PlatformUi
import io.github.gccammelli.pandy.studio.LocalPlatform
import io.github.gccammelli.pandy.studio.Platform
import io.github.gccammelli.pandy.studio.gcode.GcodeParser
import io.github.gccammelli.pandy.studio.io.Stl
import io.github.gccammelli.pandy.studio.model.Shapes
import io.github.gccammelli.pandy.studio.slicer.Setting
import io.github.gccammelli.pandy.studio.slicer.SliceJob
import io.github.gccammelli.pandy.studio.slicer.SliceOutcome
import io.github.gccammelli.pandy.studio.slicer.SliceRun
import io.github.gccammelli.pandy.studio.slicer.SlicedFilament
import io.github.gccammelli.pandy.studio.studio.SliceState
import io.github.gccammelli.pandy.studio.studio.Studio
import io.github.gccammelli.pandy.studio.studio.ViewMode
import io.github.gccammelli.pandy.ui.AppTheme
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import org.junit.After
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import kotlin.coroutines.CoroutineContext
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** The plate editor: top bar, chips, object tools, quick settings and the preview panel (the 3D view itself is not asserted on). */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], qualifiers = "w411dp-h891dp")
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class PlateScreenTest {
    @get:Rule(order = 0) val mainThreadState = MainThreadStateRule()
    @get:Rule(order = 1) val compose = createAndroidComposeRule<ComponentActivity>()

    private val picked = mutableListOf<Pair<String, ByteArray>>()
    private val sliceCalls = mutableListOf<String>()
    private val files = studioTestProfiles.toMutableMap().apply {
        put("profiles/BBL/process/std.json", """{"type":"process","name":"0.20mm Standard @BBL X1C","instantiation":"true","layer_height":"0.2","wall_loops":"2","enable_support":"0",
            "sparse_infill_density":"15%","support_type":"tree(auto)","compatible_printers":["Bambu Lab X1 Carbon 0.4 nozzle","Bambu Lab A1 mini 0.4 nozzle"]}""")
        put("pandy/schema.json", """{"wall_loops":{"type":"coInt","label":"Wall loops","min":1.0,"max":20.0},"sparse_infill_density":{"type":"coPercent","label":"Infill density"}}""")
    }
    private val host = object : Platform by StudioTestHost(files) {
        override suspend fun pickModels() = picked.toList().also { picked.clear() }
        override suspend fun slice(job: io.github.gccammelli.pandy.studio.slicer.SliceJob, onLog: (String) -> Unit): SliceRun {
            sliceCalls += job.process; error("engine unavailable")
        }
    }
    private val saved = mutableListOf<String>()
    private val ui = object : PlatformUi {
        override val appVersion = "test"
        override fun openUrl(url: String) = Unit
        override fun toast(message: String) = Unit
        override fun setDarkBars(dark: Boolean) = Unit
        override fun saveFile(name: String, mime: String, bytes: ByteArray, done: (Throwable?) -> Unit) { saved += name; done(null) }
        override fun openApp(androidPackage: String, storeUrl: String) = Unit
        override fun landscape(on: Boolean) = Unit
        override val canNotify = true
        override fun requestNotifications() = Unit
        override fun watchInBackground(on: Boolean) = Unit
        override fun pickImage(done: (ByteArray?) -> Unit) = done(null)
        override fun saveImage(jpeg: ByteArray, name: String, done: (Throwable?) -> Unit) = done(null)
    }
    private val studio = loadedStudio(host)
    private val nav = StudioNav()
    private val scene get() = studio.scene

    @Before @After fun clean() { StudioSession.reset(); StudioSession.notice = null }

    private fun show(studio: Studio = this.studio) = compose.setContent {
        CompositionLocalProvider(io.github.gccammelli.pandy.LocalPlatform provides ui, LocalPlatform provides host) { AppTheme { PlateScreen(studio, nav, null) } }
    }
    private fun text(t: String) = compose.onNodeWithText(t)

    /** Saves the screen for the pull request, when PANDY_FLOW_EVIDENCE names a folder. */
    private fun evidence(name: String) {
        val dir = System.getenv("PANDY_FLOW_EVIDENCE") ?: return
        compose.mainClock.advanceTimeBy(500) // a sheet slides in
        compose.runOnIdle {
            // The topmost window: a sheet is a dialog of its own.
            val view = android.view.inspector.WindowInspector.getGlobalWindowViews().last()
            val bmp = android.graphics.Bitmap.createBitmap(view.width, view.height, android.graphics.Bitmap.Config.ARGB_8888)
            view.draw(android.graphics.Canvas(bmp))
            java.io.File(dir).apply { mkdirs() }.resolve("$name.png").outputStream().use { bmp.compress(android.graphics.Bitmap.CompressFormat.PNG, 100, it) }
        }
    }

    @Test fun aSliceThePluginIsTooOldForOffersTheUpdateOnThePlate() {
        cube()
        studio.state = SliceState.Failed(Studio.oldPluginNozzles(listOf("High Flow", "High Flow")), pluginUpdate = true)
        show()
        text("Update slicer").assertExists()
        text("Not now").performClick()
        assertEquals(SliceState.Idle, studio.state)
        studio.state = SliceState.Failed("Object too tall.")
        compose.waitForIdle()
        text("Update slicer").assertDoesNotExist() // another failure: just its message
        studio.state = SliceState.Failed(Studio.oldPluginNozzles(listOf("High Flow", "High Flow")), pluginUpdate = true)
        evidence("plate-too-old")
    }
    private fun cube() { studio.addSample("Mochi", Shapes.box(20f, 20f, 20f)) }
    private fun count(t: String) = compose.onAllNodesWithText(t, substring = true).fetchSemanticsNodes().size

    @Test fun anEmptyPlateInvitesAModelAndTheTopBarShowsPrinterQualityAndFilament() {
        picked += "Luna.stl" to Stl.writeBinary(Shapes.box(10f, 10f, 10f))
        show()
        text("The plate is empty").assertExists(); text("X1 Carbon").assertExists(); text("0.4 mm").assertExists(); text("0.20mm Standard").assertExists(); text("PLA").assertExists()
        text("Slice").assertExists(); text("Preview").assertExists()
        text("Add a model").performClick()
        compose.waitForMain { scene.objects.isNotEmpty() }
        compose.runOnIdle { assertEquals(listOf("Luna"), scene.objects.map { it.name }) }
        text("The plate is empty").assertDoesNotExist()
    }

    @Test fun theChipsOpenTheirSheetsAndTheBackArrowLeavesThePlate() {
        nav.go(StudioScreen.Plate)
        show()
        text("X1 Carbon").performClick(); text("Printer").assertExists(); compose.onNodeWithContentDescription("Close").performClick()
        text("0.4 mm").performClick(); text("Nozzle").assertExists(); compose.onNodeWithContentDescription("Close").performClick()
        text("0.20mm Standard").performClick(); text("Quality").assertExists(); compose.onNodeWithContentDescription("Close").performClick()
        text("PLA").performClick(); text("Filament 1").assertExists(); compose.onNodeWithContentDescription("Close").performClick()
        compose.runOnIdle { assertEquals(StudioScreen.Plate, nav.current) }
    }

    @Test fun beforeTheProfilesLoadTheChipsOnlyNameTheirSettings() {
        show(Studio(host, mainScope()))
        text("Printer").assertExists()
        text("Nozzle").performClick()
        text("Size").assertExists(); text("Type").assertDoesNotExist()
        text("Done").performClick()
        text("Size").assertDoesNotExist()
    }

    /** The profiles with an X2D, which has two nozzles, in two sizes. */
    private fun withX2D(): Map<String, String> {
        val x2d = "Bambu Lab X2D 0.4 nozzle"; val x2d6 = "Bambu Lab X2D 0.6 nozzle"
        fun machine(name: String, d: String) = """{"type":"machine","name":"$name","instantiation":"true","printer_model":"Bambu Lab X2D","nozzle_diameter":["$d","$d"],
            "extruder_type":["Direct Drive","Bowden"],"extruder_variant_list":["Direct Drive Standard,Direct Drive High Flow,Direct Drive E3D High Flow","Bowden Standard,Bowden High Flow"],
            "default_filament_profile":["Bambu PLA Basic @BBL X1C"],"printable_height":"260"}"""
        return files.mapValues { (_, v) -> v.replace("\"Bambu Lab A1 mini 0.4 nozzle\"]", "\"Bambu Lab A1 mini 0.4 nozzle\",\"$x2d\",\"$x2d6\"]") } + mapOf(
            "profiles/BBL.json" to files.getValue("profiles/BBL.json").replace("\"machine_list\":[", "\"machine_list\":[{\"name\":\"$x2d\",\"sub_path\":\"machine/x2d.json\"},{\"name\":\"$x2d6\",\"sub_path\":\"machine/x2d6.json\"},"),
            "profiles/BBL/machine/x2d.json" to machine(x2d, "0.4"), "profiles/BBL/machine/x2d6.json" to machine(x2d6, "0.6"))
    }

    @Test fun theNozzleSheetSetsEachNozzleOfATwoNozzlePrinter() {
        val x2d = "Bambu Lab X2D 0.4 nozzle"; val x2d6 = "Bambu Lab X2D 0.6 nozzle"
        val studio = loadedStudio(StudioTestHost(withX2D()), x2d)
        studio.setConnectedNozzles(x2d, listOf("High Flow", "Standard"), "A")
        val screen = androidx.compose.runtime.mutableStateOf(true)
        compose.setContent {
            CompositionLocalProvider(io.github.gccammelli.pandy.LocalPlatform provides ui, LocalPlatform provides host) {
                AppTheme { if (screen.value) Home(studio, nav) else PlateScreen(studio, nav, null) }
            }
        }
        text("Nozzles").assertExists(); text("0.4 mm · HF left").assertExists() // on Studio's first screen too
        compose.runOnIdle { screen.value = false }
        text("X2D").assertExists()
        text("0.4 mm · HF left").performClick()
        text("Nozzles").assertExists(); text("Size of both nozzles").assertExists(); text("Left nozzle").assertExists(); text("Right nozzle").assertExists()
        assertEquals(1, count("E3D High Flow")) // the left one only
        evidence("nozzle-sheet")
        compose.onAllNodesWithText("High Flow")[1].performClick() // the right one's
        compose.runOnIdle { assertEquals(listOf("High Flow", "High Flow"), studio.nozzleVolumeTypes()) }
        text("The connected printer has 0.4 mm, High Flow left, Standard right. It won't print a plate sliced for other nozzles.").assertExists()
        evidence("nozzle-sheet-mismatch")
        text("0.6 mm").performClick()
        compose.runOnIdle { assertEquals(x2d6, studio.printer!!.name); assertEquals(null, studio.nozzleVolumeTypes()) }
        text("Done").performClick()
        text("Nozzles").assertDoesNotExist(); text("0.6 mm").assertExists()
    }

    @Test fun aSecondFilamentIsAddedAndGivenToAnObject() {
        cube(); studio.addSample("Robbie", Shapes.box(20f, 20f, 20f))
        val (mochi, robbie) = scene.objects.toList()
        show()
        compose.onNodeWithContentDescription("Filament 1, PLA").assertDoesNotExist() // nothing to choose from yet
        text("Filament").performScrollTo()
        evidence("several-filaments-one")
        text("Filament").performClick()
        text("Filament 2").assertExists(); text("Nozzle").assertDoesNotExist() // the X1 Carbon has one
        evidence("several-filaments-sheet")
        text("Bambu PETG HF").performClick()
        compose.runOnIdle {
            assertEquals(listOf("Bambu PLA Basic @BBL X1C", "Bambu PETG HF @BBL X1C"), studio.filaments.map { it.first.name })
            assertEquals(2, studio.filaments.map { it.second.uppercase() }.distinct().size, "a new filament gets a colour of its own")
            assertEquals(listOf(0, 0), scene.objects.map { it.filament }, "and no object until one is given it")
            assertEquals(robbie.id, scene.selected)
        }
        compose.onNodeWithContentDescription("Filament 1, PLA").assertIsSelected()
        compose.onNodeWithContentDescription("Filament 2, PETG").assertIsNotSelected().performClick().assertIsSelected()
        compose.runOnIdle { assertEquals(0, mochi.filament); assertEquals(1, robbie.filament) }
        evidence("several-filaments-object")
        text("PETG").performClick(); text("Remove this filament").performClick()
        compose.runOnIdle { assertEquals(1, studio.filaments.size); assertEquals(listOf(0, 0), scene.objects.map { it.filament }) }
        compose.onNodeWithContentDescription("Filament 1, PLA").assertDoesNotExist()
    }

    @Test fun onTwoNozzlesAFilamentCanBeGivenItsNozzle() {
        val two = loadedStudio(StudioTestHost(withX2D()), "Bambu Lab X2D 0.4 nozzle")
        show(two)
        text("PLA").performClick()
        text("Nozzle").assertDoesNotExist() // one filament: the slicer's choice makes no difference
        compose.onNodeWithContentDescription("Close").performClick()
        text("Filament").performScrollTo().performClick()
        text("Auto").assertExists(); text("Right").performClick()
        evidence("several-filaments-nozzle")
        text("Bambu PLA Basic").performClick()
        compose.runOnIdle { assertEquals(listOf(null, "right"), listOf(two.chosenNozzle(0), two.chosenNozzle(1))) }
        compose.onAllNodesWithText("PLA").onFirst().performClick()
        text("Left").performClick()
        compose.runOnIdle { assertEquals("left", two.chosenNozzle(0)) }
        text("Auto").performClick()
        compose.runOnIdle { assertNull(two.chosenNozzle(0)) }
    }

    @Test fun theBuildPlateChipOpensItsPickerAndChoosesCoolPlate() {
        show()
        text("Textured PEI").performScrollTo().performClick()
        text("Build plate").assertExists()
        text("Cool Plate").performClick()
        text("Cool").assertExists()
    }

    @Test fun theObjectPanelRotatesScalesTipsDuplicatesAndDeletes() {
        cube(); show()
        text("Mochi").assertExists(); text("20.0 × 20.0 × 20.0 mm").assertExists(); text("100%").assertExists()
        val o = scene.objects.single()
        text("Rotate").performClick()
        text("+90° Z").performClick(); compose.runOnIdle { assertEquals(90f, o.rotZ) }
        text("−90° Z").performClick(); text("−90° Z").performClick(); compose.runOnIdle { assertEquals(-90f, o.rotZ) }
        text("+90° Z").performClick(); text("X").performClick(); text("+90° X").performClick(); compose.runOnIdle { assertEquals(90f, o.rotX) }
        text("Done").performClick()
        compose.onNode(SemanticsMatcher.keyIsDefined(SemanticsActions.SetProgress)).performSemanticsAction(SemanticsActions.SetProgress) { it(200f) }
        compose.runOnIdle { assertEquals(2f, o.scale.x, 0.01f) }
        text("200%").assertExists(); text("40.0 × 40.0 × 40.0 mm").assertExists()
        text("Reset").performClick()
        compose.runOnIdle { assertEquals(0f, o.rotX); assertEquals(0f, o.rotZ); assertEquals(1f, o.scale.x) }
        text("Duplicate").performClick(); compose.runOnIdle { assertEquals(2, scene.objects.size) }
        text("Delete").performScrollTo().performClick(); compose.runOnIdle { assertEquals(listOf(1L), scene.objects.map { it.id }); assertNull(scene.selected) }
        text("Add").assertExists() // back to the plate tools
    }

    @Test fun theRotatePanelTurnsByAnyAngleFromWhereItStarted() {
        cube(); show()
        val o = scene.objects.single()
        evidence("orientation-tools")
        text("Rotate").performClick(); text("0°").assertExists()
        fun slide(to: Float) = compose.onNode(SemanticsMatcher.keyIsDefined(SemanticsActions.SetProgress)).performSemanticsAction(SemanticsActions.SetProgress) { it(to) }
        slide(33.4f); text("33°").assertExists(); compose.runOnIdle { assertEquals(33f, o.rotZ) }
        slide(-0.4f); text("0°").assertExists(); text("-0°").assertDoesNotExist()
        slide(-20f); compose.runOnIdle { assertEquals(-20f, o.rotZ) }
        text("+45° Z").performClick(); compose.runOnIdle { assertEquals(25f, o.rotZ) }
        evidence("rotate")
        text("25°").performClick() // typed
        compose.onNodeWithTag("angle").performTextReplacement("12,5"); compose.onNodeWithContentDescription("Turn the other way").performClick()
        evidence("rotate-typed")
        text("Turn").performClick(); compose.runOnIdle { assertEquals(-12.5f, o.rotZ) }; text("-12.5°").assertExists()
        text("-12.5°").performClick(); compose.onNodeWithContentDescription("Turn the other way").performClick(); compose.onNodeWithTag("angle").performImeAction() // the keyboard's own Done
        compose.runOnIdle { assertEquals(12.5f, o.rotZ) }; text("12.5°").performClick(); compose.onNodeWithTag("angle").performTextReplacement("−12.5"); text("Turn").performClick()
        // A typed minus sign is taken off by the sign button, like the keyboard's hyphen.
        text("-12.5°").performClick(); compose.onNodeWithTag("angle").performTextReplacement("−30"); compose.onNodeWithContentDescription("Turn the other way").performClick()
        text("30").assertExists(); compose.onNodeWithContentDescription("Close").performClick()
        text("-12.5°").performClick(); compose.onNodeWithTag("angle").performTextReplacement("-"); text("Turn").assertIsNotEnabled()
        compose.onNodeWithTag("angle").performImeAction(); compose.runOnIdle { assertEquals(12.5f, -o.rotZ) } // nothing to turn by yet
        compose.onNodeWithTag("angle").performTextReplacement("-999"); text("Turn").assertIsNotEnabled()
        compose.onNodeWithTag("angle").performTextReplacement("1a2"); text("Turn").assertIsEnabled()
        compose.onNodeWithTag("angle").performTextReplacement("999"); text("Turn").assertIsNotEnabled(); compose.onNodeWithContentDescription("Close").performClick()
        // Past the half turn it goes on from the other end; another axis starts from here, at nothing.
        text("−90° Z").performClick(); text("−90° Z").performClick(); text("167.5°").assertExists()
        text("+90° Z").performClick(); text("+90° Z").performClick(); text("-12.5°").assertExists() // and back again, past the other end
        text("Y").performClick(); text("0°").assertExists(); text("−45° Y").performClick(); compose.runOnIdle { assertEquals(31.01f, o.worldBounds().size.z, 0.01f) }
        text("−45° Y").assertExists(); text("-45°").performClick(); text("From -360 to 360 degrees, counter-clockwise seen from behind.").assertExists(); compose.onNodeWithContentDescription("Close").performClick()
        text("X").performClick(); text("0°").performClick(); text("From -360 to 360 degrees, counter-clockwise seen from the right.").assertExists(); compose.onNodeWithContentDescription("Close").performClick()
        text("Done").performClick(); text("Lay on face").assertExists()
        text("Rotate").performClick(); compose.runOnIdle { studio.addSample("Robbie", Shapes.box(20f, 20f, 20f)) }
        text("Robbie").assertExists(); text("Lay on face").assertExists() // the panel was for the other object
    }

    @Test fun whatTakesLongerSaysSoAndCanBeCancelled() {
        var cancelled = 0
        compose.mainClock.autoAdvance = false
        compose.setContent {
            CompositionLocalProvider(io.github.gccammelli.pandy.LocalPlatform provides ui) { AppTheme { Working("Finding the best way up", androidx.compose.ui.Modifier) { cancelled++ } } }
        }
        compose.mainClock.advanceTimeBy(100); text("Finding the best way up").assertDoesNotExist()
        compose.mainClock.advanceTimeBy(400); text("Finding the best way up").assertExists(); text("Cancel").performClick()
        compose.mainClock.advanceTimeBy(100); assertEquals(1, cancelled)
    }

    @Test fun layOnFaceOffersTheSidesUntilOneIsTappedOrItIsCancelled() {
        studio.addSample("Slab", Shapes.box(40f, 30f, 10f)); show()
        val o = scene.objects.single()
        text("Lay on face").performClick(); compose.waitForMain { scene.offeredSides != null }
        assertEquals(1, count("Tap the blue side that should lie on the plate.")); text("Delete").assertDoesNotExist()
        evidence("lay-on-face")
        text("Cancel").performClick(); compose.runOnIdle { assertNull(scene.offeredSides) }; text("Lay on face").assertExists()
        text("Lay on face").performClick(); compose.waitForMain { scene.offeredSides != null }
        // A finger on the side that faces the viewer.
        compose.runOnIdle {
            val v = plateView()!!
            val cam = v.javaClass.getDeclaredField("camera").also { it.isAccessible = true }.get(v) as io.github.gccammelli.pandy.studio.studio.OrbitCamera
            cam.width = 400; cam.height = 300
            val p = cam.viewProj().transformPoint(io.github.gccammelli.pandy.studio.model.Vec3(o.x, o.y - 15f, 5f))
            val x = (p.x + 1f) / 2f * cam.width; val y = (1f - p.y) / 2f * cam.height
            listOf(android.view.MotionEvent.ACTION_DOWN, android.view.MotionEvent.ACTION_UP).forEach { v.dispatchTouchEvent(android.view.MotionEvent.obtain(0L, 0L, it, x, y, 0)) }
        }
        compose.runOnIdle { assertEquals(30f, o.worldBounds().size.z, 0.01f); assertNull(scene.offeredSides); assertEquals(o.id, scene.selected) }
        text("Lay on face").assertExists()
    }

    @Test fun autoOrientTurnsTheObjectOrTheWholePlateAndSaysWhenNothingIsBetter() {
        studio.addSample("Tower", Shapes.box(10f, 10f, 60f)); show()
        val o = scene.objects.single()
        text("Auto orient").performClick(); compose.waitForMain { studio.orienter.busy == null }
        compose.runOnIdle { assertEquals(10f, o.worldBounds().size.z, 0.01f) }
        text("Auto orient").performClick(); compose.waitForMain { studio.notice != null }
        text("Tower already stands the way it prints best.").assertExists(); compose.onNodeWithContentDescription("Dismiss").performClick()
        compose.runOnIdle { o.rotation = io.github.gccammelli.pandy.studio.model.Rotation.NONE; scene.selected = null }
        text("Auto orient").performClick(); compose.waitForMain { studio.orienter.busy == null }
        compose.runOnIdle { assertEquals(10f, o.worldBounds().size.z, 0.01f); scene.objects.clear() }
        text("Auto orient").assertIsNotEnabled()
    }

    @Test fun deselectingShowsThePlateToolsWhichArrangeAndClear() {
        cube(); studio.addSample("Robbie", Shapes.box(20f, 20f, 20f))
        show()
        text("Robbie").assertExists()
        compose.onNodeWithContentDescription("Deselect").performClick()
        text("Arrange").assertIsEnabled(); text("Clear").assertIsEnabled()
        scene.objects.forEach { it.x = 40f; it.y = 40f }
        text("Arrange").performClick()
        compose.runOnIdle {
            val a = scene.objects[0].worldBounds(); val b = scene.objects[1].worldBounds()
            assertTrue(a.max.x <= b.min.x || b.max.x <= a.min.x || a.max.y <= b.min.y || b.max.y <= a.min.y)
        }
        text("Clear").performClick()
        compose.runOnIdle { assertTrue(scene.objects.isEmpty()); assertNull(scene.selected) }
        text("Arrange").assertIsNotEnabled(); text("Clear").assertIsNotEnabled(); text("The plate is empty").assertExists()
    }

    @Test fun quickSettingsToggleSupportsAndEditInfillAndWalls() {
        cube(); scene.selected = null
        show()
        text("No supports").performClick()
        compose.runOnIdle { assertEquals(Setting.One("1"), studio.overrides["enable_support"]) }
        text("Supports: on").performClick()
        compose.runOnIdle { assertTrue(studio.overrides.isEmpty()) }
        text("Infill 15%").performClick(); text("Infill density").assertExists(); compose.onNodeWithContentDescription("Close").performClick()
        text("Walls 2").performClick(); text("Wall loops").assertExists(); compose.onNodeWithContentDescription("Close").performClick()
        text("Brim: auto_brim").assertExists()
        compose.runOnIdle { studio.set("wall_loops", Setting.One("3")) }
        text("All settings · 1 changed").performScrollTo().performClick()
        compose.runOnIdle { assertEquals(StudioScreen.Settings(), nav.current) }
    }

    @Test fun theSettingsToolAndTheAddToolWork() {
        picked += "Luna.stl" to Stl.writeBinary(Shapes.box(10f, 10f, 10f))
        cube(); scene.selected = null
        show()
        text("Settings").performClick()
        compose.runOnIdle { assertEquals(StudioScreen.Settings(), nav.current) }
        text("Add").performClick()
        compose.waitForMain { scene.objects.size == 2 }
    }

    @Test fun objectsOutsideTheBedAreFlaggedAndBlockSlicing() {
        cube(); show()
        text("Slice").performClick()
        compose.waitUntil(5000) { sliceCalls.isNotEmpty() }
        compose.runOnIdle { assertEquals(listOf("0.20mm Standard @BBL X1C"), sliceCalls); assertEquals(SliceState.Failed("engine unavailable"), studio.state) }
        text("engine unavailable").assertExists()
        compose.onNodeWithContentDescription("Dismiss").performClick()
        compose.runOnIdle { assertEquals(SliceState.Idle, studio.state) }
        compose.runOnIdle { scene.objects.single().x = 900f; scene.touch() }
        text("1 object is outside the printable area").assertExists()
        sliceCalls.clear(); text("Slice").performClick(); compose.runOnIdle { assertTrue(sliceCalls.isEmpty()) }
    }

    @Test fun aSlicingCardShowsProgressAndCancels() {
        cube(); show()
        studio.state = SliceState.Running("Generating walls", .4f)
        text("Generating walls").assertExists(); text("Slicing").assertExists()
        text("Cancel").performClick()
        compose.runOnIdle { assertEquals(SliceState.Idle, studio.state) }
        text("Generating walls").assertDoesNotExist()
    }

    private fun plateView(v: android.view.View = compose.activity.window.decorView): android.opengl.GLSurfaceView? = when (v) {
        is android.opengl.GLSurfaceView -> v
        is android.view.ViewGroup -> (0 until v.childCount).firstNotNullOfOrNull { plateView(v.getChildAt(it)) }
        else -> null
    }

    /** Drags the only object with a finger on the 3D view. */
    private fun dragTheObject() = compose.runOnIdle {
        val v = plateView()!!; val o = scene.objects.single()
        val cam = v.javaClass.getDeclaredField("camera").also { it.isAccessible = true }.get(v) as io.github.gccammelli.pandy.studio.studio.OrbitCamera
        cam.width = 400; cam.height = 300
        val p = cam.viewProj().transformPoint(io.github.gccammelli.pandy.studio.model.Vec3(o.x, o.y, 0f))
        val x = (p.x + 1f) / 2f * cam.width; val y = (1f - p.y) / 2f * cam.height
        listOf(android.view.MotionEvent.ACTION_DOWN to x, android.view.MotionEvent.ACTION_MOVE to x + 40f, android.view.MotionEvent.ACTION_UP to x + 40f).forEach { (action, at) ->
            v.dispatchTouchEvent(android.view.MotionEvent.obtain(0L, 0L, action, at, y, 0))
        }
    }

    @Test fun whileSlicingNothingOnThePlateCanBeChanged() {
        cube(); show(); text("Rotate").performClick()
        val o = scene.objects.single(); val x = o.x; val y = o.y
        val controls = listOf("X1 Carbon", "0.4 mm", "PLA", "Plate 1", "+90° Z", "Done")
        fun middle(t: String) = compose.onAllNodesWithText(t).onFirst().fetchSemanticsNode().boundsInRoot.center
        val places = controls.map(::middle)
        val slicing = SliceState.Running("Generating walls", .4f)
        studio.state = slicing; compose.waitForIdle()
        evidence("plate-locked-while-slicing")
        controls.forEach { compose.onAllNodesWithText(it).assertCountEquals(0) } // nor from a screen reader
        places.forEach { at -> compose.onRoot().performTouchInput { click(at) } }
        dragTheObject()
        compose.runOnIdle {
            assertEquals<SliceState>(slicing, studio.state)
            assertEquals(listOf(o), scene.objects.toList()); assertEquals(x, o.x); assertEquals(y, o.y); assertEquals(0f, o.rotZ)
        }
        text("Cancel").performClick()
        text("+90° Z").performClick() // free again
        dragTheObject()
        compose.runOnIdle { assertEquals(90f, o.rotZ); assertTrue(o.x != x) }
    }

    @Test fun draggingAnObjectAfterSlicingDropsTheOldResult() {
        cube(); sliced(); show()
        text("Prepare").performClick()
        dragTheObject()
        compose.runOnIdle { assertEquals(SliceState.Idle, studio.state); assertNull(scene.preview) }
    }

    @Test fun scalingAnObjectAfterSlicingDropsTheOldResultBeforeTheFingerLifts() {
        cube(); sliced(); show()
        text("Prepare").performClick()
        compose.onNode(SemanticsMatcher.keyIsDefined(SemanticsActions.SetProgress)).performTouchInput { down(center); moveBy(androidx.compose.ui.geometry.Offset(width / 4f, 0f)) }
        compose.runOnIdle { assertTrue(scene.objects.single().scale.x > 1f); assertEquals(SliceState.Idle, studio.state); assertNull(scene.preview) }
    }

    @Test fun aFingerAlreadyOnTheScaleSliderChangesNothingOnceThePlateLocks() {
        cube(); show()
        val at = compose.onNode(SemanticsMatcher.keyIsDefined(SemanticsActions.SetProgress)).fetchSemanticsNode().boundsInRoot
        compose.onRoot().performTouchInput { down(at.center); moveBy(androidx.compose.ui.geometry.Offset(at.width / 8f, 0f)) }
        val slicing = SliceState.Running("Generating walls", .4f)
        val scale = compose.runOnIdle { scene.objects.single().scale.x.also { studio.state = slicing } }
        assertTrue(scale > 1f)
        compose.onRoot().performTouchInput { moveBy(androidx.compose.ui.geometry.Offset(at.width / 8f, 0f)); up() }
        compose.runOnIdle { assertEquals(scale, scene.objects.single().scale.x); assertEquals<SliceState>(slicing, studio.state) }
    }

    @Test fun aKeyboardChangesNothingWhileSlicing() {
        cube(); show()
        compose.onNode(SemanticsMatcher.keyIsDefined(SemanticsActions.SetProgress)).performSemanticsAction(SemanticsActions.RequestFocus)
        compose.onRoot().performKeyInput { pressKey(Key.DirectionRight) }
        val scale = compose.runOnIdle { scene.objects.single().scale.x }
        assertTrue(scale != 1f) // the key reaches the slider while nothing is sliced
        val slicing = SliceState.Running("Generating walls", .4f)
        studio.state = slicing; compose.waitForIdle()
        compose.onRoot().performKeyInput { pressKey(Key.DirectionRight); pressKey(Key.Enter); pressKey(Key.Tab); pressKey(Key.Enter); pressKey(Key.Spacebar) }
        compose.runOnIdle { assertEquals(scale, scene.objects.single().scale.x); assertEquals<SliceState>(slicing, studio.state) }
    }

    @Test @Config(qualifiers = "w640dp-h360dp-land") fun slicingCanBeCancelledOnASmallPhoneHeldSideways() {
        cube(); show()
        studio.state = SliceState.Running("Generating walls", .4f)
        text("Slicing").assertIsDisplayed()
        evidence("plate-locked-sideways")
        val cancel = text("Cancel").assertIsDisplayed().fetchSemanticsNode()
        assertTrue(cancel.boundsInRoot.height >= cancel.size.height) // whole, not a strip of it
        text("Cancel").performClick()
        compose.runOnIdle { assertEquals(SliceState.Idle, studio.state) }
    }

    @Test @Config(qualifiers = "w640dp-h360dp-land") fun findingTheBestWayUpCanBeCancelledOnASmallPhoneHeldSideways() {
        // Work that never gets its turn again once held, so the card stays up.
        var held = false
        val main = Dispatchers.Main
        val scope = CoroutineScope(SupervisorJob() + object : CoroutineDispatcher() {
            override fun dispatch(context: CoroutineContext, block: Runnable) { if (!held) main.dispatch(context, block) }
        })
        val busy = loadedStudio(host, scope = scope)
        busy.addSample("Mochi", Shapes.box(20f, 20f, 20f))
        show(busy)
        held = true
        compose.runOnIdle { busy.orienter.auto() }
        compose.waitForMain { count("Finding the best way up") > 0 } // it shows after a moment, not for quick work
        text("Finding the best way up").assertIsDisplayed()
        val cancel = text("Cancel").assertIsDisplayed().fetchSemanticsNode()
        assertTrue(cancel.boundsInRoot.height >= cancel.size.height) // whole, not a strip of it
        text("Cancel").performClick()
        compose.runOnIdle { assertNull(busy.orienter.busy) }
        scope.cancel()
    }

    @Test fun aNoticeFromOpeningFilesCanBeDismissed() {
        cube(); StudioSession.notice = "Couldn't open broken.stl: bad file"
        show()
        text("Couldn't open broken.stl: bad file").assertExists()
        compose.onNodeWithContentDescription("Dismiss").performClick()
        compose.runOnIdle { assertNull(StudioSession.notice) }
    }

    private val gcode = "; total estimated time: 1h 41m 21s\n; total filament length [mm] : 3716.44\n; total filament weight [g] : 11.17\nM83\n" +
        "; CHANGE_LAYER\n; Z_HEIGHT: 0.2\n; FEATURE: Outer wall\nG1 X1 Y0 Z0.2 E0.5\n; FEATURE: Sparse infill\nG1 X2 Y0 E0.5\n; CHANGE_LAYER\n; Z_HEIGHT: 0.4\n; FEATURE: Outer wall\nG1 X3 Y0 Z0.4 E0.5\n"
    private fun sliced(warnings: List<String> = emptyList(), slicerWarnings: List<String> = emptyList(), file: ByteArray? = byteArrayOf(1, 2, 3),
                       studio: Studio = this.studio, filaments: List<SlicedFilament>? = null) {
        val model = GcodeParser.parse(gcode)
        val run = SliceRun(SliceOutcome(0, "Success."), 0, file, 10, emptyList(), null, slicerWarnings)
        studio.scene.apply { preview = model; layerLow = 1; layerHigh = model.layers.size; mode = ViewMode.PREVIEW }
        studio.state = SliceState.Done(run, model, warnings, filaments = filaments)
    }

    @Test fun whatTheSlicerWarnedAboutIsShownAndGoesToThePrintSheet() {
        val warning = "It seems object Mochi has floating regions. Please re-orient the object or enable support generation."
        cube(); sliced(slicerWarnings = listOf(warning)); show()
        text(warning).assertExists()
        evidence("preview-floating-regions")
        text("Print").performClick()
        compose.runOnIdle { assertEquals(listOf(warning), assertNotNull(StudioSession.print).warnings) }
    }

    @Test fun aLongListOfWarningsLeavesPrintInReach() {
        val warnings = List(20) { "It seems object Mochi $it has floating regions. Please re-orient the object or enable support generation." }
        cube(); sliced(slicerWarnings = warnings); show()
        text(warnings.first()).assertIsDisplayed()
        text("Print").assertIsDisplayed().assertIsEnabled()
        text(warnings.last()).performScrollTo().assertIsDisplayed()
        text("Print").assertIsDisplayed()
    }

    @Test fun thePreviewPanelShowsTheResultsAndHandsThePlateToPrinting() {
        cube(); sliced(); show()
        text("1h 41m").assertExists(); text("11.2 g").assertExists(); text("3.72 m").assertExists(); text("Layers").assertExists()
        text("Outer wall").assertExists(); text("Sparse infill").assertExists(); text("Travel").assertDoesNotExist()
        text("0.4").assertExists() // the layer rail shows the top layer's height
        text("Print").performClick()
        compose.runOnIdle {
            val p = assertNotNull(StudioSession.print)
            assertEquals("Mochi.gcode.3mf", p.name); assertEquals("Bambu Lab X1 Carbon 0.4 nozzle", p.printer)
            assertEquals(listOf(mapOf("id" to "1", "type" to "PLA", "color" to "#00AE42")), p.filaments)
        }
        compose.onNodeWithContentDescription("Save").performClick()
        compose.runOnIdle { assertEquals(listOf("Mochi.gcode.3mf"), saved) }
        text("Saved to Downloads.").assertExists()
    }

    /** The print goes by what the sliced file lists: its filaments' numbers and the nozzle each was sliced for. */
    @Test fun aPlateWithSeveralFilamentsIsHandedToPrintingWithTheirNumbersAndNozzles() {
        val two = loadedStudio(StudioTestHost(withX2D()), "Bambu Lab X2D 0.4 nozzle")
        val pla = two.filaments.single().first
        two.setFilament(1, pla, "#112233"); two.setFilament(2, pla, "#FFFFFF")
        two.addSample("Mochi", Shapes.box(20f, 20f, 20f))
        sliced(studio = two, filaments = listOf(SlicedFilament(1, "right"), SlicedFilament(3, "left")))
        show(two)
        text("Print").performClick()
        compose.runOnIdle {
            val p = assertNotNull(StudioSession.print)
            assertEquals(listOf("1" to "#00AE42", "3" to "#FFFFFF"), p.filaments.map { it["id"] to it["color"] })
            assertEquals(listOf<String?>("right", "left"), p.nozzles)
        }
    }

    @Test fun aFullPlateOffersNoMoreFilaments() {
        val pla = studio.filaments.single().first
        repeat(SliceJob.MAX_FILAMENTS - 2) { studio.setFilament(it + 1, pla, "#112233") }
        show()
        text("Filament").assertExists()
        compose.runOnIdle { studio.setFilament(SliceJob.MAX_FILAMENTS - 1, pla, "#112233") }
        text("Filament").assertDoesNotExist()
    }

    @Test fun warningsBlockPrintingAndTreeSupportsCarryANote() {
        cube(); studio.set("enable_support", Setting.One("1")); sliced(listOf("Nozzle temperature too high"))
        show()
        text("Nozzle temperature too high").assertExists()
        assertEquals(1, count("Tree supports: the part matches Bambu Studio"))
        text("Print").assertIsNotEnabled().performClick()
        compose.runOnIdle { assertNull(StudioSession.print) }
    }

    @Test fun aPlateWithoutASlicedFileCantBePrinted() {
        cube(); sliced(file = null); show()
        text("Print").assertIsNotEnabled().performClick()
        compose.runOnIdle { assertNull(StudioSession.print) }
    }

    @Test fun theSegmentedSwitchMovesBetweenPrepareAndPreview() {
        cube(); show()
        text("Preview").performClick()
        compose.runOnIdle { assertEquals(ViewMode.PREPARE, scene.mode) } // no slice yet: disabled
        sliced(); compose.waitForIdle()
        text("Prepare").performClick(); compose.runOnIdle { assertEquals(ViewMode.PREPARE, scene.mode) }
        text("Preview").performClick(); compose.runOnIdle { assertEquals(ViewMode.PREVIEW, scene.mode) }
    }

    @Test fun formattersAndColoursFollowTheirRules() {
        assertEquals("1h 41m", duration(6081)); assertEquals("2m 5s", duration(125))
        assertEquals("1.3", 1.26f.fmt()); assertEquals("3", 2.6f.fmt(0)); assertEquals("1.25", 1.254f.fmt(2)); assertEquals("1.25", 1.254f.fmt(9))
        assertEquals(hexColor("#FF7D38"), featureColor(io.github.gccammelli.pandy.studio.gcode.Feature.entries.first()))
        assertEquals(hexColor("#E0409C"), hexColor("zzz"))
        assertEquals(androidx.compose.ui.graphics.Color(0xFF00AE42), hexColor("#00AE42"))
    }

    /** Saves what the screen shows when PANDY_SHOTS names a folder (pictures for a pull request). */
    private fun shot(name: String) {
        val dir = System.getenv("PANDY_SHOTS") ?: return
        val image = compose.onRoot().captureToImage().asAndroidBitmap()
        java.io.File(dir, "$name.png").outputStream().use { image.compress(android.graphics.Bitmap.CompressFormat.PNG, 100, it) }
    }

    @Test fun theLayersSheetSetsAdaptiveLayersRangesAndResets() {
        studio.addSample("Ball", io.github.gccammelli.pandy.studio.model.Shapes.lathe((0..40).map { i ->
            val t = Math.PI * i / 40; (if (i == 0 || i == 40) 0f else (10 * Math.sin(t)).toFloat()) to (10 - 10 * Math.cos(t)).toFloat() }, 48))
        val o = scene.objects.single()
        show()
        text("Uniform").performClick()
        text("Layer heights · Ball").assertExists()
        compose.onNodeWithTag("layers-summary").assertExists()
        compose.runOnIdle { assertEquals(100, studio.layerPlan()!!.objects[0].plan.count) } // 20 mm in 0.2 mm layers
        shot("layers-uniform")
        compose.onAllNodesWithText("Adaptive").onFirst().performClick()
        compose.runOnIdle { assertNotNull(o.layers.adaptive); assertTrue(studio.layerPlan()!!.objects[0].plan.count != 100) }
        text("Quality").assertExists(); text("Smoothing").assertExists()
        shot("layers-adaptive")
        compose.onNodeWithTag("layers-add-range").performScrollTo().performClick()
        compose.onNodeWithTag("range-from").performTextReplacement("2")
        compose.onNodeWithTag("range-to").performTextReplacement("5")
        compose.onNodeWithTag("range-height").performTextReplacement("0.4")
        text("Layers of 0.07–0.3 mm on this printer").assertExists() // the test printer: Bambu's defaults for a 0.4 nozzle
        compose.onNodeWithTag("range-height").performTextReplacement("0.1")
        compose.onNodeWithTag("range-add").performClick()
        compose.runOnIdle { assertEquals(listOf(io.github.gccammelli.pandy.studio.layers.HeightRange(2.0, 5.0, 0.1)), o.layers.ranges) }
        text("2–5 mm").performScrollTo().assertExists()
        shot("layers-range")
        compose.onNodeWithTag("layers-reset").performScrollTo().performClick()
        compose.runOnIdle { assertTrue(o.layers.isUniform) }
        compose.onNodeWithContentDescription("Close").performClick()
        compose.onAllNodesWithText("Uniform").onFirst().assertExists()
    }

    @Test fun theLayersSheetDrawsItsChartTunesAdaptiveLayersAndShowsImportedHeightsAndErrors() {
        studio.addSample("Ball", Shapes.box(20f, 20f, 20f)); studio.addSample("Disc", Shapes.box(20f, 20f, 4f))
        val (ball, disc) = scene.objects.toList()
        studio.setLayers(ball.id, io.github.gccammelli.pandy.studio.layers.LayerHeights(io.github.gccammelli.pandy.studio.layers.Adaptive(0.5, 2)))
        // A range the printer can't print: the disc's own error shows on its sheet, not on the ball's.
        studio.setLayers(disc.id, io.github.gccammelli.pandy.studio.layers.LayerHeights(ranges = listOf(io.github.gccammelli.pandy.studio.layers.HeightRange(1.0, 2.0, 0.5))))
        scene.selected = ball.id
        show()
        text("Adaptive").performClick()
        text("Layer heights · Ball").assertExists()
        val chart = compose.onNodeWithTag("layers-chart").captureToImage()
        assertTrue(chart.width > 0 && chart.height > 0)
        compose.onAllNodesWithTag("layers-error").assertCountEquals(0)
        text("Keep the finest layers").assertExists()
        // Every slider on screen: the sheet's quality and smoothing (and the object's scale behind it).
        val sliders = compose.onAllNodes(SemanticsMatcher.keyIsDefined(SemanticsActions.SetProgress))
        for (i in 0 until sliders.fetchSemanticsNodes().size) sliders[i].performSemanticsAction(SemanticsActions.SetProgress) { it(1f) }
        compose.runOnIdle { val a = ball.layers.adaptive!!; assertTrue(a.quality != 0.5 || a.smoothing != 2, a.toString()) }
        text("Use these on every object of the plate").performScrollTo().performClick()
        compose.runOnIdle { assertEquals(ball.layers, disc.layers) }
        compose.onNodeWithContentDescription("Close").performClick()
        // A profile from a file: the sheet says so and clears it.
        studio.setLayers(disc.id, io.github.gccammelli.pandy.studio.layers.LayerHeights(imported = listOf(0.0, 0.2, 2.0, 0.1, 4.0, 0.1)))
        studio.setLayers(ball.id, io.github.gccammelli.pandy.studio.layers.LayerHeights(ranges = listOf(io.github.gccammelli.pandy.studio.layers.HeightRange(1.0, 2.0, 0.5))))
        compose.runOnIdle { scene.selected = disc.id; scene.touch() }
        text("From file").performClick()
        text("The layer heights saved in the file.").assertExists()
        compose.onAllNodesWithTag("layers-error").assertCountEquals(0) // the ball's bad range is the ball's
        compose.onNodeWithTag("layers-chart").captureToImage()
        text("Clear").performClick()
        compose.runOnIdle { assertTrue(disc.layers.isUniform) }
        compose.onNodeWithContentDescription("Close").performClick()
        compose.runOnIdle { scene.selected = ball.id; scene.touch() }
        text("1 range").performClick()
        compose.onAllNodesWithTag("layers-error").assertCountEquals(1)
        compose.onNodeWithContentDescription("Remove range").performScrollTo().performClick()
        compose.runOnIdle { assertTrue(ball.layers.isUniform) }
    }

    @Test fun theRangeEditorExplainsEveryMistakeAndTheQualityWords() {
        studio.addSample("Cube", Shapes.box(20f, 20f, 20f))
        val o = scene.objects.single()
        studio.setLayers(o.id, io.github.gccammelli.pandy.studio.layers.LayerHeights(ranges = listOf(io.github.gccammelli.pandy.studio.layers.HeightRange(1.0, 2.0, 0.1),
            io.github.gccammelli.pandy.studio.layers.HeightRange(3.0, 4.0, 0.1))))
        show()
        text("2 ranges").performClick()
        compose.onNodeWithTag("layers-add-range").performScrollTo().performClick()
        compose.onNodeWithTag("range-from").performTextReplacement("x"); text("Enter numbers").assertExists()
        compose.onNodeWithTag("range-from").performTextReplacement("5"); compose.onNodeWithTag("range-to").performTextReplacement("4")
        text("\"To\" must be above \"from\"").assertExists()
        compose.onNodeWithTag("range-from").performTextReplacement("25"); compose.onNodeWithTag("range-to").performTextReplacement("30")
        compose.onNodeWithTag("range-height").performTextReplacement("0.1")
        text("The object is 20 mm tall").assertExists()
        compose.onNodeWithTag("range-add").performClick() // refused: nothing added
        compose.runOnIdle { assertEquals(2, o.layers.ranges.size) }
        text("Cancel").performClick()
        compose.onNodeWithTag("layers-add-range").assertExists()
        text("Adaptive").performClick()
        compose.runOnIdle { studio.setLayers(o.id, o.layers.copy(adaptive = io.github.gccammelli.pandy.studio.layers.Adaptive(0.1))) }
        text("Faster").assertExists()
        compose.runOnIdle { studio.setLayers(o.id, o.layers.copy(adaptive = io.github.gccammelli.pandy.studio.layers.Adaptive(0.9))) }
        text("Finer").assertExists()
        compose.runOnIdle { studio.setLayers(o.id, o.layers.copy(adaptive = null)) }
        text("Every layer 0.2 mm, the process's height, apart from the ranges below.").assertExists()
    }
}

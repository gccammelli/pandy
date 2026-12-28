// SPDX-License-Identifier: MIT
// Copyright (c) Giancarlo Cammelli
package io.github.gccammelli.pandy.studio.ui

import io.github.gccammelli.pandy.MainThreadStateRule
import androidx.activity.ComponentActivity
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.test.junit4.v2.createAndroidComposeRule
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performTextInput
import androidx.compose.ui.test.performTextReplacement
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.assertIsOff
import androidx.compose.ui.test.assertIsOn
import androidx.compose.ui.test.onFirst
import androidx.compose.ui.test.onLast
import io.github.gccammelli.pandy.PlatformUi
import io.github.gccammelli.pandy.studio.LocalPlatform
import io.github.gccammelli.pandy.studio.Platform
import io.github.gccammelli.pandy.studio.io.Stl
import io.github.gccammelli.pandy.studio.io.helperProject
import io.github.gccammelli.pandy.studio.model.Shapes
import io.github.gccammelli.pandy.studio.slicer.EngineChoice
import io.github.gccammelli.pandy.studio.slicer.EngineInfo
import io.github.gccammelli.pandy.studio.slicer.Setting
import io.github.gccammelli.pandy.studio.studio.Studio
import io.github.gccammelli.pandy.ui.AppTheme
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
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

/** Studio's settings, sheets and home screen, driven on a Studio loaded from the small test profile set. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], qualifiers = "w411dp-h891dp")
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class StudioScreensTest {
    @get:Rule(order = 0) val mainThreadState = MainThreadStateRule()
    @get:Rule(order = 1) val compose = createAndroidComposeRule<ComponentActivity>()

    private val schema = """{"layer_height":{"type":"coFloat","label":"Layer height","tooltip":"Height of each layer","sidetext":"mm","min":0.05,"max":0.6},
        "sparse_infill_pattern":{"type":"coEnum","label":"Infill pattern","enum":["grid","gyroid"],"enum_labels":["Grid","Gyroid"],"tooltip":"Pattern of the infill"},
        "enable_support":{"type":"coBool","label":"Enable support","tooltip":"Generate supports"},
        "wall_loops":{"type":"coInt","label":"Wall loops","min":1.0,"max":20.0},
        "sparse_infill_density":{"type":"coPercent","label":"Infill density","min":0.0,"max":100.0},
        "timelapse_type":{"type":"coEnum","label":"Timelapse","enum":["0","1"],"enum_labels":["Traditional","Smooth"]},
        "thick_bridges":{"type":"coBool","label":"Thick bridges"},
        "exclude_object":{"type":"coBool","label":"Exclude objects","default":"1"},
        "tip_diameter":{"type":"coFloat","label":"Tip diameter","min":0.1,"max":10.0},
        "default_jerk":{"type":"coFloats","label":"Default jerk","min":0.0,"default":["9","9"]},
        "flow_model":{"type":"coStrings","label":"Flow model"},
        "post_process":{"type":"coStrings","label":"Scripts"},
        "slicing_pipeline_plugin":{"type":"coStrings","label":"Slicing plugin"}}"""
    private val layout = """{"process":[{"page":"Quality","groups":[{"title":"Layers","options":["layer_height","wall_loops"]}]},
        {"page":"Strength","groups":[{"title":"Infill","options":["sparse_infill_pattern","sparse_infill_density"]},{"title":"Walls","options":["enable_support","ghost_option"]}]},
        {"page":"Others","groups":[{"title":"Special mode","options":["timelapse_type","thick_bridges","exclude_object","tip_diameter","default_jerk","flow_model"]},
            {"title":"Scripts","options":["post_process","slicing_pipeline_plugin"]}]},
        {"page":"Dependencies","groups":[{"title":"Hidden","options":["layer_height"]}]}],"filament":[]}"""
    private val files = studioTestProfiles.toMutableMap().apply {
        put("profiles/BBL/process/std.json", """{"type":"process","name":"0.20mm Standard @BBL X1C","instantiation":"true","layer_height":"0.2","wall_loops":"2","sparse_infill_pattern":"grid",
            "enable_support":"0","sparse_infill_density":"15%","compatible_printers":["Bambu Lab X1 Carbon 0.4 nozzle","Bambu Lab A1 mini 0.4 nozzle"]}""")
        put("pandy/schema.json", schema); put("pandy/layout.json", layout)
    }
    private val picked = mutableListOf<Pair<String, ByteArray>>()
    private val host = object : Platform by StudioTestHost(files) {
        override suspend fun pickModels() = picked.toList().also { picked.clear() }
        override suspend fun engineInfo() = EngineInfo("02.08.02.61", "enginehash", "resourcehash")
        override suspend fun engines() = listOf(EngineChoice("bambu", "Bambu Studio", "02.08.02.61"), EngineChoice("orca", "OrcaSlicer", "2.5"))
    }
    private val studio = runBlocking { Studio(host, this).also { it.load().join() } }
    private val nav = StudioNav()

    @Before @After fun clean() { StudioSession.reset(); StudioSession.notice = null }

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
        CompositionLocalProvider(io.github.gccammelli.pandy.LocalPlatform provides ui, LocalPlatform provides host) { AppTheme(content) }
    }
    private fun field() = compose.onAllNodes(androidx.compose.ui.test.hasSetTextAction()).onLast()
    private fun text(t: String) = compose.onNodeWithText(t)
    private fun count(t: String) = compose.onAllNodesWithText(t, substring = true).fetchSemanticsNodes().size

    // ---------- Settings ----------

    @Test fun settingsListEachPageWithTheValuesInUseAndMarkChanges() {
        show { SettingsScreen(studio, nav, 0) }
        text("Print settings").assertExists()
        text("Quality").assertExists(); text("Strength").assertExists(); assertEquals(0, count("Dependencies"))
        text("Layer height").assertExists(); text("Height of each layer").assertExists(); text("0.2 mm").assertExists(); text("Wall loops").assertExists()
        text("Reset all").assertDoesNotExist()
        studio.set("wall_loops", Setting.One("4"))
        compose.waitForIdle()
        text("Quality · 1").assertExists(); text("4").assertExists(); text("Reset all").assertExists()
        text("Strength").performClick()
        text("Infill pattern").assertExists(); text("Grid").assertExists(); text("15%").assertExists(); assertEquals(0, count("ghost_option"))
        text("Reset all").performClick()
        compose.runOnIdle { assertTrue(studio.overrides.isEmpty()) }
        text("Reset all").assertDoesNotExist()
    }

    @Test fun settingsThePresetDoesNotNameAreListedAndCanBeChanged() {
        show { SettingsScreen(studio, nav, 0) }
        text("Search 10 settings").assertExists()
        text("Others").performClick()
        assertEquals(3, count("Default") - count("Default jerk")) // the three whose default the add-on doesn't tell
        text("9").assertExists()
        for (hidden in listOf("Flow model", "Scripts", "Slicing plugin")) assertEquals(0, count(hidden), hidden)
        // A choice: nothing is marked as chosen until the user picks one, and resetting gives it back to the slicer.
        text("Timelapse").performClick(); text("Smooth").performClick(); compose.waitForIdle()
        assertEquals(Setting.One("1"), studio.overrides["timelapse_type"]); text("Others · 1").assertExists()
        text("Timelapse").performClick(); text("Reset to the default").performClick()
        compose.runOnIdle { assertTrue(studio.overrides.isEmpty()) }
        // A switch whose state isn't known asks for one.
        text("Thick bridges").performClick(); text("Off").performClick()
        compose.runOnIdle { assertEquals(mapOf<String, Setting>("thick_bridges" to Setting.One("0")), studio.overrides.toMap()) }
        compose.runOnIdle { studio.reset("thick_bridges") }
        // A number starts empty, without an error, and keeps the slicer's limits.
        text("Tip diameter").performClick()
        text("Min 0.1 · Max 10 · Default: the slicer's own").assertExists(); text("Apply").assertIsNotEnabled()
        field().performTextReplacement("20"); text("At most 10").assertExists()
        field().performTextReplacement("0.6"); text("Apply").performClick()
        compose.runOnIdle { assertEquals(mapOf<String, Setting>("tip_diameter" to Setting.One("0.6")), studio.overrides.toMap()) }
    }

    @Test fun aKnownDefaultIsShownAndChoosingItAgainIsNoChange() {
        assertEquals(null, studio.value("exclude_object")) // only shown: the slice leaves it to the engine
        studio.set("exclude_object", Setting.One("0")); assertEquals(setOf("exclude_object"), studio.overrides.keys.toSet())
        studio.set("exclude_object", Setting.One("1")); assertTrue(studio.overrides.isEmpty())
        show { SettingsScreen(studio, nav, 2) }
        text("Default jerk").performClick(); text("Min 0 · Default: 9").assertExists()
        field().performTextReplacement("7"); text("Apply").performClick()
        compose.runOnIdle { assertEquals(Setting.Many(listOf("7", "7")), studio.overrides["default_jerk"]) }
    }

    /** Settings with a page and declarations of their own: [declared] is the schema, [listed] what the page names. */
    private fun studioWith(declared: String, vararg listed: String) = runBlocking {
        val page = """{"process":[{"page":"Extra","groups":[{"title":"All","options":[${listed.joinToString(",") { "\"$it\"" }}]}]}],"filament":[]}"""
        val own = object : Platform by StudioTestHost(files + mapOf("pandy/schema.json" to declared, "pandy/layout.json" to page)) {}
        Studio(own, this).also { it.load().join() }
    }

    @Test fun switchesChangeInTheListAndInTheirSheet() {
        val s = studioWith("""{"enable_support":{"type":"coBool","label":"Enable support"},"exclude_object":{"type":"coBool","label":"Exclude objects","default":"1"}}""", "enable_support", "exclude_object")
        show { SettingsScreen(s, nav, 0) }
        fun switches() = compose.onAllNodes(androidx.compose.ui.test.isToggleable())
        // The preset's "off" and the engine's "on": each changed in the list, and back again.
        switches()[0].assertIsOff().performClick(); switches()[1].assertIsOn().performClick()
        compose.runOnIdle { assertEquals(mapOf<String, Setting>("enable_support" to Setting.One("1"), "exclude_object" to Setting.One("0")), s.overrides.toMap()) }
        switches()[0].performClick(); switches()[1].performClick()
        compose.runOnIdle { assertTrue(s.overrides.isEmpty()) }
        // In the sheet of the one whose default the add-on tells: a switch, not a question.
        text("Exclude objects").performClick(); assertEquals(0, count("Off"))
        switches().onLast().assertIsOn().performClick()
        compose.runOnIdle { assertEquals(mapOf<String, Setting>("exclude_object" to Setting.One("0")), s.overrides.toMap()) }
        switches().onLast().assertIsOff().performClick()
        compose.runOnIdle { assertTrue(s.overrides.isEmpty()) }
    }

    @Test fun choicesAndTextsShowTheDefaultTheAddOnTells() {
        val s = studioWith("""{"wall_direction":{"type":"coEnum","label":"Wall direction","enum":["ccw","cw"],"enum_labels":["Counter clockwise","Clockwise"],"default":"ccw"},
            "seam_gap":{"type":"coFloatOrPercent","label":"Seam gap","sidetext":"mm or %","default":"10%"},"skirt_speed":{"type":"coFloat","label":"Skirt speed","sidetext":"mm/s","default":"50"},
            "notes":{"type":"coString","label":"Notes"},"version":{"type":"coString","label":"Version","readonly":true}}""", "wall_direction", "seam_gap", "skirt_speed", "notes", "version", "undeclared")
        show { SettingsScreen(s, nav, 0) }
        text("Counter clockwise").assertExists(); text("10%").assertExists(); text("50 mm/s").assertExists()
        // Neither one that can't be written nor one the add-on doesn't declare.
        text("Search 4 settings").assertExists(); assertEquals(0, count("Version") + count("undeclared"))
        text("Wall direction").performClick(); text("Clockwise").performClick()
        compose.runOnIdle { assertEquals(mapOf<String, Setting>("wall_direction" to Setting.One("cw")), s.overrides.toMap()) }
        text("Clockwise").assertExists()
        text("Wall direction").performClick(); text("Counter clockwise").performClick()
        compose.runOnIdle { assertTrue(s.overrides.isEmpty()) }
        // A text without a known default: empty is not a value to apply, anything else is.
        text("Notes").performClick()
        text("Default: the slicer's own").assertExists(); text("Apply").assertIsNotEnabled()
        field().performTextReplacement("for Luna"); text("Apply").assertIsEnabled().performClick()
        compose.runOnIdle { assertEquals(mapOf<String, Setting>("notes" to Setting.One("for Luna")), s.overrides.toMap()) }
        text("for Luna").assertExists()
        // Once the user has set it, it may be emptied.
        text("Notes").performClick(); field().performTextReplacement(""); text("Apply").assertIsEnabled().performClick()
        compose.runOnIdle { assertEquals(mapOf<String, Setting>("notes" to Setting.One("")), s.overrides.toMap()) }
    }

    @Test fun theSettingsSearchFindsByNameKeyOrHelpAcrossPages() {
        show { SettingsScreen(studio, nav, 1) }
        text("Enable support").assertExists(); text("Layer height").assertDoesNotExist()
        field().performTextInput("layer")
        text("Layer height").assertExists(); text("Enable support").assertDoesNotExist(); text("Strength").assertDoesNotExist()
        field().performTextReplacement("pattern of")
        text("Infill pattern").assertExists(); text("Layer height").assertDoesNotExist()
    }

    @Test fun editingASettingValidatesNumbersAndAppliesOnConfirm() {
        show { SettingsScreen(studio, nav, 0) }
        text("Layer height").performClick()
        assertEquals(2, count("Height of each layer")); text("Min 0.05 · Max 0.6 · Preset: 0.2").assertExists()
        field().performTextReplacement("abc")
        text("Enter a number").assertExists(); text("Apply").assertIsNotEnabled()
        field().performTextReplacement("0.9")
        text("At most 0.6").assertExists()
        field().performTextReplacement("0.28")
        text("Apply").assertIsEnabled().performClick()
        compose.runOnIdle { assertEquals(mapOf("layer_height" to Setting.One("0.28")), studio.overrides.toMap()) }
        text("Layer height").assertExists(); text("0.28 mm").assertExists()
        text("Layer height").performClick(); text("Reset to the preset's value").performClick()
        compose.runOnIdle { assertTrue(studio.overrides.isEmpty()) }
    }

    @Test fun enumAndSwitchSettingsChangeInPlaceOrFromTheirSheet() {
        show { SettingsScreen(studio, nav, 1) }
        text("Infill pattern").performClick()
        assertEquals(2, count("Pattern of the infill")); compose.onAllNodesWithText("Gyroid").onLast().performClick()
        compose.runOnIdle { assertEquals(Setting.One("gyroid"), studio.overrides["sparse_infill_pattern"]) }
        text("Gyroid").assertExists(); assertEquals(1, count("Pattern of the infill")) // sheet closed
        compose.onNode(androidx.compose.ui.test.isToggleable()).performClick()
        compose.runOnIdle { assertEquals(Setting.One("1"), studio.overrides["enable_support"]) }
        text("Enable support").performClick()
        assertEquals(2, count("Generate supports"))
        text("Reset to the preset's value").performClick()
        compose.runOnIdle { assertFalse("enable_support" in studio.overrides) }
    }

    @Test fun percentSettingsRejectNothingButNumbersOutOfRange() {
        show { SettingsScreen(studio, nav, 1) }
        text("Infill density").performClick()
        field().performTextReplacement("120%")
        text("At most 100").assertExists()
        field().performTextReplacement("30%")
        text("Apply").performClick()
        compose.runOnIdle { assertEquals(Setting.One("30%"), studio.overrides["sparse_infill_density"]) }
    }

    @Test fun theAboutScreenShowsTheEngineAndItsHashes() {
        show { AboutScreen(studio, nav) }
        text("About the engine").assertExists(); text("Bambu Studio 02.08.02.61").assertExists(); text("enginehash").assertExists(); text("resourcehash").assertExists()
    }

    // ---------- Sheets ----------

    @Test fun thePrinterSheetListsPrintersOnlyAndSwitches() {
        var closed = 0
        show { PrinterSheet(studio) { closed++ } }
        text("Printer").assertExists(); text("A series").assertExists(); text("X series").assertExists(); text("X1 Carbon").assertExists()
        text("0.4 mm").assertDoesNotExist() // nozzles have their own sheet
        text("A1 mini").performClick()
        compose.runOnIdle { assertEquals(1, closed); assertEquals("Bambu Lab A1 mini 0.4 nozzle", studio.printer!!.name) }
    }

    @Test fun thePrinterSheetSaysWhetherTheEngineKnowsTheConnectedPrinter() {
        studio.setConnectedNozzles("Bambu Lab X1 Carbon 0.4 nozzle", listOf("Standard"), "A")
        show { PrinterSheet(studio) {} }
        text("Connected: X1 Carbon").assertExists()
        compose.runOnIdle { studio.setConnectedNozzles("Bambu Lab H3C 0.4 nozzle", listOf("Standard"), "B") }
        text("Connected: H3C").assertDoesNotExist()
        text("Bambu Studio 02.08.02.61 has no profile for the connected H3C, so a plate sliced here can't be printed on it.").assertExists()
    }

    @Test fun theNozzleSheetOffersNoTypeWhereTheProfileHasOnlyStandard() {
        var closed = 0
        show { NozzleSheet(studio) { closed++ } }
        text("Nozzle").assertExists(); text("Size").assertExists(); text("0.4 mm").assertExists()
        text("Type").assertDoesNotExist(); text("Standard").assertDoesNotExist()
        text("Done").performClick()
        compose.runOnIdle { assertEquals(1, closed) }
    }

    @Test fun theProcessSheetListsLayerHeightsAndChoosesOne() {
        var closed = 0
        show { ProcessSheet(studio) { closed++ } }
        text("Quality").assertExists(); text("0.20mm Standard").assertExists(); text("Layer height 0.2 mm").assertExists()
        text("0.20mm Standard").performClick()
        compose.runOnIdle { assertEquals(1, closed) }
    }

    @Test fun theFilamentSheetRecoloursSearchesAndRemoves() {
        studio.setFilament(1, studio.filamentChoices.first { "PETG" in it.name }, "#161616")
        var closed = 0
        show { FilamentSheet(studio, 1) { closed++ } }
        text("Filament 2").assertExists(); text("Bambu PETG HF").assertExists(); text("Bambu PLA Basic").assertExists(); text("Remove this filament").assertExists()
        field().performTextInput("pla")
        text("Bambu PETG HF").assertDoesNotExist(); text("Bambu PLA Basic").assertExists()
        text("Bambu PLA Basic").performClick()
        compose.runOnIdle { assertEquals(1, closed); assertEquals("Bambu PLA Basic @BBL X1C", studio.filaments[1].first.name); assertEquals("#161616", studio.filaments[1].second) }
    }

    @Test fun removingAFilamentFromItsSheetDropsTheSlot() {
        studio.setFilament(1, studio.filamentChoices.first { "PETG" in it.name })
        show { FilamentSheet(studio, 1) {} }
        text("Remove this filament").performClick()
        compose.runOnIdle { assertEquals(1, studio.filaments.size) }
    }

    @Test fun validateAndWithValueFollowTheOptionKind() {
        val num = io.github.gccammelli.pandy.studio.slicer.OptionDef("coFloat", min = 1.0, max = 2.0)
        val int = io.github.gccammelli.pandy.studio.slicer.OptionDef("coInt")
        val pct = io.github.gccammelli.pandy.studio.slicer.OptionDef("coPercent")
        assertEquals(null, validate(null, "x")); assertEquals(null, validate(io.github.gccammelli.pandy.studio.slicer.OptionDef("coString"), "x"))
        assertEquals("This setting takes a number, not a percentage", validate(num, "1%")); assertEquals(null, validate(pct, "5%"))
        assertEquals("Enter a whole number", validate(int, "1.5")); assertEquals("At least 1", validate(num, "0.5")); assertEquals("At most 2", validate(num, "3"))
        assertEquals(null, validate(num, " 1.5 "))
        assertEquals(Setting.Many(listOf("5", "5")), withValue(Setting.Many(listOf("1", "2")), "5")); assertEquals(Setting.Many(listOf("5")), withValue(Setting.Many(emptyList()), "5"))
        assertEquals(Setting.One("5"), withValue(null, "5"))
    }

    // ---------- Home ----------

    @Test fun homeWithNoProjectOffersToOpenOneOrStartFromASample() {
        val n = StudioNav()
        show { Home(studio, n) }
        text("What are you printing?").assertExists(); text("X1 Carbon").assertExists(); text("Nozzle").assertExists(); text("0.4 mm").assertExists(); text("Bambu Studio 02.08.02.61").assertExists()
        text("Open a file").assertExists(); text("Nothing to print yet? Try one of these").assertExists()
        // Nothing is open: nothing to continue, add to or replace.
        for (absent in listOf("Current project", "Continue", "Add a model", "Open another", "Add a sample")) text(absent).assertDoesNotExist()
        text("Gear").performClick()
        compose.runOnIdle { assertEquals(listOf("Gear"), studio.scene.objects.map { it.name }); assertEquals(StudioScreen.Plate, n.current) }
    }

    @Test fun homeOpensPickedModelsAndReportsFilesItCannotOpen() {
        val n = StudioNav()
        picked += "bad.stl" to byteArrayOf(1, 2, 3)
        show { Home(studio, n) }
        text("Open a file").performClick()
        compose.waitForMain { StudioSession.notice != null }
        compose.runOnIdle { assertTrue(StudioSession.notice!!.startsWith("Couldn't open bad.stl")); assertEquals(StudioScreen.Home, n.current) }
        text(StudioSession.notice!!).assertExists()
        picked += "cube.stl" to Stl.writeBinary(Shapes.box(10f, 10f, 10f))
        text("Open a file").performClick()
        compose.waitForMain { n.current == StudioScreen.Plate }
        compose.runOnIdle { assertEquals(listOf("cube"), studio.scene.objects.map { it.name }); assertEquals(null, StudioSession.notice) }
    }

    @Test fun homeWithAProjectOpenContinuesItAddsToItOrOpensAnotherInItsPlace() {
        val n = StudioNav(); studio.addSample("old", Shapes.box(10f, 10f, 10f))
        show { Home(studio, n) }
        text("Current project").assertExists(); text("1 model on 1 plate").assertExists(); text("Add a sample").assertExists()
        text("What are you printing?").assertExists()
        for (absent in listOf("Open a file", "Nothing to print yet? Try one of these")) text(absent).assertDoesNotExist()
        text("Continue").performClick()
        compose.runOnIdle { assertEquals(StudioScreen.Plate, n.current); n.back() }

        // Adding: the picked model and a sample join the project, with no question asked.
        picked += "cube.stl" to Stl.writeBinary(Shapes.box(10f, 10f, 10f))
        text("Add a model").performClick()
        compose.waitForMain { n.current == StudioScreen.Plate }
        compose.runOnIdle { assertEquals(listOf("old", "cube"), studio.scene.objects.map { it.name }); n.back() }
        text("Gear").performClick()
        compose.runOnIdle { assertEquals(listOf("old", "cube", "Gear"), studio.scene.objects.map { it.name }); assertEquals(StudioScreen.Plate, n.current); n.back() }
        text("3 models on 1 plate").assertExists()
        compose.runOnIdle { assertEquals(null, StudioSession.asking) }

        // Opening another: said first, and this project stays until a file has opened.
        text("Open another").performClick()
        text("Open another project?").assertExists()
        text("It takes the place of this one: 3 models on 1 plate will be removed. Projects can't be saved yet.").assertExists()
        compose.onAllNodesWithText("Open another")[1].performClick() // the picker is closed without a file
        compose.waitForIdle()
        compose.runOnIdle { assertEquals(3, studio.scene.allObjects.size); assertEquals(StudioScreen.Home, n.current) }
        text("Open another project?").assertDoesNotExist()
        picked += "bad.stl" to byteArrayOf(1, 2, 3)
        text("Open another").performClick(); compose.onAllNodesWithText("Open another")[1].performClick()
        compose.waitForMain { StudioSession.notice != null }
        compose.runOnIdle { assertEquals(3, studio.scene.allObjects.size); assertEquals(StudioScreen.Home, n.current) } // unreadable: nothing lost
        picked += "new.stl" to Stl.writeBinary(Shapes.box(10f, 10f, 10f))
        text("Open another").performClick(); compose.onAllNodesWithText("Open another")[1].performClick()
        compose.waitForMain { n.current == StudioScreen.Plate }
        compose.runOnIdle { assertEquals(listOf("new"), studio.scene.allObjects.map { it.name }); assertEquals(1, studio.scene.plates.size); assertEquals(null, StudioSession.notice) }
    }

    @Test fun homeListsFilesOpenedLatelyAndOpensThemAgain() {
        val kept = mutableMapOf<String, ByteArray>()
        val keeping = object : io.github.gccammelli.pandy.studio.Platform by host {
            override fun saveFile(id: String, bytes: ByteArray): Boolean { kept[id] = bytes; return true }
            override fun readFile(id: String) = kept[id]
            override fun deleteFile(id: String) { kept.remove(id) }
        }
        var clock = 10L * 86_400_000
        val recents = Recents(keeping) { clock }
        StudioSession.recents = recents
        val n = StudioNav()
        show { Home(studio, n); OpenChoiceSheet(studio) }
        text("Recently opened").assertDoesNotExist() // nothing opened yet
        picked += "stand.stl" to Stl.writeBinary(Shapes.box(10f, 10f, 10f))
        text("Open a file").performClick()
        compose.waitForMain { n.current == StudioScreen.Plate }
        // Not blocking the main thread: the copy of the first file may need it to finish, and goes first.
        val copied = compose.runOnIdle { n.back(); clock += 86_400_000; mainScope().launch { recents.remember("clip.stl", Stl.writeBinary(Shapes.box(5f, 5f, 5f))) } }
        compose.waitForMain { copied.isCompleted }
        text("Recently opened").assertExists(); text("stand.stl").assertExists(); text("clip.stl").assertExists()
        // A project is open: a recent file takes its place only after the user agrees.
        text("clip.stl").performClick()
        text("Open another project?").assertExists()
        compose.runOnIdle { assertEquals(listOf("stand"), studio.scene.allObjects.map { it.name }) }
        compose.onAllNodesWithText("Open another")[1].performClick()
        compose.waitForMain { n.current == StudioScreen.Plate }
        compose.runOnIdle { assertEquals(listOf("clip"), studio.scene.allObjects.map { it.name }); assertEquals(StudioScreen.Plate, n.current); n.back() }
        // A copy that is gone is said so and leaves the list.
        compose.runOnIdle { studio.scene.replacePlates(listOf(io.github.gccammelli.pandy.studio.studio.ScenePlate())); recents.files.filter { it.name == "stand.stl" }.forEach { kept.remove(it.id) } }
        text("stand.stl").performClick()
        compose.waitForMain { StudioSession.notice != null }
        text("stand.stl is no longer kept on this phone. Open it from its file again.").assertExists()
        compose.runOnIdle { assertEquals(listOf("clip.stl"), recents.files.map { it.name }); assertEquals(StudioScreen.Home, n.current) }
        // With nothing open a recent file opens straight away.
        text("clip.stl").performClick()
        compose.waitForMain { n.current == StudioScreen.Plate }
        compose.runOnIdle { assertEquals(listOf("clip"), studio.scene.allObjects.map { it.name }); assertEquals(StudioScreen.Plate, n.current) }
        text("Open another project?").assertDoesNotExist()
    }

    @Test fun homeShowsTheConnectedPrintersState() {
        fun printer(vararg states: Pair<String, String>): io.github.gccammelli.pandy.Printer {
            val keys = listOf("binary_sensor.online", "sensor.print_status", "sensor.print_progress")
            return io.github.gccammelli.pandy.Printer(io.github.gccammelli.pandy.PrinterInfo("p", "SN", "Printer", "X1C", null, keys.associateWith { it }, emptyList(), emptyList()),
                states.associate { (k, v) -> k to io.github.gccammelli.pandy.Entity(k, v, kotlinx.serialization.json.JsonObject(emptyMap())) })
        }
        assertEquals("Printer", printerRowLabel(null))
        assertEquals("Printer · Offline", printerRowLabel(printer("binary_sensor.online" to "off")))
        assertEquals("Printer · Idle", printerRowLabel(printer("binary_sensor.online" to "on", "sensor.print_status" to "idle")))
        assertEquals("Printer · Printing 42%", printerRowLabel(printer("binary_sensor.online" to "on", "sensor.print_status" to "running", "sensor.print_progress" to "42")))
        assertEquals("Printer · Paused 42%", printerRowLabel(printer("binary_sensor.online" to "on", "sensor.print_status" to "pause", "sensor.print_progress" to "42")))
        val n = StudioNav()
        val shown = androidx.compose.runtime.mutableStateOf<io.github.gccammelli.pandy.Printer?>(printer("binary_sensor.online" to "on", "sensor.print_status" to "running", "sensor.print_progress" to "42"))
        show { Home(studio, n, shown.value) }
        text("Printer · Printing 42%").assertExists()
        compose.runOnIdle { shown.value = printer("binary_sensor.online" to "off") }
        text("Printer · Offline").assertExists()
        compose.runOnIdle { shown.value = printer("binary_sensor.online" to "on") }
        text("Printer · Idle").assertExists()
        compose.runOnIdle { shown.value = null }
        text("Printer").assertExists()
    }

    @Test fun homeOffersBenchyAndPandyAndPutsThemOnThePlate() {
        val n = StudioNav()
        show { Home(studio, n) }
        text("Pandy").performClick()
        compose.runOnIdle { assertEquals(listOf("Pandy"), studio.scene.objects.map { it.name }); assertEquals(StudioScreen.Plate, n.current); n.back() }
        text("Benchy").performClick() // read from the app's files, so a moment later
        compose.waitUntil(5000) { studio.scene.objects.size == 2 }
        compose.runOnIdle { assertEquals(listOf("Pandy", "Benchy"), studio.scene.objects.map { it.name }); assertEquals(StudioScreen.Plate, n.current) }
    }

    @Test fun aSampleThatIsSlowOrFailsToLoadIsAddedOnceOrSaidSo() {
        val n = StudioNav()
        val gate = kotlinx.coroutines.CompletableDeferred<Unit>()
        var loads = 0
        val shown = androidx.compose.runtime.mutableStateOf(true)
        val samples = listOf<Pair<String, suspend () -> io.github.gccammelli.pandy.studio.model.Mesh>>(
            "Slow" to { loads++; gate.await(); Shapes.box(10f, 10f, 10f) },
            "Broken" to { error("no such file") },
            "Never" to { kotlinx.coroutines.awaitCancellation() },
        )
        show { if (shown.value) Home(studio, n, samples = samples) }
        text("Broken").performClick()
        text("Couldn't open Broken: no such file").assertExists()
        compose.runOnIdle { assertTrue(studio.scene.allObjects.isEmpty()); assertEquals(StudioScreen.Home, n.current) }
        // Tapped twice, and another tile tapped, while it is being read: it lands on the plate once.
        text("Slow").performClick(); text("Slow").performClick(); text("Broken").performClick()
        compose.runOnIdle { assertEquals(1, loads); assertTrue(studio.scene.allObjects.isEmpty()); gate.complete(Unit) }
        compose.waitUntil(5000) { studio.scene.allObjects.size == 1 }
        compose.runOnIdle { assertEquals(listOf("Slow"), studio.scene.allObjects.map { it.name }); assertEquals(StudioScreen.Plate, n.current); n.back() }
        // Leaving the screen while one is being read adds nothing and says nothing.
        compose.runOnIdle { StudioSession.notice = null }
        text("Never").performClick()
        compose.runOnIdle { shown.value = false }
        compose.runOnIdle { assertEquals(1, studio.scene.allObjects.size); assertEquals(null, StudioSession.notice) }
    }

    @Test fun aFileFromAnotherAppAsksWhetherItReplacesTheProjectOrIsAddedToIt() {
        val n = StudioNav(); studio.addSample("old", Shapes.box(10f, 10f, 10f)); studio.addPlate(); studio.addSample("other", Shapes.box(10f, 10f, 10f))
        show { Home(studio, n); OpenChoiceSheet(studio) }
        val file = listOf(Triple("cube.stl", Stl.writeBinary(Shapes.box(10f, 10f, 10f)), 1))
        compose.runOnIdle { StudioSession.offer(studio, n, file) }
        text("A project is already open").assertExists()
        text("It has 2 models on 2 plates. Replacing removes them: projects can't be saved yet.").assertExists()
        compose.runOnIdle { assertEquals(listOf("old", "other"), studio.scene.allObjects.map { it.name }); assertEquals(StudioScreen.Home, n.current) }
        text("Add to the project").performClick()
        compose.waitForMain { n.current == StudioScreen.Plate }
        compose.runOnIdle { assertEquals(listOf("old", "other", "cube"), studio.scene.allObjects.map { it.name }); assertEquals(StudioScreen.Plate, n.current); assertEquals(null, StudioSession.asking); n.back() }
        compose.runOnIdle { StudioSession.offer(studio, n, file) }
        text("Replace the project").performClick()
        compose.waitForMain { n.current == StudioScreen.Plate }
        compose.runOnIdle { assertEquals(listOf("cube"), studio.scene.allObjects.map { it.name }); assertEquals(StudioScreen.Plate, n.current) }
        text("A project is already open").assertDoesNotExist()
        // One model reads as one, and closing the sheet changes nothing.
        compose.runOnIdle { n.back(); StudioSession.offer(studio, n, file) }
        text("It has 1 model on 1 plate. Replacing removes it: projects can't be saved yet.").assertExists()
        compose.onNode(androidx.compose.ui.test.hasContentDescription("Close sheet")).performClick()
        compose.runOnIdle { assertEquals(listOf("cube"), studio.scene.allObjects.map { it.name }); assertEquals(null, StudioSession.asking); assertEquals(StudioScreen.Home, n.current) }
    }

    /** Saves the sheet on the screen when PANDY_SHOTS names a folder (pictures for a pull request). */
    private fun shot(name: String) {
        val dir = System.getenv("PANDY_SHOTS") ?: return
        compose.mainClock.advanceTimeBy(1000); compose.waitForIdle() // until it has slid in
        // A sheet has a window of its own, which captureToImage doesn't see here.
        val image = compose.runOnIdle {
            val view = org.robolectric.shadows.ShadowDialog.getLatestDialog().window!!.decorView
            android.graphics.Bitmap.createBitmap(view.width, view.height, android.graphics.Bitmap.Config.ARGB_8888).also { view.draw(android.graphics.Canvas(it)) }
        }
        java.io.File(dir, "$name.png").outputStream().use { image.compress(android.graphics.Bitmap.CompressFormat.PNG, 100, it) }
    }

    @Test fun aProjectWithHelperPartsSaysWhatStudioCantUse() {
        val n = StudioNav()
        show { Home(studio, n); HelperPartsSheet() }
        fun offer(name: String, vararg types: String) = compose.runOnIdle { StudioSession.offer(studio, n, listOf(Triple(name, helperProject(*types), 1))) }
        fun waitForSheet() = compose.waitForMain { StudioSession.askingHelpers.isNotEmpty() }
        val print = "Print the whole project"; val open = "Open without them"

        offer("bracket.3mf", "modifier_part", "support_blocker"); waitForSheet()
        text("Studio can't use all of this project").assertExists()
        text("bracket.3mf has modifiers and support blockers. Studio can't use them yet. Print slices the project as it was made, with them.").assertExists()
        text(print).assertExists(); shot("modifiers")
        text(open).performClick()
        compose.waitForMain { n.current == StudioScreen.Plate }
        compose.runOnIdle { assertEquals(listOf("bracket"), studio.scene.allObjects.map { it.name }); studio.scene.replacePlates(listOf(io.github.gccammelli.pandy.studio.studio.ScenePlate("")), 0); n.back() }
        text("Studio can't use all of this project").assertDoesNotExist()

        // Negative parts: only Print, and closing the sheet leaves all as it was.
        offer("holder.3mf", "negative_part"); waitForSheet()
        text("holder.3mf has negative parts. Studio can't use them yet. Print slices the project as it was made, with them.").assertExists()
        text("It can't be opened in Studio without them: negative parts cut into the model, and their holes would be filled.").assertExists()
        text(open).assertDoesNotExist(); text(print).assertExists(); shot("negative")
        // It waits while another file opens, whose Cancel it would cover.
        val gate = kotlinx.coroutines.CompletableDeferred<Unit>()
        compose.runOnIdle { kotlinx.coroutines.CoroutineScope(kotlinx.coroutines.Dispatchers.Unconfined).launch { StudioSession.opening("cube.stl") { gate.await() } } }
        text(print).assertDoesNotExist()
        compose.runOnIdle { gate.complete(Unit) }
        text(print).assertExists()
        compose.onNode(androidx.compose.ui.test.hasContentDescription("Close sheet")).performClick()
        compose.runOnIdle { assertTrue(StudioSession.askingHelpers.isEmpty()); assertTrue(studio.scene.allObjects.isEmpty()) }

        // Parts Bambu Studio would print as solid: Print isn't offered.
        offer("vase.3mf", "precise_seam_center"); waitForSheet()
        text(open).assertExists(); text(print).assertDoesNotExist(); shot("seam")
        compose.runOnIdle { StudioSession.answerHelpers(StudioSession.HelperAnswer.Cancel) }
        offer("vase.3mf", "something_new"); waitForSheet()
        text(open).assertDoesNotExist(); text(print).assertDoesNotExist()
        text("It can't be opened in Studio without them: the shape could change.").assertExists()
        compose.runOnIdle { StudioSession.answerHelpers(StudioSession.HelperAnswer.Cancel) }

        offer("holder.3mf", "negative_part"); waitForSheet()
        text(print).performClick()
        compose.runOnIdle { assertEquals("holder.3mf", io.github.gccammelli.pandy.ui.debugDownload.value?.name); io.github.gccammelli.pandy.ui.debugDownload.value = null }
    }

    @Test fun homeLetsYouChangePrinterWithAProjectOpen() {
        val n = StudioNav(); studio.addSample("cube", Shapes.box(10f, 10f, 10f))
        show { Home(studio, n) }
        text("Printer").performClick()
        text("A1 mini").assertExists()
    }

    @Test fun homeOpensTheNozzleSheetWithTheTypeOfASingleNozzle() {
        val hf = files + ("profiles/BBL/machine/x1c.json" to files.getValue("profiles/BBL/machine/x1c.json").replace("\"nozzle_diameter\"",
            "\"extruder_type\":[\"Direct Drive\"],\"extruder_variant_list\":[\"Direct Drive Standard,Direct Drive High Flow\"],\"nozzle_diameter\""))
        val s = runBlocking { Studio(StudioTestHost(hf), this).also { it.load().join() } }
        show { Home(s, StudioNav()) }
        text("Nozzle").performClick()
        text("Size").assertExists(); text("Type").assertExists()
        text("High Flow").performClick()
        compose.runOnIdle { assertEquals(listOf("High Flow"), s.nozzleVolumeTypes()) }
        text("Done").performClick()
        text("Type").assertDoesNotExist(); text("0.4 mm · HF").assertExists()
    }

    @Test fun theEngineSheetOffersEnginesAboutAndTheLoadErrorRetry() {
        val n = StudioNav()
        show { Home(studio, n) }
        text("Slicing engine").performClick()
        text("OrcaSlicer 2.5").assertExists(); text("Reload profiles").assertExists()
        assertEquals(1, count("Changing engines keeps your models"))
        text("About this engine").performClick()
        compose.runOnIdle { assertEquals(StudioScreen.About, n.current) }
    }

    @Test fun anEngineThatFailedToLoadShowsWhyAndCanRetry() {
        val broken = runBlocking { Studio(StudioTestHost(emptyMap()), this).also { it.load().join() } }
        show { Home(broken, StudioNav()) }
        assertEquals(3, count("Unavailable")) // the printer, nozzle and engine rows
        assertEquals(1, count("Couldn't load slicer profiles")); text("Try again").assertExists()
    }
}

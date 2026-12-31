// SPDX-License-Identifier: MIT
// Copyright (c) Giancarlo Cammelli
package io.github.gccammelli.pandy.studio.ui

import androidx.activity.ComponentActivity
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.test.assert
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.getUnclippedBoundsInRoot
import androidx.compose.ui.test.hasSetTextAction
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.v2.createAndroidComposeRule
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onLast
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performTextReplacement
import io.github.gccammelli.pandy.MainThreadStateRule
import io.github.gccammelli.pandy.studio.LocalPlatform
import io.github.gccammelli.pandy.studio.slicer.EngineDesktop
import io.github.gccammelli.pandy.studio.studio.Studio
import io.github.gccammelli.pandy.studio.model.Shapes
import io.github.gccammelli.pandy.studio.slicer.Setting
import io.github.gccammelli.pandy.studio.studio.SliceState
import io.github.gccammelli.pandy.ui.AppTheme
import org.junit.After
import org.junit.Assume.assumeTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import java.io.File
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** A filament's settings from the plate: changing one, saving them as a preset, and picking, changing and deleting that. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], qualifiers = "w411dp-h891dp")
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class FilamentSettingsScreenTest {
    @get:Rule(order = 0) val mainThreadState = MainThreadStateRule()
    @get:Rule(order = 1) val compose = createAndroidComposeRule<ComponentActivity>()

    private val variants = """"filament_extruder_variant":["Direct Drive Standard","Direct Drive High Flow"]"""
    private val files = studioTestProfiles.toMutableMap().apply {
        put("profiles/BBL/machine/x1c.json", getValue("profiles/BBL/machine/x1c.json").replace("\"nozzle_diameter\"",
            """"extruder_type":["Direct Drive"],"extruder_variant_list":["Direct Drive Standard,Direct Drive High Flow"],"nozzle_diameter""""))
        put("profiles/BBL/filament/pla.json", """{"type":"filament","name":"Bambu PLA Basic @BBL X1C","instantiation":"true","filament_type":["PLA"],$variants,
            "nozzle_temperature":["220","225"],"nozzle_temperature_range_low":["190"],"nozzle_temperature_range_high":["240"],"textured_plate_temp":["55"],"fan_min_speed":["60"],
            "compatible_printers":["Bambu Lab X1 Carbon 0.4 nozzle"]}""")
        put("profiles/BBL/filament/petg.json", getValue("profiles/BBL/filament/petg.json").replace("Bambu Lab X1 Carbon 0.4 nozzle\",\"", ""))
        put("pandy/schema.json", """{"nozzle_temperature":{"type":"coInts","label":"Other layers","tooltip":"Nozzle temperature after the first layer","sidetext":"°C","min":0,"max":1500},
            "textured_plate_temp":{"type":"coInts","label":"Other layers","sidetext":"°C","min":0,"max":300},"fan_min_speed":{"type":"coInts","label":"Fan speed","sidetext":"%","min":0,"max":100},
            "enable_pressure_advance":{"type":"coBools","label":"Enable pressure advance"},"filament_flow_ratio":{"type":"coFloats","label":"Flow ratio","max":2}}""")
        put("pandy/layout.json", """{"process":[],"filament":[{"page":"Filament","groups":[{"title":"Basic information","options":["enable_pressure_advance","filament_flow_ratio"]},
            {"title":"Print temperature","options":["nozzle_temperature","textured_plate_temp"]}]},{"page":"Cooling","groups":[{"title":"Part cooling fan","options":["fan_min_speed"]}]}]}""")
    }
    private val host = StudioTestHost(files)
    private val studio = loadedStudio(host, "Bambu Lab X1 Carbon 0.4 nozzle")
    private val nav = StudioNav().apply { go(StudioScreen.Plate) }

    private val ui = object : io.github.gccammelli.pandy.PlatformUi {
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

    @Before @After fun clean() { StudioSession.reset(); StudioSession.notice = null }

    /** The plate and the page it leads to, as Studio's tab shows them. */
    private fun show(studio: Studio = this.studio) = compose.setContent {
        CompositionLocalProvider(io.github.gccammelli.pandy.LocalPlatform provides ui, LocalPlatform provides host) {
            AppTheme {
                when (val s = nav.stack.last()) {
                    is StudioScreen.Filament -> FilamentSettingsScreen(studio, nav, s.slot)
                    else -> PlateScreen(studio, nav, null)
                }
            }
        }
    }
    private fun text(t: String) = compose.onNodeWithText(t)
    private fun field() = compose.onAllNodes(hasSetTextAction()).onLast()
    private fun set(label: String, value: String) { compose.onAllNodesWithText(label).onLast().performClick(); field().performTextReplacement(value); text("Apply").performClick() }

    @Test fun aFilamentsSettingsAreChangedSavedAndPickedAgain() {
        show()
        text("PLA").performClick()
        text("Your presets").assertDoesNotExist()
        text("Filament settings").performClick()
        text("The slicer's preset").assertExists(); text("Save as preset").assertDoesNotExist(); text("Reset all").assertDoesNotExist()
        text("Search 5 settings").assertExists(); text("220 °C").assertExists()

        text("Nozzle, other layers").performClick()
        text("For the Standard nozzle. Other nozzles keep their own value.").assertExists(); text("Min 0 · Max 350 · Preset: 220").assertExists()
        field().performTextReplacement("400"); text("Apply").assertIsNotEnabled()
        field().performTextReplacement("245"); text("Bambu PLA Basic is made for 190 to 240 °C. Hotter, it can burn and clog the nozzle.").assertExists()
        text("Apply").assertIsEnabled(); field().performTextReplacement("230"); text("Apply").performClick()
        text("230 °C").assertExists(); text("Changed for this project").assertExists(); text("Reset all").assertExists()

        text("Save as preset").performClick()
        text("Save").assertIsNotEnabled(); text("Give the preset a name.").assertDoesNotExist()
        field().performTextReplacement("Warm PLA"); text("Save").performClick()
        text("Warm PLA").assertExists(); text("Your preset, based on Bambu PLA Basic").assertExists()

        set("Nozzle, other layers", "235")
        text("Your preset, based on Bambu PLA Basic · changes not saved").assertExists()
        text("Save as new").performClick(); field().performTextReplacement("warm pla"); text("You already have a preset with this name.").assertExists()
        compose.onNodeWithContentDescription("Close").performClick()
        text("Save").performClick()
        text("Your preset, based on Bambu PLA Basic").assertExists()
        compose.runOnIdle { assertEquals("235", studio.filamentPresets().single().changes.getValue("nozzle_temperature").values.single()); nav.back() }

        text("Warm PLA").performClick() // the plate names the preset
        text("Your presets").assertExists(); text("Based on Bambu PLA Basic").assertExists()
        text("Bambu PLA Basic").performClick()
        compose.runOnIdle { assertNull(studio.filamentPreset(0)); assertEquals(emptySet(), studio.changedFilamentSettings(0)) }
        text("PLA").performClick(); text("Warm PLA").performClick()
        compose.runOnIdle { assertEquals("Warm PLA", studio.filamentPreset(0)?.name); assertEquals(setOf("nozzle_temperature"), studio.changedFilamentSettings(0)) }
    }

    @Test fun aSwitchThatDiffersBetweenNozzlesShowsBothAndSelectsNeither() {
        val name = "Bambu Lab X1 Carbon 0.4 nozzle"
        val two = files.toMutableMap().apply {
            put("profiles/BBL/machine/x1c.json", getValue("profiles/BBL/machine/x1c.json")
                .replace(""""extruder_type":["Direct Drive"]""", """"extruder_type":["Direct Drive","Direct Drive"]""")
                .replace(""""extruder_variant_list":["Direct Drive Standard,Direct Drive High Flow"]""", """"extruder_variant_list":["Direct Drive Standard,Direct Drive High Flow","Direct Drive Standard,Direct Drive High Flow"]""")
                .replace(""""nozzle_diameter":["0.4"]""", """"nozzle_diameter":["0.4","0.4"]"""))
            put("profiles/BBL/filament/pla.json", getValue("profiles/BBL/filament/pla.json").replace("\"fan_min_speed\"", "\"enable_pressure_advance\":[\"0\",\"1\"],\"fan_min_speed\""))
        }
        val s = loadedStudio(StudioTestHost(two), name)
        s.chooseNozzleFlow(1, "High Flow")
        assertEquals(listOf("0", "1"), s.filamentShown(0, "enable_pressure_advance"))
        nav.go(StudioScreen.Filament(0)); show(s)
        text("Off / On").assertExists()
        text("Enable pressure advance").performClick()
        // Two choices, not one switch for both nozzles; nothing is written until one is picked.
        text("Off").assertExists(); compose.runOnIdle { assertEquals(emptySet(), s.changedFilamentSettings(0)) }
        text("On").performClick()
        compose.runOnIdle { assertEquals(listOf("1"), s.filamentShown(0, "enable_pressure_advance")) }
    }

    @Test fun aNoticeSitsUnderTheOtherBanners() {
        // Three cubes on the same spot, printed one after another: the plate says why it can't, and notices go below.
        repeat(3) { studio.addSample("cube", Shapes.box(10f, 10f, 10f)) }
        studio.set("print_sequence", Setting.One("by object"))
        studio.notice = "First notice"; StudioSession.notice = "Second notice"
        show()
        val why = compose.onNodeWithText("Printing one object after another", substring = true).assert(hasText("more)", substring = true)).getUnclippedBoundsInRoot()
        val first = text("First notice").getUnclippedBoundsInRoot(); val second = text("Second notice").getUnclippedBoundsInRoot()
        assertTrue(first.top >= why.bottom && second.top >= first.bottom, "$why $first $second")
    }

    @Test fun thePlateShortensALongPresetNameAndItsBannersSayAndCloseWhatTheyAreAbout() {
        studio.setFilamentSetting(0, "fan_min_speed", "80"); studio.saveFilamentPreset(0, "A rather long preset name")
        studio.addSample("cube", Shapes.box(10f, 10f, 10f)); studio.addSample("cube", Shapes.box(10f, 10f, 10f))
        studio.set("print_sequence", Setting.One("by object"))
        show()
        text("A rather long pre…").assertExists()
        // Two cubes on one spot are one problem; two cubes off the bed are counted.
        compose.onNodeWithText("Printing one object after another", substring = true).assertExists()
        compose.onNodeWithText("more)", substring = true).assertDoesNotExist()
        compose.runOnIdle { studio.scene.objects.forEach { it.x = 900f }; studio.scene.touch() }
        text("2 objects are outside the printable area").assertExists()
        compose.runOnIdle { studio.state = SliceState.Failed("It did not work") }
        text("It did not work").assertExists()
        compose.onNodeWithContentDescription("Dismiss").performClick()
        text("It did not work").assertDoesNotExist()
    }

    @Test fun settingsAreFoundByWhatTheyDoAndAPageForNoFilamentGoesBack() {
        nav.go(StudioScreen.Filament(0))
        show()
        field().performTextReplacement("after the first layer")
        text("Results").assertExists(); text("220 °C").assertExists()
        field().performTextReplacement("fan_min")
        text("60 %").assertExists()
        compose.runOnIdle { nav.go(StudioScreen.Filament(7)) }
        compose.waitForIdle()
        compose.runOnIdle { assertEquals(StudioScreen.Filament(0), nav.stack.last()) }
    }

    @Test fun aPresetIsDeletedOnlyAfterAskingAndItsSettingsStay() {
        studio.setFilamentSetting(0, "fan_min_speed", "80"); studio.saveFilamentPreset(0, "Mine"); nav.go(StudioScreen.Filament(0))
        show()
        text("Delete preset").performClick(); text("Delete Mine?").assertExists(); compose.onNodeWithContentDescription("Close").performClick()
        compose.runOnIdle { assertEquals(1, studio.filamentPresets().size) }
        text("Delete preset").performClick(); text("Delete").performClick()
        text("Changed for this project").assertExists()
        compose.runOnIdle { assertEquals(emptyList(), studio.filamentPresets()); assertEquals(listOf("80"), studio.filamentShown(0, "fan_min_speed")) }
        text("Reset all").performClick(); text("The slicer's preset").assertExists()
    }

    @Test fun settingsThePresetDoesNotNameAreLeftToTheSlicer() {
        nav.go(StudioScreen.Filament(0)); show()
        compose.onAllNodesWithText("Filament").onLast().performClick()
        text("Enable pressure advance").performClick(); text("On").performClick()
        compose.runOnIdle { assertEquals(listOf("1"), studio.filamentShown(0, "enable_pressure_advance")) }
        text("Flow ratio").performClick(); text("Max 2 · Default: the slicer's own").assertExists(); text("Apply").assertIsNotEnabled()
        field().performTextReplacement("0.95"); text("Apply").performClick(); text("0.95").assertExists()
        text("Flow ratio").performClick(); compose.onAllNodesWithText("Reset", substring = true).onLast().performClick()
        compose.runOnIdle { assertEquals(setOf("enable_pressure_advance"), studio.changedFilamentSettings(0)) }
    }

    @Test fun thePlateMarksChangesAndSaysWhenAnotherPrinterDropsThem() {
        studio.setFilamentSetting(0, "fan_min_speed", "80"); show()
        compose.onNodeWithContentDescription("Changed settings").assertExists()
        text("PLA").performClick(); text("Bambu PLA Basic · 1 changed").assertExists(); compose.onNodeWithContentDescription("Close").performClick()
        compose.runOnIdle { studio.saveFilamentPreset(0, "A name far too long for a chip"); studio.choosePrinter(studio.printers.flatMap { it.nozzles }.first { "mini" in it.name }) }
        compose.onNodeWithContentDescription("Changed settings").assertDoesNotExist()
        compose.onNodeWithText("A name far too long for a chip", substring = true).assertExists()
        text("PETG").performClick(); text("1 more of your presets is for another printer or nozzle size.").assertExists(); compose.onNodeWithContentDescription("Close").performClick()
        compose.runOnIdle { studio.notice = null; studio.choosePrinter(studio.printers.flatMap { it.nozzles }.first { "X1" in it.name }) }
        compose.runOnIdle { studio.chooseFilamentPreset(0, studio.filamentPresets().single()) }
        text("A name far too lo…").assertExists()
    }

    @Test fun savedPresetsAreSearchedAndPickedForANewFilament() {
        studio.setFilamentSetting(0, "fan_min_speed", "80"); studio.saveFilamentPreset(0, "Quiet"); studio.setFilament(0, studio.filamentChoices.first { "PLA" in it.name })
        show()
        text("Filament").performScrollTo().performClick()
        field().performTextReplacement("qui"); text("Quiet").assertExists(); text("Bambu PETG HF").assertDoesNotExist()
        field().performTextReplacement("pla basic"); text("Quiet").assertExists()
        field().performTextReplacement("nothing like it"); text("Quiet").assertDoesNotExist(); text("Your presets").assertDoesNotExist()
        field().performTextReplacement(""); text("Quiet").performClick()
        compose.runOnIdle { assertEquals(2, studio.filaments.size); assertNull(studio.filamentPreset(0)); assertEquals("Quiet", studio.filamentPreset(1)?.name) }
        text("Quiet").performClick(); compose.onNodeWithContentDescription("Selected").assertExists()
    }

    @Test fun presetsForOtherPrintersAreCounted() {
        for (name in listOf("One", "Two")) studio.saveFilamentPreset(0, name)
        studio.choosePrinter(studio.printers.flatMap { it.nozzles }.first { "mini" in it.name }); show()
        text("PETG").performClick(); text("2 more of your presets are for another printer or nozzle size.").assertExists()
        field().performTextReplacement("x"); text("2 more of your presets are for another printer or nozzle size.").assertDoesNotExist()
    }

    @Test fun theNoticeAboutDroppedSettingsIsClosed() {
        studio.setFilamentSetting(0, "fan_min_speed", "80"); studio.choosePrinter(studio.printers.flatMap { it.nozzles }.first { "mini" in it.name }); show()
        compose.onNodeWithText("were for the other printer or nozzle", substring = true).assertExists()
        compose.onNodeWithContentDescription("Dismiss").performClick()
        compose.runOnIdle { assertNull(studio.notice) }
        compose.onNodeWithText("were for the other printer or nozzle", substring = true).assertDoesNotExist()
    }

    @Test fun settingsAreFoundByNameAndExplanation() {
        nav.go(StudioScreen.Filament(0)); show()
        field().performTextReplacement("AFTER the first"); text("Nozzle, other layers").assertExists(); text("Min fan speed").assertDoesNotExist()
        field().performTextReplacement(" fan "); text("Min fan speed").assertExists(); text("Nozzle, other layers").assertDoesNotExist()
        field().performTextReplacement("no such thing"); text("Min fan speed").assertDoesNotExist(); text("Results").assertDoesNotExist()
    }

    @Test fun aStoreThatCantBeReadIsSaidBeforeANameIsGiven() {
        host.settings["filament_presets"] = "{damaged"
        val damaged = loadedStudio(host, "Bambu Lab X1 Carbon 0.4 nozzle"); damaged.setFilamentSetting(0, "fan_min_speed", "80"); nav.go(StudioScreen.Filament(0)); show(damaged)
        text("Save as preset").performClick(); compose.onNodeWithText("can't be read", substring = true).assertExists(); text("Save").assertIsNotEnabled()
    }

    /** One filament for two nozzles of different types: the page shows both values, and a new one goes to both. */
    @Test fun twoNozzleTypesShowBothValues() {
        val two = StudioTestHost(files + ("profiles/BBL/machine/x1c.json" to files.getValue("profiles/BBL/machine/x1c.json").replace(Regex("\"nozzle_diameter\":\\[[^]]*]"), "\"nozzle_diameter\":[\"0.4\",\"0.4\"]")
            .replace("[\"Direct Drive\"]", "[\"Direct Drive\",\"Direct Drive\"]").replace("[\"Direct Drive Standard,Direct Drive High Flow\"]", "[\"Direct Drive Standard,Direct Drive High Flow\",\"Direct Drive Standard,Direct Drive High Flow\"]")))
        val s = loadedStudio(two, "Bambu Lab X1 Carbon 0.4 nozzle"); s.chooseNozzleFlow(1, "High Flow"); nav.go(StudioScreen.Filament(0)); show(s)
        text("220 / 225 °C").assertExists(); text("Nozzle, other layers").performClick()
        text("For the Standard and High Flow nozzles. Other nozzles keep their own value.").assertExists(); text("Min 0 · Max 350 · Preset: 220 / 225").assertExists(); text("Apply").assertIsNotEnabled()
        field().performTextReplacement("230"); text("Apply").performClick(); text("230 °C").assertExists()
        text("Nozzle, other layers").performClick(); text("Reset to the preset's value").performClick(); text("220 / 225 °C").assertExists()
    }

    @Test fun closingASheetChangesNothing() {
        studio.setFilamentSetting(0, "fan_min_speed", "80"); nav.go(StudioScreen.Filament(0)); show()
        text("Save as preset").performClick(); field().performTextReplacement("Never"); compose.onNodeWithContentDescription("Close").performClick()
        text("Nozzle, other layers").performClick(); field().performTextReplacement("230"); compose.onNodeWithContentDescription("Close").performClick()
        compose.runOnIdle { assertEquals(emptyList(), studio.filamentPresets()); assertEquals(setOf("fan_min_speed"), studio.changedFilamentSettings(0)) }
    }

    @Test fun printSettingsAreEmptyUntilTheProfilesAreThere() {
        val s = PrintSettings(Studio(host, kotlinx.coroutines.MainScope()))
        assertEquals(emptyList(), s.pages); assertNull(s.option("layer_height")); assertEquals(false, s.named("layer_height")); assertEquals(emptyList(), s.shown("layer_height"))
    }

    @Test fun aFilamentThatIsGoneClosesItsPage() {
        nav.go(StudioScreen.Filament(3)); show()
        compose.runOnIdle { assertEquals(StudioScreen.Plate, nav.stack.last()) }
    }

    /** The way through with a slicer's real presets, when [env]_RESOURCES and [env]_SCHEMA name them. PANDY_FLOW_EVIDENCE keeps the pictures. */
    private fun withRealPresets(engine: String, env: String) {
        val (resources, schema) = listOf("RESOURCES", "SCHEMA").map { System.getenv("${env}_$it")?.let(::File) }
        assumeTrue("$env presets", resources != null && schema != null)
        val real = loadedStudio(EngineDesktop(engine, File("none"), resources!!, pandy = schema), "Bambu Lab X1 Carbon 0.4 nozzle")
        real.setFilament(0, real.filamentChoices.first { it.name == "Bambu PLA Basic @BBL X1C" }, "#00AE42")
        show(real)
        text("PLA").performClick(); evidence("$engine-sheet")
        text("Filament settings").performClick(); evidence("$engine-settings")
        text("Nozzle, other layers").performClick(); field().performTextReplacement("245")
        text("Bambu PLA Basic is made for 190 to 240 °C. Hotter, it can burn and clog the nozzle.").assertExists(); evidence("$engine-value")
        text("Apply").performClick(); text("Save as preset").performClick(); field().performTextReplacement("Strong PLA"); text("Save").performClick()
        text("Your preset, based on Bambu PLA Basic").assertExists(); compose.onNode(hasText("245 °C") or hasText("245 ℃")).assertExists(); evidence("$engine-saved")
        compose.runOnIdle { nav.back() }
        text("Strong PLA").performClick(); text("Your presets").assertExists(); evidence("$engine-presets")
    }
    @Test fun withBambuStudiosPresets() = withRealPresets("bambu", "PANDY_BAMBU")
    @Test fun withOrcaSlicersPresets() = withRealPresets("orca", "PANDY_ORCA")

    private fun evidence(name: String) {
        val dir = System.getenv("PANDY_FLOW_EVIDENCE") ?: return
        compose.mainClock.advanceTimeBy(500) // a sheet slides in
        compose.runOnIdle {
            // The topmost window: a sheet is a dialog of its own.
            val view = android.view.inspector.WindowInspector.getGlobalWindowViews().last()
            val bmp = android.graphics.Bitmap.createBitmap(view.width, view.height, android.graphics.Bitmap.Config.ARGB_8888)
            view.draw(android.graphics.Canvas(bmp))
            File(dir).apply { mkdirs() }.resolve("$name.png").outputStream().use { bmp.compress(android.graphics.Bitmap.CompressFormat.PNG, 100, it) }
        }
    }
}

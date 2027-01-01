// SPDX-License-Identifier: MIT
// Copyright (c) Giancarlo Cammelli
package io.github.gccammelli.pandy.studio.studio

import kotlin.test.assertFailsWith
import io.github.gccammelli.pandy.studio.slicer.offersFilament
import io.github.gccammelli.pandy.studio.Platform
import io.github.gccammelli.pandy.studio.model.Shapes
import io.github.gccammelli.pandy.studio.slicer.EngineChoice
import io.github.gccammelli.pandy.studio.slicer.EngineInfo
import io.github.gccammelli.pandy.studio.slicer.FilamentPreset
import io.github.gccammelli.pandy.studio.slicer.FilamentPresets
import io.github.gccammelli.pandy.studio.slicer.Safety
import io.github.gccammelli.pandy.studio.slicer.Setting
import io.github.gccammelli.pandy.studio.slicer.SliceJob
import io.github.gccammelli.pandy.studio.slicer.SliceRun
import io.github.gccammelli.pandy.studio.slicer.sameValue
import io.github.gccammelli.pandy.studio.ui.StudioTestHost
import io.github.gccammelli.pandy.studio.ui.studioTestProfiles
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.yield
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** A filament's changed settings and the presets the user saves them in: what is shown, kept, sent to the slicer and dropped. */
class StudioFilamentSettingsTest {
    private val x1c = "Bambu Lab X1 Carbon 0.4 nozzle"
    private val mini = "Bambu Lab A1 mini 0.4 nozzle"
    private val h2d = "Bambu Lab H2D 0.4 nozzle"
    private val pla = "Bambu PLA Basic @BBL X1C"
    private val abs = "Bambu ABS @BBL X1C"
    private val miniPla = "Bambu PLA Basic @BBL A1M"
    private val variants = """"filament_extruder_variant":["Direct Drive Standard","Direct Drive High Flow"]"""
    private val schema = """{"nozzle_temperature":{"type":"coInts","label":"Other layers","sidetext":"°C","min":0,"max":1500},
        "nozzle_temperature_initial_layer":{"type":"coInts","label":"First layer","min":0,"max":1500},
        "textured_plate_temp":{"type":"coInts","label":"Other layers","min":0,"max":300},"cool_plate_temp":{"type":"coInts","label":"Other layers","min":0,"max":120},
        "filament_flow_ratio":{"type":"coFloats","label":"Flow ratio","max":2},"filament_max_volumetric_speed":{"type":"coFloats","label":"Max volumetric speed"},
        "fan_min_speed":{"type":"coInts","label":"Fan speed","min":0,"max":100},"slow_down_min_speed":{"type":"coFloats","label":"Min print speed"},
        "enable_pressure_advance":{"type":"coBools","label":"Enable pressure advance"},"filament_diameter":{"type":"coFloats","label":"Diameter","min":0},
        "filament_pre_cooling_temperature":{"type":"coInts","label":"Extruder change","min":0,"enum":["-1"]},
        "filament_shrinkage_compensation_z":{"type":"coPercents","label":"Shrinkage (Z)","min":50,"max":150},
        "additional_cooling_fan_speed":{"type":"coInts","label":"Fan speed"},"optional_cooling_fan_speed":{"type":"coInts","label":"Fan speed"},
        "chamber_temperature":{"type":"coInts","label":"Chamber temperature","max":1500},
        "filament_type":{"type":"coStrings","label":"Type"},"filament_start_gcode":{"type":"coStrings","label":"Start G-code"},"filament_notes":{"type":"coStrings"},
        "filament_soluble":{"type":"coBools","label":"Soluble"},"impact_strength_z":{"type":"coFloats","label":"Impact","mode":"comDevelop"},
        "nozzle_temperature_range_low":{"type":"coInts","label":"Min"}}"""
    private val layout = """{"process":[],"filament":[{"page":"Filament","groups":[{"title":"Basic information","options":["filament_type","filament_soluble","impact_strength_z","filament_diameter","filament_flow_ratio",
        "filament_shrinkage_compensation_z","nozzle_temperature_range_low","filament_pre_cooling_temperature","unknown_option"]},
        {"title":"Print temperature","options":["chamber_temperature","nozzle_temperature_initial_layer","nozzle_temperature","cool_plate_temp","textured_plate_temp"]}]},
        {"page":"Cooling","groups":[{"title":"Part cooling fan","options":["fan_min_speed","slow_down_min_speed"]},{"title":"Aux","options":["additional_cooling_fan_speed","optional_cooling_fan_speed"]}]},
        {"page":"Notes","groups":[{"title":"Notes","options":["filament_notes","filament_start_gcode"]}]}]}"""
    private fun machine(name: String, nozzles: Int, extra: String = "") = """{"type":"machine","name":"$name","instantiation":"true","printer_model":"${name.removeSuffix(" 0.4 nozzle")}",
        "nozzle_diameter":[${List(nozzles) { "\"0.4\"" }.joinToString()}],"extruder_type":[${List(nozzles) { "\"Direct Drive\"" }.joinToString()}],"extruder_variant_list":[${List(nozzles) { "\"Direct Drive Standard,Direct Drive High Flow\"" }.joinToString()}],
        "default_filament_profile":["$pla"],"printable_height":"250"$extra}"""
    private fun filament(name: String, type: String, printers: List<String>, extra: String) = """{"type":"filament","name":"$name","instantiation":"true","filament_type":["$type"],"filament_id":"GFA00",
        "compatible_printers":[${printers.joinToString { "\"$it\"" }}],$variants,"nozzle_temperature_range_low":["190"],"nozzle_temperature_range_high":["240"],$extra}"""
    private val profiles = studioTestProfiles.toMutableMap().apply {
        put("pandy/schema.json", schema); put("pandy/layout.json", layout)
        put("profiles/BBL.json", """{"machine_list":[{"name":"$x1c","sub_path":"machine/x1c.json"},{"name":"$mini","sub_path":"machine/mini.json"},{"name":"$h2d","sub_path":"machine/h2d.json"}],
            "process_list":[{"name":"0.20mm Standard @BBL X1C","sub_path":"process/std.json"}],
            "filament_list":[{"name":"$pla","sub_path":"filament/pla.json"},{"name":"$abs","sub_path":"filament/abs.json"},{"name":"$miniPla","sub_path":"filament/minipla.json"}]}""")
        put("profiles/BBL/machine/x1c.json", machine(x1c, 1, ""","auxiliary_fan":"1""""))
        put("profiles/BBL/machine/mini.json", machine(mini, 1, ""","auxiliary_fan":"0"""").replace(pla, miniPla))
        put("profiles/BBL/machine/h2d.json", machine(h2d, 2))
        put("profiles/BBL/process/std.json", """{"type":"process","name":"0.20mm Standard @BBL X1C","instantiation":"true","layer_height":"0.2","compatible_printers":["$x1c","$mini","$h2d"]}""")
        put("profiles/BBL/filament/pla.json", filament(pla, "PLA", listOf(x1c, h2d), """"nozzle_temperature":["220","225"],"filament_max_volumetric_speed":["21","29"],"filament_flow_ratio":["0.98","0.98"],
            "slow_down_min_speed":["20","20"],"fan_min_speed":["60"],"textured_plate_temp":["55"],"cool_plate_temp":["35"],"filament_diameter":["1.75"]"""))
        put("profiles/BBL/filament/abs.json", filament(abs, "ABS", listOf(x1c, h2d), """"nozzle_temperature":["270","270"],"cool_plate_temp":["0"],"chamber_temperatures":["60"]"""))
        put("profiles/BBL/filament/minipla.json", filament(miniPla, "PLA", listOf(mini), """"nozzle_temperature":["215","215"],"cool_plate_temp":["35"]"""))
    }
    private val jobs = mutableListOf<SliceJob>()
    private var refuses: String? = null
    private var engineId = "bambu"
    private val saved = mutableMapOf<String, String>()
    private val host = object : Platform by StudioTestHost(profiles) {
        override suspend fun engineInfo() = EngineInfo("1", "e", "r", engineId, engineId)
        override suspend fun engines() = listOf("bambu", "orca").map { EngineChoice(it, it, "1") }
        override fun forEngine(id: String): Platform { engineId = id; return this }
        override fun loadSetting(key: String) = saved["$engineId $key"]
        override fun saveSetting(key: String, value: String) { saved["$engineId $key"] = value }
        override suspend fun slice(job: SliceJob, onLog: (String) -> Unit): SliceRun { jobs += job; error(refuses ?: "not sliced") }
    }

    private fun studio(printer: String = x1c, block: suspend Studio.() -> Unit) = runBlocking {
        val s = Studio(host, this); s.load(printer, preferRequested = true).join()
        assertNull(s.loadError); assertEquals(printer, s.printer?.name)
        s.addSample("cube", Shapes.box(10f, 10f, 10f))
        s.block()
    }
    private fun Studio.choice(name: String) = filamentChoices.first { it.name == name }
    private fun Studio.sent() = job()!!.filamentOverrides
    private fun many(vararg v: String) = Setting.Many(v.toList())

    @Test fun nothingIsSentUntilSomethingIsChanged() = studio {
        assertEquals(emptyList(), sent()); assertEquals(emptySet(), changedFilamentSettings(0)); assertFalse(filamentUnsaved(0))
        setFilamentSetting(0, "fan_min_speed", "60"); setFilamentSetting(0, "nozzle_temperature", "220.0")
        assertEquals(emptyList(), sent(), "the preset's own values aren't changes")
        setFilamentSetting(0, "fan_min_speed", "70")
        assertEquals(listOf(mapOf<String, Setting>("fan_min_speed" to many("70"))), sent())
        assertEquals(listOf("70"), filamentShown(0, "fan_min_speed")); assertEquals(listOf("60"), filamentUnchanged(0, "fan_min_speed"))
        setFilamentSetting(0, "fan_min_speed", "60"); assertEquals(emptyList(), sent(), "changed back")
        setFilamentSetting(0, "enable_pressure_advance", "1")
        assertEquals(many("1"), sent().single()["enable_pressure_advance"], "one the preset doesn't name")
        resetFilamentSetting(0, "enable_pressure_advance"); resetFilamentSetting(0, "fan_min_speed"); assertEquals(emptyList(), sent())
        setFilamentSetting(4, "fan_min_speed", "1"); resetFilamentSetting(4, "fan_min_speed"); assertEquals(emptyList(), sent(), "no such filament")
    }

    @Test fun aChangeMakesTheSliceStale() = studio {
        fun stale(change: Studio.() -> Unit) { state = SliceState.Failed("x"); change(); assertIs<SliceState.Idle>(state) }
        stale { setFilamentSetting(0, "fan_min_speed", "70") }; stale { resetFilamentSetting(0, "fan_min_speed") }
        setFilamentSetting(0, "fan_min_speed", "70"); stale { resetFilament(0) }
    }

    @Test fun aNozzleTypeKeepsItsOwnValues() = studio {
        assertEquals("Standard", filamentNozzles(0, "filament_max_volumetric_speed")); assertEquals(listOf("21"), filamentShown(0, "filament_max_volumetric_speed"))
        setFilamentSetting(0, "filament_max_volumetric_speed", "15")
        assertEquals(many("15", "29"), sent().single()["filament_max_volumetric_speed"])
        chooseNozzleFlow(0, "High Flow")
        assertEquals("High Flow", filamentNozzles(0, "filament_max_volumetric_speed")); assertEquals(listOf("29"), filamentShown(0, "filament_max_volumetric_speed"))
        assertEquals(emptySet(), changedFilamentSettings(0), "nothing is changed for this nozzle")
        setFilamentSetting(0, "filament_max_volumetric_speed", "35")
        assertEquals(many("15", "35"), sent().single()["filament_max_volumetric_speed"])
        resetFilamentSetting(0, "filament_max_volumetric_speed")
        assertEquals(many("15", "29"), sent().single()["filament_max_volumetric_speed"], "the other nozzle's change stays")
        assertEquals("High Flow", filamentNozzles(0, "nozzle_temperature")); assertNull(filamentNozzles(0, "fan_min_speed"), "one value for every nozzle")
    }

    @Test fun twoNozzlesOfDifferentTypesShowBothValues() = studio(h2d) {
        chooseNozzleFlow(1, "High Flow")
        assertEquals(listOf("21", "29"), filamentShown(0, "filament_max_volumetric_speed")); assertEquals("Standard and High Flow", filamentNozzles(0, "filament_max_volumetric_speed"))
        setFilamentSetting(0, "filament_max_volumetric_speed", "18")
        assertEquals(many("18", "18"), sent().single()["filament_max_volumetric_speed"])
        setFilament(1, choice(pla), "#112233"); chooseNozzle(0, "left"); chooseNozzle(1, "right")
        assertEquals(listOf("29"), filamentShown(1, "filament_max_volumetric_speed"), "the filament is for the right nozzle only")
    }

    /** OrcaSlicer takes the first value for every nozzle. */
    @Test fun aListThatOrcaReadsAsOneValueIsChangedAsAWhole() {
        studio { chooseNozzleFlow(0, "High Flow"); setFilamentSetting(0, "slow_down_min_speed", "10"); assertEquals(many("20", "10"), sent().single()["slow_down_min_speed"]) }
        engineId = "orca"
        studio { chooseNozzleFlow(0, "High Flow"); setFilamentSetting(0, "slow_down_min_speed", "10"); assertEquals(many("10", "10"), sent().single()["slow_down_min_speed"]) }
    }

    @Test fun onlySettingsThatAreSafeAndDoSomethingAreOffered() = studio {
        fun offered() = filamentPages(0).flatMap { p -> p.groups.flatMap { it.options } }.toSet()
        assertEquals(listOf("Main", "Filament", "Cooling"), filamentPages(0).map { it.page })
        assertEquals(setOf("filament_diameter", "filament_flow_ratio", "filament_shrinkage_compensation_z", "filament_pre_cooling_temperature", "chamber_temperature", "nozzle_temperature_initial_layer",
            "nozzle_temperature", "cool_plate_temp", "textured_plate_temp", "fan_min_speed", "slow_down_min_speed", "additional_cooling_fan_speed", "filament_max_volumetric_speed", "enable_pressure_advance"), offered())
        for (key in listOf("filament_type", "filament_start_gcode", "filament_soluble", "nozzle_temperature_range_low", "impact_strength_z", "post_process", "unknown_option")) {
            setFilamentSetting(0, key, "1"); assertEquals(emptyList(), sent(), key)
        }
        assertEquals(listOf("nozzle_temperature_initial_layer", "nozzle_temperature", "textured_plate_temp"), filamentPages(0).first().groups.first().options)
        choosePlate(BuildPlate.COOL); assertTrue("cool_plate_temp" in filamentPages(0).first().groups.first().options, "the plate in use")
        setFilament(0, choice(abs)); assertFalse("chamber_temperature" in offered(), "the preset's old name for it would win")
        choosePrinter(printers.flatMap { it.nozzles }.first { it.name == mini }); assertFalse("additional_cooling_fan_speed" in offered(), "this printer has no such fan")
        assertEquals(emptyList(), filamentPages(3))
    }

    @Test fun namesStandByThemselvesAndTemperaturesStayWithinWhatAPrintMaySet() = studio {
        assertEquals("Nozzle, other layers", filamentOption("nozzle_temperature")?.label); assertEquals("Textured PEI Plate, other layers", filamentOption("textured_plate_temp")?.label)
        assertEquals("Min fan speed", filamentOption("fan_min_speed")?.label); assertEquals("Flow ratio", filamentOption("filament_flow_ratio")?.label)
        assertEquals(Safety.MAX_NOZZLE.toDouble(), filamentOption("nozzle_temperature")?.max); assertEquals(Safety.MAX_BED.toDouble(), filamentOption("textured_plate_temp")?.max)
        assertEquals(Safety.MAX_CHAMBER.toDouble(), filamentOption("chamber_temperature")?.max); assertEquals(2.0, filamentOption("filament_flow_ratio")?.max)
        assertEquals(1.0, filamentOption("filament_diameter")?.min); assertFalse(filamentOption("filament_pre_cooling_temperature")!!.isEnum)
        assertNull(filamentOption("unknown_option"))
        assertNull(filamentCaution(0, "nozzle_temperature", "240")); assertNull(filamentCaution(0, "fan_min_speed", "300")); assertNull(filamentCaution(0, "nozzle_temperature", "x"))
        assertEquals("Bambu PLA Basic is made for 190 to 240 °C. Hotter, it can burn and clog the nozzle.", filamentCaution(0, "nozzle_temperature", "241"))
        assertTrue("Colder" in filamentCaution(0, "nozzle_temperature_initial_layer", "180")!!)
    }

    @Test fun eachFilamentHasItsOwnChanges() = studio {
        setFilament(1, choice(pla), "#112233"); setFilament(2, choice(abs), "#445566")
        setFilamentSetting(1, "nozzle_temperature", "230"); setFilamentSetting(2, "nozzle_temperature", "260")
        assertEquals(listOf(emptyMap(), mapOf<String, Setting>("nozzle_temperature" to many("230", "225")), mapOf<String, Setting>("nozzle_temperature" to many("260", "270"))), sent())
        removeFilament(1)
        assertEquals(listOf(emptyMap(), mapOf<String, Setting>("nozzle_temperature" to many("260", "270"))), sent(), "they follow their filament")
        setColor(1, "#000000"); assertEquals(setOf("nozzle_temperature"), changedFilamentSettings(1))
        setFilament(1, choice(abs)); assertEquals(setOf("nozzle_temperature"), changedFilamentSettings(1), "picking the same filament again loses nothing")
        setFilament(1, choice(pla)); setFilament(1, choice(abs)); assertEquals(emptyList(), sent(), "after another one, it is the slicer's own")
    }

    @Test fun checksThatReadTheFilamentSeeTheChangedValues() {
        studio {
            setFilament(0, choice(abs)); assertEquals(listOf(abs), incompatibleFilaments(BuildPlate.COOL).map { it.name })
            setFilamentSetting(0, "cool_plate_temp", "40"); assertEquals(emptyList(), incompatibleFilaments(BuildPlate.COOL))
            assertEquals("ABS", usedFilaments().single()["type"])
        }
        engineId = "orca"
        studio {
            setLayers(scene.objects[0].id, io.github.gccammelli.pandy.studio.layers.LayerHeights(ranges = listOf(io.github.gccammelli.pandy.studio.layers.HeightRange(2.0, 4.0, 0.1))))
            fun shrinks() = layerPlan()?.errors.orEmpty().any { "shrinkage" in it }
            assertFalse(shrinks()); setFilamentSetting(0, "filament_shrinkage_compensation_z", "99%"); assertTrue(shrinks())
            setFilamentSetting(0, "filament_shrinkage_compensation_z", "100"); assertFalse(shrinks(), "100 without the sign is neutral too")
        }
    }

    // ---------- Saved presets ----------

    @Test fun aPresetIsSavedAndUsedAgain() {
        studio {
            setFilamentSetting(0, "nozzle_temperature", "230"); assertTrue(filamentUnsaved(0))
            assertEquals("Give the preset a name.", presetNameProblem(0, "  ")); assertNotNull(presetNameProblem(0, "x".repeat(41))); assertNotNull(presetNameProblem(7, "x"))
            assertFalse(saveFilamentPreset(0, "")); assertTrue(saveFilamentPreset(0, " Hot PLA "))
            assertEquals("Hot PLA", filamentPreset(0)?.name); assertFalse(filamentUnsaved(0))
            assertEquals("You already have a preset with this name.", presetNameProblem(0, "hot pla"))
            setFilament(1, choice(abs)); assertNull(presetNameProblem(1, "Hot PLA"), "for another filament it is another preset")
        }
        studio {
            val hot = filamentPresets().single(); assertEquals(FilamentPreset("Hot PLA", pla, mapOf("nozzle_temperature" to mapOf("Direct Drive Standard" to "230"))), hot)
            val colour = filaments[0].second; assertEquals(emptyList(), sent()); chooseFilamentPreset(0, hot, "#112233")
            assertEquals(colour, filaments[0].second, "the slot had this filament: its colour stays"); assertEquals(many("230", "225"), sent().single()["nozzle_temperature"])
            chooseFilamentPreset(1, hot, "#112233"); assertEquals(listOf(colour, "#112233"), filaments.map { it.second }); assertEquals(2, sent().size)
            assertFalse(filamentUnsaved(1))
        }
    }

    @Test fun savingChangesReachesTheFilamentsThatUseThePreset() = studio {
        setFilamentSetting(0, "fan_min_speed", "70"); saveFilamentPreset(0, "Mine"); val mine = filamentPresets().single()
        chooseFilamentPreset(1, mine); chooseFilamentPreset(2, mine); setFilamentSetting(2, "fan_min_speed", "90")
        setFilamentSetting(0, "fan_min_speed", "80"); assertTrue(filamentUnsaved(0)); updateFilamentPreset(0)
        assertFalse(filamentUnsaved(0)); assertEquals(listOf("80", "80", "90"), (0..2).map { filamentShown(it, "fan_min_speed").single() })
        assertTrue(filamentUnsaved(2), "what was changed there stays"); assertEquals(listOf("80"), filamentPresets().map { it.changes.getValue("fan_min_speed").values.single() })
        deleteFilamentPreset(0)
        assertEquals(emptyList(), filamentPresets()); assertNull(filamentPreset(0)); assertTrue(filamentUnsaved(0)); assertEquals("80", filamentShown(1, "fan_min_speed").single())
        updateFilamentPreset(0); deleteFilamentPreset(0); assertEquals(emptyList(), filamentPresets())
    }

    @Test fun aPresetWithoutChangesCanBeSavedResetAndDeleted() = studio {
        assertTrue(saveFilamentPreset(0, "Plain")); assertEquals("Plain", filamentPreset(0)?.name); assertEquals(emptyList(), sent())
        setFilamentSetting(0, "fan_min_speed", "70"); resetFilamentSetting(0, "fan_min_speed"); assertEquals("Plain", filamentPreset(0)?.name, "back to the preset")
        resetFilament(0); assertNull(filamentPreset(0))
        chooseFilamentPreset(0, filamentPresets().single()); deleteFilamentPreset(0); assertFalse(filamentUnsaved(0))
    }

    /** The print sheet goes by the spool a filament was picked from: choosing one's own settings for it must not lose that. */
    @Test fun aPresetKeepsTheSpoolTheFilamentWasPickedFrom() = studio {
        val spool = SpoolSource("S", 2, "PLA", 0xFF112233, "GFA00")
        setFilamentSetting(0, "fan_min_speed", "70"); saveFilamentPreset(0, "Mine")
        setFilament(0, choice(pla), "#112233", spool)
        assertEquals("Mine", filamentPreset(0)?.name, "and the spool keeps the settings its filament had"); assertEquals(spool, spoolOf(0))
        setFilament(0, choice(pla)); setFilament(0, choice(pla), "#112233", spool); assertNull(filamentPreset(0))
        chooseFilamentPreset(0, filamentPresets().single(), "#FFFFFF"); assertEquals(spool, spoolOf(0)); assertEquals("#112233", filaments[0].second)
        setFilament(0, choice(abs), "#112233", spool); assertNull(filamentPreset(0), "another filament doesn't take them over")
    }

    /** A spool is matched by its filament id, which the user's preset shares with the slicer's. */
    @Test fun aLoadedSpoolGetsTheSlicersOwnPresetNotTheUsers() = studio {
        setFilamentSetting(0, "nozzle_temperature", "230"); saveFilamentPreset(0, "Mine"); setFilament(0, choice(abs))
        assertEquals(listOf(abs, pla), filamentChoices.map { it.name }.sorted(), "the user's presets aren't among the profiles a spool is matched with")
        val matched = filamentChoices.first { library?.printerFilamentId(it) == "GFA00" && it.string("filament_type") == "PLA" }
        setFilament(0, matched, "#112233", SpoolSource("S", 0, "PLA", 0, "GFA00")); assertEquals(emptyList(), sent())
    }

    @Test fun anotherPrinterDropsWhatWasMadeForThisOne() = studio {
        val other = printers.flatMap { it.nozzles }.first { it.name == mini }; val first = printers.flatMap { it.nozzles }.first { it.name == x1c }
        setFilamentSetting(0, "nozzle_temperature", "230"); choosePrinter(printers.flatMap { it.nozzles }.first { it.name == h2d })
        assertEquals(setOf("nozzle_temperature"), changedFilamentSettings(0), "the same preset is for this printer too"); assertNull(notice)
        saveFilamentPreset(0, "Mine"); choosePrinter(other)
        assertEquals(miniPla, filaments.single().first.name); assertEquals(emptyList(), sent()); assertTrue("Mine" in notice!!, notice)
        assertEquals(0, filamentPresets().size); assertEquals(1, otherFilamentPresets)
        notice = null; setFilamentSetting(0, "nozzle_temperature", "200"); saveFilamentPreset(0, "Mine"); choosePrinter(first)
        assertEquals("Mine", filamentPreset(0)?.name); assertEquals(listOf("230"), filamentShown(0, "nozzle_temperature"), "the preset of that name for this printer"); assertNull(notice)
        setFilament(0, choice(abs)); setFilamentSetting(0, "nozzle_temperature", "260"); choosePrinter(other)
        assertEquals(emptyList(), sent(), "ABS settings never end up on PLA"); assertTrue("Bambu ABS" in notice!!, notice)
    }

    @Test fun anEngineHasPresetsOfItsOwn() = studio {
        setFilamentSetting(0, "fan_min_speed", "70"); saveFilamentPreset(0, "Mine")
        chooseEngine("orca")!!.join()
        assertEquals(emptyList(), sent()); assertEquals(emptyList(), filamentPresets())
        chooseEngine("bambu")!!.join(); assertEquals(listOf("Mine"), filamentPresets().map { it.name }); assertNull(filamentPreset(0))
    }

    @Test fun presetsThatCantBeReadAreNotWrittenOver() {
        saved["bambu filament_presets"] = "{damaged"
        studio { assertEquals(emptyList(), filamentPresets()); assertTrue("can't be read" in presetNameProblem(0, "New")!!); assertFalse(saveFilamentPreset(0, "New")) }
        assertEquals("{damaged", saved["bambu filament_presets"])
    }

    /** Values saved with another version of the slicer's presets: names count, not places in a list; what is no longer offered isn't sent. */
    @Test fun presetsFromAnotherAddOnVersionStillFit() {
        saved["bambu filament_presets"] = FilamentPresets.write(listOf(FilamentPreset("Old", pla, mapOf("nozzle_temperature" to mapOf("Direct Drive High Flow" to "231", "Direct Drive E3D High Flow" to "240"),
            "filament_flow_ratio" to mapOf("*" to "0.9"), "fan_min_speed" to mapOf("Direct Drive Standard" to "75", "Direct Drive High Flow" to "80"), "gone_option" to mapOf("*" to "1"), "filament_start_gcode" to mapOf("*" to "M104 S400"))),
            FilamentPreset("Gone", "Bambu PLA Gone @BBL X1C", emptyMap())))
        studio {
            assertEquals(listOf("Old"), filamentPresets().map { it.name }); assertEquals(1, otherFilamentPresets)
            chooseFilamentPreset(0, FilamentPreset("Gone", "Bambu PLA Gone @BBL X1C", emptyMap())); assertEquals(emptyList(), sent())
            chooseFilamentPreset(0, filamentPresets().single())
            assertEquals(mapOf<String, Setting>("nozzle_temperature" to many("220", "231"), "filament_flow_ratio" to many("0.9", "0.9"), "fan_min_speed" to many("75")), sent().single())
            setFilamentSetting(0, "filament_flow_ratio", "0.95"); assertEquals(many("0.95", "0.9"), sent().single()["filament_flow_ratio"], "the other nozzle keeps what it had")
        }
    }

    @Test fun anAddOnThatTakesNoSettingsForEachFilamentAsksForTheUpdate() = studio {
        setFilament(1, choice(pla), "#112233"); setFilamentSetting(1, "fan_min_speed", "70")
        suspend fun failed(message: String): SliceState.Failed { refuses = message; slice(); while (state is SliceState.Running) yield(); return assertIs(state) }
        assertEquals(SliceState.Failed(Studio.OLD_PLUGIN_FILAMENT_SETTINGS, pluginUpdate = true), failed("Invalid settings."))
        assertEquals(SliceState.Failed(Studio.OLD_PLUGIN_FILAMENTS, pluginUpdate = true), failed("Unsupported editor job field."), "one that takes a single filament")
        assertFalse(failed("Out of memory.").pluginUpdate, "another failure isn't the add-on's age")
        setFilamentSetting(0, "fan_min_speed", "70"); assertFalse(failed("Invalid settings.").pluginUpdate, "sent as one object, which every add-on takes")
    }

    /** Before the profiles are there, and for a filament the plate doesn't have, there is nothing to show and nothing changes. */
    @Test fun withoutTheFilamentThereIsNothingToShowOrChange() {
        fun Studio.nothing(slot: Int) {
            val key = "nozzle_temperature"
            setFilamentSetting(slot, key, "230"); resetFilamentSetting(slot, key); resetFilament(slot); updateFilamentPreset(slot); deleteFilamentPreset(slot)
            assertNull(filamentValue(slot, key)); assertNull(filamentNozzles(slot, key)); assertNull(filamentPreset(slot)); assertNull(filamentCaution(slot, key, "400"))
            assertEquals(emptyList(), filamentShown(slot, key)); assertEquals(emptyList(), filamentUnchanged(slot, key)); assertEquals(emptyList(), filamentPages(slot))
            assertEquals(emptySet(), changedFilamentSettings(slot)); assertFalse(filamentNamed(slot, key)); assertFalse(filamentUnsaved(slot))
            assertFalse(saveFilamentPreset(slot, "New"))
        }
        runBlocking { Studio(host, this).apply { nothing(0); assertNull(filamentOption("nozzle_temperature")); assertEquals(emptyList(), filamentPresets()); assertEquals(0, otherFilamentPresets) } }
        studio { nothing(5) }
        assertEquals(emptyMap(), saved.filterKeys { "presets" in it })
    }

    /** A preset may give one value instead of a list, and not say which nozzles or temperatures it is for. */
    @Test fun aPresetWithSingleValuesKeepsThatShape() {
        profiles["profiles/BBL/filament/abs.json"] = """{"type":"filament","name":"$abs","instantiation":"true","filament_type":"ABS","nozzle_temperature":"270","fan_min_speed":[],"compatible_printers":["$x1c"]}"""
        studio {
            setFilament(0, choice(abs)); assertNull(filamentNozzles(0, "nozzle_temperature")); assertNull(filamentCaution(0, "nozzle_temperature", "10"))
            assertEquals(emptyList(), filamentShown(0, "slow_down_min_speed"), "neither the preset nor the slicer's own list says")
            setFilamentSetting(0, "nozzle_temperature", "260"); setFilamentSetting(0, "fan_min_speed", "20")
            assertEquals(mapOf("nozzle_temperature" to Setting.One("260"), "fan_min_speed" to many("20")), sent().single())
            assertEquals(listOf("260"), filamentShown(0, "nozzle_temperature")); assertEquals(setOf("nozzle_temperature", "fan_min_speed"), changedFilamentSettings(0))
            resetFilamentSetting(0, "nozzle_temperature"); assertEquals(listOf("270"), filamentShown(0, "nozzle_temperature"))
        }
        for (range in listOf(""""nozzle_temperature_range_low":["190"]""", """"nozzle_temperature_range_low":["240"],"nozzle_temperature_range_high":["240"]""", """"nozzle_temperature_range_high":["?"]""")) {
            profiles["profiles/BBL/filament/abs.json"] = """{"type":"filament","name":"$abs","instantiation":"true","filament_type":["ABS"],$range,"compatible_printers":["$x1c"]}"""
            studio { setFilament(0, choice(abs)); assertNull(filamentCaution(0, "nozzle_temperature", "10"), "no range to compare with: $range") }
        }
    }

    /** What a setting is called and offered as, where the slicer's own declaration is thin or not meant for people. */
    @Test fun plainTablesAndLockedSettingsAreNotOffered() {
        profiles["pandy/schema.json"] = schema.dropLast(1) + ""","textured_plate_temp_initial_layer":{"type":"coInts","label":"First layer"},"filament_flush_temp":{"type":"coInts","full_label":"Flush temperature"},
            "a_table":{"type":"coStrings"},"a_text":{"type":"coString"},"locked":{"type":"coInts","readonly":true}}"""
        studio {
            assertEquals("Textured PEI Plate, first layer", filamentOption("textured_plate_temp_initial_layer")?.label)
            assertEquals("Flush temperature" to Safety.MAX_NOZZLE.toDouble(), filamentOption("filament_flush_temp")?.let { it.label to it.max })
            for (key in listOf("a_table", "a_text", "locked")) { setFilamentSetting(0, key, "1"); assertEquals(emptyList(), sent(), key) }
            setFilamentSetting(0, "textured_plate_temp_initial_layer", "60"); assertEquals(1, sent().size)
        }
    }

    /** The rules that keep a setting out, asked directly: the pages never list most of these. */
    @Test fun settingsThatCouldHarmOrDoNothingAreRefusedByName() {
        profiles["pandy/schema.json"] = schema.dropLast(1) + ""","chamber_temperatures":{"type":"coInts","label":"Chamber temperature"},"first_x_layer_optional_fan_speed":{"type":"coInts","label":"Fan"},
            "post_process":{"type":"coStrings"},"required_nozzle_HRC":{"type":"coInts","label":"Hardness"},"additional_fan_full_speed_layer":{"type":"coInts","label":"Layer"}}"""
        studio {
            setFilament(0, choice(abs))
            val s = schema!!; val f = filaments[0].first
            fun offered(key: String) = s.offersFilament(key, f, printer)
            assertFalse(offered("post_process")); assertFalse(offered("required_nozzle_HRC")); assertFalse(offered("first_x_layer_optional_fan_speed"), "no second fan in this preset")
            assertTrue(offered("chamber_temperature"), "an engine that declares the old name reads both")
            val second = choice(pla).let { it.copy(values = it.values + ("first_x_layer_optional_fan_speed" to Setting.One("1"))) }
            assertTrue(s.offersFilament("first_x_layer_optional_fan_speed", second, printer), "a preset that names the second fan has one to set")
            assertTrue(s.offersFilament("additional_fan_full_speed_layer", f, null), "without a printer preset, nothing says the fan is missing")
            val bad = SliceJob(ByteArray(0), "P", "Q", listOf(abs), filamentOverrides = listOf(mapOf("post_process" to Setting.One("x"))))
            assertEquals("Blocked slicer option in job.", assertFailsWith<IllegalArgumentException> { bad.resolvedFiles(library!!) }.message)
        }
    }

    /** An add-on that doesn't say which settings there are offers none, and nothing can be changed by name. */
    @Test fun withoutTheAddOnsListOfSettingsNothingIsOfferedOrChanged() {
        profiles.remove("pandy/schema.json")
        studio {
            setFilamentSetting(0, "nozzle_temperature", "230"); assertEquals(emptyList(), sent()); assertEquals(emptyList(), filamentPages(0))
            assertEquals(listOf("220"), filamentShown(0, "nozzle_temperature")); assertEquals(emptyList(), filamentShown(0, "enable_pressure_advance"))
        }
    }

    /** A printer preset that doesn't name its extruders' kind has direct drives, as every Bambu printer does. */
    @Test fun aPrinterThatDoesNotNameItsExtrudersHasDirectDrives() {
        profiles["profiles/BBL/machine/x1c.json"] = machine(x1c, 1).replace("\"extruder_type\":[\"Direct Drive\"],", "")
        studio { chooseNozzleFlow(0, "High Flow"); assertEquals("High Flow", filamentNozzles(0, "nozzle_temperature")); assertEquals(listOf("225"), filamentShown(0, "nozzle_temperature")) }
    }

    /** The slicers take a preset's first values for a nozzle it doesn't list; so do the pages. */
    @Test fun aNozzleThePresetDoesNotListUsesItsFirstValues() {
        profiles["profiles/BBL/filament/pla.json"] = profiles.getValue("profiles/BBL/filament/pla.json").replace("Direct Drive High Flow", "Direct Drive E3D High Flow")
        studio {
            chooseNozzleFlow(0, "High Flow"); assertEquals("Standard", filamentNozzles(0, "nozzle_temperature")); assertEquals(listOf("220"), filamentShown(0, "nozzle_temperature"))
            setFilamentSetting(0, "nozzle_temperature", "230"); assertEquals(many("230", "225"), sent().single()["nozzle_temperature"])
        }
    }

    @Test fun valuesOfNozzlesThePresetNoLongerListsAreKept() {
        val e3d = "Direct Drive E3D High Flow"
        saved["bambu filament_presets"] = FilamentPresets.write(listOf(FilamentPreset("Old", pla, mapOf("nozzle_temperature" to mapOf(e3d to "240"), "fan_min_speed" to mapOf(e3d to "75"), "filament_flow_ratio" to mapOf("*" to "0.9")))))
        studio {
            chooseFilamentPreset(0, filamentPresets().single()); assertEquals(listOf("75"), filamentShown(0, "fan_min_speed"), "one value for all: the only one there is")
            assertEquals(setOf("fan_min_speed", "filament_flow_ratio"), changedFilamentSettings(0))
            setFilamentSetting(0, "nozzle_temperature", "230"); resetFilamentSetting(0, "filament_flow_ratio"); updateFilamentPreset(0)
            assertEquals(mapOf("nozzle_temperature" to mapOf(e3d to "240", "Direct Drive Standard" to "230"), "fan_min_speed" to mapOf(e3d to "75")), filamentPresets().single().changes)
        }
    }

    @Test fun otherPresetsStayWhenOneIsChangedOrDeleted() = studio {
        setFilamentSetting(0, "fan_min_speed", "70"); saveFilamentPreset(0, "One"); setFilamentSetting(0, "fan_min_speed", "80"); saveFilamentPreset(0, "another")
        assertEquals(listOf("another", "One"), filamentPresets().map { it.name }, "by name, whatever the case")
        chooseFilamentPreset(1, filamentPresets().last()); setFilament(2, choice(abs)); setFilamentSetting(2, "nozzle_temperature", "260"); saveFilamentPreset(2, "One")
        val before = state; updateFilamentPreset(1); assertEquals(before, state, "nothing to save")
        setFilamentSetting(1, "fan_min_speed", "75"); updateFilamentPreset(1)
        assertEquals(listOf("80", "75"), (0..1).map { filamentShown(it, "fan_min_speed").single() }); assertEquals(listOf("260"), filamentShown(2, "nozzle_temperature"))
        deleteFilamentPreset(1)
        assertEquals(listOf("another", null, "One"), (0..2).map { filamentPreset(it)?.name }); assertEquals(listOf("another", "One"), filamentPresets().map { it.name })
    }

    @Test fun anotherPrinterSaysWhenASavedPresetReplacesUnsavedChanges() = studio {
        val other = printers.flatMap { it.nozzles }.first { it.name == mini }; val first = printers.flatMap { it.nozzles }.first { it.name == x1c }
        choosePrinter(other); setFilamentSetting(0, "nozzle_temperature", "200"); saveFilamentPreset(0, "Mine")
        choosePrinter(first); notice = null; setFilamentSetting(0, "nozzle_temperature", "230"); saveFilamentPreset(0, "Mine")
        choosePrinter(other); assertNull(notice, "nothing unsaved, so nothing to tell"); choosePrinter(first)
        setFilamentSetting(0, "nozzle_temperature", "235"); choosePrinter(other)
        assertEquals(listOf("200"), filamentShown(0, "nozzle_temperature")); assertTrue("Unsaved" in notice!! && "Mine" in notice!!, notice)
    }

    @Test fun anotherPrinterNamesEveryFilamentWhoseSettingsAreGone() = studio {
        setFilament(1, choice(abs), "#112233"); setFilament(2, choice(pla), "#445566"); setFilament(3, choice(pla), "#778899")
        setFilamentSetting(1, "nozzle_temperature", "260"); setFilamentSetting(2, "fan_min_speed", "70"); saveFilamentPreset(3, "Plain")
        choosePrinter(printers.flatMap { it.nozzles }.first { it.name == mini })
        assertTrue("(Bambu ABS, Bambu PLA Basic)" in notice!!, notice); assertEquals(emptyList(), sent()); assertNull(filamentPreset(3), "a preset without changes goes without a word")
    }

    /** Picking what is in use already, from the list or among the presets, keeps what was changed since. */
    @Test fun pickingWhatIsInUseKeepsUnsavedChanges() = studio {
        setFilamentSetting(0, "fan_min_speed", "70"); saveFilamentPreset(0, "Mine"); setFilamentSetting(0, "fan_min_speed", "80")
        chooseFilamentPreset(0, filamentPresets().single()); assertEquals(listOf("80"), filamentShown(0, "fan_min_speed")); assertTrue(filamentUnsaved(0))
        setFilament(0, choice(pla)); assertNull(filamentPreset(0)); assertEquals(emptyList(), sent(), "the slicer's own, chosen over the preset")
    }

    @Test fun anotherEngineSaysWhichChangesItDoesNotTake() = studio {
        setFilamentSetting(0, "fan_min_speed", "70"); chooseEngine("orca")!!.join()
        assertTrue("(Bambu PLA Basic)" in notice!!, notice); assertEquals(emptyList(), sent())
        chooseEngine("bambu")!!.join(); assertNull(notice, "nothing was changed")
        setFilamentSetting(0, "fan_min_speed", "70"); saveFilamentPreset(0, "Mine"); chooseEngine("orca")!!.join()
        assertTrue("(Mine)" in notice!!, notice)
    }

    @Test fun everyNozzleTemperatureStopsAtWhatAPrintMaySet() {
        val keys = listOf("filament_flush_temp", "filament_flush_temp_fast", "filament_pre_cooling_temperature", "filament_pre_cooling_temperature_nc", "filament_tower_interface_print_temp")
        profiles["pandy/schema.json"] = """{${keys.joinToString { "\"$it\":{\"type\":\"coInts\",\"label\":\"T\",\"max\":1500}" }}}"""
        studio { for (key in keys) assertEquals(Safety.MAX_NOZZLE.toDouble(), filamentOption(key)?.max, key) }
    }

    @Test fun savedPresetsAreReadOrLeftAlone() {
        for (none in listOf(null, "", " ", "[]")) assertEquals(emptyList(), FilamentPresets.read(none))
        assertNull(FilamentPresets.read("{damaged")); assertNull(FilamentPresets.read("""[{"name":"no base"}]"""))
        assertEquals(listOf(FilamentPreset("A", pla, mapOf("fan_min_speed" to mapOf("*" to "7")))),
            FilamentPresets.read("""[{"name":"A","base":"$pla","changes":{"fan_min_speed":{"*":"7"},"nozzle_temperature":{}},"added later":1}]"""), "a setting without a value is no change")
    }

    @Test fun valuesAreComparedAsNumbers() {
        assertTrue(sameValue("0.20", "0.2")); assertTrue(sameValue("30%", "30.0%")); assertFalse(sameValue("30%", "30")); assertFalse(sameValue("a", "b")); assertTrue(sameValue("a", "a")); assertFalse(sameValue("1", "b"))
    }
}

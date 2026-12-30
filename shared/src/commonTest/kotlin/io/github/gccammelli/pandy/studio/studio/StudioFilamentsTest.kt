// SPDX-License-Identifier: MIT
// Copyright (c) Giancarlo Cammelli
package io.github.gccammelli.pandy.studio.studio

import io.github.gccammelli.pandy.studio.Platform
import io.github.gccammelli.pandy.studio.io.Zip
import io.github.gccammelli.pandy.studio.model.Shapes
import io.github.gccammelli.pandy.studio.slicer.EngineInfo
import io.github.gccammelli.pandy.studio.slicer.Setting
import io.github.gccammelli.pandy.studio.slicer.SliceJob
import io.github.gccammelli.pandy.studio.slicer.SliceOutcome
import io.github.gccammelli.pandy.studio.slicer.SliceRun
import io.github.gccammelli.pandy.studio.slicer.SlicedFilament
import io.github.gccammelli.pandy.studio.slicer.pluginRequest
import io.github.gccammelli.pandy.studio.slicer.slicedFilaments
import io.github.gccammelli.pandy.studio.ui.StudioTestHost
import io.github.gccammelli.pandy.studio.ui.studioTestProfiles
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.yield
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** Plates with several filaments: what the slicer is asked for, and what Studio takes from the file it gets back. */
class StudioFilamentsTest {
    private val x1c = "Bambu Lab X1 Carbon 0.4 nozzle"
    private val mini = "Bambu Lab A1 mini 0.4 nozzle"
    private val x2d = "Bambu Lab X2D 0.4 nozzle"
    private val both = """"compatible_printers":["$x1c","$x2d"]"""
    private val profiles = studioTestProfiles.toMutableMap().apply {
        put("profiles/BBL.json", getValue("profiles/BBL.json")
            .replace("""{"name":"$mini"""", """{"name":"$x2d","sub_path":"machine/x2d.json"},{"name":"$mini"""")
            .replace(""""filament_list":[""", """"filament_list":[{"name":"Bambu ABS @BBL X1C","sub_path":"filament/abs.json"},{"name":"Generic PETG @BBL A1M","sub_path":"filament/gpetg.json"},"""))
        put("profiles/BBL/machine/x2d.json", """{"type":"machine","name":"$x2d","instantiation":"true","printer_model":"Bambu Lab X2D","nozzle_diameter":["0.4","0.4"],
            "default_filament_profile":["Bambu PLA Basic @BBL X1C"],"printable_height":"325"}""")
        put("profiles/BBL/filament/abs.json", """{"type":"filament","name":"Bambu ABS @BBL X1C","instantiation":"true","filament_type":["ABS"],$both}""")
        put("profiles/BBL/filament/gpetg.json", """{"type":"filament","name":"Generic PETG @BBL A1M","instantiation":"true","filament_type":["PETG"],"compatible_printers":["$mini"]}""")
        put("profiles/BBL/filament/petg.json", getValue("profiles/BBL/filament/petg.json").replace(Regex(""""compatible_printers":\[.*]"""), both))
        for (f in listOf("profiles/BBL/process/std.json", "profiles/BBL/filament/pla.json")) put(f, getValue(f).replace("\"$mini\"]", "\"$mini\",\"$x2d\"]"))
    }
    private val jobs = mutableListOf<SliceJob>()
    private var fail: String? = null
    /** The filaments the sliced file lists, whatever the job asked for; null lists what its objects use. */
    private var listed: List<Int>? = null
    private var maps: String? = null
    private var engineId = "bambu"
    private val host = object : Platform by StudioTestHost(profiles) {
        override suspend fun engineInfo() = EngineInfo("1", "e", "r", engineId, engineId)
        override suspend fun slice(job: SliceJob, onLog: (String) -> Unit): SliceRun {
            jobs += job
            fail?.let { throw IllegalStateException(it) }
            val ids = listed ?: extruders(job).ifEmpty { listOf(1) }.distinct()
            val info = """<config><plate><metadata key="nozzle_diameters" value="${if (maps == null) "0.4" else "0.4,0.4"}"/>${maps?.let { """<metadata key="filament_maps" value="$it"/>""" }.orEmpty()}""" +
                ids.joinToString("") { """<filament id="$it" tray_info_idx="GFA00" type="PLA" color="#FFFFFF" used_m="1" used_g="3"/>""" } + "</plate></config>"
            val gcode = "; total layer number: 1\nM83\n; CHANGE_LAYER\n; Z_HEIGHT: 0.2\n; FEATURE: Outer wall\nG1 X1 Y0 Z0.2 E0.5\n"
            return SliceRun(SliceOutcome(0, "Success."), 0, Zip.write(listOf("Metadata/plate_1.gcode" to gcode.encodeToByteArray(), "Metadata/slice_info.config" to info.encodeToByteArray())), 1, emptyList(), null)
        }
    }

    /** Each object's filament in the plate's 3MF. */
    private fun extruders(job: SliceJob): List<Int> = Zip.read(job.model3mf).getValue("Metadata/model_settings.config").decodeToString().let { xml ->
        Regex("""<object id="(\d+)"><metadata key="extruder" value="(\d+)"/></object>""").findAll(xml).toList().also { all -> assertEquals(all.indices.map { "${it + 1}" }, all.map { it.groupValues[1] }) }.map { it.groupValues[2].toInt() }
    }

    private fun studio(printer: String = x1c, block: suspend Studio.() -> Unit) = runBlocking {
        val s = Studio(host, this); s.load(printer, preferRequested = true).join()
        assertEquals(printer, s.printer?.name)
        repeat(2) { s.addSample("cube $it", Shapes.box(10f, 10f, 10f)) }
        s.block()
    }
    private suspend fun Studio.sliced(): SliceState { slice(); while (state is SliceState.Running) yield(); return state }
    private fun Studio.choice(name: String) = filamentChoices.first { name in it.name }

    @Test fun oneFilamentIsSlicedAsBefore() = studio {
        val job = job()!!
        assertNull(job.filamentColors); assertNull(job.filamentMap)
        assertTrue(extruders(job).isEmpty())
        val request = Json.parseToJsonElement(job.pluginRequest()).jsonObject
        assertFalse("filament_colors" in request || "filament_map" in request, "a plugin that doesn't know several filaments takes it")
        assertFalse(job.arguments().any { "filament-" in it })
    }

    @Test fun eachObjectPrintsWithTheFilamentChosenForIt() = studio {
        setFilament(1, choice("PETG"), "#112233"); setFilament(2, choice("PLA"), "#FFFFFFFF")
        chooseFilament(scene.objects[1].id, 2)
        val job = job()!!
        assertEquals(listOf(1, 3), extruders(job))
        assertEquals(listOf("#00AE42", "#112233", "#FFFFFF"), job.filamentColors) // without the opacity
        assertEquals(3, job.filaments.size); assertNull(job.filamentMap)
        val request = Json.parseToJsonElement(job.pluginRequest()).jsonObject
        assertEquals(listOf("#00AE42", "#112233", "#FFFFFF"), request.getValue("filament_colors").jsonArray.map { it.jsonPrimitive.content })
        assertFalse("filament_map" in request)
        assertEquals(listOf("--filament-colour", "#00AE42;#112233;#FFFFFF"), job.arguments().dropWhile { it != "--filament-colour" }.take(2))
        // The print takes the filaments the file lists, with their numbers.
        val done = assertIs<SliceState.Done>(sliced())
        assertEquals(listOf(SlicedFilament(1, null), SlicedFilament(3, null)), done.filaments)
        assertEquals(listOf("1", "3"), usedFilaments(done.filaments!!.map { it.id }).map { it["id"] })
        // A slot or an object that isn't there changes nothing.
        chooseFilament(scene.objects[0].id, 3); chooseFilament(scene.objects[0].id, -1); chooseFilament(99, 1)
        assertEquals(listOf(0, 2), scene.objects.map { it.filament }); assertIs<SliceState.Done>(state)
        chooseFilament(scene.objects[0].id, 1)
        assertIs<SliceState.Idle>(state)
    }

    @Test fun aNewColourOfOneOfSeveralFilamentsNeedsANewSlice() = studio {
        assertIs<SliceState.Done>(sliced())
        setColor(0, "#ABCDEF"); assertIs<SliceState.Done>(state) // a single filament is never changed for another
        setFilament(1, choice("PLA"), "#112233"); chooseFilament(scene.objects[1].id, 1)
        assertIs<SliceState.Done>(sliced())
        setColor(1, "#112233"); assertIs<SliceState.Done>(state)
        chooseFilament(scene.objects[1].id, 1); assertIs<SliceState.Done>(state, "it has that one already")
        setColor(1, "#FFFFFF"); assertIs<SliceState.Idle>(state)
        setColor(1, "white"); assertEquals("#808080", job()!!.filamentColors!![1], "the slicer only takes #RRGGBB")
    }

    @Test fun removingAFilamentMovesTheSettingsThatNameOneByNumber() = studio {
        setFilament(1, choice("PETG")); setFilament(2, choice("PLA"))
        chooseFilament(scene.objects[1].id, 2)
        set("support_filament", Setting.One("2")); set("support_interface_filament", Setting.One("3")); set("wipe_tower_filament", Setting.One("1")); set("wall_loops", Setting.One("3"))
        removeFilament(1)
        assertEquals(mapOf("support_interface_filament" to Setting.One("2"), "wipe_tower_filament" to Setting.One("1"), "wall_loops" to Setting.One("3")), overrides.toMap())
        assertEquals(listOf(0, 1), scene.objects.map { it.filament })
    }

    @Test fun aSliceWithoutAnObjectsFilamentIsRefused() = studio {
        setFilament(1, choice("PLA"), "#112233"); chooseFilament(scene.objects[1].id, 1)
        for (wrong in listOf(listOf(1), listOf(1, 2, 3), emptyList())) {
            listed = wrong
            val failed = assertIs<SliceState.Failed>(sliced(), "$wrong")
            assertTrue(failed.pluginUpdate && failed.message.startsWith("The slicer didn't use the filaments this plate asks for"), failed.message)
        }
        listed = listOf(1, 2)
        assertIs<SliceState.Done>(sliced())
    }

    @Test fun anOldPluginThatRefusesSeveralFilamentsAsksForItsUpdate() = studio {
        fail = "Unsupported editor job field."
        assertEquals(SliceState.Failed("Unsupported editor job field."), sliced())
        setFilament(1, choice("PLA"), "#112233")
        assertEquals(SliceState.Failed(Studio.OLD_PLUGIN_FILAMENTS, pluginUpdate = true), sliced())
    }

    @Test fun hotAndCoolFilamentsAreNotPrintedTogether() = studio {
        setFilament(1, choice("ABS"), "#112233")
        assertNull(filamentProblem(), "nothing prints with it")
        chooseFilament(scene.objects[1].id, 1)
        val failed = assertIs<SliceState.Failed>(sliced())
        assertTrue(failed.message.startsWith("ABS and PLA can't be printed on one plate"), failed.message)
        assertTrue(jobs.isEmpty())
        chooseFilament(scene.objects[0].id, 1)
        assertIs<SliceState.Done>(sliced())
        set("wipe_tower_filament", Setting.One("9")); assertNull(filamentProblem(), "a filament that isn't there"); reset("wipe_tower_filament")
        // Bambu Studio's "filament for features" settings print with the other one too.
        for (key in listOf("wall_filament", "sparse_infill_filament", "solid_infill_filament")) {
            set(key, Setting.One("1")); assertIs<SliceState.Failed>(sliced(), key); reset(key)
            set(key, Setting.One("0")); assertNull(filamentProblem(), "0 is the object's own"); reset(key)
        }
        // Only the supports in the other one is the same mix.
        set("enable_support", Setting.One("1")); set("support_interface_filament", Setting.One("1"))
        assertIs<SliceState.Failed>(sliced())
        // PLA and PETG only support each other badly: Bambu Studio allows them.
        setFilament(1, choice("PETG"), "#112233")
        assertIs<SliceState.Done>(sliced())
    }

    /** OrcaSlicer compares the filaments' temperatures itself, so Studio leaves the refusal to it. */
    @Test fun orcaDecidesItselfWhatGoesTogether() {
        engineId = "orca"
        studio {
            setFilament(1, choice("ABS"), "#112233"); chooseFilament(scene.objects[1].id, 1)
            assertNull(filamentProblem())
            assertIs<SliceState.Done>(sliced())
        }
    }

    // ---------- Two nozzles ----------

    private fun spool(tray: Int, nozzle: String?) = SpoolSource("S1", tray, "PLA", 0xFF112233, "GFA00", nozzle)

    @Test fun twoNozzlesGetTheFilamentsTheirAmsHolds() = studio(x2d) {
        assertTrue(twoNozzles)
        setFilament(0, choice("PLA"), "#112233", spool(0, "right"))
        assertNull(job()!!.filamentMap, "one filament goes as before")
        setFilament(1, choice("PETG"), "#FFFFFF")
        assertEquals(listOf(2, 2), job()!!.filamentMap, "the other one goes where the known one is")
        setFilament(1, choice("PLA"), "#112233", spool(4, "left"))
        val job = job()!!
        assertEquals(listOf(2, 1), job.filamentMap)
        assertEquals(listOf("--filament-map-mode", "Manual", "--filament-map", "2,1"), job.arguments().dropWhile { it != "--filament-map-mode" }.take(4))
        assertEquals("""["2","1"]""", Json.parseToJsonElement(job.pluginRequest()).jsonObject.getValue("filament_map").toString(), "the plugin refuses numbers")
        chooseNozzle(1, "right"); assertEquals(listOf(2, 2), job()!!.filamentMap)
        chooseNozzle(1, null); assertEquals(listOf(2, 1), job()!!.filamentMap)
        // Another spool brings its own nozzle; the same slot in another profile keeps the chosen one.
        chooseNozzle(1, "right"); setFilament(1, choice("PLA"), "#112233", spool(5, "left")); assertEquals(listOf(2, 1), job()!!.filamentMap)
        chooseNozzle(1, "right"); setFilament(1, choice("PETG"), "#112233"); assertEquals(listOf(2, 2), job()!!.filamentMap)
        // A removed slot takes its nozzle with it.
        chooseNozzle(0, "left"); removeFilament(0)
        assertEquals("right", chosenNozzle(0)); assertNull(chosenNozzle(1))
        // The spools of the slots before a removed one stay theirs.
        setFilament(0, choice("PLA"), "#112233", spool(0, "right")); setFilament(1, choice("PLA"), "#FFFFFF", spool(4, "left")); setFilament(2, choice("PLA"), "#FFFFFF", spool(5, "left"))
        removeFilament(1)
        assertEquals(listOf(0, 5), listOf(spoolOf(0)?.tray, spoolOf(1)?.tray))
        removeFilament(1); setFilament(0, choice("PETG"), "#112233")
        // Unknown for all: the slicer chooses.
        chooseNozzle(0, null); setFilament(1, choice("PLA"), "#FFFFFF", spool(0, null))
        assertNull(job()!!.filamentMap)
    }

    @Test fun anotherColourKeepsTheNozzleOfTheSpoolItWasPickedFrom() = studio(x2d) {
        setFilament(0, choice("PLA"), "#112233", spool(0, "left")); setFilament(1, choice("PLA"), "#112233", spool(4, "right"))
        setColor(1, "#112233"); assertNull(chosenNozzle(1), "the same colour is still that spool")
        setColor(1, "#FFFFFF")
        assertNull(spoolOf(1)); assertEquals(listOf(1, 2), job()!!.filamentMap)
        // A side the user chose stays theirs.
        chooseNozzle(0, "right"); setColor(0, "#FFFFFF"); assertEquals("right", chosenNozzle(0))
    }

    @Test fun theSlicedFileSaysWhichNozzleEachFilamentIsFor() = studio(x2d) {
        setFilament(1, choice("PLA"), "#112233"); chooseFilament(scene.objects[1].id, 1)
        maps = "2 1"
        assertEquals(listOf(SlicedFilament(1, "right"), SlicedFilament(2, "left")), assertIs<SliceState.Done>(sliced()).filaments)
        assertNull(slicedFilaments(emptyMap()))
        fun read(xml: String) = slicedFilaments(mapOf("Metadata/slice_info.config" to xml.encodeToByteArray()))
        assertNull(read("<config><layer_filament_list filament_list=\"0\"/></config>"))
        assertEquals(listOf(SlicedFilament(3, null)), read("""<config><metadata key="nozzle_diameters" value="0.4,0.4"/><metadata key="filament_maps" value="1 1"/><filament id="3" type="PLA"/></config>"""))
    }

    @Test fun beforeThePrintersLoadThereIsNothingToMap() = runBlocking {
        val s = Studio(host, this)
        assertFalse(s.twoNozzles); assertNull(s.filamentProblem())
    }

    @Test fun aOneNozzlePrinterGetsNoNozzles() = studio {
        assertFalse(twoNozzles)
        setFilament(0, choice("PLA"), "#112233", spool(0, "right")); setFilament(1, choice("PLA"), "#112233", spool(1, "left"))
        assertNull(job()!!.filamentMap)
    }

    @Test fun anotherPrinterKeepsTheFilamentsNumbers() = studio {
        setFilament(1, choice("PETG"), "#112233"); setFilament(2, choice("ABS"), "#445566", spool(3, null))
        chooseFilament(scene.objects[1].id, 1); assertEquals(3, spoolOf(2)?.tray)
        choosePrinter(printers.flatMap { it.nozzles }.first { it.name == mini })
        // The A1 mini has no Bambu PETG here and no ABS at all.
        assertEquals(listOf("Bambu PLA Basic @BBL X1C", "Generic PETG @BBL A1M", "Bambu PLA Basic @BBL X1C"), filaments.map { it.first.name })
        assertEquals(listOf("#00AE42", "#112233", "#445566"), filaments.map { it.second })
        assertEquals(listOf(0, 1), scene.objects.map { it.filament })
        assertNull(spoolOf(2), "a slot that became PLA doesn't print from the ABS spool")
    }

    @Test fun aPrinterWithoutADefaultFilamentStillKeepsTheSlots() {
        val bare = "Bambu Lab A2 0.4 nozzle"
        profiles["profiles/BBL.json"] = profiles.getValue("profiles/BBL.json").replace("""{"name":"$mini"""", """{"name":"$bare","sub_path":"machine/bare.json"},{"name":"$mini"""")
        profiles["profiles/BBL/machine/bare.json"] = """{"type":"machine","name":"$bare","instantiation":"true","printer_model":"Bambu Lab A2","nozzle_diameter":["0.4"],"printable_height":"256"}"""
        profiles["profiles/BBL/filament/gpetg.json"] = profiles.getValue("profiles/BBL/filament/gpetg.json").replace("[\"$mini\"]", "[\"$bare\"]")
        studio {
            setFilament(1, choice("ABS"), "#112233")
            choosePrinter(printers.flatMap { it.nozzles }.first { it.name == bare })
            assertEquals(listOf("Generic PETG @BBL A1M", "Generic PETG @BBL A1M"), filaments.map { it.first.name })
        }
    }

    @Test fun aJobRefusesColoursAndNozzlesThatDontFitItsFilaments() {
        fun job(colors: List<String>?, map: List<Int>?) = SliceJob(byteArrayOf(1), "p", "q", listOf("a", "b"), filamentColors = colors, filamentMap = map)
        val good = job(listOf("#112233", "#AABBcc"), listOf(1, 2))
        assertEquals(good, job(listOf("#112233", "#AABBcc"), listOf(1, 2)))
        assertFalse(good == job(listOf("#112233", "#AABBcd"), listOf(1, 2)) || good == job(listOf("#112233", "#AABBcc"), listOf(2, 2)) || good == good.copy(nozzleVolumeTypes = listOf("Standard", "Standard")))
        for (bad in listOf(listOf("#112233"), listOf("#112233", "red"), listOf("#112233", "#1122334"), listOf("#112233", "#112233;"))) assertFailsWith<IllegalArgumentException> { job(bad, null) }
        for (bad in listOf(listOf(1), listOf(0, 1), listOf(1, 3))) assertFailsWith<IllegalArgumentException> { job(null, bad) }
    }
}

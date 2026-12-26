// SPDX-License-Identifier: MIT
// Copyright (c) Giancarlo Cammelli
package io.github.gccammelli.pandy.studio.studio

import io.github.gccammelli.pandy.studio.Platform
import io.github.gccammelli.pandy.studio.io.Zip
import io.github.gccammelli.pandy.studio.model.Shapes
import io.github.gccammelli.pandy.studio.slicer.Setting
import io.github.gccammelli.pandy.studio.slicer.EngineChoice
import io.github.gccammelli.pandy.studio.slicer.EngineInfo
import io.github.gccammelli.pandy.studio.slicer.SliceJob
import io.github.gccammelli.pandy.studio.slicer.SliceOutcome
import io.github.gccammelli.pandy.studio.slicer.SliceRun
import io.github.gccammelli.pandy.studio.slicer.pluginRequest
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

/** Studio slices for the connected printer's nozzle flow types (issue #142: an X2D with High Flow nozzles). */
class StudioNozzleFlowTest {
    private val x2d = "Bambu Lab X2D 0.4 nozzle"
    private val x1c = "Bambu Lab X1 Carbon 0.4 nozzle"
    private val h2s = "Bambu Lab H2S 0.4 nozzle"
    /** A two-extruder profile whose variant and extruder lists cover only the left one. */
    private val short = "Bambu Lab X2D short 0.4 nozzle"
    private val profiles = studioTestProfiles.toMutableMap().apply {
        put("profiles/BBL.json", getValue("profiles/BBL.json").replace("""{"name":"Bambu Lab A1 mini 0.4 nozzle","sub_path":"machine/a1m.json"}""",
            """{"name":"Bambu Lab A1 mini 0.4 nozzle","sub_path":"machine/a1m.json"},{"name":"$x2d","sub_path":"machine/x2d.json"},""" +
                """{"name":"$h2s","sub_path":"machine/h2s.json"},{"name":"$short","sub_path":"machine/short.json"}"""))
        put("profiles/BBL/machine/h2s.json", """{"type":"machine","name":"$h2s","instantiation":"true","printer_model":"Bambu Lab H2S","nozzle_diameter":["0.4"],
            "extruder_variant_list":"Direct Drive Standard,Direct Drive High Flow","default_filament_profile":["Bambu PLA Basic @BBL X1C"],"printable_height":"325"}""")
        put("profiles/BBL/machine/short.json", """{"type":"machine","name":"$short","instantiation":"true","printer_model":"Bambu Lab X2D","nozzle_diameter":["0.4","0.4"],
            "extruder_type":["Direct Drive"],"extruder_variant_list":["Direct Drive Standard,Direct Drive High Flow"],
            "default_filament_profile":["Bambu PLA Basic @BBL X1C"],"printable_height":"325"}""")
        put("profiles/BBL/machine/x2d.json", """{"type":"machine","name":"$x2d","instantiation":"true","printer_model":"Bambu Lab X2D","nozzle_diameter":["0.4","0.4"],
            "extruder_type":["Direct Drive","Bowden"],"extruder_variant_list":["Direct Drive Standard,Direct Drive High Flow,Direct Drive E3D High Flow","Bowden Standard,Bowden High Flow"],
            "default_filament_profile":["Bambu PLA Basic @BBL X1C"],"printable_height":"325"}""")
        for (f in listOf("profiles/BBL/process/std.json", "profiles/BBL/filament/pla.json"))
            put(f, getValue(f).replace("\"Bambu Lab A1 mini 0.4 nozzle\"]", "\"Bambu Lab A1 mini 0.4 nozzle\",\"$x2d\",\"$h2s\",\"$short\"]"))
    }
    private val gcode = "; total layer number: 1\nM83\n; CHANGE_LAYER\n; Z_HEIGHT: 0.2\n; FEATURE: Outer wall\nG1 X1 Y0 Z0.2 E0.5\n"
    private val jobs = mutableListOf<SliceJob>()
    private var fail: String? = null
    /** A plugin that takes the field but slices for Standard nozzles anyway. */
    private var ignoreTypes = false
    private var noGcode = false
    private var failWithoutMessage = false
    private val host = object : Platform by StudioTestHost(profiles) {
        override suspend fun slice(job: SliceJob, onLog: (String) -> Unit): SliceRun {
            jobs += job
            fail?.let { throw IllegalStateException(it) }
            if (failWithoutMessage) throw IllegalStateException()
            val numbers = mapOf("Standard" to 0, "High Flow" to 1, "TPU High Flow" to 3, "E3D High Flow" to 5)
            val types = job.nozzleVolumeTypes?.takeUnless { ignoreTypes } ?: listOf("Standard", "Standard")
            val info = """<config><plate><metadata key="index" value="1"/><metadata key="nozzle_volume_type" value="${types.joinToString(" ") { numbers.getValue(it).toString() }}"/></plate></config>"""
            val gcodeFile = if (noGcode) emptyList() else listOf("Metadata/plate_1.gcode" to gcode.encodeToByteArray())
            return SliceRun(SliceOutcome(0, "Success."), 0, Zip.write(gcodeFile + ("Metadata/slice_info.config" to info.encodeToByteArray())), 1, emptyList(), null)
        }
    }

    private fun studio(printer: String = x2d, block: suspend Studio.() -> Unit) = runBlocking {
        val s = Studio(host, this); s.load(printer, preferRequested = true).join()
        assertEquals(printer, s.printer?.name)
        s.addSample("cube", Shapes.box(10f, 10f, 10f))
        s.block()
    }

    private suspend fun Studio.sliced(): SliceState { slice(); while (state is SliceState.Running) yield(); return state }

    @Test fun aPlateForTheConnectedPrinterIsSlicedForItsHighFlowNozzles() = studio {
        setConnectedNozzles(x2d, listOf("High Flow", "Standard"))
        assertEquals(listOf("High Flow", "Standard"), job()!!.nozzleVolumeTypes)
        val done = assertIs<SliceState.Done>(sliced())
        assertEquals(listOf("High Flow", "Standard"), done.nozzleVolumeTypes)
        assertEquals(listOf("High Flow", "Standard"), jobs.single().nozzleVolumeTypes)
        val request = Json.parseToJsonElement(jobs.single().pluginRequest()).jsonObject
        assertEquals(listOf("High Flow", "Standard"), request.getValue("nozzle_volume_type").jsonArray.map { it.jsonPrimitive.content })
        assertEquals(listOf("--load-settings", "machine.json;process.json", "--load-filaments", "filament1.json", "--nozzle-volume-type",
            "High Flow,Standard", "--arrange", "0", "--slice", "0", "--export-3mf", "out.gcode.3mf", "model.3mf"), jobs.single().arguments())
    }

    @Test fun standardOrUnknownNozzlesSendTheJobAsBefore() = studio {
        for (types in listOf(null, listOf("Standard", "Standard"))) {
            setConnectedNozzles(x2d, types)
            val job = job()!!
            assertNull(job.nozzleVolumeTypes, "$types")
            assertFalse("nozzle_volume_type" in Json.parseToJsonElement(job.pluginRequest()).jsonObject, "an old plugin takes it")
            assertEquals(SliceJob(job.model3mf, job.printer, job.process, job.filaments, job.processOverrides, job.filamentOverrides, job.printerIncludes).arguments(), job.arguments())
        }
        setConnectedNozzles(null, null)
        assertNull(job()!!.nozzleVolumeTypes)
    }

    @Test fun anotherPrinterThanTheConnectedOneIsSlicedForStandardNozzles() = studio(x1c) {
        setConnectedNozzles(x2d, listOf("High Flow", "High Flow"))
        assertNull(job()!!.nozzleVolumeTypes)
        // A list that doesn't fit the printer's extruders is never sent.
        setConnectedNozzles(x1c, listOf("High Flow", "High Flow"))
        assertNull(job()!!.nozzleVolumeTypes)
        setConnectedNozzles(x1c, listOf("High Flow"))
        assertEquals(listOf("High Flow"), job()!!.nozzleVolumeTypes)
    }

    @Test fun newNozzlesMakeTheSliceStaleButAPrinterThatStopsReportingDoesNot() = studio {
        setConnectedNozzles(x2d, listOf("High Flow", "High Flow"), "A")
        assertIs<SliceState.Done>(sliced())
        setConnectedNozzles(x2d, null, "A") // offline: the last nozzles stay
        assertIs<SliceState.Done>(state)
        assertEquals(listOf("High Flow", "High Flow"), nozzleVolumeTypes())
        setConnectedNozzles(null, listOf("High Flow", null), "A") // nozzle size and one type unreported: still the same
        assertIs<SliceState.Done>(state)
        setConnectedNozzles(x2d, listOf("High Flow", "High Flow"), "A")
        assertIs<SliceState.Done>(state)
        // One nozzle reports a change while the other is quiet: that change counts.
        setConnectedNozzles(x2d, listOf("Standard", null), "A")
        assertEquals(SliceState.Idle, state)
        assertEquals(listOf("Standard", "High Flow"), nozzleVolumeTypes(), "the new Standard, and the High Flow the other said before")
        assertEquals(listOf("--nozzle-volume-type", "Standard,High Flow"), job()!!.arguments().let { it.subList(4, 6) })
        // A Standard reading counts even while the sizes are quiet (the app then passes Standard, not null).
        setConnectedNozzles(x2d, listOf("High Flow", "High Flow"), "A")
        assertIs<SliceState.Done>(sliced())
        setConnectedNozzles(x2d, listOf("Standard", null), "A")
        assertEquals(SliceState.Idle, state)
        // A 0.2 mm nozzle whose size goes quiet: unknown flow, so the Standard slice stays.
        setConnectedNozzles(x2d, listOf("Standard", "Standard"), "A")
        assertIs<SliceState.Done>(sliced())
        setConnectedNozzles(x2d, listOf(null, "Standard"), "A")
        assertIs<SliceState.Done>(state)
        setConnectedNozzles(x2d, listOf("Standard", "Standard"), "A")
        assertIs<SliceState.Done>(state)
        // Without a serial nothing is kept.
        setConnectedNozzles(x2d, listOf("High Flow", "High Flow"))
        setConnectedNozzles(x2d, null)
        assertNull(nozzleVolumeTypes())
        setConnectedNozzles(null, null, "B")
        assertNull(nozzleVolumeTypes())
    }

    @Test fun eachNozzleOffersItsProfilesTypesAndTheChoiceIsSliced() = studio {
        assertEquals(listOf(listOf("Standard", "High Flow", "E3D High Flow"), listOf("Standard", "High Flow")), nozzleFlowOptions())
        assertEquals(listOf("Standard", "Standard"), nozzleFlow())
        assertNull(nozzleMismatch(), "no printer connected")
        chooseNozzleFlow(1, "High Flow")
        assertEquals(listOf("Standard", "High Flow"), job()!!.nozzleVolumeTypes)
        val done = assertIs<SliceState.Done>(sliced())
        assertEquals(listOf("Standard", "High Flow"), done.nozzleVolumeTypes)
        chooseNozzleFlow(1, "High Flow") // the same again: the slice stays
        chooseNozzleFlow(1, "E3D High Flow"); chooseNozzleFlow(2, "High Flow") // not offered: ignored
        assertIs<SliceState.Done>(state)
        chooseNozzleFlow(1, "Standard")
        assertEquals(SliceState.Idle, state)
        assertNull(job()!!.nozzleVolumeTypes, "Standard everywhere: the job as before")
    }

    @Test fun aChosenTypeWinsOverTheConnectedPrintersUntilThatChanges() = studio {
        setConnectedNozzles(x2d, listOf("High Flow", "High Flow"), "A")
        assertNull(nozzleMismatch())
        chooseNozzleFlow(0, "Standard"); chooseNozzleFlow(1, "Standard")
        assertNull(nozzleVolumeTypes())
        assertEquals("0.4 mm, High Flow", nozzleMismatch())
        setConnectedNozzles(x2d, null, "A"); setConnectedNozzles(x2d, listOf("High Flow", "High Flow"), "A") // offline and back
        assertEquals(listOf("Standard", "Standard"), nozzleFlow(), "the same nozzles: the choice stays")
        setConnectedNozzles(x2d, listOf("High Flow", "Standard"), "A") // a nozzle was swapped
        assertEquals(listOf("High Flow", "Standard"), nozzleVolumeTypes())
        assertNull(nozzleMismatch())
        chooseNozzleFlow(1, "High Flow")
        chooseModel(printers.first { it.displayName == "X1 Carbon" }); assertNull(nozzleMismatch(), "another printer altogether")
        chooseModel(printers.first { it.displayName == "X2D" })
        assertEquals(listOf("High Flow", "Standard"), nozzleVolumeTypes(), "another printer forgets the choice")
    }

    @Test fun aTypeChosenBeforeThePrinterReportsItsNozzlesStays() = studio {
        setConnectedNozzles(x1c, listOf("High Flow"), "X")
        chooseNozzleFlow(0, "E3D High Flow") // for a printer that isn't the connected one
        setConnectedNozzles(x1c, listOf("Standard"), "X")
        assertEquals(listOf("E3D High Flow", "Standard"), nozzleVolumeTypes(), "the connected printer's nozzles have nothing to do with it")
        setConnectedNozzles(null, null, "A")
        setConnectedNozzles(x2d, null, "A")
        setConnectedNozzles(x2d, listOf("Standard", "Standard"), "A")
        assertEquals(listOf("E3D High Flow", "Standard"), nozzleVolumeTypes(), "its first report isn't a change")
        assertEquals("0.4 mm, Standard", nozzleMismatch())
        setConnectedNozzles(x2d, listOf("Standard", "High Flow"), "A")
        assertEquals(listOf("Standard", "High Flow"), nozzleVolumeTypes(), "a nozzle was swapped")
        // Chosen while C was connected but hadn't said: that stays for C, and isn't a choice for B.
        setConnectedNozzles(x2d, null, "C")
        chooseNozzleFlow(0, "High Flow")
        setConnectedNozzles(x2d, listOf("Standard", "Standard"), "C")
        assertEquals(listOf("High Flow", "Standard"), nozzleVolumeTypes())
        setConnectedNozzles(x2d, listOf("Standard", "Standard"), "B")
        assertNull(nozzleVolumeTypes())
    }

    @Test fun aChosenTypeEndsWhenThePrinterGetsNozzlesOfAnotherSize() = studio {
        setConnectedNozzles(x2d, listOf("Standard", "Standard"), "A")
        chooseNozzleFlow(0, "E3D High Flow")
        setConnectedNozzles(x2d.replace("0.4", "0.6"), listOf("Standard", "Standard"), "A")
        assertNull(nozzleVolumeTypes(), "chosen for nozzles it no longer has")
        assertEquals("0.6 mm, Standard", nozzleMismatch(), "also when the engine has no profile for that size")
        setConnectedNozzles(x2d, listOf("Standard", "Standard"), "A")
        assertNull(nozzleVolumeTypes())
        assertNull(nozzleMismatch())
    }

    @Test fun aTypeChosenBeforeThePrinterReportsAnythingIsForTheFirstOneWithThatPreset() = studio {
        chooseNozzleFlow(0, "High Flow")
        setConnectedNozzles(x2d, null, "A") // its size, but not its flow types yet
        setConnectedNozzles(x2d.replace("0.4", "0.6"), null, "A")
        assertNull(nozzleVolumeTypes(), "nozzles of another size")
        setConnectedNozzles(null, null, "none")
        chooseNozzleFlow(0, "High Flow")
        setConnectedNozzles(x2d, null, "A")
        setConnectedNozzles(x2d, listOf("Standard", "Standard"), "B")
        assertNull(nozzleVolumeTypes(), "another X2D")
        setConnectedNozzles(null, null, "none")
        chooseNozzleFlow(0, "High Flow")
        setConnectedNozzles(x2d, null, "A")
        assertEquals(listOf("High Flow", "Standard"), nozzleVolumeTypes())
        setConnectedNozzles(x2d, null, "B")
        assertNull(nozzleVolumeTypes(), "another X2D, before it says its flow types")
    }

    @Test fun oneNozzlesChangeEndsTheChoiceWhileTheOtherHasNotSaid() = studio {
        setConnectedNozzles(x2d, listOf("High Flow", null), "A")
        assertEquals("0.4 mm, High Flow left", nozzleMismatch(), "the plate is still for Standard nozzles")
        chooseNozzleFlow(0, "High Flow")
        assertNull(nozzleMismatch())
        chooseNozzleFlow(0, "E3D High Flow")
        assertEquals("0.4 mm, High Flow left", nozzleMismatch())
        assertIs<SliceState.Done>(sliced())
        // Quiet, the same again, and the other nozzle's first report: no nozzle changed.
        setConnectedNozzles(x2d, null, "A")
        setConnectedNozzles(x2d, listOf("High Flow", null), "A")
        setConnectedNozzles(x2d, listOf(null, "Standard"), "A")
        assertEquals(listOf("E3D High Flow", "Standard"), nozzleVolumeTypes())
        assertIs<SliceState.Done>(state)
        setConnectedNozzles(null, null, "A2")
        setConnectedNozzles(x2d, listOf(null, "High Flow"), "B")
        chooseNozzleFlow(0, "E3D High Flow")
        assertIs<SliceState.Done>(sliced())
        // Another printer shown meanwhile doesn't make Pandy forget what B said.
        setConnectedNozzles(x1c, listOf("Standard"), "X")
        setConnectedNozzles(x2d, listOf("Standard", null), "B")
        assertEquals(listOf("E3D High Flow", "Standard"), nozzleVolumeTypes(), "the left nozzle's first report")
        assertIs<SliceState.Done>(state)
        setConnectedNozzles(x2d, listOf(null, "Standard"), "B")
        assertNull(nozzleVolumeTypes(), "the right nozzle was swapped")
        assertEquals(SliceState.Idle, state)
        assertNull(nozzleMismatch())
    }

    @Test fun aTypeChosenForNozzlesStillToBeFittedStaysWhenTheyAre() = studio {
        setConnectedNozzles(x2d.replace("0.4", "0.6"), listOf("Standard", "Standard"), "A")
        chooseNozzleFlow(0, "E3D High Flow") // for the 0.4 mm preset
        setConnectedNozzles(x2d.replace("0.4", "0.6"), listOf("High Flow", "Standard"), "A")
        assertEquals(listOf("E3D High Flow", "Standard"), nozzleVolumeTypes())
        setConnectedNozzles(x2d, listOf("Standard", "Standard"), "A")
        assertEquals(listOf("E3D High Flow", "Standard"), nozzleVolumeTypes())
        assertEquals("0.4 mm, Standard", nozzleMismatch(), "it says what the printer reports")
        setConnectedNozzles(x2d, listOf("High Flow", "Standard"), "A")
        assertEquals(listOf("High Flow", "Standard"), nozzleVolumeTypes(), "changed again since")
    }

    @Test fun aChosenTypeStaysWhilePandyShowsAnotherPrinter() = studio {
        setConnectedNozzles(x2d, listOf("Standard", "Standard"), "A")
        chooseNozzleFlow(0, "E3D High Flow")
        setConnectedNozzles(x1c, listOf("High Flow"), "B")
        setConnectedNozzles(x2d, null, "A")
        setConnectedNozzles(x2d, listOf("Standard", "Standard"), "A")
        assertEquals(listOf("E3D High Flow", "Standard"), nozzleVolumeTypes(), "the same printer with the same nozzles")
        setConnectedNozzles(x2d, listOf("Standard", "Standard"), "C")
        assertNull(nozzleVolumeTypes(), "another X2D")
    }

    @Test fun anotherEngineKeepsTheChoiceOnlyIfItsProfileHasTheType() = runBlocking {
        fun host(id: String): Platform = object : Platform by StudioTestHost(if (id == "orca") profiles.mapValues { it.value.replace(",Direct Drive E3D High Flow", "") } else profiles) {
            override suspend fun engineInfo() = EngineInfo("version", "hash", id, id, id)
            override suspend fun engines() = listOf("bambu", "orca").map { EngineChoice(it, it, "version") }
            override fun forEngine(id: String) = host(id)
        }
        val s = Studio(host("bambu"), this); s.load(x2d, preferRequested = true).join()
        s.chooseNozzleFlow(0, "High Flow")
        s.chooseEngine("orca")!!.join()
        assertEquals(listOf("High Flow", "Standard"), s.nozzleFlow(), "both engines have it")
        s.chooseEngine("bambu")!!.join()
        s.chooseNozzleFlow(0, "E3D High Flow")
        s.chooseEngine("orca")!!.join()
        assertEquals(listOf("Standard", "Standard"), s.nozzleFlow())
        assertNull(s.nozzleProblem())
    }

    @Test fun beforeTheProfilesLoadThereIsNothingToChoose() = runBlocking {
        val s = Studio(host, this)
        s.setConnectedNozzles(x2d, listOf("High Flow", "Standard"), "A")
        assertNull(s.model); assertEquals(emptyList(), s.nozzleFlowOptions()); assertEquals(emptyList(), s.nozzleFlow())
        s.chooseNozzleFlow(0, "High Flow")
        assertNull(s.nozzleVolumeTypes()); assertNull(s.nozzleMismatch())
        assertTrue(s.connectedSupported, "not known yet, so nothing is said")
    }

    @Test fun choosingTheSamePrinterOrNozzleAgainKeepsTheSlice() = studio {
        assertIs<SliceState.Done>(sliced())
        chooseModel(model!!); chooseNozzle(printer!!)
        chooseNozzleFlow(2, "High Flow"); chooseNozzleFlow(-1, "High Flow") // there are no such nozzles
        assertIs<SliceState.Done>(state)
    }

    @Test fun aConnectedPrinterThatDoesNotSayItsFlowIsComparedBySizeOnly() = studio(short) {
        assertEquals(listOf(listOf("Standard", "High Flow"), listOf("Standard")), nozzleFlowOptions(), "a profile that lists only the left extruder")
        setConnectedNozzles(short, null, "A")
        assertNull(nozzleMismatch())
        setConnectedNozzles(short.replace("0.4", "0.6"), null, "A")
        assertEquals("0.6 mm", nozzleMismatch())
        setConnectedNozzles(x2d, null, "B")
        chooseModel(printers.first { it.displayName == "H2S" })
        assertNull(nozzleMismatch())
        assertEquals(listOf(listOf("Standard", "High Flow")), nozzleFlowOptions(), "a profile that doesn't name the extruder's kind")
        chooseModel(printers.first { it.displayName == "X2D" })
        assertEquals(x2d, printer!!.name, "the connected printer's own nozzle")
    }

    @Test fun flowTypesAreOfferedOnlyWherePandyCanCheckThem() {
        val profile = listOf(listOf("Standard", "High Flow"))
        assertEquals(profile, io.github.gccammelli.pandy.nozzleFlowOptions("X1 Carbon", "0.4", profile))
        for ((model, size) in listOf("X1 Carbon" to "0.2", "X1E" to "0.4", "H2C" to "0.4", "H3C" to "0.4", "P3C" to "0.4", "X1 Carbon" to null))
            assertEquals(listOf(listOf("Standard")), io.github.gccammelli.pandy.nozzleFlowOptions(model, size, profile), "$model $size")
        assertEquals(listOf(listOf("Standard")), io.github.gccammelli.pandy.nozzleFlowOptions("A1", "0.4", listOf(emptyList())), "a profile without variants")
    }

    @Test fun aNozzleTheProfileHasNoSettingsForIsRefusedBeforeSlicing() = studio {
        setConnectedNozzles(x2d, listOf("Standard", "E3D High Flow")) // the right extruder's list has no E3D variant
        assertEquals(SliceState.Failed("X2D 0.4 nozzle has no slicer settings for an E3D High Flow nozzle (the right nozzle the printer reports). " +
            "Fit a nozzle the profile supports."), sliced())
        assertTrue(jobs.isEmpty())
        setConnectedNozzles(x2d, listOf("E3D High Flow", "Standard"))
        assertNull(nozzleProblem())
        assertIs<SliceState.Done>(sliced())
    }

    @Test fun theSlicedFileIsCheckedNotJustTheRequest() = studio {
        setConnectedNozzles(x2d, listOf("High Flow", "High Flow"))
        ignoreTypes = true
        assertEquals(SliceState.Failed("The slicer didn't slice this plate for your printer's High Flow nozzles. Update the Pandy slicer plugin and slice again.", pluginUpdate = true), sliced())
        ignoreTypes = false
        assertEquals(listOf("High Flow", "High Flow"), assertIs<SliceState.Done>(sliced()).nozzleVolumeTypes)
        assertEquals(listOf("High Flow", "Standard"), io.github.gccammelli.pandy.studio.slicer.slicedNozzleVolumeTypes(mapOf("Metadata/slice_info.config" to
            """<metadata key="nozzle_volume_type" value="1 0"/>""".encodeToByteArray())))
        assertEquals(listOf("TPU High Flow", "7"), io.github.gccammelli.pandy.studio.slicer.slicedNozzleVolumeTypes(mapOf("Metadata/slice_info.config" to
            """<metadata key="nozzle_volume_type" value="3 7"/>""".encodeToByteArray())))
        assertNull(io.github.gccammelli.pandy.studio.slicer.slicedNozzleVolumeTypes(emptyMap()))
    }

    @Test fun anotherPrinterOfTheSameModelDoesNotInheritTheNozzles() = studio {
        setConnectedNozzles(x2d, listOf("High Flow", "High Flow"), "A")
        setConnectedNozzles(x2d, null, "A")
        assertEquals(listOf("High Flow", "High Flow"), nozzleVolumeTypes(), "A went quiet: its nozzles stay")
        setConnectedNozzles(x2d, null, "B")
        assertNull(nozzleVolumeTypes(), "B hasn't said")
    }

    @Test fun theProfileDecidesWhichNozzlesItHasSettingsFor() {
        studio(x1c) { setConnectedNozzles(x1c, listOf("TPU High Flow")); assertNull(nozzleProblem(), "no variant list: the slicer decides") }
        studio(h2s) {
            setConnectedNozzles(h2s, listOf("High Flow")); assertNull(nozzleProblem())
            setConnectedNozzles(h2s, listOf("TPU High Flow"))
            assertEquals("H2S 0.4 nozzle has no slicer settings for a TPU High Flow nozzle (the nozzle the printer reports). Fit a nozzle the profile supports.", nozzleProblem())
        }
        studio(short) {
            setConnectedNozzles(short, listOf("High Flow", "Standard")); assertNull(nozzleProblem())
            setConnectedNozzles(short, listOf("TPU High Flow", "Standard"))
            assertEquals("X2D short 0.4 nozzle has no slicer settings for a TPU High Flow nozzle (the left nozzle the printer reports). Fit a nozzle the profile supports.", nozzleProblem())
            setConnectedNozzles(short, listOf("Standard", "High Flow"))
            assertEquals("X2D short 0.4 nozzle has no slicer settings for a High Flow nozzle (the right nozzle the printer reports). Fit a nozzle the profile supports.", nozzleProblem())
        }
        studio { setConnectedNozzles(x2d, null); assertNull(nozzleVolumeTypes()); assertNull(nozzleProblem()) }
    }

    @Test fun theJobChecksItsVolumeTypes() = studio {
        val lib = library!!
        fun job(printer: String, types: List<String>?, overrides: Map<String, Setting> = emptyMap(), includes: Map<String, Setting> = emptyMap()) =
            SliceJob(byteArrayOf(1), printer, "0.20mm Standard @BBL X1C", listOf("Bambu PLA Basic @BBL X1C"), overrides, printerIncludes = includes, nozzleVolumeTypes = types)
        assertTrue(job(x2d, listOf("High Flow", "Standard")).resolvedFiles(lib).isNotEmpty())
        assertTrue(job(x2d, null).resolvedFiles(lib).isNotEmpty())
        assertTrue(job(h2s, listOf("High Flow")).resolvedFiles(lib).isNotEmpty(), "a one-value nozzle_diameter")
        assertFailsWith<IllegalArgumentException> { job(x2d, listOf("High Flow")).resolvedFiles(lib) }
        assertTrue(job(x2d, listOf("High Flow"), overrides = mapOf("nozzle_diameter" to Setting.One("0.4"))).resolvedFiles(lib).isNotEmpty())
        assertTrue(job(x1c, listOf("High Flow", "High Flow"), includes = mapOf("nozzle_diameter" to Setting.Many(listOf("0.4", "0.4")))).resolvedFiles(lib).isNotEmpty())
        assertFailsWith<IllegalArgumentException> { job("Bambu Lab Nothing", listOf("High Flow")).checkNozzles(lib) }
        for (bad in listOf(emptyList(), listOf("High Flow", "High Flow", "High Flow"), listOf("Hybrid")))
            assertFailsWith<IllegalArgumentException>("$bad") { job(x2d, bad) }
        assertEquals(job(x2d, listOf("High Flow", "Standard")), job(x2d, listOf("High Flow", "Standard")))
        assertEquals(job(x2d, listOf("High Flow", "Standard")).hashCode(), job(x2d, listOf("High Flow", "Standard")).hashCode())
        assertFalse(job(x2d, listOf("High Flow", "Standard")) == job(x2d, null))
        assertFalse(job(x2d, listOf("High Flow", "Standard")).hashCode() == job(x2d, null).hashCode())
    }

    @Test fun slicedFilesThatDontSayAreStandard() {
        fun info(xml: String) = io.github.gccammelli.pandy.studio.slicer.slicedNozzleVolumeTypes(mapOf("Metadata/slice_info.config" to xml.encodeToByteArray()))
        assertNull(info("""<metadata key="index" value="1"/>"""))
        assertNull(info("""<metadata key="nozzle_volume_type" value=" "/>"""))
        assertEquals(listOf("High Flow", "Standard"), info("""<metadata key="nozzle_volume_type" value="1,0"/>"""))
        assertEquals("Standard", io.github.gccammelli.pandy.nozzleFlowName(null))
        assertEquals("High Flow", io.github.gccammelli.pandy.nozzleFlowName(listOf("High Flow")))
    }

    @Test fun aPluginErrorWithoutAMessageIsStillShown() = studio {
        fail = ""
        setConnectedNozzles(x2d, listOf("High Flow", "High Flow"))
        assertEquals(SliceState.Failed(""), sliced(), "an empty message: the plugin's, as before")
        fail = null; failWithoutMessage = true
        assertEquals(SliceState.Failed("java.lang.IllegalStateException"), sliced())
        failWithoutMessage = false; noGcode = true
        assertEquals(listOf("High Flow", "High Flow"), assertIs<SliceState.Done>(sliced()).nozzleVolumeTypes, "a file without G-code still says its nozzles")
        // A profile problem found after a slice ran stops it.
        setConnectedNozzles(x2d, listOf("Standard", "E3D High Flow"))
        assertIs<SliceState.Failed>(sliced())
    }

    @Test fun aPluginThatPredatesFlowTypesAsksForAnUpdate() = studio {
        fail = "Unsupported editor job field."
        setConnectedNozzles(x2d, listOf("High Flow", "High Flow"))
        assertEquals(SliceState.Failed("Your printer has High Flow nozzles, and this version of the Pandy slicer plugin only slices for Standard ones. " +
            "Update the Pandy slicer plugin and slice again.", pluginUpdate = true), sliced(), "the update is offered right there")
        setConnectedNozzles(null, null)
        assertEquals(SliceState.Failed("Unsupported editor job field."), sliced(), "a job without them: the plugin's own words")
    }
}

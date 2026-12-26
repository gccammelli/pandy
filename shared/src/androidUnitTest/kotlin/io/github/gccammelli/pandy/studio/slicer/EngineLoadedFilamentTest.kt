// SPDX-License-Identifier: MIT
// Copyright (c) Giancarlo Cammelli
package io.github.gccammelli.pandy.studio.slicer

import io.github.gccammelli.pandy.FILAMENT_PRESETS
import io.github.gccammelli.pandy.colorHex
import io.github.gccammelli.pandy.printerPreset
import io.github.gccammelli.pandy.shortModel
import io.github.gccammelli.pandy.studio.io.Zip
import io.github.gccammelli.pandy.studio.model.Shapes
import io.github.gccammelli.pandy.studio.studio.SliceState
import io.github.gccammelli.pandy.studio.studio.Studio
import io.github.gccammelli.pandy.studio.ui.TestTray
import io.github.gccammelli.pandy.studio.ui.loadedFilaments
import io.github.gccammelli.pandy.studio.ui.printerWith
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.asCoroutineDispatcher
import kotlinx.coroutines.runBlocking
import org.junit.Assume.assumeTrue
import java.io.File
import java.util.concurrent.Executors
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.test.fail

/**
 * Loaded spools matched to each engine's real profiles, and sliced with them. Run with the variables of
 * [EngineNozzleFlowTest]; an engine without them is skipped.
 */
class BambuEngineLoadedFilamentTest : EngineLoadedFilamentTest("bambu", "PANDY_BAMBU")
class OrcaEngineLoadedFilamentTest : EngineLoadedFilamentTest("orca", "PANDY_ORCA")

abstract class EngineLoadedFilamentTest(private val engineId: String, env: String) {
    private val cli = System.getenv("${env}_CLI")?.let(::File)
    private val resources = System.getenv("${env}_RESOURCES")?.let(::File)
    private val executor = Executors.newSingleThreadExecutor()
    private val scope = CoroutineScope(SupervisorJob() + executor.asCoroutineDispatcher())

    @AfterTest fun stop() { executor.shutdown() }

    private fun studio(printer: String): Studio = runBlocking {
        assumeTrue("the $engineId command line and resources are set", cli?.canExecute() == true && resources?.isDirectory == true)
        val host = EngineDesktop(engineId, cli!!, resources!!)
        Studio(host, scope).also { host.studio = it; it.load(printer).join(); assertNull(it.loadError, it.loadError) }
    }

    /** Every filament Pandy can set on a tray finds its own profile, on every printer that has one for it. */
    @Test fun everyFilamentPandySetsOnATrayIsRecognised() {
        val s = studio("Bambu Lab X1 Carbon 0.4 nozzle")
        for (m in s.printers) {
            s.chooseModel(m)
            val p = printerWith(FILAMENT_PRESETS.map { TestTray(it.id, it.type, "112233", it.name) }.take(4), model = shortModel(m.model)!!)
            assertEquals(m.model, printerPreset(p.model, null).removeSuffix(" 0.4 nozzle"), "Pandy's name for ${m.model}")
            for (f in FILAMENT_PRESETS) {
                val got = loadedFilaments(s, printerWith(listOf(TestTray(f.id, f.type, "112233", f.name)), model = p.model)).single()
                val own = s.filamentChoices.firstOrNull { it.name.substringBefore(" @") == f.name }
                if (own != null) { assertEquals(own.name, got.preset?.name, "${m.model} ${f.name}"); assertTrue(got.exact) }
                else assertTrue(got.preset == null || got.preset!!.string("filament_type") == f.type, "${m.model} ${f.name}: ${got.preset?.name}")
            }
        }
    }

    /** The H3C's rack: Bambu Studio has a profile for all it holds; an engine without the H3C says so. */
    @Test fun everythingInAnH3csRackIsOffered() {
        val s = studio("Bambu Lab H3C 0.4 nozzle")
        val p = io.github.gccammelli.pandy.h3cPrinter()
        if (s.printer?.name != "Bambu Lab H3C 0.4 nozzle") {
            assertEquals("orca", engineId)
            assertTrue("has no profiles for the H3C" in io.github.gccammelli.pandy.studio.ui.spoolsHint(s, p)!!)
            return
        }
        val got = loadedFilaments(s, p)
        assertEquals((2..9).map { "Tool $it" }, got.map { it.label })
        println(got.joinToString { "${it.label} ${it.spool.type}: ${it.preset?.name}" })
        for (f in got) if (f.spool.type != "Support") assertEquals(f.spool.type, f.preset?.string("filament_type"), f.label)
    }

    /** Each profile's printer id is one Bambu uses (GF…), so a spool set in Bambu Studio is recognised too. */
    @Test fun everyProfileHasABambuFilamentId() {
        val s = studio("Bambu Lab X1 Carbon 0.4 nozzle")
        val ids = s.filamentChoices.map { s.library!!.printerFilamentId(it).orEmpty() }
        assertTrue(ids.all { it.startsWith("GF") }, ids.toString())
        assertEquals(ids.size, ids.toSet().size, "one profile per id")
    }

    private fun slicePicked(tray: TestTray): Map<String, String> {
        val s = studio("Bambu Lab X1 Carbon 0.4 nozzle")
        s.addSample("cube", Shapes.box(20f, 20f, 10f))
        val f = loadedFilaments(s, printerWith(listOf(null, null, tray))).single()
        assertTrue(f.exact, "${f.preset?.name}")
        s.setFilament(0, f.preset!!, colorHex(f.spool.color), f.source)
        runBlocking(scope.coroutineContext) {
            s.slice()
            kotlinx.coroutines.withTimeout(6 * 60_000L) { while (s.state is SliceState.Running) kotlinx.coroutines.delay(50) }
        }
        val done = s.state as? SliceState.Done ?: fail("slice: ${s.state}")
        val xml = Zip.read(done.run.sliced!!).getValue("Metadata/slice_info.config").decodeToString()
        val filament = Regex("<filament [^>]*>").find(xml)?.value ?: fail("no filament in $xml")
        println("$engineId ${tray.name}: $filament")
        return Regex("""(\w+)="([^"]*)"""").findAll(filament).associate { it.groupValues[1] to it.groupValues[2] }
    }

    /** The sliced file names the same filament the tray reported, in Bambu's ids, whichever engine made it. */
    @Test fun aPickedSpoolIsSlicedAsWhatTheTrayHolds() {
        for (tray in listOf(TestTray("GFG02", "PETG", "00AE42", "Bambu PETG HF"), TestTray("GFL99", "PLA", "F98C36", "Generic PLA"))) {
            val sliced = slicePicked(tray)
            assertEquals(tray.type, sliced["type"]); assertEquals(tray.id, sliced["tray_info_idx"])
        }
    }
}

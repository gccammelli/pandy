// SPDX-License-Identifier: MIT
// Copyright (c) Giancarlo Cammelli
package io.github.gccammelli.pandy.studio.slicer

import io.github.gccammelli.pandy.studio.gcode.Feature
import io.github.gccammelli.pandy.studio.io.Zip
import io.github.gccammelli.pandy.studio.model.Shapes
import io.github.gccammelli.pandy.studio.studio.SliceState
import io.github.gccammelli.pandy.studio.studio.SpoolSource
import io.github.gccammelli.pandy.studio.studio.Studio
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.asCoroutineDispatcher
import kotlinx.coroutines.runBlocking
import org.junit.Assume.assumeTrue
import java.io.File
import java.util.concurrent.Executors
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.test.fail

/**
 * Plates with several filaments through the real slicers, run as [EngineNozzleFlowTest] says (its PANDY_* variables). Each
 * case slices through Studio and reads the result back: every object printed with its own filament all the way up, the
 * file listing just those filaments, and Pandy's own check ([Safety]) finding nothing in the way of the toolhead.
 */
class BambuEngineFilamentsTest : EngineFilamentsTest("bambu", "PANDY_BAMBU")
class OrcaEngineFilamentsTest : EngineFilamentsTest("orca", "PANDY_ORCA")

abstract class EngineFilamentsTest(private val engineId: String, env: String) {
    private val cli = System.getenv("${env}_CLI")?.let(::File)
    private val resources = System.getenv("${env}_RESOURCES")?.let(::File)
    private val scope = CoroutineScope(SupervisorJob() + Executors.newSingleThreadExecutor().asCoroutineDispatcher())
    private lateinit var host: EngineDesktop

    private companion object {
        /** Objects stand 8 mm apart; the X1's and P1's G-code is 2 mm off the plate's coordinates (extruder_offset). */
        const val NEAR = 3f
    }

    /** A plate with one box per entry of [objects]: the filament (0 is the first) and height of each, with [colors] filaments of the printer's default kind. */
    private fun studio(printer: String, objects: List<Pair<Int, Float>>, colors: List<String> = listOf("#C12E1F", "#161616"), change: Studio.() -> Unit = {}): Studio = runBlocking {
        assumeTrue("the $engineId command line and resources are set", cli?.canExecute() == true && resources?.isDirectory == true)
        host = EngineDesktop(engineId, cli!!, resources!!)
        val s = Studio(host, scope); host.studio = s
        s.load("Bambu Lab $printer nozzle").join()
        assertNull(s.loadError, s.loadError)
        assertEquals("Bambu Lab $printer nozzle", s.printer?.name)
        val pla = s.filamentChoices.first { it.name.startsWith("Bambu PLA Basic") }
        colors.forEachIndexed { i, c -> s.setFilament(i, pla, c) }
        objects.forEachIndexed { i, (_, height) -> s.addSample("box ${i + 1}", Shapes.box(20f, 20f, height)) }
        objects.forEachIndexed { i, (filament, _) -> s.chooseFilament(s.scene.objects[i].id, filament) }
        s.change(); s.arrange()
        s
    }

    private fun Studio.sliced(): SliceState.Done {
        runBlocking(scope.coroutineContext) { slice() }
        val deadline = System.currentTimeMillis() + 10 * 60_000
        while (state is SliceState.Running && System.currentTimeMillis() < deadline) Thread.sleep(50)
        return state as? SliceState.Done ?: fail("${printer?.name}: $state ${host.jobs.last().arguments()}")
    }

    private fun check(s: Studio, prints: String): SliceState.Done {
        val done = s.sliced(); val name = "$engineId ${s.printer!!.name} $prints"
        assertEquals(emptyList(), done.warnings, name)
        val used = s.scene.objects.map { it.filament }.toSet()
        // Walls by the object they stand in: all of an object's are printed with its filament, on every one of its layers.
        val boxes = s.scene.objects.map { it to it.worldBounds() }
        val layers = boxes.associate { (o, _) -> o.id to mutableSetOf<Float>() }
        for (layer in done.gcode.layers) for (i in layer.features.indices) {
            if (layer.features[i] != Feature.OUTER_WALL.ordinal.toByte()) continue
            val x = layer.segments[i * 6]; val y = layer.segments[i * 6 + 1]
            val (o, _) = boxes.firstOrNull { (_, b) -> x > b.min.x - NEAR && x < b.max.x + NEAR && y > b.min.y - NEAR && y < b.max.y + NEAR } ?: fail("$name: a wall outside every object at $x, $y")
            assertEquals(o.filament, layer.tools[i].toInt(), "$name: ${o.name} at ${layer.z} mm")
            layers.getValue(o.id) += layer.z
        }
        for ((o, b) in boxes) assertEquals(b.size.z, layers.getValue(o.id).max(), 0.01f, "$name: ${o.name} is printed to its top")
        assertTrue(used.map { it + 1 }.let { u -> done.filaments!!.map { it.id }.containsAll(u) }, "$name: ${done.filaments}")
        val config = Regex("""^; ([a-z0-9_]+) = (.*)$""", RegexOption.MULTILINE).findAll(Zip.read(done.run.sliced!!).getValue("Metadata/plate_1.gcode").decodeToString()).associate { it.groupValues[1] to it.groupValues[2].trim() }
        assertEquals(s.filaments.joinToString(";") { it.second }, config["filament_colour"], name)
        // The engine flushes by the colours: from black to red takes more than from red to black.
        println("$name: filaments=${done.filaments} time=${done.gcode.stats.estimatedSeconds}s flush=${config["flush_volumes_matrix"]}")
        return done
    }

    private fun layer(printer: String) = check(studio(printer, listOf(0 to 10f, 1 to 14f)), "by layer").also { assertEquals(listOf(1, 2), it.filaments?.map { f -> f.id }) }
    private fun objects(printer: String, change: Studio.() -> Unit = {}) = check(studio(printer, listOf(0 to 10f, 1 to 14f)) { set("print_sequence", Setting.One("by object")); change() }, "by object")

    @Test fun x1Carbon() {
        layer("X1 Carbon 0.4")
        // By object Studio leaves out the first-layer scan where the plugin's settings list has it, and a desktop slicer has no such
        // list. OrcaSlicer only takes it from the printer's profile, where the plugin puts it.
        if (engineId == "bambu") objects("X1 Carbon 0.4") { set("scan_first_layer", Setting.One("0")) }
    }
    @Test fun p1s() { layer("P1S 0.4"); objects("P1S 0.4") }
    @Test fun p2s() { layer("P2S 0.4"); objects("P2S 0.4") }
    @Test fun a1() { layer("A1 0.4"); objects("A1 0.4") }
    @Test fun a1Mini() { layer("A1 mini 0.4"); objects("A1 mini 0.4") }
    @Test fun h2s() { layer("H2S 0.4"); objects("H2S 0.4") }
    @Test fun h2d() { layer("H2D 0.4"); objects("H2D 0.4") }
    @Test fun x2d() { layer("X2D 0.4"); objects("X2D 0.4") }
    @Test fun p3c() { assumeTrue("OrcaSlicer has no P3C", engineId == "bambu"); layer("P3C 0.4"); objects("P3C 0.4") }

    /** Tall ones need a deeper tower, and the toolhead passes everything that already stands. */
    @Test fun tall() {
        for (printer in listOf("X1 Carbon 0.4", "A1 mini 0.4", "H2D 0.4")) check(studio(printer, listOf(0 to 80f, 1 to 60f)), "tall")
    }

    @Test fun fourFilaments() {
        val colors = listOf("#C12E1F", "#161616", "#FFFFFF", "#0086D6")
        for (printer in listOf("X1 Carbon 0.4", "A1 mini 0.4", "H2D 0.4"))
            assertEquals(listOf(1, 2, 3, 4), check(studio(printer, listOf(0 to 6f, 1 to 6f, 2 to 6f, 3 to 6f), colors), "four filaments").filaments?.map { it.id })
    }

    /** Of three filaments the second isn't printed: the others keep their numbers, which the print's tray list goes by. */
    @Test fun aFilamentNothingPrintsWith() {
        val done = check(studio("X1 Carbon 0.4", listOf(0 to 6f, 2 to 6f), listOf("#C12E1F", "#161616", "#FFFFFF")), "a spare filament")
        assertEquals(listOf(1, 3), done.filaments?.map { it.id })
        val second = check(studio("X1 Carbon 0.4", listOf(1 to 6f)), "only the second")
        assertEquals(listOf(2), second.filaments?.map { it.id })
    }

    @Test fun eachFilamentGoesToTheNozzleItsSpoolFeeds() {
        for (printer in listOf("H2D 0.4", "X2D 0.4")) for ((left, right) in listOf(0 to 1, 1 to 0)) {
            val s = studio(printer, listOf(0 to 6f, 1 to 6f)) { chooseNozzle(left, "left"); chooseNozzle(right, "right") }
            assertEquals(mapOf(left + 1 to "left", right + 1 to "right"), check(s, "left nozzle: filament ${left + 1}").filaments?.associate { it.id to it.nozzle })
        }
        val s = studio("H2D 0.4", listOf(0 to 6f, 1 to 6f)) { setFilament(1, filaments[1].first, filaments[1].second, SpoolSource("S", 0, "PLA", 0, "", "right")) }
        assertEquals(listOf("right", "right"), check(s, "one AMS on the right").filaments?.map { it.nozzle })
    }

    @Test fun supportInItsOwnFilament() {
        val s = studio("X1 Carbon 0.4", listOf(0 to 6f)) {
            set("enable_support", Setting.One("1")); set("raft_layers", Setting.One("2")); set("support_interface_filament", Setting.One("2"))
        }
        assertEquals(listOf(1, 2), s.sliced().filaments?.map { it.id })
    }
}

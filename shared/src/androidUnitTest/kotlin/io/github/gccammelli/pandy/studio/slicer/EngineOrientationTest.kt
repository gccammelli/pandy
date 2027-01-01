// SPDX-License-Identifier: MIT
// Copyright (c) Giancarlo Cammelli
package io.github.gccammelli.pandy.studio.slicer

import io.github.gccammelli.pandy.studio.gcode.Feature
import io.github.gccammelli.pandy.studio.io.Stl
import io.github.gccammelli.pandy.studio.model.Axis
import io.github.gccammelli.pandy.studio.model.Mesh
import io.github.gccammelli.pandy.studio.model.P2
import io.github.gccammelli.pandy.studio.model.Planar
import io.github.gccammelli.pandy.studio.model.Shapes
import io.github.gccammelli.pandy.studio.studio.PlateObject
import io.github.gccammelli.pandy.studio.studio.SliceState
import io.github.gccammelli.pandy.studio.studio.Studio
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.asCoroutineDispatcher
import kotlinx.coroutines.runBlocking
import org.junit.Assume.assumeTrue
import java.io.File
import java.util.concurrent.Executors
import kotlin.math.abs
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.test.fail

/**
 * Turned objects through the real slicers, run as [EngineNozzleFlowTest] says (its PANDY_* variables): each prints where
 * and as Studio draws it, and Studio's checks of the plate's edge, the no-go corner and printing by object say the same
 * as the engine's.
 */
class BambuEngineOrientationTest : EngineOrientationTest("bambu", "PANDY_BAMBU")
class OrcaEngineOrientationTest : EngineOrientationTest("orca", "PANDY_ORCA")

abstract class EngineOrientationTest(private val engineId: String, env: String) {
    private val cli = System.getenv("${env}_CLI")?.let(::File)
    private val resources = System.getenv("${env}_RESOURCES")?.let(::File)
    private val scope = CoroutineScope(SupervisorJob() + Executors.newSingleThreadExecutor().asCoroutineDispatcher())
    private lateinit var host: EngineDesktop

    private fun studio(printer: String, change: Studio.() -> Unit = {}): Studio = runBlocking {
        assumeTrue("the $engineId command line and resources are set", cli?.canExecute() == true && resources?.isDirectory == true)
        host = EngineDesktop(engineId, cli!!, resources!!)
        val s = Studio(host, scope); host.studio = s
        s.load("Bambu Lab $printer nozzle").join()
        assertNull(s.loadError, s.loadError); assertEquals("Bambu Lab $printer nozzle", s.printer?.name)
        s.set("brim_type", Setting.One("no_brim")); s.set("skirt_loops", Setting.One("0"))
        s.change(); s
    }
    /** Printing by object keeps the plate in print order, so the newest isn't always the last. */
    private fun Studio.put(name: String, mesh: Mesh): PlateObject { addSample(name, mesh); return scene.selection!! }
    private fun Studio.turn(o: PlateObject, x: Float = 0f, y: Float = 0f, z: Float = 0f) { orienter.turn(o.id, Axis.X, x); orienter.turn(o.id, Axis.Y, y); orienter.turn(o.id, Axis.Z, z) }
    private fun Studio.oriented() { val end = System.currentTimeMillis() + 60_000; while (orienter.busy != null && System.currentTimeMillis() < end) Thread.sleep(10); assertNull(orienter.busy) }

    private fun Studio.result(): SliceState {
        runBlocking(scope.coroutineContext) { slice() }
        val deadline = System.currentTimeMillis() + 5 * 60_000
        while (state is SliceState.Running && System.currentTimeMillis() < deadline) Thread.sleep(50)
        return state
    }

    /** Slices the plate and checks every object against its drawing: all its walls inside its outline and out to its edges, up to its top. */
    private fun check(s: Studio, prints: String, gap: Double = 1.0): SliceState.Done {
        val name = "$engineId ${s.printer!!.name} $prints"
        assertEquals(emptyList(), s.scene.outside().map { it.name }, name); assertEquals(emptyList(), s.sequenceProblems(), name)
        val done = s.result() as? SliceState.Done ?: fail("$name: ${s.state}")
        assertEquals(emptyList(), done.warnings, name)
        assertTrue(done.run.warnings.none { it == PlateLayout.MOVED }, "$name: ${done.run.warnings}")
        // The X1's and P1's G-code is up to 2 mm off the plate's coordinates (extruder_offset).
        val offset = (s.printer!!["extruder_offset"]?.first ?: "0x0").split('x').map { it.toDouble() }
        val outlines = s.scene.objects.associateWith { it.footprint() }
        val walls = s.scene.objects.associateWith { ArrayList<P2>() }; val top = HashMap<PlateObject, Float>()
        for (layer in done.gcode.layers) for (i in layer.features.indices) if (layer.features[i] == Feature.OUTER_WALL.ordinal.toByte()) for (end in 0..1) {
            val p = P2(layer.segments[i * 6 + end * 3] + offset[0], layer.segments[i * 6 + end * 3 + 1] + offset[1])
            val o = outlines.keys.minBy { Planar.pointHull(p, outlines.getValue(it).first) }
            assertTrue(Planar.pointHull(p, outlines.getValue(o).first) < 0.3, "$name: a wall at $p, layer ${layer.z}, is ${Planar.pointHull(p, outlines.getValue(o).first)} mm outside ${o.name}")
            walls.getValue(o) += p; top[o] = maxOf(top[o] ?: 0f, layer.z)
        }
        for ((o, outline) in outlines) {
            val printed = Planar.hull(walls.getValue(o))
            for (corner in outline.first) assertTrue(Planar.pointHull(corner, printed) < gap, "$name: ${o.name} is printed out to its corner $corner, not ${Planar.pointHull(corner, printed)} mm from it")
            assertEquals(outline.second.toFloat(), top.getValue(o), 0.25f, "$name: ${o.name} is printed to its top")
        }
        println("$name: ${done.gcode.layers.size} layers, ${done.gcode.stats.estimatedSeconds}s")
        return done
    }

    /** By [z] flat on the bed, tipped to odd angles, and laid on a slanted side. */
    private fun turned(printer: String) {
        val s = studio(printer) { set("enable_support", Setting.One("1")); set("support_type", Setting.One("normal(auto)")) }
        val flat = s.put("flat", Shapes.box(50f, 12f, 6f)); s.turn(flat, z = 33f)
        val tipped = s.put("tipped", Shapes.box(20f, 15f, 12f)); s.turn(tipped, x = 25f, y = -40f, z = 71f)
        // A wedge on its slope.
        val wedge = s.put("wedge", Mesh(floatArrayOf(0f, 0f, 0f, 30f, 0f, 0f, 0f, 20f, 0f, 30f, 20f, 0f, 0f, 0f, 17f, 0f, 20f, 17f), intArrayOf(0, 2, 1, 1, 2, 3, 0, 4, 5, 0, 5, 2, 1, 3, 5, 1, 5, 4, 0, 1, 4, 2, 5, 3)))
        s.scene.selected = wedge.id; s.orienter.offerSides(wedge.id); s.oriented()
        s.scene.offeredSides!!.let { offered -> offered.choose(offered.sides.first { it.normal.x > .1 && it.normal.z > .1 }) }
        s.arrange()
        // Thin edges and tips are cut off by the line's width, more so where they are sharp.
        val done = check(s, "turned", gap = 3.0)
        // The wedge's slope is a full first layer: 34.5 x 20 mm.
        val first = done.gcode.layers.first(); val box = wedge.worldBounds()
        val inside = (0 until first.features.size).count { i -> first.features[i] != Feature.TRAVEL.ordinal.toByte() && first.segments[i * 6] in box.min.x - 3..box.max.x + 3 && first.segments[i * 6 + 1] in box.min.y - 3..box.max.y + 3 }
        assertTrue(inside > 40, "the slope lies flat on the plate: $inside lines in its first layer")
    }

    @Test fun x1Carbon() = turned("X1 Carbon 0.4")
    @Test fun p1s() = turned("P1S 0.4")
    @Test fun a1Mini() = turned("A1 mini 0.4")
    @Test fun h2d() = turned("H2D 0.4")
    @Test fun x2d() = turned("X2D 0.4")

    @Test fun autoOrientedPlate() {
        val benchy = Stl.read(File("src/commonMain/composeResources/files/benchy.stl").readBytes())
        // What the engine says about the boat as it comes: OrcaSlicer finds floating regions in it.
        val asItComes = studio("P1S 0.4").let { it.put("benchy", benchy); check(it, "benchy as it comes").run.warnings }
        val s = studio("P1S 0.4")
        s.put("mushroom", Shapes.lathe(listOf(0f to 0f, 6f to 0f, 6f to 25f, 20f to 25f, 20f to 30f, 0f to 30f))); s.put("tower", Shapes.box(15f, 15f, 60f))
        s.put("benchy", benchy).let { s.turn(it, x = 100f, y = 20f) }
        s.orienter.auto(); s.oriented()
        assertEquals(listOf(30f, 15f, 48f), s.scene.objects.map { kotlin.math.round(it.worldBounds().size.z) }, "each on its best side")
        val done = check(s, "auto oriented")
        assertEquals(asItComes, done.run.warnings, "turned back upright, nothing new hangs in the air")
    }

    /** One object after another: turned ones arranged by Studio slice, and ones Studio refuses the engine refuses too. */
    private fun byObject(printer: String) {
        // The first-layer scan: see EngineFilamentsTest.
        val s = studio(printer) { set("print_sequence", Setting.One("by object")) }
        val a = s.put("bar", Shapes.box(50f, 8f, 10f)); val b = s.put("post", Shapes.box(10f, 10f, 40f)); val c = s.put("tilted", Shapes.box(15f, 15f, 15f))
        s.turn(a, z = 40f); s.turn(b, x = 90f, z = 20f); s.turn(c, x = 45f, z = 10f)
        s.set("enable_support", Setting.One("1")); s.set("support_type", Setting.One("normal(auto)"))
        s.arrange()
        check(s, "by object", gap = 3.0)
        // Turned until its end comes too close: refused by Studio, and by the engine when Studio lets it through.
        s.scene.remove(c.id); s.scene.remove(b.id); val near = s.put("near", Shapes.box(50f, 8f, 10f))
        a.x = s.scene.bed.centerX - 20f; a.y = s.scene.bed.centerY; near.x = a.x + 28f; near.y = a.y
        s.turn(near, z = 90f); s.scene.touch()
        assertTrue(s.sequenceProblems().isNotEmpty())
        assertTrue(s.result() is SliceState.Failed)
        val run = host.run(s.job()!!); assertTrue(!run.ok, "$engineId $printer: the engine sliced objects this close: ${run.log.takeLast(5)}")
    }
    @Test fun p1sByObject() = byObject("P1S 0.4")
    @Test fun a1MiniByObject() = byObject("A1 mini 0.4")
    @Test fun h2dByObject() = byObject("H2D 0.4")

    /** Where Studio says a turned object is off the plate, the engine doesn't print it; where Studio says it's on, it does. */
    @Test fun thePlatesEdge() {
        val s = studio("P1S 0.4"); val o = s.put("square", Shapes.box(40f, 40f, 4f)); val bed = s.scene.bed
        val half = 40f * 0.70710678f
        s.turn(o, z = 45f); o.x = bed.originX + bed.width - half - 0.3f; o.y = bed.centerY; s.scene.touch()
        check(s, "a corner at the edge")
        o.x += 1.5f; s.scene.touch(); s.invalidate()
        assertEquals(listOf(o), s.scene.outside())
        assertTrue(!host.run(s.job()!!).ok, "$engineId sliced an object partly off the plate")
    }

    /** The X1's no-go corner: an object whose outline passes it prints, one that lies across it doesn't. */
    @Test fun theNoGoCorner() {
        val s = studio("X1 Carbon 0.4"); assertEquals(4, s.scene.bed.exclude.size)
        val o = s.put("bar", Shapes.box(60f, 6f, 4f))
        s.turn(o, z = -45f); o.x = 37f; o.y = 42f; s.scene.touch()
        assertTrue(o.worldBounds().let { s.scene.bed.excludes(it.min.x, it.min.y, it.max.x, it.max.y) })
        check(s, "past the no-go corner")
        // 1 mm from it.
        o.x = 25f; o.y = 46f + 4f * 1.4142135f - 25f; s.scene.touch(); s.invalidate()
        check(s, "close to the no-go corner")
        s.turn(o, z = 90f); s.invalidate()
        assertEquals(listOf(o), s.scene.outside())
        val run = host.run(s.job()!!); println("$engineId: across the no-go corner: ok=${run.ok} ${run.log.filter { "rror" in it }.takeLast(2)}")
        assertTrue(!run.ok, "$engineId sliced an object on the no-go corner")
    }

    /** Two filaments, each on a turned object, with the prime tower. */
    @Test fun twoFilaments() {
        val s = studio("P1S 0.4"); val pla = s.filamentChoices.first { it.name.startsWith("Bambu PLA Basic") }
        s.setFilament(0, pla, "#C12E1F"); s.setFilament(1, pla, "#161616")
        val a = s.put("a", Shapes.box(30f, 10f, 6f)); val b = s.put("b", Shapes.box(6f, 10f, 30f)); s.chooseFilament(b.id, 1)
        s.turn(a, z = 25f); s.turn(b, y = 90f, z = -50f); s.arrange()
        val done = check(s, "two filaments")
        assertEquals(listOf(1, 2), done.filaments?.map { it.id }); assertEquals(6f, b.worldBounds().size.z, 0.01f); assertTrue(abs(a.rotZ - 25f) < 1e-3)
    }
}

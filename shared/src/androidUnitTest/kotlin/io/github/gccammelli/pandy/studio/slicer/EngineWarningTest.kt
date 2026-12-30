// SPDX-License-Identifier: MIT
// Copyright (c) Giancarlo Cammelli
package io.github.gccammelli.pandy.studio.slicer

import io.github.gccammelli.pandy.studio.io.Zip
import io.github.gccammelli.pandy.studio.model.Mat4
import io.github.gccammelli.pandy.studio.model.Mesh
import io.github.gccammelli.pandy.studio.model.Shapes
import io.github.gccammelli.pandy.studio.studio.SliceState
import io.github.gccammelli.pandy.studio.studio.Studio
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.asCoroutineDispatcher
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.double
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.Assume.assumeTrue
import java.io.File
import java.util.concurrent.Executors
import kotlin.test.*

/**
 * The slicer's own warnings through the real slicers: Bambu Studio's and OrcaSlicer's command lines, run here.
 *
 *     PANDY_BAMBU_CLI=…/squashfs-root/AppRun PANDY_BAMBU_RESOURCES=…/squashfs-root/resources \
 *     PANDY_ORCA_CLI=…/squashfs-root/AppRun PANDY_ORCA_RESOURCES=…/OrcaSlicer/resources \
 *       ./gradlew :shared:testDebugUnitTest --tests '*EngineWarningTest*'
 *
 * An engine without its variables is skipped. A plate that needs supports is sliced and warned about, never refused and
 * never passed over in silence.
 */
class BambuEngineWarningTest : EngineWarningTest("bambu", "PANDY_BAMBU")
class OrcaEngineWarningTest : EngineWarningTest("orca", "PANDY_ORCA")

abstract class EngineWarningTest(private val engineId: String, private val env: String) {
    private val cli = System.getenv("${env}_CLI")?.let(::File)
    private val resources = System.getenv("${env}_RESOURCES")?.let(::File)
    private lateinit var studio: Studio
    private val executor = Executors.newSingleThreadExecutor()
    private val scope = CoroutineScope(SupervisorJob() + executor.asCoroutineDispatcher())

    @AfterTest fun stop() { executor.shutdown() }

    private fun slice(vararg objects: Pair<String, Mesh>, settings: Map<String, String> = emptyMap(), place: Studio.() -> Unit = {}): SliceState = runBlocking(scope.coroutineContext) {
        assumeTrue("the $engineId command line and resources are set", cli != null || resources != null)
        // Set but wrong is a mistake, not a reason to skip an engine in silence.
        assertTrue(cli?.canExecute() == true, "${env}_CLI is an executable file")
        assertTrue(resources?.isDirectory == true, "${env}_RESOURCES is a folder")
        val host = EngineDesktop(engineId, cli!!, resources!!)
        val s = Studio(host, scope).also { host.studio = it; studio = it }
        s.load("Bambu Lab X1 Carbon 0.4 nozzle").join()
        assertNull(s.loadError, s.loadError)
        for ((name, mesh) in objects) s.addSample(name, mesh)
        for ((k, v) in settings) s.set(k, Setting.One(v))
        s.place()
        s.slice()
        // Longer than EngineDesktop gives the slicer, so a worker that died fails the test instead of hanging it.
        kotlinx.coroutines.withTimeout(6 * 60_000L) { while (s.state is SliceState.Running) kotlinx.coroutines.delay(50) }
        s.state
    }

    private fun sliced(vararg objects: Pair<String, Mesh>, settings: Map<String, String> = emptyMap(), place: Studio.() -> Unit = {}): SliceState.Done =
        slice(*objects, settings = settings, place = place).let { it as? SliceState.Done ?: fail("slice: $it") }

    /**
     * The engine's list of objects was read, so "not moved" means something: against the same sliced file, each object is
     * in place where it stands on the plate, and not when it stands 60 mm further right (more than brim and supports add).
     */
    private fun assertPlacesAreCompared(done: SliceState.Done) {
        val files = Zip.read(done.run.sliced!!)
        val firstLayer = Json.parseToJsonElement(files.getValue("Metadata/project_settings.config").decodeToString())
            .jsonObject.getValue("initial_layer_print_height").jsonPrimitive.double
        for (o in studio.scene.sceneObjects()) {
            assertFalse(PlateLayout.moved(listOf(o), files, firstLayer), "${o.name} is where it stands")
            assertTrue(PlateLayout.moved(listOf(o.copy(transform = Mat4.translation(60f, 0f, 0f) * o.transform)), files, firstLayer), "${o.name} elsewhere")
        }
    }

    private fun Mesh.moved(x: Float, y: Float, z: Float) = Mesh(FloatArray(positions.size) { positions[it] + when (it % 3) { 0 -> x; 1 -> y; else -> z } }, indices)
    private operator fun Mesh.plus(o: Mesh) = Mesh(positions + o.positions, indices + IntArray(o.indices.size) { o.indices[it] + vertexCount })
    private val cube = Shapes.box(20f, 20f, 10f)
    /** A cube with a block beside it that starts 5 mm above the bed, on nothing. */
    private val floating = cube + Shapes.box(6f, 6f, 5f).moved(30f, 0f, 5f)

    @Test fun aFloatingRegionIsWarnedAboutAndStillPrintable() {
        val done = sliced("ninja" to floating)
        val warning = done.run.warnings.single()
        assertTrue("ninja" in warning && "floating regions" in warning, warning)
        assertTrue(done.warnings.isEmpty(), "nothing stops the print: ${done.warnings}")
    }

    @Test fun aFloatingCantileverIsWarnedAbout() {
        val warning = sliced("arm" to cube + Shapes.box(40f, 6f, 3f).moved(0f, 0f, 7f)).run.warnings.single()
        assertTrue("arm" in warning && "floating cantilever" in warning, warning)
    }

    @Test fun everyFloatingObjectIsNamed() {
        val warnings = sliced("one" to floating, "fine" to cube, "two" to floating).run.warnings
        assertEquals(2, warnings.size, warnings.toString())
        for (name in listOf("one", "two")) assertTrue(warnings.any { "object $name has" in it }, warnings.toString())
    }

    @Test fun aSupportedOrPlainPlateHasNoWarning() {
        assertEquals(emptyList(), sliced("ninja" to floating, settings = mapOf("enable_support" to "1")).run.warnings)
        assertEquals(emptyList(), sliced("cube" to cube).run.warnings)
    }

    /** Placed away from the middle, one of them turned and with an overhang: printed right there, so there is nothing to warn about. */
    @Test fun objectsArePrintedWhereTheyStand() {
        val foot = Shapes.box(40f, 6f, 6f) + Shapes.box(6f, 30f, 6f).moved(0f, 6f, 0f) + Shapes.box(6f, 60f, 3f).moved(20f, 0f, 6f)
        val done = sliced("foot" to foot, "cube" to cube, settings = mapOf("enable_support" to "1", "brim_type" to "outer_only", "brim_width" to "5")) {
            val (a, b) = scene.objects
            a.x = 60f; a.y = 70f; a.rotZ = 90f; b.x = 200f; b.y = 190f
            scene.touch(); invalidate()
        }
        assertEquals(emptyList(), done.run.warnings.filter { it == PlateLayout.MOVED })
        assertPlacesAreCompared(done)
    }

    /** Ears lower than half the first layer aren't printed, which doesn't mean the object moved. */
    @Test fun aDetailTooLowToPrintIsNoMove() {
        for (height in listOf(0.06f, 0.09f, 0.15f)) {
            val done = sliced("eared" to cube.moved(15f, 0f, 0f) + Shapes.box(50f, 10f, height)) { scene.objects.single().let { it.x = 60f; it.y = 70f }; scene.touch(); invalidate() }
            assertEquals(emptyList(), done.run.warnings.filter { it == PlateLayout.MOVED }, "ears of $height mm")
            assertPlacesAreCompared(done)
        }
    }

    /**
     * The engine compares objects only with the prime tower's outline, so it slices one that stands wholly inside it. A
     * smooth timelapse brings the tower here; the first slice tells where it stands.
     */
    @Test fun anObjectInsideThePrimeTowerCannotBePrinted() {
        val smooth = mapOf("timelapse_type" to "1"); val pin = Shapes.box(6f, 6f, 10f)
        val free = sliced("pin" to pin, settings = smooth)
        assertTrue(free.warnings.isEmpty(), "beside the tower: ${free.warnings}")
        val list = Zip.read(free.run.sliced!!).getValue("Metadata/plate_1.json").decodeToString()
        val (left, front, right, back) = Json.parseToJsonElement(list).jsonObject.getValue("bbox_objects").jsonArray.map { it.jsonObject }
            .single { it.getValue("name").jsonPrimitive.content == "wipe_tower" }.getValue("bbox").jsonArray.map { it.jsonPrimitive.double.toFloat() }
        val done = sliced("pin" to pin, settings = smooth) { scene.objects.single().let { it.x = (left + right) / 2; it.y = (front + back) / 2 }; scene.touch(); invalidate() }
        assertTrue(done.warnings.single().startsWith("\"pin\" stands where the prime tower prints"), "${done.warnings}")
        // Two loose pieces, 100 mm apart: the engine lists one box round both.
        val two = sliced("pins" to pin + pin.moved(100f, -100f, 0f), settings = smooth) { scene.objects.single().let { it.x = (left + right) / 2 + 50; it.y = (front + back) / 2 - 50 }; scene.touch(); invalidate() }
        assertTrue(two.warnings.single().startsWith("An object stands where the prime tower prints"), "${two.warnings}")
    }

    @Test fun layersWithNothingToPrintAreRefused() {
        val state = slice("gap" to cube + cube.moved(0f, 0f, 14f))
        assertTrue(state is SliceState.Failed, state.toString())
        // The slicer's own refusal, not a failure to run it or the tail of a log line.
        assertTrue("Failed slicing the model" in state.message && "no_check" !in state.message, state.message)
    }
}

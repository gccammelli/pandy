// SPDX-License-Identifier: MIT
// Copyright (c) Giancarlo Cammelli
package io.github.gccammelli.pandy.studio.studio

import io.github.gccammelli.pandy.studio.gcode.Feature
import io.github.gccammelli.pandy.studio.gcode.GcodeParser
import io.github.gccammelli.pandy.studio.model.Mat4
import io.github.gccammelli.pandy.studio.model.Shapes
import io.github.gccammelli.pandy.studio.model.Vec3
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** The GL renderer and orbit camera with the GLES calls as Robolectric no-ops: the state they keep is asserted, not pixels. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class GlRendererTest {
    private val gcode = """M83
G90
; CHANGE_LAYER
; Z_HEIGHT: 0.2
; LAYER_HEIGHT: 0.2
; FEATURE: Outer wall
G1 X1 Y0 Z0.2 E0.5
G1 X2 Y0 E0.5
; FEATURE: Sparse infill
G1 X2 Y2 E0.5
; CHANGE_LAYER
; Z_HEIGHT: 0.4
; LAYER_HEIGHT: 0.2
; FEATURE: Top surface
G1 X0 Y2 Z0.4 E0.5
"""

    private fun field(r: Any, name: String): Any? = r.javaClass.getDeclaredField(name).also { it.isAccessible = true }.get(r)

    private fun frame(
        bed: Bed = Bed(), objects: Int = 1, preview: Boolean = false, dark: Boolean = false, selected: Int = 0,
        outside: Set<Int> = emptySet(), low: Int = 1, high: Int = Int.MAX_VALUE, colors: Int = 1,
    ) = Frame(
        bed, List(objects) { Shapes.box(10f, 10f, 10f) to Mat4.translation(20f * it, 0f, 0f) },
        List(colors) { GlRenderer.hex("#33AA55") }, selected, if (preview) GcodeParser.parse(gcode) else null, low, high, dark, outside,
    )

    private fun renderer(camera: OrbitCamera = OrbitCamera()) = GlRenderer(camera).also {
        it.onSurfaceCreated(null, null); it.onSurfaceChanged(null, 400, 300)
    }

    @Test fun surfaceChangeSizesTheCamera() {
        val cam = OrbitCamera(); renderer(cam)
        assertEquals(400, cam.width); assertEquals(300, cam.height)
    }

    @Test fun drawingWithoutAFrameClearsAndStops() {
        val r = renderer(); r.onDrawFrame(null)
        assertNull(r.frame); assertEquals(0, (field(r, "meshCache") as Map<*, *>).size)
    }

    @Test fun drawingObjectsUploadsEachMeshOnceAndBuildsTheBed() {
        val r = renderer(); r.frame = frame(objects = 2)
        r.onDrawFrame(null); r.onDrawFrame(null)
        val cache = field(r, "meshCache") as Map<*, *>
        assertEquals(2, cache.size)
    }

    @Test fun bedGeometryHasTrianglesGridAndEdge() {
        val r = renderer(); r.frame = frame(bed = Bed(0f, 0f, 50f, 30f, 40f))
        r.onDrawFrame(null)
        assertEquals(6, field(r, "bedTris"))
        // grid lines every 10 mm: 4 verticals + 2 horizontals, 2 vertices each, plus 8 edge vertices
        assertEquals((4 + 2) * 2 + 8, field(r, "bedLines"))
        assertEquals(Bed(0f, 0f, 50f, 30f, 40f) to false, field(r, "bedFor"))
    }

    @Test fun changingTheBedOrThemeRebuildsTheBed() {
        val r = renderer(); r.frame = frame(); r.onDrawFrame(null)
        val first = field(r, "bedVbo")
        r.onDrawFrame(null)
        assertEquals(first, field(r, "bedVbo"))
        r.frame = frame(dark = true); r.onDrawFrame(null)
        assertEquals(Bed() to true, field(r, "bedFor"))
        r.frame = frame(bed = Bed(10f, 10f, 100f, 100f, 100f), dark = true); r.onDrawFrame(null)
        assertEquals(Bed(10f, 10f, 100f, 100f, 100f) to true, field(r, "bedFor"))
        assertEquals((9 + 9) * 2 + 8, field(r, "bedLines"))
    }

    @Test fun meshesRemovedFromThePlateAreDroppedFromTheCache() {
        val r = renderer(); val cache = field(r, "meshCache") as Map<*, *>
        r.frame = frame(objects = 3, selected = 2, outside = setOf(1), colors = 1)
        r.onDrawFrame(null)
        assertEquals(3, cache.size)
        r.frame = frame(objects = 1); r.onDrawFrame(null)
        assertEquals(1, cache.size)
    }

    @Test fun offeredSidesAreDrawnWithTheObjectsAndDroppedAfterwards() {
        val r = renderer(); val objects = frame(); val sides = Shapes.box(9f, 9f, 9f)
        r.frame = Frame(objects.bed, objects.objects, objects.colors, 0, null, 1, 1, false, emptySet(), sides to Mat4.identity()); r.onDrawFrame(null)
        assertEquals(setOf(objects.objects[0].first, sides), (field(r, "meshCache") as Map<*, *>).keys.toSet())
        r.frame = objects; r.onDrawFrame(null)
        assertEquals(setOf<Any?>(objects.objects[0].first), (field(r, "meshCache") as Map<*, *>).keys.toSet())
    }

    @Test fun theObjectWhoseSidesAreOfferedIsGreySoTheBlueShows() {
        val r = renderer(); val two = frame(objects = 2)
        val choosing = Frame(two.bed, two.objects, two.colors, 0, null, 1, 1, false, emptySet(), Shapes.box(9f, 9f, 9f) to Mat4.identity())
        val grey = r.colorOf(choosing, 0)
        assertTrue(grey[0] == grey[1] && grey[1] == grey[2])
        assertContentEquals(two.colors[0], r.colorOf(choosing, 1)); assertContentEquals(two.colors[0], r.colorOf(two, 0))
    }

    @Test fun missingColoursFallBackToTheFirstOne() {
        val r = renderer(); r.frame = frame(objects = 2, colors = 1, selected = -1)
        r.onDrawFrame(null)
        assertEquals(2, (field(r, "meshCache") as Map<*, *>).size)
    }

    @Test fun previewBuildsLayerStartsAndRebuildsOnlyForANewModel() {
        val r = renderer(); r.frame = frame(preview = true)
        r.onDrawFrame(null)
        val starts = field(r, "layerStarts") as IntArray
        assertEquals(listOf(0, 3, 4), starts.toList()) // segments, one tube instance each
        val model = field(r, "previewFor"); assertNotNull(model)
        r.onDrawFrame(null)
        assertTrue(model === field(r, "previewFor"))
        r.frame = frame(preview = true); r.onDrawFrame(null)
        assertTrue(model !== field(r, "previewFor"))
        assertEquals(0, (field(r, "meshCache") as Map<*, *>).size)
    }

    @Test fun previewLayerRangeIsClamped() {
        val r = renderer()
        r.frame = frame(preview = true, low = -5, high = 1); r.onDrawFrame(null)
        r.frame = frame(preview = true, low = 9, high = 2); r.onDrawFrame(null)
        r.frame = frame(preview = true, low = 2, high = Int.MAX_VALUE); r.onDrawFrame(null)
        assertNotNull(field(r, "previewFor"))
    }

    @Test fun hexColoursParseAndFallBackToThePandyPink() {
        assertEquals(listOf(1f, 0f, 0f, 1f), GlRenderer.hex("#FF0000").toList())
        val bad = GlRenderer.hex("zzz")
        assertEquals(0xE0 / 255f, bad[0]); assertEquals(0x40 / 255f, bad[1]); assertEquals(0x9C / 255f, bad[2])
        assertEquals(Feature.entries.size, GlRenderer.FEATURE_COLORS.size)
    }

    @Test fun orbitCameraFramesTheBedAndReturnsAnEyeAboveIt() {
        val cam = OrbitCamera(); cam.frame(Bed(0f, 0f, 200f, 100f, 100f))
        assertEquals(Vec3(100f, 50f, 0f), cam.target); assertEquals(350f, cam.distance)
        assertTrue(cam.eye().z > 0f)
    }

    @Test fun cameraRaysAndPlaneHits() {
        val cam = OrbitCamera(); cam.width = 400; cam.height = 300; cam.frame(Bed())
        val (o, d) = assertNotNull(cam.ray(200f, 150f))
        assertTrue(d.z < 0f)
        val hit = assertNotNull(cam.onPlane(200f, 150f))
        assertEquals(0f, hit.z, 0.01f); assertEquals(128f, hit.x, 1f); assertEquals(128f, hit.y, 1f)
        assertTrue(o.z > 0f)
        // Looking above the horizon never meets the bed.
        cam.pitch = 5f
        assertNull(cam.onPlane(200f, 0f))
    }

    @Test fun aPlaneParallelToTheViewNeverHits() {
        val cam = OrbitCamera(); cam.width = 400; cam.height = 300; cam.pitch = 0f; cam.target = Vec3(0f, 0f, 100f)
        assertNull(cam.onPlane(200f, 150f))
    }

    @Test fun previewInstancesCarryEachSegmentsEndsSizeAndColour() {
        val model = GcodeParser.parse(gcode.replace("; FEATURE: Outer wall", "; LINE_WIDTH: 0.45\n; FEATURE: Outer wall"))
        val b = GlRenderer.previewInstances(model)
        assertEquals(4 * GlRenderer.INSTANCE_BYTES, b.capacity())
        // The top layer comes first: layer 2's top surface ends at Z 0.4.
        assertEquals(.4f, b.getFloat(20))
        // Then layer 1 from instance 1: (0,0,0) -> (1,0,0.2) (the fixture climbs to the layer), 0.45 wide, 0.2 tall, the outer wall's orange.
        val first = GlRenderer.INSTANCE_BYTES
        assertEquals(listOf(0f, 0f, 0f, 1f, 0f, .2f, .45f, .2f), (0 until 8).map { b.getFloat(first + it * 4) })
        val orange = GlRenderer.hex("#FF7D38").take(3).map { (it * 255f + .5f).toInt() }
        assertEquals(orange, (first + 32 until first + 35).map { b.get(it).toInt() and 255 })
    }

    @Test fun travelInstancesAreThinThreads() {
        val model = GcodeParser.parse("M83\n; CHANGE_LAYER\n; Z_HEIGHT: 0.2\n; LAYER_HEIGHT: 0.2\nG0 X5 Y0 Z0.2\n", includeTravel = true)
        val b = GlRenderer.previewInstances(model)
        assertEquals(.08f, b.getFloat(24)); assertEquals(.08f, b.getFloat(28))
    }

    @Test fun anEmptyPreviewStillGetsAValidBuffer() {
        assertEquals(GlRenderer.INSTANCE_BYTES, GlRenderer.previewInstances(io.github.gccammelli.pandy.studio.gcode.GcodeModel(emptyList(), io.github.gccammelli.pandy.studio.gcode.Stats(null, null, null, null))).capacity())
    }

    @Test fun theTubeTemplateIsClosed() {
        val n = GlRenderer.TUBE_SIDES; val vertices = GlRenderer.TUBE_VERTICES.size / 4
        assertEquals(2 * n + 2, vertices)
        assertEquals(n * 12, GlRenderer.TUBE_INDICES.size) // two side triangles and one per cap, for each side
        assertTrue(GlRenderer.TUBE_INDICES.all { it in 0 until vertices })
        // Every side edge is shared by exactly two triangles: no holes in the surface.
        val edges = HashMap<Pair<Int, Int>, Int>()
        GlRenderer.TUBE_INDICES.toList().chunked(3).forEach { t ->
            for (k in 0..2) { val a = t[k].toInt(); val c = t[(k + 1) % 3].toInt(); edges.merge(minOf(a, c) to maxOf(a, c), 1, Int::plus) }
        }
        assertTrue(edges.values.all { it == 2 }, edges.filterValues { it != 2 }.toString())
    }
}

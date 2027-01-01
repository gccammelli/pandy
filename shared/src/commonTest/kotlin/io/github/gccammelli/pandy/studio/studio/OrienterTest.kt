// SPDX-License-Identifier: MIT
// Copyright (c) Giancarlo Cammelli
package io.github.gccammelli.pandy.studio.studio

import io.github.gccammelli.pandy.studio.io.SceneObject
import io.github.gccammelli.pandy.studio.layers.HeightRange
import io.github.gccammelli.pandy.studio.layers.LayerHeights
import io.github.gccammelli.pandy.studio.layers.LayerShapes
import io.github.gccammelli.pandy.studio.model.Axis
import io.github.gccammelli.pandy.studio.model.Mat4
import io.github.gccammelli.pandy.studio.model.Mesh
import io.github.gccammelli.pandy.studio.model.Orient
import io.github.gccammelli.pandy.studio.model.D3
import io.github.gccammelli.pandy.studio.model.Shapes
import io.github.gccammelli.pandy.studio.model.Vec3
import io.github.gccammelli.pandy.studio.slicer.Setting
import io.github.gccammelli.pandy.studio.ui.StudioTestHost
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.yield
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** Turning the plate's objects through Studio: free turns, laying on a side, auto orient, and what the plate's checks make of a turned object. */
class OrienterTest {
    private fun studio(test: suspend CoroutineScope.(Studio) -> Unit) = runBlocking { val s = Studio(StudioTestHost(), this); s.load().join(); test(s) }
    private suspend fun Studio.done() { while (orienter.busy != null) yield() }
    private fun Studio.put(name: String, mesh: Mesh) = addSample(name, mesh).let { scene.objects.last() }
    private fun size(o: PlateObject) = o.worldBounds().size.let { listOf(it.x, it.y, it.z).map { v -> kotlin.math.round(v * 100) / 100 } }
    /** Taps the middle of the side facing [x], [y], [z] on the bed, from straight outside. */
    private fun Studio.tap(x: Float, y: Float, z: Float): Boolean {
        val b = scene.selection!!.worldBounds(); val d = Vec3(x, y, z)
        return scene.tapSide(b.center + d * 200f, d * -1f)
    }

    @Test fun anyAngleAboutAnyAxisKeepsTheObjectOnTheBedWhereItIs() = studio { s ->
        val o = s.put("bar", Shapes.box(40f, 10f, 20f)); o.x = 70f; o.y = 90f
        s.state = SliceState.Failed("old")
        s.orienter.turn(o.id, Axis.Z, 30f)
        assertEquals(30f, o.rotZ); assertEquals(SliceState.Idle, s.state, "the last slice no longer shows")
        for (axis in Axis.entries) for (a in listOf(17f, -123f, 45.5f)) {
            s.orienter.turn(o.id, axis, a)
            val b = o.worldBounds(); assertEquals(0f, b.min.z); assertEquals(70f, b.center.x, 1e-3f); assertEquals(90f, b.center.y, 1e-3f)
        }
        // The slider's turns all start from where it did, so they don't add up.
        o.rotation = io.github.gccammelli.pandy.studio.model.Rotation.NONE
        val from = o.rotation
        for (a in 1..90) s.orienter.turn(o.id, Axis.X, a.toFloat(), from)
        assertEquals(listOf(40f, 20f, 10f), size(o)); assertEquals(90f, o.rotX)
        // About the bed's Z, however the object has been tipped.
        s.orienter.turn(o.id, Axis.Z, 90f); assertEquals(listOf(20f, 40f, 10f), size(o))
        s.state = SliceState.Running("x", null); s.orienter.turn(o.id, Axis.Z, 45f); assertEquals(listOf(20f, 40f, 10f), size(o)); s.state = SliceState.Idle
        s.orienter.turn(99, Axis.Z, 45f)
    }

    @Test fun boundsWithoutTheMovedMeshAreTheSameAsWithIt() {
        val o = PlateObject.of(1, SceneObject("gear", Shapes.gear(), Mat4.identity())); o.scale = Vec3(1.5f, 1.5f, 1.5f); o.x = 80f; o.y = 33f
        for (k in 0..20) {
            o.rotX = k * 17f; o.rotY = k * 5f; o.rotZ = k * 31f
            val a = o.worldBounds(); val b = o.mesh.transformed(o.transform()).bounds()
            listOf(a.min.x to b.min.x, a.min.y to b.min.y, a.min.z to b.min.z, a.max.x to b.max.x, a.max.y to b.max.y, a.max.z to b.max.z).forEach { (p, q) -> assertEquals(q, p, 1e-3f) }
        }
        val none = PlateObject.of(2, SceneObject("nothing", Mesh.empty, Mat4.identity())); assertTrue(none.worldBounds().isEmpty)
    }

    @Test fun tappingASideLaysTheObjectOnIt() = studio { s ->
        val o = s.put("box", Shapes.box(20f, 30f, 40f)); o.scale = Vec3(2f, 2f, 2f)
        s.orienter.offerSides(o.id); s.done()
        assertEquals(6, assertNotNull(s.scene.offeredSides).sides.size)
        assertTrue(s.scene.tapSide(Vec3(0f, 0f, 300f), Vec3(1f, 0f, 0f)), "a tap beside it is taken, but chooses nothing"); assertNotNull(s.scene.offeredSides)
        assertTrue(s.tap(1f, 0f, 0f))
        assertEquals(listOf(80f, 60f, 40f), size(o)); assertNull(s.scene.offeredSides)
        assertFalse(s.tap(1f, 0f, 0f), "nothing offered: the tap selects as usual")
        // Again, from how it lies now; the hull is known, so there is nothing to wait for but the sides.
        s.orienter.offerSides(o.id); s.done(); s.tap(0f, -1f, 0f)
        assertEquals(listOf(80f, 40f, 60f), size(o))
    }

    @Test fun aSlantedSideLiesFlatAfterwards() = studio { s ->
        val wedge = Mesh(floatArrayOf(0f, 0f, 0f, 30f, 0f, 0f, 0f, 20f, 0f, 30f, 20f, 0f, 0f, 0f, 17f, 0f, 20f, 17f), intArrayOf(0, 2, 1, 1, 2, 3, 0, 4, 5, 0, 5, 2, 1, 3, 5, 1, 5, 4, 0, 1, 4, 2, 5, 3))
        val o = s.put("wedge", wedge); o.rotZ = 25f
        s.orienter.offerSides(o.id); s.done()
        val slope = s.scene.offeredSides!!.let { offered -> offered.sides.first { it.normal.x > .1 && it.normal.z > .1 } }
        s.scene.offeredSides!!.choose(slope)
        val placed = o.mesh.transformed(o.transform())
        val onBed = (0 until placed.vertexCount).filter { placed.positions[it * 3 + 2] < 0.002f }
        assertEquals(setOf(1, 3, 4, 5), onBed.toSet(), "the slope's four corners are on the bed")
    }

    @Test fun sidesAreOfferedOnlyWhileTheirObjectIsBeingEdited() = studio { s ->
        val o = s.put("box", Shapes.box(20f, 30f, 40f)); val other = s.put("other", Shapes.box(10f, 10f, 10f)); s.scene.selected = o.id
        s.orienter.offerSides(o.id); s.done(); assertNotNull(s.scene.offeredSides)
        s.scene.selected = other.id; assertNull(s.scene.offeredSides); s.scene.selected = o.id
        s.scene.mode = ViewMode.PREVIEW; assertNull(s.scene.offeredSides); s.scene.mode = ViewMode.PREPARE
        s.orienter.cancel(); assertNull(s.scene.offeredSides)
        s.orienter.offerSides(o.id); s.done(); s.slice(); assertNull(s.scene.offeredSides, "slicing ends it")
        while (s.state is SliceState.Running) yield()
        // Gone from the plate while it still counts as selected.
        s.scene.selected = o.id; s.orienter.offerSides(o.id); s.done(); s.scene.objects.remove(o); assertNull(s.scene.offeredSides); s.scene.objects.add(o)
        s.orienter.offerSides(o.id); s.done(); s.scene.remove(o.id); assertNull(s.scene.offeredSides)
        // Deselected before they were ready.
        s.scene.selected = other.id; s.orienter.offerSides(other.id); s.scene.selected = null; s.done(); s.scene.selected = other.id; assertNull(s.scene.offeredSides)
    }

    @Test fun aBallSaysItHasNoSides() = studio { s ->
        val o = s.put("Ball", LayerShapes.sphere(10f))
        s.orienter.offerSides(o.id); s.done()
        assertNull(s.scene.offeredSides); assertEquals("Ball has no flat side to lie on. Turn it by hand instead.", s.notice)
        s.orienter.auto(o.id); s.done(); assertEquals("Ball already stands the way it prints best.", s.notice)
        s.notice = "Something else"; s.orienter.auto(o.id); assertEquals("Something else", s.notice, "what others said stays until there is something new"); s.done()
    }

    @Test fun aSheetAndADamagedModelSayWhatToDoInstead() = studio { s ->
        val sheet = s.put("Sheet", Mesh(floatArrayOf(0f, 0f, 0f, 10f, 0f, 0f, 0f, 10f, 0f), intArrayOf(0, 1, 2)))
        s.orienter.offerSides(sheet.id); s.done(); assertEquals("Sheet has no flat side to lie on. Turn it by hand instead.", s.notice)
        s.orienter.auto(sheet.id); s.done(); assertEquals("Sheet already stands the way it prints best.", s.notice)
        s.orienter.offerSides(99); assertNull(s.orienter.busy)
        // Whatever goes wrong while working it out, the object stays as it is and the plate can still be edited.
        val o = s.put("Mushroom", mushroom); o.mesh.indices[0] = 1_000_000
        s.orienter.auto(o.id); s.done(); assertEquals("This model is too big to work that out here. Turn it by hand instead.", s.notice); assertEquals(0f, o.rotX)
    }

    @Test fun aSliceThatStartedMeanwhileKeepsTheObjectAsItIs() = studio { s ->
        val o = s.put("Mushroom", mushroom)
        s.orienter.auto(o.id); s.state = SliceState.Running("x", null); s.done(); assertEquals(0f, o.rotX)
        s.state = SliceState.Idle; s.orienter.offerSides(o.id); s.state = SliceState.Running("x", null); s.done(); assertNull(s.scene.offeredSides); s.state = SliceState.Idle
        // Stopped while it is at work, not only before.
        val big = s.put("Ball", LayerShapes.sphere(10f)); s.orienter.auto(big.id); repeat(3) { yield() }; s.orienter.cancel(); repeat(200) { yield() }
        assertNull(s.orienter.busy); assertEquals(0f, big.rotX)
    }

    @Test fun aTapThatCannotMeetASideChoosesNone() = studio { s ->
        val o = s.put("box", Shapes.box(20f, 30f, 40f)); s.orienter.offerSides(o.id); s.done(); val offered = s.scene.offeredSides!!
        val c = o.worldBounds().center
        assertNull(offered.hit(c + Vec3(0f, 0f, 200f), Vec3(0f, 0f, 1f)), "looking away")
        assertNull(offered.hit(c, Vec3(0f, 0f, -1f)), "from inside")
        assertNotNull(offered.hit(c + Vec3(0f, 0f, 200f), Vec3(0f, 0f, -1f)))
        o.scale = Vec3(0f, 1f, 1f); assertNull(offered.hit(c + Vec3(0f, 0f, 200f), Vec3(0f, 0f, -1f)))
    }

    @Test fun whatIsDoneToAnObjectWhileAutoOrientWorksStays() = studio { s ->
        val a = s.put("A", mushroom); val b = s.put("B", mushroom); val c = s.put("C", mushroom)
        s.orienter.auto(); a.rotZ = 40f; b.scale = Vec3(2f, 2f, 2f); s.done()
        assertEquals(listOf(0f, 0f), listOf(a.rotX, b.rotX)); assertEquals(40f, a.rotZ); assertEquals(180f, kotlin.math.abs(c.rotX))
        s.orienter.auto(a.id); a.rotZ = 50f; s.done(); assertEquals(0f, a.rotX); assertNull(s.notice, "it was never judged as it stands now")
    }

    @Test fun goingToAnotherPlateStopsAutoOrientingTheFirst() = studio { s ->
        val a = s.put("A", mushroom); s.put("B", mushroom)
        s.orienter.auto(); s.addPlate(); s.done()
        assertEquals(0f, a.rotX); assertEquals("Auto orient stopped, because you went to another plate.", s.notice)
        // One object is turned wherever it is.
        s.selectPlate(0); s.orienter.auto(a.id); s.selectPlate(1); s.done(); assertEquals(180f, kotlin.math.abs(a.rotX))
    }

    @Test fun removingThePlateStopsAutoOrientingItAndLeavesTheNextOneAlone() = studio { s ->
        val a = s.put("A", mushroom); s.addPlate(); val other = s.put("Other", Shapes.box(20f, 20f, 5f)); s.put("More", Shapes.box(20f, 20f, 5f))
        other.x = 30f; other.y = 40f; s.selectPlate(0)
        s.orienter.auto(); s.removePlate(0); s.done()
        assertEquals(30f to 40f, other.x to other.y); assertEquals(0f, a.rotX); assertEquals("Auto orient stopped, because you went to another plate.", s.notice)
    }

    @Test fun anObjectMovedToAnotherPlateMeanwhileIsLeftAsItIs() = studio { s ->
        val a = s.put("A", mushroom); val b = s.put("B", mushroom); s.addPlate(); s.selectPlate(0)
        s.orienter.auto(); s.scene.moveToPlate(a.id, 1); s.done()
        assertEquals(0f, a.rotX); assertEquals(180f, kotlin.math.abs(b.rotX))
    }

    @Test fun aSingleObjectThatNoLongerFitsIsMovedBack() = studio { s ->
        val o = s.put("box", Shapes.box(20f, 20f, 5f)); val at = o.x to o.y
        s.orienter.auto(); s.done(); assertEquals(at, o.x to o.y)
        o.x = s.scene.bed.originX + s.scene.bed.width; s.orienter.auto(); s.done(); assertTrue(s.scene.outside().isEmpty())
    }

    @Test fun aSelectedObjectThatNoLongerFitsMakesThePlateBeArranged() = studio { s ->
        val a = s.put("A", mushroom); val b = s.put("B", mushroom)
        a.x = s.scene.bed.originX + s.scene.bed.width
        s.orienter.auto(a.id); s.done()
        assertTrue(s.scene.outside().isEmpty()); assertTrue("Arranged" in s.notice.orEmpty()); assertEquals(0f, b.rotX)
    }

    @Test fun aModelWoundInwardsIsTurnedLikeOneWoundOutwards() {
        val inwards = Mesh(mushroom.positions, IntArray(mushroom.indices.size) { mushroom.indices[if (it % 3 == 0) it else if (it % 3 == 1) it + 1 else it - 1] })
        val scale = Vec3(1f, 1f, 1f)
        assertEquals(Orient.best(mushroom, scale, D3.DOWN, 30.0), Orient.best(inwards, scale, D3.DOWN, 30.0))
    }

    @Test fun aMirroredModelStillFacesOutwards() {
        fun volume(m: Mesh) = (0 until m.triangleCount).sumOf { t ->
            val (a, b, c) = (0..2).map { k -> val i = m.indices[t * 3 + k] * 3; io.github.gccammelli.pandy.studio.model.D3(m.positions[i].toDouble(), m.positions[i + 1].toDouble(), m.positions[i + 2].toDouble()) }
            a.dot(b.cross(c)) / 6
        }
        val plain = PlateObject.of(1, SceneObject("wedge", Shapes.gear(), Mat4.identity()))
        val mirrored = PlateObject.of(2, SceneObject("wedge", Shapes.gear(), Mat4.scale(-1f, 1f, 1f)))
        assertEquals(volume(plain.mesh), volume(mirrored.mesh), volume(plain.mesh) * 1e-3)
        assertTrue(volume(mirrored.mesh) > 0)
    }

    @Test fun autoOrientingThePlateArrangesItEvenWhenNothingTurns() = studio { s ->
        val a = s.put("A", Shapes.box(20f, 20f, 5f)); val b = s.put("B", Shapes.box(20f, 20f, 5f))
        a.x = 100f; a.y = 100f; b.x = 100f; b.y = 100f
        s.orienter.auto(); s.done()
        assertTrue(a.x != b.x || a.y != b.y); assertEquals("Every object already stands the way it prints best.", s.notice)
    }

    @Test fun aFilesLayerHeightsOutlastSettingsChangedWhileTipped() = studio { s ->
        val fromFile = LayerHeights(imported = listOf(0.0, 0.2, 10.0, 0.1))
        val o = s.put("box", Shapes.box(10f, 10f, 10f)); o.layers = fromFile
        val range = listOf(HeightRange(0.0, 2.0, 0.1))
        o.rotX = 90f; s.setLayers(o.id, o.layers.copy(ranges = range)); s.shareLayers(o.id); s.setLayers(o.id, o.layers.copy(ranges = emptyList()))
        o.rotX = 0f; assertEquals(fromFile, o.layers)
        // A profile given while tipped is the one that counts.
        val newer = LayerHeights(imported = listOf(0.0, 0.1, 10.0, 0.2))
        o.rotX = 90f; o.layers = newer; o.rotX = 0f; assertEquals(newer, o.layers); o.layers = fromFile
        o.rotX = 90f; s.resetLayers(o.id); o.rotX = 0f; assertEquals(LayerHeights.UNIFORM, o.layers)
        s.resetLayers(99)
        // Adaptive chosen while tipped is what counts once it stands again.
        o.layers = fromFile; o.rotX = 90f; s.setLayers(o.id, LayerHeights(adaptive = io.github.gccammelli.pandy.studio.layers.Adaptive())); o.rotX = 0f
        assertNull(o.layers.imported); assertNotNull(o.layers.adaptive)
    }

    @Test fun anOutlineMovesWithItsObjectWithoutBeingWorkedOutAgain() {
        val o = PlateObject.of(1, SceneObject("gear", Shapes.gear(), Mat4.identity())); o.rotX = 30f; o.x = 50f; o.y = 60f
        val (first, height) = o.footprint()
        o.x = 80f; o.y = 40f; val (moved, _) = o.footprint()
        assertEquals(o.worldBounds().size.z.toDouble(), height, 1e-4)
        assertEquals(first.map { it.x + 30 to it.y - 20 }.size, moved.size)
        first.zip(moved).forEach { (p, q) -> assertEquals(p.x + 30, q.x, 1e-6); assertEquals(p.y - 20, q.y, 1e-6) }
        val b = o.worldBounds(); assertEquals(b.min.x.toDouble(), moved.minOf { it.x }, 1e-3); assertEquals(b.max.y.toDouble(), moved.maxOf { it.y }, 1e-3)
    }

    private val mushroom = Shapes.lathe(listOf(0f to 0f, 6f to 0f, 6f to 35f, 25f to 35f, 25f to 40f, 0f to 40f))

    @Test fun autoOrientTurnsOneObjectAndLeavesTheOthersWhereTheyAre() = studio { s ->
        val a = s.put("Mushroom", mushroom); val b = s.put("Other", mushroom); val at = b.x to b.y; val stood = a.x to a.y
        s.orienter.auto(a.id); assertNotNull(s.orienter.busy); s.done()
        assertEquals(180f, kotlin.math.abs(a.rotX)); assertEquals(0f, b.rotX); assertEquals(at, b.x to b.y); assertEquals(stood, a.x to a.y); assertNull(s.notice)
    }

    @Test fun autoOrientingThePlateTurnsEveryObjectAndArrangesThem() = studio { s ->
        val a = s.put("Mushroom", mushroom); s.duplicate(a.id); val bar = s.put("Bar", Shapes.box(20f, 20f, 100f)); s.scene.objects.forEach { it.x = 128f; it.y = 128f }
        s.orienter.auto(); s.done()
        assertEquals(listOf(180f, 180f), s.scene.objects.take(2).map { kotlin.math.abs(it.rotX) }); assertEquals(20f, bar.worldBounds().size.z, 0.01f)
        val boxes = s.scene.objects.map { it.worldBounds() }
        for (i in boxes.indices) for (j in 0 until i) assertTrue(boxes[i].max.x < boxes[j].min.x || boxes[j].max.x < boxes[i].min.x || boxes[i].max.y < boxes[j].min.y || boxes[j].max.y < boxes[i].min.y)
        assertTrue(s.scene.outside().isEmpty())
        s.orienter.auto(); s.done(); assertEquals("Every object already stands the way it prints best.", s.notice)
        s.scene.objects.clear(); s.orienter.auto(); assertNull(s.orienter.busy)
    }

    @Test fun cancellingOrSlicingLeavesTheObjectAsItWas() = studio { s ->
        val o = s.put("Mushroom", mushroom)
        s.orienter.auto(o.id); s.orienter.cancel(); assertNull(s.orienter.busy); repeat(50) { yield() }; assertEquals(0f, o.rotX)
        s.orienter.auto(o.id); s.slice(); assertNull(s.orienter.busy); while (s.state is SliceState.Running) yield(); repeat(50) { yield() }; assertEquals(0f, o.rotX)
        s.state = SliceState.Running("x", null); s.orienter.auto(o.id); assertNull(s.orienter.busy); s.state = SliceState.Idle
        // Removed meanwhile: nothing left to turn.
        s.orienter.auto(o.id); s.scene.remove(o.id); s.done(); assertEquals(0f, o.rotX)
    }

    @Test fun supportsAngleDecidesWhatNeedsSupport() = studio { s ->
        assertEquals(30.0, s.supportAngle())
        s.set("support_threshold_angle", Setting.One("0")); assertEquals(30.0, s.supportAngle()) // the slicer's own choice
        s.set("support_threshold_angle", Setting.One("50")); assertEquals(50.0, s.supportAngle())
    }

    @Test fun layerHeightsFromAFileAreForTheObjectAsItStoodThere() {
        val fromFile = LayerHeights(ranges = listOf(HeightRange(0.0, 2.0, 0.1)), imported = listOf(0.0, 0.2, 10.0, 0.1))
        val o = PlateObject.of(1, SceneObject("box", Shapes.box(10f, 10f, 10f), Mat4.identity(), fromFile))
        o.rotZ = 33f; assertEquals(fromFile, o.layers)
        o.rotX = 90f; assertEquals(LayerHeights(ranges = fromFile.ranges), o.layers); val twin = o.copy(2); assertEquals(o.layers, twin.layers)
        twin.rotX = 0f; assertEquals(fromFile, twin.layers, "the copy has the profile too")
        o.rotX = 0f; assertEquals(fromFile, o.layers, "back on its feet it has them again")
        // Adaptive chosen while tipped, turned off only once it stands again.
        o.rotX = 90f; o.layers = o.layers.copy(adaptive = io.github.gccammelli.pandy.studio.layers.Adaptive())
        o.rotX = 0f; o.layers = o.layers.copy(adaptive = null); assertEquals(fromFile, o.layers)
        assertEquals(fromFile, PlateObject.of(3, SceneObject("box", Shapes.box(10f, 10f, 10f), Mat4.identity(), fromFile)).also { it.rotX = 180f; it.rotY = 180f }.layers)
    }

    @Test fun aTurnedObjectIsJudgedByItsOutline() {
        val scene = Scene(); scene.bed = Bed(exclude = listOf(0f to 0f, 18f to 0f, 18f to 28f, 0f to 28f))
        val o = PlateObject.of(1, SceneObject("bar", Shapes.box(60f, 6f, 5f), Mat4.identity())); scene.add(o)
        // From the bottom right to the top left of its box, past the X1's corner: only the box's empty corner is on it.
        o.rotZ = -45f; o.x = 37f; o.y = 42f
        assertTrue(o.worldBounds().let { scene.bed.excludes(it.min.x, it.min.y, it.max.x, it.max.y) }); assertEquals(emptyList(), scene.outside())
        o.rotZ = 45f; assertEquals(listOf(o), scene.outside()) // the other way it lies across the corner
        // A square that fits the bed's edge sticks out once it stands on its corner.
        val square = PlateObject.of(2, SceneObject("square", Shapes.box(40f, 40f, 5f), Mat4.identity())); scene.remove(1); scene.add(square); square.x = 235f; square.y = 128f
        assertEquals(emptyList(), scene.outside()); square.rotZ = 45f; assertEquals(listOf(square), scene.outside())
        // And one that is too tall lies down.
        val tall = PlateObject.of(3, SceneObject("tall", Shapes.box(10f, 10f, 300f), Mat4.identity())); scene.remove(2); scene.add(tall); tall.x = 128f; tall.y = 128f
        assertEquals(listOf(tall), scene.outside()); tall.rotY = 90f; tall.rotZ = 45f
        assertEquals(emptyList(), scene.outside())
    }

    @Test fun printingByObjectMeasuresBetweenTurnedOutlines() = studio { s ->
        val a = s.put("A", Shapes.box(100f, 10f, 10f)); val b = s.put("B", Shapes.box(100f, 10f, 10f))
        s.set("print_sequence", Setting.One("by object")); s.set("skirt_loops", Setting.One("0"))
        a.x = 80f; a.y = 70f; b.x = 80f; b.y = 180f; s.scene.touch(); assertEquals(emptyList(), s.sequenceProblems())
        s.orienter.turn(b.id, Axis.Z, 90f); assertEquals(1, s.sequenceProblems().size, "its end now comes too close")
        s.arrange(); assertEquals(emptyList(), s.sequenceProblems()); assertTrue(s.scene.outside().isEmpty())
        // Tipped up on end it is the tallest, so it prints last.
        s.orienter.turn(a.id, Axis.Y, 90f); s.arrange(); assertEquals(a, s.scene.objects.last()); assertEquals(emptyList(), s.sequenceProblems())
    }
}

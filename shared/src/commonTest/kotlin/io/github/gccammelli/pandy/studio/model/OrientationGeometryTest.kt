// SPDX-License-Identifier: MIT
// Copyright (c) Giancarlo Cammelli
package io.github.gccammelli.pandy.studio.model

import io.github.gccammelli.pandy.studio.layers.LayerShapes
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.acos
import kotlin.random.Random
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** Turns, convex hulls and the choice of a way up: the geometry behind rotate, lay on face and auto orient. */
class OrientationGeometryTest {
    private fun near(a: D3, b: D3, within: Double = 1e-5) = assertTrue((a - b).length() < within, "$a is not $b")
    private val down = D3.DOWN
    private fun direction(r: Random) = D3(r.nextDouble() - .5, r.nextDouble() - .5, r.nextDouble() - .5).normalized()

    @Test fun aTurnIsTheSameAsTheMatricesThePlateDraws() {
        val r = Random(1)
        repeat(200) {
            val x = r.nextInt(-180, 181).toFloat(); val y = r.nextInt(-90, 91).toFloat(); val z = r.nextInt(-180, 181).toFloat()
            val turn = Rotation.of(x, y, z); val v = direction(r)
            val drawn = (Mat4.rotationZ(z) * Mat4.rotationY(y) * Mat4.rotationX(x)).transformPoint(Vec3(v.x.toFloat(), v.y.toFloat(), v.z.toFloat()))
            near(turn * v, D3(drawn)); near(turn.inverse() * (turn * v), v, 1e-12)
            val back = turn.degrees()
            near(Rotation.of(back.x, back.y, back.z) * v, turn * v)
        }
    }

    @Test fun quarterTurnsGiveRoundAngles() {
        assertEquals(Vec3(0f, 0f, 90f), Rotation.about(Axis.Z, 90.0).degrees())
        assertEquals(Vec3(0f, 0f, 180f), Rotation.about(Axis.Z, -180.0).degrees())
        assertEquals(Vec3(90f, 0f, 0f), Rotation.about(Axis.X, 90.0).degrees())
        assertEquals(Vec3(0f, 0f, 0f), Rotation.about(Axis.X, 360.0).degrees())
        // On end about Y, X and Z are one: any turn about Z still comes back as it was.
        for (z in -180..180 step 15) {
            val on = Rotation.about(Axis.Z, z.toDouble()) * Rotation.about(Axis.Y, if (z % 2 == 0) 90.0 else -90.0); val a = on.degrees()
            val v = D3(.2, .5, .8); near(Rotation.of(a.x, a.y, a.z) * v, on * v)
        }
    }

    @Test fun theSmallestTurnBetweenTwoDirections() {
        val r = Random(2)
        repeat(300) {
            val a = direction(r); val b = direction(r); val turn = Rotation.between(a, b)
            near(turn * a, b, 1e-9)
            near(turn * a.cross(b), a.cross(b), 1e-9) // about the line square to both, so nothing spins
        }
        for (d in listOf(D3(1.0, 0.0, 0.0), D3(0.0, 1.0, 0.0), D3(0.0, 0.0, 1.0), down)) { near(Rotation.between(d, d * -1.0) * d, d * -1.0); near(Rotation.between(d, d) * D3(.1, .2, .3), D3(.1, .2, .3)) }
        assertTrue(Rotation.about(Axis.Z, 33.0).upright); assertTrue(!Rotation.about(Axis.X, 1.0).upright)
    }

    private fun checked(name: String, mesh: Mesh): Hull {
        val hull = assertNotNull(Hull.of(mesh), name)
        assertTrue(hull.volume >= mesh.volume() * 0.9999, "$name: the hull holds the model")
        // The hull reaches as far as the mesh in every direction, and no further.
        val sides = hull.sides()
        for (s in sides) {
            val top = (0 until mesh.vertexCount).maxOf { s.normal.dot(D3(mesh.positions[it * 3].toDouble(), mesh.positions[it * 3 + 1].toDouble(), mesh.positions[it * 3 + 2].toDouble())) }
            s.corners.forEach { assertEquals(top, s.normal.dot(it), 0.03, "$name: all of a side touches the bed when it is laid on it") }
        }
        return hull
    }

    @Test fun aBoxHasSixSides() {
        val hull = checked("box", Shapes.box(20f, 30f, 40f))
        assertEquals(12, hull.triangleCount); assertEquals(24_000.0, hull.volume, 0.1)
        val sides = hull.sides()
        assertEquals(listOf(1200.0, 1200.0, 800.0, 800.0, 600.0, 600.0), sides.map { kotlin.math.round(it.area) })
        assertEquals(setOf(D3(1.0, 0.0, 0.0), D3(-1.0, 0.0, 0.0), D3(0.0, 1.0, 0.0), D3(0.0, -1.0, 0.0), D3(0.0, 0.0, 1.0), D3(0.0, 0.0, -1.0)),
            sides.map { D3(kotlin.math.round(it.normal.x) + 0.0, kotlin.math.round(it.normal.y) + 0.0, kotlin.math.round(it.normal.z) + 0.0) }.toSet())
    }

    @Test fun manyPointsInOnePlaneAreOneSideHoweverTheyAreTurned() {
        // Each face a grid of points, turned so that nothing is exactly flat any more.
        val p = ArrayList<Float>(); val r = Random(3)
        for (a in 0..20) for (b in 0..20) for (s in listOf(0f, 20f)) { val u = a.toFloat(); val v = b.toFloat(); p += listOf(u, v, s, u, s, v, s, u, v) }
        val grid = Mesh(p.toFloatArray(), intArrayOf(0, 1, 2))
        repeat(40) {
            val turned = grid.transformed(Mat4.rotationZ(r.nextFloat() * 360) * Mat4.rotationY(r.nextFloat() * 360) * Mat4.rotationX(r.nextFloat() * 360))
            val sides = checked("turned grid $it", turned).sides()
            assertEquals(6, sides.size); sides.forEach { s -> assertEquals(400.0, s.area, 0.5) }
        }
    }

    @Test fun movingThePointsForAnotherTryChangesNothingThatCounts() {
        val r = Random(6)
        for (tried in 1..3) for ((name, mesh) in listOf("box" to Shapes.box(20f, 30f, 40f), "gear" to Shapes.gear(), "ball" to LayerShapes.sphere(10f))) repeat(5) {
            val turned = mesh.transformed(Mat4.rotationZ(r.nextFloat() * 360) * Mat4.rotationX(r.nextFloat() * 360))
            val first = checked(name, turned); val again = assertNotNull(Hull.of(turned, tried), "$name, try $tried")
            assertEquals(first.volume, again.volume, first.volume * 1e-3, name)
            val a = first.sides(); val b = again.sides()
            assertEquals(a.size, b.size, "$name, try $tried"); a.zip(b).forEach { (x, y) -> assertEquals(x.area, y.area, x.area * 0.01 + 0.01, name) }
        }
        assertNull(Hull.of(Shapes.gear(), 4), "after the last try there is none")
    }

    @Test fun nothingHasNoDirection() { assertEquals(D3(0.0, 0.0, 0.0), D3(0.0, 0.0, 0.0).normalized()) }

    @Test fun anAngleBeyondSquareCountsOnlyWhatFacesTheBed() {
        val hangs = Orient.weigh(Shapes.box(10f, 10f, 10f), one, listOf(down), 10.0, 120.0).single()
        assertEquals(0.0, hangs.overhang, 1e-9)
    }

    @Test fun trianglesWithoutAnAreaWeighNothing() {
        val box = Shapes.box(10f, 10f, 10f); val more = Mesh(box.positions, box.indices + intArrayOf(0, 0, 1, 2, 2, 2))
        fun weighed(mesh: Mesh) = Orient.weigh(mesh, one, listOf(D3(.6, 0.0, -.8)), 10.0, 30.0).single().let { listOf(it.overhang, it.support, it.contact, it.height, it.cost) }
        assertEquals(weighed(box), weighed(more))
    }

    @Test fun roundThingsHaveNoSidesAndAHollowIsBridged() {
        assertTrue(checked("ball", LayerShapes.sphere(10f)).sides().isEmpty())
        assertEquals(2, checked("ring", Shapes.torus()).sides().count { it.area > 500 }, "a ring lies on its flat side")
        // A table: its four feet make one side.
        val table = Shapes.merged(listOf(Shapes.box(60f, 60f, 4f).transformed(Mat4.translation(0f, 0f, 30f))) +
            listOf(-26f to -26f, 26f to -26f, 26f to 26f, -26f to 26f).map { (x, y) -> Shapes.box(8f, 8f, 30f).transformed(Mat4.translation(x, y, 0f)) })
        assertEquals(3600.0, checked("table", table).sides().first { it.normal.z < -.99 }.area, 1.0)
    }

    @Test fun theSampleShapesAndCloudsOfPointsHaveHulls() {
        checked("gear", Shapes.gear()); checked("vase", Shapes.vase()); checked("pandy", Shapes.pandy())
        val r = Random(4)
        repeat(60) { k ->
            val n = 4 + r.nextInt(400); val flat = if (k % 3 == 0) 0.001f else 1f
            checked("cloud $k", Mesh(FloatArray(n * 3) { (r.nextFloat() - .5f) * 100f * if (it % 3 == 2) flat else 1f }, IntArray(0)))
        }
        // Points on a coarse grid: many in one line and one plane, and many twice.
        repeat(60) { checked("grid $it", Mesh(FloatArray(3 * 200) { r.nextInt(4) * 5f }, IntArray(0))) }
    }

    @Test fun whatHasNoVolumeHasNoHull() {
        assertNull(Hull.of(Mesh.empty))
        assertNull(Hull.of(Mesh(floatArrayOf(0f, 0f, 0f, 10f, 0f, 0f, 0f, 10f, 0f, 10f, 10f, 0f), intArrayOf(0, 1, 2)))) // a sheet
        assertNull(Hull.of(Mesh(FloatArray(30) { (it / 3).toFloat() }, IntArray(0)))) // a line
        assertNull(Hull.of(Mesh(FloatArray(30) { 1f }, IntArray(0)))) // a point
        assertNull(Hull.of(Mesh(FloatArray(12) { if (it == 5) Float.NaN else it * it * .7f }, IntArray(0))))
    }

    @Test fun workingItOutCanBeStopped() {
        class Stop : Exception()
        assertFailsWith<Stop> { Hull.of(LayerShapes.sphere(10f)) { throw Stop() } }
        assertFailsWith<Stop> { Orient.best(Shapes.gear(), Vec3(1f, 1f, 1f), down, 30.0, Hull.of(Shapes.gear())) { throw Stop() } }
    }

    private val one = Vec3(1f, 1f, 1f)
    /** The way up chosen for [mesh] after turning it: the model's own direction that ends up facing the bed. */
    private fun chosen(mesh: Mesh, turn: Rotation = Rotation.NONE): D3 { val now = turn.inverse() * down; return Orient.best(mesh, one, now, 30.0) ?: now }

    @Test fun modelsAreTurnedTheWayTheyPrintBestHoweverTheyLie() {
        val r = Random(5)
        // An upside-down table, a mushroom, a cone on its tip and a T: each needs support any way but one or two.
        val table = Shapes.merged(listOf(Shapes.box(60f, 60f, 4f)) + listOf(-26f to -26f, 26f to -26f, 26f to 26f, -26f to 26f).map { (x, y) -> Shapes.box(8f, 8f, 30f).transformed(Mat4.translation(x, y, 4f)) })
        val mushroom = Shapes.lathe(listOf(0f to 0f, 25f to 0f, 25f to 5f, 6f to 5f, 6f to 40f, 0f to 40f))
        val cone = Shapes.lathe(listOf(0f to 0f, 20f to 0f, 0f to 40f))
        for ((name, mesh) in listOf("table" to table, "mushroom" to mushroom, "cone" to cone, "gear" to Shapes.gear())) repeat(12) {
            val turn = Rotation.about(Axis.Z, r.nextDouble() * 360) * Rotation.about(Axis.X, r.nextDouble() * 360) * Rotation.about(Axis.Y, r.nextDouble() * 360)
            val up = chosen(mesh, turn)
            assertTrue(acos((abs(up.z)).coerceAtMost(1.0)) * 180 / PI < 0.1, "$name lies flat, not on $up")
            if (name != "gear") assertTrue(up.z < 0, "$name stands on its wide end")
        }
    }

    @Test fun aModelThatStandsWellIsLeftAlone() {
        for ((name, mesh) in listOf("cube" to Shapes.box(20f, 20f, 20f), "gear" to Shapes.gear(), "vase" to Shapes.vase(), "pandy" to Shapes.pandy(), "ball" to LayerShapes.sphere(10f)))
            assertNull(Orient.best(mesh, one, down, 30.0), name)
        assertNull(Orient.best(Mesh.empty, one, down, 30.0))
    }

    @Test fun supportIsCountedByWhatHangsAndHowHigh() {
        // A slab on a post: 20 x 20 less the post's 4 x 4 hangs 10 mm up.
        val post = Shapes.merged(listOf(Shapes.box(4f, 4f, 10f), Shapes.box(20f, 20f, 2f).transformed(Mat4.translation(0f, 0f, 10f))))
        val (stands, lies) = Orient.weigh(post, one, listOf(down, down * -1.0), 10.0, 30.0)
        assertEquals(400.0 / 100, stands.overhang, 1e-6); assertEquals(4000.0 / 1000, stands.support, 1e-6); assertEquals(16.0 / 100, stands.contact, 1e-6); assertEquals(1.2, stands.height, 1e-6)
        assertEquals(0.16, lies.overhang, 1e-6); assertEquals(4.0, lies.contact, 1e-6) // the post's own top, inside the slab
        assertTrue(lies.cost < stands.cost)
        // Scaled, it's the scaled model that is weighed.
        assertEquals(2.4, Orient.weigh(post, Vec3(1f, 1f, 2f), listOf(down), 10.0, 30.0).single().height, 1e-6)
        // A slope of 45 degrees needs support only when the plate asks for it from steeper ones.
        val wedge = Mesh(floatArrayOf(0f, 0f, 0f, 0f, 10f, 0f, 10f, 0f, 10f, 10f, 10f, 10f, 0f, 0f, 10f, 0f, 10f, 10f), intArrayOf(0, 2, 4, 1, 5, 3, 0, 1, 3, 0, 3, 2, 0, 4, 5, 0, 5, 1, 4, 2, 3, 4, 3, 5))
        fun hangs(angle: Double) = Orient.weigh(wedge, one, listOf(down), 10.0, angle).single().overhang
        assertEquals(0.0, hangs(30.0)); assertEquals(1.0, hangs(50.0), 1e-6)
    }
}

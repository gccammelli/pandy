// SPDX-License-Identifier: MIT
// Copyright (c) Giancarlo Cammelli
package io.github.gccammelli.pandy.studio.slicer

import io.github.gccammelli.pandy.studio.io.SceneObject
import io.github.gccammelli.pandy.studio.model.Mat4
import io.github.gccammelli.pandy.studio.model.Mesh
import io.github.gccammelli.pandy.studio.model.Shapes
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** Noticing that a sliced file prints the objects somewhere else than drawn. */
class PlateLayoutTest {
    /** A 40 x 20 mm bar whose corner stands at [x], [y]. */
    private fun bar(name: String, x: Float, y: Float) = SceneObject(name, corner(Shapes.box(40f, 20f, 10f)), Mat4.translation(x, y, 0f))
    private fun corner(m: Mesh) = m.bounds().min.let { b -> m.transformed(Mat4.translation(-b.x, -b.y, -b.z)) }
    private fun moved(placed: List<SceneObject>, sliced: Map<String, ByteArray>, firstLayer: Double = 0.2) = PlateLayout.moved(placed, sliced, firstLayer)
    private fun box(name: String, vararg b: Number) = """{"id":1,"name":"$name","bbox":[${b.joinToString()}]}"""
    private fun sliced(vararg boxes: String) = mapOf("Metadata/plate_1.json" to """{"bbox_objects":[${boxes.joinToString()}]}""".encodeToByteArray())

    @Test fun objectsPrintedWhereTheyStandAreFine() {
        val placed = listOf(bar("a", 50f, 60f), bar("b", 150f, 160f))
        assertFalse(moved(placed, sliced(box("a", 50, 60, 90, 80), box("b", 150, 160, 190, 180))))
        assertFalse(moved(placed, sliced(box("b", 150, 160, 190, 180), box("a", 50.3, 60.3, 89.7, 79.7), box("wipe_tower", 12, 217, 25, 230))), "in any order, with a prime tower")
        assertFalse(moved(placed, sliced(box("a", 45, 55, 95, 85), box("b", 145, 155, 195, 185))), "with a brim")
        assertFalse(moved(placed, sliced(box("a", 50, 60, 80, 80), box("b", 150, 160, 190, 180))), "with an end too thin to print")
    }

    @Test fun aMovedOrTurnedObjectIsNoticed() {
        val placed = listOf(bar("a", 50f, 60f), bar("b", 150f, 160f))
        assertTrue(moved(placed, sliced(box("a", 50, 60, 90, 80), box("b", 152, 160, 192, 180))), "2 mm right")
        assertTrue(moved(placed, sliced(box("a", 50, 40, 90, 60), box("b", 150, 160, 190, 180))), "toward the front")
        assertTrue(moved(placed, sliced(box("a", 60, 50, 80, 90), box("b", 150, 160, 190, 180))), "turned on the spot")
    }

    @Test fun objectsWithTheSameNameMaySwap() {
        val placed = listOf(bar("a", 50f, 60f), bar("a", 150f, 160f))
        assertFalse(moved(placed, sliced(box("a", 150, 160, 190, 180), box("a", 50, 60, 90, 80))))
        assertTrue(moved(placed, sliced(box("a", 150, 160, 190, 180), box("a", 70, 60, 110, 80))))
    }

    @Test fun onlyWhatTouchesThePlateCounts() {
        // The engine's box is the first layer's: the top of this one reaches further right.
        val stem = corner(Shapes.box(10f, 10f, 10f)); val top = corner(Shapes.box(60f, 10f, 5f)).transformed(Mat4.translation(0f, 0f, 10f))
        val mesh = Mesh(stem.positions + top.positions, stem.indices + IntArray(top.indices.size) { top.indices[it] + stem.positions.size / 3 })
        val placed = listOf(SceneObject("a", mesh, Mat4.translation(50f, 50f, 0f)))
        assertFalse(moved(placed, sliced(box("a", 50, 50, 60, 60))))
        assertTrue(moved(placed, sliced(box("a", 75, 50, 85, 60))))
    }

    @Test fun detailsLowerThanHalfTheFirstLayerAreNotPrinted() {
        // Tabs on both sides, as on a model with anti-warping ears: with a 0.2 mm first layer the engine cuts at 0.1 mm.
        fun eared(height: Float): List<SceneObject> {
            val body = corner(Shapes.box(20f, 20f, 10f)).transformed(Mat4.translation(10f, 0f, 0f)); val ears = corner(Shapes.box(40f, 20f, height))
            val mesh = Mesh(body.positions + ears.positions, body.indices + IntArray(ears.indices.size) { ears.indices[it] + body.positions.size / 3 })
            return listOf(SceneObject("a", mesh, Mat4.translation(50f, 50f, 0f)))
        }
        assertFalse(moved(eared(0.08f), sliced(box("a", 60, 50, 80, 70))), "the ears are left out")
        assertFalse(moved(eared(0.15f), sliced(box("a", 50, 50, 90, 70))), "printed ears")
        assertTrue(moved(eared(0.15f), sliced(box("a", 60, 50, 80, 70))))
        assertFalse(moved(eared(0.15f), sliced(box("a", 60, 50, 80, 70)), firstLayer = 0.4), "a thicker first layer leaves them out too")
        assertTrue(moved(eared(0.08f), sliced(box("a", 65, 50, 85, 70))))
    }

    @Test fun aFileThatDoesNotTellRaisesNoAlarm() {
        val placed = listOf(bar("a", 50f, 60f))
        assertFalse(moved(placed, emptyMap()))
        for (json in listOf("", "{}", """{"bbox_objects":3}""", """{"bbox_objects":[{"name":"a"}]}""", """{"bbox_objects":[{"name":"a","bbox":[1,2]}]}"""))
            assertFalse(moved(placed, mapOf("Metadata/plate_1.json" to json.encodeToByteArray())), json)
        assertFalse(moved(placed, sliced(box("other", 1, 2, 3, 4))))
    }

    @Test fun oneUnreadableEntryDoesNotHideTheOthers() {
        val placed = listOf(bar("a", 50f, 60f))
        val broken = arrayOf("""{"bbox":[1,2,3,4]}""", """{"name":null,"bbox":[1,2,3,4]}""", """{"name":"a"}""", """{"name":"a","bbox":["left",2,3,4]}""",
            "null", "3", """{"name":"a","bbox":null}""", """{"name":"a","bbox":{}}""", """{"name":{},"bbox":[1,2,3,4]}""")
        assertFalse(moved(placed, sliced(*broken, box("a", 50, 60, 90, 80))))
        assertTrue(moved(placed, sliced(*broken, box("a", 70, 60, 110, 80))))
    }

    private fun tower(vararg b: Number) = """{"id":1000,"name":"wipe_tower","bbox":[${b.joinToString()}]}"""
    private fun inside(vararg boxes: String) = PlateLayout.insideTower(sliced(*boxes).values.single())

    @Test fun anObjectInsideThePrimeTowerIsRefused() {
        val said = "\"a\" stands where the prime tower prints: X 15 to 50 mm, Y 220 to 246 mm. Move it away from there and slice again."
        assertEquals(said, inside(box("a", 29, 223, 35, 229), tower(15, 219.6, 50.4, 246)))
        assertEquals(said, inside(tower(15, 219.6, 50.4, 246), box("b", 100, 100, 120, 120), box("a", 29, 223, 35, 229)), "in any order, beside others")
        assertEquals(said, inside(box("a", 15, 219.6, 50.4, 246), tower(15, 219.6, 50.4, 246)), "as large as the tower")
        assertTrue(inside(box("", 29, 223, 35, 229), tower(15, 219.6, 50.4, 246))!!.startsWith("An object stands"))
        assertTrue(inside(box("wipe_tower", 29, 223, 35, 229), tower(15, 219.6, 50.4, 246)) != null, "an object the person named so")
    }

    /** The engines refuse what crosses the tower's outline themselves; the boxes of a tower with ribs reach far past it. */
    @Test fun anObjectThatIsNotWhollyInsideTheTowersBoxIsFine() {
        assertNull(inside(box("a", 100, 100, 120, 120), tower(15, 220, 50, 246)), "elsewhere")
        assertNull(inside(box("a", 50, 220, 70, 240), tower(15, 220, 50, 246)), "side by side")
        assertNull(inside(box("a", 213, 27, 249, 63), tower(6, 6, 234, 234)), "between the ribs of a tall tower")
        assertNull(inside(box("a", 10, 210, 60, 250), tower(15, 220, 50, 246)), "around the tower")
        for (over in listOf(box("a", 14, 223, 35, 229), box("a", 29, 219, 35, 229), box("a", 29, 223, 51, 229), box("a", 29, 223, 35, 247)))
            assertNull(inside(over, tower(15, 220, 50, 246)), "over one edge: $over")
        assertNull(inside(box("a", 29, 223, 35, 229)), "no tower")
        assertNull(inside(box("wipe_tower", 15, 220, 50, 246), box("a", 29, 223, 35, 229)), "an object the person named so is no tower")
    }

    private operator fun Mesh.plus(o: Mesh) = Mesh(positions + o.positions, indices + IntArray(o.indices.size) { o.indices[it] + vertexCount })
    private fun Mesh.at(x: Float, y: Float, z: Float = 0f) = transformed(Mat4.translation(x, y, z))

    /** The engine lists one box round all pieces of an object, so its list alone can't show one inside the tower. */
    @Test fun aPieceOfAnObjectInsideThePrimeTowerIsRefused() {
        val cube = corner(Shapes.box(6f, 6f, 6f)); val tower = tower(15, 220, 50, 246); val far = cube.at(100f, 0f)
        fun said(mesh: Mesh, x: Float = 25f, y: Float = 230f, place: Mat4 = Mat4.translation(x, y, 0f)) =
            PlateLayout.insideTower(sliced(box("a", 25, 20, 131, 236), tower).values.single(), listOf(bar("b", 100f, 100f), SceneObject("a", mesh, place)))
        assertEquals("An object stands where the prime tower prints: X 15 to 50 mm, Y 220 to 246 mm. Move it away from there and slice again.", said(cube + far))
        assertTrue(said(far + cube) != null, "in any order"); assertTrue(said(far + cube.at(0f, 0f, 30f)) != null, "at any height")
        assertTrue(said(cube + cube.at(0f, 200f), place = Mat4(floatArrayOf(0f, 1f, 0f, 0f, -1f, 0f, 0f, 0f, 0f, 0f, 1f, 0f, 231f, 230f, 0f, 1f))) != null, "turned on the plate")
        for ((x, y) in listOf(12f to 230f, 47f to 230f, 25f to 217f, 25f to 243f)) assertNull(said(cube + far, x, y), "it only reaches in, at $x, $y")
        assertNull(said(cube + far, x = 60f), "beside the tower")
        // A leg inside the tower under a bridge that leaves it is one piece, also when every triangle has corners of its own.
        val bridge = corner(Shapes.box(6f, 6f, 6f)).let { b -> Mesh(FloatArray(b.positions.size) { i -> if (i % 3 == 0 && b.positions[i] > 0f) 100f else b.positions[i] }, b.indices) }.at(0f, 0f, 6f)
        fun Mesh.loose() = Mesh(FloatArray(indices.size * 3) { positions[indices[it / 3] * 3 + it % 3] }, IntArray(indices.size) { it })
        assertNull(said(cube + bridge)); assertNull(said((cube + bridge).loose()))
        assertTrue(said((cube + far).loose()) != null)
        assertNull(PlateLayout.insideTower(sliced(box("a", 25, 20, 131, 236)).values.single(), listOf(SceneObject("a", cube, Mat4.translation(25f, 230f, 0f)))), "no tower")
    }

    @Test fun aListThatDoesNotTellRefusesNothing() {
        assertNull(PlateLayout.insideTower(null))
        for (json in listOf("", "{}", """{"bbox_objects":3}""", """{"bbox_objects":[{"name":"wipe_tower","id":1000}]}""", """{"bbox_objects":[{"name":"wipe_tower","id":"x","bbox":[1,2,9,9]},{"name":"a","bbox":[3,3,4,4]}]}"""))
            assertNull(PlateLayout.insideTower(json.encodeToByteArray()), json)
        assertTrue(inside("null", """{"name":"a"}""", box("a", 29, 223, 35, 229), tower(15, 220, 50, 246)) != null, "one unreadable entry hides nothing")
    }

    @Test fun anObjectAboveThePlateHasNoPlaceToCompare() =
        assertFalse(moved(listOf(SceneObject("a", corner(Shapes.box(40f, 20f, 10f)), Mat4.translation(50f, 60f, 5f))), sliced(box("a", 1, 2, 3, 4))))
}

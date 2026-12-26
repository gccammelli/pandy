// SPDX-License-Identifier: MIT
// Copyright (c) Giancarlo Cammelli
package io.github.gccammelli.pandy.studio.slicer

import io.github.gccammelli.pandy.studio.io.SceneObject
import io.github.gccammelli.pandy.studio.model.Mat4
import io.github.gccammelli.pandy.studio.model.Mesh
import io.github.gccammelli.pandy.studio.model.Shapes
import kotlin.test.Test
import kotlin.test.assertFalse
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

    @Test fun anObjectAboveThePlateHasNoPlaceToCompare() =
        assertFalse(moved(listOf(SceneObject("a", corner(Shapes.box(40f, 20f, 10f)), Mat4.translation(50f, 60f, 5f))), sliced(box("a", 1, 2, 3, 4))))
}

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
    private fun box(name: String, vararg b: Number) = """{"id":1,"name":"$name","bbox":[${b.joinToString()}]}"""
    private fun sliced(vararg boxes: String) = mapOf("Metadata/plate_1.json" to """{"bbox_objects":[${boxes.joinToString()}]}""".encodeToByteArray())

    @Test fun objectsPrintedWhereTheyStandAreFine() {
        val placed = listOf(bar("a", 50f, 60f), bar("b", 150f, 160f))
        assertFalse(PlateLayout.moved(placed, sliced(box("a", 50, 60, 90, 80), box("b", 150, 160, 190, 180))))
        assertFalse(PlateLayout.moved(placed, sliced(box("b", 150, 160, 190, 180), box("a", 50.3, 60.3, 89.7, 79.7), box("wipe_tower", 12, 217, 25, 230))), "in any order, with a prime tower")
        assertFalse(PlateLayout.moved(placed, sliced(box("a", 45, 55, 95, 85), box("b", 145, 155, 195, 185))), "with a brim")
        assertFalse(PlateLayout.moved(placed, sliced(box("a", 50, 60, 80, 80), box("b", 150, 160, 190, 180))), "with an end too thin to print")
    }

    @Test fun aMovedOrTurnedObjectIsNoticed() {
        val placed = listOf(bar("a", 50f, 60f), bar("b", 150f, 160f))
        assertTrue(PlateLayout.moved(placed, sliced(box("a", 50, 60, 90, 80), box("b", 152, 160, 192, 180))), "2 mm right")
        assertTrue(PlateLayout.moved(placed, sliced(box("a", 50, 40, 90, 60), box("b", 150, 160, 190, 180))), "toward the front")
        assertTrue(PlateLayout.moved(placed, sliced(box("a", 60, 50, 80, 90), box("b", 150, 160, 190, 180))), "turned on the spot")
    }

    @Test fun objectsWithTheSameNameMaySwap() {
        val placed = listOf(bar("a", 50f, 60f), bar("a", 150f, 160f))
        assertFalse(PlateLayout.moved(placed, sliced(box("a", 150, 160, 190, 180), box("a", 50, 60, 90, 80))))
        assertTrue(PlateLayout.moved(placed, sliced(box("a", 150, 160, 190, 180), box("a", 70, 60, 110, 80))))
    }

    @Test fun onlyWhatTouchesThePlateCounts() {
        // The engine's box is the first layer's: the top of this one reaches further right.
        val stem = corner(Shapes.box(10f, 10f, 10f)); val top = corner(Shapes.box(60f, 10f, 5f)).transformed(Mat4.translation(0f, 0f, 10f))
        val mesh = Mesh(stem.positions + top.positions, stem.indices + IntArray(top.indices.size) { top.indices[it] + stem.positions.size / 3 })
        val placed = listOf(SceneObject("a", mesh, Mat4.translation(50f, 50f, 0f)))
        assertFalse(PlateLayout.moved(placed, sliced(box("a", 50, 50, 60, 60))))
        assertTrue(PlateLayout.moved(placed, sliced(box("a", 75, 50, 85, 60))))
    }

    @Test fun aFileThatDoesNotTellRaisesNoAlarm() {
        val placed = listOf(bar("a", 50f, 60f))
        assertFalse(PlateLayout.moved(placed, emptyMap()))
        for (json in listOf("", "{}", """{"bbox_objects":3}""", """{"bbox_objects":[{"name":"a"}]}""", """{"bbox_objects":[{"name":"a","bbox":[1,2]}]}"""))
            assertFalse(PlateLayout.moved(placed, mapOf("Metadata/plate_1.json" to json.encodeToByteArray())), json)
        assertFalse(PlateLayout.moved(placed, sliced(box("other", 1, 2, 3, 4))))
    }
}

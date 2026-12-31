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

    private val tower = """{"id":1000,"name":"wipe_tower","bbox":[15,219.6,50.4,246]}"""
    private val here = "X 15 to 50 mm, Y 220 to 246 mm"
    /** One layer: the lines of each feature, each line "x y x y". The tower's stand 0.8 mm apart. */
    private fun layer(vararg lines: Pair<String, String>) = "; CHANGE_LAYER\n; Z_HEIGHT: 0.2\n" + lines.joinToString("") { (feature, l) ->
        "; FEATURE: $feature\n" + l.split(", ").joinToString("") { it.split(' ').let { (x, y, toX, toY) -> "G1 X$x Y$y F9000\nG1 X$toX Y$toY E.5\n" } } }
    private val towerLines = "Prime tower" to (0..20).joinToString { "18 ${222 + it} 48 ${222 + it}" }
    private val hollow = "Prime tower" to "18 222 48 222, 48 222 48 244, 48 244 18 244, 18 244 18 222"
    private fun inside(gcode: CharSequence, vararg boxes: String = arrayOf(box("a", 29, 223, 35, 229), tower)) = PlateLayout.insideTower(sliced(*boxes).values.single(), "M83\n$gcode")

    @Test fun whatPrintsWhereThePrimeTowerDoesIsRefused() {
        val said = "stands where the prime tower prints: $here. Move it away from there and slice again."
        val pin = "Outer wall" to "29 223 35 223, 35 223 35 229"
        assertEquals("\"a\" $said", inside(layer(towerLines, pin)))
        assertEquals("\"a\" $said", inside(layer(pin, towerLines)), "whatever comes first")
        assertEquals("\"a\" $said", inside(layer(towerLines, pin), tower, box("b", 100, 100, 120, 120), box("a", 29, 223, 35, 229)))
        assertEquals("An object $said", inside(layer(towerLines, pin), box("", 29, 223, 35, 229), tower))
        // Loose pieces, or an arch with a leg in the tower: one box, which is larger than the tower's.
        assertEquals("An object $said", inside(layer(towerLines, "Inner wall" to "129 23 135 23") + layer(towerLines, pin), box("a", 29, 23, 135, 229), tower))
        assertTrue(inside(layer(towerLines, "Support" to "29 223 35 223")) != null)
        assertTrue(inside(layer(towerLines, pin).replace("\n", "\r\n")) != null)
    }

    @Test fun whatDoesNotPrintInTheTowerIsFine() {
        val pin = "Outer wall" to "29 223 35 223, 35 223 35 229"
        assertNull(inside(layer(towerLines, "Outer wall" to "100 100 120 100, 60 200 60 250")), "beside the tower")
        assertNull(inside(layer(hollow, "Outer wall" to "29 226 35 226, 35 226 35 232")), "in a hollow tower")
        assertNull(inside(layer(towerLines) + layer(pin)), "above the tower")
        assertNull(inside(layer(towerLines, "Outer wall" to "48.4 230 60 230")), "it only touches")
        assertNull(inside(layer(towerLines, "Custom" to "29 223 35 223", "Skirt" to "29 224 35 224")))
        assertNull(inside("; FEATURE: Outer wall\nG1 X29 Y223\nG1 X35 Y223 E1\n" + layer(towerLines)), "before the first layer")
        assertNull(inside(layer(towerLines) + "; FEATURE: Outer wall\nG1 X29 Y223\nG1 X35 Y223\nG1 X29 Y223 E-1\nG1 E1\nG4 X30 E1\nG1\nG\n\nM400\n"), "moves that print nothing")
        assertNull(inside(layer(towerLines, pin), box("a", 29, 223, 35, 229)), "no tower")
        assertNull(inside(layer(towerLines, pin), """{"id":1,"name":"wipe_tower","bbox":[15,220,50,246]}"""), "an object the person named so is no tower")
        assertNull(PlateLayout.insideTower(null, layer(towerLines, pin)))
    }

    /** What G-code may also be written like: arcs, coordinates from the last place, E counted on, the tower's lines by its marks. */
    @Test fun everyKindOfMoveCounts() {
        fun after(moves: String) = inside(layer(towerLines) + "; FEATURE: Outer wall\n$moves\n")
        assertTrue(after("G1 X30 Y230\nG2 X30 Y230 I4 J0 E1") != null, "a full circle"); assertTrue(after("G1 X30 Y230\nG3 X30 Y230 I4 J0 E1") != null)
        assertTrue(after("G1 X30 Y230\nG3 X38 Y230 I4 J0 E1") != null, "half of one"); assertTrue(after("G1 X30 Y230\nG2 X38 Y230 I4 E1") != null)
        assertTrue(after("G1 X30 Y230\nG2 X30 Y230 J4 E1") != null); assertNull(after("G1 X130 Y130\nG2 X130 Y130 I4 J0 E1"))
        assertTrue(after("G1 X14 Y256\nG3 X60 Y256 I23 J0 E1") != null, "through the tower"); assertNull(after("G1 X14 Y256\nG2 X60 Y256 I23 J0 E1"), "round the back of it")
        assertTrue(after("G1 X30 Y230\nG2 X36 Y230 E1") != null, "an arc without a centre is a line")
        assertTrue(after("G1 X30 Y230\nG91\nG1 X6 E1") != null); assertNull(after("G1 X130 Y230\nG91\nG1 X6 Y-1 E1\nG90\nG1 X130 E1"))
        assertTrue(after("G1 X-30 Y+230\nG92 X30 Y230\nG1 X36 E1") != null, "a shifted place")
        assertTrue(after("M82\nG92 E5\nG1 X30 Y230\nG1 X36 E5.5") != null); assertNull(after("M82\nG92 E5\nG1 X30 Y230\nG1 X36 E4.5\nG1 X30 E4.5"))
        // Lines that end just inside the squares round the tower, or reach out of them on every side, and quarters of a circle.
        for (l in listOf("10 233 14 233", "51 233 60 233", "30 210 30 218", "30 248 30 255", "13 217 14 218", "0 233 14 233"))
            assertNull(inside(layer(hollow, "Outer wall" to l)), l)
        for (move in listOf("G2 X34 Y234 I4 J0", "G3 X34 Y226 I4 J0", "G2 X34 Y226 I4 J0", "G3 X34 Y234 I4 J0")) assertTrue(after("G1 X30 Y230\n$move E1") != null, move)
        for (l in listOf("G2 X90 Y230 I2 J0", "G2 X4 Y230 I-2 J0", "G2 X30 Y200 I0 J-2", "G2 X30 Y290 I0 J2")) assertNull(after(l.split(' ').let { (_, x, y) -> "G1 $x $y\n$l E1" }), l)
        // Written otherwise: no spaces, one direction only, no end of line. Commands that aren't moves, and numbers that aren't.
        assertTrue(after("G1X30Y230\nG1X36E1") != null); assertTrue(after("G1 X30 Y226\nG1 Y232 E1") != null)
        assertTrue(inside((layer(towerLines) + "; FEATURE: Outer wall\nG1 X30 Y230\nG1 X36 E1")) != null)
        assertNull(after("G1 X30 Y230\nG0 X36 E1\nG29.1 X30 E1\nG380 X36 E1\nG-1 X30 E1\nG1 X. E1\nG1 X/ E1\nG1 X: E1"))
        assertTrue(after("G1 X30.0.5 Y230\nG1 X36 E1") != null)
        assertTrue(after("G1 X30 Y230\nG2 I4 E1") != null, "a full circle without a place"); assertTrue(after("G1 X30 Y230\nG3 J4 E1") != null)
        assertNull(after("G1 X30 Y230\nG1 X30 E1\nG2 I0 J0 E1\nG1 I4 E1"), "nothing but filament")
        // E is followed while it is relative, too: after M82 it goes on from there, up as much as down.
        assertNull(after("G92 E0\nG1 X100 Y100\nG1 X120 E30\nM82\nG1 X30 Y230\nG1 X36 E20")); assertTrue(after("G92 E30\nG1 X100 Y100\nG1 E-20\nM82\nG1 X30 Y230\nG1 X36 E20") != null)
        val marked = "; CHANGE_LAYER\n; WIPE_TOWER_START\nG1 X20 Y230\nG1 X40 Y230 E1\n; WIPE_TOWER_END\n"
        assertNull(inside(marked)); assertTrue(inside(marked + "; FEATURE: Outer wall\nG1 X30 Y230\nG1 X36 Y230 E1\n") != null)
    }

    @Test fun aPlateWithATowerThatCannotBeCheckedIsRefused() {
        val said = "Pandy couldn't check whether something prints in the prime tower's place: $here. Keep that place free and slice again."
        assertEquals(said, inside("")); assertEquals(said, inside(layer("Outer wall" to "100 100 120 100")), "no line of the tower")
        val broken = object : CharSequence by "G1" { override fun get(index: Int): Char = throw Error("out of memory") }
        assertEquals(said, PlateLayout.insideTower(sliced(tower).values.single(), broken))
        for (odd in listOf("50,220,15,246", "0,0,9e9,9e9")) assertTrue("couldn't check" in inside(layer(towerLines), """{"id":1000,"name":"wipe_tower","bbox":[$odd]}""")!!)
        assertNull(PlateLayout.insideTower(sliced(box("a", 1, 2, 3, 4)).values.single(), broken), "without a tower nothing is read")
    }

    @Test fun aListThatCannotBeReadIsRefusedAndOneWithoutATowerIsNot() {
        val gcode = layer(towerLines, "Outer wall" to "29 223 35 223")
        for (json in listOf("", "not JSON", "{}", """{"bbox_objects":3}""", """{"bbox_objects":[null]}""", """{"bbox_objects":[{"name":"wipe_tower","id":1000}]}""", """{"bbox_objects":[{"name":"wipe_tower","id":1000,"bbox":[15,220]}]}"""))
            assertEquals("Pandy couldn't check whether something prints in the prime tower's place: the plate's list of objects can't be read. Slice again.", PlateLayout.insideTower(json.encodeToByteArray(), gcode), json)
        for (json in listOf("""{"bbox_objects":[]}""", """{"bbox_objects":[{"name":"wipe_tower","id":"x","bbox":[1,2,9,9]},{"name":"a","bbox":[3,3,4,4]},{"id":1000}]}"""))
            assertNull(PlateLayout.insideTower(json.encodeToByteArray(), gcode), json)
        assertTrue(inside(gcode, """{"name":"a"}""", box("a", 29, 223, 35, 229), tower) != null, "an odd object hides nothing")
    }

    /** With "No sparse layers" the tower is printed lower than the layer it belongs to, so comparing layer by layer says nothing. */
    @Test fun aTowerWithoutSparseLayersIsRefused() {
        fun said(settings: String, vararg boxes: String = arrayOf(tower)) = PlateLayout.insideTower(sliced(*boxes).values.single(), "M83\n" + layer(towerLines), settings.encodeToByteArray())
        assertEquals("Pandy can't check for collisions with \"No sparse layers\" on the prime tower. Turn it off and slice again.", said("""{"wipe_tower_no_sparse_layers":"1"}"""))
        for (off in listOf("""{"wipe_tower_no_sparse_layers":"0"}""", """{"wipe_tower_no_sparse_layers":["1"]}""", "{}", "[]")) assertNull(said(off), off)
        assertNull(said("""{"wipe_tower_no_sparse_layers":"1"}""", box("a", 100, 100, 120, 120)), "no tower")
    }

    @Test fun aTowerPastThePlatesEdgeIsRefused() {
        fun said(area: String) = PlateLayout.insideTower(sliced(tower).values.single(), "M83\n" + layer(towerLines), area.encodeToByteArray())
        fun plate(left: Int, front: Int, right: Int, back: Int) = """{"printable_area":["${left}x$front","${right}x$front","${right}x$back","${left}x$back"]}"""
        assertNull(said(plate(0, 0, 256, 256))); assertNull(said(plate(15, 219, 51, 246)), "up to the edge")
        for (small in listOf(plate(16, 0, 256, 256), plate(0, 220, 256, 256), plate(0, 0, 50, 256), plate(0, 0, 256, 245)))
            assertEquals("The prime tower reaches past the edge of the plate: $here. Use fewer filaments or a lower plate and slice again.", said(small), small)
        for (unknown in listOf("", "{}", """{"printable_area":[]}""", """{"printable_area":["0"]}""", """{"printable_area":["axb"]}""")) assertNull(said(unknown), unknown)
    }

    @Test fun anObjectAboveThePlateHasNoPlaceToCompare() =
        assertFalse(moved(listOf(SceneObject("a", corner(Shapes.box(40f, 20f, 10f)), Mat4.translation(50f, 60f, 5f))), sliced(box("a", 1, 2, 3, 4))))
}

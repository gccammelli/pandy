// SPDX-License-Identifier: MIT
// Copyright (c) Giancarlo Cammelli
package io.github.gccammelli.pandy.studio.slicer

import io.github.gccammelli.pandy.studio.model.P2
import io.github.gccammelli.pandy.studio.model.Planar
import kotlin.random.Random
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class SequenceGcodeTest {
    private val x1 = Plates.X1
    private val far = x1.radius + 1
    private fun problems(g: String) = SequenceGcode.problems(g)

    @Test fun readsTheConfigBlock() {
        val s = SequenceGcode.settings(Plates.HEADER)
        assertEquals(x1, s.clearance); assertEquals("by object", s.sequence)
        assertEquals(256.0, s.maxX); assertEquals(0.0, s.minY)
        // Without a config block every "; key = value" line counts; without a printable area the whole plane does.
        val bare = SequenceGcode.settings("; printer_model = Bambu Lab A1 mini\nG1 X1\n")
        assertEquals(Clearance.KNOWN["Bambu Lab A1 mini"], bare.clearance); assertEquals(null, bare.sequence); assertTrue(bare.maxX > 1e8)
        // A blank printer_model: the inherited system printer names it.
        assertEquals("Bambu Lab X1 Carbon", SequenceGcode.printerModel(mapOf("printer_model" to "", "inherits_group" to "\"0.20mm Standard @BBL X1C\";\"Bambu PLA Basic @BBL X1C\";\"Bambu Lab X1 Carbon 0.4 nozzle\"")))
        assertEquals(null, SequenceGcode.printerModel(mapOf("inherits_group" to "\"My printer 0.4 nozzle\"")))
        assertEquals(null, SequenceGcode.printerModel(emptyMap()))
        assertEquals("Bambu Lab P1S", SequenceGcode.printerModel(mapOf("printer_model" to "\"Bambu Lab P1S\"")))
    }

    @Test fun printingByObjectFarEnoughApartPasses() {
        val plate = listOf(Plates.box("a", 20.0, 20.0, 10.0, 10.0, 20.0), Plates.box("b", 30.0 + far, 20.0, 10.0, 10.0, 60.0))
        assertEquals(emptyList(), problems(Plates.slice(plate)))
    }

    @Test fun printingByLayerPasses() {
        // Two objects 5 mm apart, layer by layer: nothing printed is ever above the nozzle.
        val a = Plates.box("a", 20.0, 20.0, 10.0, 10.0, 6.0); val b = Plates.box("b", 35.0, 20.0, 10.0, 10.0, 12.0)
        val g = StringBuilder(Plates.HEADER)
        var z = 0.2
        while (z <= 12.0) {
            g.append("; CHANGE_LAYER\nG1 Z$z\n")
            for ((i, o) in listOf(a, b).withIndex()) if (z <= o.height) {
                g.append("; start printing object, unique label id: $i\nG1 X${o.hull[0].x} Y${o.hull[0].y}\n")
                for (p in o.hull.drop(1) + o.hull[0]) g.append("G1 X${p.x} Y${p.y} E0.4\n")
                g.append("G1 Z${z + 0.4}\n; stop printing object, unique label id: $i\nG1 Z$z\n")
            }
            z += 1.0
        }
        assertEquals(emptyList(), problems(g.toString()))
    }

    @Test fun objectsTooCloseAreRefused() {
        val plate = listOf(Plates.box("a", 20.0, 20.0, 10.0, 10.0, 20.0), Plates.box("b", 30.0 + 40.0, 20.0, 10.0, 10.0, 10.0))
        val p = problems(Plates.slice(plate))
        assertTrue(p.isNotEmpty() && p.first().contains("the toolhead, 68 mm round the nozzle") && p.first().contains("1st object printed, which is 20 mm tall"), "$p")
    }

    @Test fun withinTheAllowanceAndJustOutsideIt() {
        for ((gap, ok) in listOf(x1.radius - SequenceGcode.SLACK + 0.01 to true, x1.radius - SequenceGcode.SLACK - 0.01 to false)) {
            val plate = listOf(Plates.box("a", 20.0, 20.0, 10.0, 10.0, 20.0), Plates.box("b", 30.0 + gap, 20.0, 10.0, 10.0, 10.0))
            assertEquals(ok, problems(Plates.slice(plate)).isEmpty(), "gap $gap")
        }
    }

    @Test fun nozzleBesideLowObjects() {
        // Both lower than the nozzle: only its own width counts.
        val plate = listOf(Plates.box("a", 20.0, 20.0, 10.0, 10.0, 3.0), Plates.box("b", 30.0 + 5.0, 20.0, 10.0, 10.0, 3.0))
        assertEquals(emptyList(), problems(Plates.slice(plate)))
        val touching = listOf(Plates.box("a", 20.0, 20.0, 10.0, 10.0, 3.0), Plates.box("b", 30.0 + 2.0, 20.0, 10.0, 10.0, 3.0))
        assertTrue(problems(Plates.slice(touching)).single().contains("the nozzle, at Z 0.2 mm, comes within 2 mm"))
        // Just above the nozzle tip the nozzle is narrower: 0.4 mm of print beside it, 1.2 mm away, is fine.
        val low = listOf(Plates.box("a", 20.0, 20.0, 10.0, 10.0, 0.6), Plates.box("b", 31.2, 20.0, 10.0, 10.0, 0.6))
        assertEquals(emptyList(), problems(Plates.slice(low, layer = 0.4)))
    }

    @Test fun theRodOverAnEarlierObject() {
        // Taller than the rod, level in Y with what prints next, though far enough apart for the toolhead.
        val plate = listOf(Plates.box("a", 20.0, 20.0, 10.0, 10.0, x1.heightToRod + 5), Plates.box("b", 30.0 + far, 20.0, 10.0, 10.0, 5.0))
        assertTrue(problems(Plates.slice(plate)).single().contains("gantry rod"))
        // Apart in Y by more than the rod's reach: fine up to the top of the toolhead.
        val apart = listOf(Plates.box("a", 20.0, 20.0, 10.0, 10.0, x1.heightToLid - 1), Plates.box("b", 30.0 + far, 30.0 + far, 10.0, 10.0, 5.0))
        assertEquals(emptyList(), problems(Plates.slice(apart, layer = 2.0)))
        val over = listOf(Plates.box("a", 20.0, 20.0, 10.0, 10.0, x1.heightToLid + 1), Plates.box("b", 30.0 + far, 30.0 + far, 10.0, 10.0, 5.0))
        assertTrue(problems(Plates.slice(over, layer = 2.0)).any { it.contains("is lower than the 1st object printed") })
    }

    @Test fun travellingLowBetweenObjects() {
        // Three objects: the tall one first, then a short one; travelling on from the short one at its own height
        // instead of the tallest's crosses the tall one.
        val tall = Plates.box("tall", 120.0, 20.0, 10.0, 10.0, 30.0)
        val short = Plates.box("short", 120.0 - far - 10, 120.0, 10.0, 10.0, 5.0)
        val last = Plates.box("last", 120.0 + far + 10, 20.0 + 0.0, 10.0, 10.0, 5.0)
        val plate = listOf(tall, short, last)
        assertEquals(emptyList(), SequentialPlate.check(plate, x1))
        val sane = problems(Plates.slice(plate))
        assertTrue(sane.none { "toolhead" in it || "nozzle" in it }, "$sane")
        val buggy = problems(Plates.slice(plate) { _, previous -> previous.height + 0.4 })
        assertTrue(buggy.any { "the toolhead" in it && "1st object printed, which is 30 mm tall" in it }, "$buggy")
    }

    @Test fun relativeMovesArcsAndResets() {
        val start = Plates.HEADER + "; start printing object, unique label id: 1\nG1 Z0.2\nG1 X20 Y20\n"
        // A 20 mm tall column at (20, 20), then the head comes down beside it in relative moves.
        val column = (1..100).joinToString("") { "G1 Z${it * 0.2}\nG1 X20.5 Y20 E0.1\nG1 X20 Y20 E0.1\n" } + "; stop printing object, unique label id: 1\n"
        val down = "G91\nG1 X60\nG1 Z-19\nG90\n"
        assertTrue(problems(start + column + down).any { "toolhead" in it })
        // The same with an arc swinging past the column.
        val arc = "G1 Z25\nG1 X100 Y20\nG1 Z1\nG3 X100 Y20 I-40 J0\n"
        assertTrue(problems(start + column + arc).any { "toolhead" in it })
        // G92 sets the position without moving: no move, no problem.
        // G92 moving the coordinates once something is printed: Pandy cannot follow the print, so it is refused.
        assertTrue(problems(start + column + "G1 Z25\nG92 Z0\nM104 S0\n").single().contains("G92 moves the coordinates"))
        assertEquals(emptyList(), problems(start + column + "G1 Z25\nG92 E0\nM104 S0\n"))
        // Extruding in absolute E counts only when E grows; the column's material is there either way.
        assertTrue(problems(start + "M82\nG92 E0\n" + (1..100).joinToString("") { "G1 Z${it * 0.2}\nG1 X20.5 Y20 E${it * 2}\nG1 X20 Y20 E${it * 2 + 1}\n" } +
            "G1 E0\n; stop printing object, unique label id: 1\n" + down).any { "toolhead" in it })
    }

    @Test fun commandsThatMoveOnTheirOwn() {
        val base = Plates.slice(listOf(Plates.box("a", 20.0, 20.0, 10.0, 10.0, 20.0), Plates.box("b", 30.0 + far, 20.0, 10.0, 10.0, 10.0)))
        // Inserted while the second object's first layer prints, below the first object's top.
        val at = base.indexOf("E0.5\n", base.indexOf("unique label id: 11")) + 5
        fun with(cmd: String) = problems(base.substring(0, at) + cmd + "\n" + base.substring(at))
        assertTrue(with("G28").first().contains("G28 drives the nozzle down to the bed after 20 mm"))
        assertTrue(with("G29 A").first().contains("G29"))
        assertTrue(with("G380 S3 Z-5").first().contains("G380"))
        assertTrue(with("T1").first().contains("T1 may move the toolhead"))
        assertTrue(with("M620.1 X10 Y20 F21000 P0").first().contains("M620.1"))
        assertTrue(with("M976 S1 P1").first().contains("first-layer scan"))
        assertTrue(with("M1234 S1").first().contains("M1234 may move the toolhead"))
        assertTrue(with("G28 X").first().contains("G28 may move the toolhead"))
        assertTrue(with("G2 X100 Y100 R30").first().contains("G2"))
        // Known to stay put.
        for (cmd in listOf("M400", "M106 P2 S255", "M104 S220", "M620.1 E F523 T240", "M1002 judge_flag timelapse_record_flag", "M622 J1", "G4 P100", "M971 S11 C10 O0", "G92 E0", "M73 P50 R10"))
            assertEquals(emptyList(), with(cmd), cmd)
    }

    /** A 20 mm column, printed on [model], with the nozzle 0.4 mm above it, as the makers' end codes begin. */
    private fun finished(model: String) = Plates.HEADER.replace("Bambu Lab X1 Carbon", model) +
        "; CHANGE_LAYER\n; start printing object, unique label id: 1\nG1 Z0.2\nG1 X20 Y20\n" +
        (1..100).joinToString("") { "G1 Z${it * 0.2}\nG1 X20.5 Y20 E0.1\nG1 X20 Y20 E0.1\n" } + "; stop printing object, unique label id: 1\nG90\nG1 Z20.4 F900\n"

    @Test fun theP3CsEndCodeMovesAwayFromThePrint() {
        // The moves of Bambu Studio 02.09.02.65's end code for the P3C, in its order.
        val end = "M1002 judge_flag timelapse_record_flag\nM622 J1\n    G150.3\n    M400\n    M991 S0 P-1\nM623\nM17 S\nM17 Z0.45\nG90\n" +
            "G380 S2 Z30 F900 P15000\nM400 P100\nM17 R\nM620 S65535\nT65535\nM621 S65535\nG150.1\nM650.1 P\nG90\nG1 Y256.5 F60000\n" +
            "G1 X204.5 F60000\nG1 Y275.5 F9000\nG1 X204.5 F3000\nM650 J\nM400\nG90\nG380 S2 Z155 F900 P15000\nM400 P100\nM18\n"
        assertEquals(emptyList(), problems(finished("Bambu Lab P3C") + end))
        // Near the top of its reach it goes to 261 mm, however little that is above the print.
        assertEquals(emptyList(), problems(finished("Bambu Lab P3C").replace("G1 Z20.4 F900\n", "G1 Z260.4 F900\nG380 S2 Z261 F900 P15000\n")))
        // No other printer's end code has it, so there it stays refused.
        for (model in Clearance.KNOWN.keys - "Bambu Lab P3C" + "Another printer")
            assertTrue(problems(finished(model) + "G380 S2 Z30 F900 P15000\n").single().contains("G380 drives the nozzle down to the bed after 20 mm"), model)
    }

    @Test fun anyOtherG380IsRefusedOnTheP3CToo() {
        val print = finished("Bambu Lab P3C")
        for (g in listOf(
            "G380 S2 Z19 F900 P15000", "G380 S2 Z0 F900 P15000", "G380 S2 Z-5 F900 P15000", // down
            "G380 S2 Z20.4 F900 P15000", // nowhere
            "G91\nG380 S2 Z30 F900 P15000", "G91\nG380 S2 Z-12 F1200", // relative
            "M622 J1\nG380 S2 Z30 F900 P15000\nM623", // may be skipped
            // Not in Bambu Studio's exact form.
            "G380", "G380 S3 Z30 F900 P15000", "G380 Z30 F900 P15000", "G380 S2 F900 P15000", "G380 S2 Z F900 P15000",
            "G380 S2 Z30", "G380 S2 Z30 F1200 P15000", "G380 S2 Z30 F900 P1", "G380 S2 X10 Z30 F900 P15000", "G380 S2 Z30 F900 P15000 E1",
            "G380 S2 Z5 Z30 F900 P15000", "G380 S2 Z3e1 F900 P15000", "G380 S2 Z0x1Ep0 F900 P15000", "G380 S2 Z+30 F900 P15000", "G380 S2 Z${"9".repeat(400)} F900 P15000",
            "G380 S2 Z30 F900 P15000*71", "G380 S2 Z30 F900 P15000*71 Z0", "N5 G380 S2 Z30 F900 P15000",
        )) assertTrue(problems(print + g + "\n").any { "G380 drives the nozzle down to the bed" in it }, g)
        // A comment after it, or a line end from Windows, changes nothing.
        for (g in listOf("  G380 S2 Z30.25 F900 P15000 ; away", "G380 S2 Z30 F900 P15000\r")) assertEquals(emptyList(), problems(print + g + "\n"), g)
        // With the nozzle below the top of the print, even upwards.
        val base = Plates.slice(listOf(Plates.box("a", 20.0, 20.0, 10.0, 10.0, 20.0), Plates.box("b", 30.0 + 120, 20.0, 10.0, 10.0, 10.0))).replace("Bambu Lab X1 Carbon", "Bambu Lab P3C")
        val at = base.indexOf("E0.5\n", base.indexOf("unique label id: 11")) + 5
        assertTrue(problems(base.substring(0, at) + "G380 S2 Z30 F900 P15000\n" + base.substring(at)).any { "G380 drives the nozzle down to the bed" in it })
        // It may have stopped early: what follows is judged from where it started, and from a place not known.
        assertTrue(problems(print + "G380 S2 Z155 F900 P15000\nG91\nG1 Z-10\n").single().contains("the head's position is not known"))
        assertTrue(problems(print + "G380 S2 Z155 F900 P15000\nG1 X100 Z5\n").single().contains("the head's position is not known"))
        assertTrue(problems(print + "G380 S2 Z155 F900 P15000\nG28\n").single().contains("G28 drives the nozzle down"))
    }

    @Test fun theP3CsG380OnlyEverGoesUp() {
        val print = finished("Bambu Lab P3C")
        fun away(z: Int) = "G380 S2 Z$z F900 P15000\n"
        fun refused(g: String) = problems(print + g).any { "G380 drives the nozzle down to the bed" in it }
        assertEquals(emptyList(), problems(print + away(30) + "G1 X100 Y200\n" + away(155)))
        // It may be at the height the one before named, or where a block took it that the printer may skip.
        assertTrue(refused(away(60) + away(30))); assertTrue(refused(away(60) + away(60)))
        assertTrue(refused(away(60) + "G91\nG1 Z50\nG90\n" + away(100)))
        assertTrue(refused("M622 J1\nG1 Z100\nM623\n" + away(30)))
        assertTrue(refused("M622 J1\nG91\nG1 Z50\nG90\nM623\n" + away(60)))
        assertTrue(refused(away(60) + "M622 J1\nG1 Z80\nM623\n" + away(70)))
        // Just above the highest of these is enough.
        assertEquals(emptyList(), problems(print + away(60) + away(61)))
        assertEquals(emptyList(), problems(print + away(60) + "M622 J1\nG1 Z80\nM623\n" + away(81)))
        // Nor within the rounding of the print's top, nor after a nested block that may be skipped on its own.
        assertTrue(refused("G1 Z19.98\n" + away(20).replace("Z20", "Z19.99")))
        assertTrue(refused("M622 J1\nG91\nG1 Z-10\nM622 J1\nG1 Z10\nM623\nG90\nM623\n" + away(30)))
        // Once a move names the height it counts from there, also from a lower one above the print.
        assertEquals(emptyList(), problems(print + away(60) + "G1 Z25\n" + away(30)))
        assertEquals(emptyList(), problems(print + "M622 J1\nG1 Z100\nM623\nG1 Z25\n" + away(30)))
        assertEquals(emptyList(), problems(print + away(60) + "G91\nG1 Z5\nG90\n" + away(70)))
    }

    @Test fun theHeightIsAlsoFollowedBeforeAnythingIsPrinted() {
        val begun = finished("Bambu Lab P3C").substringBefore("; CHANGE_LAYER") + "; CHANGE_LAYER\nG90\nM83\n"
        fun away(z: Int) = "G380 S2 Z$z F900 P15000\n"
        // Nothing is printed yet, so this G380 isn't reported, but it may go down: what is laid next has no known top.
        val lost = "M622 J1\nG1 Z155\nM623\n" + away(61) + "G1 X80 Y20 E2\n"
        assertTrue(problems(begun + lost + "G1 Z25\nG1 X150 Y150\nG1 X20 Y20\n").any { "material is laid from a height Pandy does not know" in it })
        assertEquals(emptyList(), problems(begun + "M622 J1\nG1 Z155\nM623\n" + away(61) + "G1 Z0.2\nG1 X80 Y20 E2\n"))
        // Nor does the start sequence's own G380 leave a known height, until the print's first move names one.
        val start = finished("Bambu Lab P3C").substringBefore("; CHANGE_LAYER") + "G28\nG29\nG90\nM83\nG1 Z2\n" + away(60) + "G1 X60 Y-1 E5\n; CHANGE_LAYER\n"
        assertTrue(problems(start + "G1 X20 Y20 E1\n").single().contains("from a height Pandy does not know"))
        assertTrue(problems(start.replace(away(60), "G28\n") + "G1 X20 Y20 E1\n").single().contains("from a height Pandy does not know")) // homing neither
        assertEquals(emptyList(), problems(start + "G1 X20 Y20 Z0.2\nG1 X30 Y20 E1\n"))
        // G92 names another height for the one the head is at: refused as soon as anything is printed.
        val low = begun + "G1 X80 Y20 Z0.2\nG1 X90 Y20 E2\n"
        for (g in listOf("G92 Z40", "G92 X0", "M622 J1\nG92 Z20\nM623"))
            assertTrue(problems(low + g + "\n").any { "G92 moves the coordinates once the print has begun" in it }, g)
        assertEquals(emptyList(), problems(low + "G92 E0\n"))
        // The modes have to be known from the first layer on: whether heights and E are absolute, and an arc's plane.
        fun modes(g: String) = problems(begun + g).any { "changes the coordinate modes" in it }
        for (g in listOf("G91", "M82", "G18")) assertTrue(modes("M622 J1\n$g\nM623\n"), g)
        assertTrue(modes("G91\nM622 J1\nG90\nM623\n"))
        // If the printer skips this M82, the column is laid with E1, which would otherwise count as a retraction.
        assertTrue(modes("M622 J1\nM82\nM623\nG1 X60 Y60 Z20\nG1 X61 Y60 E1\nG1 X150 Y150\nG1 Z5\nG1 X60 Y60\n"))
        assertEquals(emptyList(), problems(begun + "M622 J1\nG91\nG1 Z1\nG90\nM82\nM83\nG18\nG17\nM623\n"))
    }

    @Test fun materialAfterABlockThatRaisedTheNozzleHasNoKnownTop() {
        // If the block runs, the material is laid 60 mm up and the last move, at 31 mm, hits it.
        for (model in listOf("Bambu Lab P3C", "Bambu Lab X1 Carbon")) {
            val g = finished(model) + "M622 J1\nG1 Z60\nM623\n"
            assertTrue(problems(g + "G1 X140 Y20 E2\nG1 X150 Y150\nG1 Z31\nG1 X140 Y20\n").any { "named only in a part of the file the printer may skip" in it }, model)
            assertEquals(emptyList(), problems(g + "G1 Z30\nG1 X140 Y20 E2\n"), model)
        }
    }

    @Test fun aSkippableBlockMayEndAHop() {
        // OrcaSlicer's smooth time-lapse on the P1 and X1 printers: the prime tower goes on without naming the height.
        fun lapse(hop: String) = "G1 Z$hop F30000\nM622 J1\nG92 E0\nG1 X65 Y245 F20000\nG17\nG2 Z20 I0.86 J0.86 P1\nG1 Y265 F3000\nM971 S11 C11 O0\nG92 E0\n" +
            "G1 X100 F5000\nG1 Y255 F20000\nM623\nG1 X121 Y224.5 F30000\nG1 E.8 F1800\nG1 X122 Y224.5 E0.1\n"
        val print = finished("Bambu Lab P1S") + "G1 X150 Y150\n"
        // As far down as the file's own hop, or a filament's.
        for ((settings, high, tooHigh) in listOf(
            Triple("z_hop = 0.4", "20.4", "20.6"), Triple("z_hop = 0.4,0.4", "20.4", "20.6"), Triple("z_hop = 5", "25", "25.2"), Triple("z_hop = 50", "25", "25.2"),
            Triple("z_hop = 0.4\n; filament_z_hop = 1.2,nil", "21.2", "21.4"), Triple("z_hop = 0.4\n; filament_z_hop = nil,\"1.2\"", "21.2", "21.4"),
            Triple("z_hop = 5\n; filament_z_hop = 0", "20", "20.2"), Triple("z_hop = 5\n; filament_z_hop = 0,0.4", "20.4", "20.6"),
            Triple("z_hop = 0.2,0.4\n; filament_z_hop = 0,nil", "20.4", "20.6"), Triple("z_hop = nil\n; filament_z_hop = -1,NaN,Infinity", "20", "20.2"), Triple("nozzle_diameter = 0.4", "20", "20.2"))) {
            val file = print.replace("; print_sequence", "; $settings\n; print_sequence")
            assertEquals(emptyList(), problems(file + lapse(high)), settings)
            assertTrue(problems(file + lapse(tooHigh)).any { "named only in a part of the file the printer may skip" in it }, settings)
        }
        // Hops that add up are no hop.
        val high = print.replace("; print_sequence", "; z_hop = 5\n; print_sequence") + "G1 Z40\n"
        val down = "M622 J1\nG91\nG1 Z-4\nG90\nM623\nG1 X121 Y200 E1\n"
        assertEquals(emptyList(), problems(high + down)); assertTrue(problems(high + down + down).any { "named only in a part of the file the printer may skip" in it })
    }

    @Test fun aSkippableBlockMayNotClimb() {
        // OrcaSlicer 2.5.4, P1S, smooth time-lapse without a Z hop: only the block climbs to the next layer. Skipped, all would be printed at the first one's height.
        fun lapse(z: String) = "; CHANGE_LAYER\nM622.1 S1\nM1002 judge_flag timelapse_record_flag\nM622 J1\nG92 E0\nG1 X65 Y245 F20000\nG17\nG2 Z$z I0.86 J0.86 P1\nG1 Y265 F3000\n" +
            "M400\nM1004 S5 P1\nM400 P300\nM971 S11 C11 O0\nG92 E0\nG1 X100 F5000\nG1 Y255 F20000\nM623\n"
        val tower = "G1 X21.025 Y224.525 F30000\nG1 E.8 F1800\nG1 X21.525 Y224.525\nG3 X19.486 Y224.678 I-1.065 J-0.522 E0.0937 F5400\n"
        // Whatever the file's highest hop: another filament may have none.
        for (hop in listOf("z_hop = 0", "z_hop = 0.4\n; filament_z_hop = 0,nil", "z_hop = 5")) {
            val start = Plates.HEADER.replace("; print_sequence", "; $hop\n; print_sequence") + "G1 Z0.2\n"
            assertEquals(emptyList(), problems(start + lapse("0.2") + tower), hop)
            val p = problems(start + lapse("0.2") + tower + lapse("0.4") + tower)
            assertTrue(p.single().contains("named only in a part of the file the printer may skip"), "$p")
            // With the height named outside the block, before the material, it is known.
            assertEquals(emptyList(), problems(start + lapse("0.2") + tower + lapse("0.4") + "G1 Z0.4\n" + tower), hop)
        }
        // A hop on some layers only (above or below a height, or for one of two filaments) names the height there, and not on the others.
        val some = Plates.HEADER.replace("; print_sequence", "; timelapse_type = 1\n; z_hop = 0.4\n; print_sequence") + "G1 Z0.6\n" + lapse("0.2") + tower + "G1 Z0.8\n" + lapse("0.4") + tower
        assertEquals(emptyList(), problems(some)); assertEquals(emptyList(), problems(some + "G1 Z1\n" + lapse("0.6") + tower))
        assertTrue(problems(some + "G1 Z0.4\n" + lapse("0.6") + tower).single().contains("the nozzle prints too low"))
        // The ways out are named where the file has a smooth time-lapse and the block climbs.
        for (type in 0..1) {
            val file = finished("Bambu Lab P1S").replace("; print_sequence", "; timelapse_type = $type\n; print_sequence") + "G1 X150 Y150\n"
            fun told(block: String) = "Slice again with the traditional time-lapse, or with a Z hop and retraction on every layer" in problems(file + "M622 J1\n$block\nM623\nG1 X151 Y150 E1\n").single()
            assertEquals(type == 1, told("G1 Z20.6")); assertTrue(!told("G1 Z20.2"))
        }
    }

    @Test fun nestedBlocksMayEachBeSkipped() {
        val print = finished("Bambu Lab X1 Carbon") + "G1 X150 Y150\n"
        // The outer one run and the inner one skipped: the head stays at 5 mm.
        assertTrue(problems(print + "M622 J1\nG1 Z5\nM622 J1\nG1 Z50\nM623\nM623\nG1 X20 Y20\n").any { "Z 5 mm" in it })
        assertTrue(problems(print + "M622 J1\nG1 Z5\nM622 J1\nG1 Z50\nM623\nG1 X20 Y20\nM623\n").any { "Z 5 mm" in it })
        // The inner one's G91, undone only in the outer one.
        assertTrue(problems(print + "M622 J1\nM622 J1\nG91\nM623\nG90\nM623\n").any { "changes the coordinate modes" in it })
        assertEquals(emptyList(), problems(print + "M622 J1\nG1 Z25\nM622 J1\nG1 Z50\nM623\nM623\nG1 X20 Y20\n"))
    }

    @Test fun theH2DsSmoothTimelapseIsReadAtItsLowestHeight() {
        // Bambu Studio 02.09.02.65's block for the H2D, from a sliced plate, with the heights it writes: 0.2 and 2.8 mm above the hop.
        fun lapse(photo: String, up: String, m9711: Boolean = true) = "M622.1 S1\nM1002 judge_flag timelapse_record_flag\nM622 J1\n        M993 A2 B2 C2\n" +
            "        M993 A0 B0 C0\n        M622.1 S0\n        M1002 set_flag smooth_safe_pos_suppoprt_flag=1\n        M1002 judge_flag smooth_safe_pos_suppoprt_flag\n" +
            "        M622 J0\n                    M83\n                    G1 Z$photo F1200\n                    M400\n" +
            (if (m9711) "                    M9711 M1 E1 Z$photo S11 C10 O0 T3000\n" else "") +
            "                    G90\n                    G1 Z$up F1200\n                    G1 Y295 F30000\n                    G1 Y265 F18000\n                    M83\n        M623\n" +
            "        M622 J1\n                M9711 M1 E1 U177 V238 Z$photo S11 C10 O0 T3000\n        M623\n        M993 A3 B3 C3\nM623\n"
        val print = finished("Bambu Lab H2D") + "M83\n"
        assertEquals(emptyList(), problems(print + lapse("20.6", "23.2") + "G1 Z20.4\nG1 X20 Y20\n"))
        // Beside the print, 2 mm below its top: if the first inner block is skipped, the second starts down there.
        val p = problems(print + "G1 X150 Y150\nG1 Z18\n" + lapse("18.2", "20.8", m9711 = false))
        assertTrue(p.single().contains("M9711 may move the toolhead and starts with the nozzle at Z 18 mm"), "$p")
    }

    @Test fun modesLeftUnsureByTheStartSequenceAreNoticed() {
        val print = finished("Bambu Lab X1 Carbon")
        fun start(g: String) = print.replace("; CHANGE_LAYER\n", "$g\n; CHANGE_LAYER\n").replace("G1 X20.5 Y20 E0.1\n", "G1 X20.5 Y20 E0.1\nG17\nG2 X20 Y20 I-0.25 J0 E0.1\n")
        fun modes(g: String) = problems(start(g)).any { "changes the coordinate modes" in it }
        for (g in listOf("G91", "M82", "G91\nG1 Z5")) assertTrue(modes("M622 J1\n$g\nM623"), g)
        // Named again outside a block, or restored in it, they are known.
        for (g in listOf("M622 J1\nG91\nG1 Z5\nM623\nG90", "M622 J1\nM82\nM623\nM83", "M622 J1\nG18\nM623\nG17", "M622 J1\nG91\nG1 Z5\nG90\nM623"))
            assertEquals(emptyList(), problems(start(g)), g)
        // Only an arc needs the plane.
        val arc = "G2 X20 Y20 I-0.25 J0 E0.1\n"
        fun plane(end: String) = problems(print.replace("; CHANGE_LAYER\n", "M622 J1\nG18\nM623\n; CHANGE_LAYER\n") + end)
        assertEquals(emptyList(), plane("")); assertTrue(plane(arc).any { "arc" in it || "coordinate modes" in it })
    }

    @Test fun aP3CNamedOnlyByItsPresetIsKnown() {
        // A user preset may leave printer_model blank: the system preset it inherits from names the printer.
        val inherited = "\"0.20mm Standard @BBL P3C\";\"Bambu PLA Basic @BBL P3C\";\"Bambu Lab P3C 0.4 nozzle\""
        assertEquals("Bambu Lab P3C", SequenceGcode.printerModel(mapOf("printer_model" to "", "inherits_group" to inherited)))
        val print = finished("Bambu Lab P3C").replace("; printer_model = Bambu Lab P3C\n", "; printer_model = \n; inherits_group = $inherited\n")
        assertEquals(emptyList(), problems(print + "G380 S2 Z30 F900 P15000\n"))
        assertTrue(problems(print.replace("P3C", "H3C") + "G380 S2 Z30 F900 P15000\n").isNotEmpty())
    }

    @Test fun nothingIsLaidAfterTheP3CsG380UntilAMoveNamesTheHeight() {
        val print = finished("Bambu Lab P3C"); val away = "G380 S2 Z60 F900 P15000\n"
        fun laid(g: String) = problems(print + g).any { "material is laid from a height Pandy does not know" in it }
        // A column grown on by G380 steps, recorded no taller than it was, and then a pass across it.
        val grown = (21..40).joinToString("") { "G380 S2 Z$it F900 P15000\nG1 X20.5 Y20 E0.1\nG1 X20 Y20 E0.1\n" }
        assertTrue(laid(grown + "G1 X100 Y20 Z20.6\nG1 X10 Y20\n"))
        assertTrue(laid(away + "G1 X30 Y20 E1\n"))
        assertTrue(laid(away + "G1 X30 Y20 Z61 E1\n")) // the height it starts from is not known
        assertTrue(laid(away + "G91\nG1 Z1\nG90\nG1 X30 Y20 E1\n")) // nor by how much it moved on
        assertTrue(laid(away + "M622 J1\nG1 Z61\nM623\nG1 X30 Y20 E1\n")) // that move may be skipped
        for (z in listOf("Z", "Z1e999", "Z-1e999")) assertTrue(laid(away + "G1 $z\nG1 X30 Y20 E1\n"), z) // no height at all
        // Drawing filament back is no material, and once a move names the height it is known again.
        assertEquals(emptyList(), problems(print + away + "G1 E-0.8 F1800\n"))
        assertEquals(emptyList(), problems(print + away + "G1 X30 Y20 Z61\nG1 X31 Y20 E1\n"))
        // What is laid then counts at its own height.
        assertTrue(problems(print + away + "G1 X30 Y20 Z61\nG1 X31 Y20 E1\nG1 X100 Y20\nG1 Z20.6\nG1 X10 Y20\n").isNotEmpty())
    }

    /** A column 20 mm tall whose print names only [axis] and Z, then 130 mm along that axis and down beside it. */
    private fun alongOneAxis(start: String, axis: Char) = Plates.HEADER + start + "; CHANGE_LAYER\n; start printing object, unique label id: 1\n" +
        (1..100).joinToString("") { "G1 Z${it * 0.2}\nG1 ${axis}20.5 E0.1\nG1 ${axis}20 E0.1\n" } + "; stop printing object, unique label id: 1\nG1 Z25\nG1 ${axis}150\nG1 Z5\n"

    @Test fun aPlaceTheStartSequenceLeftUnsureStaysUnknown() {
        fun lost(start: String, axis: Char) = problems(alongOneAxis("G90\nG1 X20 Y20 Z2\n$start", axis)).any { "a move from where the head's position is not known reaches Z 5 mm" in it }
        for ((other, axis) in listOf('X' to 'Y', 'Y' to 'X')) {
            assertEquals(emptyList(), problems(alongOneAxis("G90\nG1 X20 Y20 Z2\n", axis)))
            // The coordinate named in a block that may be skipped, or by a move that may have been a relative one.
            assertTrue(lost("M622 J1\nG92 ${other}40\nM623\n", axis), "$other")
            assertTrue(lost("G91\nM622 J1\nG90\nM623\nG1 X20 Y20\nG90\n", axis), "$other")
            // Said outside a block it is known, and in the start sequence it isn't refused.
            assertEquals(emptyList(), problems(alongOneAxis("G90\nG1 X20 Y20 Z2\nG92 ${other}40\n", axis)))
        }
        // Nor is the height known that such a move named.
        val print = finished("Bambu Lab X1 Carbon").substringBefore("; CHANGE_LAYER") + "G91\nM622 J1\nG90\nM623\nG1 Z0.2\nG90\n; CHANGE_LAYER\n"
        assertTrue(problems(print + "G1 X20 Y20 E1\n").single().contains("from a height Pandy does not know"))
        assertEquals(emptyList(), problems(print + "G1 Z0.2\nG1 X20 Y20 E1\n"))
    }

    @Test fun aBlockKeepsWhatItDidBeforeAnotherInsideIt() {
        val print = finished("Bambu Lab X1 Carbon") + "G1 X150 Y150\n"
        fun around(g: String) = "M622 J1\n${g}M622 J1\nM400\nM623\nM623\n"
        assertTrue(problems(print + around("G1 X160\n") + "G1 Z5\n").any { "position is not known reaches Z 5 mm" in it })
        assertTrue(problems(print + around("G1 Z60\n") + "G1 X140 Y20 E2\n").any { "named only in a part of the file the printer may skip" in it })
        // The extruder may still be at 0, so E3 may lay material, 30 mm up.
        val e = "M82\nG92 E0\n" + around("G92 E5\n") + "G1 Z30\nG1 X140 Y20 E3\nG1 X150 Y150\nG1 Z25\nG1 X140 Y20\n"
        assertTrue(problems(print + e).isNotEmpty())
        // The same where only the inner one names it.
        assertTrue(problems(print + e.replace("G92 E5\nM622 J1\nM400\n", "M400\nM622 J1\nG92 E5\n")).isNotEmpty())
        assertEquals(emptyList(), problems(print + e.replace("G92 E5\n", "M400\n").replace("Y20 E3", "Y20 E-3")))
    }

    @Test fun anAxisHomedAndNamedOnlyInABlockStaysUnknown() {
        val print = finished("Bambu Lab X1 Carbon") + "G1 X150 Y150\n"
        for (axis in "XY") {
            assertTrue(problems(print + "G28 $axis\nM622 J1\nG1 ${axis}150\nM623\nG1 Z5\n").any { "position is not known reaches Z 5 mm" in it }, "$axis")
            assertEquals(emptyList(), problems(print + "G28 $axis\nG1 ${axis}150\nG1 Z5\n"), "$axis")
        }
    }

    @Test fun modesStayUnsureAfterAnotherBlock() {
        val print = finished("Bambu Lab X1 Carbon")
        fun modes(g: String, arc: String = "") = problems(print.replace("; CHANGE_LAYER\n", g + "M622 J1\nM400\nM623\n; CHANGE_LAYER\n") + arc).any { "changes the coordinate modes" in it }
        val arc = "G2 X20 Y20 I-0.25 J0\n"
        assertTrue(modes("G91\nM622 J1\nG90\nM623\n"))
        assertTrue(modes("G18\nM622 J1\nG17\nM623\n", arc)); assertTrue(!modes("G18\nM622 J1\nG17\nM623\n"))
        assertTrue(!modes("G18\nG17\n", arc))
        // The P3C's G380 goes up only in absolute coordinates.
        val away = "G380 S2 Z30 F900 P15000\n"
        assertTrue(problems(finished("Bambu Lab P3C") + "G91\nM622 J1\nG90\nM623\n" + away).any { "G380 drives the nozzle down to the bed" in it })
    }

    @Test fun g92IsRefusedOnceThePrintHasBegun() {
        val header = finished("Bambu Lab X1 Carbon").substringBefore("; CHANGE_LAYER")
        val layer = "G1 X20 Y20 Z0.2\nG1 X30 Y20 E1\n"
        assertEquals(emptyList(), problems(header + "G92 Z0\n; CHANGE_LAYER\n" + layer))
        // Also after a purge line that the start sequence laid 5 mm up, on the plate.
        assertEquals(emptyList(), problems(header + "G90\nG1 X20 Y200 Z5\nG1 X60 Y200 E5\nG92 Z5\n; CHANGE_LAYER\nG1 Z20\n"))
        assertTrue(problems(header + "; CHANGE_LAYER\nG92 Z0\n" + layer).single().contains("G92 moves the coordinates"))
        assertTrue(problems(header + "; CHANGE_LAYER\n" + layer + "G92 Y0\n").single().contains("G92 moves the coordinates"))
        // Without a marker the start sequence isn't known: refused only after material.
        assertEquals(emptyList(), problems(header.substringBefore("G28") + "G92 Z0\nG1 Z0.2\n"))
        assertTrue(problems(header.substringBefore("G28") + layer + "G92 Y0\n").any { "G92 moves the coordinates" in it })
    }

    @Test fun theWholeLineCountsAfterABlockThatMovedInZ() {
        val print = Plates.HEADER + "; CHANGE_LAYER\nG90\nG1 X20 Y60 Z10\nM622 J1\nG1 Z10.4\nG1 Z10\nM623\nG1 X150 Y60 E9\nG1 Z30\nG1 X40 Y150\n"
        val hop = print.replace("; print_sequence", "; z_hop = 0.4\n; print_sequence")
        // At 8 mm across the middle of the line at 10 mm, far from its ends.
        assertTrue(problems(hop + "G1 X85\nG1 Z8\nG1 Y30\n").any { "the nozzle, at Z 8 mm" in it })
        assertEquals(emptyList(), problems(hop + "G1 X85\nG1 Z10\nG1 Y30\n"))
    }

    @Test fun anArcOutsideTheXyPlaneLosesTheHeight() {
        val start = Plates.HEADER + "; CHANGE_LAYER\nG90\nG1 X60 Y60 Z0.2\n"
        val arc = "G18\nG2 X100 Y60 Z30 I20 K0\nG17\n"
        assertTrue(problems(start + arc + "G1 X101 Y60 E1\n").single().contains("from a height Pandy does not know"))
        assertEquals(emptyList(), problems(start + arc + "G1 X101 Y60 Z0.2\nG1 X105 Y60 E1\n"))
        assertTrue(problems(start + arc.replace("K0", "K0 E3")).single().contains("G2 lays material along an arc outside the XY plane"))
        // In the start sequence such an arc isn't refused, but afterwards the extruder may be anywhere: E3 may lay material, 30 mm up.
        fun print(e: String) = problems(Plates.HEADER + "G90\nM82\nG92 E9\n" + arc.replace("K0", "K0$e") + "; CHANGE_LAYER\nG1 X140 Y20 Z30\nG1 X141 Y20 E3\nG1 X150 Y150\nG1 Z25\nG1 X140 Y20\n")
        assertEquals(emptyList(), print("")); assertTrue(print(" E1").isNotEmpty())
    }

    @Test fun materialAtAnUnknownPlaceIsRefused() {
        val print = finished("Bambu Lab X1 Carbon")
        for (axis in "XY") {
            val g = "G28 $axis\nG91\nG1 ${axis}5 E1\nG90\n"
            assertTrue(problems(print + g).single().contains("material is laid at a place Pandy does not know"), "$axis")
            // Along the other axis, or without material, or from a place that was named, it stays allowed.
            assertEquals(emptyList(), problems(print + g.replace(" E1", "")), "$axis")
            assertEquals(emptyList(), problems(print + g.replace("G91", "G1 ${axis}100\nG91")), "$axis")
            assertEquals(emptyList(), problems(print + g.replace("G1 ${axis}5", "G1 ${if (axis == 'X') 'Y' else 'X'}5")), "$axis")
        }
    }

    /** A prime tower 10 mm tall at X 17 to 25.9, Y 220 to 240, on a P3C whose settings scrape it, with the nozzle in front of it. */
    private fun tower(model: String = "Bambu Lab P3C", setting: String = "1") = Plates.HEADER.replace("Bambu Lab X1 Carbon", model).replace("; print_sequence", "; prime_tower_side_scrape = $setting\n; print_sequence") +
        "G90\nG1 Z5\n" + (1..50).joinToString("") { "; CHANGE_LAYER\n; FEATURE: Prime tower\nG1 Z${it * 0.2}\nG1 X17 Y220\nG1 X25.9 Y220 E1\nG1 X25.9 Y240 E1\nG1 X17 Y240 E1\nG1 X17 Y220 E1\n" } + "G1 X21.000 Y217.800\n"

    @Test fun theP3CsScrapeOfThePrimeTowerIsLetPast() {
        // As Bambu Studio 02.09.02.65 writes it after a change of filament, with a progress line where one may fall.
        val comment = "; CP TOOLCHANGE SIDE SCRAPE\n"; val dip = "G1 Z8.500\n"; val rise = "G1  Y219.800  Z10.000\n"
        val scrape = comment + "M204 S25000\nG1  X21.000 Y217.800  \n" + dip + "M73 P30 R27\n" + rise
        fun refused(g: String, file: String = tower()) = problems(file + g).any { "the nozzle, at Z " in it }
        for (model in listOf("Bambu Lab P3C", "Bambu Lab H3C")) assertEquals(emptyList(), problems(tower(model) + scrape + "G1  X20.254 \nG1 X100 Y100\n"), model)
        assertEquals(emptyList(), problems(tower() + scrape.replace("Z8.500", "Z9.8")))
        // With a fan command on the way, and with the place written 0.001 mm apart.
        assertEquals(emptyList(), problems(tower() + scrape.replace(dip, "M106 S20\n${dip}M106 S255\n"))); assertEquals(emptyList(), problems(tower() + scrape.replace("X21.000", "X21.001")))
        // Not without its comment or setting, nor on a printer not made for it.
        assertTrue(refused(scrape.replace(comment, ""))); assertTrue(refused(scrape, tower(setting = "0"))); assertTrue(refused(scrape, tower("Bambu Lab X1 Carbon")))
        // Too deep, too long, not back up, or not all the way; the line named is the dip's.
        assertTrue(refused(scrape.replace("Z8.500", "Z8.4"))); assertTrue(refused(scrape.replace("Y219.800", "Y219.88 X21.3"))); assertTrue(refused(scrape.replace("  Z10.000", "")))
        assertTrue(refused(scrape.replace("Z10.000", "Z9.8"))); assertTrue(refused(scrape.replace("Z10.000", "Z10.2")))
        val lines = (tower() + comment + dip).count { it == '\n' }
        for (end in listOf("", "G1 X100 Y100 Z30\n", "M400\n", "T1\n", "; start printing object, unique label id: 1\n", scrape))
            assertTrue(problems(tower() + comment + dip + end).first().startsWith("Line $lines: the nozzle, at Z 8.5 mm"), end)
        // Laying material on the way, a dip that also moves aside, a second dip, one begun somewhere else or by another command.
        assertTrue(refused(scrape.replace("Z8.500", "Z8.500 E1"))); assertTrue(refused(scrape.replace("Z10.000", "Z10.000 E1")))
        assertTrue(refused(scrape.replace(dip, "G1 Y218.5\nG1 Y217.800\n" + dip))); assertTrue(refused(scrape.replace(dip, "G1 Z9\n" + dip))); assertTrue(refused(scrape.replace(dip, dip + "; start printing object, unique label id: 1\n")))
        assertTrue(refused(scrape.replace("Z8.500", "Y218 Z8.500"))); assertTrue(refused(scrape + dip + "G1 Y221.8 Z10\n"))
        assertTrue(refused(scrape.replace("X21.000 Y217.800", "X21.000 Y218.5"))); assertTrue(refused(scrape.replace("G1  Y219.800", "G3 I0 J1 Y219.800")))
        // Relative, in a block the printer may skip, in an object, or from a height or place that isn't known.
        assertTrue(refused("G91\n" + comment + "G1 Z-1.5\nG1 Y2 Z1.5\nG90\n")); assertTrue(refused("M622 J1\n$scrape" + "M623\n"))
        assertTrue(refused("; start printing object, unique label id: 1\n$scrape"))
        for (lost in listOf("M622 J1\nG1 Z20\nM623\n", "G28 X\n", "G28 Y\n")) assertTrue(problems(tower() + lost + scrape).isNotEmpty(), lost)
        // Nor after a climb on the spot, nor where the comment comes before the print has begun.
        assertTrue(refused(scrape.replace(dip, "G1 Z10.4\n" + dip)))
        val early = tower().replaceFirst("; CHANGE_LAYER\n", "$comment; CHANGE_LAYER\n")
        assertEquals(emptyList(), problems(early)); assertTrue(refused(dip + rise, early)); assertEquals(emptyList(), problems(early + scrape))
    }

    @Test fun theScrapeCountsOnlyAgainstTheTowerItBeganAbove() {
        val scrape = "; CP TOOLCHANGE SIDE SCRAPE\nG1 Z8.500\nG1  Y219.800  Z10.000\n"
        // An object in the same place, or taller than where the scrape began; the tower too.
        val object1 = "; start printing object, unique label id: 1\nG1 X20 Y217\nG1 X22 Y217 E1\n; stop printing object, unique label id: 1\nG1 X21 Y217.8\n"
        assertTrue(problems(tower() + object1 + scrape).any { "the nozzle, at Z 8.5 mm" in it && "object printed" in it })
        val taller = "G1 Z10.2\nG1 X17 Y239\nG1 X18 Y239 E1\nG1 X21 Y217.8\nG1 Z10\n"
        assertTrue(problems(tower() + taller + scrape).any { "the nozzle, at Z 8.5 mm" in it })
        // The toolhead round the nozzle is checked as ever.
        val post = "; start printing object, unique label id: 1\n" + (51..65).joinToString("") { "G1 Z${it * 0.2}\nG1 X70 Y219\nG1 X71 Y219 E1\n" } + "; stop printing object, unique label id: 1\nG1 Z20\nG1 X21 Y217.8\nG1 Z10\n"
        assertEquals(emptyList(), problems(tower() + post)); assertTrue(problems(tower() + post + scrape).single().let { "the toolhead" in it && "at Z 8.5 mm" in it })
    }

    /** Layers [from] to [to] of 0.2 mm, each with every one of [lines]: a name for the slicer's comment, and the points. */
    private fun layers(vararg lines: Pair<String, List<Pair<Double, Double>>>, from: Int = 1, to: Int = 50) = (from..to).joinToString("") { k ->
        "G1 Z${k * 0.2}\n" + lines.joinToString("") { (name, points) -> name + "G1 X${points[0].first} Y${points[0].second}\n" + points.drop(1).joinToString("") { (x, y) -> "G1 X$x Y$y E1\n" } } }
    private fun ring(x0: Double, y0: Double, x1: Double, y1: Double) = listOf(x0 to y0, x1 to y0, x1 to y1, x0 to y1, x0 to y0)
    private val prime = "; FEATURE: Prime tower\n"
    private val wall = "; FEATURE: Outer wall\n"
    /** The start of a P3C's print whose settings scrape the tower. */
    private val scraping = tower().substringBefore("; CHANGE_LAYER") + "; CHANGE_LAYER\n"
    private fun scrape(x: Double, y: Double, dx: Double = 0.0, dy: Double = 2.0, z: Double = 10.0, dip: Double = 8.5) = "G1 Z${z + 5}\nG1 X$x Y$y\nG1 Z$z\n; CP TOOLCHANGE SIDE SCRAPE\nG1 Z$dip\nG1 X${x + dx} Y${y + dy} Z$z\n"
    private fun dipped(g: String, text: String = "the nozzle, at Z 8.5 mm") = problems(g).any { text in it }

    /** Outlines are kept, and built only as far down as they are asked for: they must be the ones built anew from everything laid. */
    @Test fun keptOutlinesAreTheNewlyBuiltOnes() {
        val r = kotlin.random.Random(184)
        repeat(60) { round ->
            val b = SequenceGcode.Bucket("a"); val all = ArrayList<Pair<Double, P2>>()
            repeat(300) {
                // Mostly on top of what is there, at times far below it, and many at once, so that a layer is reduced to its outline.
                repeat(if (r.nextInt(12) == 0) 400 else r.nextInt(4)) {
                    val top = if (r.nextInt(5) == 0) r.nextInt(1, 60) * 0.2 else (it % 3 + all.size / 200 + 1) * 0.2
                    val p = P2(r.nextInt(-40, 40) / 2.0, r.nextInt(-40, 40) / 2.0); b.add(top, p); all += top to p
                }
                repeat(r.nextInt(3)) {
                    val z = r.nextInt(-1, 62) * 0.2 + if (r.nextBoolean()) 0.1 else 0.0
                    val anew = Planar.hull(all.filter { (top, _) -> kotlin.math.round(top * 1000) / 1000 > z }.map { it.second })
                    assertEquals(anew.toSet(), b.above(z).toSet(), "round $round, above $z")
                }
            }
        }
    }

    @Test fun heightsAreNeverTakenForLowerThanLaid() {
        val r = Random(1840)
        repeat(3000) {
            // Some of it past the plate's edges, which are not at 0; the taper asks for 0.55 mm at the tip and 3.9 mm from 1.75 mm up.
            fun p() = P2(r.nextDouble(-6.0, 36.0), r.nextDouble(4.0, 46.0))
            val h = SequenceGcode.Heights(0.0, 10.0, 30.0, 40.0); val lines = List(1 + r.nextInt(3)) { Triple(p(), p(), if (r.nextBoolean()) 1.2 else r.nextInt(1, 30) / 10.0) }
            lines.forEach { (a, b, top) -> h.add(a, b, top) }
            // Often right beside one of the lines, anywhere along it.
            val a = if (r.nextBoolean()) p() else lines[0].let { (c, d, _) -> val f = r.nextDouble(); P2(c.x + (d.x - c.x) * f + r.nextDouble(-0.38, 0.38), c.y + (d.y - c.y) * f + r.nextDouble(-0.38, 0.38)) }
            val b = if (r.nextInt(4) == 0) a else P2(a.x + r.nextDouble(-2.0, 2.0), a.y + r.nextDouble(-2.0, 2.0))
            fun onPlate(q: P2) = q.x in 0.0..30.0 && q.y in 10.0..40.0
            val near = lines.filter { (c, d, _) -> onPlate(c) && onPlate(d) }.minOfOrNull { (c, d, top) -> if (top <= 1.1) Double.POSITIVE_INFINITY else Planar.segmentSegment(a, b, c, d) } ?: Double.POSITIVE_INFINITY
            if (near < 0.55) assertEquals(false, h.clear(a, b, 1.0), "$lines from $a to $b")
            if (lines.all { (c, d, _) -> Planar.segmentSegment(a, b, c, d) > 6.0 }) assertEquals(true, h.clear(a, b, 1.0), "$lines from $a to $b")
            // What is no higher than the nozzle is never in its way.
            assertEquals(true, h.clear(a, b, 3.1))
        }
    }

    @Test fun onlyThePartOfALineOnThePlateIsMapped() {
        fun map(vararg p: Double) = SequenceGcode.Heights(0.0, 10.0, 30.0, 40.0).also { it.add(P2(p[0], p[1]), P2(p[2], p[3]), 3.0) }
        fun clear(h: SequenceGcode.Heights, x: Double, y: Double) = h.clear(P2(x, y), P2(x, y), 1.0)
        // Across the whole plate from far outside, both ways, straight and slanting, and in from one side.
        for (far in listOf(50.0, 1e4, 999_000.0)) {
            for (h in listOf(map(-far, 25.0, far, 25.0), map(far, 25.0, -far, 25.0))) for (x in 0..30) { assertEquals(false, clear(h, x.toDouble(), 25.4), "$far $x"); assertEquals(true, clear(h, x.toDouble(), 32.0), "$far $x") }
            for (h in listOf(map(15 - far, 25 - far, 15 + far, 25 + far), map(15 + far, 25 + far, 15 - far, 25 - far))) for (x in 0..30) assertEquals(false, clear(h, x.toDouble(), x + 10.4), "$far $x")
            val h = map(15.0, 25.0, 15.0, far + 25); for (y in 25..40) assertEquals(false, clear(h, 15.4, y.toDouble())); assertEquals(true, clear(h, 15.0, 19.0))
        }
        // Wholly outside: beside, beyond a corner, and as a spot.
        for (h in listOf(map(-1e5, 5.0, 1e5, 5.0), map(-20.0, 20.0, 10.0, 0.0), map(40.0, 0.0, 40.0, 100.0), map(-3.0, 9.0, -3.0, 9.0))) for (x in 0..30 step 3) for (y in 10..40 step 3) assertEquals(true, clear(h, x.toDouble(), y.toDouble()))
        // Lines that only reach or graze the plate's edge, where rounding puts the cut on either side of it.
        val r = Random(41)
        repeat(20_000) {
            val at = r.nextDouble(0.0, 30.0); val edge = listOf(P2(0.0, 10 + at), P2(30.0, 10 + at), P2(at, 10.0), P2(at, 40.0)).random(r)
            val angle = r.nextDouble(0.0, 6.28); val far = r.nextDouble(1.0, 5e5); val past = listOf(0.0, 1e-9, 0.3).random(r)
            val h = SequenceGcode.Heights(0.0, 10.0, 30.0, 40.0).also { it.add(P2(edge.x + far * kotlin.math.cos(angle), edge.y + far * kotlin.math.sin(angle)), P2(edge.x - past * kotlin.math.cos(angle), edge.y - past * kotlin.math.sin(angle)), 1.2) }
            if (past > 0) assertEquals(false, h.clear(edge, edge, 1.0), "$edge $angle $far $past")
        }
        // The highest counts, whether it is laid first or last.
        for (tops in listOf(listOf(3.0, 0.5), listOf(0.5, 3.0))) {
            val h = SequenceGcode.Heights(0.0, 10.0, 30.0, 40.0); for (top in tops) h.add(P2(5.0, 25.0), P2(25.0, 25.0), top)
            for (x in 5..25) assertEquals(false, clear(h, x.toDouble(), 25.4), "$tops $x")
        }
        // Too far to tell where it crosses: nothing is clear of it any more.
        for (far in listOf(1e9, 1e300, Double.POSITIVE_INFINITY, Double.NaN)) assertEquals(false, clear(map(15.0, 25.0, far, 25.0), 3.0, 12.0), "$far")
        val g = scraping + layers(prime to ring(17.0, 220.0, 25.0, 240.0)); val began = kotlin.time.TimeSource.Monotonic.markNow()
        assertTrue(dipped(g + wall + "G1 X1000000000 Y100 E1\n".repeat(50) + "G1 X-1000000000 E1\n" + scrape(21.0, 217.8)))
        assertEquals(emptyList(), problems(g + wall + "G1 X100 Y100\nG1 X999000 Y100 E1\nG1 X100 Y100\n".repeat(10_000) + scrape(21.0, 217.8)))
        assertTrue(began.elapsedNow().inWholeSeconds < 15, "${began.elapsedNow()}")
    }

    @Test fun aScrapeComesFromOutsideTheTower() {
        val square = scraping + layers(prime to ring(17.0, 220.0, 25.0, 240.0))
        // From any side, and as often as the filament changes.
        for (g in listOf(scrape(21.0, 217.8), scrape(21.0, 217.8).repeat(10), scrape(21.0, 242.2, dy = -2.0), scrape(14.8, 230.0, dx = 2.0, dy = 0.0), scrape(27.2, 230.0, dx = -2.0, dy = 0.0)))
            assertEquals(emptyList(), problems(square + g), g)
        // Not down inside the tower, whichever way it then goes, nor on its wall, nor across it, nor straight up again.
        for (g in listOf(scrape(21.0, 230.0), scrape(21.0, 230.0).repeat(10), scrape(21.0, 222.2, dy = -2.0), scrape(25.0, 230.0), scrape(21.0, 218.5), scrape(21.0, 217.8, dy = 0.0), scrape(21.0, 217.8, dy = -2.0)))
            assertTrue(dipped(square + g), g)
        // Real ones end 0.12 mm or more before the middle of the wall.
        assertEquals(emptyList(), problems(square + scrape(21.0, 217.88))); assertTrue(dipped(square + scrape(21.0, 217.92)))
        // Nor in a lane of the infill, whose ends the wall closes.
        val filled = scraping + layers(prime to ring(100.0, 100.0, 120.0, 120.0), *(0..4).map { prime to listOf(103.0 to 102.0 + 4 * it, 117.0 to 102.0 + 4 * it) }.toTypedArray())
        assertTrue(dipped(filled + scrape(106.0, 108.0, dx = 2.0, dy = 0.0))); assertTrue(dipped(filled + scrape(101.5, 104.0, dx = 1.0, dy = 0.0)))
    }

    @Test fun aScrapeMayBeginBetweenTheRibsOfATallTower() {
        // A tall tower's ribs reach far beyond its walls: a star, whose outline without hollows holds the place in front of the wall.
        val star = listOf(60.0 to 90.0, 80.0 to 107.0, 100.0 to 90.0, 104.0 to 94.0, 90.0 to 112.0, 104.0 to 130.0, 100.0 to 134.0, 80.0 to 117.0, 60.0 to 134.0, 56.0 to 130.0, 70.0 to 112.0, 56.0 to 94.0, 60.0 to 90.0)
        val g = scraping + layers(prime to star)
        assertEquals(emptyList(), problems(g + scrape(80.0, 104.8))); assertEquals(emptyList(), problems(g + scrape(92.2, 112.0, dx = -2.0, dy = 0.0)))
        // From there over the wall, to a rib, or out of the star's middle.
        assertTrue(dipped(g + scrape(80.0, 105.5))); assertTrue(dipped(g + scrape(77.0, 101.8, dx = -1.6, dy = 1.2))); assertTrue(dipped(g + scrape(80.0, 112.0)))
        // Along the gap the way out leads through a rib.
        assertTrue(dipped(g + scrape(80.0, 100.0, dx = 1.5, dy = 0.0)))
        // Nor out through the gap that every wall has where its line begins and ends: the way out is as wide as the nozzle.
        val seam = { w: Double -> scraping + layers(prime to listOf(110.0 + w / 2 to 100.0, 120.0 to 100.0, 120.0 to 120.0, 100.0 to 120.0, 100.0 to 100.0, 110.0 - w / 2 to 100.0)) }
        assertTrue(dipped(seam(1.0) + scrape(110.0, 110.0))); assertEquals(emptyList(), problems(seam(3.0) + scrape(110.0, 110.0)))
        // An open tower lets it in where it is open: there is no line in the nozzle's way.
        val open = scraping + layers(prime to listOf(100.0 to 100.0, 100.0 to 120.0, 120.0 to 120.0, 120.0 to 100.0))
        assertEquals(emptyList(), problems(open + scrape(110.0, 110.0))); assertTrue(dipped(open + scrape(110.0, 110.0, dy = -2.0)))
    }

    @Test fun aScrapeKeepsClearOfWhatIsNotTheTower() {
        val tower = prime to ring(17.0, 220.0, 25.0, 240.0); val square = scraping + layers(tower)
        // Without labels: an object in front, or a shield round it all, no nearer than the nozzle's taper is wide.
        for ((near, ok) in listOf(5.0 to true, 2.0 to false, 0.5 to false, -1.0 to false))
            assertEquals(ok, problems(scraping + layers(tower, wall to ring(19.0, 200.0, 23.0, 217.8 - near)) + scrape(21.0, 217.8)).isEmpty(), "$near")
        for ((near, ok) in listOf(5.0 to true, 2.0 to false)) assertEquals(ok, problems(scraping + layers(tower, wall to ring(17.0 - near, 217.8 - near, 25.0 + near, 240.0 + near)) + scrape(21.0, 217.8)).isEmpty(), "$near")
        // A dip into an object or over its edge, with a label or without, also where a tower is named.
        val box = ring(100.0, 100.0, 120.0, 120.0) + (0..4).flatMap { listOf(120.0 to 102.0 + 4 * it, 100.0 to 102.0 + 4 * it, 100.0 to 104.0 + 4 * it) }; val label = "; start printing object, unique label id: 1\n" to "; stop printing object, unique label id: 1\n"
        for (g in listOf(scrape(110.0, 110.0), scrape(110.0, 110.0).repeat(10), scrape(110.0, 97.8), scrape(110.0, 99.0)))
            for (start in listOf(scraping + layers(wall to box), scraping + layers(tower, wall to box), scraping + label.first + layers(wall to box) + label.second)) {
                assertEquals(emptyList(), problems(start), g); assertTrue(dipped(start + g), g)
            }
        // Nor into a pocket narrower than the nozzle's taper; into a wide one it goes without meeting anything.
        val pocket = { w: Double -> scraping + layers(wall to ring(110.0 - w, 110.0 - w, 110.0 + w, 110.0 + w)) }
        assertTrue(dipped(pocket(3.0) + scrape(110.0, 109.0))); assertEquals(emptyList(), problems(pocket(8.0) + scrape(110.0, 109.0)))
        // An object that is named as the tower is scraped like one: never dipped into. With a label it is an object, whatever it is named.
        assertEquals(emptyList(), problems(scraping + layers(prime to box) + scrape(110.0, 97.8))); assertTrue(dipped(scraping + layers(prime to box) + scrape(110.0, 110.0)))
        assertTrue(dipped(scraping + label.first + layers(prime to box) + label.second + scrape(110.0, 97.8)))
        // A file that doesn't say what its tower is has none.
        assertTrue(dipped((square + scrape(21.0, 217.8)).replace(prime, "")))
        // Over a brim, down to above it but not into it.
        val brim = scraping + layers(prime to ring(10.0, 210.0, 35.0, 250.0), to = 1) + layers(tower, from = 2, to = 8)
        assertEquals(emptyList(), problems(brim + scrape(21.0, 217.8, z = 1.6, dip = 0.2))); assertTrue(dipped(brim + scrape(21.0, 217.8, z = 1.6, dip = 0.1), "the nozzle, at Z 0.1 mm"))
        // Filament that comes forward before the slicer says what comes next belongs to that; a pile where the scrape begins is in its way.
        val between = "G1 X21 Y220\nG1 Z10\nG1 E1\n${prime}G1 X25 Y220 E1\nG1 X100 Y100\nG1 E1\n${wall}G1 X120 Y100 E1\n"
        assertEquals(emptyList(), problems(square + wall + between + prime + scrape(21.0, 217.8)))
        for (name in listOf(prime, wall)) assertTrue(dipped(square + name + "G1 X21 Y217.8\nG1 Z10\nG1 E1\n" + scrape(21.0, 217.8)), name)
        // A pile that no line begins at stays one, whatever is laid next: a labelled object in between, the tower elsewhere, or nothing.
        val pile = "G1 Z15\nG1 X21 Y216\nG1 Z10\nG1 E1\nG1 Z15\n"; val more = "G1 X17 Y230\nG1 Z10\nG1 X25 Y230 E1\n"
        val other = "${label.first}G1 X150 Y150\nG1 Z0.2\nG1 X152 Y150 E1\nG1 Z15\n${label.second}"
        assertEquals(emptyList(), problems(square + wall + other + prime + more + scrape(21.0, 217.8)))
        for (name in listOf(wall, prime)) for (between in listOf(other, "", "G1 X100 Y100\n")) assertTrue(dipped(square + name + pile + between + prime + more + scrape(21.0, 217.8)), name + between)
        // Beside the way, 2 mm from it: too near for anything but the tower. It is the tower's if the tower's next line begins nearby, but not across an object, nor from afar.
        val aside = "${wall}G1 Z15\nG1 X23 Y217.8\nG1 Z10\nG1 E1\n"; val next = "${prime}G1 X21 Y220\nG1 X25 Y220 E1\n"
        assertEquals(emptyList(), problems(square + aside + next + scrape(21.0, 217.8)))
        assertTrue(dipped(square + aside + "G1 Z15\n$other" + "G1 X23 Y217.8\nG1 Z10\n$next" + scrape(21.0, 217.8)))
        assertTrue(dipped(square + aside + "${prime}G1 Z15\nG1 X17 Y230\nG1 Z10\nG1 X25 Y230 E1\n" + scrape(21.0, 217.8)))
        // The filament that comes forward where the next line begins goes with it, also right after an object.
        assertEquals(emptyList(), problems(square + wall + other + "G1 X17 Y220\nG1 Z10\nG1 E.8\n${prime}G1 X25 Y220 E1\n" + scrape(21.0, 217.8)))
        // Without the plate's size there is no telling what is near.
        assertTrue(dipped((square + scrape(21.0, 217.8)).replace("; printable_area", "; area"))); assertTrue(dipped((square + scrape(21.0, 217.8)).replace("256x0", "2560x0")))
    }

    @Test fun theA1MinisPurgeAtTheEdgeIsNotOnThePlate() {
        // Bambu Studio's and OrcaSlicer's change of filament for the A1 mini, whose plate ends at X 180.
        val a1 = Plates.HEADER.replace("Bambu Lab X1 Carbon", "Bambu Lab A1 mini").replace("0x0,256x0,256x256,0x256", "0x0,180x0,180x180,0x180")
        val before = a1 + "G90\n; CHANGE_LAYER\nG1 X60 Y60 Z0.2\nG1 X80 Y60 E1\nG1 E-2 F1800\n"
        val change = "M620 S1A\nM204 S9000\nG1 Z3.2 F1200\nM400\nM106 P1 S0\nM104 S220\nG1 X180 F18000\nM620.11 S1 I0 E-18 F1200\nM400\nM620.1 E F523.843 T240\nM620.10 A0 F523.843\nT1\nM73 E99\n" +
            "M620.1 E F523.843 T240\nM620.10 A1 F523.843 L101.089 H0.4 T240\nG1 Y90 F9000\nM620.11 S1 I0 E18 F523.843\nM628 S1\nG92 E0\nG1 E18 F523.843\nM400\nM629 S1\nG92 E0\nM628 S0\nM1002 set_filament_type:UNKNOWN\n" +
            "M109 S240\nM106 P1 S60\nG1 E23.7\nG1 E0.536892 F50\nG1 E-2 F1800\nG1 E2 F300\n"
        // Then on in the first layer, up to the place of the purge.
        val after = "G1 X-3.5 F18000\nG1 X-13.5 F3000\nG1 X165 Y90\nG1 Z0.2\nG1 X178 Y90 E1\n"
        assertEquals(emptyList(), problems(before + change + after))
        fun refused(g: String, file: String = before) = problems(file + g + after).any { "Z 0.2 mm" in it }
        // The purge counts where X is within the plate or named again, or where it moves along another axis.
        assertTrue(refused(change.replace("G1 X180", "G1 X179"))); assertTrue(refused(change.replace("G1 Y90", "G1 X180 Y90"))); assertTrue(refused(change.replace("G1 E18", "G1 X170 E18")))
        assertTrue(refused(change.replace("G1 E18", "G1 Y100 E18"))); assertTrue(refused(change.replace("G1 Y90", "G1 Z3.4\nG1 Y90")))
        // Nor is X lost by anything but the tool command, nor anything else on the way.
        for (g in listOf("", "G28 X\n", "M622 J1\nG1 X180\nM623\n", "G150.3\n", "M620.1 X10 Y10\n", "T\n", "TX\n")) assertTrue(refused(change.replace("T1\n", g)), g)
        for (g in listOf("G28 X\n", "M622 J1\nM400\nM623\n", "G150.3\n", "M620.1 X10 Y10\n", "G91\nG90\n")) { assertTrue(refused(change.replace("T1\n", "T1\n$g")), g); assertTrue(refused(change.replace("T1\n", g + "T1\n")), g) }
        // Nor where the change is in the start sequence, or in a block; nor after a relative move, whose X isn't a place.
        assertTrue(refused(change + "; CHANGE_LAYER\n", a1 + "G90\nG1 X80 Y60 Z0.2\n"))
        assertTrue(problems(before + "M622 J1\n$change" + "M623\nG1 Z3.2\n" + after).any { "the nozzle, at Z 0.2 mm" in it })
        assertTrue(refused(change.replace("G1 X180 F18000\n", "G1 X-10\nG91\nG1 X185\nG90\n")))
        // Nor where a block the printer may skip leaves it open whether X 180 is a place.
        assertTrue(refused("G91\nM622 J1\nG90\nM623\n$change"))
        // Only on this printer: another one's edge says nothing about where it changes filament.
        assertTrue(refused(change, before.replace("A1 mini", "A1")))
    }

    @Test fun movesWrittenOddlyAreRefused() {
        val print = finished("Bambu Lab X1 Carbon")
        for (g in listOf("G1Z0", "G1 X100Z0", "G1 X20 Y20Z0", "G1 Z3e1", "G1 Z0x1", "G1 Z--5", "G1 Z=0", "G380S2Z0", "G28Z", "N5 G1Z0", "g1z0", "M400G1", "T1Z0", "G1X150Y128E5",
            "N5G1 Z0", "N5G28", "G1 Z0 Z25", "G1 X10 x20", "G1 Z", "G1 X Y", "G92 E", "G1 Z 0", "G1 X10,Z0", "G1. X10", "G1.2.3", "G1 X1.2.3", "G1 X.", "G1 X-", "G1 X+-5", "G1 X\u0661", "G1 \u00c4 5", "M206 Z-20X0", "M290 Z-9X0", "M620.1 E0X10Y20"))
            assertTrue(problems(print + g + "\n").any { "is not written as slicers write it" in it }, g)
        for (g in listOf("G1 X100. Y+20 Z30.5", "G1 X+100.5 Y20 Z30 E-.8", "g1 x100 y20 z30", "G1 E-.8 F1800", "G01 Z30", "N5 G1 X100 Y20 Z30*71", "G28 X", "G10", "G29.1", "M620 S0A", "M620.1 E F523.843 T2", "G92 E0", "M1002 judge_flag x", "M117 G1Z0", "T1", "M204 S10000"))
            assertEquals(emptyList(), problems(print + g + "\n"), g)
        // Before the print begins it is the printer maker's start sequence.
        assertEquals(emptyList(), problems(finished("Bambu Lab X1 Carbon").replace("M83\n", "M83\nG1Z5\n")))
    }

    @Test fun anOddMoveThatLaysMaterialIsRefusedInTheStartSequenceToo() {
        val start = finished("Bambu Lab X1 Carbon").substringBefore("; CHANGE_LAYER")
        for (g in listOf("G0 Z0x1p3 E1", "G1 X10 Y1f E2", "G1Z5 E1", "G1 X5 X6 E1", "G1 ZInfinity E1"))
            assertTrue(problems("$start$g\n; CHANGE_LAYER\n").single().contains("is not written as slicers write it"), g)
        for (g in listOf("G0 Z0x1p3", "G1Z5", "G92 E", "G1 X10 Y1f")) assertEquals(emptyList(), problems("$start$g\n; CHANGE_LAYER\n"), g)
        // Such a word is no number: the height stays unknown, however a reader of the file would take it.
        for (g in listOf("G0 Z0x1p3", "G0 Z8d", "G0 ZInfinity")) assertTrue(problems("$start$g\n; CHANGE_LAYER\nG1 X20 Y20 E1\n").single().contains("from a height Pandy does not know"), g)
    }

    private fun header(more: String) = finished("Bambu Lab X1 Carbon").substringBefore("; CHANGE_LAYER") + "G90\nM83\n$more" + "G1 X20 Y20 Z5\n; CHANGE_LAYER\nG1 X100 Y100 Z0.2\nG1 X110 E1\n"

    @Test fun materialLaidAfterAnOddLineInTheStartSequenceIsRefusedForGood() {
        val start = finished("Bambu Lab X1 Carbon").substringBefore("; CHANGE_LAYER") + "G90\nM83\nG1 X20 Y20 Z2\n"
        // The height or place is named again before the print begins, as if nothing had been laid.
        val then = "G1 X20 Y20 Z5\n; CHANGE_LAYER\nG1 X30 Y20 Z0.2\nG1 X40 E1\n"; val nines = "9".repeat(400)
        for (odd in listOf("G92 Z", "G92 X", "G92 Z.1.2", "G1 Z3e1", "G1 Z30\nG92 Z", "G1Z9", "G1Z30", "G1 Z$nines", "G1 X$nines", "G92 Z$nines", "G1 Z1e9999", "G1 X5 X6", "G92 E", "G2 X25 Y25 I$nines J0"))
            for (laid in listOf("G1 X30 Y20 E1", "G1 E5", "G1 X30 E1\nG1 Z2\nG1 X35 E1", "G2 X30 Y20 I5 J0 E1",
                // Nor does a relative move name the height, or one the printer may skip.
                "G91\nG1 X1 Y1 Z1\nG90\nG1 X30 Y20 E1", "M622 J1\nG1 X20 Y20 Z3\nM623\nG1 X30 Y20 E1"))
                assertTrue(problems("$start$odd\n$laid\n$then").any { "from a height Pandy does not know" in it }, "${odd.take(20)}, $laid")
        // Once a move has named the height, and where nothing is laid on the plate, it goes on as before.
        for (odd in listOf("G92 Z", "G1Z9", "G1 Z$nines")) for (g in listOf("", "G1 X30 Y20 Z3\nG1 X30 E1\n", "G1 Z3\nG1 E60\nG1 X25 E1\n", "G1 X-20 E5\n"))
            assertTrue(problems("$start$odd\n$g$then").none { "from a height" in it }, "${odd.take(20)}, $g")
        // Another maker's own command, which lays nothing.
        assertEquals(emptyList(), problems(start + "G9111 bedTemp=60 extruderTemp=220\n; CHANGE_LAYER\nG1 X30 Y20 Z0.2\nG1 X40 E1\n"))
        // Bambu's own start codes lay material before a move names the height after homing or a skippable block: X1, H2, P3C, A1.
        for (g in listOf("G1 Z5\nG0 X0 Y1.5 Z0.8\nM622 J1\nG1 Z1\nM623\nG0 X18 E14.3 F60\n", "G28\nG1 E45 F60\n", "G28 X\nG0 X100 Y-0.5\nG1 X120 E10\n", "G28\nG1 X128 Y254\nG1 E10 F1200\n"))
            assertEquals(emptyList(), problems(header(g)), g)
        // The makers' start codes lay material before a move names the height after homing.
        assertTrue(problems(start + "G28\nG1 X20 Y20\nG1 X30 E1\n" + then).none { "from a height" in it })
    }

    /** Lines a printer that needs no spaces reads as material, or as a command of their own; and ones that hold neither. */
    private val laysGlued = listOf("G1 X110Y110Z10E100", "G1X110Y110Z10E100", "G1 X110 Y110E100", "G2 X110Y110I5J5E100", "g1x110y110z10e100", "G1 X110Y110E.5", "G1 X110Y110E-1", "G1X110Y110E+1",
        "G1 X110E", "G1X110 E", "G1 XE5", "G1 XYE5", "G1 X110,E5", "G1 F600X110Y110E5", "G1 Z3e1", "N5G1 X110 Y110 Z10 E100", "N5G1X110Y110E100", "N5 G1X110Y110E100", "G01X110E5", "G3X110Y110I5J5E1", "G92E0G1X110E5", "G92 E0G1 X110E5",
        // In a move also after a letter that begins no word of it, or within a name.
        "G1 X110Y110Z10SE100", "G1 X110Y110Z10AE100", "G1 X110Y110Z10_E100", "G1 X110 Y110 Z10 QE100", "G01X110Y110SE5", "g1 x110y110se5", "N5G1 X110Y110SE5", "N5 G01 X110 TEMPERATURE5", "G0X110QE.5", "G2 X110Y110I5J5SE1", "G003 X110Y110I5J5_e-1", "G92 E0G1 X110SE5", "N-5 G1 X110 Y110 Z10 E100", "N 5 G1 X110 Y110 Z10 E100", "G+1 X110 Y110 E5")
    private val hidesACommand = listOf("M400G1 X110 Y110 Z10 E100", "M400G1Z0", "T0G1Z0", "1G1 Z0", "G1 X5G1Z0", "M106 S5G1Z0", "G4 P5M104S400", "G28M104S400", "M400M104 S400", "T0M104 S400", "M106 S5M109 S400", "M73 P1.M190S150",
        "G91X0", "g91x0", "N5G91", "N-5 G91", "N5M82", "M83E0", "G18F100", "G20X1", "G091X0", "G90G91")
    private val hidesNothing = listOf("G1Z5", "G1 X10Y10", "G92E0", "G92X5E0", "N5G92E0", "G28Z", "G9111 bedTemp=60 extruderTemp=220", "G9111 size_e5=1", "G9111 temperature-5", "G9111 speed1", "G29 size5", "M1002 judge_flag g29_before_print_flag", "M1006 A0 B10 L100 M60 N60", "M106 P2S255", "M620 S0A", "M117 G1X5E5", "M117 M104S400")

    @Test fun whatIsWrittenWithoutSpacesIsRefusedInTheStartSequenceToo() {
        val start = finished("Bambu Lab X1 Carbon").substringBefore("; CHANGE_LAYER") + "G90\nM83\nG1 X20 Y20 Z20\n"
        // The print goes on past the pile that such a line may have left.
        val then = "\nG1 X20 Y20 Z20\n; CHANGE_LAYER\nG1 X100 Y110 Z0.2\nG1 X120 E1\n"
        for (g in laysGlued + hidesACommand) assertTrue(problems(start + g + then).any { "is not written as slicers write it" in it }, g)
        for (g in hidesNothing) assertEquals(emptyList(), problems(start + g + then), g)
        // Once the print has begun, no such line passes that a printer may read another way.
        for (g in laysGlued + hidesACommand) assertTrue(problems(finished("Bambu Lab X1 Carbon") + g + "\n").any { "is not written as slicers write it" in it }, g)
    }

    @Test fun numbersBeyondAnyPlaceAreRefused() {
        val print = finished("Bambu Lab X1 Carbon"); val nines = "9".repeat(400)
        for (g in listOf("G1 X$nines", "G1 E$nines", "G1 X20 Y20 E-$nines", "G1 Y$nines E1", "G1 Z-$nines", "G92 E0\nG92 E$nines\nG1 X20 E1", "G2 X20 Y30 I-$nines J0", "G1 F$nines", "G2 X30 Y30 I$nines J1 E1", "G3 X30 Y30 R$nines E1", "G1 Z2000000000", "G92 E$nines", "M206 X$nines"))
            assertTrue(problems("$print$g\n").any { "is not written as slicers write it" in it }, g.take(20))
        for (g in listOf("G1 E12345678.9 F84000", "G1 X100 Y100 E999999", "M73 P1 S$nines", "M204 S1000000", "G4 P4000000", "G4 S999999999")) assertTrue(problems("$print$g\n").none { "is not written" in it }, g.take(30))
        // In the start sequence as well where it lays material.
        assertTrue(problems(print.substringBefore("; CHANGE_LAYER") + "G1 X20 Y20 Z3\nG1 X30 E$nines\n; CHANGE_LAYER\n").any { "is not written as slicers write it" in it })
    }

    @Test fun aLetterWithoutItsNumberIsRefused() {
        val print = finished("Bambu Lab X1 Carbon"); val start = print.substringBefore("; CHANGE_LAYER")
        for (g in listOf("M 104 S400", "G 1 Z0", "T 1", "m", "N5 G 1 Z0", "M190*S351", "G1 X20*Z0", "M400*", "N5 G1 X20*7 Z0", "M400*7*8")) for (file in listOf("$print$g\n", "$start$g\n; CHANGE_LAYER\n")) assertTrue(problems(file).any { "is not written as slicers write it" in it }, g)
    }

    @Test fun aChecksumIsNoneOfThat() {
        val print = finished("Bambu Lab X1 Carbon")
        for (g in listOf("N5 G1 X100 Y20 Z30*71", "M400*7 ", "M400*7 ; a*b", "M117 5*x", "G1 X100 ; *Z0")) assertEquals(emptyList(), problems("$print$g\n"), g)
        // Leading zeros after the dot are none either.
        assertTrue(problems("${print}G1 Z5\nM620.01 X100 Y100\n").any { "M620.1 " in it }); assertEquals(emptyList(), problems("${print}M620.010 A1\nM109.00\n"))
    }

    @Test fun settingsAreReadAsStrictlyAsMoves() {
        for (v in listOf("5f", "5d", "0x1p3", "Infinity", "NaN", "5\u0000", "1_0", "\u0665")) {
            assertEquals(0.0, SequenceGcode.hop(mapOf("z_hop" to v)), v); assertEquals(null, SequenceGcode.number(v), v)
            assertEquals(Clearance.of("Bambu Lab X1 Carbon") { null }, Clearance.of("Bambu Lab X1 Carbon") { v }, v)
        }
        assertEquals(0.4, SequenceGcode.hop(mapOf("z_hop" to "0.4,.2"))); assertEquals(200.0, Clearance.of("Bambu Lab X1 Carbon") { if (it == "extruder_clearance_max_radius") " 2e2 " else null }.radius)
    }

    @Test fun anOddMoveInTheStartSequenceLosesThePlace() {
        val header = finished("Bambu Lab X1 Carbon").substringBefore("; CHANGE_LAYER") + "G90\nG1 X20 Y20 Z5\n"
        for (g in listOf("G1Z0", "G1 X100Z0", "G1 Z0 Z25", "N5G1 Z0")) {
            assertTrue(problems(header + g + "\n; CHANGE_LAYER\nG1 X20 Y20 E1\n").single().contains("from a height Pandy does not know"), g)
            // Known again once moves name it.
            assertEquals(emptyList(), problems(header + g + "\n; CHANGE_LAYER\nG1 X20 Y20 Z0.2\nG1 X30 Y20 E1\n"), g)
        }
        assertEquals(emptyList(), problems(header + "; CHANGE_LAYER\nG1 X20 Y20 E1\n"))
        // Beside a post laid at 5 mm by the start sequence: the head may be down at the bed when it moves on.
        fun post(g: String) = problems(header + "G1 Z5\nG1 X40 Y20 E5\nG1 X150 Y150\n$g; CHANGE_LAYER\nG1 X30 Y20\n")
        for (g in listOf("G1Z0", "G1 X100Z0", "G1 Z0 Z25")) assertTrue(post(g + "\n").any { "position is not known reaches Z 0 mm" in it }, g)
        assertEquals(emptyList(), post(""))
    }

    @Test fun aVeryLongWordIsReadQuickly() {
        val took = kotlin.time.measureTime {
            assertTrue(problems(finished("Bambu Lab X1 Carbon") + "G1 X${"1".repeat(60_000)}Z0\n").any { "is not written as slicers write it" in it })
        }
        assertTrue(took.inWholeSeconds < 10, "$took")
    }

    @Test fun offsetsAfterThePrintHasBegunAreRefused() {
        val print = finished("Bambu Lab X1 Carbon")
        for (g in listOf("G10 L2 P1 Z-20", "G29.1 Z-0.5", "M206 Z-20", "M206 X50", "M290 Z-1", "G52 Z-5", "G53 G1 Z0"))
            assertTrue(problems(print + g + "\n").single().contains("moves the coordinates once the print has begun"), g)
        // In the start sequence they are the printer maker's.
        assertEquals(emptyList(), problems(finished("Bambu Lab X1 Carbon").replace("M83\n", "M83\nG29.1 Z-0.02\n")))
    }

    @Test fun probingAfterThePrintIsRefused() {
        val print = finished("Bambu Lab X1 Carbon")
        for (g in listOf("G38 Z0", "G38.2 Z0", "G38.3 X20 Z5 F100", "G38.4 Z30", "G38.5 Z0"))
            assertTrue(problems(print + g + "\n").single().contains("drives the nozzle down to the bed"), g)
        // The makers' own commands above the print stay allowed; their Z may be a setting (the A2L's clog check).
        for (g in listOf("G150.3", "G34 K0", "G390.7 M7 S1 Z2.5")) assertEquals(emptyList(), problems(print + g + "\n"), g)
    }

    @Test fun whatPandyCannotFollowIsRefused() {
        val start = Plates.HEADER + "; start printing object, unique label id: 1\nG1 Z0.2\nG1 X20 Y20\n"
        val column = (1..100).joinToString("") { "G1 Z${it * 0.2}\nG1 X20.5 Y20 E0.1\nG1 X20 Y20 E0.1\n" } + "; stop printing object, unique label id: 1\n"
        assertTrue(problems(start + column + "G20\n").single().contains("inches"))
        assertTrue(problems(start + column + "G18\nG2 X40 Z5 I10 K0\n").any { "outside the XY plane" in it })
        assertEquals(emptyList(), problems(start + column + "G18\nG17\nG1 Z21\nG2 X40 Y20 I10 J0\n"))
        // After an unknown command (above the print, so it is fine itself) the head could be anywhere: coming down
        // below the print's top before X, Y and Z are named again is refused; going on above it is not.
        val above = start + column + "G1 Z25\nM9999\n"
        assertEquals(emptyList(), problems(above + "G1 Z26\nG1 X200 Y200 Z30\n"))
        assertTrue(problems(above + "G1 X100\nG1 Z1\n").single().contains("the head's position is not known reaches Z 1 mm"))
        // Once known again, moves are followed as before.
        assertTrue(problems(above + "G1 X100 Y100 Z25\nG1 X60 Y20 Z1\n").single().contains("the toolhead"))
    }

    @Test fun theStartSequenceIsThePrinterMakers() {
        // Purge lines and homing before the first layer, a low purge line touched by the first layer, and a purge
        // in front of the plate: none of it is the print's.
        val g = Plates.HEADER.replace("G1 X200 E10\n", "G1 X200 E10\nG1 Y-0.5 Z5.8\nG1 X250 E10\nG28\nG1 X100 Y100 Z0.2\n") +
            "; CHANGE_LAYER\n; start printing object, unique label id: 1\nG1 Z0.2\nG1 X128 Y0.5 E1\nG1 X140 Y0.5 E1\n; stop printing object, unique label id: 1\n"
        assertEquals(emptyList(), problems(g))
        // But homing once the print has grown is not.
        val grown = g + (1..30).joinToString("") { "G1 Z${it * 0.2}\nG1 X128 Y20 E1\n" } + "G28\n"
        assertTrue(problems(grown).single().contains("G28 drives the nozzle down to the bed after 6 mm"))
    }

    @Test fun unlabelledPrintsAreOneObject() {
        // A file without object labels: everything printed counts as one, so a toolhead coming down beside an
        // earlier part of it is still caught.
        val g = Plates.HEADER + "; CHANGE_LAYER\n" + (1..100).joinToString("") { "G1 Z${it * 0.2}\nG1 X20.5 Y20 E0.1\nG1 X20 Y20 E0.1\n" } +
            "G1 Z25\nG1 X80 Y20\nG1 Z0.2\nG1 X81 Y20 E1\n"
        assertTrue(problems(g).single().contains("material outside any object"))
    }

    @Test fun filesWithoutStartMarkersAreCheckedFromTheTop() {
        // No labels and no layer markers: everything counts, the start sequence too.
        val g = "G28\nG90\nM83\nG1 Z0.2 F600\nG1 X20 Y20\n" + (1..100).joinToString("") { "G1 Z${it * 0.2}\nG01 X20.5 Y20 E0.1\nG1 X20 Y20 E0.1\n" } +
            "G1 Z25\nG00 X80 Y20\nG1 Z0.2\n"
        assertTrue(problems(g).single().contains("the toolhead"), "${problems(g)}")
        // OrcaSlicer's layer marker ends the start sequence as Bambu Studio's does.
        assertTrue(problems("G1 X0 Y0 Z5\nM83\n;LAYER_CHANGE\n" + g.substringAfter("G1 X20 Y20\n")).single().contains("the toolhead"))
    }

    @Test fun atMostFiveProblems() {
        val plate = (0 until 8).map { Plates.box("o$it", 10.0 + it * 30.0, 20.0, 10.0, 10.0, 10.0 + it) }
        val p = problems(Plates.slice(plate))
        assertEquals(SequenceGcode.MAX_PROBLEMS, p.size)
        assertEquals(p.size, p.distinct().size)
        assertTrue(p.all { it.startsWith("Line ") })
    }

    @Test fun manySmallObjects() {
        val plate = (0 until 13).map { Plates.box("o$it", 10.0 + (it % 4) * 60.0, 10.0 + (it / 4) * 60.0, 5.0, 5.0, 2.0) }
        // Lower than the nozzle and 55 mm apart: fine, whatever the count.
        assertEquals(emptyList(), problems(Plates.slice(plate, layer = 0.5)))
    }

    /**
     * Random plates sliced by object: whatever the plate check lets through, the G-code check passes; and whenever
     * the brute-force search finds a collision beyond the G-code check's allowance, the G-code check finds one too.
     */
    @Test fun randomPlatesSlicedByObject() {
        val r = Random(4242)
        var passed = 0; var caught = 0
        repeat(250) {
            val plate = randomPlate(r).map { it.copy(height = minOf(it.height, 60.0)) }
            val g = Plates.slice(plate, layer = 2.0)
            val p = problems(g)
            if (SequentialPlate.check(plate, x1).isEmpty()) { passed++; assertEquals(emptyList(), p, "$plate") }
            if (Plates.collides(plate, x1, shrink = SequenceGcode.SLACK + 0.05, layer = 2.0)) { caught++; assertTrue(p.isNotEmpty(), "missed: $plate") }
        }
        assertTrue(passed > 20 && caught > 50, "passed $passed, caught $caught")
    }

    /** Random travel heights between objects: too low over a taller, earlier object is caught. */
    @Test fun randomTravelHeights() {
        val r = Random(99)
        var caught = 0
        repeat(150) {
            val plate = randomPlate(r).map { it.copy(height = minOf(it.height, 30.0)) }
            if (SequentialPlate.check(plate, x1).isNotEmpty()) return@repeat
            val lift = r.nextDouble(0.0, 35.0)
            val g = Plates.slice(plate, layer = 2.0) { _, _ -> lift }
            val p = problems(g)
            // Travelling from object k to k+1 at [lift], straight across: does it pass within reach of a taller one?
            var hits = false
            for (k in 0 until plate.size - 1) {
                val from = plate[k].hull.let { h -> io.github.gccammelli.pandy.studio.model.P2(h.sumOf { it.x } / h.size, h.sumOf { it.y } / h.size) }
                val to = plate[k + 1].hull.let { h -> io.github.gccammelli.pandy.studio.model.P2(h.sumOf { it.x } / h.size, h.sumOf { it.y } / h.size) }
                for (j in 0..k) {
                    val d = Planar.segmentHull(from, to, plate[j].hull)
                    val h = plate[j].height
                    if ((h > lift + x1.nozzleHeight && d < x1.radius - SequenceGcode.SLACK - 0.05) || (h > lift + 1.75 && d < Clearance.NOZZLE_RADIUS - 0.55)) hits = true
                }
            }
            if (hits) { caught++; assertTrue(p.isNotEmpty(), "missed at lift $lift: $plate") }
            if (lift >= plate.maxOf { it.height } + 0.05) assertEquals(emptyList(), p, "lift $lift over ${plate.maxOf { it.height }}")
        }
        assertTrue(caught > 10, "caught $caught")
    }
}

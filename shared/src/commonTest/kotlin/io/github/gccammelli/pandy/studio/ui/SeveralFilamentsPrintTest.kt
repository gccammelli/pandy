// SPDX-License-Identifier: MIT
// Copyright (c) Giancarlo Cammelli
package io.github.gccammelli.pandy.studio.ui

import io.github.gccammelli.pandy.MaterialMismatch
import io.github.gccammelli.pandy.AmsInfo
import io.github.gccammelli.pandy.Entity
import io.github.gccammelli.pandy.LanConfig
import io.github.gccammelli.pandy.Printer
import io.github.gccammelli.pandy.PrinterInfo
import io.github.gccammelli.pandy.json
import io.github.gccammelli.pandy.lanEntities
import io.github.gccammelli.pandy.loadedSpools
import io.github.gccammelli.pandy.trayNozzles
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.jsonObject
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** Which AMS tray each filament of a plate with several is printed from: a wrong one prints the wrong material. */
class SeveralFilamentsPrintTest {
    private val red = TestTray("GFA00", "PLA", "FF0000"); private val blue = TestTray("GFA00", "PLA", "0000FF")
    private val white = TestTray("GFA00", "PLA", "FFFFFF"); private val petg = TestTray("GFG02", "PETG", "00FF00")

    /** An AMS: its number, its trays and what it says about the nozzle it feeds (null: nothing). */
    private class Unit(val number: Int, val trays: List<TestTray?>, val nozzle: String? = null, val assumed: Boolean = false)

    private fun printer(vararg units: Unit, ext: TestTray? = null, model: String = "X1C"): Printer {
        val states = mutableListOf(entityOf("sensor.ext", ext), Entity("binary_sensor.online", "on", JsonObject(emptyMap())))
        val ams = units.mapIndexed { n, u ->
            u.trays.forEachIndexed { i, t -> states += entityOf("sensor.u${n}_$i", t) }
            u.nozzle?.let { states += Entity("sensor.n$n", it, JsonObject(if (u.assumed) mapOf("assumed" to JsonPrimitive(true)) else emptyMap())) }
            AmsInfo("u$n", n + 1, if (u.number >= 128) "AMS HT" else "AMS", mapOf("sensor.connected_nozzle" to "sensor.n$n"), u.trays.indices.associate { it + 1 to "sensor.u${n}_$it" }, u.number)
        }
        return Printer(PrinterInfo("p", "S1", "Bench", model, null, mapOf("binary_sensor.online" to "binary_sensor.online"), ams, listOf("sensor.ext")), states.associateBy { it.id })
    }
    private fun f(id: Int, t: TestTray) = mapOf("id" to "$id", "type" to t.type, "color" to "#${t.color}")
    private fun print(vararg filaments: Map<String, String>, nozzles: List<String?> = emptyList()) =
        StudioPrint(byteArrayOf(1), "Cube", "Bambu Lab X1 Carbon 0.4 nozzle", filaments.toList(), nozzles = nozzles)
    private fun Printer.pick(tray: Int) = PickedSpool(tray, loadedSpools().first { it.first == tray }.second)

    @Test fun theMappingNamesEachFilamentsTrayByItsNumberInTheFile() {
        val p = printer(Unit(0, listOf(white, red, null, petg)), Unit(1, listOf(blue)))
        // The file's filaments 1 and 4: the two between them aren't printed, and get no tray.
        val plate = print(f(1, blue), f(4, petg))
        assertEquals(listOf(4, 3), studioTrays(plate, p))
        assertEquals(listOf(4, -1, -1, 3), studioMapping(plate, p))
        assertEquals(listOf(-1, 1, 0), studioMapping(print(f(2, red), f(3, white)), p))
        // An AMS HT has numbers of its own.
        assertEquals(listOf(128, 0), studioMapping(print(f(1, blue), f(2, red)), printer(Unit(128, listOf(blue)), Unit(0, listOf(red)))))
    }

    @Test fun twoFilamentsAreNeverMatchedToOneSpool() {
        val pink = TestTray("", "PLA", "FF8080"); val dark = TestTray("", "PLA", "AA0000")
        val p = printer(Unit(0, listOf(red, blue)))
        // Both are nearest to red: the nearer one gets it.
        assertEquals(listOf(1, 0), studioTrays(print(f(1, pink), f(2, dark)), p))
        assertEquals(listOf(-1, 0), studioTrays(print(f(1, pink), f(2, dark)), printer(Unit(0, listOf(red)))))
        assertNull(studioMapping(print(f(1, pink), f(2, dark)), printer(Unit(0, listOf(red)))))
        // Choosing it for both is the user's to do, and changes nothing else.
        val plate = print(f(1, pink), f(2, dark))
        assertEquals(listOf(0, 0), studioMapping(plate, p, mapOf(0 to p.pick(0))))
    }

    @Test fun aChoiceThatFreesASpoolGivesItToTheFilamentLeftWithout() {
        val p = printer(Unit(0, listOf(red, petg)))
        val plate = print(f(1, red), f(2, red))
        assertEquals(listOf(0, -1), studioTrays(plate, p))
        assertEquals(listOf(1, 0), studioTrays(plate, p, mapOf(0 to p.pick(1))))
    }

    @Test fun whenNoLoadedSpoolCanPrintAFilamentTheReasonIsKnown() {
        val p = printer(Unit(0, listOf(red, blue)), ext = red, model = "H2D")
        val plate = print(f(1, red), f(2, blue), nozzles = listOf("left", "left"))
        assertEquals(listOf(-1, -1), studioTrays(plate, p))
        assertEquals("Pandy doesn't know which nozzle AMS A1 feeds, and this filament is for the left one.", noSpoolReason(plate, p, 0))
        // One that can print it, or none of the type: nothing to explain.
        assertNull(noSpoolReason(print(f(1, red), f(2, blue)), printer(Unit(0, listOf(red))), 0))
        assertNull(noSpoolReason(print(f(1, petg)), p, 0))
        val oneSideKnown = printer(Unit(0, listOf(red)), Unit(1, listOf(red), "left"), model = "H2D")
        assertNull(noSpoolReason(plate, oneSideKnown, 0))
    }

    @Test fun anExternalSpoolIsNotForAPlateThatChangesFilaments() {
        val p = printer(Unit(0, listOf(red)), ext = blue)
        val plate = print(f(1, red), f(2, blue))
        assertEquals(listOf(0, -1), studioTrays(plate, p))
        val picked = mapOf(1 to p.pick(254))
        assertEquals(listOf(0, 254), studioTrays(plate, p, picked))
        assertEquals("A plate with several filaments takes them all from an AMS, not from an external spool.", trayProblem(plate, p, 1, 254))
        assertNull(studioMapping(plate, p, picked)); assertNull(trayProblem(plate, p, 1, -1), "no spool is another message")
        // A plate with one filament still prints from it.
        assertEquals(listOf(254), studioMapping(print(f(1, blue)), printer(Unit(0, listOf(petg)), ext = blue)))
        // No AMS at all: nothing to change filaments with.
        assertEquals(listOf(-1, -1), studioTrays(plate, printer(ext = red)))
    }

    /** Each filament's material is compared with its own spool's, also when the plate leaves out numbers. */
    @Test fun aSpoolOfAnotherMaterialIsNamedForItsFilament() {
        val support = TestTray("GFS02", "Sup.PLA", "FFFFFF")
        val p = printer(Unit(0, listOf(red, petg, support)))
        // The support filament under the slicer's name for it; plain PLA doesn't take that spool.
        val plate = print(f(1, red), f(3, support.copy(type = "PLA-S")))
        assertEquals(listOf(0, -1, 2), studioMapping(plate, p)); assertEquals(emptyList(), studioMismatches(plate, p))
        assertEquals(listOf(0, -1), studioTrays(print(f(1, red), f(2, white)), p))
        val picked = mapOf(1 to p.pick(1))
        assertEquals(listOf(MaterialMismatch(1, "PLA-S", 1, "PETG")), studioMismatches(plate, p, picked))
        assertEquals(listOf(0, -1, 1), studioMapping(plate, p, picked), "the sheet asks; the user may go ahead")
    }

    @Test fun onTwoNozzlesATrayMustFeedTheNozzleItsFilamentWasSlicedFor() {
        val left = Unit(0, listOf(red, blue), "left"); val right = Unit(1, listOf(red, blue), "right")
        val p = printer(left, right, model = "H2D")
        assertEquals(listOf(4, 1), studioMapping(print(f(1, red), f(2, blue), nozzles = listOf("right", "left")), p))
        assertEquals(listOf(0, 1), studioMapping(print(f(1, red), f(2, blue), nozzles = listOf("left", "left")), p))
        val plate = print(f(1, red), f(2, petg), nozzles = listOf("right", "right"))
        assertEquals(listOf(4, -1), studioTrays(plate, p))
        assertTrue(trayProblem(plate, p, 0, 0)!!.startsWith("This filament was sliced for the right nozzle, and AMS A1 feeds the left one."))
        assertNull(studioMapping(plate, p, mapOf(0 to p.pick(0), 1 to p.pick(5))))
        assertEquals(listOf(4, 5), studioMapping(plate, p, mapOf(1 to p.pick(5))))
        // A track switch reaches both.
        assertEquals(listOf(0, 1), studioMapping(print(f(1, red), f(2, blue), nozzles = listOf("right", "left")), printer(Unit(0, listOf(red, blue), "track_switch"), model = "H2D")))
        // Nothing is guessed: not the AMS's nozzle, not the file's.
        for (unknown in listOf(Unit(0, listOf(red, blue)), Unit(0, listOf(red, blue), "unknown"), Unit(0, listOf(red, blue), "left", assumed = true))) {
            val q = printer(unknown, model = "H2D")
            assertNull(studioMapping(print(f(1, red), f(2, blue), nozzles = listOf("left", "left")), q))
            assertEquals("Pandy doesn't know which nozzle AMS A1 feeds, and this filament is for the left one.", trayProblem(print(f(1, red), f(2, blue), nozzles = listOf("left", "left")), q, 0, 0))
        }
        assertNull(studioMapping(print(f(1, red), f(2, blue)), p))
        assertEquals(listOf(0), studioMapping(print(f(1, red)), p)) // one filament and no nozzle named goes as before
    }

    /** The side chosen in Studio holds for a plate with one filament too: its G-code is for that nozzle. */
    @Test fun oneFilamentSlicedForANozzleIsNotPrintedFromTheOtherSide() {
        val p = printer(Unit(0, listOf(red, blue), "left"), Unit(1, listOf(blue), "right"), ext = red, model = "H2D")
        // Red is on the left only: the right nozzle takes the right AMS's spool, or the external one.
        val plate = print(f(1, red), nozzles = listOf("right"))
        assertEquals(listOf(4), studioTrays(plate, p))
        assertNull(studioMapping(plate, p, mapOf(0 to p.pick(0))))
        assertTrue(trayProblem(plate, p, 0, 0)!!.startsWith("This filament was sliced for the right nozzle"))
        assertNull(trayProblem(plate, p, 0, 254))
        assertEquals(listOf(254), studioMapping(plate, p, mapOf(0 to p.pick(254))))
        // Only the wrong side holds the type: shown, so the sheet can say why it can't print.
        val wrong = printer(Unit(0, listOf(red), "left"), model = "H2D")
        assertEquals(listOf(0), studioTrays(plate, wrong)); assertNull(studioMapping(plate, wrong))
        // A printer that doesn't say which nozzle its AMS feeds goes as before.
        assertEquals(listOf(0), studioMapping(plate, printer(Unit(0, listOf(red)), model = "H2D")))
    }

    @Test fun aSpoolRemembersTheNozzleItsAmsFeeds() {
        val p = printer(Unit(0, listOf(red), "left"), Unit(1, listOf(red), "track_switch"), Unit(2, listOf(red), "right", assumed = true), model = "H2D")
        fun nozzle(tray: Int) = p.spoolSource(tray, p.loadedSpools().first { it.first == tray }.second).nozzle
        assertEquals(listOf("left", null, null), listOf(0, 4, 8).map(::nozzle))
        assertEquals(setOf("left", "right"), p.trayNozzles(4)); assertNull(p.trayNozzles(254))
        val silent = Printer(p.info.copy(ams = p.info.ams.map { it.copy(ids = emptyMap()) }), p.info.ams.flatMap { it.trays.values }.associateWith { entityOf(it, red) })
        assertNull(silent.spoolSource(8, silent.loadedSpools().first { it.first == 8 }.second).nozzle, "no such sensor")
        val one = printer(Unit(0, listOf(red), "left"))
        assertNull(one.spoolSource(0, one.loadedSpools().single().second).nozzle)
    }

    @Test fun theAmsNozzleIsAssumedOnlyWhenThePrinterDoesNotReportIt() {
        val report = json.parseToJsonElement("""{"print":{"ams":{"ams":[{"id":"0","info":"0x100","tray":[]},{"id":"1","tray":[]},{"id":"2","info":"0x000","tray":[]},{"id":"3","info":"0xE00","tray":[]}]}}}""").jsonObject
        val sensors = lanEntities(LanConfig("192.0.2.9", "S1", "code", "X2D"), report, true).filter { it.first.key == "connected_nozzle" }.map { it.second }
        assertEquals(listOf("left", "right", "right", "track_switch"), sensors.map { it.state })
        assertEquals(listOf(null, JsonPrimitive(true), null, null), sensors.map { it.attrs["assumed"] })
        // A number Pandy doesn't know says nothing either.
        val other = json.parseToJsonElement("""{"print":{"ams":{"ams":[{"id":"0","info":"0x200","tray":[]}]}}}""").jsonObject
        assertEquals(JsonPrimitive(true), lanEntities(LanConfig("192.0.2.9", "S1", "code", "X2D"), other, true).first { it.first.key == "connected_nozzle" }.second.attrs["assumed"])
    }
}

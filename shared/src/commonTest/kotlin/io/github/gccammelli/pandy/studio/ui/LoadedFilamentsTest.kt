// SPDX-License-Identifier: MIT
// Copyright (c) Giancarlo Cammelli
package io.github.gccammelli.pandy.studio.ui

import io.github.gccammelli.pandy.AmsInfo
import io.github.gccammelli.pandy.Entity
import io.github.gccammelli.pandy.Printer
import io.github.gccammelli.pandy.PrinterInfo
import io.github.gccammelli.pandy.autoMapping
import io.github.gccammelli.pandy.h3cPrinter
import io.github.gccammelli.pandy.h3cStatus
import io.github.gccammelli.pandy.json
import io.github.gccammelli.pandy.studio.model.Shapes
import io.github.gccammelli.pandy.studio.studio.Studio
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonObject
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** What a tray reports: Bambu's filament id, material and colour (RRGGBB); null is an empty tray. */
internal data class TestTray(val id: String, val type: String, val color: String, val name: String = type)

/** The state of tray [t], as the Bambu Lab integration reports it. */
internal fun entityOf(id: String, t: TestTray?) = Entity(id, t?.name ?: "Empty", if (t == null) json.parseToJsonElement("""{"empty":"true","type":""}""").jsonObject else
    json.parseToJsonElement("""{"name":"${t.name}","type":"${t.type}","color":"#${t.color}FF","empty":"false","filament_id":"${t.id}"}""").jsonObject)

/** A printer with one AMS holding [trays] and, with [ext], an external spool. */
internal fun printerWith(trays: List<TestTray?>, ext: TestTray? = null, model: String = "X1C", serial: String = "S1", online: Boolean = true,
                         unit: (Map<Int, String>) -> AmsInfo = { AmsInfo("a", 1, "AMS", emptyMap(), it) }): Printer {
    val states = trays.mapIndexed { i, t -> entityOf("sensor.tray${i + 1}", t) } + entityOf("sensor.ext", ext) +
        Entity("binary_sensor.online", if (online) "on" else "off", JsonObject(emptyMap()))
    val info = PrinterInfo("p", serial, "Bench", model, null, mapOf("binary_sensor.online" to "binary_sensor.online"),
        listOf(unit(trays.indices.associate { it + 1 to "sensor.tray${it + 1}" })), listOf("sensor.ext"))
    return Printer(info, states.associateBy { it.id })
}

/** The connected printer's loaded spools in Studio's filament sheet, and on to the print sheet. */
class LoadedFilamentsTest {
    private val printers = """"compatible_printers":["Bambu Lab X1 Carbon 0.4 nozzle"]"""
    private fun filament(name: String, id: String, type: String, color: String = "") =
        """{"type":"filament","name":"$name","instantiation":"true","filament_id":"$id","filament_type":["$type"],$color$printers}"""
    private val names = listOf("Bambu PLA Basic @BBL X1C", "Bambu PETG HF @BBL X1C", "Generic PLA High Speed @BBL X1C", "Generic PLA @BBL X1C", "Generic TPU for AMS @BBL X1C")

    /** The same profiles with Bambu's own filament ids, or with OrcaSlicer's and its table of Bambu's. */
    private fun files(orca: Boolean) = studioTestProfiles.toMutableMap().apply {
        fun id(bambu: String) = if (orca) "OF$bambu" else bambu
        put("profiles/BBL.json", getValue("profiles/BBL.json").replace(Regex(""""filament_list":\[.*]""")) {
            """"filament_list":[${names.mapIndexed { i, n -> """{"name":"$n","sub_path":"filament/$i.json"}""" }.joinToString(",")}]""" })
        put("profiles/BBL/filament/0.json", filament(names[0], id("GFA00"), "PLA"))
        put("profiles/BBL/filament/1.json", filament(names[1], id("GFG02"), "PETG"))
        put("profiles/BBL/filament/2.json", filament(names[2], id("GFL95"), "PLA"))
        put("profiles/BBL/filament/3.json", filament(names[3], id("GFL99"), "PLA"))
        put("profiles/BBL/filament/4.json", filament(names[4], id("GFU98"), "TPU-AMS"))
        if (orca) put("printers/bambu_filament_ids.json",
            """{"filaments":{${listOf("GFA00", "GFG02", "GFL95", "GFL99", "GFU98").joinToString(",") { """"OF$it":{"bambu_id":"$it","name":"x"}""" }}}}""")
    }
    private fun studio(orca: Boolean = false) = runBlocking { Studio(StudioTestHost(files(orca)), this).also { it.load().join(); assertNull(it.loadError) } }

    private val white = TestTray("GFA00", "PLA", "FFFFFF", "Bambu PLA Basic")
    private val petg = TestTray("GFG02", "PETG", "00AE42", "Bambu PETG HF")
    private val custom = TestTray("P1234567", "PLA", "0000FF", "My PLA")

    @Test fun eachSpoolIsOfferedWithItsPlaceAndItsOwnProfileFromEitherEngine() {
        for (orca in listOf(false, true)) {
            val got = loadedFilaments(studio(orca), printerWith(listOf(white, null, petg, null), ext = TestTray("GFL99", "PLA", "F98C36")))
            assertEquals(listOf("A1", "A3", "Ext"), got.map { it.label }, "orca=$orca")
            assertEquals(listOf(names[0], names[1], names[3]), got.map { it.preset?.name }, "orca=$orca")
            assertTrue(got.all { it.exact })
            assertEquals(listOf(0, 2, 254), got.map { it.source.tray })
        }
    }

    @Test fun anUnknownFilamentGetsTheGenericProfileOfItsMaterialAndNeverAnotherMaterials() {
        val got = loadedFilaments(studio(), printerWith(listOf(custom, TestTray("", "TPU-AMS", "111111"), TestTray("GFB00", "ABS", "222222"), TestTray("", "?", "333333"))))
        assertEquals(listOf("A1", "A2", "A3"), got.map { it.label }) // "?" is a spool nobody has set up
        assertEquals(listOf(names[3], names[4], null), got.map { it.preset?.name })
        assertTrue(got.none { it.exact })
    }

    @Test fun anIdOfAnotherMaterialThanTheTrayNamesIsNotTrusted() {
        val got = loadedFilaments(studio(), printerWith(listOf(TestTray("GFL99", "PETG", "00AE42"), TestTray("GFG02", "PLA", "FFFFFF"), TestTray("GFA00", "Sup.PLA", "FFFFFF"))))
        assertEquals(listOf(null, names[3], names[0]), got.map { it.preset?.name }) // no generic PETG here; a support filament's profile says "PLA"
    }

    @Test fun onlyTheChosenPrintersOwnSpoolsAreOffered() {
        val s = studio()
        assertEquals(emptyList(), loadedFilaments(s, printerWith(listOf(white), online = false)))
        val mini = printerWith(listOf(white), model = "A1 mini")
        assertEquals(emptyList(), loadedFilaments(s, mini))
        assertEquals("To pick from the filaments loaded on Bench, choose the A1 mini as the printer.", spoolsHint(s, mini))
        assertNull(spoolsHint(s, printerWith(listOf(null), model = "A1 mini"))) // nothing loaded to pick from
        assertEquals("Bambu Studio has no profiles for the H3C, so the filaments loaded on Bench can't be used here.", spoolsHint(s, printerWith(listOf(white), model = "H3C")))
        assertNull(spoolsHint(s, printerWith(listOf(white))))
    }

    @Test fun anH3cOffersItsToolsAndItsExternalInputs() {
        val h3c = "Bambu Lab H3C 0.4 nozzle"
        val files = files(false).mapValues { (_, v) -> v.replace("Bambu Lab X1 Carbon", "Bambu Lab H3C") }
        val s = runBlocking { Studio(StudioTestHost(files), this).also { it.load(h3c).join() } }
        assertEquals(h3c, s.printer?.name)
        val report = h3cStatus().toString().replace("""{"id":"254"}""", """{"id":"254","tray_type":"PLA","tray_info_idx":"GFA00","tray_color":"FF0000FF"}""")
        val got = loadedFilaments(s, h3cPrinter(json.parseToJsonElement(report).jsonObject))
        // Tool 1 is empty; the fixture's spools say only their material.
        assertEquals((2..9).map { "Tool $it" } + "Ext 2", got.map { it.label })
        assertEquals((1..8).map { (32 shl 8) + it } + 254, got.map { it.source.tray })
        assertEquals(names[3], got[1].preset?.name)
        assertEquals(names[0], got.last().preset?.name); assertTrue(got.last().exact)
    }

    /** The filament sheet names a place as the print sheet does, from the tray number, not from the AMS's place in the list. */
    @Test fun anAmsHtAndASecondAmsAreNamedAsOnThePrintSheet() {
        val s = studio()
        fun named(tray: Int, label: String, unit: (Map<Int, String>) -> AmsInfo) {
            val got = loadedFilaments(s, printerWith(listOf(white), unit = unit)).single()
            assertEquals(tray, got.source.tray); assertEquals(label, got.label); assertEquals("AMS $label", trayLabel(tray))
        }
        named(128, "HT A") { AmsInfo("h", 2, "AMS HT", emptyMap(), it, protocolId = 128) }
        named(4, "B1") { AmsInfo("b", 1, "AMS", emptyMap(), it, protocolId = 1) } // the first AMS isn't connected
        // Home Assistant can list the HT first.
        val p = printerWith(listOf(white))
        val ht = AmsInfo("h", 1, "AMS HT", emptyMap(), p.info.ams.single().trays, protocolId = 128)
        val both = Printer(p.info.copy(ams = listOf(ht, p.info.ams.single().copy(index = 2, protocolId = 0))), listOf(entityOf("sensor.tray1", white), Entity("binary_sensor.online", "on", JsonObject(emptyMap()))).associateBy { it.id })
        assertEquals(listOf("A1", "HT A"), loadedFilaments(s, both).map { it.label })
    }

    private fun Studio.pick(slot: Int, f: LoadedFilament) = setFilament(slot, f.preset!!, "#${(f.spool.color and 0xFFFFFF).toString(16).padStart(6, '0').uppercase()}", f.source)
    private fun Studio.toPrint() = StudioPrint(byteArrayOf(1), "x", printer!!.name, usedFilaments(), spools = usedSpools())

    @Test fun thePickedSpoolIsTheOneThePrintSheetStartsWith() {
        val s = studio(); s.addSample("cube", Shapes.box(10f, 10f, 10f))
        val p = printerWith(listOf(white, white), ext = white.copy(color = "FF0000"))
        // The external spool, which matching alone would never prefer to an AMS one.
        s.pick(0, loadedFilaments(s, p).last())
        assertEquals("#FF0000", s.filaments[0].second)
        val print = s.toPrint()
        assertEquals(listOf(0), studioTrays(print, p))
        assertEquals(listOf(254), studioTrays(print, p, studioPicks(print, p)))
        // The second of two equal spools.
        s.pick(0, loadedFilaments(s, p)[1])
        s.toPrint().let { assertEquals(listOf(1), studioTrays(it, p, studioPicks(it, p))) }
    }

    /** Home Assistant calls a support filament "Sup.PLA", the slicer "PLA-S": PETG with PLA support finds both spools. */
    @Test fun aSupportSpoolIsMatchedUnderEitherName() {
        fun used(vararg types: String) = types.mapIndexed { i, type -> mapOf("id" to "${i + 1}", "type" to type, "color" to "#FFFFFF") }
        fun trays(p: Printer, vararg types: String) = used(*types).let { autoMapping(p, it) to studioTrays(StudioPrint(byteArrayOf(1), "x", "X1C", it), p) }
        val support = TestTray("GFS02", "Sup.PLA", "000000", "Support for PLA")
        // Plain PLA in the very colour asked for is still another material.
        val both = printerWith(listOf(white, petg, support))
        assertEquals(listOf(1, 2) to listOf(1, 2), trays(both, "PETG", "PLA-S"))
        assertEquals(listOf(0) to listOf(0), trays(both, "PLA"))
        assertEquals(listOf(2) to listOf(2), trays(printerWith(listOf(white, petg, support.copy(type = "PLA-S"))), "Sup.PLA"))
        assertEquals(null to listOf(1, -1), trays(printerWith(listOf(white, petg)), "PETG", "PLA-S"))
        // A file that names no material isn't matched to a spool that names none.
        assertEquals(null to listOf(1, -1), trays(printerWith(listOf(support.copy(type = "?"), petg)), "PETG", ""))
    }

    @Test fun aSpoolThatWasSwappedOrIsMissingStopsThePrintAndOneOfAnotherPrinterIsIgnored() {
        val s = studio(); s.addSample("cube", Shapes.box(10f, 10f, 10f))
        val p = printerWith(listOf(null, white))
        s.pick(0, loadedFilaments(s, p).single())
        val print = s.toPrint()
        fun lost(now: Printer) = lostPicks(print, now, studioPicks(print, now))
        assertEquals(setOf(0), studioPicks(print, p).keys); assertEquals(emptySet(), lost(p))
        for (other in listOf(printerWith(listOf(null, null)), printerWith(listOf(null, white.copy(color = "000000"))), printerWith(listOf(null, white.copy(id = "GFA05"))),
            printerWith(listOf(null, petg)), printerWith(listOf(white, null)))) assertEquals(setOf(0), lost(other))
        val second = printerWith(listOf(null, white), serial = "S2")
        assertEquals(emptyMap(), studioPicks(print, second)); assertEquals(emptySet(), lost(second))
    }

    @Test fun aSlotForgetsItsSpoolWhenItsFilamentOrColourChangesAndKeepsItWhenAnotherSlotGoes() {
        val s = studio()
        val p = printerWith(listOf(white, petg))
        val (a, b) = loadedFilaments(s, p)
        s.pick(0, a); s.pick(1, b)
        s.setFilament(2, s.filamentChoices.first { it.name == names[3] })
        assertEquals(listOf(a.source, b.source, null), (0..2).map(s::spoolOf))
        s.removeFilament(0)
        assertEquals(listOf(b.source, null, null), (0..2).map(s::spoolOf))
        s.setColor(0, "#123456"); assertNull(s.spoolOf(0))
        s.pick(0, a); s.setFilament(0, a.preset!!, s.filaments[0].second); assertNull(s.spoolOf(0)) // chosen from the full list
        s.pick(0, a); s.choosePrinter(s.printer!!); assertEquals(a.source, s.spoolOf(0))
    }

    @Test fun anObjectKeepsItsFilamentWhenAnEarlierSlotIsRemoved() {
        val s = studio(); s.addSample("cube", Shapes.box(10f, 10f, 10f))
        val (a, b, c) = loadedFilaments(s, printerWith(listOf(white, petg, custom)))
        s.pick(0, a); s.pick(1, b); s.pick(2, c); s.scene.objects.single().filament = 1
        s.removeFilament(0)
        assertEquals(mapOf(0 to b.source), s.usedSpools()); assertEquals("PETG", s.usedFilaments().single()["type"])
        s.removeFilament(0) // its own
        assertEquals(mapOf(0 to c.source), s.usedSpools())
    }

    @Test fun onlyFilamentsThePlateUsesBringTheirSpool() {
        val s = studio(); s.addSample("cube", Shapes.box(10f, 10f, 10f))
        val (a, b) = loadedFilaments(s, printerWith(listOf(white, petg)))
        s.pick(0, a); s.pick(1, b); s.scene.objects.single().filament = 1
        assertEquals(mapOf(0 to b.source), s.usedSpools()) // by place among the used ones
    }

    @Test fun aBrokenIdTableLeavesTheProfilesUsable() {
        val s = runBlocking { Studio(StudioTestHost(files(true) + ("printers/bambu_filament_ids.json" to "not json")), this).also { it.load().join() } }
        assertNull(s.loadError)
        assertEquals(names[3], loadedFilaments(s, printerWith(listOf(white))).single().preset?.name) // the generic one still fits
    }
}

package io.github.gccammelli.pandy

import kotlinx.serialization.json.JsonObject
import kotlin.test.Test
import kotlin.test.assertEquals

class MaterialsTest {
    private fun mismatch(filament: Int, from: String, tray: Int, to: String) = MaterialMismatch(filament, from, tray, to)

    @Test fun oneMaterialIsNamedOnBothSides() {
        val found = listOf(mismatch(0, "PLA", 0, "PETG"))
        assertEquals("Print PETG with PLA settings?", mismatchTitle(found))
        assertEquals("AMS A1 holds PETG, but this print is prepared for PLA. It would run at PLA temperatures, which can ruin the print or clog the nozzle.",
            mismatchText(found) { "AMS A1" })
    }

    @Test fun severalMaterialsAreEachNamedOnce() {
        val found = listOf(mismatch(0, "PLA", 0, "PETG"), mismatch(1, "PLA", 0, "PETG"), mismatch(2, "PLA", 1, "ABS"))
        assertEquals("Print PETG and ABS with PLA settings?", mismatchTitle(found))
        assertEquals("T0 holds PETG, but this print is prepared for PLA. T1 holds ABS, but this print is prepared for PLA. " +
            "It would run at PLA temperatures, which can ruin the print or clog the nozzle.", mismatchText(found) { "T$it" })
    }

    @Test fun namesAreComparedWithoutCaseOrSpaces() {
        assertEquals(true, sameMaterial("petg ", "PETG"))
        assertEquals(false, sameMaterial("PETG", "PETG-CF"))
        assertEquals(false, sameMaterial(null, "PLA"))
        // Home Assistant's name for a support filament and Bambu Studio's are one material; its profile may name only the plain one.
        assertEquals(true, sameMaterial("Sup.PLA", "PLA-S")); assertEquals(false, sameMaterial("Sup.PLA", "PLA"))
        assertEquals(true, slicedAs("PLA", "PLA-S")); assertEquals(true, slicedAs("Sup.ABS", "ABS-S")); assertEquals(false, slicedAs("PETG", "PLA-S"))
        assertEquals(true, alikeMaterial("PLA", "Sup.PLA")); assertEquals(true, alikeMaterial("pa-S", "PA")); assertEquals(false, alikeMaterial("PLA", "PETG"))
        assertEquals(true, alikeMaterial("PLA", "pla-s")); assertEquals(true, slicedAs("PLA", "pla-s")); assertEquals(false, sameMaterial("PLA", "pla-s"))
    }

    /** A printer without an AMS whose external holder has these attributes. */
    private fun loaded(attrs: String) = Printer(PrinterInfo("x", "serial", "X1C", "X1C", null, emptyMap(), emptyList(), listOf("sensor.ext")),
        mapOf("sensor.ext" to Entity("sensor.ext", "loaded", json.parseToJsonElement(attrs) as JsonObject)))

    @Test fun theTemperaturesOfTheFileAndTheSpoolAreToldWhenKnown() {
        val p = loaded("""{"type":"PETG","color":"#FFFFFF","nozzle_temp_min":"230","nozzle_temp_max":"260"}""")
        val found = materialMismatches(p, listOf("PLA"), listOf(254))
        assertEquals("Ext holds PETG, but this print is prepared for PLA. It would run at PLA temperatures (220 °C nozzle, 55 °C bed in the model's profile), " +
            "which can ruin the print or clog the nozzle. The PETG in Ext is set to 230 to 260 °C.", mismatchText(found, p, { "220 °C nozzle, 55 °C bed" }) { "Ext" })
    }

    @Test fun aMaterialNeitherSideNamesIsAskedAboutInsteadOfCompared() {
        val known = loaded("""{"type":"PETG","color":"#FFFFFF"}""")
        val unset = loaded("""{"type":"","color":"#FFFFFF"}""")
        assertEquals(emptyList(), materialMismatches(known, listOf(""), listOf(254)))
        assertEquals(emptyList(), materialMismatches(unset, listOf("PLA"), listOf(254)))
        assertEquals(emptyList(), unknownMaterials(known, listOf("PETG", "PLA"), listOf(254, -1)))
        val notSetUp = loaded("""{"type":"?","color":"#FFFFFF"}""") // how Home Assistant names a spool without a set filament
        assertEquals(emptyList(), materialMismatches(notSetUp, listOf("PLA"), listOf(254)))
        assertEquals(unknownMaterials(unset, listOf("PLA"), listOf(254)), unknownMaterials(notSetUp, listOf("PLA"), listOf(254)))
        fun text(p: Printer, type: String) = unknownText(unknownMaterials(p, listOf(type), listOf(254))) { "Ext" }
        assertEquals("Pandy doesn't know what Ext holds. This print is prepared for PLA: check that it's loaded.", text(unset, "PLA"))
        assertEquals("The file doesn't say which material it's prepared for. Check that it's PETG, which Ext holds.", text(known, " "))
        assertEquals("Pandy knows neither which material this print is prepared for nor what Ext holds. Check both.", text(unset, ""))
    }

    @Test fun theSlicerIsAskedForTheVerySpoolsThatDiffer() {
        val p = loaded("""{"type":"PETG","color":"#FFFFFF","filament_id":"GFG99"}""")
        val found = materialMismatches(p, listOf("PETG", "PLA"), listOf(-1, 254))
        assertEquals(listOf(null, SpoolProfile("PETG", "GFG99", "#FFFFFF")), spoolProfiles(p, 2, found))
        assertEquals(null, spoolProfiles(p, 2, emptyList())); assertEquals(null, spoolProfiles(p, 1, found))
        assertEquals(null, spoolProfiles(loaded("""{"type":"ABS","color":"#FFFFFF"}"""), 2, found)) // changed meanwhile
        val support = loaded("""{"type":"Sup.PLA","color":"#FFFFFF","filament_id":"GFS02"}""")
        assertEquals(listOf(SpoolProfile("PLA-S", "GFS02", "#FFFFFF")), spoolProfiles(support, 1, materialMismatches(support, listOf("PLA"), listOf(254)))) // as the slicers call it
        val odd = loaded("""{"type":"PET(G)","color":"#FFFFFF"}""")
        assertEquals(null, spoolProfiles(odd, 1, materialMismatches(odd, listOf("PLA"), listOf(254))))
        val text = "Ext holds PETG; the model was prepared for PLA. Pandy slices it with Bambu Studio's PETG settings for this printer: temperatures, cooling and flow. The designer's PLA settings are not used."
        assertEquals(text, replacementText(found, false) { "Ext" })
        assertEquals(text.replace("Bambu Studio's", "OrcaSlicer's"), replacementText(found, false, "OrcaSlicer") { "Ext" })
        assertEquals("$text This plate prints several filaments: check that these materials hold together.", replacementText(found, true) { "Ext" })
    }

    @Test fun aProjectTellsItsTemperaturesPerFilamentAndPlate() {
        val two = Project(emptyList(), null, listOf("PLA" to "#FFFFFF", "PETG" to "#000000"), false, nozzleTemps = listOf(220, 255), bedTemps = mapOf("textured_plate" to listOf(55, 70), "cool_plate" to listOf(35, 0)))
        assertEquals("255 °C nozzle, 70 °C bed", two.temperatures(1, "textured_plate"))
        assertEquals("255 °C nozzle", two.temperatures(1, "cool_plate"))
        assertEquals("255 °C nozzle", two.temperatures(1, null))
        assertEquals(null, Project(emptyList(), null, listOf("PLA" to "#FFFFFF"), false).temperatures(0, "textured_plate"))
    }
}

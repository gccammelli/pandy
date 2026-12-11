package io.github.gccammelli.pandy

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonObject
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** Home Assistant keeps the previous print's picture, weight and parts when it can't fetch the new job's file. */
class StaleJobDataTest {
    private val began = 1_797_014_940.0 // 2026-12-11T18:49:00Z
    private val keys = listOf("sensor.subtask_name", "sensor.start_time", "sensor.gcode_file_downloaded", "sensor.print_weight",
        "sensor.print_length", "image.cover_image", "image.pick_image", "image.top_image", "sensor.printable_objects", "sensor.gcode_file")

    private fun printer(task: String, fetched: String?, fetchedAt: Double?, start: String = "2026-12-11T18:49:00+00:00",
                        gcode: String? = null, top: String = "2026-12-11T18:49:41"): Printer {
        val objects = Json.parseToJsonElement("""{"objects":{"12":"lid"}}""").jsonObject
        val states = buildMap {
            put("sensor.subtask_name", Entity("sensor.subtask_name", task, JsonObject(emptyMap())))
            put("sensor.start_time", Entity("sensor.start_time", start, JsonObject(emptyMap())))
            if (fetched != null) put("sensor.gcode_file_downloaded", Entity("sensor.gcode_file_downloaded", fetched, JsonObject(emptyMap()), fetchedAt))
            put("sensor.print_weight", Entity("sensor.print_weight", "42.66", JsonObject(emptyMap())))
            put("sensor.print_length", Entity("sensor.print_length", "14.9", JsonObject(emptyMap())))
            for (i in listOf("image.cover_image", "image.pick_image")) put(i, Entity(i, "2026-12-11T18:49:41", JsonObject(emptyMap())))
            put("image.top_image", Entity("image.top_image", top, JsonObject(emptyMap())))
            if (gcode != null) put("sensor.gcode_file", Entity("sensor.gcode_file", gcode, JsonObject(emptyMap())))
            put("sensor.printable_objects", Entity("sensor.printable_objects", "1", objects))
        }
        return Printer(PrinterInfo("p", "SN", "Printer", "X1C", null, keys.associateWith { it }, emptyList(), emptyList()), states)
    }

    @Test fun anotherPrintsFileFetchedBeforeThisOneBeganIsNotShown() {
        val p = printer("tolerance_pei", "1307667-TT2_classic_all_plates_yellow_2.gcode.gcode", began - 4 * 3600)
        assertTrue(p.jobDataStale)
        assertNull(p.coverImage); assertNull(p.pickImage); assertNull(p.topImage)
        assertNull(p.printWeight); assertNull(p.printLength)
        assertTrue(p.objects.isEmpty()) // Skip Parts must not offer the other print's parts
    }

    @Test fun theJobsOwnFileIsShownWheneverItWasFetched() {
        // A reprint: the integration already holds the file, so its entity did not change when this print began.
        val reprint = printer("TT2_classic_all_plates_yellow", "1307667-TT2_classic_all_plates_yellow_2.gcode.gcode", began - 4 * 3600)
        assertFalse(reprint.jobDataStale)
        assertNotNull(reprint.coverImage); assertEquals(42.66, reprint.printWeight); assertEquals(14.9, reprint.printLength)
        assertEquals(mapOf(12 to "lid"), reprint.objects)
        assertFalse(printer("Lid v2.gcode.3mf", "88-lid_v2.gcode", began - 9000).jobDataStale) // names compare without endings, case or _
    }

    @Test fun aNameInsideAnotherWordIsNotTheSameFile() {
        assertTrue(printer("lid", "4411-solid_bracket.gcode.3mf", began - 9000).jobDataStale)
        assertTrue(printer("box", "boxing_v2.gcode", began - 9000).jobDataStale)
        assertFalse(printer("box", "4411-box.gcode.gcode", began - 9000).jobDataStale)
        assertFalse(printer("box", "big-box_3.3mf", began - 9000).jobDataStale) // whole words of a longer name
        assertTrue(namesJobFile("3DBenchy", "731803-3DBenchy.gcode.gcode")); assertFalse(namesJobFile("", "a.3mf"))
        assertTrue(namesJobFile("a+b (1)", "9-a+b_(1).3mf")) // a name is text, not a pattern
    }

    @Test fun aFileFetchedForThisPrintIsShownWhateverItIsCalled() {
        assertFalse(printer("Benchy", "cloud-download-4411.3mf", began + 20).jobDataStale)
        assertFalse(printer("Benchy", "cloud-download-4411.3mf", began - 30).jobDataStale) // the two clocks need not agree to the second
    }

    @Test fun withoutTheFactsNothingIsHidden() {
        assertFalse(printer("tolerance_pei", null, null).jobDataStale) // an integration without the entity, or direct mode
        assertFalse(printer("tolerance_pei", "other.3mf", null).jobDataStale) // no time of change
        assertFalse(printer("tolerance_pei", "other.3mf", began - 9000, start = "unknown").jobDataStale)
        assertFalse(printer("tolerance_pei", "unavailable", began - 9000).jobDataStale)
        assertFalse(printer("", "other.3mf", began - 9000).jobDataStale) // no job name to compare
    }

    @Test fun aPlateFileNameIsNoJobNameAndAmountsFallBackInOrder() {
        // "plate_1.gcode" names every print: only the task counts, and without one nothing is compared.
        val p = printer("", "other.3mf", began - 9000, gcode = "Metadata/plate_1.gcode")
        assertFalse(p.jobDataStale)
        assertTrue(printer("tolerance_pei", "other.3mf", began - 9000, gcode = "Metadata/plate_1.gcode").jobDataStale)
        assertFalse(printer("lid", "other.3mf", began - 9000, gcode = "cache/other.gcode.3mf").jobDataStale) // the file's own name counts too
        assertFalse(printer("tolerance_pei", "other.3mf", began - 9000, start = "soon").jobDataStale) // a start that is no time
        assertNull(printer("Benchy", "9-benchy.3mf", began + 5, top = "unavailable").topImage)
        assertNull(printer("Benchy", "9-benchy.3mf", began + 5, top = " ").topImage)
        assertNotNull(printer("Benchy", "9-benchy.3mf", began + 5).topImage)
        assertFalse(namesJobFile("lid", "9-.3mf")); assertTrue(namesJobFile("lid", "lid"))
        assertEquals(17.9, io.github.gccammelli.pandy.ui.firstPositive(null, 0.0, 17.9)); assertEquals(3.0, io.github.gccammelli.pandy.ui.firstPositive(3.0, 17.9))
        assertNull(io.github.gccammelli.pandy.ui.firstPositive(null, 0.0)); assertNull(io.github.gccammelli.pandy.ui.firstPositive())
    }

    @Test fun entityEventsCarryWhenTheStateChanged() {
        val states = mutableMapOf<String, Entity>()
        fun ev(s: String) = applyEntityEvent(states, Json.parseToJsonElement(s).jsonObject)
        ev("""{"a":{"sensor.a":{"s":"one","a":{},"lc":100.5,"lu":180.0},"sensor.b":{"s":"x","a":{},"lu":50.0}}}""")
        assertEquals(100.5, states["sensor.a"]!!.changed); assertEquals(50.0, states["sensor.b"]!!.changed)
        ev("""{"c":{"sensor.a":{"+":{"a":{"k":"v"},"lu":200.0}}}}""") // attributes only: the state is as old as it was
        assertEquals(100.5, states["sensor.a"]!!.changed)
        ev("""{"c":{"sensor.a":{"+":{"s":"two","lc":300.0}}}}""")
        assertEquals(300.0, states["sensor.a"]!!.changed); assertEquals("two", states["sensor.a"]!!.state)
        ev("""{"c":{"sensor.a":{"+":{"s":"three","lu":400.0}}}}""") // changed and updated at the same moment: only "lu" is sent
        assertEquals(400.0, states["sensor.a"]!!.changed)
        ev("""{"c":{"sensor.a":{"-":{"a":["k"]}}}}""") // an attribute removed, nothing added
        assertEquals(400.0, states["sensor.a"]!!.changed); assertTrue(states["sensor.a"]!!.attrs.isEmpty())
        ev("""{"c":{"sensor.new":{"+":{"s":"x"}}}}""") // a change for an entity never seen, with no time at all
        assertNull(states["sensor.new"]!!.changed)
    }
}

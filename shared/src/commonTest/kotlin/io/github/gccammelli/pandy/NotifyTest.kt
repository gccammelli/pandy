package io.github.gccammelli.pandy

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlinx.serialization.decodeFromString
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.JsonObject

class NotifyTest {
    private val ids = mapOf("sensor.print_status" to "s", "sensor.subtask_name" to "t", "binary_sensor.hms_errors" to "h", "binary_sensor.print_error" to "e")
    private fun printer(status: String, hms: Int = 0, error: Boolean = false, code: (Int) -> String = { "C$it" }, job: String? = "Benchy"): Printer {
        val attrs = if (hms == 0) JsonObject(emptyMap()) else json.parseToJsonElement(
            """{"Count":"$hms",""" + (1..hms).joinToString(",") { """"$it-Code":"${code(it)}","$it-Error":"Problem $it"""" } + "}").let { it as JsonObject }
        val states = mapOf(
            "s" to Entity("s", status, JsonObject(emptyMap())), "t" to Entity("t", job ?: "unknown", JsonObject(emptyMap())),
            "h" to Entity("h", if (hms == 0) "off" else "on", attrs),
            "e" to Entity("e", if (error) "on" else "off", json.parseToJsonElement("""{"error":"Filament ran out"}""") as JsonObject))
        return Printer(PrinterInfo("p", "SN", "X1C", "X1C", null, ids, emptyList(), emptyList()), states)
    }

    @Test
    fun theWatchingNotificationSaysHowLongIsLeftAndWhenItEnds() {
        val keys = mapOf("sensor.print_status" to "s", "sensor.print_progress" to "p", "sensor.remaining_time" to "r", "binary_sensor.online" to "o", "sensor.printer_name" to "n")
        fun p(status: String?, progress: String = "65", left: String? = "46", unit: String = "min", online: Boolean = true): Printer {
            val states = buildMap {
                if (status != null) put("s", Entity("s", status, JsonObject(emptyMap())))
                put("p", Entity("p", progress, JsonObject(emptyMap())))
                if (left != null) put("r", Entity("r", left, json.parseToJsonElement("""{"unit_of_measurement":"$unit"}""") as JsonObject))
                put("o", Entity("o", if (online) "on" else "off", JsonObject(emptyMap())))
                put("n", Entity("n", "Workshop X1C", JsonObject(emptyMap())))
            }
            return Printer(PrinterInfo("p", "SN", "X1C", "X1C", null, keys, emptyList(), emptyList()), states)
        }
        val asked = mutableListOf<Double?>()
        val clock = { left: Double? -> asked += left; left?.let { "21:20" } }
        assertEquals("Workshop X1C: running 65% · 46min left · ends 21:20", watchText(p("running"), clock))
        assertEquals("Workshop X1C: running 5% · 2h 5min left · ends 21:20", watchText(p("running", progress = "5", left = "125"), clock))
        assertEquals("Workshop X1C: running 5% · 2h 6min left · ends 21:20", watchText(p("running", progress = "5", left = "2.1", unit = "h"), clock)) // Home Assistant set to hours
        // Nothing to say about the end: not known yet, already there, or paused.
        assertEquals("Workshop X1C: prepare 0%", watchText(p("prepare", progress = "0", left = null), clock))
        assertEquals("Workshop X1C: running 100%", watchText(p("running", progress = "100", left = "0"), clock))
        assertEquals("Workshop X1C: running 99%", watchText(p("running", progress = "99", left = "0.4"), clock)) // under a minute
        assertEquals("Workshop X1C: pause 65%", watchText(p("pause"), clock))
        assertEquals("Workshop X1C: idle", watchText(p("idle"), clock)); assertEquals("Workshop X1C: idle", watchText(p("finish"), clock))
        assertEquals("Workshop X1C: offline", watchText(p(null, online = false), clock))
        assertEquals("Connecting…", watchText(null, clock))
        // The end is worked out from the minutes left, and not asked for when there are none.
        assertEquals(listOf(46.0, 125.0, 126.0), asked.filterNotNull().map { kotlin.math.round(it) }); assertTrue(asked.count { it == null } >= 4)
        // On the phone's own clock the end is a time of day.
        assertTrue(Regex("""Workshop X1C: running 65% · 46min left · ends \d\d:\d\d""").matches(watchText(p("running"))))
    }

    @Test
    fun finishAfterPrinting() {
        val e = printEvent(printer("running"), printer("finish"))!!
        assertEquals("Print finished", e.title)
        assertEquals("Benchy is done on X1C", e.text)
    }

    @Test
    fun failureCarriesTheReason() {
        val e = printEvent(printer("running"), printer("failed", error = true))!!
        assertEquals("Print failed", e.title)
        assertEquals("Filament ran out (X1C)", e.text)
    }

    @Test
    fun newHmsErrorOnlyOnce() {
        val e = printEvent(printer("running"), printer("pause", hms = 1))!!
        assertEquals("Problem 1", e.text)
        assertNull(printEvent(printer("pause", hms = 1), printer("pause", hms = 1)))
    }

    @Test
    fun routineNoticesOnlyWhenThePrintStops() {
        val notice: (Int) -> String = { "HMS_0C00_0300_0003_000B" } // "Inspecting the first layer: please wait a moment."
        assertNull(printEvent(printer("running"), printer("running", hms = 1, code = notice)))
        assertEquals("Problem 1", printEvent(printer("running"), printer("pause", hms = 1, code = notice))!!.text)
        assertEquals("Problem 1", printEvent(printer("running"), printer("running", hms = 1, code = { "HMS_0300_0100_0002_0007" }))!!.text)
    }

    @Test
    fun quietOtherwise() {
        assertNull(printEvent(null, printer("finish")))       // first reading after opening the app
        assertNull(printEvent(printer("idle"), printer("finish"))) // finished long ago
        assertNull(printEvent(printer("running"), printer("pause")))
        assertNull(printEvent(printer("running"), printer("running")))
    }

    @Test fun missingJobNamesUseTheLastKnownJobOrAnExplicitGenericLabel() {
        assertEquals("Benchy is done on X1C",printEvent(printer("running"),printer("finish",job=null))!!.text)
        assertEquals("The print is done on X1C",printEvent(printer("running",job=null),printer("finish",job=null))!!.text)
        assertEquals("The print (X1C)",printEvent(printer("running",job=null),printer("failed",job=null))!!.text)
    }

    @Test fun hmsSeverityAndMalformedCodesNeverHideAnActionableNewError() {
        for(code in listOf("HMS_0C00_0300_0001_000B","HMS_0C00_0300_0002_000B","HMS_0C00_0300_invalid_000B","unrecognized")) {
            assertEquals("Problem 1",printEvent(printer("running"),printer("running",hms=1,code={code}))!!.text)
        }
        for(code in listOf("HMS_0C00_0300_0003_000B","HMS_0C00_0300_0004_000B")) {
            assertNull(printEvent(printer("running"),printer("running",hms=1,code={code})))
            assertEquals("Problem 1",printEvent(printer("running"),printer("pause",hms=1,code={code}))!!.text)
        }
    }

    @Test
    fun eventTypesAndActionButtonsAreProvidedForPrintStates() {
        val finish = printEvent(printer("running"), printer("finish"))!!
        assertEquals(PrintEventType.FINISH, finish.type)
        assertEquals(listOf(PrintAction.SHARE), finish.actions)
        assertEquals("SN", finish.serial)

        val failed = printEvent(printer("running"), printer("failed", error = true))!!
        assertEquals(PrintEventType.FAILED, failed.type)
        assertEquals(emptyList(), failed.actions)
        assertEquals("SN", failed.serial)

        val pausedAttention = printEvent(printer("running"), printer("pause", hms = 1))!!
        assertEquals(PrintEventType.ATTENTION, pausedAttention.type)
        assertEquals(listOf(PrintAction.RESUME, PrintAction.STOP), pausedAttention.actions)
        assertEquals("SN", pausedAttention.serial)

        val runningAttention = printEvent(printer("running"), printer("running", hms = 1, code = { "HMS_0300_0100_0002_0007" }))!!
        assertEquals(PrintEventType.ATTENTION, runningAttention.type)
        assertEquals(listOf(PrintAction.PAUSE, PrintAction.STOP), runningAttention.actions)
        assertEquals("SN", runningAttention.serial)

        val dispatched = mutableListOf<Triple<String, String, String>>()
        val notifier = object : Notifier {
            override fun show(key: String, title: String, text: String) {
                dispatched += Triple(key, title, text)
            }
        }
        notifier.showEvent(pausedAttention)
        assertEquals(listOf(Triple("SN", "X1C needs attention", "Problem 1")), dispatched)

        val eventWithoutSerial = PrintEvent(title = "General", text = "Alert", serial = null)
        notifier.showEvent(eventWithoutSerial)
        assertEquals(listOf(Triple("SN", "X1C needs attention", "Problem 1"), Triple("pandy", "General", "Alert")), dispatched)

        PrintAction.values().forEach {
            kotlin.test.assertTrue(it.id.isNotBlank())
            kotlin.test.assertTrue(it.label.isNotBlank())
            assertEquals(it, PrintAction.valueOf(it.name))
        }
        PrintEventType.values().forEach {
            assertEquals(it, PrintEventType.valueOf(it.name))
        }
    }

    @Test
    fun notificationsUseTheCoverNeverALiveCameraFrame() {
        val withCamIds = ids + ("camera.camera" to "cam") + ("image.cover_image" to "cov")
        val states = mapOf(
            "s" to Entity("s", "finish", JsonObject(emptyMap())),
            "t" to Entity("t", "Benchy", JsonObject(emptyMap())),
            "cam" to Entity("cam", "streaming", JsonObject(emptyMap())),
            "cov" to Entity("cov", "v1", JsonObject(emptyMap()))
        )
        fun p(status: String) = Printer(PrinterInfo("p", "SN", "X1C", "X1C", null, withCamIds, emptyList(), emptyList()), states + ("s" to Entity("s", status, JsonObject(emptyMap()))))
        for (end in listOf("finish", "failed")) {
            val ev = printEvent(p("running"), p(end))!!
            assertEquals("/api/image_proxy/cov?v=v1", ev.imagePath)
        }
        val hmsAttrs = json.parseToJsonElement("""{"Count":"1","1-Code":"HMS_0300_0100_0002_0007","1-Error":"Problem 1"}""") as JsonObject
        val att = Printer(PrinterInfo("p", "SN", "X1C", "X1C", null, withCamIds, emptyList(), emptyList()),
            states + ("s" to Entity("s", "pause", JsonObject(emptyMap()))) + ("h" to Entity("h", "on", hmsAttrs)))
        assertEquals("/api/image_proxy/cov?v=v1", printEvent(p("running"), att)!!.imagePath)
    }

    // ---------- What has been told is not told again ----------

    private val exposure: (Int) -> String = { "HMS_0C00_0200_0002_000$it" }

    /** Feeds readings to one [PrintAlerts] as the live stream does; returns the printer messages it announced. */
    private fun told(vararg readings: Printer): List<String> {
        val alerts = PrintAlerts()
        var before: Printer? = null
        return readings.mapNotNull { now -> alerts.next(before, now).also { before = now } }.filter { it.type == PrintEventType.ATTENTION }.map { it.text }
    }

    private fun running(hms: Int = 0, job: String? = "Benchy") = printer("running", hms, code = exposure, job = job)
    private fun paused(hms: Int = 0) = printer("pause", hms, code = exposure)

    @Test fun aMessageThatGoesAndComesBackIsToldOnce() {
        assertEquals(listOf("Problem 1"), told(running(), running(1), running(), running(1), running(), running(1)))
        // The connection dropped, or Home Assistant restarted: nothing is known for a while, then the same again.
        for (gap in listOf("unavailable", "unknown", "offline")) {
            assertEquals(listOf("Problem 1"), told(running(), running(1), printer(gap), running(1), printer(gap), running(), running(1)), gap)
        }
        assertEquals(listOf("Problem 1"), told(paused(), paused(1), paused(), paused(1), printer("unavailable"), paused(1)))
    }

    @Test fun theSameCodeWithOtherWordsIsTheSameMessage() {
        val alerts = PrintAlerts()
        fun p(text: String) = Printer(PrinterInfo("p", "SN", "X1C", "X1C", null, ids, emptyList(), emptyList()), mapOf(
            "s" to Entity("s", "running", JsonObject(emptyMap())),
            "h" to Entity("h", "on", json.parseToJsonElement("""{"Count":"1","1-Code":"HMS_0C00_0200_0002_0001","1-Error":"$text"}""") as JsonObject)))
        assertEquals("From Home Assistant", alerts.next(running(), p("From Home Assistant"))!!.text)
        assertNull(alerts.next(p("From Home Assistant"), p("Printer message 0C00-0200-0002-0001"))) // over to the direct connection
        assertNull(alerts.next(p("Printer message 0C00-0200-0002-0001"), p("From Home Assistant")))
    }

    @Test fun aNewMessageIsStillTold() {
        assertEquals(listOf("Problem 1", "Problem 2"), told(running(), running(1), running(), running(2)))
    }

    @Test fun whatIsThereAtTheFirstReadingIsNotAnnouncedLaterEither() {
        assertEquals(emptyList(), told(running(1), running(), running(1)))
    }

    @Test fun aMessageThatPausesThePrintIsToldEvenIfSeenWhilePrinting() {
        assertEquals(listOf("Problem 1", "Problem 1"), told(running(), running(1), running(), paused(1), paused(), paused(1)))
    }

    @Test fun afterTheUserResumesTheSameFaultIsNewsAgain() {
        // A filament that runs out twice in one print.
        assertEquals(listOf("Problem 1", "Problem 1"), told(running(), paused(1), running(), paused(1)))
        // Still on the printer after resuming: quiet until it has gone.
        assertEquals(listOf("Problem 1"), told(running(), paused(1), running(1), running(1)))
        assertEquals(listOf("Problem 1", "Problem 1"), told(running(), paused(1), running(1), running(), running(1)))
    }

    @Test fun theSameMessageInALaterPrintIsTold() {
        val twice = listOf("Problem 1", "Problem 1")
        for (end in listOf("finish", "failed", "idle")) {
            assertEquals(twice, told(running(), running(1), printer(end), running(), running(1)), end)
            // The message stayed on the screen between the prints.
            assertEquals(twice, told(running(), running(1), printer(end, 1, code = exposure), running(1), running(), running(1)), end)
        }
        // The end was missed: another job, or the same one started again.
        assertEquals(twice, told(running(), running(1), running(job = "Lid"), running(1, job = "Lid")))
        fun at(percent: Int, hms: Int = 0) = Printer(PrinterInfo("p", "SN", "X1C", "X1C", null, ids + ("sensor.print_progress" to "p"), emptyList(), emptyList()), mapOf(
            "s" to Entity("s", "running", JsonObject(emptyMap())), "p" to Entity("p", "$percent", JsonObject(emptyMap())),
            "h" to Entity("h", if (hms == 0) "off" else "on", if (hms == 0) JsonObject(emptyMap()) else json.parseToJsonElement("""{"Count":"1","1-Code":"${exposure(1)}","1-Error":"Problem 1"}""") as JsonObject)))
        assertEquals(twice, told(at(2), at(3, 1), at(80), at(1), at(2, 1)))
        assertEquals(listOf("Problem 1"), told(at(2), at(50, 1), at(49), at(50, 1))) // two sources can differ a little
        assertEquals(listOf("Problem 1"), told(at(2), at(50, 1), at(0), at(50, 1))) // a zero is a reading that is missing
    }

    @Test fun aMessageWithoutACodeIsKnownByItsWords() {
        fun without(hms: Int) = printer("running", hms, code = { "" })
        assertEquals(listOf("Problem 1"), told(running(), without(1), running(), without(1)))
    }

    @Test fun aFaultThatHadGoneIsToldAgainFromTheFirstReadingOfWhatFollows() {
        val twice = listOf("Problem 1", "Problem 1")
        // A new print that shows it at once.
        assertEquals(twice, told(running(), running(1), running(), printer("finish"), running(1)))
        // On the reading where the print resumes, or after it had cleared during the pause.
        assertEquals(twice, told(running(), running(1), running(), paused(), running(1)))
        assertEquals(twice, told(running(), paused(1), paused(), running(1)))
    }

    @Test fun aPauseFurtherOnAfterALostConnectionIsToldAgain() {
        fun at(percent: Int, status: String = "pause", hms: Boolean = true) = Printer(PrinterInfo("p", "SN", "X1C", "X1C", null, ids + ("sensor.print_progress" to "p"), emptyList(), emptyList()), mapOf(
            "s" to Entity("s", status, JsonObject(emptyMap())), "p" to Entity("p", "$percent", JsonObject(emptyMap())),
            "h" to Entity("h", if (hms) "on" else "off", if (!hms) JsonObject(emptyMap()) else json.parseToJsonElement("""{"Count":"1","1-Code":"${exposure(1)}","1-Error":"Problem 1"}""") as JsonObject)))
        val twice = listOf("Problem 1", "Problem 1")
        assertEquals(twice, told(at(29, "running", hms = false), at(30), printer("unavailable"), at(70)))
        assertEquals(twice, told(at(29, "running", hms = false), at(30), at(70))) // the stream restarted without a reading in between
        assertEquals(listOf("Problem 1"), told(at(29, "running", hms = false), at(30), printer("unavailable"), at(31))) // two sources can differ a little
    }

    @Test fun withNothingPrintingAFaultIsToldAgainAfterAWhile() {
        var time = 0L
        val alerts = PrintAlerts { time }
        var before: Printer? = null
        fun read(minute: Int, hms: Int): PrintEvent? {
            time = minute * 60_000L
            val now = printer("idle", hms, code = exposure)
            return alerts.next(before, now).also { before = now }
        }
        read(0, 0)
        assertEquals("Problem 1", read(1, 1)!!.text)
        read(2, 0)
        assertNull(read(3, 1)) // blinked
        assertNull(read(60, 1)) // it has been there all along
        read(61, 0)
        assertEquals("Problem 1", read(72, 1)!!.text)
    }

    @Test fun aPastTimeIsShownAsDayAndClock() {
        assertTrue(Regex("""\d{1,2} Dec \d\d:\d\d""").matches(io.github.gccammelli.pandy.ui.formatPastTime(1_797_854_400_000)))
    }

    @Test fun oldNotificationsSurviveSaving() {
        val alert = PastAlert(1L, "SN", "X1C needs attention", "Problem 1")
        assertEquals(listOf(alert), json.decodeFromString<List<PastAlert>>(json.encodeToString(listOf(alert))))
    }
}

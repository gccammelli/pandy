package io.github.gccammelli.pandy

import kotlinx.coroutines.*
import kotlinx.coroutines.flow.update
import kotlinx.serialization.json.*
import kotlin.test.*

class DirectPrinterTest {
    private val config = LanConfig("192.0.2.1", "TEST123", "test-code", "X1C")
    private class Link(val report: String, val failure: String? = null) : LanLink {
        val sent = mutableListOf<JsonObject>()
        var closed = false
        override suspend fun run(onConnected: () -> Unit, onMessage: (String) -> Unit) {
            failure?.let { throw ApiException(it) }
            onConnected(); onMessage("not json"); onMessage("{}"); onMessage(report)
            awaitCancellation()
        }
        override fun publish(payload: String) { sent += json.parseToJsonElement(payload).jsonObject }
        override fun close() { closed = true }
    }
    private class Storage : PrinterStorage {
        val files = mutableMapOf("/cache/test.3mf" to byteArrayOf(1,2,3), "/timelapse/clip.mp4" to byteArrayOf(4,5))
        override suspend fun list(dir: String) = files.filterKeys { it.substringBeforeLast('/').ifEmpty { "/" } == dir }.map { (p,b) -> FileEntry(p.substringAfterLast('/'), b.size.toLong(), "2026-10-01T08:00", false) }
        override suspend fun read(path: String, offset: Long, length: Int): ByteArray = files.getValue(path).let { it.copyOfRange(offset.toInt(), if(length < 0) it.size else (offset+length).toInt().coerceAtMost(it.size)) }
        override suspend fun write(path: String, data: ByteArray, progress: (Float) -> Unit) { files[path] = data; progress(1f) }
        override suspend fun delete(path: String) { files.remove(path) ?: throw PrinterStorageException(550, "No such file") }
    }
    private suspend fun registry(printer: DirectPrinter) = printer.ws(listOf(buildJsonObject { put("type", "config/entity_registry/list") })).single()!!.jsonArray
    private fun report(extra: String = "") = """{"print":{"command":"push_status","gcode_state":"RUNNING","mc_percent":12${extra}},"info":{"module":[{"name":"ota","sw_ver":"1.2.3"}]}}"""
    private suspend fun DirectPrinter.command(service: String, vararg fields: Pair<String, String>) = post("/api/services/$service", buildJsonObject { fields.forEach { (k,v) -> put(k,v) } }.toString())

    @Test fun directPrinterDispatchesDoorStatCommand() = kotlinx.coroutines.runBlocking<Unit> {
        val link = Link(report())
        val direct = DirectPrinter(config, true, { link })
        try {
            registry(direct)
            direct.command("bambu_lab/set_door_stat", "config" to "1")
            val sent1 = link.sent.last().o("system")!!
            assertEquals("set_door_stat", sent1.s("command"))
            assertEquals("1", sent1.s("config"))

            direct.command("bambu_lab/set_door_stat", "enable" to "true")
            val sent2 = link.sent.last().o("system")!!
            assertEquals("set_door_stat", sent2.s("command"))
            assertEquals("1", sent2.s("config"))

            direct.command("bambu_lab/set_door_stat", "enable" to "false")
            val sent3 = link.sent.last().o("system")!!
            assertEquals("set_door_stat", sent3.s("command"))
            assertEquals("0", sent3.s("config"))

            val before = link.sent.size
            assertFailsWith<ApiException> { direct.command("bambu_lab/set_door_stat", "config" to "invalid") }
            assertFailsWith<ApiException> { direct.command("bambu_lab/set_door_stat", "config" to "2") }
            assertFailsWith<ApiException> { direct.command("bambu_lab/set_door_stat", "enable" to "maybe") }
            assertFailsWith<ApiException> { direct.command("bambu_lab/set_door_stat") }
            assertEquals(before, link.sent.size)
        } finally {
            direct.stop()
        }
    }

    @Test fun settingAFilamentAddressesTheTrayLikeBambuStudio() = runBlocking<Unit> {
        val ams=""","ams":{"ams":[{"id":"0","tray":[{"id":"1","tray_type":"PLA"}]},{"id":"128","tray":[{"id":"0","tray_type":"PETG"}]}]},"vt_tray":{"tray_type":"PLA"},"chamber_target_temper":35"""
        val link=Link(report(ams));val printer=DirectPrinter(config,true,{link})
        try {
            val trays=registry(printer).map { it.jsonObject }.filter { it.s("translation_key") in listOf("tray","external_spool") }
            val petg=FILAMENT_PRESETS.first { it.id=="GFG99" }
            // (tray row, AMS unit, slot, tray id) as the printer addresses them; the external spool is unit 255, slot 0, tray 254
            for ((suffix,expected) in listOf("AMS_1_tray_2" to Triple(0,1,1),"AMS_2_tray_1" to Triple(128,0,0),"external_spool" to Triple(255,0,254))) {
                val row=trays.first { it.s("unique_id")!!.endsWith(suffix) }
                printer.command("bambu_lab/set_filament","entity_id" to row.s("entity_id")!!,"filament_id" to petg.id,"color" to "#c12e1f")
                val sent=link.sent.last().o("print")!!
                assertEquals("ams_filament_setting",sent.s("command"))
                assertEquals(expected.first.toString(),sent.s("ams_id")); assertEquals(expected.second.toString(),sent.s("slot_id")); assertEquals(expected.third.toString(),sent.s("tray_id"))
                assertEquals("GFG99",sent.s("tray_info_idx")); assertEquals("PETG",sent.s("tray_type")); assertEquals("GFSG99",sent.s("setting_id"))
                assertEquals("C12E1FFF",sent.s("tray_color")); assertEquals("220",sent.s("nozzle_temp_min")); assertEquals("270",sent.s("nozzle_temp_max"))
            }
            val row=trays.first().s("entity_id")!!
            printer.command("bambu_lab/set_filament","entity_id" to row,"filament_id" to petg.id)
            assertEquals("000000FF",link.sent.last().o("print")!!.s("tray_color"))
            assertFailsWith<ApiException> { printer.command("bambu_lab/set_filament","entity_id" to row,"filament_id" to "nope","color" to "FFFFFF") }
            assertFailsWith<ApiException> { printer.command("bambu_lab/set_filament","entity_id" to "missing","filament_id" to petg.id,"color" to "FFFFFF") }
        } finally { printer.stop() }
    }

    @Test fun filamentCommandNormalizesShortAndLongColours() {
        val preset=FILAMENT_PRESETS.first()
        fun color(input: String) = amsFilamentSettingCommand("1",0,0,0,preset,input).o("print")!!.s("tray_color")
        assertEquals("AB0000FF",color("#ab"))
        assertEquals("123456FF",color("123456789"))
        assertEquals("000000FF",color(""))
    }

    @Test fun twoHtUnitsUseTheirDistinctFallbackAddresses() = runBlocking<Unit> {
        val ams=",\"ams\":{\"tray_now\":\"129\",\"ams\":[{\"id\":0,\"model\":\"AMS HT\"},{\"id\":1,\"type\":\"N3S\"}]}"
        val link=Link(report(ams)); val printer=DirectPrinter(config,true,{link})
        try {
            val entities=lanEntities(config,json.parseToJsonElement(report(ams)).jsonObject,true)
            val trays=entities.filter { it.first.key=="tray" }
            assertEquals(listOf("false","true"),trays.map { it.second.attrs.s("active") })
            val rows=registry(printer).map { it.jsonObject }
            for ((index,address) in listOf(1 to 128,2 to 129)) {
                val id=rows.first { it.s("unique_id")!!.endsWith("AMS_${index}_tray_1") }.s("entity_id")!!
                printer.command("bambu_lab/load_filament","entity_id" to id)
                assertEquals(address.toString(),link.sent.last().o("print")!!.s("target"))
                printer.command("bambu_lab/set_filament","entity_id" to id,"filament_id" to FILAMENT_PRESETS.first().id,"color" to "FFFFFF")
                assertEquals(address.toString(),link.sent.last().o("print")!!.s("ams_id"))
            }
        } finally { printer.stop() }
    }

    @Test fun aTaggedSpoolIsMarkedSoItIsNotEdited() {
        val ams=""","ams":{"ams":[{"id":"0","tray":[{"id":"0","tray_type":"PLA","tag_uid":"A1B2C3D4E5F60718"},{"id":"1","tray_type":"PLA","tag_uid":"0000000000000000"},{"id":"2","tray_type":"PLA"}]}]}"""
        val trays=lanEntities(config,json.parseToJsonElement(report(ams)).jsonObject,true).map { it.second }.filter { it.attrs.s("slot")!=null }.sortedBy { it.attrs.s("slot") }
        assertEquals(listOf(true,false,false,false),trays.map { spoolFrom(it,0).rfid })
    }

    @Test fun storageThatCannotDeleteSaysSo() = runBlocking<Unit> {
        val storage=object : PrinterStorage {
            override suspend fun list(dir: String) = emptyList<FileEntry>()
            override suspend fun read(path: String,offset: Long,length: Int) = byteArrayOf()
            override suspend fun write(path: String,data: ByteArray,progress: (Float)->Unit) = Unit
        }
        assertFailsWith<ApiException> { storage.delete("/cache/x.3mf") }
    }

    @Test fun theFileManagerListsAndDeletesOnThePrinter() = runBlocking<Unit> {
        val storage=Storage()
        val printer=DirectPrinter(config,true,{Link(report())},{storage})
        try {
            assertEquals(listOf("test.3mf"),printer.listFiles("/cache").map { it.name })
            assertTrue(printer.get("/api/bambu_lab/print_history").contains("test.3mf"))
            printer.deleteFile("/cache/test.3mf")
            assertEquals(emptyList(),printer.listFiles("/cache"))
            assertFalse(printer.get("/api/bambu_lab/print_history").contains("test.3mf"))
        } finally { printer.stop() }
    }

    @Test fun cameraRequestsShareTheLiveStreamAndStopReleasesIt() = runBlocking<Unit> {
        val starts=kotlinx.coroutines.flow.MutableStateFlow(0)
        val closed=CompletableDeferred<Unit>()
        val frame=byteArrayOf(1,2,3)
        val printer=DirectPrinter(config.copy(model="P1S"),jpegStream={ received,onFrame ->
            assertEquals(config.serial,received.serial)
            starts.value += 1; onFrame(frame)
            try { awaitCancellation() } finally { closed.complete(Unit) }
        })
        try {
            assertContentEquals(frame,withTimeout(3000) { printer.bytes("/api/camera_proxy/live") })
            assertContentEquals(frame,printer.bytes("/api/camera_proxy/live"))
            assertEquals(1,starts.value)
        } finally { printer.stop() }
        withTimeout(3000) { closed.await() }
    }

    @Test fun cameraFailureIsRetriedAndNeverReturnsAnInventedImage() = runBlocking<Unit> {
        val starts=kotlinx.coroutines.flow.MutableStateFlow(0)
        val printer=DirectPrinter(config.copy(model="P1S"),jpegStream={ _,_ ->
            starts.value += 1; throw ApiException("Camera offline")
        })
        try {
            assertEquals("The camera didn't send a picture",withTimeout(15_000) {
                assertFailsWith<ApiException> { printer.bytes("/api/camera_proxy/live") }.message
            })
            assertTrue(starts.value>=2)
        } finally { printer.stop() }
    }

    @Test fun h3cManualAndDiscoveredPrintersUseTheSecureCameraAndChamberSensor() = runBlocking<Unit> {
        val serial = "32XTEST00000000"
        for (id in listOf("N10", "H3C", "Bambu Lab H3C")) assertEquals("H3C", modelName(id))
        for (id in listOf(null, "N10", "unrecognised")) {
            val model = modelName(id, serial)
            assertEquals("H3C", model)
            val h3c = config.copy(serial = serial, model = model)
            val link = Link(report(""","device":{"ctc":{"info":{"temp":33}}}"""))
            val printer = DirectPrinter(h3c, true, { link })
            try {
                assertTrue(registry(printer).any { it.jsonObject.s("translation_key") == "chamber_temp" })
                val camera = printer.ws(listOf(buildJsonObject { put("type", "camera/stream") })).single()!!.jsonObject.s("url")
                assertEquals("rtsps://bblp:test-code@192.0.2.1:322/streaming/live/1#$serial", camera)
            } finally { printer.stop() }
        }
    }

    @Test fun registryStateAndCameraAreConsistent() = runBlocking<Unit> {
        val link = Link(report())
        val printer = DirectPrinter(config, true, { link })
        try {
            val entities = registry(printer)
            assertTrue(entities.any { it.jsonObject.s("translation_key") == "print_status" })
            val devices = printer.ws(listOf(buildJsonObject { put("type", "config/device_registry/list") })).single()!!.jsonArray
            assertEquals("1.2.3", devices.first().jsonObject.s("sw_version"))
            val camera = printer.ws(listOf(buildJsonObject { put("type", "camera/stream") })).single()!!.jsonObject.s("url")
            assertEquals("rtsps://bblp:test-code@192.0.2.1:322/streaming/live/1#TEST123", camera)
            assertEquals("pushall", link.sent.first().o("pushing")?.s("command"))
            var event: JsonObject? = null
            val stream = launch { printer.stream(buildJsonObject {}) { event = it; cancel() } }
            withTimeout(3000) { stream.join() }
            assertTrue(event!!.o("a")!!.isNotEmpty())
        } finally { printer.stop() }
    }

    @Test fun aStreamThatEndsLateDoesNotSilenceTheOneThatReplacedIt() = runBlocking<Unit> {
        var message: (String) -> Unit = {}
        val printer = DirectPrinter(config, true, { object : LanLink {
            override suspend fun run(onConnected: () -> Unit, onMessage: (String) -> Unit) { message = onMessage; onConnected(); onMessage("""{"print":{"command":"push_status","gcode_state":"IDLE"}}"""); awaitCancellation() }
            override fun publish(payload: String) = Unit
            override fun close() = Unit
        } })
        fun status(event: JsonObject) = event.o("a")!!.entries.first { it.key.endsWith("print_status") }.value.jsonObject.s("s")
        try {
            registry(printer)
            val oldStarted = CompletableDeferred<Unit>(); val newStarted = CompletableDeferred<Unit>(); val running = CompletableDeferred<Unit>()
            val old = launch { printer.stream(buildJsonObject {}) { oldStarted.complete(Unit) } }
            withTimeout(3000) { oldStarted.await() }
            val new = launch { printer.stream(buildJsonObject {}) { newStarted.complete(Unit); if (status(it) == "running") running.complete(Unit) } }
            withTimeout(3000) { newStarted.await() }
            old.cancelAndJoin()
            message("""{"print":{"command":"push_status","gcode_state":"RUNNING"}}""")
            withTimeout(3000) { running.await() }
            new.cancel()
        } finally { printer.stop() }
    }

    /** A printer that answers each question for its status with the next of [answers], and then stays silent. */
    private class Answering(vararg answers: String, val connectMs: Long = 0) : LanLink {
        val left = ArrayDeque(answers.toList()); var asked = 0
        private var message: (String) -> Unit = {}
        override suspend fun run(onConnected: () -> Unit, onMessage: (String) -> Unit) { delay(connectMs); message = onMessage; onConnected(); awaitCancellation() }
        override fun publish(payload: String) { if ("pushall" in payload) { asked++; left.removeFirstOrNull()?.let(message) } }
        override fun close() = Unit
    }

    @Test fun aFreshStatusIsAskedFromThePrinterAndNotTakenFromTheLastReport() = runBlocking<Unit> {
        val link = Answering("""{"print":{"command":"push_status","gcode_state":"IDLE"}}""", """{"print":{"command":"push_status","gcode_state":"RUNNING"}}""")
        val printer = DirectPrinter(config, true, { link })
        try {
            registry(printer)
            printer.freshStatus()
            assertEquals(2, link.asked)
            val status = CompletableDeferred<String?>()
            val stream = launch { printer.stream(buildJsonObject {}) { event -> status.complete(event.o("a")!!.entries.first { it.key.endsWith("print_status") }.value.jsonObject.s("s")) } }
            assertEquals("running", withTimeout(3000) { status.await() })
            stream.cancelAndJoin()
        } finally { printer.stop() }
    }

    @Test fun aFreshStatusWaitsForAConnectionThatIsStillBeingMade() = runBlocking<Unit> {
        val idle = """{"print":{"command":"push_status","gcode_state":"IDLE"}}"""
        val link = Answering(idle, connectMs = 200)
        val printer = DirectPrinter(config, true, { link })
        try { printer.freshStatus(); assertEquals(1, link.asked) } finally { printer.stop() }
    }

    @Test fun aFreshStatusWaitsForTheNextConnectionWhenTheLastOneFailed() = runBlocking<Unit> {
        val idle = """{"print":{"command":"push_status","gcode_state":"IDLE"}}"""
        val link = Answering(idle); val failed = CompletableDeferred<Unit>(); var links = 0
        val printer = DirectPrinter(config, true, { if (links++ > 0) link else object : LanLink {
            override suspend fun run(onConnected: () -> Unit, onMessage: (String) -> Unit) = throw ApiException("no route")
            override fun publish(payload: String) = Unit
            override fun close() { failed.complete(Unit) }
        } })
        try {
            printer.ws(listOf(buildJsonObject { put("type", "other") })) // connects without waiting for it
            failed.await()
            printer.freshStatus() // asked before the next one is made
            assertEquals(1, link.asked)
        } finally { printer.stop() }
    }

    /** A failed connection says so just before it stops being the current one: many tries, as that moment is short. */
    @Test fun anOldFailureIsNotReportedAgain() = runBlocking<Unit> {
        val idle = """{"print":{"command":"push_status","gcode_state":"IDLE"}}"""
        List(200) {
            var links = 0
            DirectPrinter(config, true, { if (links++ > 0) Answering(idle) else Link(idle, "no route") })
        }.map { printer ->
            async(Dispatchers.Default) {
                try { if (runCatching { printer.freshStatus() }.isFailure) printer.freshStatus() } finally { printer.stop() }
            }
        }.awaitAll()
    }

    @Test fun aFreshStatusWaitsForTheNextConnectionWhenTheLastOneDropped() = runBlocking<Unit> {
        val idle = """{"print":{"command":"push_status","gcode_state":"IDLE"}}"""
        val link = Answering(idle); val drop = CompletableDeferred<Unit>(); val dropped = CompletableDeferred<Unit>(); var links = 0
        val printer = DirectPrinter(config, true, { if (links++ > 0) link else object : LanLink {
            override suspend fun run(onConnected: () -> Unit, onMessage: (String) -> Unit) { onConnected(); onMessage(idle); drop.await() }
            override fun publish(payload: String) = Unit
            override fun close() { dropped.complete(Unit) }
        } })
        try {
            registry(printer)
            drop.complete(Unit); dropped.await()
            printer.freshStatus() // asked before the next connection is made
            assertEquals(1, link.asked)
        } finally { printer.stop() }
    }

    @Test fun aPrinterThatFailedIsUsedAgainOnlyOnceItSaysWhatItIsDoing() = runBlocking<Unit> {
        val warm = """{"print":{"command":"push_status","bed_temper":60}}"""; val running = """{"print":{"command":"push_status","gcode_state":"RUNNING"}}"""
        var answers = arrayOf(warm); var now = 0L
        val printer = DirectPrinter(config, true, { Answering(*answers) }, statusMs = 200)
        val ha = object : HaBackend {
            override val base = "https://ha.example"
            override suspend fun get(path: String) = ""
            override suspend fun post(path: String, body: String) = ""
            override suspend fun bytes(path: String) = ByteArray(0)
            override suspend fun ws(commands: List<JsonObject>) = commands.map { JsonNull }
            override suspend fun stream(subscribe: JsonObject, onEvent: (JsonObject) -> Unit) = Unit
        }
        val backend = PreferPrimaryBackend(printer, ha, clock = { now })
        val registry = listOf(buildJsonObject { put("type", "config/entity_registry/list") })
        try {
            backend.freshStatus() // the printer only says how warm it is
            assertEquals(ha.base, backend.base)
            now += 61_000; backend.ws(registry)
            assertEquals(ha.base, backend.base)
            answers = arrayOf(running); now += 61_000; backend.ws(registry)
            assertEquals(printer.base, backend.base)
        } finally { printer.stop() }
    }

    @Test fun aStalledConnectionDoesNotHoldUpTheRefusal() = runBlocking<Unit> {
        val release = CompletableDeferred<Unit>(); var asked = 0
        val printer = DirectPrinter(config, true, { object : LanLink {
            override suspend fun run(onConnected: () -> Unit, onMessage: (String) -> Unit) { onConnected(); onMessage(report()); awaitCancellation() }
            override fun publish(payload: String) { if ("pushall" in payload && asked++ > 0) runBlocking { release.await() } } // blocks its thread, as iOS does
            override fun close() = Unit
        } }, statusMs = 200)
        try {
            registry(printer)
            val refusal = async(Dispatchers.Default) { runCatching { printer.freshStatus() } }
            assertContains(withTimeout(3000) { refusal.await() }.exceptionOrNull()?.message.orEmpty(), "didn't say what it is doing")
        } finally { release.complete(Unit); printer.stop() }
    }

    @Test fun aReportFromBeforeTheQuestionDoesNotAnswerItWhenTheConnectionIsStillBeingSetUp() = runBlocking<Unit> {
        for (answers in listOf(true, false)) {
            val early = CompletableDeferred<Unit>(); val setUp = CompletableDeferred<Unit>(); var asked = 0
            val printer = DirectPrinter(config, true, { object : LanLink {
                private var message: (String) -> Unit = {}
                override suspend fun run(onConnected: () -> Unit, onMessage: (String) -> Unit) {
                    message = onMessage; onMessage(report()); early.complete(Unit)
                    setUp.await(); onConnected(); awaitCancellation()
                }
                override fun publish(payload: String) { if ("pushall" in payload) { asked++; if (answers) message(report()) } }
                override fun close() = Unit
            } }, statusMs = if (answers) 3000 else 300)
            try {
                printer.ws(listOf(buildJsonObject { put("type", "other") })) // connects without waiting for it
                early.await()
                val status = async(start = CoroutineStart.UNDISPATCHED) { runCatching { printer.freshStatus() } }
                setUp.complete(Unit)
                assertEquals(answers, status.await().isSuccess)
                assertEquals(1, asked) // the connection asks by itself
            } finally { printer.stop() }
        }
    }

    @Test fun anEmptyStateDoesNotReplaceTheLastOne() {
        val running = json.parseToJsonElement("""{"print":{"command":"push_status","gcode_state":"RUNNING"}}""").jsonObject
        for (msg in listOf(0, 1)) for (state in listOf("\"\"", "null", "0", "{}")) {
            val merged = mergeReport(running, json.parseToJsonElement("""{"print":{"command":"push_status","msg":$msg,"gcode_state":$state,"bed_temper":60}}""").jsonObject)
            assertEquals("RUNNING", merged.o("print")!!.s("gcode_state")); assertEquals("60", merged.o("print")!!.s("bed_temper"))
        }
    }

    @Test fun aConnectionThatDropsWithoutSayingWhatThePrinterIsDoingLeavesItToTheNextOne() = runBlocking<Unit> {
        val next = Answering("""{"print":{"command":"push_status","gcode_state":"IDLE"}}"""); val dropped = CompletableDeferred<Unit>()
        var asked = 0; var links = 0
        val printer = DirectPrinter(config, true, { if (links++ > 0) next else object : LanLink {
            private var message: (String) -> Unit = {}
            override suspend fun run(onConnected: () -> Unit, onMessage: (String) -> Unit) { message = onMessage; onConnected(); dropped.await() }
            // Ready with its temperature only; asked again, it drops.
            override fun publish(payload: String) { if ("pushall" in payload) { if (asked++ == 0) message("""{"print":{"command":"push_status","bed_temper":60}}""") else dropped.complete(Unit) } }
            override fun close() = Unit
        } })
        try {
            registry(printer)
            printer.freshStatus()
            assertEquals(2, asked); assertTrue(dropped.isCompleted)
            assertEquals(1, next.asked); assertTrue(next.left.isEmpty()) // it took the next one's answer
        } finally { printer.stop() }
    }

    @Test fun theWordOfAConnectionThatDroppedDoesNotCountForTheNextOne() = runBlocking<Unit> {
        var links = 0
        val printer = DirectPrinter(config, true, { if (links++ > 0) Answering("""{"print":{"command":"push_status","bed_temper":60}}""") else object : LanLink {
            override suspend fun run(onConnected: () -> Unit, onMessage: (String) -> Unit) { onConnected(); onMessage("""{"print":{"gcode_state":"IDLE"}}""") } // and drops before its full report
            override fun publish(payload: String) = Unit
            override fun close() = Unit
        } }, statusMs = 2_000)
        try {
            assertContains(assertFailsWith<ApiException> { printer.freshStatus() }.message!!, "didn't say what it is doing")
            assertEquals(2, links)
        } finally { printer.stop() }
    }

    @Test fun aWaiterHeldUpWhileTheConnectionIsReplacedDoesNotGetTheOldOnesData() = runBlocking<Unit> {
        val connected = CompletableDeferred<Unit>(); val report = CompletableDeferred<Unit>(); val replaced = kotlinx.coroutines.flow.MutableStateFlow(false)
        var links = 0
        val printer = DirectPrinter(config, true, { val first = links++ == 0; object : LanLink {
            override suspend fun run(onConnected: () -> Unit, onMessage: (String) -> Unit) {
                onConnected()
                if (first) { connected.complete(Unit); report.await(); onMessage(report()); return } // reports, and drops at once
                replaced.value = true; awaitCancellation()
            }
            override fun publish(payload: String) = Unit
            override fun close() = Unit
        } })
        try {
            val waiter = async { runCatching { registry(printer) } }
            connected.await(); delay(100) // the waiter waits for this connection now, on this thread
            report.complete(Unit)
            val start = kotlin.time.TimeSource.Monotonic.markNow()
            while (!replaced.value && start.elapsedNow().inWholeSeconds < 10) { /* holds the waiter up: it needs this thread */ }
            assertTrue(replaced.value)
            assertContains(waiter.await().exceptionOrNull()?.message.orEmpty(), "unavailable")
        } finally { printer.stop() }
    }

    @Test fun aPrinterThatDoesNotSayWhatItIsDoingHasNoFreshStatus() = runBlocking<Unit> {
        val idle = """{"print":{"command":"push_status","gcode_state":"IDLE"}}"""
        for (answers in listOf(arrayOf(idle), arrayOf(idle, """{"print":{"command":"push_status","bed_temper":60}}"""),
            arrayOf(idle, """{"print":{"command":"push_status","gcode_state":""}}"""))) {
            val printer = DirectPrinter(config, true, { Answering(*answers) }, statusMs = 200)
            try {
                registry(printer)
                assertContains(assertFailsWith<ApiException> { printer.freshStatus() }.message!!, "didn't say what it is doing")
            } finally { printer.stop() }
        }
    }

    @Test fun serviceCommandsProduceExpectedMqttPackets() = runBlocking<Unit> {
        val link = Link(report()); val printer = DirectPrinter(config, true, { link })
        try {
            val entities = registry(printer)
            fun id(key: String) = entities.first { it.jsonObject.s("translation_key") == key }.jsonObject.s("entity_id")!!
            printer.command("light/turn_on"); assertEquals("on", link.sent.last().o("system")?.s("led_mode"))
            printer.command("light/turn_off"); assertEquals("off", link.sent.last().o("system")?.s("led_mode"))
            for ((key,gcode) in listOf("target_nozzle_temperature" to "M104", "target_bed_temperature" to "M140")) {
                printer.command("number/set_value", "entity_id" to id(key), "value" to "55")
                assertEquals("$gcode S55\n", link.sent.last().o("print")?.s("param"))
            }
            for ((mode,n) in listOf("silent" to "1", "standard" to "2", "sport" to "3", "ludicrous" to "4")) {
                printer.command("select/select_option", "option" to mode); assertEquals(n, link.sent.last().o("print")?.s("param"))
            }
            for (button in listOf("pause", "resume", "stop")) {
                printer.command("button/press", "entity_id" to id(button)); assertEquals(button, link.sent.last().o("print")?.s("command"))
            }
            printer.command("fan/set_percentage", "percentage" to "50"); assertEquals("M106 P1 S128\n", link.sent.last().o("print")?.s("param"))
            printer.command("fan/turn_off"); assertEquals("M106 P1 S0\n", link.sent.last().o("print")?.s("param"))
            printer.command("bambu_lab/skip_objects", "objects" to "1,broken,3"); assertEquals("[1,3]", link.sent.last().o("print")!!["obj_list"].toString())
            printer.command("bambu_lab/move_axis", "axis" to "Home"); assertEquals("G28\n", link.sent.last().o("print")?.s("param"))
            printer.command("bambu_lab/move_axis", "axis" to "Z", "distance" to "5"); assertTrue(link.sent.last().o("print")!!.s("param")!!.contains("Z5.0 F900"))
            printer.command("bambu_lab/extrude_retract", "type" to "Retract"); assertTrue(link.sent.last().o("print")!!.s("param")!!.contains("E-10.0"))
            printer.command("bambu_lab/select_extruder", "extruder_index" to "1")
            assertEquals("select_extruder", link.sent.last().o("print")?.s("command"))
            assertEquals(1, link.sent.last().o("print")?.get("extruder_index")?.jsonPrimitive?.int)
            printer.command("bambu_lab/select_extruder", "extruder_index" to "0")
            assertEquals("select_extruder", link.sent.last().o("print")?.s("command"))
            assertEquals(0, link.sent.last().o("print")?.get("extruder_index")?.jsonPrimitive?.int)
            for (fields in listOf(emptyArray(), arrayOf("extruder_index" to "invalid"))) {
                printer.command("bambu_lab/select_extruder", *fields)
                assertEquals("select_extruder", link.sent.last().o("print")?.s("command"))
                assertEquals(0, link.sent.last().o("print")?.get("extruder_index")?.jsonPrimitive?.int)
            }
            printer.command("bambu_lab/send_command", "command" to "T1\n")
            assertEquals("gcode_line", link.sent.last().o("print")?.s("command"))
            assertEquals("T1\n", link.sent.last().o("print")?.s("param"))
            printer.command("bambu_lab/send_command")
            assertEquals("gcode_line", link.sent.last().o("print")?.s("command"))
            assertEquals("", link.sent.last().o("print")?.s("param"))
            printer.command("bambu_lab/unload_filament"); assertEquals("255", link.sent.last().o("print")?.s("target"))
            printer.command("bambu_lab/print_project_file", "filepath" to "cache/test.3mf", "plate" to "2", "use_ams" to "true", "ams_mapping" to "0,1", "bed_leveling" to "false", "flow_cali" to "true")
            val print = link.sent.last().o("print")!!
            assertEquals("Metadata/plate_2.gcode", print.s("param")); assertEquals("file:///sdcard/cache/test.3mf", print.s("url")); assertEquals("0", print.s("auto_bed_leveling")); assertEquals("1", print.s("extrude_cali_flag"))
            printer.command("bambu_lab/calibration", "option" to "1")
            printer.command("bambu_lab/xcam_control_set", "module_name" to "spaghetti_detector", "enable" to "true")
            printer.command("bambu_lab/print_option", "sound_enable" to "true")
            printer.command("bambu_lab/ams_user_setting", "ams_id" to "0", "startup_read_option" to "true")
            printer.command("switch/turn_on")
            printer.command("homeassistant/update_entity"); assertEquals("pushall", link.sent.last().o("pushing")?.s("command"))
            assertFailsWith<ApiException> { printer.command("unsupported/service") }
            assertFailsWith<ApiException> { printer.command("bambu_lab/print_project_file") }
            assertFailsWith<ApiException> { printer.command("bambu_lab/print_option") }
            assertFailsWith<ApiException> { printer.command("bambu_lab/load_filament", "entity_id" to "missing") }
        } finally { printer.stop() }
    }

    @Test fun optionalServiceFieldsAndAdditionalFansUseSafeProtocolDefaults() = runBlocking<Unit> {
        val link=Link(report(",\"chamber_target_temper\":35")); val printer=DirectPrinter(config,true,{link})
        try {
            val entities=registry(printer)
            fun id(key: String)=entities.first { it.jsonObject.s("translation_key")==key }.jsonObject.s("entity_id")!!
            printer.command("number/set_value","entity_id" to id("target_nozzle_temperature"),"value" to "bad")
            assertEquals("M104 S0\n",link.sent.last().o("print")!!.s("param"))
            val count=link.sent.size
            // A control the printer doesn't have is an error, not a silent no-op (or the part fan): it used to hide
            // temperature changes sent with Home Assistant's entity IDs.
            for (service in listOf("number/set_value","button/press","fan/turn_on","fan/turn_off","fan/set_percentage"))
                assertEquals(DirectPrinter.UNKNOWN_CONTROL, assertFailsWith<ApiException>(service) { printer.command(service,"entity_id" to "missing") }.message)
            // A control the printer has, used with the wrong service, is refused the same way.
            for (service in listOf("number/set_value","button/press","fan/turn_on"))
                assertEquals(DirectPrinter.UNKNOWN_CONTROL, assertFailsWith<ApiException>(service) { printer.command(service,"entity_id" to id("chamber_light")) }.message)
            assertEquals(count,link.sent.size)
            printer.command("fan/turn_on","entity_id" to id("cooling_fan"))
            assertEquals("M106 P1 S255\n",link.sent.last().o("print")!!.s("param"))
            for ((key,n) in listOf("aux_fan" to 2,"chamber_fan" to 3)) {
                printer.command("fan/turn_on","entity_id" to id(key))
                assertEquals("M106 P$n S255\n",link.sent.last().o("print")!!.s("param"))
            }
            printer.command("bambu_lab/move_axis")
            assertTrue(link.sent.last().o("print")!!.s("param")!!.contains("G1 X0.0 F3000"))
            printer.command("bambu_lab/extrude_retract","type" to "Extrude")
            assertTrue(link.sent.last().o("print")!!.s("param")!!.contains("E10.0"))
            printer.command("bambu_lab/skip_objects")
            assertEquals("[]",link.sent.last().o("print")!!["obj_list"].toString())
            printer.command("bambu_lab/print_project_file","filepath" to "https://files.example/test.3mf")
            val sent=link.sent.last().o("print")!!
            assertEquals("https://files.example/test.3mf",sent.s("url")); assertEquals("Metadata/plate_1.gcode",sent.s("param"))
            assertEquals("1",sent.s("auto_bed_leveling")); assertEquals("0",sent.s("extrude_cali_flag"))
            assertNull(sent["ams_mapping"])
            printer.command("bambu_lab/print_project_file","filepath" to "test.3mf","use_ams" to "true","ams_mapping" to "bad, 1, ,3")
            assertEquals("[1,3]",link.sent.last().o("print")!!["ams_mapping"].toString())
            printer.command("bambu_lab/calibration")
            printer.command("bambu_lab/ams_user_setting")
            assertFailsWith<ApiException> { printer.command("bambu_lab/print_option","auto_recovery" to "unknown") }
            assertEquals(JsonNull,printer.ws(listOf(buildJsonObject { put("type","unknown") })).single())
        } finally { printer.stop() }
    }

    @Test fun aReportDuringSetupMakesThePrinterReadyOnceItIsSetUpAndNotBefore() = runBlocking<Unit> {
        val early = CompletableDeferred<Unit>(); val setUp = CompletableDeferred<Unit>()
        val link = object : LanLink {
            private var open = false
            override suspend fun run(onConnected: () -> Unit, onMessage: (String) -> Unit) {
                onMessage(report()); early.complete(Unit)
                setUp.await(); open = true
                onConnected() // and no further report
                awaitCancellation()
            }
            override fun publish(payload: String) { if (!open) throw ApiException("Not connected to the printer") }
            override fun close() = Unit
        }
        val printer = DirectPrinter(config, true, { link })
        try {
            val waiting = async(Dispatchers.Default) { registry(printer) }
            withTimeout(3000) { early.await() }
            assertFalse(printer.ready)
            assertNull(withTimeoutOrNull(200) { waiting.join() }, "it went on before commands are taken")
            setUp.complete(Unit)
            withTimeout(3000) { waiting.await() }
            assertTrue(printer.ready); printer.command("light/turn_on")
        } finally { printer.stop() }
    }

    /** Attempt A was stopped while it was still being set up, as Paho's setup can't be interrupted; B runs, and waits for its report. */
    private fun withAStoppedAttempt(late: suspend (onConnected: () -> Unit, onMessage: (String) -> Unit) -> Unit,
                                    check: suspend (DirectPrinter, Link2, Deferred<JsonArray>) -> Unit) = runBlocking<Unit> {
        val aRuns = CompletableDeferred<Unit>(); val goOn = CompletableDeferred<Unit>(); val aClosed = CompletableDeferred<Unit>()
        val a = object : LanLink {
            override suspend fun run(onConnected: () -> Unit, onMessage: (String) -> Unit) {
                aRuns.complete(Unit)
                withContext(NonCancellable) { goOn.await() }
                late(onConnected, onMessage)
            }
            override fun publish(payload: String) = Unit
            override fun close() { aClosed.complete(Unit) }
        }
        val b = Link2()
        val links = ArrayDeque(listOf(a, b))
        val printer = DirectPrinter(config, true, { links.removeFirst() })
        try {
            val first = async(Dispatchers.Default) { runCatching { registry(printer) } }
            withTimeout(3000) { aRuns.await() }
            printer.stop(); first.cancel()
            val waiting = async(Dispatchers.Default) { registry(printer) }
            withTimeout(3000) { b.connected.await() }
            goOn.complete(Unit); withTimeout(3000) { aClosed.await() }
            check(printer, b, waiting)
        } finally { printer.stop() }
    }
    private class Link2 : LanLink {
        val connected = CompletableDeferred<Unit>(); val reports = kotlinx.coroutines.channels.Channel<String>(kotlinx.coroutines.channels.Channel.UNLIMITED)
        val sent = kotlinx.coroutines.flow.MutableStateFlow(0)
        override suspend fun run(onConnected: () -> Unit, onMessage: (String) -> Unit) { onConnected(); connected.complete(Unit); for (r in reports) onMessage(r) }
        override fun publish(payload: String) { sent.value += 1 }
        override fun close() = Unit
    }
    private suspend fun bTakesOver(printer: DirectPrinter, b: Link2, waiting: Deferred<JsonArray>) {
        assertFalse(printer.ready); assertFalse(waiting.isCompleted)
        assertEquals(2, b.sent.value, "only B's own first requests")
        b.reports.send(report()); withTimeout(3000) { waiting.await() }
        assertTrue(printer.ready)
    }

    @Test fun aStoppedAttemptThatIsSetUpLateDoesNotHoldUpTheCurrentOne() =
        withAStoppedAttempt({ onConnected, _ -> onConnected(); awaitCancellation() }, ::bTakesOver)

    @Test fun aStoppedAttemptThatFailsLateDoesNotFailWhoeverWaitsForTheCurrentOne() =
        withAStoppedAttempt({ _, _ -> throw ApiException("the old connection's error") }, ::bTakesOver)

    @Test fun aStoppedAttemptsLateReportChangesNothing() =
        withAStoppedAttempt({ _, onMessage -> onMessage(report(",\"ams\":{\"ams\":[{\"id\":0,\"tray\":[{}]}]}")) ; awaitCancellation() }) { printer, b, waiting ->
            bTakesOver(printer, b, waiting)
            assertFalse(waiting.await().toString().contains("AMS"), "the old connection's AMS")
        }

    /** Home Assistant would be used for a minute if this looked like the printer's failure. */
    @Test fun leavingWhileWaitingForTheFirstReportIsNotThePrintersFailure() = runBlocking<Unit> {
        val b = Link2(); val printer = DirectPrinter(config, true, { b }); val seen = CompletableDeferred<Throwable>()
        try {
            val waiting = launch(Dispatchers.Default) { try { registry(printer) } catch (e: Throwable) { seen.complete(e); throw e } }
            withTimeout(3000) { b.connected.await() }; delay(50)
            waiting.cancel()
            assertIs<CancellationException>(withTimeout(3000) { seen.await() })
        } finally { printer.stop() }
    }

    @Test fun commandsAreRefusedWhileTheLinkIsBeingSetUpWhateverTheLinkDoes() = runBlocking<Unit> {
        val runs = CompletableDeferred<Unit>(); val sent = kotlinx.coroutines.flow.MutableStateFlow(0)
        val printer = DirectPrinter(config, false, { object : LanLink {
            override suspend fun run(onConnected: () -> Unit, onMessage: (String) -> Unit) { runs.complete(Unit); awaitCancellation() }
            override fun publish(payload: String) { sent.update { it + 1 } } // as on iOS, whose link takes them at once
            override fun close() = Unit
        } })
        try {
            val asked = launch(Dispatchers.Default) { registry(printer) }
            withTimeout(3000) { runs.await() }
            assertEquals("Not connected to the printer", assertFailsWith<ApiException> { printer.post("/api/services/light/turn_on", "{}") }.message)
            assertEquals(0, sent.value)
            asked.cancel()
        } finally { printer.stop() }
    }

    @Test fun aNewAttemptWaitsForAStoppedOneThatIsStillLeaving() = runBlocking<Unit> {
        val making = CompletableDeferred<Unit>(); val stopped = CompletableDeferred<Unit>()
        val aRuns = CompletableDeferred<Unit>(); val aLeaves = CompletableDeferred<Unit>(); val bMade = CompletableDeferred<Unit>()
        val b = Link2()
        val a = object : LanLink {
            override suspend fun run(onConnected: () -> Unit, onMessage: (String) -> Unit) { aRuns.complete(Unit); withContext(NonCancellable) { aLeaves.await() } }
            override fun publish(payload: String) = Unit
            override fun close() = Unit
        }
        var made = 0
        // Stopped at the worst moment: between making A's link and running it.
        val printer = DirectPrinter(config, true, {
            if (made++ == 0) { making.complete(Unit); runBlocking { stopped.await() }; a } else { bMade.complete(Unit); b }
        })
        try {
            val first = async(Dispatchers.Default) { runCatching { registry(printer) } }
            withTimeout(3000) { making.await() }
            printer.stop(); stopped.complete(Unit); first.cancel()
            withTimeout(3000) { aRuns.await() }
            val waiting = async(Dispatchers.Default) { registry(printer) }
            withTimeout(3000) { bMade.await() }; delay(50)
            assertFalse(b.connected.isCompleted)
            aLeaves.complete(Unit)
            withTimeout(3000) { b.connected.await() }
            bTakesOver(printer, b, waiting)
        } finally { printer.stop() }
    }

    /** A connection that worked, dropped, and is being set up again by itself. [check] gets the new link, which goes on when told to. */
    private fun whileReconnecting(strict: Boolean, check: suspend (DirectPrinter, () -> Unit, Link2) -> Unit) = runBlocking<Unit> {
        val drop = CompletableDeferred<Unit>(); val again = CompletableDeferred<Unit>(); val setUp = CompletableDeferred<Unit>()
        val b = Link2()
        var made = 0
        val printer = DirectPrinter(config, strict, { if (made++ == 0) object : LanLink {
            override suspend fun run(onConnected: () -> Unit, onMessage: (String) -> Unit) { onConnected(); onMessage(report()); drop.await() }
            override fun publish(payload: String) = Unit
            override fun close() = Unit
        } else object : LanLink by b {
            override suspend fun run(onConnected: () -> Unit, onMessage: (String) -> Unit) { again.complete(Unit); setUp.await(); b.run(onConnected, onMessage) }
        } })
        try {
            registry(printer); assertTrue(printer.ready)
            drop.complete(Unit); withTimeout(5000) { again.await() }
            assertFalse(printer.ready)
            check(printer, { setUp.complete(Unit) }, b)
        } finally { printer.stop() }
    }

    @Test fun afterADropTheRegistryWaitsForTheNewConnectionsOwnReport() = whileReconnecting(strict = true) { printer, goOn, b ->
        coroutineScope {
            val waiting = async(Dispatchers.Default) { registry(printer) }
            delay(100); assertFalse(waiting.isCompleted, "answered with the old connection's data")
            goOn(); withTimeout(3000) { b.connected.await() }
            delay(100); assertFalse(waiting.isCompleted, "answered before the new connection reported")
            b.reports.send(report()); withTimeout(3000) { waiting.await() }
            assertTrue(printer.ready)
        }
    }

    @Test fun withoutHomeAssistantWhatIsKnownIsShownWhileItReconnects() = whileReconnecting(strict = false) { printer, _, _ ->
        assertTrue(withTimeout(1000) { registry(printer) }.isNotEmpty())
    }

    @Test fun whoeverWaitsForAStoppedAttemptGetsTheNextOnesAnswer() = runBlocking<Unit> {
        val aRuns = CompletableDeferred<Unit>(); val b = Link2(); var made = 0
        val printer = DirectPrinter(config, true, { if (made++ == 0) object : LanLink {
            override suspend fun run(onConnected: () -> Unit, onMessage: (String) -> Unit) { aRuns.complete(Unit); awaitCancellation() }
            override fun publish(payload: String) = Unit
            override fun close() = Unit
        } else b })
        try {
            val early = async(Dispatchers.Default) { registry(printer) }
            withTimeout(3000) { aRuns.await() }; delay(50)
            printer.stop()
            val late = async(Dispatchers.Default) { registry(printer) } // starts the next one
            withTimeout(3000) { b.connected.await() }; b.reports.send(report())
            withTimeout(3000) { early.await(); late.await() }
        } finally { printer.stop() }
    }

    /** Home Assistant was added after the printer, so the printer isn't strict: it must still be used again after a fall back. */
    @Test fun aPrinterThatWasThereBeforeHomeAssistantIsUsedAgainAfterAFallBack() = runBlocking<Unit> {
        var now = 1_000L
        val printer = DirectPrinter(config, false, { object : LanLink {
            override suspend fun run(onConnected: () -> Unit, onMessage: (String) -> Unit) { delay(100); onConnected(); onMessage(report()); awaitCancellation() }
            override fun publish(payload: String) = Unit
            override fun close() = Unit
        } })
        val both = PreferPrimaryBackend(printer, FakeHomeAssistant(), retryMs = 100, clock = { now })
        val read = listOf(buildJsonObject { put("type", "config/entity_registry/list") })
        try {
            both.ws(read); assertTrue(both.usingPrimary); assertTrue(printer.ready)
            runCatching { both.bytes("/api/image_proxy/cover_image") } // no job, so no picture: it falls back
            assertFalse(both.usingPrimary); assertFalse(printer.ready)
            now += 200
            withTimeout(5000) { both.ws(read) }
            assertTrue(both.usingPrimary)
        } finally { printer.stop() }
    }

    /** With no network a connection can fail before whoever asked for it even looks. */
    @Test fun anAttemptThatFailsAtOnceStillSaysWhy() = runBlocking<Unit> {
        List(30) { DirectPrinter(config, true, { Link(report(), "No route to the printer") }) }.map { printer ->
            async(Dispatchers.Default) {
                try { assertContains(assertFailsWith<ApiException> { withTimeout(8000) { registry(printer) } }.message!!, "No route to the printer") }
                finally { printer.stop() }
            }
        }.awaitAll()
    }

    /** Just after the drop, and after another attempt has failed too: the wait between attempts grows to half a minute. */
    @Test fun betweenAttemptsHomeAssistantTakesOverAtOnce() = runBlocking<Unit> {
        for (failedToo in listOf(false, true)) {
            val drop = CompletableDeferred<Unit>(); val between = CompletableDeferred<Unit>(); val asked = CompletableDeferred<Unit>()
            var made = 0
            val printer = DirectPrinter(config, true, {
                val n = ++made
                if (n > (if (failedToo) 2 else 1)) runBlocking { asked.await() }
                object : LanLink {
                    override suspend fun run(onConnected: () -> Unit, onMessage: (String) -> Unit) {
                        if (n > 1) throw ApiException("no route")
                        onConnected(); onMessage(report()); drop.await()
                    }
                    override fun publish(payload: String) = Unit
                    override fun close() { if (n == (if (failedToo) 2 else 1)) between.complete(Unit) }
                }
            })
            try {
                registry(printer)
                drop.complete(Unit); withTimeout(5000) { between.await() }
                val e = assertFailsWith<ApiException> { withTimeout(3000) { registry(printer) } }
                assertEquals("The direct printer connection is unavailable", e.message)
            } finally { asked.complete(Unit); printer.stop() }
        }
    }

    @Test fun askingFromManyThreadsAtOnceStartsOneConnection() = runBlocking<Unit> {
        repeat(20) {
            val made = kotlinx.coroutines.flow.MutableStateFlow(0)
            val printer = DirectPrinter(config, true, { made.update { it + 1 }; Link(report()) })
            try { List(16) { async(Dispatchers.Default) { registry(printer) } }.awaitAll(); assertEquals(1, made.value) }
            finally { printer.stop() }
        }
    }

    @Test fun aPrinterWhoseConnectionFailedIsNotReadyWhileItIsBeingClosed() = runBlocking<Unit> {
        val fail = CompletableDeferred<Unit>(); val readyInClose = CompletableDeferred<Boolean>()
        lateinit var printer: DirectPrinter
        val link = object : LanLink {
            override suspend fun run(onConnected: () -> Unit, onMessage: (String) -> Unit) {
                onConnected(); onMessage(report()); fail.await(); throw ApiException("dropped")
            }
            override fun publish(payload: String) = Unit
            override fun close() { readyInClose.complete(printer.ready) }
        }
        printer = DirectPrinter(config, true, { link })
        try {
            registry(printer); assertTrue(printer.ready)
            fail.complete(Unit)
            assertFalse(withTimeout(3000) { readyInClose.await() })
        } finally { printer.stop() }
    }

    @Test fun aChangedAmsRegistryForcesTheLiveSubscriptionToReconnect() = runBlocking<Unit> {
        val messages=kotlinx.coroutines.channels.Channel<String>(kotlinx.coroutines.channels.Channel.UNLIMITED)
        val initial=CompletableDeferred<Unit>()
        val link=object : LanLink {
            override suspend fun run(onConnected: ()->Unit,onMessage: (String)->Unit) {
                onConnected(); onMessage(report())
                for(message in messages) onMessage(message)
            }
            override fun publish(payload: String)=Unit
            override fun close()=Unit
        }
        val printer=DirectPrinter(config,true,{link})
        try {
            registry(printer)
            val stream=async { runCatching { printer.stream(buildJsonObject {}) { initial.complete(Unit) } } }
            withTimeout(3000) { initial.await() }
            messages.send(report(",\"ams\":{\"ams\":[{\"id\":0,\"tray\":[{}]}]}"))
            val error=withTimeout(3000) { stream.await() }.exceptionOrNull()
            assertIs<ApiException>(error); assertEquals("The printer's parts changed",error.message)
        } finally { printer.stop(); messages.close() }
    }

    @Test fun storageListsUploadsAndCachesOnlyPrinterFiles() = runBlocking<Unit> {
        val storage = Storage(); val printer = DirectPrinter(config, storageFactory = { storage })
        try {
            assertTrue(printer.get("/api/bambu_lab/print_history").contains("test.3mf"))
            assertTrue(printer.get("/api/bambu_lab/videos").contains("clip.mp4"))
            assertContentEquals(byteArrayOf(1,2,3), printer.bytes("/api/bambu_lab/file_cache/TEST123/prints/cache/test.3mf"))
            var progress = 0f
            printer.upload("new.3mf", byteArrayOf(6,7)) { progress = it }
            assertEquals(1f, progress); assertContentEquals(byteArrayOf(6,7), storage.files["/cache/new.3mf"])
            assertFailsWith<ApiException> { printer.get("/api/unknown") }
            assertFailsWith<ApiException> { printer.bytes("/api/unknown") }
            assertFailsWith<ApiException> { printer.bytes("/api/image_proxy/missing") }
            assertEquals("""{"status":"present"}""", printer.post("/api/bambu_lab/ensure_cache_file", "{}"))
        } finally { printer.stop() }
    }

    @Test fun signedFirmwareBlocksControlAndBadCredentialsFailSetup() = runBlocking<Unit> {
        val link = Link(report(",\"fun\":\"20000000\"")); val printer = DirectPrinter(config, true, { link })
        try {
            registry(printer)
            assertFailsWith<ApiException> { printer.command("button/press") }
            printer.command("homeassistant/update_entity")
        } finally { printer.stop() }
        val failed = DirectPrinter(config, true, { Link("{}", "Bad access code") })
        try { assertFailsWith<ApiException> { registry(failed) } } finally { failed.stop() }
    }
    @Test fun missingTimelapseDirectoryIsEmptyButOtherStorageFailuresRemainVisible() = runBlocking<Unit> {
        var code=550
        val storage=object : PrinterStorage {
            override suspend fun list(dir: String): List<FileEntry> = throw PrinterStorageException(code,"Directory unavailable")
            override suspend fun read(path: String,offset: Long,length: Int) = error("No read expected")
            override suspend fun write(path: String,data: ByteArray,progress: (Float)->Unit) = error("No write expected")
        }
        val printer=DirectPrinter(config,storageFactory={storage})
        try {
            assertEquals("""{"videos":[]}""",printer.get("/api/bambu_lab/videos"))
            code=451
            assertEquals(451,assertFailsWith<PrinterStorageException> { printer.get("/api/bambu_lab/videos") }.code)
        } finally { printer.stop() }
    }

    @Test fun thumbnailMissIsCachedAndJpegCameraDoesNotPretendToOfferRtsp() = runBlocking<Unit> {
        val storage=Storage()
        val link=Link(report())
        val printer=DirectPrinter(config.copy(model="P1S"),true,{link},{storage})
        try {
            registry(printer)
            assertFailsWith<ApiException> { printer.ws(listOf(buildJsonObject { put("type","camera/stream") })) }
            for(attempt in 1..2) assertEquals("No picture in that file",assertFailsWith<ApiException> {
                printer.bytes("/api/bambu_lab/file_cache/TEST123/prints/cache/test.3mf.png")
            }.message)
        } finally { printer.stop() }
    }

    @Test fun physicalAmsSlotsUseAddressedProtocolCommands() = runBlocking<Unit> {
        val ams=""","ams":{"ams":[{"id":"0","tray":[{"id":"1","tray_type":"PLA"}]},{"id":"128","tray":[{"id":"0","tray_type":"PETG"}]}]},"vt_tray":{"tray_type":"PLA"},"chamber_target_temper":35"""
        val link=Link(report(ams));val printer=DirectPrinter(config,true,{link})
        try {
            val entities=registry(printer)
            val trays=entities.map { it.jsonObject }.filter { it.s("translation_key") in listOf("tray","external_spool") }
            for ((suffix,target) in listOf("AMS_1_tray_2" to 1,"AMS_2_tray_1" to 128,"external_spool" to 254)) {
                val row=trays.first { it.s("unique_id")!!.endsWith(suffix) }
                printer.command("bambu_lab/load_filament","entity_id" to row.s("entity_id")!!)
                assertEquals(target.toString(),link.sent.last().o("print")?.s("target"))
            }
        } finally { printer.stop() }
    }

    @Test fun directPrinterDispatchesAmsDryingCommands() = runBlocking<Unit> {
        val ams = ""","ams":{"ams":[{"id":"0","model":"AMS 2 Pro"}]}"""
        val link = Link(report(ams))
        val printer = DirectPrinter(config, true, { link })
        try {
            registry(printer)
            printer.command("bambu_lab/start_filament_drying", "ams_id" to "0", "temp" to "55", "duration" to "4", "rotate_tray" to "true")
            val startSent = link.sent.last().o("print")!!
            assertEquals("ams_filament_drying", startSent.s("command"))
            assertEquals("1", startSent.s("mode"))
            assertEquals("0", startSent.s("ams_id"))
            assertEquals("55", startSent.s("temp"))
            assertEquals("4", startSent.s("duration"))
            assertEquals("45", startSent.s("cooling_temp"))
            assertEquals("true", startSent.s("rotate_tray"))

            printer.command("bambu_lab/stop_filament_drying", "ams_id" to "0")
            val stopSent = link.sent.last().o("print")!!
            assertEquals("ams_filament_drying", stopSent.s("command"))
            assertEquals("0", stopSent.s("mode"))
            assertEquals("0", stopSent.s("ams_id"))

            printer.command("bambu_lab/start_filament_drying", "rotate_tray" to "false")
            val startDefault = link.sent.last().o("print")!!
            assertEquals("50", startDefault.s("temp"))
            assertEquals("4", startDefault.s("duration"))
            assertEquals("false", startDefault.s("rotate_tray"))

            // Out-of-range inputs clamped
            printer.command("bambu_lab/start_filament_drying", "temp" to "20", "duration" to "50")
            val startClamped = link.sent.last().o("print")!!
            assertEquals("45", startClamped.s("temp"))
            assertEquals("24", startClamped.s("duration"))

            printer.command("bambu_lab/stop_filament_drying")
            assertEquals("0", link.sent.last().o("print")!!.s("ams_id"))
        } finally { printer.stop() }
    }
}

package io.github.gccammelli.pandy

import io.github.gccammelli.pandy.studio.io.Zip
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.*
import kotlin.test.*

class RackTest {
    // Metadata as Bambu Studio 02.09.02.65 writes it for a three-filament H3C plate, cut to what is read.
    private fun settings(printer: String = "Bambu Lab H3C") =
        """{"printer_model":"$printer","filament_type":["PLA","PETG","PLA-CF"],"required_nozzle_HRC":["3","3","40"]}"""

    private fun sliceInfo(groups: List<Int> = listOf(2, 1, 0)) = """<?xml version="1.0" encoding="UTF-8"?><config><plate>
        <metadata key="index" value="1"/>
        <filament id="1" tray_info_idx="GFA00" type="PLA" color="#FF0000" group_id="${groups[0]}" nozzle_diameter="0.40" volume_type="Standard"/>
        <filament id="3" tray_info_idx="GFA50" type="PLA-CF" color="#0000FF" group_id="${groups[2]}" nozzle_diameter="0.40" volume_type="Standard"/>
        <nozzle id="0" extruder_id="1" nozzle_diameter="0.4" volume_type="Standard"/></plate></config>"""

    private val job = RackJob("H3C", 3, listOf(RackFilament(1, "PLA", 0.4, "Standard", 3, 2), RackFilament(3, "PLA-CF", 0.4, "Standard", 40, 0)))

    /** Nine hardened 0.4 hotends in a calibrated, idle rack; slot k holds [types]`[k]`; external inputs hold PLA. */
    private fun report(types: Map<Int, String> = mapOf(1 to "PLA", 2 to "PLA-CF"), unit: Int = 32, count: Int = 9,
                       info2: Int = 16355, stat: Int = 0, reading: Int = 0, exist: Int? = null, hc: Int = (1 shl count) - 1,
                       nozzle: (Int) -> JsonObjectBuilder.() -> Unit = { {} }, skip: Set<Int> = emptySet(),
                       info: String? = if (count == 7) "240002007" else "240002006") = buildJsonObject {
        putJsonObject("holder") { put("info2", info2); put("stat", stat) }
        putJsonObject("nozzle") {
            put("state", reading shl 4); put("hc", hc)
            put("exist", exist ?: (0 until count).filter { it !in skip }.fold(0) { all, k -> all or (1 shl (16 + k)) })
            putJsonArray("info") {
                (0 until count).filter { it !in skip }.forEach { k ->
                    addJsonObject {
                        put("addr_id", k); put("id", 16 + k); put("diameter", 0.4); put("type", "HS01"); put("stat", 0); put("snow", 65535)
                        nozzle(k)()
                    }
                }
            }
        }
        putJsonArray("vir_slot") { (0 until count).forEach { k -> addJsonObject { put("id", "${255 - k}"); put("tray_type", "PLA") } } }
        putJsonObject("ams") {
            putJsonArray("ams") {
                addJsonObject {
                    put("id", "$unit")
                    info?.let { put("info", it) }
                    putJsonArray("tray") { (0 until count).forEach { k -> addJsonObject { put("id", "$k"); types[k]?.let { put("tray_type", it) } } } }
                }
                addJsonObject { put("id", "0"); putJsonArray("tray") { (0..3).forEach { k -> addJsonObject { put("id", "$k"); put("tray_type", "PLA") } } } }
                addJsonObject { put("id", "128"); putJsonArray("tray") { addJsonObject { put("id", "0"); put("tray_type", "PLA-CF") } } }
            }
        }
    }

    private fun slot(k: Int, unit: Int = 32) = (unit shl 8) + k
    private fun ready(plan: RackPlan) = plan as? RackPlan.Ready ?: fail("refused: ${(plan as RackPlan.Refused).reason}")
    private fun refused(plan: RackPlan, part: String) {
        val reason = (plan as? RackPlan.Refused)?.reason ?: fail("not refused")
        assertTrue(part in reason, reason)
    }
    private fun plan(report: JsonObject = report(), trays: List<Int> = listOf(slot(1), slot(2)), job: RackJob = this.job, model: String = "H3C") =
        rackPlan(report, model, job, trays)

    @Test fun theFilesNeedsAreReadFromItsMetadata() {
        assertEquals(job, rackJob(settings(), sliceInfo(), 1))
        assertEquals(job, RackJob.fromJson(job.toJson()))
        assertNull(rackJob(settings(), sliceInfo(), 2))
        assertNull(rackJob("{}", sliceInfo(), 1))
        assertNull(rackJob(settings(), "<config/>", 1))
        for (gone in listOf("group_id", "nozzle_diameter", "volume_type", "type=")) assertNull(rackJob(settings(), sliceInfo().replace(gone, "x_$gone"), 1), gone)
        assertNull(rackJob(settings().replace("required_nozzle_HRC", "x"), sliceInfo(), 1))
    }

    @Test fun builtInSlotsMapAsBambuStudioDoes() {
        val plan = ready(plan())
        assertEquals(listOf(29, -1, 30), plan.mapping)
        assertEquals(listOf(32 to 1, 255 to 255, 32 to 2), plan.mapping2)
        assertTrue(plan.useAms)
        assertTrue(plan.warnings.isEmpty(), "${plan.warnings}")
    }

    @Test fun theP3cUsesItsSevenSlotUnit() {
        val p3c = job.copy(model = "P3C")
        val r = report(unit = 33, count = 7)
        val plan = ready(rackPlan(r, "P3C", p3c, listOf(slot(1, 33), slot(2, 33))))
        assertEquals(listOf(38, -1, 39), plan.mapping)
        assertEquals(listOf(33 to 1, 255 to 255, 33 to 2), plan.mapping2)
        // The 3P has no feeder.
        assertEquals(2, plan.warnings.count { "by hand" in it })
        refused(rackPlan(r, "P3C", p3c, listOf(slot(1), slot(2, 33))), "isn't one of this printer's")
        refused(rackPlan(r, "P3C", p3c, listOf(slot(7, 33), slot(2, 33))), "isn't one of this printer's")
        refused(rackPlan(r, "P3C", p3c, listOf(248, slot(2, 33))), "no external input 8")
    }

    @Test fun theBuiltInAmsIsKnownByTheTypeItReports() {
        val p3c = job.copy(model = "P3C")
        // Without "info", the numbers the printers report.
        val bare = report(unit = 33, count = 7, info = null)
        assertEquals(listOf(33 to 1, 255 to 255, 33 to 2), ready(rackPlan(bare, "P3C", p3c, listOf(slot(1, 33), slot(2, 33)))).mapping2)
        // Another number that says it is a 3P keeps that number in the command.
        val other = report(unit = 40, count = 7)
        val plan = ready(rackPlan(other, "P3C", p3c, listOf(slot(1, 40), slot(2, 40))))
        assertEquals(listOf(38, -1, 39), plan.mapping)
        assertEquals(listOf(40 to 1, 255 to 255, 40 to 2), plan.mapping2)
        refused(rackPlan(report(unit = 40, count = 7, info = null), "P3C", p3c, listOf(slot(1, 40), slot(2, 40))), "isn't one of this printer's")
        // The other rack's AMS is not this printer's, whatever its number.
        refused(rackPlan(report(unit = 33, count = 7, info = "240002006"), "P3C", p3c, listOf(slot(1, 33), slot(2, 33))), "isn't one of this printer's")
    }

    @Test fun theAmsTypeIsReadWithOrWithoutAHexPrefix() {
        for (info in listOf("240002007", "0x240002007", "0X240002007"))
            assertEquals("AMS 3P", rackAmsModel(buildJsonObject { put("id", "40"); put("info", info) }), info)
    }

    @Test fun anAmsTypeThatCannotBeReadIsNotGuessedFromTheUnitNumber() {
        for (unit in listOf("32", "33"))
            for (info in listOf(JsonPrimitive(""), JsonPrimitive("zz"), JsonPrimitive("0x"), JsonNull, JsonArray(emptyList())))
                assertNull(rackAmsModel(buildJsonObject { put("id", unit); put("info", info) }), "$unit $info")
        refused(plan(report(info = "zz")), "isn't one of this printer's")
    }

    @Test fun aPhoneSlicedPlateIsReadByItsNumberInTheSlicedFile() = runBlocking<Unit> {
        // The model's plate 2, sliced into a file of its own where it is plate 1.
        val output = file("H3C")
        assertEquals(job, rackJob(output, SlicedPlate(1, 0, 0.0, emptyList())))
        assertNull(rackJob(output, 2))
    }

    @Test fun aP3cWithoutInfoStillShowsSevenSlots() = runBlocking<Unit> {
        for (info in listOf("240002007", null)) {
            val link = Link(message(report(unit = 33, count = 7, info = info)))
            val direct = DirectPrinter(LanConfig("192.0.2.5", "331TEST00000000", "", "P3C"), true, { link })
            try {
                val (ams, spools) = direct.printer("P3C").ams.first { it.first.isRack }
                assertEquals("AMS 3P", ams.model)
                assertEquals(7, spools.size)
                assertEquals(slot(6, 33), ams.trayId(6))
            } finally { direct.stop() }
        }
    }

    @Test fun externalInputsFeedTheirOwnHotend() {
        val plan = ready(plan(job = job.copy(filaments = job.filaments.map { it.copy(type = "PLA") }), trays = listOf(255, 253)))
        assertEquals(listOf(-1, -1, 253), plan.mapping) // as Studio: -1 for 255 and 254 only
        assertEquals(listOf(255 to 0, 255 to 255, 253 to 0), plan.mapping2)
        val first = ready(plan(job = job.copy(filaments = job.filaments.map { it.copy(type = "PLA") }), trays = listOf(255, 254)))
        assertFalse(first.useAms)
    }

    @Test fun aMixOfSlotAndExternalInput() {
        val j = job.copy(filaments = listOf(job.filaments[0], job.filaments[1].copy(type = "PLA")))
        val plan = ready(plan(job = j, trays = listOf(slot(1), 253)))
        assertEquals(listOf(29, -1, 253), plan.mapping)
        assertEquals(listOf(32 to 1, 255 to 255, 253 to 0), plan.mapping2)
        assertTrue(plan.useAms)
    }

    @Test fun otherAmsUnitsNeedTheHotendThatListsThem() {
        val bound = report(nozzle = { k -> { if (k == 4) putJsonArray("bind_ams") { add(0) }; if (k == 5) putJsonArray("bind_ams") { add(128) } } })
        val plan = ready(plan(bound, listOf(1, 128)))
        assertEquals(listOf(1, -1, 128), plan.mapping)
        assertEquals(listOf(0 to 1, 255 to 255, 128 to 0), plan.mapping2)
        refused(plan(report(), listOf(1, slot(2))), "doesn't know which hotend")
        val twice = report(nozzle = { k -> { if (k >= 4) putJsonArray("bind_ams") { add(0) } } })
        refused(plan(twice, listOf(1, slot(2))), "doesn't know which hotend")
    }

    @Test fun filamentsOnOneHotendMustHaveBeenSlicedForOne() {
        val bound = report(nozzle = { k -> { if (k == 4) putJsonArray("bind_ams") { add(0) } } })
        val both = job.copy(filaments = job.filaments.map { it.copy(type = "PLA") })
        refused(plan(bound, listOf(0, 1), both), "sliced for different ones")
        ready(plan(bound, listOf(0, 1), both.copy(filaments = both.filaments.map { it.copy(group = 0) })))
        // An external AMS and the built-in slot on one hotend: Studio's warning.
        val onSlot = report(types = mapOf(4 to "PLA"), nozzle = { k -> { if (k == 4) putJsonArray("bind_ams") { add(0) } } })
        val mixed = ready(plan(onSlot, listOf(0, slot(4)), both.copy(filaments = both.filaments.map { it.copy(group = 0) })))
        assertTrue(mixed.warnings.any { "change filament" in it })
        refused(plan(report(), listOf(251, slot(4))), "set")
        refused(plan(report(types = mapOf(4 to "PLA")), listOf(251, slot(4)), both), "can't share")
    }

    @Test fun everyHotendProblemRefuses() {
        refused(plan(report(skip = setOf(1), hc = 0)), "doesn't know what is in hotend 2")
        refused(plan(report(skip = setOf(1))), "lost track of hotend 2")
        refused(plan(report(exist = 0, hc = 0)), "no hotend 2")
        refused(plan(report(exist = 0)), "lost track")
        refused(plan(report(nozzle = { k -> { if (k == 1) put("stat", 2) } })), "problem with hotend 2")
        refused(plan(report(nozzle = { k -> { if (k == 1) put("stat", 4) } })), "problem with hotend 2")
        refused(plan(report(nozzle = { k -> { if (k == 1) put("stat", JsonNull) } })), "state of hotend 2")
        refused(plan(report(nozzle = { k -> { if (k == 1) put("diameter", 0.6) } })), "0.6 mm")
        refused(plan(report(nozzle = { k -> { if (k == 1) put("diameter", JsonNull) } })), "size of hotend 2")
        for (type in listOf("N/A", "hardened_steel", "HZ01", ""))
            refused(plan(report(nozzle = { k -> { if (k == 1) put("type", type) } })), "kind of hotend 2")
        refused(plan(report(nozzle = { k -> { if (k == 1) put("type", "HH01") } })), "High Flow")
        refused(plan(report(nozzle = { k -> { if (k == 1) put("type", "HT01") } })), "TPU285")
        refused(plan(report(info2 = 16355 and (1 shl 6).inv())), "calibrated for hotend 2")
        val tpu = job.copy(filaments = job.filaments.map { it.copy(flow = "TPU285") })
        refused(plan(report(nozzle = { _ -> { put("type", "HT01") } }), job = tpu), "doesn't feed a TPU285")
    }

    @Test fun aRackThatCannotBeReadOrIsBusyRefuses() {
        for (key in listOf("holder", "nozzle")) refused(plan(JsonObject(report() - key)), "state yet")
        for ((part, key) in listOf("holder" to "info2", "holder" to "stat", "nozzle" to "state", "nozzle" to "exist", "nozzle" to "hc", "nozzle" to "info")) {
            val r = report()
            refused(plan(JsonObject(r + (part to JsonObject(r.getValue(part).jsonObject - key)))), "state yet")
        }
        refused(plan(report(stat = 3)), "moving")
        refused(plan(report(reading = 2)), "reading its hotends")
        refused(plan(report(info2 = 1)), "this hotend rack")
    }

    @Test fun spoolsAndFilesThatDoNotFitRefuse() {
        refused(plan(trays = listOf(slot(2), slot(1))), "holds PLA-CF")
        refused(plan(trays = listOf(slot(0), slot(2))), "no filament set")
        refused(plan(trays = listOf(-1, slot(2))), "Load a matching")
        refused(plan(trays = listOf(slot(1))), "Load a matching")
        refused(plan(trays = listOf(200, slot(2))), "doesn't know that spool")
        refused(plan(job = job.copy(model = "P3C")), "sliced for the P3C")
        refused(plan(model = "X1C"), "state yet")
    }

    @Test fun aSizeThatIsNoNumberAndAnUnknownMaterialRefuse() {
        for (size in listOf(Double.NaN, Double.POSITIVE_INFINITY))
            refused(plan(job = job.copy(filaments = job.filaments.map { it.copy(diameter = size) })), "sliced for $size mm")
        val fromFile = rackJob(settings(), sliceInfo().replace("0.40", "NaN"), 1)!!
        refused(plan(job = fromFile), "sliced for NaN mm")
        refused(plan(report(nozzle = { _ -> { put("diameter", "NaN") } })), "size of hotend")
        val unknown = job.copy(filaments = job.filaments.map { it.copy(type = "?") })
        refused(plan(report(types = mapOf(1 to "?", 2 to "?")), job = unknown), "doesn't say what material")
    }

    @Test fun aNeedThatIsIncompleteIsNoNeed() {
        val whole = job.toJson()
        for (key in listOf("model", "count", "filaments")) assertNull(RackJob.fromJson(JsonObject(whole - key)), key)
        val filament = whole.getValue("filaments").jsonArray.first().jsonObject
        for (key in filament.keys) assertNull(RackJob.fromJson(JsonObject(whole + ("filaments" to JsonArray(listOf(JsonObject(filament - key)))))), key)
        assertNull(RackJob.fromJson(JsonObject(whole + ("filaments" to JsonArray(listOf(JsonPrimitive(1)))))))
        assertNull(rackJob("no json", sliceInfo(), 1))
        assertNull(rackJob(settings().replace(""""40"""", """"-1""""), sliceInfo(), 1))
        assertNull(RackJob.fromJson(job.copy(filaments = job.filaments.map { it.copy(hardness = -1) }).toJson()))
        assertNull(rackJob("""{"filament_type":["PLA"]}""", sliceInfo(), 1))
        assertNull(rackJob("""{"printer_model":"Bambu Lab H3C"}""", sliceInfo(), 1))
        assertNull(rackJob(settings(), sliceInfo().replace("""id="3"""", """id="4""""), 1))
        assertNull(rackJob(settings(), sliceInfo().replace("""id="3"""", """id="1""""), 1))
        for (bad in listOf(job.copy(count = 0), job.copy(count = 2), job.copy(filaments = emptyList())))
            refused(plan(job = bad, trays = bad.filaments.indices.map { slot(it + 1) }), "can't tell what this file needs")
        val noExternal = JsonObject(report() - "vir_slot")
        refused(plan(noExternal, listOf(255, slot(2))), "External input 1 has no filament set")
        refused(plan(JsonObject(report() - "ams")), "isn't one of this printer's")
    }

    @Test fun anUnsetGroupIsNoGroupAndRefuses() {
        assertNull(rackJob(settings(), sliceInfo(listOf(-1, 1, 0)), 1))
        assertNull(rackJob(settings(), sliceInfo(listOf(-1, -1, -1)), 1))
        val unset = job.copy(filaments = job.filaments.map { it.copy(group = -1) })
        assertNull(RackJob.fromJson(unset.toJson()))
    }

    @Test fun aHotendOnTheToolheadIsCheckedAsTheOthersAre() {
        // Mounted, a hotend reports id 0, and bit 0 of "exist"; its address stays.
        fun mounted(exist: Int, size: Double = 0.4) = report(exist = exist, nozzle = { k -> { if (k == 1) { put("id", 0); put("diameter", size) } } })
        val all = (0..8).filter { it != 1 }.fold(1) { bits, k -> bits or (1 shl (16 + k)) }
        assertEquals(listOf(32 to 1, 255 to 255, 32 to 2), ready(plan(mounted(all))).mapping2)
        refused(plan(mounted(all, 0.6)), "Hotend 2 is 0.6 mm")
        refused(plan(mounted(all - 1)), "lost track of hotend 2")
    }

    @Test fun warningsAreBambuStudios() {
        val soft = ready(plan(report(nozzle = { _ -> { put("type", "HS00"); put("stat", 1) } })))
        assertEquals(1, soft.warnings.count { "harder on a nozzle" in it })
        assertEquals(2, soft.warnings.count { "hasn't confirmed" in it })
        val tpu = job.copy(filaments = job.filaments.map { it.copy(type = "TPU") })
        for ((model, at) in listOf("H3C" to 5, "P3C" to 3)) {
            val unit = if (model == "H3C") 32 else 33
            val count = if (model == "H3C") 9 else 7
            val r = report(types = mapOf(at to "TPU", 1 to "TPU"), unit = unit, count = count)
            val p = ready(rackPlan(r, model, tpu.copy(model = model), listOf(slot(1, unit), slot(at, unit))))
            assertTrue(p.warnings.any { "TPU in slot ${at + 1}" in it }, "${p.warnings}")
        }
        fun holding(snow: Int) = plan(report(nozzle = { k -> { if (k == 1) { put("stat", 32); put("snow", snow) } } }))
        assertTrue(ready(holding(slot(1))).warnings.isEmpty())
        assertTrue(ready(holding(254 shl 8)).warnings.any { "Pull it out" in it })
        assertTrue(ready(holding(slot(5))).warnings.any { "Pull it out" in it })
        assertTrue(ready(holding(65535)).warnings.any { "can't identify" in it })
        assertTrue(ready(holding(0)).warnings.isEmpty()) // a standard AMS takes its own filament back
    }

    private class Link(val report: String) : LanLink {
        val sent = mutableListOf<JsonObject>()
        override suspend fun run(onConnected: () -> Unit, onMessage: (String) -> Unit) { onConnected(); onMessage(report); awaitCancellation() }
        override fun publish(payload: String) { sent += json.parseToJsonElement(payload).jsonObject }
        override fun close() {}
        fun prints() = sent.mapNotNull { it.o("print") }.filter { it.s("command") == "project_file" }
    }

    private fun message(r: JsonObject) = buildJsonObject {
        putJsonObject("print") {
            put("command", "push_status"); put("msg", 0); put("gcode_state", "FINISH")
            putJsonObject("device") { put("nozzle", r.getValue("nozzle")); put("holder", r.getValue("holder")) }
            put("vir_slot", r.getValue("vir_slot")); put("ams", r.getValue("ams"))
        }
    }.toString()

    private suspend fun DirectPrinter.printer(model: String): Printer {
        val devices = ws(listOf(buildJsonObject { put("type", "config/device_registry/list") })).single()!!.jsonArray
        val entities = ws(listOf(buildJsonObject { put("type", "config/entity_registry/list") })).single()!!.jsonArray
        val states = mutableMapOf<String, Entity>()
        withTimeout(5_000) {
            try {
                stream(JsonObject(emptyMap())) { event ->
                    event.o("a")!!.forEach { (id, e) -> states[id] = Entity(id, e.jsonObject.s("s")!!, e.jsonObject.o("a")!!) }
                    throw Seen()
                }
            } catch (_: Seen) {}
        }
        val info = printersFrom(devices, entities).single()
        assertEquals(model, info.model)
        return Printer(info, states)
    }
    private class Seen : Exception()

    private fun file(printer: String) = Zip.write(listOf("Metadata/project_settings.config" to settings("Bambu Lab $printer").encodeToByteArray(),
        "Metadata/slice_info.config" to sliceInfo().encodeToByteArray()))

    @Test fun theSentCommandIsStudios() = runBlocking<Unit> {
        for ((model, serial, unit) in listOf(Triple("H3C", "32XTEST00000000", 32), Triple("P3C", "331TEST00000000", 33))) {
            val link = Link(message(report(unit = unit, count = if (model == "H3C") 9 else 7)))
            val direct = DirectPrinter(LanConfig("192.0.2.5", serial, "", model), true, { link })
            try {
                val p = direct.printer(model)
                assertEquals(if (model == "H3C") "AMS 3H" else "AMS 3P", p.ams.first { it.first.isRack }.first.model)
                val needs = rackJob(file(model), 1)!!
                val trays = listOf(slot(1, unit), -1, slot(2, unit))
                val plan = ready(rackPlan(p, needs, trays))
                direct.startPrint(p, "ftp:///cache/model.gcode.3mf", 1, trays, false, true, true, "textured_plate", RackStart(needs, plan.warnings))
                val sent = link.prints().single()
                val base = if (unit == 32) 28 else 37
                assertEquals("Metadata/plate_1.gcode", sent.s("param"))
                assertEquals("ftp:///cache/model.gcode.3mf", sent.s("url"))
                assertEquals("true", sent.s("use_ams"))
                assertEquals("[${base + 1},-1,${base + 2}]", sent["ams_mapping"].toString())
                assertEquals("""[{"ams_id":$unit,"slot_id":1},{"ams_id":255,"slot_id":255},{"ams_id":$unit,"slot_id":2}]""", sent["ams_mapping2"].toString())
                assertNull(sent["nozzle_mapping"])
                assertEquals("textured_plate", sent.s("bed_type"))
                assertEquals("true", sent.s("flow_cali"))
                assertEquals("false", sent.s("timelapse"))

                // What was not accepted, or a stale or missing need, sends nothing.
                for (bad in listOf<suspend () -> Unit>(
                    { direct.startPrint(p, "cache/a.3mf", 1, trays, false, true, false) },
                    { direct.startPrint(p, "cache/a.3mf", 1, listOf(slot(2, unit), -1, slot(1, unit)), false, true, false, rack = RackStart(needs)) },
                    { direct.startPrint(p, "cache/a.3mf", 1, null, false, true, false, rack = RackStart(needs)) },
                    { direct.post("/api/services/bambu_lab/print_project_file", """{"filepath":"cache/a.3mf"}""") },
                )) assertFailsWith<PrintRefused> { bad() }
                if (plan.warnings.isNotEmpty()) assertFailsWith<PrintRefused> {
                    direct.startPrint(p, "cache/a.3mf", 1, trays, false, true, false, rack = RackStart(needs))
                }
                assertEquals(1, link.prints().size)
            } finally { direct.stop() }
        }
    }

    @Test fun aReprintReadsWhatThePrintersOwnCopyNeeds() = runBlocking<Unit> {
        val bytes = file("H3C")
        val storage = object : PrinterStorage {
            override suspend fun list(dir: String) = if (dir == "/cache") listOf(FileEntry("a.gcode.3mf", bytes.size.toLong(), "", false)) else emptyList()
            override suspend fun read(path: String, offset: Long, length: Int) = bytes.copyOfRange(offset.toInt(), minOf(bytes.size, offset.toInt() + length))
            override suspend fun write(path: String, data: ByteArray, progress: (Float) -> Unit) = error("nothing is written")
        }
        val direct = DirectPrinter(LanConfig("192.0.2.5", "32XTEST00000000", "", "H3C"), true, { Link("{}") }, { storage })
        try {
            val f = CachedFile("a.gcode.3mf", "32XTEST00000000/prints/cache/a.gcode.3mf", bytes.size.toLong(), "", null)
            val there = direct.copyOnPrinter(f)!!
            assertEquals("cache/a.gcode.3mf", there.printerPath)
            assertEquals(job, direct.rackJob(there, 1))
            assertNull(direct.rackJob(there, 2))
        } finally { direct.stop() }
    }

    @Test fun aDroppedConnectionNeverHandsARackPrintToHomeAssistant() = runBlocking<Unit> {
        val sent = mutableListOf<String>()
        val handed = mutableListOf<String>()
        var needsHa = false
        fun backend(posts: MutableList<String>, direct: Boolean) = object : HaBackend by FakeHomeAssistant() {
            override suspend fun get(path: String): String = if (direct) error("the connection dropped") else ""
            override suspend fun post(path: String, body: String): String {
                if (direct && needsHa) throw ApiException(DirectPrinter.NEEDS_HA)
                posts += body
                return "[]"
            }
        }
        val both = PreferPrimaryBackend(backend(sent, true), backend(handed, false))
        val p = h3cPrinter()
        both.startPrint(p, "ftp:///cache/a.3mf", 1, listOf(slot(1)), false, true, false, rack = RackStart(job))
        val command = sent.single()
        val path = "/api/services/bambu_lab/print_project_file"
        needsHa = true
        assertFailsWith<ApiException> { both.post(path, command) }
        assertTrue(handed.isEmpty())
        needsHa = false
        // It drops between the check for the direct connection and the send.
        both.get("/api/states")
        assertFalse(both.usingPrimary)
        handed.clear()
        assertEquals(RACK_DROPPED, assertFailsWith<PrintRefused> { both.post(path, command) }.message)
        assertTrue(handed.isEmpty())
        // Another printer's print goes to Home Assistant as before.
        both.post(path, """{"filepath":"cache/a.3mf"}""")
        assertEquals(1, handed.size)
    }

    @Test fun aReconnectedPrinterIsNotPrintedOnByWhatItSaidBefore() = runBlocking<Unit> {
        var connections = 0
        var drop = kotlinx.coroutines.CompletableDeferred<Unit>()
        val sent = mutableListOf<String>()
        val first = message(report())
        val link = object : LanLink {
            override suspend fun run(onConnected: () -> Unit, onMessage: (String) -> Unit) {
                onConnected()
                // The first connection says everything; the next only that it is there.
                if (connections++ == 0) { onMessage(first); drop.await(); error("dropped") }
                onMessage("""{"print":{"command":"push_status","msg":1,"gcode_state":"FINISH"}}""")
                awaitCancellation()
            }
            override fun publish(payload: String) { sent += payload }
            override fun close() {}
        }
        val direct = DirectPrinter(LanConfig("192.0.2.5", "32XTEST00000000", "", "H3C"), true, { link })
        try {
            val p = direct.printer("H3C")
            drop.complete(Unit)
            withTimeout(10_000) { while (connections < 2 || !direct.ready) delay(20) }
            val refusal = assertFailsWith<PrintRefused> { direct.startPrint(p, "cache/a.3mf", 1, listOf(slot(1), -1, slot(2)), false, true, false, rack = RackStart(job)) }
            assertTrue("state yet" in refusal.message.orEmpty(), refusal.message)
            assertTrue(sent.none { "project_file" in it })
        } finally { direct.stop() }
    }

    @Test fun aBrokenFileIsReadInOnePass() {
        val started = kotlin.time.TimeSource.Monotonic.markNow()
        for (broken in listOf("<plate>".repeat(200_000), "<plate>" + """<metadata key="index" value="1"/>""" + "<filament ".repeat(200_000) + "</plate>",
            """<plate><metadata key="index" value="1"/><filament """ + "a".repeat(1_000_000) + "></plate>"))
            assertNull(rackJob(settings(), broken, 1))
        assertTrue(started.elapsedNow().inWholeSeconds < 20, "${started.elapsedNow()}")
    }

    @Test fun otherPrintersAreSentAsBefore() = runBlocking<Unit> {
        val link = Link("""{"print":{"command":"push_status","msg":0,"gcode_state":"FINISH"}}""")
        val direct = DirectPrinter(LanConfig("192.0.2.1", "TEST123", "", "X1C"), true, { link })
        try {
            val p = direct.printer("X1C")
            direct.startPrint(p, "cache/a.3mf", 2, listOf(1, -1, 0), false, true, false)
            val sent = link.prints().single()
            assertEquals("", sent.s("ams_mapping2"))
            assertEquals("[1,-1,0]", sent["ams_mapping"].toString())
            assertEquals("file:///sdcard/cache/a.3mf", sent.s("url"))
        } finally { direct.stop() }
    }

    @Test fun theHotendRackTakesItsFileFromTheFtpRoot() {
        for (model in listOf("H3C", "P3C")) {
            assertTrue(hasUsbStorage(model))
            assertEquals("ftp:///cache/a.3mf", projectFileUrl("cache/a.3mf", hasUsbStorage(model)))
        }
    }
}

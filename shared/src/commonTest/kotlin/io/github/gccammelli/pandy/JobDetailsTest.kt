package io.github.gccammelli.pandy

import io.github.gccammelli.pandy.ui.buildPrintShareText
import io.github.gccammelli.pandy.ui.formatFinishTime
import io.github.gccammelli.pandy.ui.loadHaExtraJobData
import io.github.gccammelli.pandy.ui.loadJobPreviewMesh
import io.github.gccammelli.pandy.ui.matchHistoryFile
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.put
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class JobDetailsTest {
    private fun entity(id: String, state: String, attrs: JsonObject = JsonObject(emptyMap())) = Entity(id, state, attrs)

    private fun testPrinter(
        status: String = "running",
        progress: Int = 50,
        remaining: Double? = 60.0,
        task: String? = "Benchy",
        gcodeFile: String? = "Metadata/plate_1.gcode",
        weight: Double? = 20.0,
        length: Double? = 6.5,
        name: String = "My P1S",
        amsActive: Boolean = true,
        extActive: Boolean = false,
        extCount: Int = 1,
    ): Printer {
        val ids = mutableMapOf(
            "sensor.print_status" to "s.status",
            "sensor.print_progress" to "s.progress",
            "sensor.remaining_time" to "s.remain",
            "sensor.subtask_name" to "s.task",
            "sensor.gcode_file" to "s.gcode",
            "sensor.printer_name" to "s.name",
            "sensor.print_weight" to "s.weight",
            "sensor.print_length" to "s.length",
        )
        val states = mutableMapOf(
            "s.status" to entity("s.status", status),
            "s.progress" to entity("s.progress", progress.toString()),
            "s.name" to entity("s.name", name),
        )
        if (remaining != null) states["s.remain"] = entity("s.remain", remaining.toString())
        if (task != null) states["s.task"] = entity("s.task", task)
        if (gcodeFile != null) states["s.gcode"] = entity("s.gcode", gcodeFile)
        if (weight != null) states["s.weight"] = entity("s.weight", weight.toString())
        if (length != null) states["s.length"] = entity("s.length", length.toString())

        val trayId = "s.ams1_tray1"
        states[trayId] = entity(
            trayId,
            "PLA Basic",
            buildJsonObject {
                put("type", "PLA")
                put("name", "PLA Basic")
                put("color", "#FF0000FF")
                put("remain", 80)
                put("active", amsActive)
            },
        )
        val extIds = (1..extCount).map { idx ->
            val id = "s.ext$idx"
            states[id] = entity(
                id,
                "PETG",
                buildJsonObject {
                    put("type", "PETG")
                    put("name", "PETG")
                    put("color", "#00FF00FF")
                    put("remain", 60)
                    put("active", extActive && idx == extCount)
                },
            )
            id
        }
        val info = PrinterInfo(
            haId = "p1",
            serial = "SERIAL-JOB-TEST",
            name = name,
            model = "P1S",
            firmware = null,
            ids = ids,
            ams = listOf(AmsInfo("ams1", 1, "AMS", emptyMap(), mapOf(1 to trayId))),
            external = extIds,
        )
        return Printer(info, states)
    }

    @Test fun slicePlateInfoExtractsExactPlateAndRefusesGuessingMultiPlateWhenNull() {
        val multiXml = """
            <config>
              <plate>
                <metadata key="index" value="1"/>
                <metadata key="weight" value="12.5"/>
                <metadata key="length" value="4200"/>
                <object identify_id="1" name="PartA"/>
              </plate>
              <plate>
                <metadata key="index" value="2"/>
                <object identify_id="2" name="PartB"/>
                <filament id="1" type="PLA" color="#FF0000" used_g="33.4" used_m="11.2"/>
                <filament id="2" type="PETG" color="#00FF00" used_g="6.6" used_m="2.3"/>
              </plate>
            </config>
        """.trimIndent()

        val p1 = slicePlateInfo(multiXml, 1)
        assertEquals(mapOf(1 to "PartA"), p1.objects)
        assertEquals(12.5, p1.weightGrams)
        assertEquals(4.2, p1.lengthMeters)

        val p2 = slicePlateInfo(multiXml, 2)
        assertEquals(mapOf(2 to "PartB"), p2.objects)
        assertEquals(40.0, p2.weightGrams)
        assertEquals(13.5, p2.lengthMeters)
        assertEquals(2, p2.filaments.size)

        // Unknown plate on multi-plate 3MF must not guess plate 1
        val unknown = slicePlateInfo(multiXml, null)
        assertTrue(unknown.objects.isEmpty())
        assertNull(unknown.weightGrams)
        assertNull(unknown.lengthMeters)

        // Single-plate 3MF with plate=null resolves cleanly; malformed metadata/objects/filaments are tolerated
        val singleXml = """<config><plate><metadata key="index" value="1"/><metadata value="orphan"/><metadata key="empty"/><object identify_id="9" name="Solo"/><object name="NoId"/><filament id="1" type="PLA"/></plate></config>"""
        val single = slicePlateInfo(singleXml, null)
        assertEquals(mapOf(9 to "Solo"), single.objects)
        assertNull(single.weightGrams)
        assertNull(single.lengthMeters)
        assertEquals(mapOf(9 to "Solo"), sliceObjects(singleXml, 1))
        assertEquals(SlicePlateInfo(), slicePlateInfo("<config/>", 1))
    }

    @Test fun matchHistoryFileIsStrictAndNeverMatchesBlankTask() {
        val history = listOf(
            CachedFile("Big_Benchy_Remix.gcode.3mf", "cache/Big_Benchy_Remix.gcode.3mf", 1024, "2026-12-01T10:00", null),
            CachedFile("Benchy.gcode.3mf", "cache/Benchy.gcode.3mf", 2048, "2026-12-02T10:00", null),
            CachedFile("Phone Stand.3mf", "cache/Phone Stand.3mf", 4096, "2026-12-03T10:00", null),
        )
        // Blank task and generic plate gcode must never match the first file
        assertNull(matchHistoryFile(history, null, null))
        assertNull(matchHistoryFile(history, "   ", "Metadata/plate_1.gcode"))

        // Partial substring must not fuzzy-match "Big Benchy Remix"
        assertNull(matchHistoryFile(history, "Big Benchy", null))

        // Exact normalized match works across underscores, extensions, and case
        assertEquals("cache/Benchy.gcode.3mf", matchHistoryFile(history, "benchy", null)?.path)
        assertEquals("cache/Phone Stand.3mf", matchHistoryFile(history, "phone_stand.3mf", null)?.path)

        // Falls back to non-plate gcode filename when task is blank
        assertEquals("cache/Benchy.gcode.3mf", matchHistoryFile(history, "", "/cache/Benchy.gcode.3mf")?.path)
    }

    @Test fun activeSpoolAndActivePlateResolveAmsExternalAndFilenames() {
        val amsP = testPrinter(gcodeFile = "Metadata/plate_3.gcode", amsActive = true)
        assertEquals("A1", amsP.activeSpool()?.first)
        assertEquals(3, amsP.activePlate())

        val extP = testPrinter(task = "Model Plate 2", gcodeFile = null, amsActive = false, extActive = true, extCount = 1)
        assertEquals("Ext", extP.activeSpool()?.first)
        assertEquals(2, extP.activePlate())

        val dualExtP = testPrinter(task = "PlainName", gcodeFile = null, amsActive = false, extActive = true, extCount = 2)
        assertEquals("Ext 2", dualExtP.activeSpool()?.first)
        assertNull(dualExtP.activePlate())

        val noneP = testPrinter(amsActive = false, extActive = false)
        assertNull(noneP.activeSpool())
    }

    @Test fun buildPrintShareTextAndFormatFinishTimeCoverActiveAndFinishedStates() {
        assertNull(formatFinishTime(null))
        assertNull(formatFinishTime(0.0))
        assertNull(formatFinishTime(-10.0))
        val clock = formatFinishTime(45.0)
        assertNotNull(clock)
        assertTrue(Regex("""\d{2}:\d{2}""").matches(clock))

        val runningText = buildPrintShareText(testPrinter(status = "running", progress = 50, remaining = 45.0, weight = 20.0, length = 6.5))
        assertTrue(runningText.contains("Print on My P1S: Benchy"))
        assertTrue(runningText.contains("Progress: 50%"))
        assertTrue(runningText.contains("Est. Finish:"))
        assertTrue(runningText.contains("Weight: 10.0 g / 20.0 g"))
        assertTrue(runningText.contains("Length: 6.5 m"))

        val finishedText = buildPrintShareText(testPrinter(status = "finish", progress = 100, remaining = 0.0, task = null, name = "", weight = null, length = null))
        assertTrue(finishedText.contains("Print on P1S: 3D Print"))
        assertTrue(finishedText.contains("Status: Completed successfully"))

        // Printing with unknown remaining time and zero weight/length; idle state
        val noRemainText = buildPrintShareText(testPrinter(status = "running", progress = 10, remaining = null, weight = 0.0, length = 0.0))
        assertTrue(noRemainText.contains("Progress: 10%"))
        assertTrue(!noRemainText.contains("Est. Finish"))
        val idleText = buildPrintShareText(testPrinter(status = "idle", weight = null, length = null))
        assertTrue(!idleText.contains("Completed"))

        // printWeight / printLength fallback sensors (sensor.weight, sensor.length, printable_objects attrs)
        val fallbackInfo = PrinterInfo(
            "p2", "SN-FALLBACK", "Fallback", "P1S", null,
            mapOf("sensor.weight" to "s.w", "sensor.length" to "s.l", "sensor.printable_objects" to "s.obj"),
            emptyList(), emptyList(),
        )
        val fromAltSensors = Printer(fallbackInfo, mapOf("s.w" to entity("s.w", "15.0"), "s.l" to entity("s.l", "5.0")))
        assertEquals(15.0, fromAltSensors.printWeight)
        assertEquals(5.0, fromAltSensors.printLength)
        val fromObjAttrs = Printer(
            fallbackInfo,
            mapOf(
                "s.w" to entity("s.w", "0"),
                "s.l" to entity("s.l", "0"),
                "s.obj" to entity("s.obj", "1", buildJsonObject { put("weight_g", "9.5"); put("length_m", "3.2") }),
            ),
        )
        assertEquals(9.5, fromObjAttrs.printWeight)
        assertEquals(3.2, fromObjAttrs.printLength)
    }

    @Test fun lanEntitiesEmitsSliceWeightAndLengthFromLanJob() {
        val cfg = LanConfig("192.0.2.9", "SN123", "code", "P1S")
        val report = json.parseToJsonElement("""{"print":{"gcode_state":"RUNNING","subtask_name":"Cube","gcode_file":"Metadata/plate_1.gcode"}}""").jsonObject
        val job = LanJob("Cube|Metadata/plate_1.gcode", byteArrayOf(1), null, mapOf(1 to "Cube"), null, weightGrams = 18.4, lengthMeters = 6.1, path = "/cache/Cube.3mf", size = 512)
        val entities = lanEntities(cfg, report, online = true, job = job).associate { it.first.key to it.second }
        assertEquals("18.4", entities["print_weight"]?.state)
        assertEquals("6.1", entities["print_length"]?.state)
        assertEquals("18.4", entities["printable_objects"]?.attrs?.s("weight_g"))
        assertEquals("6.1", entities["printable_objects"]?.attrs?.s("length_m"))
    }

    @Test fun readPreviewMeshReadsComponentAndInlineModelsViaRandomAccess() = runBlocking {
        val componentRoot = """
            <model>
              <resources>
                <object id="2" type="model">
                  <components><component p:path="/3D/Objects/part.model" objectid="1" transform="1 0 0 0 1 0 0 0 1 0 0 0"/></components>
                </object>
              </resources>
              <build><item objectid="2"/></build>
            </model>
        """.trimIndent()
        val partModel = """
            <model><resources><object id="1"><mesh>
              <vertices><vertex x="0" y="0" z="0"/><vertex x="10" y="0" z="0"/><vertex x="0" y="10" z="0"/></vertices>
              <triangles><triangle v1="0" v2="1" v3="2"/></triangles>
            </mesh></object></resources></model>
        """.trimIndent()
        val settings = """<config><plate><metadata key="plater_id" value="2"/><model_instance><metadata key="object_id" value="2"/></model_instance></plate></config>"""
        val archive = storedZip(
            "3D/3dmodel.model" to componentRoot.encodeToByteArray(),
            "3D/Objects/part.model" to partModel.encodeToByteArray(),
            "Metadata/model_settings.config" to settings.encodeToByteArray(),
        )
        val mesh = readPreviewMesh(archive.size.toLong(), plate = 2) { o, l ->
            archive.copyOfRange(o.toInt(), (o.toInt() + l).coerceAtMost(archive.size))
        }
        assertNotNull(mesh)
        assertEquals(1, mesh.triangles.size)

        // With several plates, an unknown or missing plate number shows no model rather than another plate's.
        assertEquals(mesh, pickPlateMesh(mapOf(1 to mesh, 2 to mesh), 2, 2))
        assertNull(pickPlateMesh(mapOf(1 to mesh, 2 to mesh), null, 2))
        assertNull(pickPlateMesh(mapOf(1 to mesh, 2 to mesh), 99, 2))
        // Also when only one of the plates has anything to draw: it is still another plate's model.
        assertNull(pickPlateMesh(mapOf(1 to mesh), 2, 2))
        assertNull(pickPlateMesh(mapOf(1 to mesh), null, 2))
        assertEquals(mesh, pickPlateMesh(mapOf(1 to mesh), 99, 1))
        assertEquals(mesh, pickPlateMesh(mapOf(1 to mesh), null, 0))
        assertNull(pickPlateMesh(emptyMap(), 1, 1))
        assertEquals(mesh, readPreviewMesh(archive, 2))
        // A file with one plate is that plate, whatever number is asked for; a missing component path is skipped cleanly
        val fallbackMesh = readPreviewMesh(archive.size.toLong(), plate = null) { o, l ->
            archive.copyOfRange(o.toInt(), (o.toInt() + l).coerceAtMost(archive.size))
        }
        assertNotNull(fallbackMesh)
        val wrongPlateMesh = readPreviewMesh(archive.size.toLong(), plate = 99) { o, l ->
            archive.copyOfRange(o.toInt(), (o.toInt() + l).coerceAtMost(archive.size))
        }
        assertNotNull(wrongPlateMesh)
        val missingCompArchive = storedZip("3D/3dmodel.model" to componentRoot.encodeToByteArray())
        assertNull(readPreviewMesh(missingCompArchive.size.toLong(), plate = 1) { o, l ->
            missingCompArchive.copyOfRange(o.toInt(), (o.toInt() + l).coerceAtMost(missingCompArchive.size))
        })

        val noModel = storedZip("Metadata/plate_1.png" to byteArrayOf(1, 2, 3))
        assertNull(readPreviewMesh(noModel.size.toLong(), plate = 1) { o, l ->
            noModel.copyOfRange(o.toInt(), (o.toInt() + l).coerceAtMost(noModel.size))
        })
    }

    @Test fun loadHaExtraJobDataAndLoadJobPreviewMeshCoverSizeGuardErrorsAndFallbacks() = runBlocking<Unit> {
        val model = """<model><resources><object id="1"><mesh><vertices><vertex x="0" y="0" z="0"/><vertex x="5" y="0" z="0"/><vertex x="0" y="5" z="0"/></vertices><triangles><triangle v1="0" v2="1" v3="2"/></triangles></mesh></object></resources><build><item objectid="1"/></build></model>"""
        val zip3mf = storedZip("3D/3dmodel.model" to model.encodeToByteArray())
        fun fakeHa(
            historyJson: String,
            sliceXml: String? = null,
            fileBytes: ByteArray? = zip3mf,
            throwHistory: Boolean = false,
            throwBytes: Boolean = false,
        ) = object : HaBackend {
            override val base = "http://ha.local"
            override suspend fun get(path: String): String = when {
                path.contains("print_history") -> if (throwHistory) error("offline") else historyJson
                path.endsWith(".slice_info.config") -> sliceXml ?: error("missing")
                else -> "{}"
            }
            override suspend fun post(path: String, body: String) = "[]"
            override suspend fun bytes(path: String): ByteArray = if (throwBytes) error("io") else fileBytes!!
            override suspend fun ws(commands: List<JsonObject>) = emptyList<JsonElement?>()
            override suspend fun stream(subscribe: JsonObject, onEvent: (JsonObject) -> Unit) = Unit
        }
        val p = testPrinter(task = "Benchy", gcodeFile = "Metadata/plate_1.gcode")

        // 1. History error -> loaded empty
        val errData = loadHaExtraJobData(fakeHa("", throwHistory = true), p)
        assertTrue(errData.loaded)
        assertNull(errData.modelPath)

        // 2. Zero-sized and oversized files (> 16 MiB) -> modelPath is null BEFORE downloading, missing sliceXml tolerated
        val zeroHist = """{"files":[{"filename":"Benchy.3mf","path":"SN/Benchy.3mf","size":0,"modified":"2026-12-01T10:00"}]}"""
        assertNull(loadHaExtraJobData(fakeHa(zeroHist, sliceXml = null), p).modelPath)
        val bigHist = """{"files":[{"filename":"Benchy.3mf","path":"SN/Benchy.3mf","size":${MAX_PREVIEW_3MF_BYTES + 1},"modified":"2026-12-01T10:00"}]}"""
        val bigData = loadHaExtraJobData(fakeHa(bigHist, sliceXml = null), p)
        assertNull(bigData.modelPath)
        assertNull(bigData.weightGrams)

        // 3. Valid file + slice XML -> populates cover, modelPath, weight, length
        val okHist = """{"files":[{"filename":"Benchy.3mf","path":"SN/Benchy.3mf","size":${zip3mf.size},"modified":"2026-12-01T10:00","thumbnail_path":"SN/Benchy.png"}]}"""
        val okSlice = """<config><plate><metadata key="index" value="1"/><metadata key="weight" value="18.0"/><metadata key="length" value="6000"/></plate></config>"""
        val okData = loadHaExtraJobData(fakeHa(okHist, sliceXml = okSlice), p)
        assertEquals("SN/Benchy.3mf", okData.modelPath)
        assertEquals(18.0, okData.weightGrams)
        assertEquals(6.0, okData.lengthMeters)
        assertNotNull(okData.coverUrl)

        // 4. loadJobPreviewMesh: null extras/path, throwing bytes, valid bytes with plate / null plate / missing plate
        assertNull(loadJobPreviewMesh(null, null, null, 1))
        assertNull(loadJobPreviewMesh(null, fakeHa(okHist), null, 1))
        assertNull(loadJobPreviewMesh(null, fakeHa(okHist, throwBytes = true), "SN/Benchy.3mf", 1))
        assertNotNull(loadJobPreviewMesh(null, fakeHa(okHist), "SN/Benchy.3mf", 1))
        assertNotNull(loadJobPreviewMesh(null, fakeHa(okHist), "SN/Benchy.3mf", null))
        assertNotNull(loadJobPreviewMesh(null, fakeHa(okHist), "SN/Benchy.3mf", 99))
    }

    /** Builds a minimal uncompressed ZIP archive in commonTest without JVM-only zip APIs. */
    private fun storedZip(vararg entries: Pair<String, ByteArray>): ByteArray {
        val out = mutableListOf<Byte>()
        val central = mutableListOf<Byte>()
        fun MutableList<Byte>.u16(v: Int) { add((v and 0xFF).toByte()); add(((v ushr 8) and 0xFF).toByte()) }
        fun MutableList<Byte>.u32(v: Long) { u16((v and 0xFFFF).toInt()); u16(((v ushr 16) and 0xFFFF).toInt()) }
        for ((name, data) in entries) {
            val nameBytes = name.encodeToByteArray()
            val offset = out.size.toLong()
            out.u32(0x04034b50L); out.u16(20); out.u16(0); out.u16(0); out.u16(0); out.u16(0)
            out.u32(0); out.u32(data.size.toLong()); out.u32(data.size.toLong()); out.u16(nameBytes.size); out.u16(0)
            out.addAll(nameBytes.toList()); out.addAll(data.toList())
            central.u32(0x02014b50L); central.u16(20); central.u16(20); central.u16(0); central.u16(0); central.u16(0); central.u16(0)
            central.u32(0); central.u32(data.size.toLong()); central.u32(data.size.toLong()); central.u16(nameBytes.size); central.u16(0); central.u16(0)
            central.u16(0); central.u16(0); central.u32(0); central.u32(offset)
            central.addAll(nameBytes.toList())
        }
        val cdOffset = out.size.toLong()
        out.addAll(central)
        out.u32(0x06054b50L); out.u16(0); out.u16(0); out.u16(entries.size); out.u16(entries.size)
        out.u32(central.size.toLong()); out.u32(cdOffset); out.u16(0)
        return out.toByteArray()
    }
}

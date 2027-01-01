package io.github.gccammelli.pandy

import io.ktor.client.HttpClient
import io.ktor.client.engine.mock.*
import io.ktor.http.*
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.*
import kotlin.test.*

/** A sliced file with a harmless [plate]. */
internal fun slicedFile(plate: Int = 1, gcode: String = "G28\nG1 Z5 F5000\n") =
    io.github.gccammelli.pandy.studio.io.Zip.write(listOf("Metadata/plate_$plate.gcode" to (io.github.gccammelli.pandy.studio.slicer.Plates.HEADER + gcode).encodeToByteArray()))

/** [file] whose directory says that its first entry is far larger than Pandy checks. */
internal fun tooLarge(file: ByteArray) = file.copyOf().also { f ->
    val directory = (f.size - 22 downTo 0).last { f[it] == 'P'.code.toByte() && f[it + 1] == 'K'.code.toByte() && f[it + 2] == 1.toByte() && f[it + 3] == 2.toByte() }
    f[directory + 27] = 0x7f
}

class SlicerClientTest {
    private val printer = LanConfig("192.0.2.1", "TEST123", "private-code", "X1C")
    private class Storage : PrinterStorage {
        var written: Pair<String, ByteArray>? = null
        override suspend fun list(dir: String) = emptyList<FileEntry>()
        override suspend fun read(path: String, offset: Long, length: Int) = byteArrayOf()
        override suspend fun write(path: String, data: ByteArray, progress: (Float) -> Unit) { written = path to data }
    }
    private class Supervisor(override val base: String) : HaBackend {
        override suspend fun get(path: String) = error("unused")
        override suspend fun post(path: String, body: String) = error("unused")
        override suspend fun bytes(path: String) = error("unused")
        override suspend fun stream(subscribe: JsonObject, onEvent: (JsonObject) -> Unit) = error("unused")
        override suspend fun ws(commands: List<JsonObject>): List<JsonElement?> = commands.map { c -> json.parseToJsonElement(when(c.s("endpoint")) {
            "/addons" -> """{"addons":[{"slug":"pandy_slicer"}]}"""
            "/addons/pandy_slicer/info" -> """{"state":"started","ingress_entry":"/ingress/slicer"}"""
            "/ingress/session" -> """{"session":"session-cookie"}"""
            else -> error("unexpected request")
        }) }
    }
    private val info = """{"plates":[{"index":2,"seconds":123,"grams":4.5,"filaments":[{"type":"PLA","grams":4.5}]}]}"""

    private val withOrca = """{"ok":true,"version":"9","plain_plates":true,"engines":[{"id":"bambu","name":"Bambu Studio","version":"9"},{"id":"orca","name":"OrcaSlicer","version":"2.5.5"},{"name":"no id"},7]}"""

    @Test fun healthListsTheEnginesAndAnOlderSlicerListsNone() = runTest {
        val unfixed = withOrca.replace(""","plain_plates":true""", "") // Pandy Slicer 1.8.0
        for ((body, offers) in listOf(withOrca to true, """{"ok":true,"version":"9"}""" to false, unfixed to false)) {
            HttpClient(MockEngine { respond(body) }).use { http ->
                val health = SlicerClient("slicer.local", null, http = http).info()
                assertEquals("9", health.version); assertEquals(offers, health.offersOrca)
                assertEquals(if (offers) listOf("bambu", "orca") else emptyList(), health.engines.map { it.id })
            }
        }
    }

    @Test fun anEngineListedWithoutItsNameOrVersionIsStillOffered() = runTest {
        HttpClient(MockEngine { respond("""{"version":"9","plain_plates":true,"engines":[{"id":"orca"}]}""") }).use { http ->
            val orca = SlicerClient("slicer.local", null, http = http).info().orca!!
            assertEquals("OrcaSlicer" to "?", orca.name to orca.version)
        }
    }

    @Test fun anOrcaFileWithoutAnyResultNeverReachesThePrinter() = runTest {
        val storage = Storage()
        HttpClient(MockEngine { request ->
            if (request.url.encodedPath == "/health") respond(withOrca) else respond(slicedFile())
        }).use { http ->
            val client = SlicerClient("slicer.local", null, http = http, storageFactory = { storage })
            assertFailsWith<ApiException> { client.sliceAndUpload(byteArrayOf(9), 1, "m.3mf", printer, engine = "orca") }
            assertNull(storage.written)
        }
    }

    @Test fun theSlicerCheckNamesBothSlicers() {
        assertEquals("Connected: Bambu Studio 2.9 and OrcaSlicer 2.5.5", slicerConnected(false, "2.9", "2.5.5"))
        assertEquals("Connected through the Home Assistant add-on: Bambu Studio 2.9 and OrcaSlicer 2.5.5", slicerConnected(true, "2.9", "2.5.5"))
    }

    @Test fun bambuStudioSendsNoEngineAndAsksNothingFirst() = runTest {
        HttpClient(MockEngine { request ->
            assertEquals("/slice", request.url.encodedPath); assertNull(request.url.parameters["engine"])
            respond(slicedFile(), headers = headersOf("Content-Disposition" to listOf("attachment; filename=\"r.gcode.3mf\"")))
        }).use { http ->
            SlicerClient("slicer.local", null, http = http, storageFactory = { Storage() }).sliceAndUpload(byteArrayOf(9), 1, "m.3mf", printer)
        }
    }

    @Test fun orcaSlicesOnlyWhenTheSlicerOffersItAndSaysItDid() = runTest {
        // What /health says, what the result names, and whether the file may reach the printer.
        for ((health, result, ok) in listOf(
            Triple(withOrca, """{"engine":"orca","plates":[]}""", true),
            Triple(withOrca, """{"engine":"bambu","plates":[]}""", false),
            Triple(withOrca, """{"plates":[]}""", false),
            Triple("""{"ok":true,"version":"9"}""", """{"engine":"orca","plates":[]}""", false),
        )) {
            val storage = Storage()
            var sliced = 0
            HttpClient(MockEngine { request ->
                if (request.url.encodedPath == "/health") return@MockEngine respond(health)
                sliced++; assertEquals("orca", request.url.parameters["engine"])
                respond(slicedFile(), headers = headersOf("Content-Disposition" to listOf("attachment; filename=\"r.gcode.3mf\""), "X-Pandy-Result" to listOf(result)))
            }).use { http ->
                val client = SlicerClient("slicer.local", null, http = http, storageFactory = { storage })
                suspend fun slice() = client.sliceAndUpload(byteArrayOf(9), 1, "m.3mf", printer, engine = "orca")
                if (ok) slice() else assertFailsWith<ApiException> { slice() }
                assertEquals(ok, storage.written != null)
                assertEquals(if ("engines" in health) 1 else 0, sliced) // never sliced by a slicer without OrcaSlicer
            }
        }
    }

    @Test fun orcaThroughIngressRefusesAReplyThatDoesNotNameIt() = runTest {
        for (named in listOf(true, false)) {
            HttpClient(MockEngine { request ->
                if (request.url.encodedPath.endsWith("/health")) respond(withOrca)
                else respond("""{"path":"cache/r.gcode.3mf","plates":[]${if (named) ""","engine":"orca"""" else ""}}""")
            }).use { http ->
                val client = SlicerClient(null, null, Supervisor("https://ha.example"), http)
                suspend fun slice() = client.sliceAndUpload(byteArrayOf(9), 1, "m.3mf", printer, engine = "orca")
                if (named) assertEquals("cache/r.gcode.3mf", slice().first) else assertFailsWith<ApiException> { slice() }
            }
        }
    }

    @Test fun theHotendRackIsNeverSlicedWithOrcaSlicer() = runTest {
        // Also when the Docker or add-on slicer offers it: it has no H3C or P3C profiles.
        for (model in listOf("H3C", "P3C")) for (client in listOf<(HttpClient) -> SlicerClient>(
            { SlicerClient("slicer.local", null, http = it, storageFactory = { error("Unexpected upload") }) },
            { SlicerClient(null, null, Supervisor("https://ha.example"), it, { error("Unexpected upload") }) })) {
            HttpClient(MockEngine { error("Unexpected slicer request") }).use { http ->
                val error = assertFailsWith<ApiException> { client(http).sliceAndUpload(byteArrayOf(9), 1, "m.3mf", printer.copy(model = model), engine = "orca") }
                assertTrue("OrcaSlicer has no profiles" in error.message.orEmpty(), error.message)
            }
        }
    }

    @Test fun theHotendRacksFileComesBackToBeReadEvenThroughSecureIngress() = runTest {
        val storage = Storage()
        HttpClient(MockEngine { request ->
            assertNull(request.url.parameters["upload"]); assertNull(request.headers["X-Printer-Code"])
            respond(slicedFile(2), headers = headersOf("Content-Disposition", "attachment; filename=\"r.gcode.3mf\""))
        }).use { http ->
            val client = SlicerClient(null, null, Supervisor("https://ha.example"), http, { storage })
            var asked = 0
            val (path) = client.sliceAndUpload(byteArrayOf(9), 2, "a.3mf", printer.copy(model = "H3C"), onRackJob = { assertNull(it); asked++ })
            assertEquals("ftp:///cache/r.gcode.3mf", path)
            assertEquals(1, asked) // a file that doesn't say what it needs is refused at the print
        }
    }

    @Test fun directSlicerNeverReceivesPrinterCredentialsAndUploadsLocally() = runTest {
        val storage = Storage()
        HttpClient(MockEngine { request ->
            assertEquals("Bearer slicer-token", request.headers[HttpHeaders.Authorization])
            assertNull(request.headers["X-Printer-Code"]); assertNull(request.headers["X-Printer-Ip"])
            assertEquals("a model.3mf", request.url.parameters["name"])
            assertEquals("2", request.url.parameters["plate"])
            assertEquals("auto", request.url.parameters["bed_type"])
            respond(slicedFile(2), headers = headersOf(
                "Content-Disposition" to listOf("attachment; filename=\"result.gcode.3mf\""), "X-Pandy-Result" to listOf(info)))
        }).use { http ->
            val client = SlicerClient("slicer.local", "slicer-token", http = http, storageFactory = { storage })
            val (path,plate) = client.sliceAndUpload(byteArrayOf(9),2,"a model.3mf",printer, "X1C")
            assertEquals("cache/result.gcode.3mf",path)
            assertEquals(123,plate!!.seconds); assertEquals(4.5,plate.grams); assertEquals("PLA",plate.filaments.single()["type"])
            assertEquals("/cache/result.gcode.3mf",storage.written!!.first); assertContentEquals(slicedFile(2),storage.written!!.second)
        }
    }

    @Test fun aPlainModelsFilamentTypeAndColourReachTheSlicerOnlyWhenChosen() = runTest {
        val seen = mutableListOf<io.ktor.http.Parameters>()
        HttpClient(MockEngine { request ->
            seen += request.url.parameters
            respond(slicedFile(), headers = headersOf("Content-Disposition" to listOf("attachment; filename=\"r.gcode.3mf\"")))
        }).use { http ->
            val client = SlicerClient("slicer.local", null, http = http, storageFactory = { Storage() })
            client.sliceAndUpload(byteArrayOf(9), 1, "m.stl", printer, "X1C", "textured_plate", "PETG", "#D32F2F")
            client.sliceAndUpload(byteArrayOf(9), 1, "m.3mf", printer, "X1C", "auto", " ", null)
        }
        assertEquals("PETG", seen[0]["filament_type"]); assertEquals("#D32F2F", seen[0]["filament_color"]); assertEquals("textured_plate", seen[0]["bed_type"])
        assertNull(seen[1]["filament_type"]); assertNull(seen[1]["filament_color"])
    }

    @Test fun onlyHttpsHomeAssistantIngressCanReceivePrinterCredentials() = runTest {
        for (secure in listOf(true,false)) {
            val storage = Storage()
            HttpClient(MockEngine { request ->
                assertEquals("ingress_session=session-cookie", request.headers[HttpHeaders.Cookie])
                assertNull(request.headers[HttpHeaders.Authorization])
                assertEquals(if(secure) "private-code" else null, request.headers["X-Printer-Code"])
                if(secure) {
                    assertEquals("1",request.url.parameters["upload"])
                    respond("""{"path":"cache/remote.3mf",${info.drop(1)}""")
                } else respond(slicedFile(2))
            }).use { http ->
                val client = SlicerClient(null,null,Supervisor(if(secure) "https://ha.example" else "http://ha.example"),http, { storage })
                val result = client.sliceAndUpload(byteArrayOf(9),2,"model.3mf",printer)
                if(secure) { assertEquals("cache/remote.3mf",result.first); assertNull(storage.written) }
                else { assertEquals("cache/model.gcode.3mf",result.first); assertNotNull(storage.written) }
            }
        }
    }

    @Test fun theSlicersWarningsAreReturnedOnBothRoutesEvenWithoutPlateDetails() = runTest {
        val said = """"warnings":["It seems object a has floating regions."]}"""
        for (warned in listOf(info.dropLast(1) + "," + said, """{"plates":[],$said""")) HttpClient(MockEngine { request ->
            if (request.url.parameters["upload"] == "1") respond("""{"path":"cache/remote.3mf",${warned.drop(1)}""")
            else respond(slicedFile(), headers = headersOf("X-Pandy-Result", warned))
        }).use { http ->
            for (client in listOf(SlicerClient("slicer.local", null, http = http, storageFactory = { Storage() }), SlicerClient(null, null, Supervisor("https://ha.example"), http)))
                assertEquals(listOf("It seems object a has floating regions."), client.sliceAndUpload(byteArrayOf(9), 1, "m.3mf", printer).third)
        }
    }

    @Test fun aSlicedFileIsCheckedBeforeItGoesToThePrinter() = runTest {
        suspend fun upload(file: ByteArray): Pair<Result<List<String>>, Boolean> {
            val storage = Storage()
            return HttpClient(MockEngine { respond(file) }).use { http ->
                runCatching { SlicerClient("slicer.local", null, http = http, storageFactory = { storage }).sliceAndUpload(byteArrayOf(9), 1, "m.3mf", printer).third } to (storage.written != null)
            }
        }
        assertEquals(Result.success(emptyList<String>()) to true, upload(slicedFile()))
        // Another plate, an empty one, or no 3MF at all: there is nothing to print.
        for (file in listOf(slicedFile(2), io.github.gccammelli.pandy.studio.io.Zip.write(listOf("Metadata/plate_1.gcode" to byteArrayOf())), byteArrayOf(1, 2, 3))) {
            val (result, sent) = upload(file)
            assertEquals("The slicer returned a file without the selected sliced plate.", result.exceptionOrNull()?.message); assertFalse(sent)
        }
        val (harmful, sent) = upload(slicedFile(gcode = "G28\nM104 S400\n"))
        assertTrue("M104 S400" in harmful.exceptionOrNull()?.message.orEmpty(), "$harmful"); assertFalse(sent)
        // The plate the person picked is the one that prints, so that one is checked, whatever the server calls it.
        val both = io.github.gccammelli.pandy.studio.io.Zip.write(listOf(1 to "G28\n", 2 to "G28\nM104 S400\n").map { (n, g) -> "Metadata/plate_$n.gcode" to (io.github.gccammelli.pandy.studio.slicer.Plates.HEADER + g).encodeToByteArray() })
        HttpClient(MockEngine { respond(both, headers = headersOf("X-Pandy-Result", """{"plates":[{"index":1}]}""")) }).use { http ->
            val client = SlicerClient("slicer.local", null, http = http, storageFactory = { error("nothing is sent") })
            assertTrue("M104 S400" in assertFailsWith<ApiException> { client.sliceAndUpload(byteArrayOf(9), 2, "m.3mf", printer) }.message.orEmpty())
        }
        // An object that prints into the prime tower; another plate's list says nothing about this one.
        fun listed(plate: Int) = io.github.gccammelli.pandy.studio.io.Zip.write(listOf("Metadata/plate_1.gcode" to (io.github.gccammelli.pandy.studio.slicer.Plates.HEADER + "G28\nG90\nM83\n; CHANGE_LAYER\nG1 Z0.2\n; FEATURE: Prime tower\nG1 X18 Y226\nG1 X48 E1\n; FEATURE: Outer wall\nG1 X29\nG1 X35 E1\n").encodeToByteArray(),
            "Metadata/plate_$plate.json" to """{"bbox_objects":[{"id":1,"name":"a","bbox":[29,223,35,229]},{"id":1000,"name":"wipe_tower","bbox":[15,220,50,246]}]}""".encodeToByteArray()))
        val (hidden, went) = upload(listed(1))
        assertTrue("printer safety check. \"a\" stands where the prime tower prints" in hidden.exceptionOrNull()?.message.orEmpty(), "$hidden"); assertFalse(went)
        assertEquals(Result.success(emptyList<String>()) to true, upload(listed(2)))
        // Of a project's plates, each is compared with its own list and tower: here plate 2 prints into its tower, plate 1 beside its own.
        val project = io.github.gccammelli.pandy.studio.io.Zip.write(listOf(1 to 100, 2 to 29).flatMap { (n, x) -> listOf(
            "Metadata/plate_$n.gcode" to (io.github.gccammelli.pandy.studio.slicer.Plates.HEADER + "G28\nG90\nM83\n; CHANGE_LAYER\nG1 Z0.2\n; FEATURE: Prime tower\nG1 X18 Y${220 + n}\nG1 X48 E1\n; FEATURE: Outer wall\nG1 X$x\nG1 X${x + 6} E1\n").encodeToByteArray(),
            "Metadata/plate_$n.json" to """{"bbox_objects":[{"id":1000,"name":"wipe_tower","bbox":[15,${219 + n},50,246]}]}""".encodeToByteArray()) })
        assertTrue(checkSliced(project, 1))
        assertTrue("prime tower prints: X 15 to 50 mm, Y 221 to 246 mm" in assertFailsWith<ApiException> { checkSliced(project, 2) }.message.orEmpty())
        // A list that can't be unpacked is refused: here its first block is of a kind that doesn't exist.
        fun ByteArray.damaged(name: String) = copyOf().also { f ->
            val start = f.indices.first { it + name.length <= f.size && f.decodeToString(it, it + name.length) == name }
            f[start + name.length] = 7
        }
        assertTrue("list of objects can't be read" in upload(listed(1).damaged("Metadata/plate_1.json")).first.exceptionOrNull()?.message.orEmpty())
        // What else is in the file doesn't matter, however large: here a picture that says it unpacks to 2 GB.
        val picture = "Metadata/plate_1.png" to byteArrayOf(1, 2, 3)
        assertTrue(checkSliced(tooLarge(io.github.gccammelli.pandy.studio.io.Zip.write(listOf(picture) + io.github.gccammelli.pandy.studio.io.Zip.read(project).toList())), 1))
        assertTrue(checkSliced(tooLarge(io.github.gccammelli.pandy.studio.io.Zip.write(listOf(picture) + io.github.gccammelli.pandy.studio.io.Zip.read(slicedFile()).toList())), 1), "a file without a list")
        // Nor is a list or are settings unpacked that are far larger than any slicer writes: they could fill the memory.
        fun padded(name: String, text: String) = io.github.gccammelli.pandy.studio.io.Zip.write(io.github.gccammelli.pandy.studio.io.Zip.read(project).filterKeys { it != name }.toList() + (name to (text + " ".repeat(9_000_000)).encodeToByteArray()))
        assertTrue("list of objects can't be read" in assertFailsWith<ApiException> { checkSliced(padded("Metadata/plate_1.json", """{"bbox_objects":[]}"""), 1) }.message.orEmpty())
        assertTrue(checkSliced(padded("Metadata/project_settings.config", """{"printable_area":["0x0","9x0","9x9","0x9"]}"""), 1))
        // The plate the file was sliced for ends before the tower does. Settings that can't be unpacked don't say.
        val narrow = io.github.gccammelli.pandy.studio.io.Zip.write(io.github.gccammelli.pandy.studio.io.Zip.read(project).toList() + ("Metadata/project_settings.config" to """{"printable_area":["0x0","256x0","256x240","0x240"]}""".encodeToByteArray()))
        assertTrue("past the edge of the plate" in assertFailsWith<ApiException> { checkSliced(narrow, 1) }.message.orEmpty())
        assertTrue(checkSliced(narrow.damaged("Metadata/project_settings.config"), 1))
        // Too large to check: sent, and the person is asked before it prints. Only the directory says how large it is.
        val large = tooLarge(slicedFile())
        assertEquals(Result.success(listOf(SLICED_UNCHECKED)) to true, upload(large))
        assertFalse(checkSliced(large, 1))
    }

    @Test fun healthAndSliceFailuresRemainExplicit() = runTest {
        for ((status,body) in listOf(200 to """{"version":"2.0"}""",401 to "{}",500 to "not json",200 to "not json")) {
            HttpClient(MockEngine { respond(body,HttpStatusCode.fromValue(status)) }).use { http ->
                val client = SlicerClient("slicer.local:8737","token",http=http)
                if(status==200 && body.startsWith("{")) assertEquals("2.0",client.health())
                else assertFailsWith<ApiException> { client.health() }
            }
        }
        for ((status,body) in listOf(500 to """{"error":"Slice failed"}""",503 to "unavailable")) {
            HttpClient(MockEngine { respond(body,HttpStatusCode.fromValue(status)) }).use { http ->
                val client = SlicerClient("slicer.local",null,http=http)
                assertFailsWith<ApiException> { client.sliceAndUpload(byteArrayOf(1),1,"m.3mf",printer) }
            }
        }
    }

    @Test fun normalizesAddressesAndPrefersAnExplicitSlicerOverIngress() = runTest {
        for ((address, expected) in listOf(
            " slicer.local/ " to "http://slicer.local:8737",
            "https://slicer.example/" to "https://slicer.example:8737",
            "http://slicer.local:9000/" to "http://slicer.local:9000")) {
            HttpClient(MockEngine { request ->
                assertEquals("$expected/health", request.url.toString())
                assertNull(request.headers[HttpHeaders.Authorization])
                assertNull(request.headers[HttpHeaders.Cookie])
                respond("{}")
            }).use { http ->
                val client = SlicerClient(address," ",Supervisor("https://ha.example"),http)
                assertFalse(client.viaHa)
                assertEquals("?",client.health())
            }
        }
        HttpClient(MockEngine { error("An unset slicer must not send a request") }).use { http ->
            assertEquals("Set up Pandy Slicer in Me › Settings",
                assertFailsWith<ApiException> { SlicerClient(null,null,http=http).health() }.message)
        }
    }

    @Test fun ingressHealthFailuresExplainTheHomeAssistantProblem() = runTest {
        for ((status, body, message) in listOf(
            Triple(401,"{}","Home Assistant didn't let Pandy in to the slicer"),
            Triple(500,"{}","The Pandy Slicer add-on didn't answer: is it started?"),
            Triple(200,"not json","The Pandy Slicer add-on didn't answer: is it started?"))) {
            HttpClient(MockEngine { respond(body,HttpStatusCode.fromValue(status)) }).use { http ->
                val client = SlicerClient(null,null,Supervisor("https://ha.example"),http)
                assertTrue(client.viaHa)
                assertEquals(message,assertFailsWith<ApiException> { client.health() }.message)
            }
        }
    }

    @Test fun secureIngressRequiresAnExplicitUploadedPathAndValidResponse() = runTest {
        for ((status, body, message) in listOf(
            Triple(500,"""{"error":"Printer unavailable"}""","Printer unavailable"),
            Triple(503,"unavailable","Pandy Slicer isn't answering (HTTP 503). If its add-on was just updated or restarted, give it a minute; otherwise check the add-on's log."),
            Triple(502,"<html>Bad Gateway</html>","Pandy Slicer isn't answering (HTTP 502). If its add-on was just updated or restarted, give it a minute; otherwise check the add-on's log."),
            Triple(502,"""{"error":"Couldn't put the file on the printer: login failed"}""","Couldn't put the file on the printer: login failed"),
            Triple(418,"teapot","The slicer answered HTTP 418"),
            Triple(200,"not json","The slicer answered HTTP 200"),
            Triple(200,"{}","The slicer didn't say where it put the file"))) {
            HttpClient(MockEngine { respond(body,HttpStatusCode.fromValue(status)) }).use { http ->
                val client = SlicerClient(null,null,Supervisor("https://ha.example"),http,
                    storageFactory={ error("Secure ingress must not upload a second copy") })
                assertEquals(message,assertFailsWith<ApiException> {
                    client.sliceAndUpload(byteArrayOf(1),3,"m.3mf",printer)
                }.message)
            }
        }
    }

    @Test fun sparsePlateMetadataKeepsTheRequestedPlateAndUnknownMetrics() = runTest {
        val plates = listOf(
            "{}" to null,
            """{"plates":{}}""" to null,
            """{"plates":[]}""" to null,
            """{"plates":[null]}""" to null,
            """{"plates":[{}]}""" to SlicedPlate(3,0,0.0,emptyList()),
            """{"plates":[{"index":"bad","seconds":"?","grams":"?","filaments":[null,{}, {"type":"PLA","grams":null,"details":{}}]}]}""" to
                SlicedPlate(3,0,0.0,listOf(emptyMap(),mapOf("type" to "PLA","grams" to "","details" to ""))),
            """{"plates":[{"filaments":{}}]}""" to SlicedPlate(3,0,0.0,emptyList()))
        for ((metadata,expected) in plates) {
            val storage = Storage()
            HttpClient(MockEngine { request ->
                assertNull(request.headers[HttpHeaders.Authorization])
                assertNull(request.headers["X-Printer-Code"])
                respond(slicedFile(3),headers=headersOf("X-Pandy-Result",metadata))
            }).use { http ->
                val client = SlicerClient("slicer.local",null,http=http,storageFactory={ storage })
                assertEquals(Triple("cache/model.gcode.3mf", expected, emptyList()),
                    client.sliceAndUpload(byteArrayOf(1),3,"m.3mf",printer))
                assertContentEquals(slicedFile(3),storage.written!!.second)
            }
        }
    }

    @Test fun connectionMessageNamesTheRouteThatAnswered() {
        assertEquals("Connected through the Home Assistant add-on: Bambu Studio 2.8", slicerConnected(true, "2.8"))
        assertEquals("Connected: Bambu Studio 2.8", slicerConnected(false, "2.8"))
    }

    @Test fun failureTextPrefersTheMessage() {
        assertEquals("Couldn't put the file on the printer: refused", failureText(ApiException("Couldn't put the file on the printer: refused")))
        assertTrue(failureText(RuntimeException()).contains("RuntimeException")) // no message: the exception itself
    }
}

package io.github.gccammelli.pandy

import kotlinx.coroutines.*
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.test.*
import kotlinx.serialization.json.*
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import kotlin.test.*

@OptIn(ExperimentalCoroutinesApi::class)
@RunWith(RobolectricTestRunner::class)
class RepositoryLiveTest {
    private fun init(backend: HaBackend) {
        Repo.stop()
        Repo::class.java.getDeclaredField("store").apply { isAccessible=true }.set(Repo,null)
        val values = mutableMapOf<String,String>()
        val tokens = mutableMapOf<String,String>()
        Repo.init(PlatformStorage(object : KeyValue {
            override fun getString(key: String) = values[key]
            override fun putString(key: String,value: String?) { if(value==null) values.remove(key) else values[key]=value }
            override fun clear() = values.clear()
        },object : SecretStore {
            override fun get(key: String)=tokens[key]
            override fun set(key: String,value: String?) { if(value==null) tokens.remove(key) else tokens[key]=value }
        },object : AppFiles {
            override fun read(name: String): ByteArray? = null
            override fun write(name: String,bytes: ByteArray) = Unit
            override fun delete(name: String) = Unit
        }))
        Repo.stop(); Repo.state.value=UiState(on=true)
        for (field in listOf("ha","extras")) Repo::class.java.getDeclaredField(field).apply { isAccessible=true }.set(Repo,backend)
    }

    @Test fun aMessageThatBlinksIsNotifiedOnceAndListed() = runTest {
        val demo = FakeHomeAssistant()
        val sent = java.util.concurrent.CopyOnWriteArrayList<String>()
        val before = Repo.notifier
        try {
            val info = demo.printers().single()
            fun reading(message: Boolean) = buildJsonObject {
                putJsonObject("a") {
                    fun add(key: String, state: String, attrs: String = "{}") = putJsonObject(info.ids.getValue(key)) {
                        put("s", state); put("a", json.parseToJsonElement(attrs))
                    }
                    add("sensor.print_status", "running")
                    add("binary_sensor.hms_errors", if (message) "on" else "off",
                        if (message) """{"Count":"1","1-Code":"HMS_0C00_0200_0002_0001","1-Error":"Metering failed"}""" else "{}")
                }
            }
            val fed = kotlinx.coroutines.CompletableDeferred<Unit>()
            init(object : HaBackend by demo {
                override suspend fun stream(subscribe: JsonObject, onEvent: (JsonObject) -> Unit) {
                    listOf(false, true, false, true, false, true).forEach { onEvent(reading(it)) }
                    fed.complete(Unit)
                    kotlinx.coroutines.awaitCancellation()
                }
            })
            Repo.notifier = object : Notifier {
                override fun show(key: String, title: String, text: String) { sent += text }
            }
            Repo.visible = false
            Repo.start()
            withContext(Dispatchers.Default) { withTimeout(5000) { fed.await() } }
            Repo.stop()
            assertEquals(listOf("Metering failed"), sent.toList())
            assertEquals(listOf("Metering failed"), Repo.pastAlerts.map { it.text })
            // On screen it is listed without a notification; with notifications off, or in the demo, neither.
            fun another() = Repo::class.java.getDeclaredMethod("alert").apply { isAccessible = true }.let { alert ->
                for (status in listOf("running", "finish")) {
                    Repo.state.value = Repo.state.value.copy(printers = listOf(Printer(info, mapOf(info.ids.getValue("sensor.print_status").let { it to Entity(it, status, JsonObject(emptyMap())) }))))
                    alert.invoke(Repo)
                }
            }
            Repo.visible = true
            another()
            assertEquals(2, Repo.pastAlerts.size); assertEquals(1, sent.size)
            Repo.setNotify(false); another()
            Repo.setNotify(true); Repo.setSetting("demo", "true"); another()
            assertEquals(2, Repo.pastAlerts.size); assertEquals(1, sent.size)
            Repo.setSetting("demo", null); Repo.setSetting("past_alerts", "not a list")
            assertEquals(emptyList(), Repo.pastAlerts)
        } finally { Repo.stop(); Repo.notifier = before; Repo.visible = false }
    }

    @Test fun aKindOfAlertTurnedOffIsNeitherSentNorListed() = runTest {
        val demo = FakeHomeAssistant()
        val sent = mutableListOf<String>()
        val before = Repo.notifier
        try {
            val info = demo.printers().single()
            init(demo)
            Repo.notifier = object : Notifier {
                override fun show(key: String, title: String, text: String) { sent += title }
            }
            Repo.visible = false
            val alert = Repo::class.java.getDeclaredMethod("alert").apply { isAccessible = true }
            fun read(status: String, message: String? = null) {
                val states = buildMap {
                    put(info.ids.getValue("sensor.print_status"), Entity(info.ids.getValue("sensor.print_status"), status, JsonObject(emptyMap())))
                    val hms = info.ids.getValue("binary_sensor.hms_errors")
                    put(hms, Entity(hms, if (message == null) "off" else "on", json.parseToJsonElement(
                        if (message == null) "{}" else """{"Count":"1","1-Code":"HMS_0300_8004","1-Error":"$message"}""") as JsonObject))
                }
                Repo.state.value = Repo.state.value.copy(printers = listOf(Printer(info, states)))
                alert.invoke(Repo)
            }
            fun each() {
                read("running"); read("finish")
                read("running"); read("failed")
                read("running"); read("pause", "Filament ran out"); read("running")
            }
            fun titles() = sent.map { it.substringAfter(' ') }.also { sent.clear() }
            val all = listOf("finished", "failed", "needs attention").size
            val kinds = listOf(PrintEventType.FINISH, PrintEventType.FAILED, PrintEventType.ATTENTION)
            kinds.forEach { assertEquals(true, Repo.alertOn(it), "on until turned off: $it") }
            each()
            assertEquals(all, titles().size)
            for (muted in kinds) {
                Repo.setSetting("past_alerts", null)
                Repo.setAlertOn(muted, false)
                each()
                assertEquals(all - 1, titles().size, "muted $muted")
                assertEquals(all - 1, Repo.pastAlerts.size, "muted $muted")
                Repo.setAlertOn(muted, true)
            }
            // A message that arrived while its kind was off is old news when it is turned on again.
            Repo.setAlertOn(PrintEventType.ATTENTION, false)
            read("running"); read("pause", "Nozzle clogged")
            Repo.setAlertOn(PrintEventType.ATTENTION, true)
            read("pause", "Nozzle clogged")
            assertEquals(emptyList(), sent)
        } finally { Repo.stop(); Repo.notifier = before; Repo.visible = false }
    }

    @Test fun aReadingPublishedButNotYetToldIsNotPassedOver() = runTest {
        val demo = FakeHomeAssistant()
        val sent = java.util.concurrent.CopyOnWriteArrayList<String>()
        val before = Repo.notifier
        try {
            val info = demo.printers().single()
            fun states(status: String, message: Boolean) = listOf(
                Triple("sensor.print_status", status, "{}"),
                Triple("binary_sensor.hms_errors", if (message) "on" else "off",
                    if (message) """{"Count":"1","1-Code":"HMS_0300_8004","1-Error":"Filament ran out"}""" else "{}"),
            ).associate { (key, state, attrs) -> info.ids.getValue(key) to (state to json.parseToJsonElement(attrs) as JsonObject) }
            val next = kotlinx.coroutines.channels.Channel<Pair<String, Boolean>>(kotlinx.coroutines.channels.Channel.UNLIMITED)
            val done = java.util.concurrent.atomic.AtomicInteger()
            init(object : HaBackend by demo {
                override suspend fun stream(subscribe: JsonObject, onEvent: (JsonObject) -> Unit) {
                    for ((status, message) in next) {
                        onEvent(buildJsonObject {
                            putJsonObject("a") { states(status, message).forEach { (id, v) -> putJsonObject(id) { put("s", v.first); put("a", v.second) } } }
                        })
                        done.incrementAndGet()
                    }
                }
            })
            Repo.notifier = object : Notifier {
                override fun show(key: String, title: String, text: String) { sent += text }
            }
            Repo.visible = false
            suspend fun read(status: String, message: Boolean) {
                val count = done.get()
                next.send(status to message)
                withContext(Dispatchers.Default) { withTimeout(5000) { while (done.get() == count) kotlinx.coroutines.delay(5) } }
            }
            Repo.start()
            read("running", false); read("pause", true)
            // A stream that has published "resumed" and is replaced before it gets to telling.
            val resumed = states("running", false).mapValues { (id, v) -> Entity(id, v.first, v.second) }
            Repo.state.value = Repo.state.value.copy(printers = listOf(Printer(info, resumed)))
            read("pause", true)
            assertEquals(listOf("Filament ran out", "Filament ran out"), sent.toList())
        } finally { Repo.stop(); Repo.notifier = before }
    }

    @Test fun liveDemoUpdatesStateAndStopsWithoutARealPrinter() = runTest {
        Dispatchers.setMain(UnconfinedTestDispatcher(testScheduler))
        try {
            val demo = FakeHomeAssistant()
            val posted = mutableListOf<Pair<String,JsonObject>>()
            init(object : HaBackend by demo {
                override suspend fun post(path: String,body: String): String {
                    posted += path to json.parseToJsonElement(body).jsonObject
                    return demo.post(path,body)
                }
            })
            Repo.start(); Repo.start()
            val live = withContext(Dispatchers.Default) { withTimeout(5000) { Repo.state.first { it.live && !it.printers.isNullOrEmpty() } } }
            assertEquals("00M000000000000",live.printers!!.single().serial)
            assertNull(live.error)
            val printer = live.printers!!.single()
            printer.calibrate(3,{}).join()
            printer.setXcam("spaghetti_detector",true,true,{}).join()
            printer.setPrintOption("auto_recovery",true,{}).join()
            printer.setAmsSettings(0,true,false,true,{}).join()
            assertEquals("3",posted.first().second.s("option"))
            assertTrue(posted.any { it.second.s("print_halt")=="true" })
            assertTrue(posted.any { it.second.s("startup_read_option")=="true" })
            printer.light(true,{}).join(); printer.light(false,{}).join()
            printer.setSpeed("Silent",{}).join()
            printer.setTarget("nozzle",180,{}).join()
            printer.setFan("fan.test",0,{}).join(); printer.setFan("fan.test",75,{}).join()
            printer.button("pause_printing",{}).join()
            printer.move("X",10,{}).join(); printer.extrude(false,{}).join()
            printer.skip(listOf(2,4),{}).join()
            printer.unload({}).join()
            printer.load(Spool("sensor.test_tray",1,"Test spool","PLA",0,emptyList(),100,false,false,190,220,"test"),{}).join()
            val withCamera = Printer(printer.info.copy(ids=printer.info.ids + ("switch.camera" to "switch.test_camera")), emptyMap())
            withCamera.toggleCamera(true,{}).join(); withCamera.toggleCamera(false,{}).join()
            assertTrue(posted.any { it.first.endsWith("/set_percentage") && it.second.s("percentage")=="75" })
            assertTrue(posted.any { it.first.endsWith("/move_axis") && it.second.s("distance")=="10" })
            assertTrue(posted.any { it.first.endsWith("/skip_objects") && it.second.s("objects")=="2,4" })
            var missingControl: String? = null
            Printer(printer.info.copy(ids=emptyMap(),ams=emptyList(),externalDevice=null),emptyMap())
                .setTarget("bed",60,{ missingControl=it }).join()
            assertEquals("Home Assistant can't set the bed temperature",missingControl)
            demo.startPrint(printer,"cache/test.3mf",2,listOf(0),true,true,true,"textured_plate")
            assertEquals("textured_plate", buildPlateCode("Textured PEI Plate"))
            var error: String? = null
            Repo.act({ error=it }) { throw ApiException("Refused action") }.join()
            assertEquals("Refused action",error)
            Repo.act { post("/api/services/light/turn_on","{}") }.join()
            Repo.restart()
            assertTrue(Repo.connected)
        } finally { Repo.stop(); Dispatchers.resetMain() }
    }

    @Test fun setpointTargetsAreSentInUnitsTheirEntitiesAdvertise() = runTest {
        Dispatchers.setMain(UnconfinedTestDispatcher(testScheduler))
        try {
            val demo = FakeHomeAssistant()
            val posted = mutableListOf<Pair<String,JsonObject>>()
            init(object : HaBackend by demo {
                override suspend fun post(path: String,body: String): String {
                    posted += path to json.parseToJsonElement(body).jsonObject
                    return demo.post(path,body)
                }
            })
            Repo.start()
            val live = withContext(Dispatchers.Default) { withTimeout(5000) { Repo.state.first { it.live && !it.printers.isNullOrEmpty() } } }
            val printer = live.printers!!.single()
            printer.setTarget("nozzle",250,{ fail(it) }).join()
            assertTrue(posted.any { it.first.endsWith("/number/set_value") && it.second.s("value")=="250.0" }) // Celsius install: sent as typed
            val key = "number.target_nozzle_temperature"
            val hot = Entity("number.hot","482",json.parseToJsonElement("""{"unit_of_measurement":"°F"}""").jsonObject)
            Printer(printer.info.copy(ids=printer.info.ids+(key to hot.id)),mapOf(hot.id to hot)).setTarget("nozzle",250,{ fail(it) }).join()
            assertEquals("482.0",posted.last().second.s("value")) // Fahrenheit install: the same 250 °C goes out as 482 °F
        } finally { Repo.stop(); Dispatchers.resetMain() }
    }

    @Test fun authenticationAndConnectionFailuresKeepStateExplicit() = runTest {
        for (failure in listOf(AuthException("Expired token"),ApiException("Printer unavailable"))) {
            val demo = FakeHomeAssistant()
            init(object : HaBackend by demo {
                override suspend fun ws(commands: List<JsonObject>): List<JsonElement?> = throw failure
            })
            try {
                Repo.start()
                val state = withContext(Dispatchers.Default) { withTimeout(5000) { Repo.state.first { it.error != null } } }
                assertFalse(state.live); assertEquals(failure.message,state.error)
            } finally { Repo.stop() }
        }
    }
    @Test fun directPrinterSetupValidatesBeforeSavingAndRefusesBadCredentials() = runTest {
        Dispatchers.setMain(UnconfinedTestDispatcher(testScheduler))
        init(FakeHomeAssistant())
        val store=Repo::class.java.getDeclaredField("store").apply { isAccessible=true }.get(Repo) as PlatformStorage
        store.settings.putString("demo","false")
        val config=LanConfig("192.0.2.1","SETUP-TEST","test-code","P1S","Test printer")
        fun printer(fail: Boolean) = DirectPrinter(config,true,{ object : LanLink {
            override suspend fun run(onConnected: () -> Unit,onMessage: (String)->Unit) {
                if(fail) throw ApiException("Access code rejected")
                onConnected(); onMessage("""{"print":{"command":"push_status","gcode_state":"IDLE"}}""")
                awaitCancellation()
            }
            override fun publish(payload: String)=Unit
            override fun close()=Unit
        } })
        try {
            // A malformed address must fail through the production factory without saving setup.
            assertFailsWith<ApiException> { Repo.connectPrinter(config.copy(ip="127.0.0.1:invalid")) }
            assertNull(store.settings.getString("lan_serial"))
            assertFailsWith<ApiException> { Repo.connectPrinter(config) { printer(true) } }
            assertNull(store.settings.getString("lan_serial"))
            Repo.connectPrinter(config) { printer(false) }
            assertEquals("lan",store.settings.getString("mode"))
            assertEquals(config.serial,store.settings.getString("lan_serial"))
            assertEquals(config.ip,store.settings.getString("lan_ip"))
            assertTrue(Repo.connected)
        } finally { Repo.logout(); Dispatchers.resetMain() }
    }

    @Test fun addingHomeAssistantToADirectConnectionKeepsTheSimulatedPrinterInControl() = runTest {
        Dispatchers.setMain(UnconfinedTestDispatcher(testScheduler))
        val demo=FakeHomeAssistant()
        init(demo)
        val config=LanConfig("192.0.2.1","COMBINED-TEST","test-code","P1S","Workshop")
        val onPrinter=slicedFile(gcode="G28\nM104 S400\n")
        val direct=DirectPrinter(config,true,{ object : LanLink {
            override suspend fun run(onConnected: ()->Unit,onMessage: (String)->Unit) {
                onConnected(); onMessage("""{"print":{"command":"push_status","gcode_state":"IDLE"}}""")
                awaitCancellation()
            }
            override fun publish(payload: String)=Unit
            override fun close()=Unit
        } },{ object : PrinterStorage {
            override suspend fun list(dir: String)=if(dir=="/cache") listOf(FileEntry("a.3mf",onPrinter.size.toLong(),"",false)) else emptyList()
            override suspend fun read(path: String,offset: Long,length: Int)=onPrinter.copyOfRange(offset.toInt(),offset.toInt()+length)
            override suspend fun write(path: String,data: ByteArray,progress: (Float)->Unit)=error("unused")
        } })
        try {
            Repo.connectPrinter(config) { direct }
            assertTrue(Repo.direct); assertEquals(config,Repo.lan)
            val types=listOf("config/device_registry/list","config/entity_registry/list")
            val registry=types.zip(demo.ws(types.map { buildJsonObject { put("type",it) } }).map { it!! }).toMap()
            HaSocket(registry=registry).use { peer ->
                Repo.connect(" ${peer.url}/ "," pasted\n token ",asPrinter=false)
                assertTrue(Repo.ha is PreferPrimaryBackend); assertTrue((Repo.ha as PreferPrimaryBackend).usingPrimary)
                assertTrue(Repo.extras is HaHttp); assertEquals(peer.url,Repo.haUrl)
                assertTrue(Repo.direct); assertEquals(config,Repo.lan)
                assertEquals(mapOf("Authorization" to "Bearer pastedtoken"),Repo.authHeaders())
                assertNotNull(Repo.slicer)
                val live=withContext(Dispatchers.Default) { withTimeout(5000) { Repo.state.first { it.live && !it.printers.isNullOrEmpty() } } }
                assertEquals(config.serial,live.printers!!.single().serial)
                // The printer's own file is the one it would print; nothing is known here about another printer's.
                val file=CachedFile("a.3mf","COMBINED-TEST/prints/cache/a.3mf",onPrinter.size.toLong(),"",null)
                assertIs<PrintFileCheck.Problems>(Repo.checkPrint(config.serial,file,1))
                assertEquals(PrintFileCheck.Unknown,Repo.checkPrint("OTHER",file.copy(size=20_000_000),1)) // too large to fetch from Home Assistant
                Repo.removeDirectPrinter()
                assertFalse(Repo.connected); assertNull(Repo.lan); assertTrue(Repo.extras is HaHttp)
                assertEquals(peer.url,Repo.haUrl); assertNotNull(Repo.slicer)
                Repo.removeHa()
                assertNull(Repo.haUrl); assertNull(Repo.ha); assertNull(Repo.extras); assertNull(Repo.slicer)
                assertFalse(Repo.state.value.on)
                assertEquals(PrintFileCheck.Unknown,Repo.checkPrint(config.serial,file,1))
            }
        } finally { Repo.logout(); Dispatchers.resetMain() }
    }

    @Test fun selectExtruderDoesNotSendRawGcodeAfterAnyOtherFailure() = runTest {
        Dispatchers.setMain(UnconfinedTestDispatcher(testScheduler))
        try {
            val demo = FakeHomeAssistant()
            val posted = mutableListOf<String>()
            init(object : HaBackend by demo {
                override suspend fun post(path: String, body: String): String {
                    posted += path
                    if (path.endsWith("/select_extruder")) throw ApiException("Request timed out")
                    return demo.post(path, body)
                }
            })
            val printer = Printer(demo.printers().single(), emptyMap())
            var error: String? = null
            printer.selectExtruder("left") { error = it }.join()
            assertEquals("Request timed out", error)
            assertTrue(posted.none { it.endsWith("/send_command") })
            assertTrue(ApiException("Needs Home Assistant").isUnsupportedService())
            assertTrue(ApiException("Unknown service bambu_lab.select_extruder").isUnsupportedService())
            assertTrue(ApiException("Service not found").isUnsupportedService())
            assertTrue(!ApiException("Request timed out").isUnsupportedService())
        } finally { Repo.stop(); Dispatchers.resetMain() }
    }

    @Test fun selectExtruderCancellationDoesNotSendRawGcode() = runTest {
        Dispatchers.setMain(UnconfinedTestDispatcher(testScheduler))
        try {
            val demo = FakeHomeAssistant()
            val posted = mutableListOf<String>()
            init(object : HaBackend by demo {
                override suspend fun post(path: String, body: String): String {
                    posted += path
                    if (path.endsWith("/select_extruder")) throw CancellationException("Selection cancelled")
                    return demo.post(path, body)
                }
            })
            val printer = Printer(demo.printers().single(), emptyMap())
            var error: String? = null
            printer.selectExtruder("left") { error = it }.join()
            assertEquals("Selection cancelled", error)
            assertTrue(posted.any { it.endsWith("/select_extruder") })
            assertTrue(posted.none { it.endsWith("/send_command") })
        } finally { Repo.stop(); Dispatchers.resetMain() }
    }

    @Test fun selectExtruderFallsBackToSendGcodeWhenSelectExtruderServiceFails() = runTest {
        Dispatchers.setMain(UnconfinedTestDispatcher(testScheduler))
        try {
            val demo = FakeHomeAssistant()
            val posted = mutableListOf<Pair<String, JsonObject>>()
            init(object : HaBackend by demo {
                override suspend fun post(path: String, body: String): String {
                    posted += path to json.parseToJsonElement(body).jsonObject
                    if (path.endsWith("/select_extruder")) throw ApiException("Service not found")
                    return demo.post(path, body)
                }
            })
            val printer = Printer(demo.printers().single(), emptyMap())
            printer.selectExtruder("left", {}).join()
            assertTrue(posted.any { it.first.endsWith("/select_extruder") && it.second.s("extruder_index") == "1" })
            assertTrue(posted.any { it.first.endsWith("/send_command") && it.second.s("command") == "T1\n" })
            printer.selectExtruder("right", {}).join()
            assertTrue(posted.any { it.first.endsWith("/select_extruder") && it.second.s("extruder_index") == "0" })
            assertTrue(posted.any { it.first.endsWith("/send_command") && it.second.s("command") == "T0\n" })
        } finally { Repo.stop(); Dispatchers.resetMain() }
    }

}

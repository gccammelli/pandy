package io.github.gccammelli.pandy

import android.app.Activity
import android.os.Bundle
import android.view.WindowManager
import io.github.gccammelli.pandy.studio.Platform
import io.github.gccammelli.pandy.studio.model.Shapes
import io.github.gccammelli.pandy.studio.slicer.EngineInfo
import io.github.gccammelli.pandy.studio.slicer.StudioEngine
import io.github.gccammelli.pandy.studio.studio.SliceState
import io.github.gccammelli.pandy.studio.studio.Studio
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.json.JSONObject
import java.io.File

/**
 * Testbed-only: the app's half of the merge gate's phone test (tools/gate/on_phone.py). Slices one small plate through Studio
 * and the slicer add-on, as the Studio tab does, or one project as a MakerWorld print does, and leaves the sliced file and
 * what happened in the cache. It never opens a printer connection, and refuses to run where one is saved.
 */
class SlicingTestActivity : Activity() {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main)

    /** Studio's platform as StudioHost makes it, with settings that are forgotten: the phone's own choices must not decide the test. */
    private class Host(private val client: StudioPluginClient) : Platform, StudioEngine by client {
        private val settings = mutableMapOf<String, String>()
        override suspend fun pickModels() = emptyList<Pair<String, ByteArray>>()
        override suspend fun engineInfo() = client.capabilities().let {
            EngineInfo(it.optString("engine_version"), it.optString("engine_sha256"), it.optString("resource_version"), client.engineId, client.engineId)
        }
        override fun loadSetting(key: String) = settings[key]
        override fun saveSetting(key: String, value: String) { settings[key] = value }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val (engine, check, token) = listOf("engine", "check", "token").map { intent.getStringExtra(it).orEmpty() }
        if (!BuildConfig.APPLICATION_ID.endsWith(".testbed") || !token.matches(Regex("[a-z0-9-]{8,80}"))) { finish(); return }
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        val folder = File(cacheDir, "slicing-test/$token").apply { mkdirs() }
        scope.launch {
            val result = JSONObject()
            try {
                check(Repo.demo || !Repo.state.value.on) { "This test app has a printer or a Home Assistant saved. Clear its data first: the test must have none." }
                val client = StudioPluginClient(applicationContext, engine)
                val sliced = when (check) {
                    "plate" -> plate(client, listOf("#C12E1F"), result)
                    "filaments" -> plate(client, listOf("#C12E1F", "#161616"), result)
                    "project" -> project(client, withContext(Dispatchers.IO) { File(folder, "project.3mf").readBytes() }, result)
                    else -> error("Unknown check")
                }
                withContext(Dispatchers.IO) { File(folder, "sliced.gcode.3mf").writeBytes(sliced) }
                result.put("ok", true)
            } catch (e: Exception) {
                result.put("ok", false).put("text", e.message ?: e::class.simpleName)
            }
            withContext(Dispatchers.IO) {
                // Under its final name only when it is whole: the computer looks for it all the time.
                File(folder, "result.tmp").apply { writeText(result.toString()) }.renameTo(File(folder, "result.json"))
            }
            finish()
        }
    }

    /** One 20 mm box for each of the [colors], each in a filament of its own. */
    private suspend fun plate(client: StudioPluginClient, colors: List<String>, result: JSONObject): ByteArray {
        val studio = Studio(Host(client), scope)
        studio.load(PRINTER, preferRequested = true).join()
        check(studio.loadError == null) { "${studio.loadError}" }
        check(studio.printer?.name == PRINTER && studio.engine?.id == client.engineId) { "Studio opened ${studio.printer?.name} with ${studio.engine?.id}" }
        result.put("engine_version", studio.engine!!.version)
        val pla = studio.filamentChoices.first { it.name.startsWith("Bambu PLA Basic") }
        colors.forEachIndexed { i, color -> studio.setFilament(i, pla, color); studio.addSample("box ${i + 1}", Shapes.box(20f, 20f, 6f)) }
        colors.indices.forEach { studio.chooseFilament(studio.scene.objects[it].id, it) }
        studio.arrange()
        // The add-on answers a moment before it is free again, and Studio has only just read its profiles. A person taps Slice later.
        for (attempt in 1..10) {
            studio.slice()
            while (studio.state is SliceState.Running) delay(200)
            if ((studio.state as? SliceState.Failed)?.message != "Another slice request is already running.") break
            delay(1000)
        }
        val done = when (val s = studio.state) { is SliceState.Done -> s; is SliceState.Failed -> error(s.message); else -> error("Studio didn't slice") }
        check(done.warnings.isEmpty()) { "Studio wouldn't print it: ${done.warnings.first()}" }
        return done.run.sliced ?: error("No sliced file")
    }

    /** The [model] is a project for another printer, so this converts it too. Everything a print checks before it uploads the file. */
    private suspend fun project(client: StudioPluginClient, model: ByteArray, result: JSONObject): ByteArray {
        result.put("engine_version", client.capabilities().optString("engine_version"))
        val settings = mapOf("wall_loops" to "3"); val bed = "textured_plate"
        val response = client.serverSlice(phoneSliceRequest(1, "test", PRINTER, bed, "PLA", "#FFFFFF", settings), model)
        return withContext(Dispatchers.Default) { phoneSliceResult(response, settings, 1, PRINTER, bed).first }
    }

    override fun onDestroy() { scope.cancel(); super.onDestroy() }

    private companion object { const val PRINTER = "Bambu Lab P1S 0.4 nozzle" }
}

// SPDX-License-Identifier: MIT
// Copyright (c) Giancarlo Cammelli
package io.github.gccammelli.pandy.studio.slicer

import io.github.gccammelli.pandy.studio.io.Zip
import io.github.gccammelli.pandy.studio.model.Shapes
import io.github.gccammelli.pandy.studio.studio.SliceState
import io.github.gccammelli.pandy.studio.studio.Studio
import io.github.gccammelli.pandy.studio.ui.withValue
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.asCoroutineDispatcher
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import org.junit.Assume.assumeTrue
import java.io.File
import java.util.concurrent.Executors
import kotlin.test.*

/**
 * The settings that a preset leaves to the engine, through the real slicers: each one the settings page offers is
 * changed as the page changes it, and the sliced file must have been made with that value.
 *
 *     PANDY_BAMBU_CLI=…/squashfs-root/AppRun PANDY_BAMBU_RESOURCES=…/squashfs-root/resources PANDY_BAMBU_SCHEMA=…/pandy \
 *     PANDY_ORCA_CLI=…/squashfs-root/AppRun PANDY_ORCA_RESOURCES=…/OrcaSlicer/resources PANDY_ORCA_SCHEMA=…/pandy \
 *       ./gradlew :shared:testDebugUnitTest --tests '*EngineSettingsTest*'
 *
 * SCHEMA is the slicer add-on's folder with that engine's schema.json and layout.json. An engine without its variables is
 * skipped. It is several hundred slices for each engine. PANDY_SETTINGS_REPORT names a folder for a table of every
 * result, with the value each engine uses by default. PANDY_SETTINGS_ONLY=key,key tries only those.
 */
class BambuEngineSettingsTest : EngineSettingsTest("bambu", "PANDY_BAMBU")
class OrcaEngineSettingsTest : EngineSettingsTest("orca", "PANDY_ORCA") {
    /** With two extruders the engine's lists hold a value for each, and the app sends one. */
    @Test fun listsForSeveralExtrudersTakeOneValue() = everySettingIsUsed("Bambu Lab H2D 0.4 nozzle") { it.isVector }
}

abstract class EngineSettingsTest(private val engineId: String, private val env: String) {
    private val cli = System.getenv("${env}_CLI")?.let(::File)
    private val resources = System.getenv("${env}_RESOURCES")?.let(::File)
    private val pandy = System.getenv("${env}_SCHEMA")?.let(::File)
    private val executor = Executors.newSingleThreadExecutor()
    private val scope = CoroutineScope(SupervisorJob() + executor.asCoroutineDispatcher())

    @AfterTest fun stop() { executor.shutdown() }

    @Test fun everySettingThePresetLeavesOutIsUsed() = everySettingIsUsed("Bambu Lab X1 Carbon 0.4 nozzle") { true }

    protected fun everySettingIsUsed(printer: String, wanted: (OptionDef) -> Boolean) = runBlocking(scope.coroutineContext) {
        assumeTrue("the $engineId command line, resources and schema are set", cli != null || resources != null || pandy != null)
        // Set but wrong is a mistake, not a reason to skip an engine in silence.
        assertTrue(cli?.canExecute() == true, "${env}_CLI is an executable file")
        assertTrue(resources?.isDirectory == true, "${env}_RESOURCES is a folder")
        assertTrue(pandy != null && File(pandy, "schema.json").isFile && File(pandy, "layout.json").isFile, "${env}_SCHEMA has schema.json and layout.json")
        val host = EngineDesktop(engineId, cli!!, resources!!, pandy = pandy)
        val s = Studio(host, scope).also { host.studio = it }
        s.load(printer).join()
        assertNull(s.loadError, s.loadError)
        // Without that printer's profile Studio takes another one, and says nothing.
        assertEquals(printer, s.printer?.name)
        s.addSample("box", Shapes.box(12f, 12f, 3f))
        val schema = s.schema!!
        val baseline = settingsOf(slice(s) as? SliceState.Done ?: fail("the unchanged plate: ${s.state}"))
        val only = System.getenv("PANDY_SETTINGS_ONLY")?.split(",")
        val named = { key: String -> s.process?.get(key) != null }
        val keys = schema.processPages(named).flatMap { p -> p.groups.flatMap { it.options } }.distinct().filter { !named(it) && wanted(schema[it]!!) && only?.contains(it) != false }
        assertTrue(keys.isNotEmpty(), "the preset leaves settings out")

        val report = System.getenv("PANDY_SETTINGS_REPORT")?.let { File(it).apply { mkdirs() }.resolve("$engineId-${printer.replace(' ', '-')}.tsv") }
        report?.writeText("key\tvalue\tresult\n")
        fun row(key: String, value: String, result: String) { report?.appendText(listOf(key, value, result).joinToString("\t") { it.replace(Regex("\\s+"), " ") } + "\n") }
        val problems = mutableListOf<String>()
        val nozzle = s.printer!!.nozzleDiameter
        for (key in keys) {
            row(key, "default", baseline[key]?.let(::entries)?.joinToString(",") ?: "not in the sliced file")
            for (value in if (key == BRIDGE_WIDTH) listOf(nozzle, "1") else candidates(schema[key]!!)) {
                s.set(key, withValue(s.value(key), value))
                val result = when (val state = slice(s)) {
                    is SliceState.Done -> settingsOf(state)[key].let { got ->
                        if (got != null && entries(got).isNotEmpty() && entries(got).all { same(it, value) }) "used" else "sliced with ${got?.let(::entries) ?: "no value"}"
                    }
                    is SliceState.Failed -> "refused: ${state.message}"
                    else -> "ended as $state"
                }
                s.reset(key)
                row(key, value, result)
                // The one value the settings page allows and an engine rightly refuses: a bridge wider than the nozzle.
                val expected = if (key == BRIDGE_WIDTH && value.toDouble() > nozzle.toDouble()) result.startsWith("refused: Bridge: Bridge line width must not exceed nozzle diameter") else result == "used"
                if (!expected) problems += "$key = $value: $result"
            }
        }
        assertTrue(problems.isEmpty(), "${problems.size} values of ${keys.size} settings weren't used on $printer:\n${problems.joinToString("\n")}")
    }

    private suspend fun slice(s: Studio): SliceState {
        s.slice()
        // Longer than EngineDesktop gives the slicer, so a worker that died fails the test instead of hanging it.
        kotlinx.coroutines.withTimeout(6 * 60_000L) { while (s.state is SliceState.Running) kotlinx.coroutines.delay(20) }
        return s.state
    }

    private fun settingsOf(done: SliceState.Done): Map<String, Setting> =
        Json.parseToJsonElement(Zip.read(done.run.sliced!!)["Metadata/project_settings.config"]!!.decodeToString()).jsonObject.mapValues { it.value.toSetting() }

    private fun entries(s: Setting): List<String> = when (s) { is Setting.Many -> s.values; is Setting.One -> listOf(s.value) }

    /** "0.20" is 0.2, but 30 isn't 30%. */
    private fun same(got: String, asked: String): Boolean {
        val a = got.removeSuffix("%").toDoubleOrNull() ?: return got == asked
        val b = asked.removeSuffix("%").toDoubleOrNull() ?: return false
        return got.endsWith("%") == asked.endsWith("%") && kotlin.math.abs(a - b) < 1e-6
    }

    private companion object { const val BRIDGE_WIDTH = "bridge_line_width" }

    /** Every choice, both states of a switch, two numbers within the limits, or a text. */
    private fun candidates(def: OptionDef): List<String> {
        if (def.isEnum) return def.enum!!
        if (def.isBool) return listOf("0", "1")
        if (!def.isNumber) return listOf("1")
        val low = def.min ?: 0.0
        val high = def.max?.takeIf { it < 1e5 } ?: maxOf(low + 4, 4.0)
        // Near the lower end, where values make sense for a small plate: 1 and 2 where that is allowed.
        val numbers = listOf(1.0, 2.0).takeIf { it.all { n -> n in low..high } } ?: listOf(low + (high - low) / 4, low + (high - low) / 2)
        val texts = numbers.map { if (def.isInt) "${kotlin.math.ceil(it).toLong().coerceAtMost(high.toLong())}" else "${kotlin.math.round(it * 1000) / 1000}".removeSuffix(".0") }.distinct()
        return if (def.type.startsWith("coPercent")) texts.map { "$it%" } else texts
    }
}

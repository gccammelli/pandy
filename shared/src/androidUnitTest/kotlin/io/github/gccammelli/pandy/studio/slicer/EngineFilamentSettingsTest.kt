// SPDX-License-Identifier: MIT
// Copyright (c) Giancarlo Cammelli
package io.github.gccammelli.pandy.studio.slicer

import io.github.gccammelli.pandy.studio.io.Zip
import io.github.gccammelli.pandy.studio.model.Shapes
import io.github.gccammelli.pandy.studio.studio.SliceState
import io.github.gccammelli.pandy.studio.studio.Studio
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.asCoroutineDispatcher
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import org.junit.Assume.assumeTrue
import java.io.File
import java.util.concurrent.Executors
import kotlin.math.ceil
import kotlin.test.*

/**
 * Changed filament settings through the real slicers, run as [EngineSettingsTest] says (its PANDY_* variables, the SCHEMA
 * folders included): every setting the app offers is changed as the app changes it and must be in the sliced file with
 * that value, and those people change most must show in the G-code itself.
 */
class BambuEngineFilamentSettingsTest : EngineFilamentSettingsTest("bambu", "PANDY_BAMBU")
class OrcaEngineFilamentSettingsTest : EngineFilamentSettingsTest("orca", "PANDY_ORCA")

abstract class EngineFilamentSettingsTest(private val engineId: String, private val env: String) {
    private val cli = System.getenv("${env}_CLI")?.let(::File)
    private val resources = System.getenv("${env}_RESOURCES")?.let(::File)
    private val pandy = System.getenv("${env}_SCHEMA")?.let(::File)
    private val executor = Executors.newSingleThreadExecutor()
    private val scope = CoroutineScope(SupervisorJob() + executor.asCoroutineDispatcher())
    private lateinit var host: EngineDesktop

    @AfterTest fun stop() { executor.shutdown() }

    private fun studio(printer: String, filaments: List<String> = listOf("Bambu PLA Basic"), flow: List<String>? = null, height: Float = 3f): Studio = runBlocking(scope.coroutineContext) {
        assumeTrue("the $engineId command line, resources and schema are set", cli != null || resources != null || pandy != null)
        assertTrue(cli?.canExecute() == true, "${env}_CLI is an executable file")
        assertTrue(pandy != null && File(pandy, "schema.json").isFile && File(pandy, "layout.json").isFile, "${env}_SCHEMA has schema.json and layout.json")
        host = EngineDesktop(engineId, cli!!, resources!!, pandy = pandy)
        val s = Studio(host, scope).also { host.studio = it }
        s.load("Bambu Lab $printer 0.4 nozzle").join()
        assertNull(s.loadError, s.loadError)
        assertEquals("Bambu Lab $printer 0.4 nozzle", s.printer?.name)
        flow?.forEachIndexed { i, type -> s.chooseNozzleFlow(i, type) }
        filaments.forEachIndexed { i, name -> s.setFilament(i, s.filamentChoices.first { it.name.substringBefore(" @") == name }, listOf("#C12E1F", "#161616")[i]) }
        filaments.indices.forEach { s.addSample("box $it", Shapes.box(20f, 20f, height)); s.chooseFilament(s.scene.objects[it].id, it) }
        s.arrange()
        s
    }

    private suspend fun Studio.sliced(): SliceState {
        slice()
        kotlinx.coroutines.withTimeout(6 * 60_000L) { while (state is SliceState.Running) kotlinx.coroutines.delay(20) }
        return state
    }
    private fun done(s: Studio): SliceState.Done = runBlocking(scope.coroutineContext) { s.sliced() as? SliceState.Done ?: fail("$engineId ${s.printer?.name}: ${s.state}") }
    private fun files(d: SliceState.Done) = Zip.read(d.run.sliced!!).filterKeys { it.startsWith("Metadata/") && (it.endsWith(".config") || it.endsWith(".gcode")) }.mapValues { it.value.decodeToString() }
    private fun gcode(d: SliceState.Done) = files(d).getValue("Metadata/plate_1.gcode")
    private fun config(d: SliceState.Done): Map<String, Setting> = Json.parseToJsonElement(files(d).getValue("Metadata/project_settings.config")).jsonObject.mapValues { it.value.toSetting() }
    private fun entries(s: Setting?): List<String> = when (s) { is Setting.Many -> s.values; is Setting.One -> listOf(s.value); null -> emptyList() }

    /** Two other values the settings page takes, near the one in use. */
    private fun candidates(def: OptionDef, now: String?): List<String> {
        if (def.isEnum) return def.enum!!.filter { it != now }.take(2)
        if (def.isBool) return listOf(if (now == "1") "0" else "1")
        val step = if (def.max != null && def.max <= 5) 0.02 else 1.0
        val base = now?.removeSuffix("%")?.toDoubleOrNull() ?: def.min ?: 0.0
        return listOf(base + step, base - step).filter { it >= (def.min ?: 0.0) && it <= (def.max ?: 1e9) }.map {
            (if (def.isInt) "${ceil(it).toLong()}" else "${kotlin.math.round(it * 1000) / 1000}".removeSuffix(".0")) + if (def.type.startsWith("coPercent")) "%" else ""
        }
    }

    /** All settings changed at once, twice with other values. Those a slice doesn't take are tried by themselves, to be named. */
    private fun everySettingIsUsed(printer: String, flow: List<String>? = null) {
        val s = studio(printer, flow = flow)
        val keys = s.filamentPages(0).flatMap { p -> p.groups.flatMap { it.options } }.distinct()
        assertTrue(keys.size > 50, "${keys.size} settings are offered")
        val problems = sortedSetOf<String>()
        fun tried(values: Map<String, String>): Map<String, String> {
            s.resetFilament(0)
            values.forEach { (k, v) -> s.setFilamentSetting(0, k, v) }
            assertEquals(values.keys, s.changedFilamentSettings(0), "$engineId $printer: each value is a change")
            val state = runBlocking(scope.coroutineContext) { s.sliced() }
            if (state !is SliceState.Done) return values.mapValues { "$state" }
            val got = config(state)
            // Which entry of a list is which nozzle's is the slicer's business: for the values in use it is enough that they are there.
            return values.filter { (k, v) -> entries(got[k]).let { e -> if (s.filamentNozzles(0, k) != null) e.none { same(it, v) } else e.isEmpty() || e.any { !same(it, v) } } }.mapValues { "sliced with ${entries(got[it.key])}" }
        }
        val values = keys.associateWith { candidates(s.filamentOption(it)!!, s.filamentUnchanged(0, it).firstOrNull()) }
        for (i in 0..1) {
            val round = values.mapNotNull { (k, v) -> v.getOrNull(i)?.let { k to it } }.toMap()
            for ((k, v) in tried(round).let { bad -> if (bad.size == round.size) round else round.filterKeys { it in bad } })
                tried(mapOf(k to v))[k]?.let { problems += "$k = $v: $it" }
        }
        println("$engineId $printer $flow: ${keys.size} settings, ${values.values.sumOf { it.size }} values")
        assertTrue(problems.isEmpty(), "$engineId $printer $flow, not used:\n${problems.joinToString("\n")}")
    }
    private fun same(got: String, asked: String) = sameValue(got, asked) || got.toDoubleOrNull()?.let { g -> asked.toDoubleOrNull()?.let { kotlin.math.abs(g - it) < 1e-6 } } == true

    @Test fun everySettingOnTheX1Carbon() = everySettingIsUsed("X1 Carbon")
    @Test fun everySettingOnAHighFlowNozzle() = everySettingIsUsed("X1 Carbon", listOf("High Flow"))
    @Test fun everySettingOnTheA1Mini() = everySettingIsUsed("A1 mini")
    @Test fun everySettingOnTheH2D() = everySettingIsUsed("H2D")

    /** Temperatures the G-code sets with [command] once the first layer has begun, without those that turn it off. */
    private fun heats(gcode: String, vararg command: String): Set<Int> = Regex("^(?:${command.joinToString("|")}) (?:.*)S(\\d+)", RegexOption.MULTILINE)
        .findAll(printed(gcode)).map { it.groupValues[1].toInt() }.filter { it > 0 }.toSet()

    /** From the first layer to where the last filament's end G-code begins: neither the settings listed around it nor the printer's own start. */
    private fun printed(gcode: String): String {
        val body = gcode.substring(gcode.indexOf("; CHANGE_LAYER")).substringBefore("; CONFIG_BLOCK_START")
        return body.substringBeforeLast("; filament end gcode")
    }

    @Test fun temperaturesFlowAndFanReachTheGcode() {
        for (printer in listOf("X1 Carbon", "A1 mini", "H2D")) {
            val s = studio(printer, height = 6f)
            val before = done(s); val plain = gcode(before)
            val name = "$engineId $printer"
            assertFalse(231 in heats(plain, "M104", "M109"), name)
            s.setFilamentSetting(0, "nozzle_temperature", "231"); s.setFilamentSetting(0, "nozzle_temperature_initial_layer", "233")
            s.setFilamentSetting(0, "textured_plate_temp", "61"); s.setFilamentSetting(0, "textured_plate_temp_initial_layer", "62")
            val hot = gcode(done(s))
            assertTrue(231 in heats(hot, "M104", "M109"), "$name: ${heats(hot, "M104", "M109")}")
            assertTrue(Regex("^M10[49] .*S233", RegexOption.MULTILINE).containsMatchIn(hot), "$name: the first layer's temperature")
            assertTrue(61 in heats(hot, "M140", "M190"), "$name: ${heats(hot, "M140", "M190")}")
            assertTrue(Regex("^M1[49]0 .*S62", RegexOption.MULTILINE).containsMatchIn(hot), "$name: the first layer's plate temperature")
            s.resetFilament(0)

            val flow = s.filamentShown(0, "filament_flow_ratio").first().toDouble()
            s.setFilamentSetting(0, "filament_flow_ratio", "${kotlin.math.round(flow * 80) / 100}")
            val thin = done(s)
            assertTrue(extruded(gcode(thin)) < extruded(plain) * 0.9, "$name: ${extruded(gcode(thin))} of ${extruded(plain)} mm")
            s.resetFilament(0)

            s.setFilamentSetting(0, "filament_max_volumetric_speed", "2")
            assertTrue(done(s).gcode.stats.estimatedSeconds!! > before.gcode.stats.estimatedSeconds!! + 60, "$name: slower")
            s.resetFilament(0)

            s.setFilamentSetting(0, "fan_min_speed", "40"); s.setFilamentSetting(0, "fan_max_speed", "40"); s.setFilamentSetting(0, "overhang_fan_speed", "40")
            val fans = Regex("^M106 (?:P1 )?S([0-9.]+)", RegexOption.MULTILINE).findAll(printed(gcode(done(s)))).map { it.groupValues[1].toDouble() }.toSet()
            assertTrue(fans.any { it in 101.0..103.0 } && fans.none { it > 103 }, "$name: $fans")
        }
    }

    /** Millimetres of filament the walls take. */
    private fun extruded(gcode: String): Double {
        var wall = false; var sum = 0.0
        for (line in gcode.lineSequence()) {
            if (line.startsWith("; FEATURE:") || line.startsWith(";TYPE:")) wall = "wall" in line.lowercase()
            else if (wall && line.startsWith("G1 ") && 'X' in line) line.substringAfter(" E", "").substringBefore(' ').toDoubleOrNull()?.let { if (it > 0) sum += it }
        }
        return sum
    }

    /** Two filaments of one kind, each with a temperature of its own, on one nozzle and on two. */
    @Test fun eachFilamentPrintsWithItsOwnSettings() {
        for (printer in listOf("X1 Carbon", "H2D")) {
            val s = studio(printer, listOf("Bambu PLA Basic", "Bambu PLA Basic"), height = 4f)
            s.setFilamentSetting(0, "nozzle_temperature", "213"); s.setFilamentSetting(1, "nozzle_temperature", "227")
            val d = done(s)
            assertTrue(heats(gcode(d), "M104", "M109").containsAll(setOf(213, 227)), "$engineId $printer: ${heats(gcode(d), "M104", "M109")}")
            assertEquals(emptyList(), d.warnings)
            s.resetFilament(0)
            val one = gcode(done(s))
            assertTrue(227 in heats(one, "M104", "M109") && 213 !in heats(one, "M104", "M109"), "$engineId $printer: only the second is changed")
        }
    }

    /** What is changed with a High Flow nozzle is for that nozzle: a Standard one prints as before. */
    @Test fun aHighFlowNozzleHasValuesOfItsOwn() {
        val s = studio("X1 Carbon", flow = listOf("High Flow"))
        s.setFilamentSetting(0, "nozzle_temperature", "229")
        assertTrue(229 in heats(gcode(done(s)), "M104", "M109"))
        s.chooseNozzleFlow(0, "Standard")
        assertEquals(emptySet(), s.changedFilamentSettings(0))
        assertFalse(229 in heats(gcode(done(s)), "M104", "M109"))
    }
}

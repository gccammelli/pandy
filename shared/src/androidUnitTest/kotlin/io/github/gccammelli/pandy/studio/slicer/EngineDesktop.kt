// SPDX-License-Identifier: MIT
// Copyright (c) Giancarlo Cammelli
package io.github.gccammelli.pandy.studio.slicer

import io.github.gccammelli.pandy.studio.Platform
import io.github.gccammelli.pandy.studio.studio.Studio
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import java.io.File
import java.util.concurrent.TimeUnit
import kotlin.math.ceil
import kotlin.math.floor

/**
 * Studio's platform over a desktop slicer's command line, run as the slicer plugin runs its engine: the same files and
 * arguments, and every log line passed on. Each run gets a temporary folder, deleted when it ends, however it ends.
 *
 * [strict]: the slicer's warnings are not collected, and OrcaSlicer refuses a plate it would warn about.
 * [pandy]: the add-on's own folder for this engine (schema.json, layout.json); a desktop slicer has none.
 */
internal class EngineDesktop(private val engineId: String, private val cli: File, private val resources: File, private val strict: Boolean = false,
                             private val pandy: File? = null) : Platform {
    private val settings = mutableMapOf<String, String>()
    /** Every job run so far, oldest first. */
    val jobs = mutableListOf<SliceJob>()
    lateinit var studio: Studio

    override suspend fun pickModels() = emptyList<Pair<String, ByteArray>>()
    override suspend fun engineInfo() = EngineInfo("desktop", "desktop", "desktop", id = engineId, name = engineId)
    override fun loadSetting(key: String) = settings[key]
    override fun saveSetting(key: String, value: String) { settings[key] = value }
    override suspend fun profiles() = ProfileSource {
        (if (it.startsWith("pandy/") && pandy != null) File(pandy, it.removePrefix("pandy/")) else File(resources, it)).takeIf { f -> f.isFile }?.readText()
    }

    override suspend fun slice(job: SliceJob, onLog: (String) -> Unit): SliceRun = run(job, onLog)

    fun run(job: SliceJob, onLog: (String) -> Unit = {}): SliceRun {
        jobs += job
        val dir = kotlin.io.path.createTempDirectory("pandy-engine").toFile()
        try {
            for ((name, bytes) in job.resolvedFiles(studio.library!!)) File(dir, name).writeBytes(bytes)
            val pb = ProcessBuilder()
            val extra = if (engineId == "orca") registerOrcaPresets(dir, pb) else if (strict) emptyList() else listOf("--debug", "2")
            val started = System.currentTimeMillis()
            val p = pb.command(listOf(cli.path) + job.arguments().let { it.dropLast(1) + tower(job) + extra + it.last() } + listOf("--outputdir", dir.path))
                .directory(dir).redirectErrorStream(true).redirectOutput(File(dir, "log.txt")).start()
            // Exceptions, not assertions: Studio turns them into a failed slice, which the test sees.
            try { check(p.waitFor(if (strict) 10 else 5, TimeUnit.MINUTES)) { "The slicer did not finish." } }
            finally { if (p.isAlive) { p.destroyForcibly(); p.waitFor(30, TimeUnit.SECONDS) } }
            // The plugin's service sends each line cut to 1024 characters.
            val log = File(dir, "log.txt").readLines().map { it.take(1024) }
            log.forEach(onLog)
            val result = File(dir, "result.json").takeIf { it.isFile }?.readText()
            return SliceRun(SliceOutcome.parse(result), p.exitValue(), File(dir, SliceJob.OUTPUT).takeIf { it.isFile }?.readBytes(), System.currentTimeMillis() - started, log, null,
                if (strict) emptyList() else warnings(result, log))
        } finally { dir.deleteRecursively() }
    }

    /** The prime tower's place for a plate with several filaments, as the plugin gives it (its Placement.kt): the back left of what every nozzle reaches. */
    private fun tower(job: SliceJob): List<String> {
        if (job.filaments.size < 2) return emptyList()
        val printer = studio.library!!.preset(job.printer)!!
        fun corners(points: List<String>) = points.map { p -> p.split('x').map { it.toDouble() } }.let { c -> c.minOf { it[0] } to c.maxOf { it[1] } }
        val areas = listOf(corners((printer["printable_area"] as Setting.Many).values)) +
            (printer["extruder_printable_area"] as? Setting.Many)?.values.orEmpty().map { corners(it.split(',')) }
        return listOf("--wipe-tower-x=${ceil(areas.maxOf { it.first }).toInt() + 15}", "--wipe-tower-y=${floor(areas.minOf { it.second }).toInt() - towerRoom(job.printer, job.filaments.size, studio.scene.objects.maxOf { it.worldBounds().size.z })}")
    }

    /** The slicer's own warnings where each engine reports them, as the plugin's SliceWarnings reads them. */
    private fun warnings(result: String?, log: List<String>): List<String> =
        if (engineId == "orca") Json.parseToJsonElement(result!!).jsonObject["warnings"]!!.jsonArray.map {
            // Any other class (a replaced config value) makes the plugin refuse the slice.
            it.jsonObject["class"]!!.jsonPrimitive.content.let { c -> check(c == "slicing_warning_non_critical") { "Orca warning class $c" } }
            it.jsonObject["text"]!!.jsonPrimitive.content
        }
        else log.mapNotNull { it.substringAfter("found NON_CRITICAL slicing warnings: ", "").trim().ifEmpty { null } }

    /** OrcaSlicer resolves presets through its user registry: a version on each preset, the release's caches, links to the job's presets. */
    private fun registerOrcaPresets(dir: File, pb: ProcessBuilder): List<String> {
        val home = File(dir, "home"); val data = File(home, "data"); val system = File(data, "system").apply { mkdirs() }
        File(cli.parentFile, "resources/profiles").listFiles { f -> f.name.endsWith(".opc") }!!.forEach { it.copyTo(File(system, it.name)) }
        for (f in dir.listFiles { f -> f.name.endsWith(".json") }!!) {
            val o = Json.parseToJsonElement(f.readText()) as JsonObject
            f.writeText(JsonObject(o + ("version" to JsonPrimitive("2.5.0"))).toString())
            val kind = when (f.name) { "machine.json" -> "machine"; "process.json" -> "process"; else -> "filament" }
            val name = (o["name"] as JsonPrimitive).content
            File(data, "user/default/$kind/$name.json").apply { parentFile.mkdirs(); java.nio.file.Files.createSymbolicLink(toPath(), f.toPath()) }
        }
        File(home, "runtime").mkdirs()
        pb.environment().putAll(mapOf("HOME" to home.path, "LC_ALL" to "C", "XDG_RUNTIME_DIR" to File(home, "runtime").path))
        return (if (strict) listOf("--strict") else emptyList()) + listOf("--datadir", data.path)
    }

    private companion object {
        /**
         * What the plugin leaves between the tower's front and the back edge, read from its own Placement with each printer's
         * default presets; both engines have the same. Only for [EngineFilamentsTest]'s plates: 6 to 14 mm tall (four
         * filaments: 6 mm), or 80 mm. Another plate needs its number read there first.
         */
        fun towerRoom(printer: String, filaments: Int, height: Float): Int = when (val plate = printer.removePrefix("Bambu Lab ").substringBefore(" 0.4 nozzle") to filaments) {
            "H2D" to 2, "X2D" to 2 -> if (height > 20f) 41 else 36
            "P3C" to 2 -> 45
            "H2D" to 4 -> 46
            "X1 Carbon" to 2, "P1S" to 2, "P2S" to 2, "A1" to 2, "A1 mini" to 2, "H2S" to 2 -> 36
            "X1 Carbon" to 3 -> 40
            "X1 Carbon" to 4, "A1 mini" to 4 -> 44
            else -> error("No tower room known for $plate")
        }
    }
}

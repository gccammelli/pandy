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
            val p = pb.command(listOf(cli.path) + job.arguments().let { it.dropLast(1) + extra + it.last() } + listOf("--outputdir", dir.path))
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
}

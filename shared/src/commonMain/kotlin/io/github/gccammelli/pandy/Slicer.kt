package io.github.gccammelli.pandy

import io.github.gccammelli.pandy.studio.slicer.EngineChoice
import io.ktor.client.HttpClient
import io.ktor.client.network.sockets.ConnectTimeoutException
import io.ktor.client.plugins.HttpRequestTimeoutException
import io.ktor.client.plugins.HttpTimeout
import kotlinx.coroutines.CancellationException
import io.ktor.client.network.sockets.SocketTimeoutException
import io.ktor.client.plugins.timeout
import io.ktor.client.request.get
import io.ktor.client.request.header
import io.ktor.client.request.prepareGet
import io.ktor.client.request.post
import io.ktor.client.request.setBody
import io.ktor.client.statement.bodyAsText
import io.ktor.client.statement.bodyAsChannel
import io.ktor.client.statement.readRawBytes
import io.ktor.utils.io.readAvailable
import io.ktor.http.HttpHeaders
import io.ktor.http.URLBuilder
import io.ktor.http.Url
import io.ktor.http.takeFrom
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import kotlin.math.roundToInt

/*
 * Printing MakerWorld models: the model's 3MF project is sliced by Pandy Slicer (Bambu Studio's command line in a
 * container: slicer/ in this repository), which also puts the result on the printer; then Pandy starts it like any
 * other print. See docs/slicer.md.
 */

const val SLICER_PORT = 8737
private const val MAX_DOWNLOAD_BYTES = 64 * 1024 * 1024

private val slicerHttp = HttpClient {
    install(HttpTimeout) { connectTimeoutMillis = 15_000; requestTimeoutMillis = 20 * 60_000; socketTimeoutMillis = 20 * 60_000 }
    expectSuccess = false
}.localOnlyCleartext()

/** The slicer every Pandy Slicer has, and what it uses when nothing else was chosen. */
const val DEFAULT_ENGINE = "bambu"
private const val ORCA_ENGINE = "orca"

/** How Pandy calls a slicer. */
fun engineName(id: String) = if (id == ORCA_ENGINE) "OrcaSlicer" else "Bambu Studio"

/** What GET /health says: the version, and the slicers Pandy offers. None with Bambu Studio alone, or with Pandy Slicer 1.8.0. */
data class SlicerHealth(val version: String, val engines: List<EngineChoice>) {
    val orca get() = engines.firstOrNull { it.id == ORCA_ENGINE }
    val offersOrca get() = orca != null
}

private const val ENGINE_GONE = "OrcaSlicer is chosen, but this Pandy Slicer doesn't offer it. Update the add-on, or choose Bambu Studio in Me › Settings › Slicer for model prints."
private const val RACK_ENGINE_BLOCK = "OrcaSlicer has no profiles for the H3C and P3C. Choose Bambu Studio in Me › Settings › Slicer for model prints."
private const val ENGINE_UNCONFIRMED = "The slicer did not confirm that OrcaSlicer sliced this plate, so it isn't printed. Update Pandy Slicer and try again."

/** One plate of a sliced file, as Pandy Slicer reports it. */
data class SlicedPlate(val index: Int, val seconds: Int, val grams: Double, val filaments: List<Map<String, String>>)

/** The slicer's warnings in a slice reply (floating regions, for instance). Slicers from before they were passed on send none. */
internal fun slicerWarnings(reply: JsonObject): List<String> = (reply["warnings"] as? JsonArray).orEmpty()
    .mapNotNull { w -> (w as? JsonPrimitive)?.takeIf { it.isString }?.content?.trim()?.take(500)?.ifEmpty { null } }.distinct().take(20)

/**
 * Pandy Slicer, reached at [url] (Docker, or any slicer with an address), or through Home Assistant [ha]: its add-on's
 * ingress path on Home Assistant's own address, so Pandy needs only its Home Assistant connection.
 */
class SlicerClient(
    url: String?, private val token: String?, private val ha: HaBackend? = null,
    private val http: HttpClient = slicerHttp,
    private val storageFactory: (LanConfig) -> PrinterStorage = ::printerStorage,
) {
    val base = url?.trim()?.trimEnd('/')?.let { if ("://" in it) it else "http://$it" }?.let { if (Regex(""":\d+$""").containsMatchIn(it.substringAfter("://"))) it else "$it:$SLICER_PORT" }
    val viaHa get() = ha != null && base == null

    /** Where to send requests, and the ingress session cookie when it's through Home Assistant. */
    private suspend fun target(): Pair<String, String?> = ha?.takeIf { base == null }?.slicerIngress() ?: ((base ?: throw ApiException("Set up Pandy Slicer in Me › Settings")) to null)

    private fun io.ktor.client.request.HttpRequestBuilder.auth(cookie: String?) {
        if (cookie != null) header("Cookie", "ingress_session=$cookie")
        else if (!token.isNullOrBlank()) header("Authorization", "Bearer $token")
    }

    /** Bambu Studio's version, if the slicer answers. */
    suspend fun health(): String = info().version

    /** The slicer's version and engines, if it answers. */
    suspend fun info(): SlicerHealth {
        val (at, cookie) = target()
        return info(at, cookie)
    }

    private suspend fun info(at: String, cookie: String?): SlicerHealth {
        val r = http.get("$at/health") { auth(cookie) }
        val o = runCatching { json.parseToJsonElement(r.bodyAsText()).jsonObject }.getOrNull()
        if (r.status.value == 401) throw ApiException(if (cookie != null) "Home Assistant didn't let Pandy in to the slicer" else "The slicer wants a different token")
        if (r.status.value != 200 || o == null) throw ApiException(if (cookie != null) "The Pandy Slicer add-on didn't answer: is it started?" else "No Pandy Slicer at $base")
        // Pandy Slicer 1.8.0 lists OrcaSlicer but slices a plain model for the wrong build plate: it says plain_plates once fixed.
        val listed = if (o.s("plain_plates") == "true") (o["engines"] as? JsonArray).orEmpty() else emptyList()
        val engines = listed.mapNotNull { e ->
            val engine = e as? JsonObject ?: return@mapNotNull null
            val id = engine.s("id") ?: return@mapNotNull null
            EngineChoice(id, engine.s("name") ?: engineName(id), engine.s("version") ?: "?")
        }
        return SlicerHealth(o.s("version") ?: "?", engines)
    }

    /** The slicer advertises only settings it can validate and apply. Older versions have no settings endpoint. */
    suspend fun settings(): List<SlicerSetting> {
        val (at, cookie) = target()
        return parseSlicerSettings(capabilities(at, cookie))
    }

    /** Whether the slicer can slice a project for the loaded spools instead of the designer's filaments; older versions don't say. */
    suspend fun slicesForSpools(): Boolean {
        val (at, cookie) = target()
        return capabilities(at, cookie).s("filaments") == "true"
    }

    private suspend fun capabilities(at: String, cookie: String?): JsonObject {
        val r = http.get("$at/settings") { auth(cookie) }
        if (r.status.value == 404) throw ApiException("Update Pandy Slicer to use advanced slicer settings.")
        if (r.status.value == 401) throw ApiException(if (cookie != null) "Home Assistant didn't let Pandy in to the slicer" else "The slicer wants a different token")
        if (r.status.value != 200) throw ApiException(slicerFailure(r.status.value))
        return runCatching { json.parseToJsonElement(r.bodyAsText()).jsonObject }.getOrNull()
            ?: throw ApiException("Pandy Slicer returned unsupported settings. Update the slicer and try again.")
    }

    /**
     * Slices [plate] of a 3MF (a plain model prints in [filamentType] and [filamentColor]) and puts it on the printer [to].
     * Returns its path there, the plate's details and the slicer's warnings, which can come without the details. The
     * printer's access code goes to the slicer only through Home Assistant over HTTPS; otherwise Pandy downloads the
     * sliced file and sends it to the printer itself, over FTPS.
     */
    suspend fun sliceAndUpload(data: ByteArray, plate: Int, name: String, to: LanConfig, printer: String? = null, bedType: String = "auto",
                                filamentType: String? = null, filamentColor: String? = null, settings: Map<String, String> = emptyMap(),
                                /** The spools to slice a project for, one entry per project filament; null keeps the designer's. */
                                filaments: List<SpoolProfile?> = emptyList(),
                                /** The slicer to use. Anything but [DEFAULT_ENGINE] must be offered and confirmed, or nothing prints. */
                                engine: String = DEFAULT_ENGINE,
                                /** Told what an H3C or P3C print needs from its hotends, read from the sliced file. */
                                onRackJob: (RackJob?) -> Unit = {}): Triple<String, SlicedPlate?, List<String>> {
        // For the hotend rack the file is read here, so it comes back to the phone instead of going straight to the printer.
        val rack = isToolRack(to.model)
        if (rack && engine != DEFAULT_ENGINE) throw ApiException(RACK_ENGINE_BLOCK)
        val printerParam = printer?.let { "&printer=${it.encodeURLParam()}" }.orEmpty()
        val bed = "&bed_type=${bedType.encodeURLParam()}"
        val (at, cookie) = target()
        // Asked first: an older slicer ignores the choice, and through ingress it would already have put its file on the printer.
        if (engine != DEFAULT_ENGINE && info(at, cookie).engines.none { it.id == engine }) throw ApiException(ENGINE_GONE)
        fun engineConfirmed(o: JsonObject?) = engine == DEFAULT_ENGINE || o?.s("engine") == engine
        if (settings.isNotEmpty()) {
            val available = parseSlicerSettings(capabilities(at, cookie)).associateBy { it.key }
            if (settings.any { (key, value) -> available[key]?.valid(value) != true })
                throw ApiException("A selected slicer setting is no longer supported. Review the advanced settings.")
        }
        val settingsHeader = settings.takeIf { it.isNotEmpty() }?.let { values ->
            JsonObject(values.mapValues { JsonPrimitive(it.value) }).toString()
        }
        // A plain model (an STL) has no filament of its own: the slicer prints it in the chosen type and colour.
        fun optional(key: String, value: String?) = if (value.isNullOrBlank()) "" else "&$key=${value.encodeURLParam()}"
        val filament = optional("filament_type", filamentType) + optional("filament_color", filamentColor) +
            optional("filaments", filaments.takeIf { it.isNotEmpty() }?.let { spoolProfilesJson(it).toString() })
        val chosenEngine = if (engine == DEFAULT_ENGINE) "" else "&engine=${engine.encodeURLParam()}"
        val query = "plate=$plate&name=${name.encodeURLParam()}$printerParam$bed$filament$chosenEngine"
        if (rack || cookie == null || !at.startsWith("https://", ignoreCase = true)) {
            val r = http.post("$at/slice?$query") { auth(cookie); settingsHeader?.let { header("X-Pandy-Slicer-Settings", it) }; setBody(data) }
            if (r.status.value != 200) {
                val o = runCatching { json.parseToJsonElement(r.bodyAsText()).jsonObject }.getOrNull()
                throw ApiException(o?.s("error") ?: slicerFailure(r.status.value))
            }
            val sliced = r.readRawBytes()
            val info = runCatching { json.parseToJsonElement(r.headers["X-Pandy-Result"].orEmpty()).jsonObject }.getOrNull()
            if (!engineConfirmed(info)) throw ApiException(ENGINE_UNCONFIRMED)
            if (!settingsConfirmed(info, settings)) throw ApiException("The slicer did not confirm the advanced settings. Update Pandy Slicer and try again.")
            if (!spoolsConfirmed(info, filaments)) throw ApiException(SPOOLS_UNCONFIRMED)
            val unchecked = if (checkSliced(sliced, plate)) emptyList() else listOf(SLICED_UNCHECKED)
            if (rack) onRackJob(rackJob(sliced, plate))
            val file = slicedFileName(r.headers[HttpHeaders.ContentDisposition])
            val remotePath = storageFactory(to).uploadPrint(to.serial, file, sliced, usbStorage = hasUsbStorage(to.model))
            return Triple(remotePath, info?.let { firstPlate(it, plate) }, info?.let(::slicerWarnings).orEmpty() + unchecked)
        }
        val r = http.post("$at/slice?$query&upload=1") {
            auth(cookie)
            settingsHeader?.let { header("X-Pandy-Slicer-Settings", it) }
            header("X-Printer-Ip", to.ip); header("X-Printer-Serial", to.serial); header("X-Printer-Code", to.code)
            setBody(data)
        }
        val o = runCatching { json.parseToJsonElement(r.bodyAsText()).jsonObject }.getOrNull()
        if (r.status.value != 200 || o == null) throw ApiException(o?.s("error") ?: slicerFailure(r.status.value))
        if (!engineConfirmed(o)) throw ApiException(ENGINE_UNCONFIRMED)
        if (!settingsConfirmed(o, settings)) throw ApiException("The slicer did not confirm the advanced settings. Update Pandy Slicer and try again.")
        if (!spoolsConfirmed(o, filaments)) throw ApiException(SPOOLS_UNCONFIRMED)
        return Triple(o.s("path") ?: throw ApiException("The slicer didn't say where it put the file"), firstPlate(o, plate), slicerWarnings(o))
    }

    private fun firstPlate(o: JsonObject, plate: Int): SlicedPlate? = ((o["plates"] as? JsonArray)?.firstOrNull() as? JsonObject)?.let {
        SlicedPlate(it.s("index")?.toIntOrNull() ?: plate, it.s("seconds")?.toIntOrNull() ?: 0, it.s("grams")?.toDoubleOrNull() ?: 0.0,
            (it["filaments"] as? JsonArray).orEmpty().mapNotNull { f -> (f as? JsonObject)?.mapValues { (_, v) -> (v as? JsonPrimitive)?.contentOrNull.orEmpty() } })
    }
}

private const val SPOOLS_UNCONFIRMED = "The slicer did not confirm the loaded filament's settings. Update Pandy Slicer and try again."
internal const val SLICED_UNCHECKED = "Pandy couldn't check this file for collisions: it is too large."

/** What to tell the user about a failure: its message, or the exception itself when it has none. */
fun failureText(e: Throwable) = e.message ?: e.toString()

/** The success line of the slicer check: which route answered, since the add-on needs no address or token and a typed address overrides it. */
fun slicerConnected(viaHa: Boolean, version: String, orcaVersion: String? = null): String {
    val slicers = "Bambu Studio $version" + orcaVersion?.let { " and OrcaSlicer $it" }.orEmpty()
    return if (viaHa) "Connected through the Home Assistant add-on: $slicers" else "Connected: $slicers"
}

/** What an error status without the slicer's own message means: a proxy (Home Assistant's ingress, a reverse proxy) found nothing answering. */
internal fun slicerFailure(status: Int) = when (status) {
    502, 503, 504 -> "Pandy Slicer isn't answering (HTTP $status). If its add-on was just updated or restarted, give it a minute; otherwise check the add-on's log."
    else -> "The slicer answered HTTP $status"
}

/** The sliced file's name from the slicer's Content-Disposition, reduced to a plain name for the printer's /cache. */
fun slicedFileName(disposition: String?): String {
    val raw = disposition?.let { Regex("filename=\"([^\"]+)\"").find(it)?.groupValues?.get(1) }.orEmpty()
    val name = raw.substringAfterLast('/').substringAfterLast('\\').filter { it.isLetterOrDigit() || it in " ._()+-" }.trim()
    return if (name.endsWith(".gcode.3mf") && !name.startsWith(".")) name else "model.gcode.3mf"
}

/** The Pandy Slicer add-on's address through Home Assistant's ingress, and a fresh ingress session for it. */
suspend fun HaBackend.slicerIngress(): Pair<String, String> {
    fun supervisor(endpoint: String, method: String) = buildJsonObject { put("type", "supervisor/api"); put("endpoint", endpoint); put("method", method) }
    val addons = try { ws(listOf(supervisor("/addons", "get"))).first() as? JsonObject }
        catch (e: ApiException) { throw ApiException("Pandy's Home Assistant user must be an administrator to use the slicer add-on (${e.message})") }
    val slug = (addons?.a("addons")).orEmpty().mapNotNull { (it as? JsonObject)?.s("slug") }.firstOrNull { it == "pandy_slicer" || it.endsWith("_pandy_slicer") }
        ?: throw ApiException("Install the Pandy Slicer add-on in Home Assistant")
    val (info, session) = ws(listOf(supervisor("/addons/$slug/info", "get"), supervisor("/ingress/session", "post"))).map { it as? JsonObject }
    if (info?.s("state") != "started") throw ApiException("Start the Pandy Slicer add-on in Home Assistant")
    val entry = info.s("ingress_entry") ?: throw ApiException("Update the Pandy Slicer add-on in Home Assistant")
    return base + entry to (session?.s("session") ?: throw ApiException("Home Assistant didn't open a session for the slicer"))
}

/** Percent-encodes a query value (UTF-8; letters, digits and -_.~ stay). */
fun String.encodeURLParam(): String = encodeToByteArray().joinToString("") { b ->
    val c = b.toInt().toChar()
    if (b >= 0 && (c.isLetterOrDigit() || c in "-_.~")) "$c" else "%" + (b.toInt() and 0xFF).toString(16).uppercase().padStart(2, '0')
}
private fun JsonArray?.orEmpty() = this ?: JsonArray(emptyList())

/** Model downloads follow redirects by hand, so the site's cookies never go to a host they weren't made for. */
private val downloadHttp = HttpClient {
    install(HttpTimeout) { connectTimeoutMillis = 15_000; requestTimeoutMillis = 20 * 60_000; socketTimeoutMillis = 20 * 60_000 }
    expectSuccess = false
    followRedirects = false
}.localOnlyCleartext()

private const val MAX_REDIRECTS = 5

/** Fetches a model file (with the web view's cookies, for files behind the sign-in; they go only to the address's own host). */
suspend fun download(url: String, cookies: String?): ByteArray = try {
    var target = url
    var cookie = cookies?.takeIf { it.isNotBlank() }
    val host = Url(url).host
    var redirects = 0
    var bytes: ByteArray? = null
    while (bytes == null) {
        // The client's 20-minute limits suit slicing; a stalled model download must fail in seconds, not look like a hang.
        val sent = cookie
        val (next, body) = downloadHttp.prepareGet(target) {
            timeout { connectTimeoutMillis = 15_000; socketTimeoutMillis = downloadStallMillis; requestTimeoutMillis = 5 * 60_000 }
            if (sent != null) header("Cookie", sent)
        }.execute { r ->
            val location = r.headers[HttpHeaders.Location]
            if (r.status.value in setOf(301, 302, 303, 307, 308) && location != null) return@execute location to null
            if (r.status.value !in 200..299) throw ApiException("The download failed (HTTP ${r.status.value})")
            r.headers[HttpHeaders.ContentLength]?.toLongOrNull()?.takeIf { it > MAX_DOWNLOAD_BYTES }?.let {
                throw ApiException("The download is too large (64 MiB maximum)")
            }
            val channel = r.bodyAsChannel()
            val result = GrowingBytes()
            val buffer = ByteArray(64 * 1024)
            var total = 0
            while (true) {
                val n = channel.readAvailable(buffer, 0, buffer.size)
                if (n == -1) break
                if (total > MAX_DOWNLOAD_BYTES - n) throw ApiException("The download is too large (64 MiB maximum)")
                result.append(buffer, n)
                total += n
            }
            null to result.toByteArray()
        }
        if (body != null) bytes = body else {
            if (++redirects > MAX_REDIRECTS) throw ApiException("The download redirected too many times")
            val resolved = URLBuilder(target).takeFrom(next!!).build()
            if (!resolved.host.equals(host, ignoreCase = true)) cookie = null
            target = resolved.toString()
        }
    }
    bytes
} catch (e: Exception) {
    // Transport errors name the (signed) URL; show a plain message instead.
    if (e is CancellationException || e is ApiException) throw e
    throw ApiException(if (e.timedOut()) "The download stalled or timed out. Check your connection and try again." else "The download failed. Check your connection and try again.")
}

internal fun Throwable.timedOut() = generateSequence(this) { it.cause }.any {
    it is HttpRequestTimeoutException || it is ConnectTimeoutException || it is SocketTimeoutException || it.message?.startsWith("Socket timeout has expired") == true
}

/** How long a model download may go without data before it fails (a variable only so tests needn't wait). */
internal var downloadStallMillis = 30_000L

internal class GrowingBytes {
    private var bytes = ByteArray(64 * 1024)
    var size = 0
        private set

    fun append(source: ByteArray, count: Int) {
        if (size + count > bytes.size) bytes = bytes.copyOf(maxOf(bytes.size * 2, size + count))
        source.copyInto(bytes, size, 0, count)
        size += count
    }

    fun toByteArray() = if (size == bytes.size) bytes else bytes.copyOf(size)
}

// ---------- 3MF projects ----------

/**
 * A plate of a project: [index] as Bambu Studio numbers them, its name and picture if the project has them. [filaments]: the
 * project filaments (from 1) it prints with, null when the file doesn't say.
 */
data class ProjectPlate(val index: Int, val name: String, val picture: ByteArray?, val seconds: Int? = null, val grams: Double? = null, val parts: Int? = null, val bedType: String? = null, val filaments: Set<Int>? = null)

/** What Pandy shows before printing a project: its plates, the printer it was made for, its filaments. */
data class PreviewVertex(val x: Float, val y: Float, val z: Float)
data class PreviewTriangle(val a: PreviewVertex, val b: PreviewVertex, val c: PreviewVertex, val material: Int? = null)
data class PreviewMesh(val triangles: List<PreviewTriangle>)

data class Project(val plates: List<ProjectPlate>, val printerModel: String?, val filaments: List<Pair<String, String>>, val sliced: Boolean,
                   val profileName: String? = null, val profileSummary: String? = null, val mesh: PreviewMesh? = null,
                   val meshes: Map<Int, PreviewMesh> = emptyMap(), val nozzleTemps: List<Int> = emptyList(), val bedTemps: Map<String, List<Int>> = emptyMap()) {
    /** "220 °C nozzle, 55 °C bed": what the project's profile gives filament [i] on [plate] ("textured_plate"), as far as it says.
     *  Null for a plate that prints several filaments: its bed takes the hottest one's temperature. */
    fun temperatures(i: Int, plate: String?): String? =
        listOfNotNull(nozzleTemps.getOrNull(i)?.let { "$it °C nozzle" }, plate?.let(bedTemps::get)?.getOrNull(i)?.takeIf { it > 0 }?.let { "$it °C bed" }).joinToString().ifEmpty { null }
}

private suspend fun ByteArray.entry(vararg names: String) =
    zipEntry(size.toLong(), names.map { Regex(it) }) { o, l -> copyOfRange(o.toInt(), (o + l).toInt().coerceAtMost(size)) }?.second

private suspend fun ByteArray.boundedEntry(maxSize: Long, vararg names: String) =
    zipEntry(size.toLong(), names.map { Regex(it) }, maxSize) { o, l -> copyOfRange(o.toInt(), (o + l).toInt().coerceAtMost(size)) }?.second

/** The plate pictures and settings are quick; [preview] adds the 3D meshes, which can take long on big models (use [readPreviewMeshes] later instead). */
suspend fun readProject(data: ByteArray, preview: Boolean = true): Project {
    if (data.size < 4 || data[0] != 'P'.code.toByte() || data[1] != 'K'.code.toByte()) throw ApiException("That download isn't a 3MF project")
    val settings = data.entry("Metadata/project_settings\\.config")?.decodeToString()?.let { runCatching { json.parseToJsonElement(it).jsonObject }.getOrNull() }
    fun list(k: String) = (settings?.get(k) as? JsonArray)?.mapNotNull { (it as? JsonPrimitive)?.contentOrNull }.orEmpty()
    val types = list("filament_type")
    val colours = list("filament_colour")
    // One value per filament; files for printers with several nozzle types hold more, which are only clear when there is one filament.
    fun temps(k: String) = list(k).map { it.toIntOrNull() ?: 0 }.let { all -> if (all.size == types.size) all else if (types.size == 1) all.take(1) else emptyList() }
    val model = data.entry("Metadata/model_settings\\.config")?.decodeToString().orEmpty()
    val defaultBed = settings?.s("curr_bed_type")
    val plateIds = XML_PLATE.findAll(model).mapNotNull { match ->
        val meta = xmlMetadata(match.groupValues[1])
        meta["plater_id"]?.toIntOrNull()?.let { Triple(it, meta["plater_name"].orEmpty(), meta["curr_bed_type"] ?: meta["bed_type"] ?: defaultBed) }
    }.toList().ifEmpty { listOf(Triple(1, "", null)) }
    val sliceInfo = data.entry("Metadata/slice_info\\.config")?.decodeToString()
    val plates = mutableListOf<ProjectPlate>()
    for ((i, n, bedType) in plateIds) {
        val metrics = sliceInfo?.let { sliceInfoMetrics(it, i) } ?: plateMetrics(data.entry("Metadata/plate_${i}\\.gcode"))
        plates += ProjectPlate(i, n, data.entry("Metadata/plate_${i}\\.png"), metrics.seconds, metrics.grams, metrics.parts, bedType, metrics.filaments)
    }
    val profileSummary = listOfNotNull(
        settings?.s("layer_height")?.toDoubleOrNull()?.let { "${decimal(it)} mm layer" },
        settings?.s("wall_loops")?.toIntOrNull()?.let { "$it walls" },
        settings?.s("sparse_infill_density")?.let { density(it) }
    ).takeIf { it.isNotEmpty() }?.joinToString(", ")
    val meshes = if (preview) readPreviewMeshes(data, model) else emptyMap()
    val mesh = meshes[plateIds.first().first] ?: meshes.values.firstOrNull()
    return Project(plates, (settings?.get("printer_model") as? JsonPrimitive)?.contentOrNull, types.mapIndexed { i, t -> t to (colours.getOrNull(i) ?: "#888888") },
        sliceInfo != null || data.entry("Metadata/plate_\\d+\\.gcode\\.md5") != null,
        settings?.s("profile_name")?.takeIf { it.isNotBlank() }, profileSummary, mesh, meshes,
        temps("nozzle_temperature").takeIf { all -> all.all { it > 0 } }.orEmpty(), listOf("cool_plate", "eng_plate", "hot_plate", "textured_plate", "supertack_plate").associateWith { temps("${it}_temp") })
}

/** The 3D preview meshes of a project, by plate. Slow on big models, so the Print sheet loads them only when the preview opens. */
suspend fun readPreviewMeshes(data: ByteArray, modelSettings: String? = null): Map<Int, PreviewMesh> {
    val model = modelSettings ?: data.entry("Metadata/model_settings\\.config")?.decodeToString().orEmpty()
    val model3d = data.boundedEntry(MAX_PREVIEW_ENTRY_BYTES, Regex.escape(ROOT_MODEL_PATH))?.decodeToString() ?: return emptyMap()
    val modelSources = mutableMapOf(ROOT_MODEL_PATH to xmlObjects(model3d))
    componentPaths(model3d).forEach { path ->
        data.boundedEntry(MAX_PREVIEW_ENTRY_BYTES, Regex.escape(path))?.decodeToString()?.let { modelSources[path] = xmlObjects(it) }
    }
    return previewMeshes(model3d, modelSources, plateObjectIds(model), objectExtruders(model))
}

/** Reads a single plate's 3D preview mesh via random-access zip reads, without downloading the entire 3MF. */
suspend fun readPreviewMesh(totalSize: Long, plate: Int?, fetch: suspend (offset: Long, len: Int) -> ByteArray): PreviewMesh? {
    suspend fun entry(vararg names: String) =
        zipEntry(totalSize, names.map { Regex(it, RegexOption.IGNORE_CASE) }, MAX_PREVIEW_ENTRY_BYTES, fetch)?.second?.decodeToString()
    val model3d = entry(Regex.escape(ROOT_MODEL_PATH), ".*/3dmodel\\.model") ?: return null
    val modelSettings = entry("Metadata/model_settings\\.config").orEmpty()
    val modelSources = mutableMapOf(ROOT_MODEL_PATH to xmlObjects(model3d))
    componentPaths(model3d).forEach { path ->
        entry(Regex.escape(path))?.let { modelSources[path] = xmlObjects(it) }
    }
    val plates = plateObjectIds(modelSettings)
    return pickPlateMesh(previewMeshes(model3d, modelSources, plates, objectExtruders(modelSettings)), plate, plates.size)
}

/** The same from a 3MF already in memory. */
suspend fun readPreviewMesh(data: ByteArray, plate: Int?): PreviewMesh? =
    readPreviewMesh(data.size.toLong(), plate) { o, l -> data.copyOfRange(o.toInt().coerceIn(0, data.size), (o + l).coerceIn(0L, data.size.toLong()).toInt()) }

/**
 * The plate's mesh. Without a plate number that names one, only a file with a single plate ([plates] of them have
 * parts) is unambiguous: another plate's model is never shown as this print.
 */
internal fun pickPlateMesh(meshes: Map<Int, PreviewMesh>, plate: Int?, plates: Int): PreviewMesh? =
    plate?.let { meshes[it] } ?: meshes.values.singleOrNull()?.takeIf { plates <= 1 }

internal const val MAX_PREVIEW_3MF_BYTES = 16L * 1024 * 1024
private const val MAX_PREVIEW_TRIANGLES = 20_000
private const val MAX_PREVIEW_ENTRY_BYTES = 8L * 1024 * 1024
private const val ROOT_MODEL_PATH = "3D/3dmodel.model"
private val XML_OBJECT = Regex("""(?s)<object\b([^>]*)>(.*?)</object>""")
private val XML_COMPONENT = Regex("""<component\b([^>]*)/?>""")
private val XML_ITEM = Regex("""<item\b([^>]*)/?>""")
private val XML_METADATA = Regex("""<metadata\b([^>]*)/?>""")
private val XML_PLATE = Regex("""(?s)<plate\b[^>]*>(.*?)</plate>""")
private val WHITESPACE = Regex("""\s+""")

internal fun xmlAttr(text: String, name: String): String? {
    var from = 0
    while (true) {
        val at = text.indexOf(name, from)
        if (at < 0) return null
        val before = text.getOrNull(at - 1)
        val equals = at + name.length
        if ((before == null || before.isWhitespace()) && text.getOrNull(equals) == '=') {
            val quote = text.getOrNull(equals + 1)
            if (quote == '"' || quote == '\'') {
                val start = equals + 2
                val end = text.indexOf(quote, start)
                if (end >= 0) return text.substring(start, end)
            }
        }
        from = at + name.length
    }
}

private fun xmlMetadata(body: String): Map<String, String> = XML_METADATA.findAll(body).mapNotNull { match ->
    val attrs = match.groupValues[1]
    val key = xmlAttr(attrs, "key") ?: return@mapNotNull null
    key to (xmlAttr(attrs, "value") ?: "")
}.toMap()

// Meshes run to megabytes, where regexes crawl (minutes on a phone); these scan with indexOf, once through.
private fun xmlObjects(xml: String): Map<Int, String> {
    val out = mutableMapOf<Int, String>()
    var at = xml.indexOf("<object")
    while (at >= 0) {
        val tagEnd = xml.indexOf('>', at)
        val close = if (tagEnd < 0) -1 else xml.indexOf("</object>", tagEnd)
        if (close < 0) break
        if (xml[tagEnd - 1] == '/') { at = xml.indexOf("<object", tagEnd); continue } // self-closing: no body, don't pair it with the next </object>
        if (xml[at + 7].isWhitespace()) xmlAttr(xml.substring(at + 7, tagEnd), "id")?.toIntOrNull()?.let { out[it] = xml.substring(tagEnd + 1, close) }
        at = xml.indexOf("<object", close)
    }
    return out
}

private fun xmlMesh(body: String): String? {
    var at = body.indexOf("<mesh")
    while (at >= 0 && body.getOrNull(at + 5)?.let { it == '>' || it.isWhitespace() } != true) at = body.indexOf("<mesh", at + 5)
    if (at < 0) return null
    val tagEnd = body.indexOf('>', at)
    val close = if (tagEnd < 0) -1 else body.indexOf("</mesh>", tagEnd)
    return if (close < 0) null else body.substring(tagEnd + 1, close)
}

/** Calls [block] with the attributes of each `<name …>` tag of [xml], until it returns false. */
private inline fun eachTag(xml: String, name: String, block: (String) -> Boolean) {
    val open = "<$name"
    var at = xml.indexOf(open)
    while (at >= 0) {
        val after = at + open.length
        val end = xml.indexOf('>', after)
        if (end < 0) return
        if (xml[after].let { it == '/' || it == '>' || it.isWhitespace() } && !block(xml.substring(after, end))) return
        at = xml.indexOf(open, end)
    }
}

private fun componentPaths(xml: String): List<String> = XML_COMPONENT.findAll(xml).mapNotNull { match ->
    xmlAttr(match.groupValues[1], "p:path")?.trim()?.removePrefix("/")
}.distinct().toList()

private fun objectExtruders(xml: String): Map<Int, Int> = XML_OBJECT.findAll(xml).mapNotNull { match ->
    val id = xmlAttr(match.groupValues[1], "id")?.toIntOrNull() ?: return@mapNotNull null
    val extruder = xmlMetadata(match.groupValues[2].substringBefore("<part"))["extruder"]?.toIntOrNull()?.minus(1) ?: return@mapNotNull null
    id to extruder
}.toMap()

private fun plateObjectIds(xml: String): Map<Int, Set<Int>> = XML_PLATE.findAll(xml).mapNotNull { match ->
    val meta = xmlMetadata(match.groupValues[1])
    val plate = meta["plater_id"]?.toIntOrNull() ?: return@mapNotNull null
    val objects = Regex("""(?s)<model_instance\b[^>]*>(.*?)</model_instance>""").findAll(match.groupValues[1]).flatMap { instance ->
        xmlMetadata(instance.groupValues[1])["object_id"]?.toIntOrNull()?.let { sequenceOf(it) } ?: emptySequence()
    }.toSet()
    if (objects.isEmpty()) return@mapNotNull null
    plate to objects
}.toMap()

private fun identityTransform() = floatArrayOf(1f, 0f, 0f, 0f, 1f, 0f, 0f, 0f, 1f, 0f, 0f, 0f)

private fun parseTransform(raw: String?): FloatArray {
    val values = raw?.trim()?.split(WHITESPACE)?.mapNotNull(String::toFloatOrNull)
    return if (values?.size == 12) floatArrayOf(
        values[0], values[3], values[6], values[1], values[4], values[7], values[2], values[5], values[8], values[9], values[10], values[11]
    ) else identityTransform()
}

private fun multiply(parent: FloatArray, local: FloatArray): FloatArray {
    val result = FloatArray(12)
    for (row in 0..2) for (column in 0..2) {
        result[row * 3 + column] = parent[row * 3] * local[column] + parent[row * 3 + 1] * local[3 + column] + parent[row * 3 + 2] * local[6 + column]
    }
    for (row in 0..2) result[9 + row] = parent[row * 3] * local[9] + parent[row * 3 + 1] * local[10] + parent[row * 3 + 2] * local[11] + parent[9 + row]
    return result
}

private fun applyTransform(v: PreviewVertex, t: FloatArray) = PreviewVertex(
    t[0] * v.x + t[1] * v.y + t[2] * v.z + t[9],
    t[3] * v.x + t[4] * v.y + t[5] * v.z + t[10],
    t[6] * v.x + t[7] * v.y + t[8] * v.z + t[11],
)

private fun appendMesh(body: String, transform: FloatArray, out: MutableList<PreviewTriangle>, defaultMaterial: Int?) {
    val vertices = ArrayList<PreviewVertex?>()
    eachTag(body, "vertex") { attrs ->
        val x = xmlAttr(attrs, "x")?.toFloatOrNull(); val y = xmlAttr(attrs, "y")?.toFloatOrNull(); val z = xmlAttr(attrs, "z")?.toFloatOrNull()
        vertices += if (x != null && y != null && z != null) PreviewVertex(x, y, z) else null
        true
    }
    eachTag(body, "triangle") { attrs ->
        val a = xmlAttr(attrs, "v1")?.toIntOrNull()?.let(vertices::getOrNull)
        val b = xmlAttr(attrs, "v2")?.toIntOrNull()?.let(vertices::getOrNull)
        val c = xmlAttr(attrs, "v3")?.toIntOrNull()?.let(vertices::getOrNull)
        if (a != null && b != null && c != null) out += PreviewTriangle(applyTransform(a, transform), applyTransform(b, transform), applyTransform(c, transform),
            xmlAttr(attrs, "p1")?.toIntOrNull() ?: defaultMaterial)
        out.size < MAX_PREVIEW_TRIANGLES
    }
}

private fun appendObject(id: Int, source: String, transform: FloatArray, sources: Map<String, Map<Int, String>>, out: MutableList<PreviewTriangle>, objectMaterials: Map<Int, Int>, defaultMaterial: Int? = null, depth: Int = 0) {
    if (depth > 8 || out.size >= MAX_PREVIEW_TRIANGLES) return
    val body = sources[source]?.get(id) ?: return
    val ownMaterial = objectMaterials[id]?.takeIf { source == ROOT_MODEL_PATH }
    val mesh = xmlMesh(body)
    if (mesh != null) {
        appendMesh(mesh, transform, out, ownMaterial ?: defaultMaterial)
        return
    }
    for (component in XML_COMPONENT.findAll(body)) {
        if (out.size >= MAX_PREVIEW_TRIANGLES) break
        val attrs = component.groupValues[1]
        val child = xmlAttr(attrs, "objectid")?.toIntOrNull() ?: continue
        val path = xmlAttr(attrs, "p:path")?.trim()?.removePrefix("/") ?: source
        appendObject(child, path, multiply(transform, parseTransform(xmlAttr(attrs, "transform"))), sources, out, objectMaterials, ownMaterial ?: defaultMaterial, depth + 1)
    }
}

private fun previewMeshes(root: String, sources: Map<String, Map<Int, String>>, objectIds: Map<Int, Set<Int>>, objectMaterials: Map<Int, Int> = emptyMap()): Map<Int, PreviewMesh> {
    val buildItems = XML_ITEM.findAll(root).mapNotNull { match ->
        val attrs = match.groupValues[1]
        xmlAttr(attrs, "objectid")?.toIntOrNull()?.let { it to parseTransform(xmlAttr(attrs, "transform")) }
    }.toList()
    val targets = objectIds.ifEmpty { mapOf(1 to emptySet()) }
    return targets.mapNotNull { (plate, wanted) ->
        val triangles = mutableListOf<PreviewTriangle>()
        val candidates = buildItems.filter { wanted.isEmpty() || it.first in wanted }.ifEmpty { buildItems }
        if (candidates.isNotEmpty()) candidates.forEach { (id, transform) -> appendObject(id, ROOT_MODEL_PATH, transform, sources, triangles, objectMaterials) }
        else sources.getValue(ROOT_MODEL_PATH).keys.forEach { id -> appendObject(id, ROOT_MODEL_PATH, identityTransform(), sources, triangles, objectMaterials) }
        triangles.takeIf { it.isNotEmpty() }?.let { plate to PreviewMesh(it) }
    }.toMap()
}

/** Extracts a small, dependency-free preview mesh from an inline or component-based 3MF model. */
fun previewMesh(xml: String): PreviewMesh? {
    val sources = mapOf(ROOT_MODEL_PATH to xmlObjects(xml))
    return previewMeshes(xml, sources, mapOf(1 to emptySet()))[1]
}

private data class PlateMetrics(val seconds: Int?, val grams: Double?, val parts: Int?, val filaments: Set<Int>? = null)

private fun sliceInfoMetrics(xml: String, plate: Int): PlateMetrics? {
    val block = (XML_PLATE.findAll(xml).firstOrNull { xmlMetadata(it.groupValues[1])["index"]?.toIntOrNull() == plate } ?: return null).groupValues[1]
    val metadata = xmlMetadata(block)
    val parts = Regex("""<object\b([^>]*)/?>""").findAll(block).count { xmlAttr(it.groupValues[1], "skipped") != "true" }
    val filaments = Regex("""<filament\b([^>]*)/?>""").findAll(block).map { xmlAttr(it.groupValues[1], "id")?.toIntOrNull() }.toList()
    return PlateMetrics(metadata["prediction"]?.toIntOrNull(), metadata["weight"]?.toDoubleOrNull(), parts.takeIf { it > 0 },
        filaments.takeIf { it.isNotEmpty() && null !in it }?.filterNotNull()?.toSet())
}

private fun plateMetrics(bytes: ByteArray?): PlateMetrics {
    val text = bytes?.decodeToString() ?: return PlateMetrics(null, null, null)
    val time = Regex("""(?i)(?:total\s+)?estimated(?:\s+printing)?\s*time[^0-9]*(?:(\d+)h)?\s*(?:(\d+)m)?\s*(?:(\d+)s)?""").find(text)
    val colonTime = Regex("""(?i)(?:total\s+)?estimated(?:\s+printing)?\s*time[^0-9]*(\d+):(\d+):(\d+)""").find(text)
    val hms = time?.takeIf { it.groupValues.drop(1).any(String::isNotEmpty) }
    val seconds = hms?.let { (it.groupValues[1].toIntOrNull() ?: 0) * 3600 + (it.groupValues[2].toIntOrNull() ?: 0) * 60 + (it.groupValues[3].toIntOrNull() ?: 0) }
        ?: colonTime?.let { it.groupValues[1].toInt() * 3600 + it.groupValues[2].toInt() * 60 + it.groupValues[3].toInt() }
    val grams = Regex("""(?i)(?:total\s+)?filament\s+used\s*\[g]\s*[=:]\s*([0-9.]+)""").find(text)?.groupValues?.get(1)?.toDoubleOrNull()
    val parts = Regex("""(?i)(?:total\s+number\s+of\s+objects|number\s+of\s+objects)\s*[=:]\s*(\d+)""").find(text)?.groupValues?.get(1)?.toIntOrNull()
    return PlateMetrics(seconds, grams, parts)
}

private fun decimal(value: Double) = ((value * 100).roundToInt() / 100.0).toString().removeSuffix(".0")

private fun density(value: String): String? {
    val n = value.removeSuffix("%").toDoubleOrNull() ?: return null
    return "${if (n <= 1) (n * 100).roundToInt() else n.roundToInt()}% infill"
}

/**
 * The Bambu Studio printer preset for a printer ("Bambu Lab X1 Carbon 0.4 nozzle"), so the slicer can re-target a
 * profile made for another printer, as Bambu Studio's printer switch does.
 */
fun printerPreset(model: String, nozzle: String?): String {
    val base = when (model) { "X1C" -> "X1 Carbon"; "H2DPRO" -> "H2D Pro"; else -> model }
    val n = nozzle?.toDoubleOrNull()?.let { if (it == it.toInt().toDouble()) "$it" else it.toString() } ?: "0.4"
    return "Bambu Lab $base $n nozzle"
}

/** Bambu's printer names in project files ("Bambu Lab X1 Carbon") → the short names Pandy uses ("X1C"). */
fun shortModel(projectModel: String?): String? = when (projectModel?.removePrefix("Bambu Lab ")?.trim()) {
    null -> null
    "X1 Carbon" -> "X1C"; "X1" -> "X1"; "X1E" -> "X1E"; "P1S" -> "P1S"; "P1P" -> "P1P"; "P2S" -> "P2S"
    "A1" -> "A1"; "A1 mini" -> "A1 mini"; "H2D" -> "H2D"; "H2S" -> "H2S"; "X2D" -> "X2D"
    "H2C" -> "H2C"; "H2D Pro" -> "H2D Pro"; "H2DPRO" -> "H2D Pro"; "A2L" -> "A2L"
    else -> projectModel.removePrefix("Bambu Lab ")
}

fun bambuModelFromName(name: String?): String? = shortModel(name)

/**
 * The print command's ams_mapping: one entry per filament slot of the project (by id), the AMS tray for the ones the
 * plate uses, -1 for the rest.
 */
fun amsMappingFor(p: Printer, used: List<Map<String, String>>): List<Int>? {
    if (p.ams.isEmpty() || used.isEmpty()) return null
    val trays = autoMapping(p, used) ?: return null
    val ids = used.map { it["id"]?.toIntOrNull() ?: 1 }
    return List(ids.max()) { slot -> ids.indexOf(slot + 1).let { if (it < 0) -1 else trays[it] } }
}

package io.github.gccammelli.pandy

import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put

/** The plugin protocol never contains printer credentials or model download URLs. */
fun phoneSliceRequest(plate: Int, name: String, printer: String, bed: String, filamentType: String?, filamentColor: String?, settings: Map<String, String>,
                      filaments: List<SpoolProfile?> = emptyList()): String =
    buildJsonObject {
        put("version", 1); put("plate", plate); put("name", name); put("printer", printer); put("bed_type", bed)
        filamentType?.let { put("filament_type", it) }; filamentColor?.let { put("filament_color", it) }
        if (filaments.isNotEmpty()) put("filaments", spoolProfilesJson(filaments))
        put("settings", JsonObject(settings.mapValues { JsonPrimitive(it.value) }))
    }.toString()

fun phoneSettings(response: PhoneSlicerResponse): List<SlicerSetting> = parseSlicerSettings(phoneObject(response.metadata))

/** Whether the plugin can slice a project for the loaded spools instead of the designer's filaments. */
fun phoneSlicesForSpools(response: PhoneSlicerResponse) = phoneObject(response.metadata).s("filaments") == "true"

/** Reject ambiguous or incomplete results before any printer upload or command. Returns the sliced file, its plate and the slicer's warnings. */
suspend fun phoneSliceResult(response: PhoneSlicerResponse, requested: Map<String, String>, sourcePlate: Int, printer: String, bed: String,
                            filaments: List<SpoolProfile?> = emptyList()): Triple<ByteArray, SlicedPlate, List<String>> {
    val o = phoneObject(response.metadata)
    if (!spoolsConfirmed(o, filaments)) throw ApiException("The slicer plugin did not confirm the loaded filament's settings. Update the plugin and try again.")
    if (o.s("version") != "1" || !settingsConfirmed(o, requested)) throw ApiException("The slicer plugin did not confirm the slicer settings. Update the plugin and try again.")
    if (o.s("source_plate") != sourcePlate.toString() || o.s("printer") != printer || o.s("bed_type") != bed || o.s("project_preserved") != "true")
        throw ApiException("The slicer plugin did not confirm the model, printer and build plate. Review the print and try again.")
    val file = response.file?.takeIf { it.size in 1..100_000_000 } ?: throw ApiException("The slicer plugin returned no sliced file.")
    val plate = o.s("output_plate")?.toIntOrNull()?.takeIf { it > 0 } ?: throw ApiException("The slicer plugin returned no output plate.")
    val filaments = (o["filaments"] as? kotlinx.serialization.json.JsonArray)?.map { item ->
        val f = item as? JsonObject ?: throw ApiException("The slicer plugin returned invalid filament information.")
        val id = f.s("id")?.toIntOrNull()?.takeIf { it in 1..16 } ?: throw ApiException("The slicer plugin returned invalid filament information.")
        val type = f.s("type")?.takeIf { it.isNotBlank() && it.length <= 80 } ?: throw ApiException("The slicer plugin returned invalid filament information.")
        val color = f.s("color")?.takeIf { it.matches(Regex("#?[0-9a-fA-F]{6}([0-9a-fA-F]{2})?")) } ?: throw ApiException("The slicer plugin returned invalid filament information.")
        mapOf("id" to id.toString(), "type" to type, "color" to color)
    } ?: throw ApiException("The slicer plugin returned no filament information.")
    if (filaments.isEmpty() || filaments.map { it["id"] }.distinct().size != filaments.size) throw ApiException("The slicer plugin returned invalid filament information.")
    if (!checkSliced(file, plate)) throw ApiException("The sliced plate is too large for Pandy to check.")
    return Triple(file, SlicedPlate(plate, 0, 0.0, filaments), slicerWarnings(o))
}

/** Refuses a file just sliced whose [plate] isn't in it or could harm the printer. False when the plate is too large to check. */
internal suspend fun checkSliced(file: ByteArray, plate: Int): Boolean {
    var tooLarge = false
    val part: suspend (Long, Int) -> ByteArray = { offset, length -> file.copyOfRange(offset.toInt(), offset.toInt() + length) }
    val gcode = plateGcode(file.size.toLong(), plate, 100_000_000, { tooLarge = true }, part)
    if (tooLarge) return false
    if (gcode == null) throw ApiException("The slicer returned a file without the selected sliced plate.")
    // Without a list there is nothing to compare. One that is there but can't be read is left empty, and refused.
    var listed = false
    val objects = zipEntry(file.size.toLong(), listOf(Regex("Metadata/plate_$plate\\.json")), MAX_ZIP_ENTRY_BYTES, {}, { listed = true }, part)?.second ?: if (listed) byteArrayOf() else null
    val settings = zipEntry(file.size.toLong(), listOf(Regex("Metadata/project_settings\\.config")), part)?.second
    val problems = try {
        io.github.gccammelli.pandy.studio.slicer.Safety.problems(io.github.gccammelli.pandy.studio.slicer.GcodeText(gcode))
    } catch (e: Exception) { throw e } catch (e: Throwable) { return false } // out of memory
    (problems.firstOrNull() ?: io.github.gccammelli.pandy.studio.slicer.PlateLayout.insideTower(objects, io.github.gccammelli.pandy.studio.slicer.GcodeText(gcode), settings))?.let {
        throw ApiException("The sliced file failed its printer safety check. $it")
    }
    return true
}

private fun phoneObject(text: String): JsonObject = runCatching { require(text.length <= 128_000); json.parseToJsonElement(text) as JsonObject }
    .getOrElse { throw ApiException("The slicer plugin returned an invalid response.") }

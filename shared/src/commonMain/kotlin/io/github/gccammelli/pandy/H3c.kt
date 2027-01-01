package io.github.gccammelli.pandy

import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive

/** The H3C and P3C: a rack of PrintTools instead of fixed nozzles, which takes commands Pandy doesn't have. */
fun isToolRack(model: String) = model == "H3C" || model == "P3C"

// What a tool rack changes in the screens, kept here so that every case is tested.

internal fun Printer.canDry(ams: AmsInfo) = !isToolRack(model) && ams.supportsDrying()

internal fun Printer.canLoad(spool: Spool) = !isToolRack(model) && !printing && spool.known

internal fun Printer.externalPickerLabel(spool: Spool) =
    if (isToolRack(model) || info.external.size > 1) "External spool ${spool.slot + 1}" else "External spool"

/** A tool rack reached through Home Assistant, which can't start a print on it: only a direct connection has its rack's state. */
internal val Printer.rackWithoutDirect get() = isToolRack(model) && get(RACK_SENSOR) == null

/** For Print on a model site's page. */
internal fun availabilityForPrint(p: Printer?) = when {
    p == null -> PrinterAvailability.None
    !p.rackWithoutDirect && p.online && !p.controlBlocked -> PrinterAvailability.Ready
    else -> PrinterAvailability.Unavailable
}

/** Whether [current], read anew, is still the printer [serial] and can take a print from the sheet. */
internal fun stillReady(current: Printer?, serial: String) =
    current != null && !current.rackWithoutDirect && current.serial == serial && current.online && !current.printing && !current.controlBlocked

/** The refusal of a command for the PrintTools or spools: the rack takes none of the four-slot AMS's. */
internal const val H3C_TOOL_BLOCK = "Use Bambu Studio for PrintTool and spool commands on the H3C and P3C"

internal fun toolKind(code: String?) = when (code) {
    "HS01" -> "Standard"
    "HT01" -> "TPU 2.85"
    else -> code
}

// The low byte is the slot. Empty inputs retain their own unit in the high byte.
internal fun Int.emptyInput() = (this and 255) == 255

/** PrintTool addresses are zero-based. The mounted tool changes its live id to 0. */
data class PrintTool(val number: Int, val mounted: Boolean, val diameter: String?, val kind: String?,
                     val temperature: Int?, val target: Int?, val source: Int?) {
    val external get() = source != null && !source.emptyInput() && (source ushr 8) in 247..255
    val input: String get() {
        val value = source ?: return "Unknown"
        val unit = value ushr 8
        val slot = value and 255
        return when {
            value.emptyInput() -> "Empty"
            external -> "Ext ${256 - unit}"
            isRackTray(value) -> "Slot ${slot + 1}"
            unit in 128..135 -> "HT ${unit - 127}"
            unit in 0..25 && slot in 0..3 -> "${'A' + unit}${slot + 1}"
            else -> "Unknown"
        }
    }
}

val Printer.printTools: List<PrintTool> get() =
    get("sensor.print_tools")?.attrs?.a("tools").orEmpty().filterIsInstance<JsonObject>().mapNotNull { tool ->
        val index = tool.s("addr_id")?.toIntOrNull()?.takeIf { it in 0..8 } ?: return@mapNotNull null
        val packed = tool.s("temp")?.toIntOrNull()
        val type = toolKind(tool.s("type"))
        PrintTool(index + 1, tool.s("id") == "0", tool.s("diameter"), type,
            packed?.and(65535)?.takeIf { it in 0..500 }, packed?.ushr(16)?.takeIf { it in 1..500 },
            tool.s("snow")?.toIntOrNull()?.takeIf { it in 0..65535 })
    }.distinctBy { it.number }.sortedBy { it.number }

data class RackZone(val slots: List<Int>, val humidity: Int?, val temperature: Double?, val minutes: Int?) {
    val dryer get() = slots.size == 2
}

internal fun rackZone(zone: JsonObject): RackZone? {
    val slots = zone.a("zone_slots").orEmpty().mapNotNull {
        (it as? JsonPrimitive)?.content?.toIntOrNull()?.takeIf { n -> n in 0..8 }?.plus(1)
    }.distinct().sorted()
    if (slots.isEmpty()) return null
    return RackZone(slots, zone.s("humidity_raw")?.toIntOrNull()?.takeIf { it in 0..100 },
        zone.s("temp")?.toDoubleOrNull()?.takeIf { it in -20.0..120.0 },
        zone.s("dry_time")?.toIntOrNull()?.takeIf { it >= 0 })
}

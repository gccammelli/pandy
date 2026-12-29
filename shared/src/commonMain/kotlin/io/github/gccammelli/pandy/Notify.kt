package io.github.gccammelli.pandy

import kotlin.time.Clock
import kotlinx.serialization.Serializable

/** Categories of print events to tune importance, sounds, or actions. */
enum class PrintEventType { FINISH, FAILED, PAUSED, ATTENTION }

/** Interactive actions the user can trigger directly from a notification. */
enum class PrintAction(val id: String, val label: String) {
    PAUSE("pause", "Pause"),
    RESUME("resume", "Resume"),
    STOP("stop", "Stop"),
    SHARE("share", "Share")
}

/** Shows a phone notification. Android provides one; iOS can't watch in the background, so it has none. */
interface Notifier {
    /** [key] (the printer's serial) makes a newer notification replace an older one for the same printer. */
    fun show(key: String, title: String, text: String)

    /** Dispatches a full [PrintEvent] with rich metadata and actions. */
    fun showEvent(event: PrintEvent) {
        show(event.serial ?: "pandy", event.title, event.text)
    }
}

class PrintEvent(
    val title: String,
    val text: String,
    val type: PrintEventType = PrintEventType.ATTENTION,
    val actions: List<PrintAction> = emptyList(),
    val serial: String? = null,
    val imagePath: String? = null
)

/**
 * The line of the ongoing "watching your printer" notification. While it prints: the state and progress, then how long
 * is left and when it ends on the phone's clock ("X1C: running 65% · 46min left · ends 21:20"), as Bambu Handy's does.
 * A paused print has no end time. [endsAt] gives the clock time for minutes left (null when there is none).
 */
fun watchText(p: Printer?, endsAt: (Double?) -> String? = { io.github.gccammelli.pandy.ui.formatFinishTime(it) }): String = when {
    p == null -> "Connecting…"
    p.printing -> {
        val left = p.remaining?.takeIf { it >= 1 && !p.paused } // under a minute there is nothing worth counting
        listOfNotNull("${p.name}: ${p.status} ${p.progress}%", left?.let { "${io.github.gccammelli.pandy.ui.minutes(it)} left" }, endsAt(left)?.let { "ends $it" }).joinToString(" · ")
    }
    else -> "${p.name}: ${if (p.online) "idle" else "offline"}"
}

/** One notification as Pandy sent it, or would have with the app closed, for the list in Machine Assistant. */
@Serializable
data class PastAlert(val at: Long, val serial: String, val title: String, val text: String)

/** The newest notifications kept. */
const val PAST_ALERTS = 30

/** The values of "sensor.print_status" that say a print is over, or there is none. */
private val ENDED = setOf("finish", "failed", "idle")

/**
 * [printEvent] with a memory of the printer messages already told. A message can be missing from a reading and come back
 * (a dropped connection, a sensor that went unavailable, the switch between direct and Home Assistant), which two
 * readings alone take for a new one. It is told once, and again only when it comes back as the print pauses, or after the
 * print was resumed, in another print, or after [QUIET_MS] away while nothing prints.
 */
class PrintAlerts(private val clock: () -> Long = { Clock.System.now().toEpochMilliseconds() }) {
    private class Told(val paused: Boolean, var old: Boolean = false, var goneAt: Long? = null)
    private class Memory {
        /** The last status and job the printer named, and how far that print was. Unknown readings don't replace them. */
        var status: String? = null
        var job: String? = null
        var progress = 0.0
        /** The messages of the last reading that named a status. */
        var present = emptyList<String>()
        val told = mutableMapOf<String, Told>()
    }
    private val printers = mutableMapOf<String, Memory>()

    fun next(before: Printer?, now: Printer): PrintEvent? {
        val memory = printers.getOrPut(now.serial) { Memory() }
        val present = now.hms.map(::key)
        val status = now.state("sensor.print_status") // not [Printer.status], which reads a missing one as "idle"
        var missedResume = false
        if (status != null && (status in PRINTING || status in ENDED)) { // "offline" and the like say nothing about the print
            val wasPrinting = memory.status?.let { it in PRINTING }
            val printing = status in PRINTING
            val progress = now.num("sensor.print_progress")?.takeIf { printing && it > 0 }
            val anotherPrint = printing && (wasPrinting == false ||
                now.task != null && memory.job != null && now.task != memory.job ||
                progress != null && progress < memory.progress - 10) // the end of the last one was missed
            val resumed = memory.status == "pause" && printing && status != "pause"
            // Paused then and paused now, but further on: it was resumed and paused again while nobody was looking.
            missedResume = status == "pause" && memory.status == "pause" && progress != null && progress > memory.progress + 1
            // What had already gone is news again; what is still there stays quiet until it goes.
            if (anotherPrint || resumed) {
                memory.told.keys.retainAll(memory.present.toSet())
                memory.told.values.forEach { it.old = true }
            }
            if (missedResume) memory.told.clear()
            val time = clock()
            memory.told.entries.removeAll { (key, told) ->
                told.old && key !in present || !printing && told.goneAt.let { it != null && time - it >= QUIET_MS }
            }
            memory.told.forEach { (key, told) -> told.goneAt = if (key in present) null else told.goneAt ?: time }
            memory.present = present
            memory.status = status
            if (anotherPrint) { memory.job = now.task; memory.progress = progress ?: 0.0 }
            else if (printing) { memory.job = now.task ?: memory.job; memory.progress = progress ?: memory.progress }
        }
        if (before == null) present.forEach { memory.told[it] = Told(now.paused) } // there already: not announced
        // After a missed resume, what the last reading showed is news too.
        return printEvent(before, now, if (missedResume) emptyList() else before?.hms.orEmpty()) { message ->
            val told = memory.told[key(message)]
            (told == null || now.paused && !told.paused).also { if (it) memory.told[key(message)] = Told(now.paused) }
        }
    }

    private fun key(message: Pair<String, String>) = message.first.ifEmpty { message.second }

    private companion object { const val QUIET_MS = 10 * 60_000L }
}

/**
 * What changed on one printer between two readings that the user wants to hear about, if anything. [before] null: first
 * reading, so nothing to compare. [heard] are the printer messages not to be taken for new, and [isNews] says whether one
 * has not been told yet.
 */
fun printEvent(
    before: Printer?,
    now: Printer,
    heard: List<Pair<String, String>> = before?.hms.orEmpty(),
    isNews: (Pair<String, String>) -> Boolean = { true },
): PrintEvent? {
    if (before == null) return null
    val job = now.task ?: before.task ?: "The print"
    if (before.printing && now.status == "finish") {
        return PrintEvent(
            title = "Print finished",
            text = "$job is done on ${now.name}",
            type = PrintEventType.FINISH,
            actions = listOf(PrintAction.SHARE),
            serial = now.serial,
            imagePath = now.coverImage
        )
    }
    if (before.printing && now.status == "failed") {
        return PrintEvent(
            title = "Print failed",
            text = "${now.printError ?: job} (${now.name})",
            type = PrintEventType.FAILED,
            serial = now.serial,
            imagePath = now.coverImage
        )
    }
    // Routine notices ("Inspecting the first layer: please wait a moment") only matter when they stop the print.
    val fresh = now.hms.firstOrNull { it !in heard && (now.status == "pause" || (hmsLevel(it.first) ?: 1) <= 2) && isNews(it) } ?: return null
    val actions = if (now.status == "pause") listOf(PrintAction.RESUME, PrintAction.STOP) else listOf(PrintAction.PAUSE, PrintAction.STOP)
    return PrintEvent(
        title = "${now.name} needs attention",
        text = fresh.second,
        type = PrintEventType.ATTENTION,
        actions = actions,
        serial = now.serial,
        imagePath = now.coverImage
    )
}

/** An HMS code's level, its third group ("HMS_0C00_0300_0003_000B": 3): 1 fatal, 2 serious, 3 common, 4 info. */
private fun hmsLevel(code: String) = code.split('_').getOrNull(3)?.toIntOrNull(16)

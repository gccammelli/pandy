// SPDX-License-Identifier: MIT
// Copyright (c) Giancarlo Cammelli
package io.github.gccammelli.pandy.studio.slicer

import io.github.gccammelli.pandy.studio.model.P2
import io.github.gccammelli.pandy.studio.model.Planar
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.atan2
import kotlin.math.ceil
import kotlin.math.cos
import kotlin.math.floor
import kotlin.math.max
import kotlin.math.min
import kotlin.math.sin
import kotlin.math.sqrt

/**
 * Checks sliced G-code, on its own and without trusting the slicer, for moves that would drive the toolhead into what
 * it has already printed. It follows every move and keeps, per object (Bambu's "start printing object" labels), the
 * outline of the material laid at each height on the plate. A move with the nozzle tip at height z must stay clear of
 * all material above z:
 * - by the bare nozzle's width ([Clearance.NOZZLE_RADIUS], less for material only just above the tip, as the nozzle
 *   tapers to its tip), for material up to [Clearance.nozzleHeight] above it;
 * - by the toolhead's reach ([Clearance.radius]) for material higher than that;
 * - in Y by [Clearance.distToRod] for material higher than the gantry rod ([Clearance.heightToRod]), which spans the
 *   whole bed;
 * - entirely, for material higher than the top of the toolhead ([Clearance.heightToLid]).
 * Commands the printer carries out with moves of its own (a tool change, homing, probing, and any command not known
 * to stay put) must find nothing above the nozzle anywhere.
 *
 * The printer's start sequence (up to the first object, or the first layer in a file without objects) is the printer
 * maker's: its moves are not checked, and its purge lines count only where they are taller than [PURGE_HEIGHT].
 *
 * Printing by layer passes trivially (nothing printed is ever above the nozzle); printing by object passes when the
 * objects are far enough apart, short enough and travelled between high enough. The clearance comes from the file's
 * own printer settings, made no less safe by Pandy's table of Bambu printers ([Clearance.of]).
 */
object SequenceGcode {
    /** Material up to this far above the nozzle tip is the layer it is printing (rounding of Z in the file). */
    const val LEVEL = 0.05
    /**
     * How much closer than the toolhead's reach (or the rod's) a move may come. Bambu Studio keeps objects' outlines
     * apart by the reach less 0.2 mm, but its own moves then stray outside an object's outline: the spiral lift at each
     * layer change circles up to about 2.5 mm out, and wipes follow the wall. Its reach figures are themselves wider
     * than the toolhead (an X1's is 68 mm, its toolhead 57 mm), which is what this allowance spends.
     */
    const val SLACK = 3.0
    /** The same for the bare nozzle, beside material lower than the rest of the toolhead. */
    const val NOZZLE_SLACK = 0.5
    /** Homing and probing touch the bed; before the print they meet nothing higher than a purge line. */
    const val PURGE_HEIGHT = 1.0
    /** The highest Z hop either slicer allows. */
    private const val MAX_HOP = 5.0
    /** The bucket for what the start sequence lays down. */
    private const val START = "start"
    /** Problems reported, at most; a file with one is refused anyway. */
    const val MAX_PROBLEMS = 5

    /**
     * The nozzle's taper: (height above the tip, radius there, allowance), up to its full width. Outlines are the
     * printed lines' centres; the full width, Bambu Studio's 4 mm, is already wider than a nozzle's cone, and both
     * engines place objects lower than the nozzle 4 mm apart less 0.2.
     */
    private val TAPER = listOf(Triple(LEVEL, 0.6, 0.05), Triple(0.25, 1.0, 0.05), Triple(0.5, 1.5, 0.1), Triple(1.0, 2.5, 0.25), Triple(1.75, Clearance.NOZZLE_RADIUS, NOZZLE_SLACK))

    /** Commands known to move nothing (settings, temperatures, fans, waits, the camera, labels, conditionals). */
    private val STAY = setOf(
        "G4", "G21", "G29.1", "G29.2", "G90", "G91", "G392",
        "M17", "M18", "M73", "M73.2", "M82", "M83", "M84", "M104", "M105", "M106", "M107", "M109", "M140", "M141", "M142",
        "M190", "M191", "M201", "M201.2", "M203", "M204", "M205", "M220", "M221", "M400", "M412", "M500", "M620", "M620.11",
        "M621", "M622.1", "M624", "M625", "M628", "M629", "M900", "M960", "M971", "M975", "M981", "M991",
        "M993", "M1002", "M1003", "M1004", "M1006", "M1007", "M211",
    )
    /** Commands that drive the nozzle down onto the bed (G38 probes, as G380 does: no slicer writes it). */
    private val TO_BED = setOf("G28", "G29", "G38", "G38.2", "G38.3", "G38.4", "G38.5", "G380")
    /**
     * The one printer whose maker's end code uses G380 to move away from the finished print. G380 is a move in Z that
     * stops when it meets something; everywhere else it is part of the start sequence, where it also goes down.
     */
    private const val G380_AWAY = "Bambu Lab P3C"
    /**
     * Whether [t] from [from] until [to] is a number as slicers write it: "10", "-.4" or "30.", not "3e1" or "1,5". Read by
     * hand, as every word of a file passes here and a pattern takes several times as long as all the rest on a phone.
     */
    private fun isNumber(t: CharSequence, from: Int, to: Int): Boolean {
        var i = if (from < to && (t[from] == '+' || t[from] == '-')) from + 1 else from
        var digits = false; var point = false
        while (i < to) {
            when (t[i]) { in '0'..'9' -> digits = true; '.' -> { if (point) return false; point = true }; else -> return false }
            i++
        }
        return digits
    }
    /** Commands that shift the coordinates of later moves (G29.1 is Bambu's Z trim, set in the start sequence). */
    private val OFFSET = setOf("G10", "G29.1", "G52", "G53", "M206", "M290")
    /** Beyond any place, length or speed a slicer writes, and far below what a sum of such numbers can't hold. */
    private const val HUGE = 1e9
    private fun finite(v: Double) = if (v.isFinite()) v else 0.0
    /** The number in [text] if it is written as one, for the settings: "1f" or "0x1p3" is one to some readers only. */
    internal fun number(text: String): Double? {
        val v = if (DECIMAL.matches(text.trim())) text.trim().toDouble() else Double.NaN
        return if (v.isFinite()) v else null
    }
    private val BARE = setOf("G", "M", "T", "N")
    /** What follows the "*" of a line number's checksum. */
    private val CHECKSUM = Regex("""[0-9]+\s*""")
    /** A number with an exponent or without. */
    private val DECIMAL = Regex("""[+-]?(?:[0-9]+(?:\.[0-9]*)?|\.[0-9]+)(?:[eE][+-]?[0-9]+)?""")
    /** Commands whose words each need a number: without one, printers may read a 0 or nothing. */
    private val NUMBERED = setOf("G0", "G1", "G2", "G3", "G92")
    /** G0 to G3 without their leading zeros. */
    private val MOVES = setOf("G", "G1", "G2", "G3")
    /** Commands that change how all later moves are read: the plane of arcs, inches, absolute or relative. */
    private val MODES = setOf("G17", "G18", "G19", "G20", "G21", "G90", "G91", "M82", "M83")
    /** The M commands Pandy reads coordinates from; their words are checked like a G command's. */
    private val M_WITH_AXES = setOf("M206", "M290", "M620.1")
    /** That move exactly as Bambu Studio writes it; the group is the height. */
    private val AWAY = Regex("""\s*G380 S2 Z(\d{1,3}(?:\.\d+)?) F900 P15000\s*""")

    /** The printers whose prime tower Bambu Studio scrapes with the side of the nozzle ([Walker.scraping]). */
    private val SIDE_SCRAPE = setOf("Bambu Lab P3C", "Bambu Lab H3C")
    /** How far such a scrape dips, and over what distance it rises again, in Bambu Studio's settings. */
    private const val SCRAPE_DEPTH = 1.5
    private const val SCRAPE_LENGTH = 2.0
    /** Rounding of the coordinates in the file: the same place can be written 0.001 mm apart. */
    private const val ROUNDING = 0.002
    /** How far the scrape's way down and up stays from the middle of the tower's lines, and its way out: see [Walker.beside]. */
    private const val WAY_UP = 0.1
    private const val WAY_OUT = 1.0
    /** Further than any move goes, in mm: from here on numbers are too coarse to cut a line to the plate. */
    private const val ASTRAY = 1e6
    /** How far the next line may begin from filament laid on the spot that belongs to it. */
    private const val NEARBY = 10.0
    /** Past any plate, in mm. */
    private const val FAR = 1000.0
    /** Commands that may fall into a scrape: the acceleration, the progress and a fan. */
    private val DURING_SCRAPE = setOf("G1", "M73", "M106", "M204")
    /** The printer that changes filament from the plate's very edge ([Walker.followChange]). */
    private const val PURGE_AT_EDGE = "Bambu Lab A1 mini"

    /** Why the height isn't known, as said where material is laid from it. */
    private enum class Lost(val text: String) {
        MOVED("material is laid from a height Pandy does not know (after homing, a G380, a move that may be a relative one, or a line not written as slicers write it)."),
        SKIPPABLE("the height is named only in a part of the file the printer may skip. If it is skipped, the nozzle prints at the wrong height."),
        SMOOTH("the height is named only in a part of the file the printer may skip, such as the smooth time-lapse. If it is skipped, the nozzle prints too low. " +
            "Slice again with the traditional time-lapse, or with a Z hop and retraction on every layer."),
    }

    internal class Bucket(val label: String) {
        private val layers = HashMap<Long, MutableList<P2>>()
        private val compacted = HashMap<Long, Int>()
        var maxTop = Double.NEGATIVE_INFINITY; private set
        /** Bounds of everything here, for a quick test of moves far away. */
        var minX = Double.POSITIVE_INFINITY; private set
        var maxX = Double.NEGATIVE_INFINITY; private set
        var minY = Double.POSITIVE_INFINITY; private set
        var maxY = Double.NEGATIVE_INFINITY; private set
        private var keys: List<Long> = emptyList()
        private var tops = DoubleArray(0)
        /** The outline of layer i and all above it, right from [lowest] up: a tall print has a thousand layers below, which nothing asks for. */
        private var suffix: Array<List<P2>> = emptyArray()
        private var lowest = 0
        private var dirty = false

        fun add(top: Double, p: P2) {
            val key = kotlin.math.round(top * 1000).toLong()
            val list = layers.getOrPut(key) { ArrayList() }
            list.add(p)
            // Keep each layer to its outline as it grows: a layer's points are many, its outline a few dozen.
            if (list.size > (compacted[key] ?: 0) + 256) { val h = Planar.hull(list); list.clear(); list.addAll(h); compacted[key] = h.size }
            if (top > maxTop) maxTop = top
            minX = min(minX, p.x); maxX = max(maxX, p.x); minY = min(minY, p.y); maxY = max(maxY, p.y)
            dirty = true
        }

        /** The outline of everything here whose top is above [z]. */
        fun above(z: Double): List<P2> {
            if (dirty) {
                if (tops.size != layers.size) {
                    keys = layers.keys.sorted()
                    tops = DoubleArray(keys.size) { keys[it] / 1000.0 }
                    suffix = Array(keys.size) { emptyList() }
                }
                lowest = keys.size
                dirty = false
            }
            var lo = 0; var hi = tops.size
            while (lo < hi) { val mid = (lo + hi) / 2; if (tops[mid] > z) hi = mid else lo = mid + 1 }
            while (lowest > lo) { val above = if (lowest < keys.size) suffix[lowest] else emptyList(); lowest--; suffix[lowest] = Planar.hull(above + layers.getValue(keys[lowest])) }
            return if (lo < tops.size) suffix[lo] else emptyList()
        }
    }

    /**
     * How high the plate is laid, square by square of 1 mm: enough to tell that the nozzle stays clear of something, and
     * small however large the print is.
     */
    internal class Heights(private val x0: Double, private val y0: Double, x1: Double, y1: Double) {
        private val w = (x1 - x0).toInt() + 1; private val h = (y1 - y0).toInt() + 1
        private val tops = FloatArray(w * h) { Float.NEGATIVE_INFINITY }
        /** Whether a line went so far that it can't be told where it crosses the plate; no slicer writes one. */
        private var astray = false

        fun add(a: P2, b: P2, top: Double) {
            if (!(max(max(abs(a.x), abs(a.y)), max(abs(b.x), abs(b.y))) <= ASTRAY)) { astray = true; return } // also what is no number
            // Only the part on the plate, however far the line goes: from the share [from] of it to [to].
            var from = 0.0; var to = 1.0
            for ((p, d, end) in listOf(Triple(a.x - x0, b.x - a.x, w), Triple(a.y - y0, b.y - a.y, h))) {
                if (d == 0.0) { if (p < 0 || p > end) return; continue }
                from = max(from, min(-p / d, (end - p) / d)); to = min(to, max(-p / d, (end - p) / d))
            }
            if (from > to) return
            // Rounded up, so that a height never counts as lower than it is.
            val t = (top + 0.001).toFloat()
            val n = ceil(Planar.distance(a, b) * (to - from) * 2).toInt()
            for (k in 0..n) {
                val f = if (n == 0) from else from + (to - from) * k / n
                // Rounding can put the ends of the cut a hair past the plate: they count to its last square.
                val i = floor(a.x + (b.x - a.x) * f - x0).toInt().coerceIn(0, w - 1); val j = floor(a.y + (b.y - a.y) * f - y0).toInt().coerceIn(0, h - 1)
                if (tops[j * w + i] < t) tops[j * w + i] = t
            }
        }

        /** Whether the nozzle, moved from [a] to [b] with its tip at [z], stays as far from everything as its taper asks. */
        fun clear(a: P2, b: P2, z: Double): Boolean {
            if (astray) return false
            val reach = TAPER.last().second + 1
            for (j in floor(min(a.y, b.y) - reach - y0).toInt().coerceAtLeast(0)..floor(max(a.y, b.y) + reach - y0).toInt().coerceAtMost(h - 1))
                for (i in floor(min(a.x, b.x) - reach - x0).toInt().coerceAtLeast(0)..floor(max(a.x, b.x) + reach - x0).toInt().coerceAtMost(w - 1)) {
                    val top = tops[j * w + i]; if (top <= z) continue
                    // From the middle of the square to its corner, and what lies between two steps of [add].
                    val d = Planar.pointSegment(P2(x0 + i + 0.5, y0 + j + 0.5), a, b) - 1.0
                    if (TAPER.any { (up, r, allow) -> top > z + up && d < r - allow }) return false
                }
            return true
        }
    }

    /** The printer and plate settings the check needs, from the file's config block. [hop]: see the function of that name. [smooth]: whether it has a smooth time-lapse. [scrapes]: whether the prime tower is scraped, on a printer made for it. */
    class Settings(val clearance: Clearance, val minX: Double, val minY: Double, val maxX: Double, val maxY: Double, val sequence: String?, val model: String? = null, val hop: Double = 0.0, val smooth: Boolean = false, val scrapes: Boolean = false)

    fun settings(gcode: CharSequence): Settings {
        val values = config(gcode)
        val model = printerModel(values)
        val c = Clearance.of(model) { values[it] }
        // Any point that is not two finite numbers makes the whole area unknown: the plane is the plate then.
        val parts = values["printable_area"]?.split(',').orEmpty()
        val area = parts.map { p -> p.trim().split('x').takeIf { it.size == 2 }?.let { (a, b) -> number(a)?.let { x -> number(b)?.let { y -> P2(x, y) } } } }
            .takeIf { pts -> pts.all { it != null } }?.filterNotNull().orEmpty()
        val smooth = values["timelapse_type"] == "1"
        // Without the plate's size, or with an odd one, there is no telling what a scrape comes near.
        val sized = area.size >= 3 && area.maxOf { it.x } - area.minOf { it.x } < FAR && area.maxOf { it.y } - area.minOf { it.y } < FAR
        val scrapes = sized && model in SIDE_SCRAPE && values["prime_tower_side_scrape"] == "1"
        return if (area.size >= 3) Settings(c, area.minOf { it.x }, area.minOf { it.y }, area.maxOf { it.x }, area.maxOf { it.y }, values["print_sequence"], model, hop(values), smooth, scrapes)
        else Settings(c, -1e9, -1e9, 1e9, 1e9, values["print_sequence"], model, hop(values), smooth, scrapes)
    }

    /**
     * How far down a block that the printer may skip may move the nozzle without the height being lost: the file's highest
     * Z hop, and nothing if it names none. OrcaSlicer's smooth time-lapse block ends a hop, and the prime tower goes on
     * without naming the height: if the printer skips the block, one short pass is laid that far up.
     */
    fun hop(values: Map<String, String>): Double {
        fun numbers(key: String) = values[key]?.split(',').orEmpty().map { v -> number(v.trim().trim('"')) }
        val printer = numbers("z_hop").filterNotNull().maxOrNull() ?: 0.0
        // A filament's own hop replaces the printer's; "nil" is a filament without its own.
        return (numbers("filament_z_hop").map { it ?: printer }.maxOrNull() ?: printer).coerceIn(0.0, MAX_HOP)
    }

    /**
     * The file's printer_model; a file sliced from a user preset may leave it blank, and then the system printer preset
     * it inherits from names it ("Bambu Lab X1 Carbon 0.4 nozzle", last in inherits_group).
     */
    fun printerModel(values: Map<String, String>): String? {
        values["printer_model"]?.trim()?.trim('"')?.takeIf { it.isNotEmpty() }?.let { return it }
        val machine = values["inherits_group"]?.split(';')?.lastOrNull()?.trim()?.trim('"') ?: return null
        return Regex("^(.*?) [0-9.]+ nozzle$").find(machine)?.groupValues?.get(1)?.takeIf { it in Clearance.KNOWN || it in SIDE_SCRAPE }
    }

    /** "; key = value" lines: the config block when there is one, otherwise the whole file. */
    fun config(gcode: CharSequence): Map<String, String> {
        val text = gcode
        val start = text.indexOf("; CONFIG_BLOCK_START").takeIf { it >= 0 } ?: 0
        val end = text.indexOf("; CONFIG_BLOCK_END", start).takeIf { it >= 0 } ?: text.length
        val out = HashMap<String, String>()
        var i = start
        while (i < end) {
            // A CR alone ends a line here, too: a setting mustn't hide behind another.
            var e = i; while (e < end && text[e] != '\n' && text[e] != '\r') e++
            if (text.startsWith("; ", i)) {
                // Within this line only: a search to the end of the file for every comment would be quadratic.
                val eq = text.substring(i, e).indexOf(" = ").let { if (it < 0) -1 else i + it }
                if (eq in (i + 2) until e) out.getOrPut(text.substring(i + 2, eq).trim()) { text.substring(eq + 3, e).trim() }
            }
            i = e + 1
        }
        return out
    }

    /**
     * What is wrong with [gcode]. A file with none of the markers that end the start sequence (an object label or a
     * layer change) is checked from its first line instead.
     */
    fun problems(gcode: CharSequence, settings: Settings = settings(gcode)): List<String> {
        val w = Walker(settings)
        val out = w.run(gcode)
        return if (w.started) out else Walker(settings, fromTheTop = true).run(gcode)
    }

    private class Walker(private val s: Settings, fromTheTop: Boolean = false) {
        private val c = s.clearance
        private val buckets = LinkedHashMap<String, Bucket>()
        private val order = ArrayList<String>()
        private var top = Double.NEGATIVE_INFINITY
        private val out = ArrayList<String>()
        private val seen = HashSet<String>()
        private var x = 0.0; private var y = 0.0; private var z = 0.0; private var e = 0.0
        /** Whether each axis's position is known: not at the start, nor after homing, until a move names it. */
        private var kx = false; private var ky = false; private var kz = false
        private var absolute = true; private var eAbsolute = true
        private var label = ""
        /** Whether the print proper has begun: the start sequence is over (or the file has no markers of it). */
        private var printing = fromTheTop
        /** Whether a marker of the print's start was seen. */
        var started = false; private set
        private var lineNo = 0
        /** The height in this line, if it is a G380 in the P3C's own form ([AWAY]). */
        private var awayTo: Double? = null
        /** After homing, a G380 (which may stop early) or a skippable block that moved further than a hop in Z, until a move names a height: material laid there has no known top. */
        private var heightLost: Lost? = null
        /**
         * Whether a line in the start sequence that isn't written as slicers write it has left the head no known height, until
         * a move names one. The printer makers' own start codes lay material before they name the height again after
         * homing, so that alone is not refused there; after such a line it is, and a height named later doesn't make up for it.
         */
        private var astray = false
        /** The highest the nozzle can be: [z] is the lowest. They differ after a G380 and after blocks that may be skipped. */
        private var zHigh = Double.POSITIVE_INFINITY

        fun bucket(l: String) = buckets.getOrPut(l) { if (l != START) order.add(l); Bucket(l) }

        fun name(l: String): String = if (l == START) "the purge line" else if (l.isEmpty()) "material outside any object (a skirt or prime tower)"
            else "the ${ordinal(order.indexOf(l) + 1)} object printed"

        fun report(kind: String, l: String, text: String, line: Int = lineNo) {
            if (out.size >= MAX_PROBLEMS || !seen.add("$kind/$l")) return
            out += "Line $line: $text"
        }

        fun run(gcode: CharSequence): List<String> {
            var start = 0
            val n = gcode.length
            while (start < n && out.size < MAX_PROBLEMS) {
                // A CR alone ends a line, too: printers and the temperature check read it so.
                var end = start; while (end < n) { val ch = gcode[end]; if (ch <= '\r' && (ch == '\n' || ch == '\r')) break; end++ }
                lineNo++
                line(gcode, start, end)
                start = if (end + 1 < n && gcode[end] == '\r' && gcode[end + 1] == '\n') end + 2 else end + 1
            }
            endScrape()
            return out
        }

        private val word = StringBuilder()
        private val args = HashMap<Char, Double>()
        /** The plane arcs turn in: G17 (XY) is the only one Bambu printers use. */
        private var xyPlane = true
        /**
         * M622 J… … M623: a block the printer runs or skips as it decides at print time (the time-lapse's move to the
         * chute, calibrations), with the height and the modes it began with. Moves in it may not happen, so afterwards
         * where the head is is not known: in X and Y if the block moved it there, and in Z at the lower of before and
         * after if it moved in Z. Blocks nest, and each may be run or skipped on its own.
         */
        private inner class Block { val z0 = z; val abs0 = absolute; val eAbs0 = eAbsolute; val xy0 = xyPlane; var xy = false; var height = false; var e = false }
        private val blocks = ArrayList<Block>()
        /** Whether a skippable block changed G90/G91, M82/M83 or the arcs' plane, until a command outside any block says it. */
        private var absUnsure = false; private var eUnsure = false; private var planeUnsure = false
        /** Whether the extruder's coordinate is known; until a G92 E outside any block says it, every absolute E counts. */
        private var eKnown = true

        fun line(t: CharSequence, from: Int, to: Int) {
            var semi = to
            for (i in from until to) if (t[i] == ';') { semi = i; break }
            // A checksum ("*71") ends the command: what follows it is not part of it.
            var code = semi
            var foreign = false // whether the command has a character that isn't printable ASCII
            for (i in from until semi) { val ch = t[i]; if (ch == '*') { code = i; break }; if (isForeign(ch)) foreign = true }
            if (semi < to) comment(t.subSequence(semi + 1, to).toString().trim())
            var i = from
            while (i < code && t[i].isWhitespace()) i++
            if (i >= code) return
            word.setLength(0)
            var first = i
            while (i < code && !t[i].isWhitespace()) { word.append(t[i]); i++ }
            // A line number ("N120 G1 X5*71") goes, with its checksum: the command follows it.
            if (word.length > 1 && word[0].uppercaseChar() == 'N' && word.substring(1).all { it.isDigit() }) {
                while (i < code && t[i].isWhitespace()) i++
                word.setLength(0); first = i
                while (i < code && !t[i].isWhitespace()) { word.append(t[i]); i++ }
                if (word.isEmpty()) return
            }
            val written = word.toString().uppercase()
            // "G1Z0" or "G1 X10Z0", without the spaces, or "Z3e1": printers may follow what Pandy would read as nothing.
            // So may "N5G1", whose line number isn't apart from its command.
            var odd = written.length > 1 && written[1].isDigit() && (written[0] == 'N' || written[0] in "GMT" && (written.last() == '.' || !isNumber(written, 1, written.length)))
            val cmd = canonical(written)
            // A control character, or a letter, digit or space outside ASCII, is read one way here and another by a printer:
            // what follows it may be a command of its own. Only a message for the display may have one.
            // The same goes for a letter without its number: "M 104 S400".
            // And for what follows a "*" without being a checksum: "M190*S351".
            var strange = foreign && (cmd != "M117" || (from until i).any { isForeign(t[it]) }) || written in BARE
            // "N-5 G1", "G+1": some printers read a number there.
            if (written.length > 1 && written[0] in "GMTN" && written[1] in "+-.") strange = true
            if (code < semi && cmd != "M117" && !CHECKSUM.matches(t.subSequence(code + 1, semi).toString())) strange = true
            args.clear()
            var glued = odd || written[0].isDigit() // whether a word may hold more than a letter and its number
            while (i < code) {
                while (i < code && t[i].isWhitespace()) i++
                if (i >= code) break
                val letter = t[i].uppercaseChar(); i++
                val s0 = i
                while (i < code && !t[i].isWhitespace()) i++
                val plain = isNumber(t, s0, i)
                if ((cmd[0] == 'G' || cmd in M_WITH_AXES) && (letter !in 'A'..'Z' || s0 < i && !plain)) odd = true
                if (cmd[0] == 'G' && letter in args || cmd in NUMBERED && s0 == i) odd = true
                if (s0 < i && !plain) glued = true
                if (letter.isLetter()) {
                    // Also "3e1", but not "0x1p3", "1f" or "Infinity", which some readers take for numbers and others for 0.
                    val w = if (s0 == i) null else t.subSequence(s0, i).toString()
                    if (w == null) args[letter] = Double.NaN else if (plain || DECIMAL.matches(w)) {
                        val v = w.toDouble()
                        if (abs(v) <= HUGE) args[letter] = v else if (cmd[0] == 'G' || cmd in M_WITH_AXES) odd = true
                    }
                }
            }
            var lays = false
            if ((glued || odd || strange) && cmd != "M117") {
                look(t, first, code)
                lays = laysGlued
                if (commandGlued) strange = true
            }
            if (strange) odd = true
            // In the start sequence, which is the printer maker's, it isn't refused; but there, too, material is laid nowhere
            // unknown, and nothing is written with strange characters.
            if (odd && (printing || strange || lays)) report("written", "", "\"${t.subSequence(from, code).toString().trim().take(40)}\" is not written as slicers write it, and Pandy does not follow it.")
            awayTo = if (cmd == "G380") AWAY.matchEntire(t.subSequence(from, semi))?.groupValues?.get(1)?.toDoubleOrNull() else null
            command(cmd, args)
            // Before the print it isn't refused, but it may have moved the head anywhere, down to the bed too.
            if (odd && !printing) {
                // Also where "G92 Z" has left no number.
                x = finite(x); y = finite(y); z = min(finite(z), 0.0)
                kx = false; ky = false; kz = false; eKnown = false; heightLost = Lost.MOVED; zHigh = Double.POSITIVE_INFINITY; astray = true
            }
        }

        /** What [look] found: material laid by a G command, and a command that another word hides. */
        private var laysGlued = false; private var commandGlued = false

        /**
         * Looks at a line that isn't written as slicers write it for what a printer that needs no spaces may read there.
         * "G1 X110Y110Z10E100" lays material, and so may "G1 Z3e1" and "G1 X5SE1": in a move every E with a number counts.
         * In other G commands one within a name doesn't ("G9111 extruderTemp=220 size_e5=1"). A second command within a word
         * ("M400G1", "G1 X5M104 S400") would go unseen, and so would a mode the later moves depend on ("G91X0", "N5G91").
         */
        private fun look(t: CharSequence, from: Int, to: Int) {
            laysGlued = false; commandGlued = false
            var start = from
            if (t[start].uppercaseChar() == 'N') { start++; while (start < to && t[start] in '0'..'9') start++ }
            var g = false // whether a G command has begun that isn't G92
            var moves = false // whether G0 to G3 has, however it is spelled
            var named = false // whether this is within a name
            for (k in start until to) {
                val next = if (k + 1 < to) t[k + 1] else ' '
                val before = if (k > start) t[k - 1] else ' '
                when (val ch = t[k].uppercaseChar()) {
                    'G', 'M' -> if (next in '0'..'9') {
                        if (before in '0'..'9' || before == '.') commandGlued = true
                        var end = k + 1; while (end < to && t[end] in '0'..'9') end++
                        val name = ch + t.subSequence(k + 1, end).toString().trimStart('0')
                        if (k == start && name in MODES && (start > from || end < to && !t[end].isWhitespace())) commandGlued = true
                        if (ch == 'G' && name != "G92") g = true
                        if (name in MOVES) moves = true
                    }
                    'E' -> if (g && (moves || !named) && (next in "+-.0123456789" || next.isWhitespace() && (before.isWhitespace() || before in '0'..'9'))) laysGlued = true
                }
                named = (t[k] == '_' || t[k].isLetter()) && (named || t[k].uppercaseChar() !in "XYZIJKRFE")
            }
        }

        private fun isForeign(ch: Char) = ch !in ' '..'~' && ch != '\t'

        /** "G01" is "G1", "M620.01" is "M620.1", "M620.10" stays as it is: leading zeros of the numbers go. */
        fun canonical(word: String): String {
            val dot = word.indexOf(".0")
            val w = if (dot < 0) word else word.substring(0, dot + 1) + word.substring(dot + 1).trimStart('0').ifEmpty { "0" }
            if (w.length < 3 || (w[0] != 'G' && w[0] != 'M') || w[1] != '0') return w
            val digits = w.drop(1).trimStart('0')
            return w[0] + (if (digits.isEmpty() || digits[0] == '.') "0$digits" else digits)
        }

        fun comment(text: String) {
            when {
                text.startsWith("start printing object, unique label id:") -> { endScrape(); if (s.scrapes) settle(); label = text.substringAfter(':').trim(); printing = true; started = true }
                // Bambu Studio's layer marker, and OrcaSlicer's for other printers.
                text == "CHANGE_LAYER" || text == "LAYER_CHANGE" -> { printing = true; started = true }
                text.startsWith("stop printing object") -> label = ""
                text.startsWith("FEATURE: ") -> onTower = text == "FEATURE: Prime tower"
                text == "CP TOOLCHANGE SIDE SCRAPE" -> {
                    endScrape()
                    if (s.scrapes && printing && label.isEmpty() && blocks.isEmpty() && kx && ky && kz && absolute) scrape = Scrape(x, y, z)
                }
            }
        }

        /** A scrape of the prime tower with the nozzle's side, begun at this place. [problem]: what its dip is refused for if it doesn't end as one. */
        private inner class Scrape(val x0: Double, val y0: Double, val z0: Double) { var dipped = false; var low = z0; var problem: Pair<Int, String>? = null }
        private var scrape: Scrape? = null

        /**
         * Whether a move to (nx, ny, nz) is the dip or the rise of the scrape under way. After a filament change, Bambu
         * Studio wipes the nozzle on the P3C's and H3C's prime tower: straight down beside it by up to 1.5 mm, and back up
         * to the same height within 2 mm, over its edge, laying nothing. The nozzle is meant to touch the tower there, so this
         * is let past the check of the nozzle against the tower ([check]). The comment and the setting that announce it are
         * only text, so what makes it safe is its form: it stays within 2 mm of a place the nozzle had already reached at a
         * height above all of the tower, it goes down beside the tower and not into it ([beside]), and it ends at that
         * height. Objects, the toolhead and the rod are checked as ever, and a dip that doesn't rise again is refused after
         * all ([endScrape]).
         */
        fun scraping(nx: Double, ny: Double, nz: Double, lays: Boolean): Boolean {
            val now = scrape ?: return false
            val from = P2(now.x0, now.y0); val to = P2(nx, ny); val far = Planar.distance(from, to)
            // Speed alone, or the place it is at.
            if (!now.dipped && !lays && far <= ROUNDING && abs(nz - now.z0) <= ROUNDING) return false
            if (!lays && !now.dipped && far <= ROUNDING && nz < now.z0 && nz >= now.z0 - SCRAPE_DEPTH - ROUNDING && beside(from, to, nz)) { now.dipped = true; now.low = nz; return true }
            if (!lays && now.dipped && far > ROUNDING && far <= SCRAPE_LENGTH + ROUNDING && abs(nz - now.z0) <= ROUNDING && beside(from, to, now.low)) return true
            endScrape()
            return false
        }

        /** Whether the slicer has said that it lays the prime tower. */
        private var onTower = false
        /** The lines of the prime tower a scrape can reach: x and y from, x and y to, top. */
        private val towerLines = ArrayList<DoubleArray>()
        private var towerTop = Double.NEGATIVE_INFINITY
        /** Everything else without a label, on a printer that scrapes. */
        private val rest by lazy { Heights(s.minX, s.minY, s.maxX, s.maxY) }
        /** Laid on the spot, and whether the slicer had said "prime tower" then. */
        private val spots = ArrayList<Pair<DoubleArray, Boolean>>()

        /** Notes what is laid along [path] up to [top] without a label, for [beside]. */
        private fun laid(path: List<P2>, top: Double) {
            if (path.all { it == path[0] }) { spots += doubleArrayOf(path[0].x, path[0].y, path[0].x, path[0].y, top) to onTower; return }
            settle(path[0])
            for (k in 1 until path.size) lay(doubleArrayOf(path[k - 1].x, path[k - 1].y, path[k].x, path[k].y, top))
            // No scrape begins lower than what is laid ([check]), so what lies further below than it dips is out of reach.
            if (onTower && top > towerTop + 0.5) { towerTop = top; towerLines.removeAll { it[4] < top - SCRAPE_DEPTH - 0.5 } }
        }
        private fun lay(l: DoubleArray, tower: Boolean = onTower) { if (tower) towerLines += l else rest.add(P2(l[0], l[1]), P2(l[2], l[3]), l[4]) }
        /**
         * Says what the spots belong to. If the next line begins nearby ([next]), they belong to that: the filament comes
         * forward again before the slicer says what it lays next, and up to 9 mm from there in its files. Otherwise they are
         * what was being laid then.
         */
        private fun settle(next: P2? = null) {
            for ((l, tower) in spots) lay(l, if (next != null && Planar.distance(P2(l[0], l[1]), next) <= NEARBY) onTower else tower)
            spots.clear()
        }

        /**
         * Whether the scrape's way from [a] to [b], down to [z], is one in front of the prime tower. No line of the tower
         * that is higher than [z] lies on it, nor on the straight way out from [a] past the plate, away from [b]: the nozzle
         * then comes from outside, also into the gap between two ribs, and not from inside the tower. The middle of a
         * real tower's lines is at least 0.12 mm from the way up and 1.2 mm from the way out. What else has no label, which in a file without
         * labels is all of the print, stays as far from the nozzle as anywhere ([Heights.clear]). Where [b] is [a] the
         * direction isn't known yet, and only the place counts.
         */
        private fun beside(a: P2, b: P2, z: Double): Boolean {
            settle()
            val far = Planar.distance(a, b)
            val out = if (far > ROUNDING) P2(a.x - (b.x - a.x) / far * FAR, a.y - (b.y - a.y) / far * FAR) else a
            for (l in towerLines) if (l[4] > z) {
                val c = P2(l[0], l[1]); val d = P2(l[2], l[3])
                if (Planar.segmentSegment(a, b, c, d) <= WAY_UP || Planar.segmentSegment(a, out, c, d) <= WAY_OUT) return false
            }
            return rest.clear(a, b, z)
        }

        /** The scrape is over: a dip that didn't end as one is refused as any other move would have been. */
        fun endScrape() {
            scrape?.problem?.let { (line, text) -> report("nozzle", "", text, line) }
            scrape = null
        }

        /** Where a filament change at the plate's right edge has got to: at the edge, then changed. */
        private enum class Change { NONE, AT_EDGE, DONE }
        private var change = Change.NONE

        /**
         * Follows a filament change of the A1 mini up to its purge, which isn't laid on the plate. The change moves to X 180,
         * exactly the plate's edge, and gives the tool command. The printer then changes the filament with moves of its own,
         * which end at the chute left of the plate, and the file purges there before it names an X again. Taken at the last
         * X named, that purge would be a pile on the plate's edge. While this is [Change.DONE], what is laid is left out.
         * That is safe because the nozzle isn't at that X any more and only the extruder moves: anything the slicers don't
         * write on the way ends it, above all a move that names X or Z, or one that lays material along Y.
         */
        fun followChange(cmd: String, a: Map<Char, Double>) {
            val move = cmd == "G0" || cmd == "G1"
            change = when {
                s.model != PURGE_AT_EDGE || !printing || blocks.isNotEmpty() || !absolute || absUnsure -> Change.NONE
                move && a['X']?.let { it >= s.maxX } == true -> Change.AT_EDGE
                cmd.startsWith("T") && cmd.length > 1 && cmd.drop(1).all { it.isDigit() } -> if (change == Change.AT_EDGE) Change.DONE else Change.NONE
                move && !a.containsKey('X') && !a.containsKey('Z') && !(a.containsKey('Y') && a.containsKey('E')) -> change
                cmd in STAY || cmd == "G92" || cmd == "M620.10" || cmd == "M620.1" && a.keys.none { it in "XYZ" } -> change
                else -> Change.NONE
            }
        }

        fun command(cmd: String, a: Map<Char, Double>) {
            followChange(cmd, a)
            if (cmd !in DURING_SCRAPE) endScrape()
            when {
                cmd == "G0" || cmd == "G1" -> move(a, arc = 0)
                cmd == "G2" || cmd == "G3" -> if (xyPlane) move(a, arc = if (cmd == "G2") -1 else 1) else {
                    // An arc in XZ or YZ: not followed. Refused once something is printed; its path is not known.
                    if (printing && top > LEVEL) report("plane", "", "$cmd turns an arc outside the XY plane, which Pandy does not follow.")
                    anywhere(cmd); kx = false; ky = false; kz = false; heightLost = Lost.MOVED; zHigh = Double.POSITIVE_INFINITY
                    if (a.containsKey('E')) {
                        eKnown = false
                        if (printing) report("plane", "", "$cmd lays material along an arc outside the XY plane, which Pandy does not follow.")
                    }
                }
                cmd == "G17" -> { xyPlane = true; if (blocks.isEmpty()) planeUnsure = false }
                cmd == "G18" || cmd == "G19" -> { xyPlane = false; if (blocks.isEmpty()) planeUnsure = false }
                cmd == "G20" -> report("inch", "", "G20 switches to inches; Pandy checks files in millimetres only.")
                cmd == "G90" || cmd == "G91" -> { absolute = cmd == "G90"; if (blocks.isEmpty()) absUnsure = false }
                cmd == "M82" || cmd == "M83" -> { eAbsolute = cmd == "M82"; if (blocks.isEmpty()) eUnsure = false }
                // G92 says where the head is, without moving it; from the first layer on, what is printed stays where it
                // was in the old coordinates, which Pandy does not follow. A file without markers begins with a start
                // sequence Pandy can't tell apart: there, once something is printed.
                cmd == "G92" -> {
                    val block = blocks.lastOrNull()
                    if (a.keys.any { it in "XYZ" } && printing && (started || buckets.values.any(::counts)))
                        report("g92", "", "G92 moves the coordinates once the print has begun; Pandy cannot follow the print there.")
                    a['E']?.let { e = it; if (block == null) eKnown = true else block.e = true }
                    a['X']?.let { x = it; kx = true; block?.xy = true }; a['Y']?.let { y = it; ky = true; block?.xy = true }
                    a['Z']?.let { z = it; kz = true; block?.height = true; zHigh = if (block == null) it else Double.POSITIVE_INFINITY }
                }
                // An offset, too, moves the coordinates; without an axis G10 is a retraction and the others change nothing.
                cmd in OFFSET && printing && a.keys.any { it in "XYZ" } -> {
                    report("offset", "", "$cmd moves the coordinates once the print has begun; Pandy cannot follow the print there.")
                }
                cmd == "M622" -> blocks += Block()
                cmd == "M623" -> if (blocks.isNotEmpty()) skipped(blocks.removeAt(blocks.lastIndex))
                // Homing X or Y alone moves the head at its height, as a tool change does; homing Z lowers it to the bed.
                cmd == "G28" && (a.containsKey('X') || a.containsKey('Y')) && !a.containsKey('Z') -> {
                    anywhere(cmd); if (a.containsKey('X')) kx = false; if (a.containsKey('Y')) ky = false
                }
                // It may stop anywhere on its way, so the head counts as no higher than before, and as lost.
                cmd == "G380" && printing && awayFromPrint() -> { kx = false; ky = false; kz = false; heightLost = Lost.MOVED; zHigh = awayTo ?: zHigh }
                cmd in TO_BED -> {
                    // Any print at all (a first layer too); the start sequence's purge lines only where tall.
                    if (printing && buckets.values.any { it.maxTop > LEVEL && counts(it) }) report("bed", "", "${cmd} drives the nozzle down to the bed after ${mm(top)} of print is on it.")
                    kx = false; ky = false; kz = false
                    // Reported only where something is printed; also before that, the height it leaves the head at isn't known.
                    heightLost = Lost.MOVED; zHigh = Double.POSITIVE_INFINITY
                }
                // A tool change, the AMS's travel points and the first-layer scan move the head themselves: afterwards
                // it is not known in X and Y until a move names them.
                cmd.startsWith("T") && cmd.length > 1 && cmd.drop(1).all { it.isDigit() } -> { anywhere(cmd); kx = false; ky = false }
                cmd == "M620.1" -> if (a.containsKey('X') || a.containsKey('Y')) { anywhere(cmd); kx = false; ky = false }
                cmd == "M976" -> { anywhere(cmd); kx = false; ky = false }
                cmd in STAY -> {}
                // Unknown: it may move, and afterwards where the head is is not known either.
                else -> { anywhere(cmd); kx = false; ky = false; kz = false }
            }
        }

        /** After block [b]: what is no longer known, as the printer may have skipped it. */
        fun skipped(b: Block) {
            blocks.lastOrNull()?.let { it.xy = it.xy || b.xy; it.height = it.height || b.height; it.e = it.e || b.e }
            if (b.xy) { kx = false; ky = false }
            if (b.height) {
                // A block that ends higher than it began leaves the nozzle too low if it is skipped: in OrcaSlicer's
                // files for the P1 and X1 printers, only the smooth time-lapse climbs to a layer that begins without a Z hop.
                val climbs = z > b.z0 + LEVEL
                z = min(z, b.z0); kz = false
                if (climbs || zHigh - z > s.hop + LEVEL) heightLost = heightLost ?: if (climbs && s.smooth) Lost.SMOOTH else Lost.SKIPPABLE
            }
            absUnsure = absUnsure || absolute != b.abs0; planeUnsure = planeUnsure || xyPlane != b.xy0
            if (eAbsolute != b.eAbs0) eUnsure = true
            if (b.e || eUnsure) eKnown = false
            // From the first layer on: a height, extrusion or arc read in the wrong mode goes unnoticed later.
            if (absUnsure || eUnsure || planeUnsure) modesUnsure()
        }

        fun modesUnsure() {
            if (printing) report("modes", "", "a block the printer may skip changes the coordinate modes, which Pandy then does not know.")
        }

        /**
         * Whether a G380 is the P3C's own at the end of a print, which takes the plate further from the nozzle: written
         * as Bambu Studio writes it, in absolute coordinates, to a height above any the nozzle can be at, which is
         * already above all that is printed. Any other (another printer or form, a block that may be skipped) is refused.
         */
        fun awayFromPrint(): Boolean {
            val target = awayTo ?: return false
            return s.model == G380_AWAY && absolute && !absUnsure && blocks.isEmpty() && target > z && target > zHigh && target > top && top <= z + LEVEL
        }

        /** A move from a position Pandy lost track of (after homing or an unknown command), at height [zLow] or above. */
        fun lost(zLow: Double) {
            if (!printing || top <= zLow + LEVEL) return
            val l = buckets.values.filter { it.maxTop > zLow + LEVEL && counts(it) }.maxByOrNull { it.maxTop } ?: return
            report("lost", l.label, "a move from where the head's position is not known reaches Z ${mm(zLow)}, below ${name(l.label)} (${mm(l.maxTop)} tall).")
        }

        /** A command the printer may carry out with moves of its own, at the current height, anywhere on the plate. */
        fun anywhere(cmd: String) {
            if (!printing || top <= z + LEVEL) return
            val l = buckets.values.filter { it.maxTop > z + LEVEL && counts(it) }.maxByOrNull { it.maxTop } ?: return
            val what = if (cmd == "M976") "The printer's first-layer scan (M976), which moves the head where Pandy cannot follow it,"
                else "$cmd may move the toolhead and"
            report("anywhere", l.label, "$what starts with the nozzle at Z ${mm(z)}, below ${name(l.label)} (${mm(l.maxTop)} tall).")
        }

        fun move(a: Map<Char, Double>, arc: Int) {
            fun target(axis: Char, cur: Double) = a[axis]?.takeIf { it.isFinite() }?.let { if (absolute) it else cur + it } ?: cur
            val nx = target('X', x); val ny = target('Y', y); val nz = target('Z', z)
            val ev = a['E']?.takeIf { it.isFinite() }
            // Absolute E with the coordinate unknown: any E may be an extrusion.
            val extruding = ev != null && (if (eAbsolute) !eKnown || ev > e + 1e-9 else ev > 1e-9)
            val path: List<P2> = if (arc != 0 && (a.containsKey('I') || a.containsKey('J'))) arcPoints(nx, ny, a['I'] ?: 0.0, a['J'] ?: 0.0, arc, (a['P'] ?: 0.0).toInt())
                else if (arc != 0 && a.containsKey('R')) radiusArc(nx, ny, a['R'] ?: Double.NaN, arc)
                else listOf(P2(x, y), P2(nx, ny))
            // Left unsure by the start sequence, which is the printer maker's: the print's own moves need the modes.
            if (absUnsure || eUnsure && ev != null || planeUnsure && arc != 0) modesUnsure()
            blocks.lastOrNull()?.let {
                if (nx != x || ny != y || !kx && a.containsKey('X') || !ky && a.containsKey('Y')) it.xy = true
                if (nz != z || !kz && a.containsKey('Z')) it.height = true
                if (ev != null) it.e = true
            }
            a['Z']?.takeIf { it.isFinite() }?.let {
                val there = if (absolute) it else zHigh + it
                zHigh = if (absUnsure) Double.POSITIVE_INFINITY else if (blocks.isEmpty()) there else max(zHigh, there)
                if (absUnsure) heightLost = Lost.MOVED
            }
            heightLost?.let { lost ->
                if (extruding && printing) report("height", "", lost.text)
                // Not by a move in a block that may be skipped.
                if (absolute && !absUnsure && blocks.isEmpty() && a['Z']?.isFinite() == true) heightLost = null
            }
            if (absUnsure) { kx = false; ky = false; kz = false }
            // Where the move starts, before it names anything.
            val fromX = kx; val fromY = ky
            if (extruding && printing && !absolute && (!fromX && a.containsKey('X') || !fromY && a.containsKey('Y')))
                report("place", "", "material is laid at a place Pandy does not know.")
            val known = kx && ky && kz
            val scrapes = scraping(nx, ny, nz, lays = ev != null)
            if (!known) {
                // Where the head is not known, the move's path is not either: it may cross the plate anywhere, so
                // nothing printed may be above it, and where it ends is checked once that is known.
                lost(min(z, nz))
                if (absolute && !absUnsure) { kx = kx || a.containsKey('X'); ky = ky || a.containsKey('Y'); kz = kz || a.containsKey('Z') }
                if (kx && ky && kz) check(listOf(P2(nx, ny)), nz)
            } else check(path, min(z, nz), scrapes)
            if (scrapes && nz > z) scrape = null
            if (extruding && change != Change.DONE) {
                val topZ = max(z, nz)
                if (s.scrapes && label.isEmpty() && printing) laid(path, topZ)
                val b = bucket(if (printing) label else START)
                // Only what lands on the plate: purge lines in front of it and the chute behind it are not.
                fun onPlate(p: P2) = p.x >= s.minX && p.x <= s.maxX && p.y >= s.minY && p.y <= s.maxY
                // The outline of a straight extrusion is its ends; only one crossing the plate's edge needs the part on it.
                // The path counts also from a height that isn't known; only without a start there is but its end.
                val points = if (!fromX || !fromY) listOf(P2(nx, ny)) else if (path.all(::onPlate)) path else densify(path)
                if (astray && points.any(::onPlate)) report("height", "", Lost.MOVED.text)
                // The start sequence's low purge lines are left out altogether: only its tall deposits count.
                if (printing || topZ > PURGE_HEIGHT) for (p in points) if (p.x >= s.minX && p.x <= s.maxX && p.y >= s.minY && p.y <= s.maxY) {
                    b.add(topZ, p); if (topZ > top) top = topZ
                }
            }
            if (heightLost == null) astray = false
            x = nx; y = ny; z = nz
            // Relative E moves the extruder's coordinate on too, for a later switch to absolute E.
            if (ev != null) e = if (eAbsolute) ev else e + ev
        }

        /** Points along an arc from the current position to (nx, ny) about the centre (x+i, y+j), [turns] extra circles. */
        fun arcPoints(nx: Double, ny: Double, i: Double, j: Double, dir: Int, turns: Int): List<P2> {
            val cx = x + i; val cy = y + j
            val r = sqrt(i * i + j * j)
            val a0 = atan2(y - cy, x - cx); val a1 = atan2(ny - cy, nx - cx)
            var sweep = a1 - a0
            if (dir > 0) { while (sweep <= 1e-9) sweep += 2 * PI } else { while (sweep >= -1e-9) sweep -= 2 * PI }
            sweep += dir * 2 * PI * turns.coerceIn(0, 100)
            val steps = max(4, ceil(abs(sweep) * max(r, 1.0) / 0.5).toInt().coerceAtMost(2000))
            return (0..steps).map { k -> val t = a0 + sweep * k / steps; P2(cx + r * cos(t), cy + r * sin(t)) }.toMutableList().also {
                it[0] = P2(x, y); it[it.lastIndex] = P2(nx, ny)
            }
        }

        /**
         * An arc given by its radius: the centre is on the chord's perpendicular bisector, on the side the direction
         * and the radius's sign choose (a negative radius is the longer way round). One that cannot be drawn (no
         * radius, a full circle, a chord longer than the diameter) may go anywhere.
         */
        fun radiusArc(nx: Double, ny: Double, r: Double, dir: Int): List<P2> {
            val dx = nx - x; val dy = ny - y; val d = sqrt(dx * dx + dy * dy)
            if (!r.isFinite() || r == 0.0 || d == 0.0 || d > 2 * abs(r) + 1e-6) { anywhere(if (dir < 0) "G2" else "G3"); return listOf(P2(x, y), P2(nx, ny)) }
            val h = sqrt(max(0.0, r * r - d * d / 4))
            // The centre to the left of the chord for counter-clockwise short arcs, to the right for clockwise ones.
            val side = (if (dir > 0) 1.0 else -1.0) * (if (r > 0) 1.0 else -1.0)
            val cx = x + dx / 2 - side * h * dy / d; val cy = y + dy / 2 + side * h * dx / d
            return arcPoints(nx, ny, cx - x, cy - y, dir, 0)
        }

        /** Extra points along long segments, so an extrusion's outline is the line's, not only its ends. */
        fun densify(path: List<P2>): List<P2> {
            if (path.size != 2) return path
            val (p, q) = path
            val len = Planar.distance(p, q)
            if (len <= 5.0) return path
            val k = ceil(len / 5.0).toInt().coerceAtMost(1000)
            return (0..k).map { P2(p.x + (q.x - p.x) * it / k, p.y + (q.y - p.y) * it / k) }
        }

        /** The start sequence's purge lines count only where they are tall. */
        fun counts(b: Bucket) = b.label != START || b.maxTop > PURGE_HEIGHT

        /** [scrapes]: the move is a part of the prime tower's side scrape, where the nozzle may touch the tower. */
        fun check(path: List<P2>, zLow: Double, scrapes: Boolean = false) {
            if (!printing || top <= zLow + LEVEL) return
            var px0 = Double.POSITIVE_INFINITY; var px1 = Double.NEGATIVE_INFINITY; var py0 = Double.POSITIVE_INFINITY; var py1 = Double.NEGATIVE_INFINITY
            for (p in path) { px0 = min(px0, p.x); px1 = max(px1, p.x); py0 = min(py0, p.y); py1 = max(py1, p.y) }
            for (b in buckets.values) {
                if (b.maxTop <= zLow + LEVEL || !counts(b)) continue
                // Far from everything here, out of the rod's reach and below the toolhead's top: nothing to check.
                val gx = max(0.0, max(b.minX - px1, px0 - b.maxX)); val gy = max(0.0, max(b.minY - py1, py0 - b.maxY))
                if (sqrt(gx * gx + gy * gy) >= c.radius && (b.maxTop <= zLow + c.heightToRod || gy >= SequentialPlate.rodReach(c)) && b.maxTop <= zLow + c.heightToLid) continue
                for ((h, r, allow) in TAPER) {
                    val hull = b.above(zLow + h); if (hull.isEmpty()) break
                    val d = distance(path, hull)
                    if (d < r - allow) {
                        val text = "the nozzle, at Z ${mm(zLow)}, comes within ${mm(d)} of ${name(b.label)}, which is ${mm(b.maxTop)} tall."
                        val tower = scrape.takeIf { scrapes && b.label.isEmpty() }
                        if (tower != null && b.maxTop <= tower.z0 + LEVEL) tower.problem = tower.problem ?: (lineNo to text) else report("nozzle", b.label, text)
                        break
                    }
                }
                b.above(zLow + c.nozzleHeight).takeIf { it.isNotEmpty() }?.let { hull ->
                    val d = distance(path, hull)
                    if (d < c.radius - SLACK) report("toolhead", b.label, "the toolhead, ${mm(c.radius)} round the nozzle at Z ${mm(zLow)}, comes within ${mm(d)} of ${name(b.label)}, which is ${mm(b.maxTop)} tall.")
                }
                b.above(zLow + c.heightToRod).takeIf { it.isNotEmpty() }?.let { hull ->
                    val ys = Planar.yRange(hull)
                    val gap = max(ys.start - py1, py0 - ys.endInclusive)
                    if (gap < SequentialPlate.rodReach(c) - SLACK) report("rod", b.label, "the gantry rod, ${mm(c.heightToRod)} above the nozzle at Z ${mm(zLow)}, passes over ${name(b.label)}, which is ${mm(b.maxTop)} tall.")
                }
                if (b.above(zLow + c.heightToLid).isNotEmpty())
                    report("lid", b.label, "the toolhead, ${mm(c.heightToLid)} tall above the nozzle at Z ${mm(zLow)}, is lower than ${name(b.label)}, which is ${mm(b.maxTop)} tall.")
            }
        }

        fun distance(path: List<P2>, hull: List<P2>): Double {
            var best = Double.POSITIVE_INFINITY
            if (path.size == 1) return Planar.pointHull(path[0], hull)
            for (k in 0 until path.size - 1) { best = min(best, Planar.segmentHull(path[k], path[k + 1], hull)); if (best == 0.0) break }
            return best
        }
    }

    private fun mm(v: Double) = SequenceProblem.mm(v)
    internal fun ordinal(n: Int) = n.toString() + when { n % 100 in 11..13 -> "th"; n % 10 == 1 -> "st"; n % 10 == 2 -> "nd"; n % 10 == 3 -> "rd"; else -> "th" }
}

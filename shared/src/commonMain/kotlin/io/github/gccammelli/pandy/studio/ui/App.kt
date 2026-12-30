// SPDX-License-Identifier: MIT
// Copyright (c) Giancarlo Cammelli
package io.github.gccammelli.pandy.studio.ui

import io.github.gccammelli.pandy.ui.*

import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.togetherWith
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateListOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import io.github.gccammelli.pandy.Printer
import io.github.gccammelli.pandy.WebDownload
import io.github.gccammelli.pandy.printerPreset
import io.github.gccammelli.pandy.studio.LocalPlatform
import io.github.gccammelli.pandy.studio.Platform
import io.github.gccammelli.pandy.studio.io.HelperParts
import io.github.gccammelli.pandy.studio.io.PartKind
import io.github.gccammelli.pandy.studio.io.isOutOfMemory
import io.github.gccammelli.pandy.studio.studio.ModelFile
import io.github.gccammelli.pandy.studio.studio.Studio
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.cancelChildren
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import kotlin.coroutines.CoroutineContext

/** Studio's screens, as a back stack inside the Studio tab. */
sealed class StudioScreen {
    data object Home : StudioScreen()
    data object Plate : StudioScreen()
    data class Settings(val page: Int = 0) : StudioScreen()
    /** The settings of the plate's filament [slot]. */
    data class Filament(val slot: Int) : StudioScreen()
    data object About : StudioScreen()
}

class StudioNav {
    val stack = mutableStateListOf<StudioScreen>(StudioScreen.Home)
    val current get() = stack.last()
    fun go(s: StudioScreen) { stack.add(s) }
    fun back(): Boolean = if (stack.size > 1) { stack.removeAt(stack.lastIndex); true } else false
}

/**
 * A sliced plate, ready for the printer: the file, the printer preset it was sliced for and the filaments it uses.
 * [nozzleVolumeTypes]: the nozzle flow types it was sliced for, left first (null: Standard nozzles).
 * [warnings]: what the slicer warned about the plate; shown before printing, never a reason not to.
 * [spools]: the loaded spools its filaments were picked from in Studio, by index in [filaments].
 * [nozzles]: the nozzle each filament is for on a two-nozzle printer ("left", "right"), in [filaments] order; null where that isn't known.
 */
class StudioPrint(val file: ByteArray, val name: String, val printer: String, val filaments: List<Map<String, String>>,
                  val nozzleVolumeTypes: List<String>? = null, val warnings: List<String> = emptyList(),
                  val spools: Map<Int, io.github.gccammelli.pandy.studio.studio.SpoolSource> = emptyMap(),
                  val nozzles: List<String?> = emptyList())

/** What the slicer warned about a plate, on the preview and again on the print sheet. A long list scrolls, so Print stays in reach. */
@Composable
internal fun SlicerWarnings(warnings: List<String>) {
    if (warnings.isEmpty()) return
    Column(Modifier.heightIn(max = 160.dp).verticalScroll(rememberScrollState())) { warnings.forEach { Gap(8.dp); T(it, 13.sp, C.Orange, lh = 18.sp) } }
}

/** The Studio tab's state, kept while the user is on Pandy's other tabs: the plate, where they were, files to open. */
object StudioSession {
    val nav = StudioNav()
    var studio by mutableStateOf<Studio?>(null); private set
    /** Models another app handed to Pandy (name, content, the plate to edit of a project), waiting for the slicer's profiles (or the slicer itself). */
    val pending = mutableStateListOf<Triple<String, ByteArray, Int>>()
    /** The sliced plate the print sheet is showing. */
    var print by mutableStateOf<StudioPrint?>(null)
    /** A newer slicer plugin than the installed one, found when Studio opened ([checkPluginUpdate]). */
    var pluginUpdate by mutableStateOf<PluginDownload?>(null)
    /** Whether this Pandy session has looked for one: once is enough. */
    var pluginChecked = false
    /** The version an update was handed to Android's installer for, until it is installed. */
    var pluginInstalling by mutableStateOf<String?>(null)
    /** Counts handoffs to Android's installer, so each one is watched afresh. */
    var pluginAttempt by mutableStateOf(0)
    var notice by mutableStateOf<String?>(null)
    private val scope by lazy { CoroutineScope(SupervisorJob() + Dispatchers.Main) }

    /** The name of the file being opened, while it is read: the tab waits for it ([OpeningOverlay]). */
    var opening by mutableStateOf<String?>(null); private set
    /**
     * Set once the files are read and about to go in the editor, which can take seconds and can't be stopped: the card says
     * so, without Cancel. To be completed when that has been drawn.
     */
    internal var adding by mutableStateOf<CompletableDeferred<Unit>?>(null); private set
    /** The card with Cancel is on the screen ([OpeningOverlay]). Not when Studio isn't shown, or a file opens before the card would show. */
    internal var cardShows = false

    /** Where files are read: never on the main thread, as a big one takes long. */
    internal var reading: CoroutineContext = Dispatchers.Default
    /** Files open here rather than in a screen's own scope: leaving the screen or the tab doesn't lose one half way. */
    private var openings = openingScope()
    /** Where the copies for the recently opened list are written ([keep]). */
    private var copies = openingScope()
    private fun openingScope() = CoroutineScope(SupervisorJob() + Dispatchers.Main)
    /** Files open one after the other, in the order they were asked for. */
    private var turn = Mutex()

    /** The plate editor is open: it takes the whole screen, without Pandy's tab bar. */
    val fullScreen get() = nav.stack.size > 1

    /** [preferredPrinter]: the connected printer's preset, chosen the first time. */
    fun start(platform: Platform, preferredPrinter: String?, scope: CoroutineScope = this.scope): Studio =
        studio ?: Studio(platform, scope).also { studio = it; recents = Recents(platform, reading); it.load(preferredPrinter) }

    /** The files opened lately, for the first screen; null until Studio has started. */
    var recents by mutableStateOf<Recents?>(null)

    /**
     * A file opened with Pandy. A model goes to Studio's plate; a 3MF project (plates, profiles: what the editor can't
     * keep) goes to the print sheet MakerWorld models use, unless [project] is false: the print sheet's "Open in Studio"
     * opens all its plates in the editor, on plate [plate]. An open print sheet keeps its model: it is shown, and [refused] gets
     * the reason. False for anything else.
     */
    fun open(name: String, bytes: ByteArray, project: Boolean = isProject(name, bytes), plate: Int = 1, refused: (String) -> Unit = {}): Boolean {
        val lower = name.lowercase()
        if (!lower.endsWith(".stl") && !lower.endsWith(".3mf")) return false
        Nav.stack.clear()
        if (project) {
            Nav.tab = 0
            if (!openPrintSheet(WebDownload(null, name, null, bytes, printSheet = true))) refused(PRINT_SHEET_BUSY)
        } else {
            Nav.tab = STUDIO_TAB
            pending += Triple(name, bytes, plate)
        }
        return true
    }

    /** Whether a file is a 3MF project rather than a plain model. Unpacks the file: call it off the main thread for files from other apps. */
    fun isProject(name: String, bytes: ByteArray) = Studio.isProject(name, bytes)

    /** Puts the waiting files in the editor, once the profiles are loaded and no other file is being opened. */
    fun takePending() {
        if (opening != null) return
        val s = studio?.takeIf { it.library != null } ?: return
        if (pending.isEmpty()) return
        val files = pending.toList(); pending.clear()
        offer(s, nav, files)
    }

    /** Files that wait for the user to say what they do to the project that is open. [withoutHelpers]: as [put] was told. [from]: the batches they were opened in. */
    class Question internal constructor(val studio: Studio, val nav: StudioNav, val files: List<Triple<String, ByteArray, Int>>, val withoutHelpers: List<Triple<String, ByteArray, Int>>, internal val from: List<Batch>)

    /** Files opened while the editor already holds some: null when there is nothing to ask. Answered with [answer]. */
    var asking by mutableStateOf<Question?>(null); private set

    /** Asks about [files], together with those already asked about: one answer goes for all of them. */
    private fun ask(s: Studio, nav: StudioNav, files: List<Triple<String, ByteArray, Int>>, withoutHelpers: List<Triple<String, ByteArray, Int>> = emptyList(), from: Batch? = null) {
        asking = Question(s, nav, asking?.files.orEmpty() + files, asking?.withoutHelpers.orEmpty() + withoutHelpers, asking?.from.orEmpty() + listOfNotNull(from))
    }

    /**
     * Opens files that arrived from outside the tab, where nothing says whether they are a new project or join this one,
     * then shows the plate. An empty editor just takes them; one with models in it asks first whether they are replaced
     * or joined ([asking]), as opening is not adding. Files that arrive while a question waits go with its answer.
     */
    fun offer(s: Studio, nav: StudioNav, files: List<Triple<String, ByteArray, Int>>) {
        if (asking != null || s.scene.allObjects.isNotEmpty()) ask(s, nav, files)
        else startOpening { if (put(s, nav, files, null)) showPlate(nav) }
    }

    /**
     * Files opened together. [giveUp]: as [put] was told; null once one of them has opened, as the others join it. [from]:
     * the batches they came from, whose other files join it too.
     */
    internal class Batch(giveUp: Set<Long>?, private val from: List<Batch> = emptyList()) {
        var giveUp = giveUp; private set
        fun opened() { giveUp = null; from.forEach { it.opened() } }
    }

    /** A file with parts that aren't solid ([helpers]), which waits for the user to say what becomes of it. */
    class HelperQuestion internal constructor(val studio: Studio, val nav: StudioNav, val file: Triple<String, ByteArray, Int>, val helpers: HelperParts, internal val batch: Batch)

    /** Files that aren't open because of such parts, asked about one by one. Answered with [answerHelpers]. */
    val askingHelpers = mutableStateListOf<HelperQuestion>()

    enum class HelperAnswer { OpenWithout, Print, Cancel }

    /**
     * The user's answer about the first of [askingHelpers]: opened without those parts, printed as it is, or neither. While a
     * print sheet is open it can't be printed: the question stays, and [refused] gets the reason.
     */
    fun answerHelpers(answer: HelperAnswer, refused: (String) -> Unit = {}) {
        val q = askingHelpers.removeFirstOrNull() ?: return
        when (answer) {
            HelperAnswer.OpenWithout -> startOpening { if (put(q.studio, q.nav, listOf(q.file), q.batch, withoutHelpers = listOf(q.file))) showPlate(q.nav) }
            HelperAnswer.Print -> open(q.file.first, q.file.second, project = true) { askingHelpers.add(0, q); refused(it) }
            HelperAnswer.Cancel -> Unit
        }
    }

    /** Runs [work], which opens files, after what is being opened already. It starts at once when nothing is. */
    private fun <T> startOpening(work: suspend () -> T): Deferred<T> =
        openings.async(start = CoroutineStart.UNDISPATCHED) { turn.withLock { work() } }

    /** As [startOpening], and waits for it. The file still opens when the caller goes away meanwhile. */
    internal suspend fun <T> open(work: suspend () -> T): T = startOpening(work).await()

    /** Runs [work], which gets hold of file [name] and opens it: the screen is locked from the start, not only once there is something to read. */
    internal suspend fun <T> opening(name: String, work: suspend () -> T): T { opening = name; return try { work() } finally { opening = null } }

    /**
     * Stops opening files: the one being read and those after it change nothing, and those from other apps that wait for
     * it ([pending]) are dropped, so none opens by itself afterwards. A file that arrives later opens as usual.
     */
    fun cancelOpening() { pending.clear(); openings.coroutineContext.cancelChildren() }

    /**
     * Takes Cancel off the card before the files go in: the screen stands still from then on, and a button on it that does
     * nothing any more would look like a Cancel that was ignored. Waits until that has been drawn, but not for long: an
     * app in the background draws nothing. Up to the end of this, Cancel still counts.
     */
    private suspend fun lastCall(somethingToAdd: Boolean) {
        if (cardShows && somethingToAdd) {
            val drawn = CompletableDeferred<Unit>().also { adding = it }
            withTimeoutOrNull(CARD_DRAWN_WITHIN) { drawn.await() }
        }
        // Also a file that fails after Cancel says so with its own error: without this, those before it would still go in.
        currentCoroutineContext().ensureActive()
    }
    private const val CARD_DRAWN_WITHIN = 500L

    /** The plate, with the tab's first screen behind it, wherever in the tab the user was. */
    fun showPlate(nav: StudioNav) {
        if (nav.current != StudioScreen.Plate) { nav.stack.clear(); nav.stack += listOf(StudioScreen.Home, StudioScreen.Plate) }
    }

    /** The models in the editor: what the user agrees to give up by opening another project now ([put]). */
    internal fun models(s: Studio): Set<Long> = s.scene.allObjects.mapTo(HashSet()) { it.id }

    /**
     * Puts files (name, content, the plate to edit of a project) in the editor. Without [giveUp] they are added to the
     * project that is open; with it they are a new project: the first file that opens takes the place of the models
     * [giveUp] names, and the others join it. Is there another model by then, a sample or a file that came meanwhile,
     * nobody agreed to lose that one, and the user is asked instead.
     *
     * All are read first, off the main thread ([opening] says which), and then go in the editor together: cancelled
     * before that, nothing has changed. One that can't be opened is reported and left out; true when any opened. Call it
     * through [open] or [offer], so files open one at a time.
     *
     * A file with parts that aren't solid doesn't go in: the user is asked about it ([askingHelpers]). [withoutHelpers]:
     * the files they agreed to open without them.
     */
    internal suspend fun put(s: Studio, nav: StudioNav, files: List<Triple<String, ByteArray, Int>>, giveUp: Set<Long>?, withoutHelpers: List<Triple<String, ByteArray, Int>> = emptyList()): Boolean =
        put(s, nav, files, Batch(giveUp), withoutHelpers)

    private suspend fun put(s: Studio, nav: StudioNav, files: List<Triple<String, ByteArray, Int>>, batch: Batch, withoutHelpers: List<Triple<String, ByteArray, Int>>): Boolean {
        val read = ArrayDeque<Pair<Triple<String, ByteArray, Int>, ModelFile>>()
        val opened = mutableListOf<Triple<String, ByteArray, Int>>()
        val failed = mutableListOf<String>()
        try {
            files.forEach { file ->
                val (name, bytes) = file
                opening = name
                try {
                    read += file to withContext(reading) { ModelFile.read(name, bytes) { ensureActive() } }
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Throwable) { // also running out of memory, which only says that this file is too big
                    failed += openFailure(name, e)
                }
            }
            lastCall(read.isNotEmpty())
            // From here to the end nothing waits, so no Cancel comes in between. What is in the editor is let go of here.
            val giveUp = batch.giveUp
            val held = read.filter { (file, content) -> !content.helpers.isEmpty && !(file in withoutHelpers && content.helpers.canBeLeftOut) }
            read.removeAll(held)
            held.forEach { (file, content) -> askingHelpers += HelperQuestion(s, nav, file, content.helpers, batch) }
            if (giveUp != null && read.isNotEmpty() && !giveUp.containsAll(models(s))) { ask(s, nav, read.map { it.first }, withoutHelpers, batch); read.clear() }
            while (read.isNotEmpty()) {
                val (file, content) = read.removeFirst()
                try { s.addFile(content, file.third, batch.giveUp != null, file in withoutHelpers); opened += file; batch.opened() } catch (e: Throwable) { failed += openFailure(file.first, e) }
            }
            if (failed.isNotEmpty()) notice = failed.joinToString("\n")
        } finally {
            opening = null; adding = null
        }
        opened.forEach { (name, bytes) -> keep(name, bytes) }
        return opened.isNotEmpty()
    }

    /**
     * Keeps a copy of a file that is in the editor now, for the recently opened list. Nobody waits for it and Cancel
     * doesn't reach it: the file is open. A copy that can't be written is no reason to say it didn't open.
     */
    private fun keep(name: String, bytes: ByteArray) {
        val list = recents ?: return
        copies.launch(start = CoroutineStart.UNDISPATCHED) { runCatching { list.remember(name, bytes) } }
    }

    /** The user's answer to [asking]: the files replace the project, or join it; null leaves it as it was and drops them. */
    fun answer(replace: Boolean?) {
        val q = asking ?: return
        asking = null
        if (replace == null) return
        val giveUp = if (replace) models(q.studio) else null
        startOpening { if (put(q.studio, q.nav, q.files, Batch(giveUp, q.from), q.withoutHelpers)) showPlate(q.nav) }
    }

    /** Back inside the tab; false at its first screen. */
    fun back(): Boolean = nav.back()

    fun reset() { SlicerDownload.reset(); cancelOpening(); openings = openingScope(); copies.coroutineContext.cancelChildren(); copies = openingScope(); turn = Mutex(); opening = null; adding = null; cardShows = false; reading = Dispatchers.Default; studio = null; recents = null; pending.clear(); asking = null; askingHelpers.clear(); print = null; notice = null; pluginUpdate = null; pluginChecked = false; pluginInstalling = null; pluginAttempt = 0; nav.stack.clear(); nav.stack += StudioScreen.Home }
}

/**
 * Lets the user pick models and adds them to the plate being edited; a file that can't be opened is reported, the rest
 * still open. [opened] runs once any has, also when the screen that asked is gone by then.
 */
suspend fun pickModels(platform: Platform, studio: Studio, opened: () -> Unit = {}): Boolean {
    val files = picked(platform) ?: return false
    if (files.isEmpty()) return false
    StudioSession.notice = null
    return StudioSession.open { StudioSession.put(studio, StudioSession.nav, files.map { (name, bytes) -> Triple(name, bytes, 1) }, null).also { if (it) opened() } }
}

/**
 * Lets the user pick a model or project and opens it as the project: what was open is replaced, and only once a file
 * has opened (a closed picker or an unreadable file leaves it as it was). The plate is shown.
 */
suspend fun openProject(platform: Platform, studio: Studio, nav: StudioNav) {
    val giveUp = StudioSession.models(studio) // what is open now, before the picker: that is what the user agreed to
    val files = picked(platform) ?: return
    if (files.isEmpty()) return
    StudioSession.notice = null
    StudioSession.open { replaceProject(studio, nav, files, giveUp) }
}

/**
 * Puts [files] in place of the project (its models: [giveUp]) and shows the plate, once one has opened. A question that
 * waits stays: from now on it is about this project.
 */
private suspend fun replaceProject(studio: Studio, nav: StudioNav, files: List<Pair<String, ByteArray>>, giveUp: Set<Long>) {
    if (!StudioSession.put(studio, nav, files.map { (name, bytes) -> Triple(name, bytes, 1) }, giveUp)) return
    StudioSession.showPlate(nav)
}

/** What the user is told about a file that didn't open; [name]: null when it isn't known. */
fun openFailure(name: String?, e: Throwable) =
    "Couldn't open ${name ?: "the file"}: " + if (isOutOfMemory(e)) "it needs more memory than this phone gives Pandy." else e.message ?: e.toString()

/** The files the user picks; null when the picker fails, which is reported. */
private suspend fun picked(platform: Platform): List<Pair<String, ByteArray>>? = try {
    platform.pickModels()
} catch (e: CancellationException) {
    throw e // the screen that asked is gone: nothing failed
} catch (e: Throwable) { // its own words, unless a file was too big to read
    StudioSession.notice = if (isOutOfMemory(e)) openFailure(null, e) else e.message ?: e.toString(); null
}

/**
 * Opens a recently opened file again as the project (replacing what is open). A copy that is gone is said so and leaves
 * the list; one that can't be read now stays in it.
 */
suspend fun openRecent(studio: Studio, nav: StudioNav, file: RecentFile) {
    val giveUp = StudioSession.models(studio)
    StudioSession.open { StudioSession.opening(file.name) {
        val bytes = try {
            StudioSession.recents?.read(file)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Throwable) {
            currentCoroutineContext().ensureActive() // cancelled meanwhile: nobody waits for this error
            StudioSession.notice = openFailure(file.name, e); return@opening
        }
        if (bytes == null) StudioSession.notice = "${file.name} is no longer kept on this phone. Open it from its file again."
        else { StudioSession.notice = null; replaceProject(studio, nav, listOf(file.name to bytes), giveUp) }
    } }
}

/** Lets the user pick models and adds them to the open project, then shows the plate they went on. */
suspend fun addToProject(platform: Platform, studio: Studio, nav: StudioNav) {
    pickModels(platform, studio) { StudioSession.showPlate(nav) }
}

/** "3 models on 2 plates": what a project holds, for the screens that offer to keep or replace it. */
fun projectSummary(studio: Studio): String {
    val models = studio.scene.allObjects.size
    val plates = studio.scene.plates.count { it.objects.isNotEmpty() }.coerceAtLeast(1)
    return "$models model${if (models == 1) "" else "s"} on $plates plate${if (plates == 1) "" else "s"}"
}

/**
 * Asks what a file that arrived from another app (or the print sheet) does to the project that is open: replace it,
 * be added to it, or nothing.
 */
@Composable
fun OpenChoiceSheet(studio: Studio) {
    if (StudioSession.asking == null) return
    Sheet({ StudioSession.answer(null) }, "A project is already open", confirm = "Replace the project", onConfirm = { StudioSession.answer(true) }) {
        T("It has ${projectSummary(studio)}. Replacing removes ${if (studio.scene.allObjects.size == 1) "it" else "them"}: projects can't be saved yet.", 15.sp, C.Sub, lh = 20.sp)
        Gap(16.dp)
        OutlineButton("Add to the project", C.Accent) { StudioSession.answer(false) }
    }
}

/** Asks what becomes of a file with parts that aren't solid, which the editor can't keep. One question at a time. */
@Composable
fun HelperPartsSheet() {
    val q = StudioSession.askingHelpers.firstOrNull()?.takeIf { StudioSession.asking == null && StudioSession.opening == null } ?: return
    val print = q.helpers.workInPrint; val open = q.helpers.canBeLeftOut
    val ui = io.github.gccammelli.pandy.LocalPlatform.current
    fun answer(a: StudioSession.HelperAnswer) = StudioSession.answerHelpers(a, ui::toast)
    Sheet({ answer(StudioSession.HelperAnswer.Cancel) }, "Studio can't use all of this project", confirm = if (print) "Print the whole project" else null,
        onConfirm = { answer(StudioSession.HelperAnswer.Print) }) {
        T("${q.file.first} has ${q.helpers}. " + when {
            print -> "Studio can't use them yet. Print slices the project as it was made, with them."
            else -> "Neither Studio nor Print can use them yet. To keep them, slice the project on a computer, with the slicer it was made with."
        }, 15.sp, C.Sub, lh = 20.sp)
        Gap(10.dp)
        T(when {
            q.helpers.alone -> "It can't be opened in Studio without them: nothing solid would be left."
            open -> "You can open it in Studio without them. The shape stays the same, but what they change or mark is lost."
            PartKind.Negative in q.helpers.kinds -> "It can't be opened in Studio without them: negative parts cut into the model, and their holes would be filled."
            else -> "It can't be opened in Studio without them: the shape could change."
        }, 15.sp, C.Sub, lh = 20.sp)
        Gap(16.dp)
        if (open) OutlineButton("Open without them", C.Accent) { answer(StudioSession.HelperAnswer.OpenWithout) }
        if (!print) Gap(16.dp)
    }
}

/** A shared file's name with the extension Studio goes by: its own, else what the content is (a 3MF is a ZIP archive). */
fun sharedModelName(name: String, bytes: ByteArray): String = when {
    name.lowercase().let { it.endsWith(".stl") || it.endsWith(".3mf") } -> name
    name.contains('.') && !name.lowercase().endsWith(".bin") -> name
    bytes.size > 4 && bytes[0] == 0x50.toByte() && bytes[1] == 0x4b.toByte() -> "$name.3mf"
    else -> "$name.stl"
}

/** Studio's place in Pandy's bottom bar. */
const val STUDIO_TAB = 3

/** The Studio tab: the plate editor when the slicer plugin is installed, else how to get it. */
@Composable
fun StudioTab(p: Printer) {
    val ui = io.github.gccammelli.pandy.LocalPlatform.current
    val host = ui.studio ?: return
    var installed by remember { mutableStateOf(ui.phoneSlicerAvailable()) }
    if (!installed) {
        LaunchedEffect(Unit) { while (!ui.phoneSlicerAvailable()) delay(1000); installed = true }
        GetSlicer()
        return
    }
    val preset = printerPreset(p.model, p.state("sensor.nozzle_diameter"))
    val studio = remember { StudioSession.start(host, preset) }
    // Slices for the connected printer's nozzles: a High Flow nozzle needs a plate sliced for it, or the printer refuses it.
    // An unreported nozzle size isn't taken for 0.4 mm here.
    val known = preset.takeIf { p.state("sensor.nozzle_diameter") != null }
    val flow = io.github.gccammelli.pandy.nozzleFlows(p)
    LaunchedEffect(studio, known, flow, p.serial) { studio.setConnectedNozzles(known, flow, p.serial) }
    val nav = StudioSession.nav
    LaunchedEffect(Unit) {
        SlicerDownload.installed()
        // An update installed while Studio was away: its offer goes, and so does the failure it was for.
        reconcilePluginUpdate(ui)
        checkPluginUpdate(ui)
    }
    LaunchedEffect(studio.library, StudioSession.pending.size, StudioSession.opening) { StudioSession.takePending() }
    CompositionLocalProvider(LocalPlatform provides host) {
        OpeningOverlay(StudioSession.opening, StudioSession::cancelOpening) {
            AnimatedContent(nav.current, transitionSpec = { fadeIn() togetherWith fadeOut() }, label = "studio") { s ->
                when (s) {
                    StudioScreen.Home -> Home(studio, nav, p)
                    StudioScreen.Plate -> PlateScreen(studio, nav, p)
                    is StudioScreen.Settings -> SettingsScreen(studio, nav, s.page)
                    is StudioScreen.Filament -> FilamentSettingsScreen(studio, nav, s.slot)
                    StudioScreen.About -> AboutScreen(studio, nav)
                }
            }
        }
    }
    OpenChoiceSheet(studio)
    HelperPartsSheet()
    StudioSession.print?.let { StudioPrintSheet(it, p) { StudioSession.print = null } }
}

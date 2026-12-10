// SPDX-License-Identifier: MIT
// Copyright (c) Giancarlo Cammelli
package io.github.gccammelli.pandy.studio.ui

import io.github.gccammelli.pandy.ui.*

import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.togetherWith
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateListOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import io.github.gccammelli.pandy.Printer
import io.github.gccammelli.pandy.WebDownload
import io.github.gccammelli.pandy.printerPreset
import io.github.gccammelli.pandy.studio.LocalPlatform
import io.github.gccammelli.pandy.studio.Platform
import io.github.gccammelli.pandy.studio.studio.Studio
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay

/** Studio's screens, as a back stack inside the Studio tab. */
sealed class StudioScreen {
    data object Home : StudioScreen()
    data object Plate : StudioScreen()
    data class Settings(val page: Int = 0) : StudioScreen()
    data object About : StudioScreen()
}

class StudioNav {
    val stack = mutableStateListOf<StudioScreen>(StudioScreen.Home)
    val current get() = stack.last()
    fun go(s: StudioScreen) { stack.add(s) }
    fun back(): Boolean = if (stack.size > 1) { stack.removeAt(stack.lastIndex); true } else false
}

/** A sliced plate, ready for the printer: the file, the printer preset it was sliced for and the filaments it uses. */
class StudioPrint(val file: ByteArray, val name: String, val printer: String, val filaments: List<Map<String, String>>)

/** The Studio tab's state, kept while the user is on Pandy's other tabs: the plate, where they were, files to open. */
object StudioSession {
    val nav = StudioNav()
    var studio by mutableStateOf<Studio?>(null); private set
    /** Models another app handed to Pandy, waiting for the slicer's profiles (or the slicer itself). */
    val pending = mutableStateListOf<Pair<String, ByteArray>>()
    /** The plate to open a pending project on, by file name (plate 1 otherwise). */
    private val pendingPlates = mutableMapOf<String, Int>()
    /** The sliced plate the print sheet is showing. */
    var print by mutableStateOf<StudioPrint?>(null)
    var notice by mutableStateOf<String?>(null)
    private val scope by lazy { CoroutineScope(SupervisorJob() + Dispatchers.Main) }

    /** The plate editor is open: it takes the whole screen, without Pandy's tab bar. */
    val fullScreen get() = nav.stack.size > 1

    /** [preferredPrinter]: the connected printer's preset, chosen the first time. */
    fun start(platform: Platform, preferredPrinter: String?, scope: CoroutineScope = this.scope): Studio =
        studio ?: Studio(platform, scope).also { studio = it; it.load(preferredPrinter) }

    /**
     * A file opened with Pandy. A model goes to Studio's plate; a 3MF project (plates, profiles: what the editor can't
     * keep) goes to the print sheet MakerWorld models use, unless [project] is false: the print sheet's "Open in Studio"
     * opens all its plates in the editor, on plate [plate]. False for anything else.
     */
    fun open(name: String, bytes: ByteArray, project: Boolean = isProject(name, bytes), plate: Int = 1): Boolean {
        val lower = name.lowercase()
        if (!lower.endsWith(".stl") && !lower.endsWith(".3mf")) return false
        Nav.stack.clear()
        if (project) {
            Nav.tab = 0
            debugDownload.value = WebDownload(null, name, null, bytes, printSheet = true)
        } else {
            Nav.tab = STUDIO_TAB
            pending += name to bytes
            if (plate != 1) pendingPlates[name] = plate else pendingPlates.remove(name)
        }
        return true
    }

    /** Whether a file is a 3MF project rather than a plain model. Unpacks the file: call it off the main thread for files from other apps. */
    fun isProject(name: String, bytes: ByteArray) = Studio.isProject(name, bytes)

    /** Puts the waiting files in the editor, once the profiles are loaded. */
    fun takePending() {
        val s = studio?.takeIf { it.library != null } ?: return
        if (pending.isEmpty()) return
        val files = pending.map { (name, bytes) -> Triple(name, bytes, pendingPlates.remove(name) ?: 1) }; pending.clear()
        offer(s, nav, files)
    }

    /**
     * What to do with models opened while the editor already holds some: null when there is nothing to ask. Called with
     * true they take the place of what is in the editor, with false they join the plate being edited.
     */
    var asking by mutableStateOf<((replace: Boolean) -> Unit)?>(null); private set

    /**
     * Opens something in the editor through [put] (true when it opened anything), then shows the plate. An empty editor
     * just takes it; one with models in it asks first whether they are replaced or joined ([asking]), as opening is not
     * adding. Models opened while a question waits go with its answer.
     */
    fun offer(s: Studio, nav: StudioNav, put: (replace: Boolean) -> Boolean) {
        val open = { replace: Boolean ->
            if (put(replace) && nav.current != StudioScreen.Plate) { nav.stack.clear(); nav.stack += listOf(StudioScreen.Home, StudioScreen.Plate) }
        }
        val before = asking
        val both: (Boolean) -> Unit = { replace -> before?.invoke(replace); open(false) }
        if (before != null) asking = both
        else if (s.scene.allObjects.isNotEmpty()) asking = open
        else open(false)
    }

    /** Offers files (name, content, the plate to edit of a project): one that can't be opened is reported, the rest still open. */
    fun offer(s: Studio, nav: StudioNav, files: List<Triple<String, ByteArray, Int>>) = offer(s, nav) { replace ->
        var opened = false // the first file that opens replaces what was there; the others join it
        files.forEach { (name, bytes, plate) ->
            runCatching { s.addFile(name, bytes, plate, replace && !opened); opened = true }.onFailure { notice = "Couldn't open $name: ${it.message ?: it}" }
        }
        opened
    }

    /** The user's answer to [asking]; null leaves the editor as it was and drops what was being opened. */
    fun answer(replace: Boolean?) { val put = asking; asking = null; if (replace != null) put?.invoke(replace) }

    /** Back inside the tab; false at its first screen. */
    fun back(): Boolean = nav.back()

    fun reset() { studio = null; pending.clear(); pendingPlates.clear(); asking = null; print = null; notice = null; nav.stack.clear(); nav.stack += StudioScreen.Home }
}

/** Lets the user pick models and adds them to the plate being edited; a file that can't be opened is reported, the rest still open. */
suspend fun pickModels(platform: Platform, studio: Studio): Boolean {
    val files = runCatching { platform.pickModels() }.getOrElse { StudioSession.notice = it.message ?: it.toString(); return false }
    if (files.isNotEmpty()) StudioSession.notice = null
    var added = false
    files.forEach { (name, bytes) -> runCatching { studio.addFile(name, bytes); added = true }.onFailure { StudioSession.notice = "Couldn't open $name: ${it.message ?: it}" } }
    return added
}

/** Lets the user pick models to open: in an empty editor straight away, else once they say whether to replace what is there. */
suspend fun openModels(platform: Platform, studio: Studio, nav: StudioNav) {
    val files = runCatching { platform.pickModels() }.getOrElse { StudioSession.notice = it.message ?: it.toString(); return }
    if (files.isEmpty()) return
    StudioSession.notice = null
    StudioSession.offer(studio, nav, files.map { (name, bytes) -> Triple(name, bytes, 1) })
}

/** Asks what opening a model does to the models already in the editor: replace them, join them, or nothing. */
@Composable
fun OpenChoiceSheet(studio: Studio) {
    if (StudioSession.asking == null) return
    val count = studio.scene.allObjects.size
    Sheet({ StudioSession.answer(null) }, "Replace what's on the plate?", confirm = "Replace", onConfirm = { StudioSession.answer(true) }) {
        T("Studio already has $count model${if (count == 1) "" else "s"} open. Replacing removes ${if (count == 1) "it" else "them"}: plates can't be saved yet.", 15.sp, C.Sub, lh = 20.sp)
        Gap(16.dp)
        OutlineButton("Add to the plate", C.Accent) { StudioSession.answer(false) }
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
    val studio = remember { StudioSession.start(host, printerPreset(p.model, p.state("sensor.nozzle_diameter"))) }
    val nav = StudioSession.nav
    LaunchedEffect(studio.library, StudioSession.pending.size) { StudioSession.takePending() }
    CompositionLocalProvider(LocalPlatform provides host) {
        AnimatedContent(nav.current, transitionSpec = { fadeIn() togetherWith fadeOut() }, label = "studio") { s ->
            when (s) {
                StudioScreen.Home -> Home(studio, nav)
                StudioScreen.Plate -> PlateScreen(studio, nav)
                is StudioScreen.Settings -> SettingsScreen(studio, nav, s.page)
                StudioScreen.About -> AboutScreen(studio, nav)
            }
        }
    }
    OpenChoiceSheet(studio)
    StudioSession.print?.let { StudioPrintSheet(it, p) { StudioSession.print = null } }
}

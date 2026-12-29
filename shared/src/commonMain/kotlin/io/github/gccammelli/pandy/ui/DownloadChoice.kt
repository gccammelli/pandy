package io.github.gccammelli.pandy.ui

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.SheetValue
import androidx.compose.material3.rememberModalBottomSheetState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshotFlow
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import io.github.gccammelli.pandy.ArchivedModel
import io.github.gccammelli.pandy.PrintableDownload
import io.github.gccammelli.pandy.WebDownload
import io.github.gccammelli.pandy.openPrintable
import io.github.gccammelli.pandy.shortName
import io.github.gccammelli.pandy.OUT_OF_MEMORY
import io.github.gccammelli.pandy.OriginalDownload
import io.github.gccammelli.pandy.studio.io.isOutOfMemory
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.withContext

/** Opens a download; a variable only so tests can slow it. */
internal var openDownload: (String, ByteArray, () -> Unit) -> PrintableDownload = ::openPrintable

private sealed interface Choice {
    data object Ask : Choice
    /** Fetching and opening the download, or unpacking the [picked] model of it. */
    class Open(val picked: ArchivedModel? = null, val models: List<ArchivedModel>? = null) : Choice
    class Pick(val models: List<ArchivedModel>) : Choice
    /** [models]: the others to pick from instead. */
    class Problem(val message: String, val models: List<ArchivedModel>? = null) : Choice
}

/**
 * Asks what to do with a file that a site Pandy only browses handed over: print it or save it. Print fetches it once, opens a ZIP
 * and lets the person pick one of its models; [print] then gets that model for the print sheet, where everything else is decided. When it can't take it
 * (false), the question comes back; true ends it, also when the person closed it meanwhile.
 * [save] gets the download, with its bytes when they are here already. Closing the sheet at any point stops and forgets it all.
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun DownloadChoice(d: WebDownload, close: () -> Unit, save: (WebDownload) -> Unit, print: (WebDownload) -> Boolean) {
    var stage by remember(d) { mutableStateOf<Choice>(Choice.Ask) }
    var fetched by remember(d) { mutableStateOf(d.bytes) }
    var status by remember(d) { mutableStateOf("") }
    val sheet = rememberModalBottomSheetState(skipPartiallyExpanded = true)
    fun saveIt() = save(fetched?.let { WebDownload(null, d.name, null, it) } ?: d)

    (stage as? Choice.Open)?.let { open ->
        LaunchedEffect(open) {
            stage = try {
                status = "Downloading…"
                val bytes = fetched ?: withContext(Dispatchers.Default) { downloadModel(d.url!!, d.cookies) }.also { fetched = it }
                status = "Opening…"
                when (val found = withContext(Dispatchers.Default) { open.picked?.unpack { ensureActive() } ?: openDownload(d.name, bytes) { ensureActive() } }) {
                    is PrintableDownload.Several -> Choice.Pick(found.models)
                    is PrintableDownload.Model -> {
                        // Not once the sheet is on its way out: it is closed then, and this stops with it.
                        snapshotFlow { sheet.targetValue }.first { it != SheetValue.Hidden }
                        val taken = print(WebDownload(null, found.name, null, found.bytes, printSheet = true, original = OriginalDownload(WebDownload(d.url, d.name, d.cookies, bytes))))
                        if (taken) return@LaunchedEffect
                        Choice.Ask
                    }
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Throwable) {
                // Also when the download itself doesn't fit in memory.
                Choice.Problem(if (isOutOfMemory(e)) OUT_OF_MEMORY else e.message ?: "Couldn't open ${shortName(d.name)}", open.models)
            }
        }
    }

    Sheet(sheet, close, if (stage is Choice.Pick) "Which model do you want to print?" else d.name, confirm = null) {
        when (val now = stage) {
            Choice.Ask -> {
                T("Print it with Pandy, or save it to this phone?", 14.sp, C.Sub, lh = 19.sp)
                Gap(20.dp)
                AccentButton("Print") { stage = Choice.Open() }
                Gap(12.dp)
                OutlineButton("Save", C.Text) { saveIt() }
            }
            is Choice.Open -> Row(Modifier.fillMaxWidth().padding(vertical = 16.dp), Arrangement.spacedBy(12.dp), Alignment.CenterVertically) {
                CircularProgressIndicator(Modifier.size(22.dp), C.Accent, 2.dp)
                T(status, 15.sp, C.Sub)
            }
            is Choice.Pick -> {
                val folders = now.models.distinctBy { it.folder }.size > 1 // one folder for all of them tells nothing
                // Takes the height the button below leaves, which stays in sight on a short screen too.
                LazyColumn(Modifier.fillMaxWidth().weight(1f, fill = false).heightIn(max = 420.dp)) {
                    items(now.models) { m ->
                        Column(Modifier.fillMaxWidth().clickable { stage = Choice.Open(m, now.models) }.padding(vertical = 12.dp)) {
                            T(m.name, 16.sp, maxLines = 2)
                            Gap(2.dp)
                            T(listOf(if (folders) m.folder else "", sizeText(m.size)).filter { it.isNotEmpty() }.joinToString(" · "), 13.sp, C.Sub, maxLines = 2)
                        }
                    }
                }
                Gap(16.dp)
                OutlineButton("Save the whole file instead", C.Text) { saveIt() }
            }
            is Choice.Problem -> {
                T(now.message, 15.sp, C.Text, lh = 21.sp, maxLines = 8)
                Gap(20.dp)
                now.models?.let { AccentButton("Choose another model") { stage = Choice.Pick(it) }; Gap(12.dp) }
                if (now.models == null) AccentButton("Save") { saveIt() } else OutlineButton("Save the whole file instead", C.Text) { saveIt() }
            }
        }
        Gap(20.dp)
    }
}

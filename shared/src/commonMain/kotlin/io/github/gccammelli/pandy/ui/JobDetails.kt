package io.github.gccammelli.pandy.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Pause
import androidx.compose.material.icons.filled.PlayArrow
import androidx.compose.material.icons.filled.Stop
import androidx.compose.material.icons.outlined.ContentCut
import androidx.compose.material.icons.outlined.Share
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Icon
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import io.github.gccammelli.pandy.CachedFile
import io.github.gccammelli.pandy.DirectPrinter
import io.github.gccammelli.pandy.HaBackend
import io.github.gccammelli.pandy.LocalPlatform
import io.github.gccammelli.pandy.MAX_PREVIEW_3MF_BYTES
import io.github.gccammelli.pandy.PreviewMesh
import io.github.gccammelli.pandy.Printer
import io.github.gccammelli.pandy.Repo
import io.github.gccammelli.pandy.activePlate
import io.github.gccammelli.pandy.activeSpool
import io.github.gccammelli.pandy.button
import io.github.gccammelli.pandy.printHistory
import io.github.gccammelli.pandy.readPreviewMesh
import io.github.gccammelli.pandy.setSpeed
import io.github.gccammelli.pandy.slicePlateInfo
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.datetime.TimeZone
import kotlinx.datetime.toLocalDateTime
import kotlin.math.roundToInt
import kotlin.time.Clock
import kotlin.time.Instant

/** Formats the print summary into human-readable text for sharing. */
fun buildPrintShareText(p: Printer): String {
    val model = p.task ?: "3D Print"
    val printerName = p.name.ifBlank { p.model }
    val totalG = p.printWeight
    val totalM = p.printLength
    val lines = mutableListOf<String>()
    lines += "Print on $printerName: $model"
    if (p.printing) {
        lines += "• Progress: ${p.progress}%"
        val left = formatFinishTime(p.remaining)
        if (left != null) lines += "• Est. Finish: $left"
    } else if (p.status == "finish") {
        lines += "• Status: Completed successfully"
    }
    if (totalG != null && totalG > 0) {
        val usedG = formatDec(totalG * (p.progress / 100.0))
        lines += "• Weight: $usedG g / ${formatDec(totalG)} g"
        val rate = Repo.spoolPricePerKg(p.activeSpool()?.second)
        if (rate != null) {
            val cost = formatDec((totalG / 1000.0) * rate, 2)
            lines += "• Estimated Cost: ~$cost ${Repo.filamentCurrency}"
        }
    }
    if (totalM != null && totalM > 0) {
        lines += "• Length: ${formatDec(totalM)} m"
    }
    return lines.joinToString("\n")
}

/** Formats the expected finish time on the user's clock (e.g. "17:45"). */
fun formatFinishTime(remainingMinutes: Double?): String? {
    if (remainingMinutes == null || remainingMinutes <= 0.0) return null
    val finishMs = Clock.System.now().toEpochMilliseconds() + (remainingMinutes * 60_000).toLong()
    val local = Instant.fromEpochMilliseconds(finishMs).toLocalDateTime(TimeZone.currentSystemDefault())
    val hh = local.hour.toString().padStart(2, '0')
    val mm = local.minute.toString().padStart(2, '0')
    return "$hh:$mm"
}

/** A past moment on the user's clock, as day and time (e.g. "29 Dec 13:41"). */
fun formatPastTime(epochMs: Long): String {
    val t = Instant.fromEpochMilliseconds(epochMs).toLocalDateTime(TimeZone.currentSystemDefault())
    val month = t.month.name.take(3).lowercase().replaceFirstChar { it.uppercase() }
    return "${t.day} $month ${t.hour.toString().padStart(2, '0')}:${t.minute.toString().padStart(2, '0')}"
}

private fun normalizeJobStem(raw: String): String =
    raw.trim()
        .substringAfterLast('/')
        .replace(Regex("""(?i)\.gcode\.3mf$|\.3mf$|\.gcode$"""), "")
        .replace('_', ' ')
        .trim()

/** Strictly matches a cached history file to the current job's non-blank task or gcode name. */
internal fun matchHistoryFile(history: List<CachedFile>, task: String?, gcodeFile: String?): CachedFile? {
    val targets = buildSet {
        task?.let(::normalizeJobStem)?.takeIf { it.isNotEmpty() }?.let { add(it.lowercase()) }
        gcodeFile?.let(::normalizeJobStem)?.takeIf { it.isNotEmpty() && !it.startsWith("plate ", ignoreCase = true) }?.let { add(it.lowercase()) }
    }
    if (targets.isEmpty()) return null
    return history.firstOrNull { h ->
        normalizeJobStem(h.title).lowercase() in targets || normalizeJobStem(h.name).lowercase() in targets
    }
}

/** The first of [values] that is a real amount: Home Assistant's, its file cache's, then the printer's own file. */
internal fun firstPositive(vararg values: Double?): Double? = values.firstOrNull { it != null && it > 0.0 }

private fun formatDec(v: Double, decimals: Int = 1): String {
    val factor = if (decimals == 2) 100.0 else 10.0
    return ((v * factor).roundToInt() / factor).toString()
}

internal data class ExtraJobData(
    val coverUrl: String? = null,
    val modelPath: String? = null,
    val weightGrams: Double? = null,
    val lengthMeters: Double? = null,
    val loaded: Boolean = true,
)

internal suspend fun loadHaExtraJobData(extras: HaBackend, p: Printer): ExtraJobData = withContext(Dispatchers.Default) {
    val history = runCatching { extras.printHistory(p.serial) }.getOrNull().orEmpty()
    val match = matchHistoryFile(history, p.task, p.gcodeFile) ?: return@withContext ExtraJobData(loaded = true)
    val sliceXml = runCatching {
        extras.get("/api/bambu_lab/file_cache/" + match.path.removeSuffix(".3mf") + ".slice_info.config")
    }.getOrNull()
    val plateInfo = sliceXml?.let { slicePlateInfo(it, p.activePlate()) }
    ExtraJobData(
        coverUrl = match.thumbUrl,
        modelPath = match.path.takeIf { match.size in 1..MAX_PREVIEW_3MF_BYTES },
        weightGrams = plateInfo?.weightGrams,
        lengthMeters = plateInfo?.lengthMeters,
        loaded = true,
    )
}

internal suspend fun loadJobPreviewMesh(
    direct: DirectPrinter?,
    haExtras: HaBackend?,
    modelPath: String?,
    plate: Int?,
): PreviewMesh? = withContext(Dispatchers.Default) {
    if (direct != null) {
        val directMesh = runCatching { direct.loadJobMesh(plate) }.getOrNull()
        if (directMesh != null) return@withContext directMesh
    }
    if (haExtras == null || modelPath == null) return@withContext null
    runCatching {
        val modelBytes = haExtras.bytes("/api/bambu_lab/file_cache/$modelPath")
        readPreviewMesh(modelBytes, plate)
    }.getOrNull()
}

private sealed interface MeshLoadState {
    data object Idle : MeshLoadState
    data object Loading : MeshLoadState
    data class Ready(val mesh: PreviewMesh) : MeshLoadState
    data object Unavailable : MeshLoadState
}

/**
 * Detailed Print Job Inspector: interactive 3D preview (drag to orbit, pinch to zoom) and contrast toggle,
 * progress breakdown with clock completion time, on-the-fly speed controls, material consumption,
 * configurable filament cost estimation, and print summary sharing.
 */
@Composable
fun JobDetailsScreen(p: Printer) {
    val err = errorToast()
    val pl = LocalPlatform.current
    val scope = rememberCoroutineScope()
    val sharing = remember { mutableStateOf(false) }
    var confirmStop by remember { mutableStateOf(false) }
    // 0 = Default Theme, 1 = High-contrast Light, 2 = High-contrast Dark
    var contrastMode by remember { mutableStateOf(0) }
    val jobKey = "${p.serial}|${p.task.orEmpty()}|${p.gcodeFile.orEmpty()}"
    var show3d by remember(jobKey) { mutableStateOf(false) }
    var interacting3d by remember(jobKey) { mutableStateOf(false) }
    val direct = Repo.directPrinter?.takeIf { it.config.serial == p.serial }

    val haExtras = Repo.extras.takeIf { it != null && it !is DirectPrinter }
    val extraJobData by produceState<ExtraJobData?>(if (haExtras != null) null else ExtraJobData(loaded = true), jobKey, haExtras) {
        // Never re-list / and /cache over FTPS mid-print in Direct LAN mode: DirectPrinter.checkJob already populates LanJob.
        value = if (haExtras != null) loadHaExtraJobData(haExtras, p) else ExtraJobData(loaded = true)
    }

    var meshState by remember(jobKey) {
        val initial = when {
            p.mesh != null -> MeshLoadState.Ready(p.mesh!!)
            direct?.jobMeshUnavailable == true -> MeshLoadState.Unavailable
            else -> MeshLoadState.Idle
        }
        mutableStateOf<MeshLoadState>(initial)
    }

    LaunchedEffect(show3d, jobKey, extraJobData?.modelPath, p.mesh) {
        val existing = p.mesh
        if (existing != null) {
            meshState = MeshLoadState.Ready(existing)
            return@LaunchedEffect
        }
        if (!show3d || meshState !is MeshLoadState.Idle) return@LaunchedEffect
        meshState = MeshLoadState.Loading
        val found = loadJobPreviewMesh(direct, haExtras, extraJobData?.modelPath, p.activePlate())
        if (found != null) {
            meshState = MeshLoadState.Ready(found)
        } else {
            // "No 3D" only once the printer's file was read and has no model, or was looked for to the end. While it is
            // still being looked for (a print that just started, a busy printer), the button stays for a later tap.
            meshState = if (direct?.jobMeshUnavailable == false) MeshLoadState.Idle else MeshLoadState.Unavailable
            show3d = false
        }
    }
    // A later look that finds the job's file replaces the miss: offer the 3D view again.
    val directHasNoMesh = direct?.jobMeshUnavailable
    LaunchedEffect(directHasNoMesh) {
        if (directHasNoMesh == false && meshState is MeshLoadState.Unavailable) meshState = MeshLoadState.Idle
    }

    val mesh = (meshState as? MeshLoadState.Ready)?.mesh ?: p.mesh
    val meshUnavailable = meshState is MeshLoadState.Unavailable
    val canShow3d = !meshUnavailable && (mesh != null || extraJobData?.modelPath != null || direct != null)
    val coverImg = p.coverImage ?: extraJobData?.coverUrl
    val totalG = firstPositive(p.printWeight, extraJobData?.weightGrams, direct?.jobWeightGrams)
    val totalM = firstPositive(p.printLength, extraJobData?.lengthMeters, direct?.jobLengthMeters)
    val isExtraLoaded = extraJobData?.loaded == true

    fun sharePrint() {
        if (sharing.value) return
        sharing.value = true
        scope.launch {
            try {
                val bytes = coverImg?.let { url ->
                    withContext(Dispatchers.Default) { runCatching { Repo.ha?.bytes(url) }.getOrNull() }
                }
                pl.share(buildPrintShareText(p), bytes, p.task ?: "Print Summary")
            } finally {
                sharing.value = false
            }
        }
    }

    Page(
        "Print Details",
        { Nav.back() },
        action = {
            Box(
                Modifier.size(40.dp).clip(CircleShape).clickable(onClick = ::sharePrint),
                contentAlignment = Alignment.Center,
            ) {
                Icon(Icons.Outlined.Share, "Share", Modifier.size(20.dp), tint = C.Text)
            }
        },
    ) {
        val scrollState = rememberScrollState()
        Column(
            Modifier.fillMaxSize()
                .verticalScroll(scrollState, enabled = !interacting3d)
                .padding(horizontal = 16.dp)
        ) {
            Gap(12.dp)

            // ---------- 1. Model Preview with Interactive 3D Orbit/Pinch & Contrast Toggle ----------
            val previewBg = when (contrastMode) {
                1 -> Color(0xFFF7F7F7)
                2 -> Color(0xFF141414)
                else -> C.Fill
            }
            val spoolColor = p.activeSpool()?.second?.color ?: 0xFF888888L
            val visibleMesh = if (show3d || coverImg == null) mesh else null
            Box(
                Modifier.fillMaxWidth().height(240.dp)
                    .clip(RoundedCornerShape(12.dp))
                    .background(previewBg)
                    .border(1.dp, C.Line, RoundedCornerShape(12.dp)),
                contentAlignment = Alignment.Center,
            ) {
                when {
                    visibleMesh != null -> {
                        Box(Modifier.fillMaxSize().testTag("job_details_3d_preview")) {
                            PreviewMeshCanvas(visibleMesh, listOf(spoolColor), showPlate = true, onInteracting = { interacting3d = it })
                        }
                    }
                    show3d && meshState is MeshLoadState.Loading -> {
                        Column(horizontalAlignment = Alignment.CenterHorizontally) {
                            CircularProgressIndicator(color = C.Accent, modifier = Modifier.size(32.dp), strokeWidth = 2.5.dp)
                            Gap(10.dp)
                            T("Loading 3D preview...", 12.sp, C.Sub)
                        }
                    }
                    coverImg != null -> {
                        HaImage(coverImg, Modifier.fillMaxSize().padding(12.dp))
                    }
                    !isExtraLoaded -> {
                        Column(horizontalAlignment = Alignment.CenterHorizontally) {
                            CircularProgressIndicator(color = C.Accent, modifier = Modifier.size(32.dp), strokeWidth = 2.5.dp)
                            Gap(10.dp)
                            T("Loading model preview...", 12.sp, C.Sub)
                        }
                    }
                    else -> {
                        Column(horizontalAlignment = Alignment.CenterHorizontally) {
                            PrinterArt(Modifier.size(72.dp), ams = false, lit = false)
                            Gap(8.dp)
                            T(p.task ?: "Current Print", 13.sp, C.Text, FontWeight.Medium)
                            T("3D preview not included in print file", 11.sp, C.Sub)
                        }
                    }
                }

                if (visibleMesh != null) {
                    Box(
                        Modifier.align(Alignment.TopStart).padding(10.dp)
                            .clip(RoundedCornerShape(14.dp))
                            .background(C.Card.copy(alpha = 0.85f))
                            .border(1.dp, C.Line, RoundedCornerShape(14.dp))
                            .padding(horizontal = 8.dp, vertical = 4.dp)
                    ) {
                        T("Drag to rotate · Pinch to zoom", 10.sp, C.Sub, FontWeight.Medium)
                    }
                }

                Row(
                    Modifier.align(Alignment.BottomEnd).padding(10.dp),
                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                ) {
                    if (meshUnavailable) {
                        Box(
                            Modifier.clip(RoundedCornerShape(16.dp))
                                .background(C.Card.copy(alpha = 0.85f))
                                .border(1.dp, C.Line, RoundedCornerShape(16.dp))
                                .padding(horizontal = 10.dp, vertical = 5.dp)
                        ) {
                            T("No 3D", 11.sp, C.Sub, FontWeight.Medium)
                        }
                    } else if (canShow3d) {
                        Box(
                            Modifier.clip(RoundedCornerShape(16.dp))
                                .background(if (show3d) C.Accent else C.Card.copy(alpha = 0.85f))
                                .border(1.dp, if (show3d) C.Accent else C.Line, RoundedCornerShape(16.dp))
                                .clickable { show3d = !show3d }
                                .padding(horizontal = 10.dp, vertical = 5.dp)
                        ) {
                            T(if (show3d) "2D Photo" else "View 3D", 11.sp, if (show3d) C.OnAccent else C.Text, FontWeight.Bold)
                        }
                    }

                    Box(
                        Modifier.clip(RoundedCornerShape(16.dp))
                            .background(C.Card.copy(alpha = 0.85f))
                            .border(1.dp, C.Line, RoundedCornerShape(16.dp))
                            .clickable { contrastMode = (contrastMode + 1) % 3 }
                            .padding(horizontal = 10.dp, vertical = 5.dp)
                    ) {
                        val label = when (contrastMode) {
                            1 -> "Contrast: Light"
                            2 -> "Contrast: Dark"
                            else -> "Contrast: Auto"
                        }
                        T(label, 11.sp, C.Text, FontWeight.Medium)
                    }
                }
            }

            Gap(14.dp)
            T(p.task ?: "Current Print", 20.sp, weight = FontWeight.Bold, maxLines = 2)
            Gap(2.dp)
            val subDetails = listOfNotNull(
                p.model,
                stageText(p.stage),
                p.layer?.let { "Layer $it of ${p.layers ?: "?"}" },
            ).joinToString(" · ")
            T(subDetails, 13.sp, C.Sub)

            Gap(14.dp)

            // ---------- 2. Progress & Timing Card ----------
            Card(padding = androidx.compose.foundation.layout.PaddingValues(16.dp)) {
                Row(verticalAlignment = Alignment.Bottom) {
                    T("${p.progress}", 28.sp, weight = FontWeight.Bold)
                    T("%", 14.sp, C.Sub, modifier = Modifier.padding(bottom = 4.dp))
                    Spacer(Modifier.weight(1f))
                    val finish = formatFinishTime(p.remaining)
                    if (finish != null) {
                        T("Ends at $finish", 13.sp, C.Accent, FontWeight.Medium)
                    } else {
                        T(if (p.paused) "Paused" else "About ${minutes(p.remaining)} left", 13.sp, C.Sub)
                    }
                }
                Gap(10.dp)
                Bar(p.progress / 100f, C.Accent)
                Gap(12.dp)
                Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
                    T("Remaining: ${minutes(p.remaining)}", 12.sp, C.Sub)
                    p.layer?.let { T("Layer $it / ${p.layers ?: "?"}", 12.sp, C.Sub) }
                }

                if (p.status == "finish") {
                    Gap(14.dp)
                    Row(
                        Modifier.fillMaxWidth()
                            .clip(RoundedCornerShape(10.dp))
                            .background(C.Accent)
                            .clickable(onClick = ::sharePrint)
                            .padding(vertical = 10.dp),
                        horizontalArrangement = Arrangement.Center,
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Icon(Icons.Outlined.Share, null, Modifier.size(16.dp), tint = C.OnAccent)
                        Spacer(Modifier.width(8.dp))
                        T("Share Print Summary", 13.sp, C.OnAccent, FontWeight.Bold)
                    }
                }
            }

            // ---------- 3. Print Speed Selector (only while printing) ----------
            if (p.printing) {
                Gap(16.dp)
                T("Print Speed", 15.sp, weight = FontWeight.Bold)
                Gap(8.dp)
                val speeds = listOf(
                    "silent" to "Silent\n50%",
                    "standard" to "Standard\n100%",
                    "sport" to "Sport\n124%",
                    "ludicrous" to "Ludicrous\n166%",
                )
                Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    speeds.forEach { (key, title) ->
                        val sel = p.speed.equals(key, ignoreCase = true)
                        Box(
                            Modifier.weight(1f)
                                .clip(RoundedCornerShape(10.dp))
                                .background(if (sel) C.Accent else C.Fill)
                                .border(1.dp, if (sel) C.Accent else C.Line, RoundedCornerShape(10.dp))
                                .clickable { p.setSpeed(key, err) }
                                .padding(vertical = 10.dp),
                            contentAlignment = Alignment.Center,
                        ) {
                            T(title, 12.sp, if (sel) C.OnAccent else C.Text, weight = if (sel) FontWeight.Bold else FontWeight.Normal, align = androidx.compose.ui.text.style.TextAlign.Center)
                        }
                    }
                }
            }

            Gap(16.dp)

            // ---------- 4. Filament & Cost Estimation Card ----------
            T("Material & Cost", 15.sp, weight = FontWeight.Bold)
            Gap(8.dp)
            Card(padding = androidx.compose.foundation.layout.PaddingValues(16.dp)) {
                val feeding = p.activeSpool()
                if (feeding != null) {
                    val (slotName, spool) = feeding
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Box(Modifier.size(12.dp).clip(CircleShape).background(Color(spool.color)))
                        Spacer(Modifier.width(8.dp))
                        T("$slotName · ${spool.name.ifBlank { spool.type }}", 14.sp, weight = FontWeight.Medium)
                        Spacer(Modifier.weight(1f))
                        if (spool.remain >= 0) {
                            T("${spool.remain}% remain", 12.sp, C.Sub)
                        }
                    }
                    Gap(12.dp)
                }

                if (totalG != null) {
                    val usedG = totalG * (p.progress / 100.0)
                    DetailMetricRow("Weight", "${formatDec(usedG)} g / ${formatDec(totalG)} g")
                    Gap(8.dp)
                } else if (!isExtraLoaded) {
                    DetailMetricRow("Weight", "Calculating from slice data...")
                    Gap(8.dp)
                } else {
                    DetailMetricRow("Weight", "Not specified in print file")
                    Gap(8.dp)
                }
                if (totalM != null) {
                    val usedM = totalM * (p.progress / 100.0)
                    DetailMetricRow("Length", "${formatDec(usedM)} m / ${formatDec(totalM)} m")
                    Gap(8.dp)
                }

                val rate = Repo.spoolPricePerKg(feeding?.second)
                val currency = Repo.filamentCurrency
                if (totalG != null && rate != null) {
                    val costUsed = (totalG * (p.progress / 100.0) / 1000.0) * rate
                    val costTotal = (totalG / 1000.0) * rate
                    DetailMetricRow("Estimated Cost (${formatDec(rate)} $currency/kg)", "${formatDec(costUsed, 2)} $currency used (${formatDec(costTotal, 2)} $currency total)")
                } else if (!isExtraLoaded) {
                    DetailMetricRow("Estimated Cost", "Calculating...")
                } else {
                    DetailMetricRow("Status", stageText(p.stage) ?: if (p.status == "finish") "Completed" else "Printing")
                }
            }

            // ---------- 5. Job Actions (Skip / Pause / Stop) ----------
            if (p.printing) {
                Gap(16.dp)
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp), modifier = Modifier.fillMaxWidth()) {
                    if (p.objects.size > 1) {
                        JobButton(Icons.Outlined.ContentCut, "Skip Parts", C.Text) { Nav.go(Screen.Skip) }
                    }
                    if (p.paused) {
                        JobButton(Icons.Default.PlayArrow, "Resume", C.Text) { p.button("resume", err) }
                    } else {
                        JobButton(Icons.Default.Pause, "Pause", C.Text) { p.button("pause", err) }
                    }
                    JobButton(Icons.Default.Stop, "Stop", C.Red) { confirmStop = true }
                }
            }

            Gap(28.dp)
        }
    }

    if (confirmStop) {
        AlertDialog(
            { confirmStop = false },
            containerColor = C.Card,
            title = { T("Stop printing?", 17.sp, weight = FontWeight.Bold) },
            text = { T("The print can't be resumed after it's stopped.", 14.sp, C.Sub) },
            confirmButton = { TextButton({ confirmStop = false; p.button("stop", err) }) { T("Stop", 15.sp, C.Red, FontWeight.Medium) } },
            dismissButton = { TextButton({ confirmStop = false }) { T("Cancel", 15.sp, C.Sub) } },
        )
    }
}

@Composable
private fun DetailMetricRow(label: String, value: String) = Row(verticalAlignment = Alignment.CenterVertically) {
    T(label, 13.sp, C.Sub)
    Spacer(Modifier.weight(1f))
    T(value, 13.sp, C.Text, FontWeight.Medium)
}

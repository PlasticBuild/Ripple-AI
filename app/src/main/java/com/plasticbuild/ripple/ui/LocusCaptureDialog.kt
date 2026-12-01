package com.plasticbuild.ripple.ui

import android.graphics.Bitmap
import android.graphics.Rect
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.Image
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import com.plasticbuild.ripple.*
import kotlinx.coroutines.*
import java.util.concurrent.atomic.AtomicBoolean

private data class LocusCaptureReadinessKey(val image: Bitmap, val preferredCatalog: String?,
    val revision: Int, val cpuPhase: LocusDownloadPhase, val npuPhase: LocusDownloadPhase)
private data class LocusCaptureReadiness(val key: LocusCaptureReadinessKey,
    val selection: LocusRoutePolicy.Selection, val choices: List<LocusNpuCatalog.Entry>, val setupAvailable: Boolean)

/** Explicit grounding preview. Selecting the result uses the same crop route as a drawn circle. */
@Composable
internal fun LocusCaptureDialog(image: Bitmap, onDismiss: () -> Unit, onSelect: (Rect) -> Unit, onInspectText: ((Rect) -> Unit)? = null) {
    val context = LocalContext.current.applicationContext
    val scope = rememberCoroutineScope()
    val alive = remember(image) { AtomicBoolean(true) }
    val downloads by LocusModelManager.status.collectAsState()
    val npuDownloads by LocusNpuDownloads.status.collectAsState()
    val transferBusy = downloads.busy || npuDownloads.busy
    var readiness by remember(image) { mutableStateOf<LocusCaptureReadiness?>(null) }
    var npuSelection by remember(image) { mutableStateOf(LocusNpuModelManager.preferredCatalog(context)) }
    var routeRevision by remember(image) { mutableIntStateOf(0) }
    var expression by remember(image) { mutableStateOf("") }
    var message by remember(image) { mutableStateOf<String?>(null) }
    var error by remember(image) { mutableStateOf<String?>(null) }
    var job by remember(image) { mutableStateOf<Job?>(null) }
    var busy by remember(image) { mutableStateOf(false) }
    var result by remember(image) { mutableStateOf<LocusResult?>(null) }
    fun current() = alive.get() && !image.isRecycled
    fun stop() { job?.cancel(); result = null }
    fun readinessKey() = LocusCaptureReadinessKey(image, npuSelection, routeRevision, downloads.phase, npuDownloads.phase)
    fun matchingReadiness() = readiness?.takeIf { it.key == readinessKey() }
    val currentReadiness = matchingReadiness()
    val canFind = currentReadiness?.selection?.let { it !is LocusRoutePolicy.Selection.Unavailable } == true
    // A preference refresh must not unmount a focused editor that was already usable.
    val showEditor = canFind || currentReadiness == null &&
        readiness?.selection?.let { it !is LocusRoutePolicy.Selection.Unavailable } == true
    val npuChoices = readiness?.choices.orEmpty()
    val npuSetupAvailable = readiness?.setupAvailable == true
    DisposableEffect(alive) { onDispose { alive.set(false); job?.cancel() } }
    LaunchedEffect(readinessKey()) {
        val expected = readinessKey()
        try {
            val (preferences, inspected) = withContext(Dispatchers.IO) {
                val before = LocusNpuModelManager.preferredCatalog(context)
                val choices = LocusNpuModelManager.installedChoices(context)
                val setup = LocusNpuDownloads.available(context)
                val selection = LocusNpuModelManager.select(context)
                val after = LocusNpuModelManager.preferredCatalog(context)
                (before to after) to LocusCaptureReadiness(expected, selection, choices, setup)
            }
            ensureActive()
            if (!current() || expected.image !== image || expected != readinessKey()) return@LaunchedEffect
            if (preferences.first != preferences.second || preferences.second != expected.preferredCatalog) {
                npuSelection = preferences.second
                routeRevision++
            } else readiness = inspected
        } catch (cancelled: CancellationException) { throw cancelled }
        catch (failure: Exception) { if (current() && expected == readinessKey()) error = failure.message?.take(240) ?: "Could not check local vision files." }
    }
    fun find() {
        val selected = matchingReadiness()?.selection
        if (busy || transferBusy || selected == null || selected is LocusRoutePolicy.Selection.Unavailable || !current()) return
        error = null; result = null; busy = true; message = "Waiting for local compute…"
        job = scope.launch {
            try {
                val found = LocusGrounding.find(context, image, expression) { if (current()) message = it }
                ensureActive()
                if (current()) { result = found; message = "Review the highlighted area before using it." }
            } catch (_: CancellationException) { if (current()) message = "Stopped." }
            catch (failure: Exception) { if (current()) error = failure.message?.take(240) ?: "Local vision could not finish." }
            finally { if (current()) busy = false }
        }
    }
    Dialog(onDismissRequest = { stop(); onDismiss() }, properties = DialogProperties(usePlatformDefaultWidth = false)) {
        Surface(Modifier.fillMaxWidth(.94f).heightIn(max = 660.dp), shape = MaterialTheme.shapes.extraLarge) {
            Column(Modifier.verticalScroll(rememberScrollState()).padding(20.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
                Text("Find on screen", style = MaterialTheme.typography.titleLarge)
                Text("Describe an object or area. LOCUS finds its position in this capture locally; review the result before selecting it.")
                when (val selected = currentReadiness?.selection) {
                    is LocusRoutePolicy.Selection.CpuOriginal -> Text(if (npuSelection == null) "Execution: original CPU" else "Execution: CPU fallback · preferred NPU unavailable")
                    is LocusRoutePolicy.Selection.Npu -> Text("Execution: experimental NPU · review every result")
                    is LocusRoutePolicy.Selection.Unavailable -> Text(selected.reason)
                    null -> Text("Checking local vision files…")
                }
                if(npuChoices.isNotEmpty()) {
                    Row(horizontalArrangement=Arrangement.spacedBy(8.dp)) {
                        TextButton(enabled=!busy && !transferBusy,onClick={LocusNpuModelManager.chooseCpu(context);npuSelection=null;result=null;routeRevision++}) {Text("CPU")}
                        if(npuChoices.size==1)TextButton(enabled=!busy && !transferBusy,onClick={
                            runCatching {LocusNpuModelManager.chooseInstalledNpu(context,npuChoices.single().id)}
                                .onSuccess {npuSelection=npuChoices.single().id;result=null;routeRevision++}.onFailure {error=it.message}
                        }) {Text("NPU (experimental)")}
                    }
                }
                if (LocusNative.available() && npuSetupAvailable && npuChoices.isEmpty()) {
                    Text("Optional NPU setup: 6.08 GB. Download it to use experimental NPU local vision on this phone.")
                    Text("Downloading does not change the selected backend. Choose NPU after setup completes.")
                    if (npuDownloads.busy) {
                        Text(if (npuDownloads.phase == LocusDownloadPhase.VERIFYING) "Verifying NPU files…" else
                            if (npuDownloads.phase == LocusDownloadPhase.REMOVING) "Removing incomplete NPU setup…" else
                            "Downloading NPU setup · ${(npuDownloads.downloadedBytes * 100 / npuDownloads.totalBytes.coerceAtLeast(1)).coerceIn(0,100)}%")
                        LinearProgressIndicator(modifier = Modifier.fillMaxWidth())
                        if (npuDownloads.phase != LocusDownloadPhase.REMOVING) TextButton(onClick = { LocusNpuDownloads.pause() }) { Text("Pause NPU setup") }
                    } else {
                        val restart = npuDownloads.phase in setOf(LocusDownloadPhase.PAUSED, LocusDownloadPhase.ERROR)
                        if (restart) Text("Restart removes this incomplete NPU setup and downloads it again.")
                        Button(enabled = !busy && !transferBusy && currentReadiness != null, onClick = {
                            if (current() && !busy && !transferBusy && matchingReadiness() != null)
                                runCatching { if (restart) LocusNpuDownloads.restart(context) else LocusNpuDownloads.download(context) }
                                    .onFailure { error = it.message }
                        }) { Text(if (restart) "Restart incomplete NPU setup" else "Download NPU setup") }
                    }
                    npuDownloads.message?.let { Text(it) }
                }
                if (!LocusNative.available()) {
                    Text("Native LOCUS is not included in this APK. Install a supported ARM64 build to use this tool.")
                } else if (currentReadiness?.selection is LocusRoutePolicy.Selection.Unavailable) {
                    Text("Optional CPU model: 7.76 GB of model files, downloaded directly from Hugging Face. No API key is needed. Captures stay on this device.")
                    Text("NPU setup does not require this CPU download.")
                    Text("Local vision currently needs at least 6 GiB of available memory. It releases Ripple's idle chat model before loading.")
                    if (downloads.busy) {
                        Text(if (downloads.phase == LocusDownloadPhase.VERIFYING) "Verifying files…" else
                            "Downloading · ${(downloads.downloadedBytes * 100 / downloads.totalBytes.coerceAtLeast(1)).coerceIn(0,100)}%")
                        LinearProgressIndicator(modifier = Modifier.fillMaxWidth())
                        if (downloads.phase != LocusDownloadPhase.REMOVING) TextButton(onClick = { LocusModelManager.pause() }) { Text("Pause download") }
                    } else Button(enabled = !busy && !transferBusy, onClick = {
                        if (current() && !busy && !transferBusy && matchingReadiness()?.selection is LocusRoutePolicy.Selection.Unavailable)
                            runCatching { LocusModelManager.download(context) }.onFailure { error = it.message }
                    }) {
                        Text(if (downloads.downloadedBytes > 0) "Resume download" else "Download LOCUS")
                    }
                } else if (showEditor) {
                    OutlinedTextField(value = expression, onValueChange = { value ->
                        if (value.toByteArray(Charsets.UTF_8).size <= LocusProtocol.MAX_EXPRESSION_BYTES && '\u0000' !in value) {
                            expression = value; result = null
                        }
                    }, modifier = Modifier.fillMaxWidth(), enabled = !busy, maxLines = 3,
                        label = { Text("What should LOCUS find?") }, placeholder = { Text("For example, the blue circle") })
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        Button(onClick = ::find, enabled = !busy && !transferBusy && canFind && expression.isNotBlank()) { Text("Find") }
                        if (busy) TextButton(onClick = ::stop) { Text("Stop") }
                        else TextButton(onClick = {
                            if (current() && !busy && !transferBusy && matchingReadiness() != null) {
                                result=null
                                val selected=npuSelection
                                if(selected==null) {
                                    routeRevision++
                                    val removal = LocusModelManager.remove(context)
                                    scope.launch {
                                        try { removal.join() }
                                        finally { if (current()) routeRevision++ }
                                    }
                                }
                                else {busy=true;job=scope.launch {
                                    try {LocusNpuModelManager.remove(context,selected)}
                                    catch(failure:Exception){error=failure.message?.take(240)}
                                    finally { if (current()) { npuSelection=LocusNpuModelManager.preferredCatalog(context);routeRevision++;busy=false } }
                                }}
                            }
                        }, enabled = !transferBusy && currentReadiness != null) { Text(if(npuSelection==null)"Remove model" else "Remove NPU files") }
                    }
                    if (busy) LinearProgressIndicator(modifier = Modifier.fillMaxWidth())
                    result?.let { found ->
                        Box(Modifier.fillMaxWidth().height(220.dp)) {
                            Image(image.asImageBitmap(), null, Modifier.fillMaxSize(), contentScale = ContentScale.Fit)
                            Canvas(Modifier.fillMaxSize()) {
                                val fit = minOf(size.width / image.width, size.height / image.height)
                                val left = (size.width - image.width * fit) / 2
                                val top = (size.height - image.height * fit) / 2
                                val p = found.pixels
                                drawRect(Color.Cyan, Offset(left + p[0] * fit, top + p[1] * fit),
                                    Size((p[2] - p[0]) * fit, (p[3] - p[1]) * fit), style = Stroke(3.dp.toPx()))
                            }
                        }
                        Text("Model confidence: ${(found.confidence * 100).toInt()}% · This can be wrong.")
                        found.refinement?.let { Text(it.previewMessage) }
                        Button(onClick = { if (current() && !busy) onSelect(found.selection()) }) { Text("Use selection") }
                        if (onInspectText != null) TextButton(onClick = {
                            if (current() && !busy) onInspectText(found.selection())
                        }) { Text("Inspect text in selection") }
                    }
                }
                downloads.message?.let { Text(it) }
                message?.let { Text(it) }; error?.let { Text(it, color = MaterialTheme.colorScheme.error) }
                TextButton(onClick = { stop(); onDismiss() }) { Text("Close") }
            }
        }
    }
}

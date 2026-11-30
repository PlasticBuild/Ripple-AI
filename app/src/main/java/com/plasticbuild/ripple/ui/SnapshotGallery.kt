/* Original project: AKS-Labs. PlasticBuild additions, GPL-3.0-or-later. */
package com.plasticbuild.ripple.ui

import com.plasticbuild.ripple.ui.DialogBackdropBlur

import com.plasticbuild.ripple.ui.BlurredAlertDialog as AlertDialog

import android.content.Intent
import android.content.ClipData
import android.content.SharedPreferences
import android.content.res.Configuration
import android.app.Activity
import android.content.Context
import android.graphics.Bitmap
import android.text.format.DateFormat
import android.text.format.Formatter
import androidx.activity.compose.BackHandler
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.border
import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.foundation.gestures.detectVerticalDragGestures
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.grid.GridCells
import androidx.compose.foundation.lazy.grid.GridItemSpan
import androidx.compose.foundation.lazy.grid.LazyVerticalGrid
import androidx.compose.foundation.lazy.grid.items
import androidx.compose.foundation.lazy.grid.rememberLazyGridState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.*
import androidx.compose.material.icons.outlined.PushPin
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.Lifecycle
import com.plasticbuild.ripple.data.BitmapRepository
import com.plasticbuild.ripple.data.Snapshot
import com.plasticbuild.ripple.data.SnapshotStore
import kotlinx.coroutines.launch
import kotlinx.coroutines.delay
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import com.plasticbuild.ripple.LocalModelManager
import com.plasticbuild.ripple.OverlayNavigation
import com.plasticbuild.ripple.SnapshotAnalysis
import com.plasticbuild.ripple.SnapshotAnalysisEngine
import com.plasticbuild.ripple.SnapshotProgressReader
import com.plasticbuild.ripple.SnapshotQueueProgress
import com.plasticbuild.ripple.SnapshotDraftAttachments
import com.plasticbuild.ripple.ScreenImageSaveDestination
import com.plasticbuild.ripple.ScreenImageSavePreferences
import com.plasticbuild.ripple.ui.theme.dialogEntrance
import com.plasticbuild.ripple.ui.theme.interfaceEntrance
import java.io.IOException
import java.util.Date
import java.util.TimeZone
import kotlin.math.roundToInt

@Composable
@OptIn(ExperimentalFoundationApi::class, ExperimentalLayoutApi::class)
fun SnapshotGallery(modifier: Modifier = Modifier, active: Boolean = true, visible: Boolean = active,
    onAttachSnapshots: suspend (Context, List<String>) -> Boolean = { context, ids -> SnapshotDraftAttachments.addHome(context, ids) },
    onAskSnapshots: (suspend (Context, List<String>, String) -> Boolean)? = null,
    onChat: () -> Unit) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val lifecycleState by LocalLifecycleOwner.current.lifecycle.currentStateFlow.collectAsState()
    val resumed = lifecycleState.isAtLeast(Lifecycle.State.RESUMED)
    val pageActive = active && resumed
    val displayActive = visible && lifecycleState.isAtLeast(Lifecycle.State.STARTED)
    val configuration = Configuration(LocalConfiguration.current)
    val zoneId = TimeZone.getDefault().id
    val dateFormatter = remember(context, configuration, zoneId) { DateFormat.getDateFormat(context) }
    // The 12/24-hour preference can change without a Configuration change.
    // Lifecycle collection recomposes this page on return from system Settings.
    val use24Hour = DateFormat.is24HourFormat(context)
    val timeFormatter = remember(context, configuration, zoneId, use24Hour) { DateFormat.getTimeFormat(context) }
    val entries by SnapshotStore.entries.collectAsStateWithLifecycle()
    val deletedSnapshots by SnapshotStore.recentlyDeleted.collectAsStateWithLifecycle()
    var collection by rememberSaveable { mutableStateOf<String?>(null) }
    var collectionDialog by remember { mutableStateOf<List<String>?>(null) }
    var questionSelection by remember { mutableStateOf<List<Snapshot>?>(null) }
    var showTrash by rememberSaveable { mutableStateOf(false) }
    val collectionNames = remember(entries) { entries.mapNotNull { it.collectionName }.distinct().sortedWith(String.CASE_INSENSITIVE_ORDER) }
    val warning by SnapshotStore.status.collectAsStateWithLifecycle()
    val retentionDays = SnapshotStore.retentionDays(context)
    var selected by rememberSaveable { mutableStateOf<String?>(null) }
    var selecting by rememberSaveable { mutableStateOf(false) }
    var selectedIds by rememberSaveable { mutableStateOf(emptyList<String>()) }
    var bulkBusy by remember { mutableStateOf(false) }
    var bulkError by remember { mutableStateOf<String?>(null) }
    var deleteSelection by remember { mutableStateOf<List<String>?>(null) }
    var unpinSelection by remember { mutableStateOf<List<String>?>(null) }
    var deleteUnpinned by remember { mutableStateOf(false) }
    val moving by SnapshotStore.moving.collectAsStateWithLifecycle()
    // Set membership keeps per-frame selection checks off the full library.
    val selectedIdSet = remember(selectedIds) { selectedIds.toSet() }
    val selectedSnapshots = remember(entries, selectedIdSet) { entries.filter { it.id in selectedIdSet } }
    val allSelectedPinned = selectedSnapshots.isNotEmpty() && selectedSnapshots.all { it.pinned }
    fun cancelSelection() { selecting = false; selectedIds = emptyList(); bulkError = null }
    fun toggleSelection(id: String) {
        if (!bulkBusy) selectedIds = if (id in selectedIds) selectedIds - id else selectedIds + id
    }
    fun runBulk(operation: suspend () -> Unit) {
        if (bulkBusy || moving) return
        bulkBusy = true; bulkError = null
        scope.launch {
            try { operation() }
            catch (cancelled: CancellationException) { throw cancelled }
            catch (failure: Exception) { bulkError = failure.message ?: "This snapshot action couldn't finish. Try again." }
            finally { bulkBusy = false }
        }
    }
    BackHandler(enabled = active && selecting && !bulkBusy) { cancelSelection() }
    val entryIdSet = remember(entries) { entries.mapTo(HashSet()) { it.id } }
    LaunchedEffect(entryIdSet) { selectedIds = selectedIds.filter { it in entryIdSet } }
    // A renamed or emptied collection must not leave a stale filter hiding the whole gallery.
    LaunchedEffect(entries) { collection = reconcileGalleryCollection(collection, entries.isNotEmpty(), collectionNames) }
    var query by rememberSaveable { mutableStateOf("") }
    var matches by remember { mutableStateOf<List<Snapshot>>(emptyList()) }
    var searching by remember { mutableStateOf(false) }
    var searchError by remember { mutableStateOf<String?>(null) }
    val gridState = rememberLazyGridState()
    // Compute the scroll-trigger key once per entries change, not per recomposition.
    val pinnedIds = remember(entries) { entries.filter { it.pinned }.map { it.id } }
    LaunchedEffect(query, pinnedIds) { if (pageActive) gridState.scrollToItem(0) }
    val progress by SnapshotAnalysisEngine.state.collectAsStateWithLifecycle()
    val installations by LocalModelManager.installationRevision.collectAsStateWithLifecycle()
    val storageLocation by SnapshotStore.location.collectAsStateWithLifecycle()
    val dependencyRevision = galleryDependencyRevision()
    val progressReader = remember { SnapshotProgressReader() }
    val progressLock = remember { Mutex() }
    val invalidation = remember { GalleryCacheInvalidation() }
    var queue by remember { mutableStateOf(SnapshotQueueProgress()) }
    var queueError by remember { mutableStateOf<String?>(null) }
    val analysisEnabled = SnapshotAnalysisEngine.enabled(context)
    LaunchedEffect(pageActive, visible, resumed, entries, progress, analysisEnabled, installations, storageLocation, dependencyRevision) {
        val ticket = invalidation.observe(pageActive, visible, resumed, progress, progress.snapshotId,
            Triple(installations, storageLocation, dependencyRevision))
        if (!pageActive) return@LaunchedEffect
        if (!analysisEnabled && !progress.running) return@LaunchedEffect
        try {
            val refreshed = progressLock.withLock {
                progressReader.refresh(context, entries, progress.snapshotId, recheck = invalidation.needsFullRead(ticket))
            }
            currentCoroutineContext().ensureActive()
            queue = refreshed
            invalidation.complete(ticket)
            queueError = null
        } catch (cancelled: CancellationException) { throw cancelled }
        catch (_: Exception) { queueError = "Saved analysis status couldn't be read. Check that your snapshot folder is available." }
    }
    LaunchedEffect(pageActive, query, entries, progress) {
        if (!pageActive) return@LaunchedEffect
        searchError = null
        if (query.isBlank()) { matches = entries; searching = false }
        else {
            searching = true
            try {
                delay(250)
                matches = SnapshotStore.search(context, query)
            } catch (cancelled: CancellationException) { throw cancelled }
            catch (_: Exception) { matches = emptyList(); searchError = "Saved analysis couldn't be searched. Check that your snapshot folder is available." }
            finally { searching = false }
        }
    }
    val shown = (if (query.isBlank()) entries else matches).filter { collection == null || it.collectionName == collection }
    val groups = remember(shown, dateFormatter) {
        linkedMapOf<String, List<Snapshot>>().apply {
            shown.filter { it.pinned }.takeIf { it.isNotEmpty() }?.let { put("Pinned", it) }
            putAll(shown.filterNot { it.pinned }.groupBy { dateFormatter.format(Date(it.capturedAt)) })
        }
    }
    var checkedStorageLocation by remember { mutableStateOf<String?>(null) }
    LaunchedEffect(pageActive, visible, resumed, storageLocation) {
        if (!visible || !resumed) checkedStorageLocation = null
        if (pageActive && checkedStorageLocation != storageLocation) {
            val refresh = SnapshotStore.refresh(context)
            try { refresh.join(); currentCoroutineContext().ensureActive(); checkedStorageLocation = storageLocation }
            finally { refresh.cancel() }
        }
    }
    Box(modifier, contentAlignment = Alignment.TopCenter) {
    LazyVerticalGrid(GridCells.Adaptive(148.dp), Modifier.widthIn(max = 1000.dp).fillMaxSize().padding(horizontal = 20.dp).testTag("snapshot-grid"), state = gridState,
        contentPadding = PaddingValues(top = 12.dp, bottom = 16.dp), horizontalArrangement = Arrangement.spacedBy(12.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
        // Keep the controls in the same scrollable viewport as the photos. Fixed
        // chrome otherwise consumes nearly all of a landscape/foldable window.
        item(key = "gallery-header", span = { GridItemSpan(maxLineSpan) }) {
            Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
                queueError?.let { Text(it, color = MaterialTheme.colorScheme.error, style = MaterialTheme.typography.bodySmall) }
                Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                    Column(Modifier.weight(1f)) {
                        Text("Your snapshots", style = MaterialTheme.typography.headlineMedium, fontWeight = FontWeight.SemiBold)
                    }
                    Text(entries.size.toString(), style = MaterialTheme.typography.titleMedium, modifier = Modifier.background(MaterialTheme.colorScheme.primaryContainer.copy(alpha = .7f), RoundedCornerShape(18.dp)).padding(horizontal = 15.dp, vertical = 9.dp), color = MaterialTheme.colorScheme.onPrimaryContainer)
                }
                val analysisPending = (analysisEnabled || progress.running) && (queue.pending > 0 || progress.running)
                val processed = if (progress.running) minOf(queue.processed, (queue.total - 1).coerceAtLeast(0)) else queue.processed
                val stage = if (progress.running) progress.stage else if (queue.pending == queue.retrying)
                    "Waiting to retry · idle and charging" else "Waiting for idle and charging"
                LibraryProgressHeader(
                    idleText = if (retentionDays == 0) "Kept until you delete them · On this device" else "Last $retentionDays days · Saved on this device",
                    status = when {
                        searching -> "Searching saved text and analysis"
                        analysisPending -> (if (queue.total == 0) "Analyzing snapshots" else "Analyzing snapshots · $processed of ${queue.total}") + "\n" + stage
                        else -> null
                    },
                    fraction = if (!searching && analysisPending && queue.total > 0) processed.toFloat() / queue.total else null,
                    active = pageActive,
                )
                if (warning != null) Text(warning!!, color = MaterialTheme.colorScheme.error, style = MaterialTheme.typography.bodySmall)
                bulkError?.let { Text(it, color = MaterialTheme.colorScheme.error, style = MaterialTheme.typography.bodySmall) }
                FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                    FilterChip(selected = collection == null, onClick = { collection = null }, label = { Text("All captures") })
                    collectionNames.forEach { name -> FilterChip(selected = collection == name, onClick = { collection = name }, label = { Text(name) }) }
                    TextButton(onClick = { showTrash = true }, enabled = !bulkBusy && !moving) { Text("Recently deleted (${deletedSnapshots.size})") }
                }
                if (selecting) GlassPanel(Modifier.fillMaxWidth(), radius = 20) {
                    Column(Modifier.padding(12.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                        Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                            Text("${selectedIds.size} selected", Modifier.weight(1f), style = MaterialTheme.typography.titleMedium)
                            IconButton(onClick = { cancelSelection() }, enabled = !bulkBusy) { Icon(Icons.Default.Close, "Cancel snapshot selection") }
                        }
                        if (bulkBusy) LinearProgressIndicator(Modifier.fillMaxWidth())
                        FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                            TextButton(onClick = { collectionDialog = selectedIds.toList() }, enabled = selectedIds.isNotEmpty() && !bulkBusy && !moving) { Text("Collection") }
                            if (onAskSnapshots != null) FilledTonalButton(onClick = {
                                questionSelection = selectedSnapshots.sortedWith(compareBy<Snapshot> { it.capturedAt }.thenBy { it.id })
                            }, enabled = selectedIds.size in 1..6 && !bulkBusy && !moving) { Text("Ask about selection") }
                            FilledTonalButton(onClick = {
                                val ids = selectedIds.toList()
                                runBulk { if (onAttachSnapshots(context, ids)) { cancelSelection(); onChat() } }
                            }, enabled = selectedIds.isNotEmpty() && !bulkBusy && !moving) {
                                Icon(Icons.Default.AttachFile, null, Modifier.size(18.dp)); Spacer(Modifier.width(6.dp)); Text("Attach to chat")
                            }
                            TextButton(onClick = {
                                val ids = selectedIds.toList()
                                runBulk {
                                    if (ids.size > 100) throw IOException("Share up to 100 snapshots at a time.")
                                    val uris = ArrayList<android.net.Uri>()
                                    for (id in ids) uris += SnapshotStore.exportForShare(context, id)
                                        ?: throw IOException("A selected snapshot could not be shared.")
                                    val clips = ClipData.newUri(context.contentResolver, "Snapshots", uris.first())
                                    uris.drop(1).forEach { clips.addItem(ClipData.Item(it)) }
                                    val share = Intent(Intent.ACTION_SEND_MULTIPLE).apply {
                                        type = "image/jpeg"; putParcelableArrayListExtra(Intent.EXTRA_STREAM, uris)
                                        clipData = clips; addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
                                    }
                                    try { context.startActivity(Intent.createChooser(share, "Share snapshots")) }
                                    catch (_: android.content.ActivityNotFoundException) { throw IOException("No sharing app is available.") }
                                }
                            }, enabled = selectedIds.isNotEmpty() && !bulkBusy && !moving) {
                                Icon(Icons.Default.Share, null, Modifier.size(18.dp)); Spacer(Modifier.width(6.dp)); Text("Share")
                            }
                            TextButton(onClick = {
                                val ids = selectedIds.toList()
                                val days = SnapshotStore.retentionDays(context)
                                if (allSelectedPinned && days > 0 && selectedSnapshots.any { System.currentTimeMillis() - it.capturedAt > days * 86_400_000L }) unpinSelection = ids
                                else runBulk { SnapshotStore.setPinnedBatch(context, ids, !allSelectedPinned).join() }
                            }, enabled = selectedIds.isNotEmpty() && !bulkBusy && !moving) {
                                Icon(if (allSelectedPinned) Icons.Outlined.PushPin else Icons.Default.PushPin, null, Modifier.size(18.dp))
                                Spacer(Modifier.width(6.dp)); Text(if (allSelectedPinned) "Unpin" else "Pin")
                            }
                            TextButton(onClick = { deleteSelection = selectedIds.toList() }, enabled = selectedIds.isNotEmpty() && !bulkBusy && !moving) {
                                Icon(Icons.Default.DeleteOutline, null, Modifier.size(18.dp)); Spacer(Modifier.width(6.dp)); Text("Delete")
                            }
                        }
                    }
                } else if (entries.isNotEmpty()) Text("Hold a snapshot to select several", style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                OutlinedTextField(value = query, onValueChange = { query = it.take(240) }, modifier = Modifier.fillMaxWidth(),
                    placeholder = { Text("Search saved text & analysis") }, singleLine = true, shape = RoundedCornerShape(24.dp),
                    leadingIcon = { Icon(Icons.Default.Search, null) }, trailingIcon = {
                        if (query.isNotEmpty()) IconButton(onClick = { query = "" }) { Icon(Icons.Default.Close, "Clear snapshot search") }
                    })
                searchError?.let { Text(it, color = MaterialTheme.colorScheme.error, style = MaterialTheme.typography.bodySmall) }
            }
        }
        if (entries.isEmpty()) {
            item(key = "empty-gallery", span = { GridItemSpan(maxLineSpan) }) {
                GlassPanel(Modifier.fillMaxWidth()) {
                    Column(Modifier.padding(30.dp), verticalArrangement = Arrangement.spacedBy(14.dp)) {
                        Icon(Icons.Default.PhotoLibrary, null, Modifier.size(38.dp), tint = MaterialTheme.colorScheme.primary)
                        Text("Keep what catches your eye", style = MaterialTheme.typography.titleLarge)
                        Text(if (SnapshotStore.enabled(context)) "Circle an area or tap Fullscreen or Translate in Circle to Search to save an original screenshot automatically. You can also choose Save capture from its menu." else "Captures are saved manually. In Circle to Search, open the three-dot menu and tap Save capture, or tap Save in Translate. Choose Snapshots as the destination to see them here.")
                    }
                }
            }
        } else if (shown.isEmpty() && !searching) {
            item(key = "no-matches", span = { GridItemSpan(maxLineSpan) }) {
                Text("No matching snapshots. Search checks saved OCR, translations and on-device AI analysis. Open a snapshot and tap Analyze to add searchable details.", Modifier.padding(24.dp))
            }
        } else {
            groups.forEach { (date, snapshots) ->
                item(key = "day:$date", span = { GridItemSpan(maxLineSpan) }) { Text(date, Modifier.padding(top = 8.dp, bottom = 2.dp), style = MaterialTheme.typography.labelLarge) }
                items(snapshots, key = { it.id }) { snapshot ->
                    val bitmap by produceState<Bitmap?>(null, snapshot.id, displayActive) { if (displayActive && value == null) value = SnapshotStore.loadThumbnail(context, snapshot.id) }
                    val checked = snapshot.id in selectedIdSet
                    GlassPanel(Modifier.fillMaxWidth().testTag("snapshot:${snapshot.id}")
                        .interfaceEntrance("snapshot-${snapshot.id}")
                        .border(2.dp, if (selecting && checked) MaterialTheme.colorScheme.primary else Color.Transparent, RoundedCornerShape(22.dp))
                        .semantics { if (selecting) stateDescription = if (checked) "Selected" else "Not selected" }
                        .combinedClickable(
                            onClickLabel = if (selecting) "Toggle snapshot selection" else "Open snapshot",
                            onLongClickLabel = "Select snapshot",
                            onClick = { if (selecting) toggleSelection(snapshot.id) else if (!bulkBusy) selected = snapshot.id },
                            onLongClick = { if (!bulkBusy) { selected = null; selecting = true; toggleSelection(snapshot.id) } }), radius = 22) {
                        Box(Modifier.fillMaxWidth().height(180.dp).background(MaterialTheme.colorScheme.surface.copy(alpha = .25f)), contentAlignment = Alignment.Center) {
                            bitmap?.let { Image(it.asImageBitmap(), "Snapshot from ${timeFormatter.format(Date(snapshot.capturedAt))}", Modifier.fillMaxSize(), contentScale = ContentScale.Crop) }
                                ?: Icon(Icons.Default.Image, null, tint = MaterialTheme.colorScheme.onSurface.copy(alpha = .35f))
                            if (snapshot.pinned) Icon(Icons.Default.PushPin, "Pinned snapshot", Modifier.align(Alignment.TopEnd).padding(8.dp).background(MaterialTheme.colorScheme.surface.copy(alpha = .9f), RoundedCornerShape(12.dp)).padding(6.dp).size(18.dp), tint = MaterialTheme.colorScheme.primary)
                            if (selecting) Icon(if (checked) Icons.Default.CheckCircle else Icons.Default.RadioButtonUnchecked, if (checked) "Selected snapshot" else "Unselected snapshot",
                                Modifier.align(Alignment.TopStart).padding(8.dp).background(MaterialTheme.colorScheme.surface.copy(alpha = .9f), RoundedCornerShape(12.dp)).padding(6.dp).size(20.dp), tint = MaterialTheme.colorScheme.primary)
                        }
                        Row(Modifier.padding(12.dp).fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
                            Text(timeFormatter.format(Date(snapshot.capturedAt)), style = MaterialTheme.typography.labelMedium)
                            Icon(Icons.Default.OpenInFull, null, Modifier.size(15.dp))
                        }
                    }
                }
            }
        }
        if (entries.isNotEmpty()) item(key = "gallery-delete-unpinned", span = { GridItemSpan(maxLineSpan) }) {
            OutlinedButton(onClick = { deleteUnpinned = true }, enabled = entries.any { !it.pinned } && !bulkBusy && !moving, modifier = Modifier.fillMaxWidth()) {
                Icon(Icons.Default.DeleteOutline, null, Modifier.size(18.dp)); Spacer(Modifier.width(8.dp)); Text("Delete all unpinned")
            }
        }
    }
    }

    collectionDialog?.let { ids -> SnapshotCollectionDialog(collectionNames, ids.size, bulkBusy,
        onDismiss = { collectionDialog = null }, onApply = { name -> runBulk {
            SnapshotStore.setCollection(context, ids, name); collectionDialog = null
        } }) }
    questionSelection?.let { captures -> SnapshotQuestionDialog(captures, bulkBusy, bulkError,
        onDismiss = { questionSelection = null; bulkError = null }, onPrepare = { question -> runBulk {
            val ask = onAskSnapshots ?: throw IOException("This chat is no longer available.")
            if (ask(context, captures.map { it.id }, question)) { questionSelection = null; cancelSelection(); onChat() }
        } }) }
    if (showTrash) SnapshotTrashDialog(deletedSnapshots) { showTrash = false }
    val snapshot = entries.firstOrNull { it.id == selected }
    // Pausing status work must not discard an already-open preview during a brief
    // external share handoff. Preserve its previous STARTED lifecycle behavior.
    if (active && displayActive && snapshot != null) SnapshotPreview(snapshot, onDismiss = { selected = null },
        onAttachSnapshots = onAttachSnapshots, onChat = { selected = null; onChat() })
    deleteSelection?.let { ids ->
        val pinnedCount = entries.count { it.id in ids && it.pinned }
        AlertDialog(onDismissRequest = { deleteSelection = null }, title = { Text("Delete ${ids.size} selected snapshots?") },
            text = { Text("The selected photos and their saved analysis will be deleted." + if (pinnedCount > 0) " This includes $pinnedCount pinned ${if (pinnedCount == 1) "snapshot" else "snapshots"}. Deleted snapshots can be restored from Recently deleted when recovery is enabled." else " Deleted snapshots can be restored from Recently deleted when recovery is enabled.") },
            confirmButton = { TextButton(onClick = { deleteSelection = null; runBulk { SnapshotStore.deleteSelected(context, ids, includePinned = true).join(); cancelSelection() } }) { Text("Delete selected") } },
            dismissButton = { TextButton(onClick = { deleteSelection = null }) { Text("Keep") } })
    }
    unpinSelection?.let { ids ->
        AlertDialog(onDismissRequest = { unpinSelection = null }, title = { Text("Unpin selected snapshots?") },
            text = { Text("Some selected photos are older than your retention setting. Unpinning deletes those expired photos and their analysis. Other selected photos will remain until they expire.") },
            confirmButton = { TextButton(onClick = { unpinSelection = null; runBulk { SnapshotStore.setPinnedBatch(context, ids, false).join() } }) { Text("Unpin") } },
            dismissButton = { TextButton(onClick = { unpinSelection = null }) { Text("Keep pinned") } })
    }
    if (deleteUnpinned) AlertDialog(onDismissRequest = { deleteUnpinned = false }, title = { Text("Delete all unpinned snapshots?") },
        text = { Text("${entries.count { !it.pinned }} photos and their saved analysis will be deleted. Pinned snapshots will be kept. Deleted snapshots can be restored from Recently deleted when recovery is enabled.") },
        confirmButton = { TextButton(onClick = { deleteUnpinned = false; runBulk { SnapshotStore.clearUnpinned(context).join(); cancelSelection() } }) { Text("Delete unpinned") } },
        dismissButton = { TextButton(onClick = { deleteUnpinned = false }) { Text("Keep") } })
}

/** Event-driven invalidation only; never read model files or poll storage from composition. */
@Composable
private fun galleryDependencyRevision(): Int {
    val context = LocalContext.current.applicationContext
    var revision by remember(context) { mutableIntStateOf(0) }
    DisposableEffect(context) {
        val registrations = listOf(
            "circle_custom" to setOf("snapshot_analysis_enabled", "snapshot_retention_days", "local_ai_model_profile", "local_ai_fusion"),
            "snapshot_location" to setOf("location", "identity"),
            "circle_offline_packs" to setOf("done", "complete", "user_removed_models")
        ).map { (name, keys) ->
            val preferences = context.getSharedPreferences(name, 0)
            val listener = SharedPreferences.OnSharedPreferenceChangeListener { _, key ->
                if (key == null || key in keys) revision++
            }
            preferences.registerOnSharedPreferenceChangeListener(listener)
            preferences to listener
        }
        onDispose { registrations.forEach { (preferences, listener) -> preferences.unregisterOnSharedPreferenceChangeListener(listener) } }
    }
    return revision
}

@Composable
@OptIn(ExperimentalLayoutApi::class)
private fun SnapshotPreview(snapshot: Snapshot, onDismiss: () -> Unit,
    onAttachSnapshots: suspend (Context, List<String>) -> Boolean, onChat: () -> Unit) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val swipeThreshold = with(LocalDensity.current) { 56.dp.toPx() }
    var busy by remember { mutableStateOf(false) }
    var error by remember { mutableStateOf<String?>(null) }
    var delete by remember { mutableStateOf(false) }
    var confirmUnpin by remember { mutableStateOf(false) }
    var loaded by remember(snapshot.id) { mutableStateOf(false) }
    var showAnalysis by rememberSaveable(snapshot.id) { mutableStateOf(false) }
    var analysis by remember(snapshot.id) { mutableStateOf<SnapshotAnalysis?>(null) }
    val analysisProgress by SnapshotAnalysisEngine.state.collectAsStateWithLifecycle()
    val analyzing = analysisProgress.snapshotId == snapshot.id && analysisProgress.running
    // Reload only when the engine reports progress for this snapshot. Keying on
    // the global progress object re-read this analysis from disk on every stage
    // tick of unrelated snapshots; completion still transitions the scoped key
    // (running -> idle), so fresh results are loaded exactly when they matter.
    val relevantProgress = analysisProgress.takeIf { it.snapshotId == snapshot.id }
    LaunchedEffect(snapshot.id, relevantProgress) { analysis = SnapshotAnalysisEngine.load(context, snapshot.id) }
    val bitmap by produceState<Bitmap?>(null, snapshot.id) { value = SnapshotStore.loadImage(context, snapshot.id); loaded = true }
    Dialog(onDismissRequest = onDismiss, properties = DialogProperties(usePlatformDefaultWidth = false)) {
        DialogBackdropBlur()
        Surface(Modifier.fillMaxSize().dialogEntrance(), color = MaterialTheme.colorScheme.surface.copy(alpha = .96f)) {
            BoxWithConstraints(Modifier.fillMaxSize().systemBarsPadding().imePadding().padding(18.dp), contentAlignment = Alignment.TopCenter) {
            val compact = maxHeight < 520.dp || LocalDensity.current.fontScale >= 1.3f
            val previewHeight = (maxHeight * .65f).coerceIn(180.dp, 420.dp)
            val scroll = rememberScrollState()
            Column(Modifier.widthIn(max = 1000.dp).fillMaxSize().then(if (compact) Modifier.verticalScroll(scroll) else Modifier), horizontalAlignment = Alignment.CenterHorizontally) {
                Row(Modifier.widthIn(max = 900.dp).fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                    Column(Modifier.weight(1f)) {
                        Text(DateFormat.getDateFormat(context).format(Date(snapshot.capturedAt)), style = MaterialTheme.typography.titleMedium)
                        Text(DateFormat.getTimeFormat(context).format(Date(snapshot.capturedAt)), style = MaterialTheme.typography.bodySmall)
                    }
                    GlassIconButton(if (snapshot.pinned) "Unpin snapshot" else "Pin snapshot", if (snapshot.pinned) Icons.Default.PushPin else Icons.Outlined.PushPin, {
                        val days = SnapshotStore.retentionDays(context)
                        if (snapshot.pinned && days > 0 && System.currentTimeMillis() - snapshot.capturedAt > days * 86_400_000L) confirmUnpin = true
                        else SnapshotStore.setPinned(context, snapshot.id, !snapshot.pinned)
                    })
                    Spacer(Modifier.width(8.dp))
                    GlassIconButton("Close snapshot", Icons.Default.Close, onDismiss)
                }
                if (snapshot.pinned) Text("Pinned · Kept until you unpin or delete it", style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.primary, modifier = Modifier.padding(top = 8.dp))
                // A weighted preview can disappear when large labels fill a short window.
                // Bound it in the scrolling layout so the picture and every control stay reachable.
                val previewModifier = if (compact) Modifier.height(previewHeight) else Modifier.weight(1f)
                if (showAnalysis) SnapshotAnalysisResults(snapshot.id, analysis, analysisProgress, previewModifier.padding(vertical = 16.dp))
                else Box(previewModifier.fillMaxWidth().padding(vertical = 16.dp).pointerInput(snapshot.id, swipeThreshold) {
                    var distance = 0f
                    detectVerticalDragGestures(onDragStart = { distance = 0f }, onDragCancel = { distance = 0f },
                        onDragEnd = { if (distance < -swipeThreshold) showAnalysis = true; distance = 0f }) { change, delta -> change.consume(); distance += delta }
                }, contentAlignment = Alignment.Center) {
                    bitmap?.let { Image(it.asImageBitmap(), "Saved snapshot", Modifier.fillMaxSize().clip(RoundedCornerShape(24.dp)), contentScale = ContentScale.Fit) }
                        ?: Text(if (loaded) "This snapshot is no longer available." else "Loading snapshot…")
                }
                if (!showAnalysis) Text("Swipe up for text, translation & AI analysis", style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurface.copy(alpha = .65f))
                FlowRow(horizontalArrangement = Arrangement.spacedBy(12.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                    TextButton(onClick = { showAnalysis = !showAnalysis }) { Text(if (showAnalysis) "Show image" else "Saved analysis") }
                    if (analyzing) TextButton(onClick = { SnapshotAnalysisEngine.cancel(snapshot.id) }) { Text("Cancel analysis") }
                    else FilledTonalButton(onClick = { showAnalysis = true; SnapshotAnalysisEngine.analyze(context, snapshot.id) }, enabled = bitmap != null && !busy) {
                        Icon(Icons.Default.ManageSearch, null, Modifier.size(18.dp)); Spacer(Modifier.width(8.dp)); Text(if (analysis == null) "Analyze" else "Analyze again")
                    }
                }
                error?.let { Text(it, color = MaterialTheme.colorScheme.error, modifier = Modifier.padding(8.dp)) }
                Row(Modifier.widthIn(max = 600.dp).fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    FilledTonalButton(onClick = {
                        busy = true
                        scope.launch {
                            try {
                                if (onAttachSnapshots(context, listOf(snapshot.id))) onChat()
                                else error = "Your chat is busy, or this snapshot is no longer available. Try again."
                            } catch (cancelled: CancellationException) { throw cancelled }
                            catch (failure: Exception) { error = failure.message ?: "This snapshot could not be attached." }
                            finally { busy = false }
                        }
                    }, enabled = !busy && bitmap != null, modifier = Modifier.weight(1f)) { Icon(Icons.Default.AttachFile, null, Modifier.size(18.dp)); Spacer(Modifier.width(8.dp)); Text("Attach to chat") }
                    IconButton(onClick = {
                        busy = true
                        scope.launch {
                            try {
                                val uri = SnapshotStore.exportForShare(context, snapshot.id)
                                if (uri != null) runCatching {
                                    context.startActivity(Intent.createChooser(Intent(Intent.ACTION_SEND).apply { type = "image/jpeg"; putExtra(Intent.EXTRA_STREAM, uri); addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION) }, "Share snapshot"))
                                }.onFailure { error = "No sharing app is available." }
                                else error = "This snapshot could not be shared."
                            } finally { busy = false }
                        }
                    }, enabled = !busy) { Icon(Icons.Default.Share, "Share snapshot") }
                    IconButton(onClick = { delete = true }, enabled = !busy) { Icon(Icons.Default.DeleteOutline, "Delete snapshot") }
                }
                TextButton(onClick = {
                    busy = true
                    scope.launch {
                        try {
                            val original = SnapshotStore.loadImage(context, snapshot.id, maxDimension = 8192)
                            if (original == null) error = "This snapshot could not be opened. Try again after freeing memory."
                            else { BitmapRepository.setScreenshot(original); context.startActivity(OverlayNavigation.intent(context)); onDismiss() }
                        } finally { busy = false }
                    }
                }, enabled = bitmap != null && !busy) { Icon(Icons.Default.CropFree, null, Modifier.size(18.dp)); Spacer(Modifier.width(8.dp)); Text("Open in Ripple") }
            }
            }
        }
    }
    if (delete) AlertDialog(onDismissRequest = { delete = false }, title = { Text(if (snapshot.pinned) "Delete this pinned snapshot?" else "Delete this snapshot?") }, text = { Text("This removes the saved image and its analysis from this device. Deleted snapshots can be restored from Recently deleted when recovery is enabled.") }, confirmButton = { TextButton(onClick = { SnapshotStore.delete(context, snapshot.id); delete = false; onDismiss() }) { Text("Delete") } }, dismissButton = { TextButton(onClick = { delete = false }) { Text("Keep") } })
    if (confirmUnpin) AlertDialog(onDismissRequest = { confirmUnpin = false }, title = { Text("Unpin and delete expired snapshot?") }, text = { Text("This snapshot is older than your retention setting. Unpinning it will delete the photo and its analysis. Keep it pinned to preserve it.") }, confirmButton = { TextButton(onClick = { SnapshotStore.setPinned(context, snapshot.id, false); confirmUnpin = false; onDismiss() }) { Text("Unpin & delete") } }, dismissButton = { TextButton(onClick = { confirmUnpin = false }) { Text("Keep pinned") } })
}

@Composable
fun SnapshotStorageSettings() {
    val context = LocalContext.current
    val savePreferences = remember(context) { context.getSharedPreferences("circle_custom", Context.MODE_PRIVATE) }
    var automaticSaving by remember(context) { mutableStateOf(SnapshotStore.enabled(context)) }
    var translatedAutomatic by remember(context) { mutableStateOf(ScreenImageSavePreferences.translatedAutomatic(context)) }
    var copyTextAutomatic by remember(context) { mutableStateOf(ScreenImageSavePreferences.copyTextAutomatic(context)) }
    var snapshotDestination by remember(context) { mutableStateOf(ScreenImageSavePreferences.snapshotDestination(context)) }
    var translatedDestination by remember(context) { mutableStateOf(ScreenImageSavePreferences.translatedDestination(context)) }
    DisposableEffect(context, savePreferences) {
        val listener = SharedPreferences.OnSharedPreferenceChangeListener { _, key ->
            if (key == null || key == "snapshot_history_enabled") automaticSaving = SnapshotStore.enabled(context)
            if (key == null || key == ScreenImageSavePreferences.COPY_TEXT_KEY) copyTextAutomatic = ScreenImageSavePreferences.copyTextAutomatic(context)
            if (key == null || key == ScreenImageSavePreferences.TRANSLATED_AUTOMATIC_KEY) translatedAutomatic = ScreenImageSavePreferences.translatedAutomatic(context)
            if (key == null || key == ScreenImageSavePreferences.SNAPSHOT_KEY)
                snapshotDestination = ScreenImageSavePreferences.snapshotDestination(context)
            if (key == null || key == ScreenImageSavePreferences.TRANSLATED_KEY)
                translatedDestination = ScreenImageSavePreferences.translatedDestination(context)
        }
        savePreferences.registerOnSharedPreferenceChangeListener(listener)
        onDispose { savePreferences.unregisterOnSharedPreferenceChangeListener(listener) }
    }
    val entries by SnapshotStore.entries.collectAsStateWithLifecycle()
    val warning by SnapshotStore.status.collectAsStateWithLifecycle()
    val moving by SnapshotStore.moving.collectAsStateWithLifecycle()
    val location by SnapshotStore.location.collectAsStateWithLifecycle()
    var confirmClear by remember { mutableStateOf(false) }
    var pickerError by remember { mutableStateOf<String?>(null) }
    var folderGuard by rememberSaveable { mutableStateOf<String?>(null) }
    var savedRetention by remember { mutableIntStateOf(SnapshotStore.retentionDays(context)) }
    val retentionStops = remember { SnapshotStore.RETENTION_OPTIONS + listOf(0) }
    var sliderIndex by rememberSaveable { mutableIntStateOf(retentionStops.indexOf(savedRetention)) }
    var confirmRetention by remember { mutableStateOf<Int?>(null) }
    val selectedRetention = retentionStops[sliderIndex.coerceIn(retentionStops.indices)]
    fun resetSlider() { sliderIndex = retentionStops.indexOf(savedRetention); confirmRetention = null }
    fun saveRetention(days: Int) { SnapshotStore.setRetentionDays(context, days); savedRetention = days; confirmRetention = null }
    val retentionLabel = when (selectedRetention) { 0 -> "Keeps for ∞"; 1 -> "Keeps for 1 day"; else -> "Keeps for $selectedRetention days" }
    val folderPicker = rememberLauncherForActivityResult(ActivityResultContracts.StartActivityForResult()) { result ->
        com.plasticbuild.ripple.ExternalActivityGuard.finish(context, folderGuard); folderGuard = null
        if (result.resultCode == Activity.RESULT_OK) result.data?.data?.let { SnapshotStore.moveToFolder(context, it) }
    }
    LaunchedEffect(Unit) { SnapshotStore.refresh(context) }
    GlassPanel(Modifier.fillMaxWidth()) {
        Column(Modifier.padding(20.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
            Text("Original screenshots", style = MaterialTheme.typography.titleMedium)
            CaptureSaveModeChoice(automaticSaving, enabled = !moving) {
                SnapshotStore.setEnabled(context, it)
                automaticSaving = it
            }
            Text("Automatic saves when Circle to Search closes after an accepted circle, Fullscreen or Translate action. Opening and closing it alone saves nothing. Manual only saves when you tap Save capture.",
                style = MaterialTheme.typography.bodySmall)
            Row(Modifier.fillMaxWidth().testTag("copy-text-automatic-save"), verticalAlignment = Alignment.CenterVertically) {
                Column(Modifier.weight(1f)) {
                    Text("Also save Copy Text screenshots", style = MaterialTheme.typography.titleSmall)
                    Text("Off by default. Uses the original screenshot and requires Automatic screenshot saving above.", style = MaterialTheme.typography.bodySmall)
                }
                Switch(checked = copyTextAutomatic, enabled = automaticSaving && !moving,
                    modifier = Modifier.testTag("copy-text-automatic-save-toggle").semantics {
                        contentDescription = "Also save Copy Text screenshots"
                    }, onCheckedChange = {
                    ScreenImageSavePreferences.setCopyTextAutomatic(context, it)
                    copyTextAutomatic = it
                })
            }
            ScreenSaveDestinationChoice("Save original screenshots to", "snapshot-save-destination", snapshotDestination) {
                ScreenImageSavePreferences.setSnapshotDestination(context, it)
                snapshotDestination = it
            }
            Text("Translated images", style = MaterialTheme.typography.titleMedium)
            CaptureSaveModeChoice(translatedAutomatic, enabled = !moving, tag = "translated-capture-save-mode") {
                ScreenImageSavePreferences.setTranslatedAutomatic(context, it)
                translatedAutomatic = it
            }
            Text("Automatic saves the completed, visible translated image when you close Translate. Manual only saves when you tap Save in Translate. This is separate from saving the original screenshot above. Ghost captures and unfinished translations are never saved automatically.", style = MaterialTheme.typography.bodySmall)
            ScreenSaveDestinationChoice("Save translated images to", "translated-screen-save-destination", translatedDestination) {
                ScreenImageSavePreferences.setTranslatedDestination(context, it)
                translatedDestination = it
            }
            Text("Gallery images appear in your phone's Photos app. Snapshots follow Ripple's retention settings.",
                style = MaterialTheme.typography.bodySmall)
        }
    }
    SnapshotAnalysisSettings()
    GlassPanel(Modifier.fillMaxWidth()) {
        Column(Modifier.padding(20.dp), verticalArrangement = Arrangement.spacedBy(14.dp)) {
            Text("Snapshot retention", style = MaterialTheme.typography.titleMedium)
            Text(retentionLabel, style = MaterialTheme.typography.titleLarge, color = MaterialTheme.colorScheme.primary)
            Slider(value = sliderIndex.toFloat(), onValueChange = { sliderIndex = it.roundToInt() },
                onValueChangeFinished = {
                    // A track tap can finish before Compose has redrawn its new label.
                    val chosen = retentionStops[sliderIndex.coerceIn(retentionStops.indices)]
                    if (chosen > 0 && (savedRetention == 0 || chosen < savedRetention)) confirmRetention = chosen else saveRetention(chosen)
                }, valueRange = 0f..retentionStops.lastIndex.toFloat(), steps = retentionStops.size - 2, enabled = !moving,
                modifier = Modifier.fillMaxWidth().semantics { contentDescription = "Snapshot retention"; stateDescription = retentionLabel })
            Text("Storage location", style = MaterialTheme.typography.titleSmall)
            Text(location, style = MaterialTheme.typography.bodyMedium)
            Text("Private storage is accessible only in this app. Choose a local folder to access snapshots in a file manager too: turn on Show hidden files, then open .cts-snapshots. Hidden files are not encrypted; file managers or apps that ignore .nomedia can still show them.", style = MaterialTheme.typography.bodySmall)
            OutlinedButton(onClick = {
                pickerError = null
                runCatching {
                    folderGuard = com.plasticbuild.ripple.ExternalActivityGuard.begin(context)
                    folderPicker.launch(Intent(Intent.ACTION_OPEN_DOCUMENT_TREE).apply {
                    putExtra(Intent.EXTRA_LOCAL_ONLY, true)
                    addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_GRANT_WRITE_URI_PERMISSION or Intent.FLAG_GRANT_PERSISTABLE_URI_PERMISSION or Intent.FLAG_GRANT_PREFIX_URI_PERMISSION)
                }) }.onFailure {
                    com.plasticbuild.ripple.ExternalActivityGuard.finish(context, folderGuard); folderGuard = null
                    pickerError = "This device could not open its folder picker."
                }
            }, enabled = !moving, modifier = Modifier.fillMaxWidth()) {
                Icon(Icons.Default.FolderOpen, null, Modifier.size(18.dp)); Spacer(Modifier.width(8.dp))
                Text(if (SnapshotStore.usesSelectedFolder(context)) "Choose or reconnect local folder" else "Choose folder & move snapshots")
            }
            if (SnapshotStore.usesSelectedFolder(context)) TextButton(onClick = { SnapshotStore.moveToPrivateStorage(context) }, enabled = !moving) { Text("Move back to private app storage") }
            if (moving) { LinearProgressIndicator(Modifier.fillMaxWidth()); Text("Moving and verifying snapshots. Keep both storage locations connected.", style = MaterialTheme.typography.bodySmall) }
            if (SnapshotStore.needsStorageCleanup(context)) TextButton(onClick = { SnapshotStore.refresh(context) }, enabled = !moving) { Text("Retry storage cleanup") }
            pickerError?.let { Text(it, color = MaterialTheme.colorScheme.error, style = MaterialTheme.typography.bodySmall) }
            HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant.copy(alpha = .5f))
            Text("${entries.size} snapshots · ${Formatter.formatFileSize(context, entries.sumOf { it.sizeBytes })}", style = MaterialTheme.typography.titleSmall)
            Text("Up to 512 MB. If storage fills up, new saves pause until you make room. Existing Snapshots stay until they expire or you delete them, even with automatic saving off. Gallery copies stay until you remove them from your phone.", style = MaterialTheme.typography.bodySmall)
            warning?.let { Text(it, color = MaterialTheme.colorScheme.error, style = MaterialTheme.typography.bodySmall) }
            OutlinedButton(onClick = { confirmClear = true }, enabled = entries.any { !it.pinned } && !moving, modifier = Modifier.fillMaxWidth()) { Icon(Icons.Default.DeleteOutline, null, Modifier.size(18.dp)); Spacer(Modifier.width(8.dp)); Text("Clear unpinned snapshots") }
        }
    }
    if (confirmClear) AlertDialog(onDismissRequest = { confirmClear = false }, title = { Text("Clear unpinned snapshots?") }, text = { Text("${entries.count { !it.pinned }} snapshots and their analysis will be deleted from this device. Pinned snapshots will be kept. Deleted snapshots can be restored from Recently deleted when recovery is enabled.") }, confirmButton = { TextButton(onClick = { SnapshotStore.clearUnpinned(context); confirmClear = false }) { Text("Clear unpinned") } }, dismissButton = { TextButton(onClick = { confirmClear = false }) { Text("Cancel") } })
    confirmRetention?.let { days -> AlertDialog(onDismissRequest = ::resetSlider, title = { Text("Shorten snapshot retention?") },
        text = { Text("Unpinned snapshots older than $days days and their saved analysis will be deleted. Pinned snapshots will be kept. Deleted snapshots can be restored from Recently deleted when recovery is enabled.") },
        confirmButton = { TextButton(onClick = { saveRetention(days) }) { Text("Keep $days days") } },
        dismissButton = { TextButton(onClick = ::resetSlider) { Text("Cancel") } }) }
}

@Composable
internal fun CaptureSaveModeChoice(automatic: Boolean, enabled: Boolean = true, tag: String = "capture-save-mode", onSelect: (Boolean) -> Unit) {
    Row(Modifier.fillMaxWidth().testTag(tag), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        listOf(true to "Automatic", false to "Manual only").forEach { (value, label) ->
            FilterChip(selected = automatic == value, onClick = { onSelect(value) }, enabled = enabled,
                label = { Text(label) }, modifier = Modifier.weight(1f))
        }
    }
}

@Composable
private fun ScreenSaveDestinationChoice(label: String, tag: String, selected: ScreenImageSaveDestination,
    onSelect: (ScreenImageSaveDestination) -> Unit) {
    Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
        Text(label, style = MaterialTheme.typography.titleSmall)
        Row(Modifier.fillMaxWidth().testTag(tag), horizontalArrangement = Arrangement.spacedBy(6.dp)) {
            ScreenImageSaveDestination.entries.forEach { destination ->
                FilterChip(selected = destination == selected, onClick = { onSelect(destination) },
                    label = { Text(destination.label, maxLines = 1) }, modifier = Modifier.weight(1f))
            }
        }
    }
}

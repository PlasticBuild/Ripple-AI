package com.plasticbuild.ripple.ui

import com.plasticbuild.ripple.ui.BlurredAlertDialog as AlertDialog

import android.text.format.DateFormat
import androidx.activity.compose.BackHandler
import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.clickable
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.Lifecycle
import com.plasticbuild.ripple.*
import com.plasticbuild.ripple.ui.theme.interfaceEntrance
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.launch
import java.util.Date

@Composable
@OptIn(ExperimentalLayoutApi::class)
fun ChatHistoryScreen(modifier: Modifier = Modifier, active: Boolean = true, onOpen: (String) -> Unit, onContinue: (String, ChatProvider) -> Unit,
    onOpenSearchResult: ((String, String?) -> Unit)? = null, onContextReady: () -> Unit = {}) {
    val workspace by WorkspaceStore.state.collectAsStateWithLifecycle()
    key(workspace.active) { ChatHistoryScreenContent(modifier, active, onOpen, onContinue, onOpenSearchResult, onContextReady) }
}

@Composable
@OptIn(ExperimentalLayoutApi::class)
private fun ChatHistoryScreenContent(modifier: Modifier, active: Boolean, onOpen: (String) -> Unit, onContinue: (String, ChatProvider) -> Unit,
    onOpenSearchResult: ((String, String?) -> Unit)?, onContextReady: () -> Unit) {
    val context = LocalContext.current
    val content = remember { WorkspaceStore.bound(context) }
    val lifecycleState by LocalLifecycleOwner.current.lifecycle.currentStateFlow.collectAsState()
    val pageActive = active && lifecycleState.isAtLeast(Lifecycle.State.STARTED)
    val chats by ChatHistoryStore.chats.collectAsStateWithLifecycle()
    val deletedChats by ChatHistoryStore.recentlyDeleted.collectAsStateWithLifecycle()
    val undoIds by ChatHistoryStore.undoableDeleted.collectAsStateWithLifecycle()
    var showTrash by rememberSaveable { mutableStateOf(false) }
    val providers by ProviderRegistry.records.collectAsStateWithLifecycle()
    val status by ChatHistoryStore.status.collectAsStateWithLifecycle()
    val organization by ChatHistoryStore.organization.collectAsStateWithLifecycle()
    val routingRevision by ChatRoutingSettings.revision.collectAsStateWithLifecycle()
    val localOnly = remember(routingRevision) { ChatRoutingSettings.localOnly(context) }
    val pendingArchiveError = LumoSupport.pendingArchiveError()
    var categorized by remember { mutableStateOf(ChatHistoryPresentation.categorized(content)) }
    val scope = rememberCoroutineScope()
    var searchQuery by rememberSaveable { mutableStateOf("") }
    var searchResults by remember { mutableStateOf<List<ChatSearch.ChatMatch>>(emptyList()) }
    var searchBusy by remember { mutableStateOf(false) }
    var searchError by remember { mutableStateOf<String?>(null) }
    var attachingContext by remember { mutableStateOf(false) }
    var selecting by rememberSaveable { mutableStateOf(false) }
    var selectedIds by rememberSaveable { mutableStateOf(emptyList<String>()) }
    var toDelete by remember { mutableStateOf<List<String>?>(null) }
    var toUnpin by remember { mutableStateOf<List<String>?>(null) }
    var deleteUnpinned by remember { mutableStateOf(false) }
    var bulkBusy by remember { mutableStateOf(false) }
    var bulkError by remember { mutableStateOf<String?>(null) }
    var toTransfer by remember { mutableStateOf<ChatSummary?>(null) }
    var transferProvider by remember { mutableStateOf<String?>(null) }
    var loadError by remember { mutableStateOf<String?>(null) }
    var loading by remember { mutableStateOf(false) }
    var retry by remember { mutableIntStateOf(0) }
    val selectedChats = remember(chats, selectedIds) {
        val ids = selectedIds.toHashSet()
        chats.filter { it.id in ids }
    }
    val allSelectedPinned = selectedChats.isNotEmpty() && selectedChats.all { it.pinned }
    val allSelectedNoLearning = selectedChats.isNotEmpty() && selectedChats.all { it.noLearning }
    fun cancelSelection() { selecting = false; selectedIds = emptyList() }
    fun toggleSelection(id: String) {
        if (!bulkBusy) { selecting = true; selectedIds = if (id in selectedIds) selectedIds - id else selectedIds + id }
    }
    fun runBulk(operation: suspend () -> Unit) {
        if (bulkBusy) return
        bulkBusy = true; bulkError = null
        scope.launch {
            try { operation() }
            catch (cancelled: CancellationException) { throw cancelled }
            catch (failure: Exception) { bulkError = failure.message ?: "This chat action couldn't finish. Try again." }
            finally { bulkBusy = false }
        }
    }
    fun expired(chat: ChatSummary): Boolean {
        val days = ProviderPolicy.historyRetentionDays(content, chat.provider)
        return days > 0 && chat.updatedAt <= System.currentTimeMillis() - days * 86_400_000L
    }
    fun togglePins(ids: List<String>, currentlyPinned: Boolean) {
        if (currentlyPinned && chats.any { it.id in ids && expired(it) }) toUnpin = ids
        else runBulk { ChatHistoryStore.setPinnedBatch(content, ids, !currentlyPinned) }
    }
    BackHandler(enabled = pageActive && selecting && !bulkBusy) { cancelSelection() }
    LaunchedEffect(chats) {
        val available = chats.mapTo(HashSet()) { it.id }
        selectedIds = selectedIds.filter { it in available }
    }
    LaunchedEffect(providers) {
        if (transferProvider != null && providers.none { it.id == transferProvider && it.enabled }) transferProvider = null
    }
    LaunchedEffect(pageActive, retry) {
        if (!pageActive) return@LaunchedEffect
        loading = true; loadError = null
        try { ProviderRegistry.refresh(context); LumoSupport.refreshHistory(content) }
        catch (cancelled: kotlinx.coroutines.CancellationException) { throw cancelled }
        catch (_: Exception) { loadError = "Some chats could not be saved or opened. They are kept in memory; free storage and retry." }
        finally { loading = false }
    }
    // Presentation changes do not restart this pass; newly saved/deleted chats do.
    LaunchedEffect(pageActive, retry, chats.map { it.id to it.updatedAt }) {
        if (pageActive) try { ChatHistoryStore.organizeVisible(content) }
        catch (cancelled: kotlinx.coroutines.CancellationException) { throw cancelled }
        catch (_: Exception) { loadError = "Chat titles couldn't be organized. Your original conversations are unchanged; retry when storage is available." }
    }
    val groups = remember(chats, categorized) { ChatHistoryPresentation.groups(chats, categorized) }
    LaunchedEffect(pageActive, searchQuery, chats.map { it.id to it.updatedAt }) {
        searchResults = emptyList(); searchError = null; searchBusy = false
        if (!pageActive || searchQuery.isBlank()) return@LaunchedEffect
        searchBusy = true
        try {
            kotlinx.coroutines.delay(250)
            searchResults = ChatSearch.history(content, searchQuery)
        } catch (cancelled: CancellationException) { throw cancelled }
        catch (_: Exception) { searchError = "Chat search couldn't finish. Try again." }
        finally { searchBusy = false }
    }
    HistoryContentLayout(modifier) {
        HistoryLibraryHeader(chats.size, categorized, onCategorized = {
            categorized = it
            ChatHistoryPresentation.setCategorized(content, it)
        }, enabled = pageActive)
        Row(Modifier.fillMaxWidth().padding(horizontal = 20.dp), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            TextButton(onClick = { showTrash = true }, enabled = !bulkBusy && pageActive) { Text("Recently deleted (${deletedChats.size})") }
            if (undoIds.isNotEmpty()) TextButton(onClick = { val ids = undoIds.toList(); runBulk { ChatHistoryStore.restoreDeleted(content, ids) } }, enabled = !bulkBusy && pageActive) { Text("Undo deletion") }
        }
        ChatSearchField(searchQuery, { searchQuery = it }, searchBusy, modifier = Modifier.padding(horizontal = 20.dp, vertical = 4.dp))
        if (searchQuery.isBlank()) Text("Describe a topic or phrase. You can use your keyboard's dictation.",
            Modifier.padding(horizontal = 20.dp), style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
        if (selecting) HistorySelectionControls(selectedChats.size, allSelectedPinned, bulkBusy,
            onClose = ::cancelSelection, onSelectAll = { selectedIds = chats.map { it.id } },
            onPin = { togglePins(selectedIds.toList(), allSelectedPinned) }, onDelete = { toDelete = selectedIds.toList() },
            modifier = Modifier.widthIn(max = 760.dp).fillMaxWidth().padding(horizontal = 16.dp, vertical = 4.dp),
            noLearning = allSelectedNoLearning,
            onNoLearning = { val ids = selectedIds.toList(); runBulk { ids.forEach { LumoSupport.setChatNoLearning(content, it, !allSelectedNoLearning) } } },
            onMerge = { val ids = selectedIds.toList(); runBulk {
                val merged = LumoSupport.mergeHomeChats(content, ids); cancelSelection(); onOpen(merged)
            } })
        else if (chats.isNotEmpty()) Text("Hold a chat to select several", Modifier.padding(horizontal = 20.dp),
            style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
        bulkError?.let { Text(it, Modifier.padding(horizontal = 20.dp), color = MaterialTheme.colorScheme.error, style = MaterialTheme.typography.bodySmall) }
        LibraryProgressHeader(
            idleText = if (organization.total > 0 && organization.completed == organization.total)
                "Chats organized · Saved on this device" else "Saved on this device. Opening a chat sends nothing.",
            status = when {
                organization.visible -> "Organizing chats · ${organization.completed} of ${organization.total}"
                loading -> "Checking saved chats"
                else -> null
            },
            fraction = organization.takeIf { it.visible }?.fraction,
            modifier = Modifier.widthIn(max = 760.dp).fillMaxWidth().padding(horizontal = 20.dp, vertical = 6.dp),
            active = pageActive,
        )
        LazyColumn(Modifier.weight(1f).widthIn(max = 760.dp).fillMaxWidth(), contentPadding = PaddingValues(horizontal = 16.dp, vertical = 12.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            if (searchQuery.isNotBlank()) {
                searchError?.let { item { Text(it, color = MaterialTheme.colorScheme.error) } }
                if (!searchBusy && searchError == null && searchResults.isEmpty()) item { Text("No matching saved chats. Try a name, topic, or a few different words.") }
                items(searchResults, key = { "search-${it.summary.id}" }) { match ->
                    ChatSearchResultCard(match, enabled = pageActive && !attachingContext && !bulkBusy && !LumoSupport.homeLoading,
                        onJump = { onOpenSearchResult?.invoke(match.summary.id, match.messageId) ?: onOpen(match.summary.id) },
                        onUseContext = {
                            attachingContext = true; searchError = null
                            scope.launch {
                                try {
                                    val owner = LumoSupport.conversation(LumoSupport.homeUrl(context))
                                    if (owner != null && owner.workspaceId == WorkspaceStore.id(content) && owner.stageChatSearchContext(match.summary.id, searchQuery)) onContextReady()
                                    else searchError = "That chat couldn't be attached. Check it is still available, then try again."
                                } catch (cancelled: CancellationException) { throw cancelled }
                                catch (_: Exception) { searchError = "That chat couldn't be attached. Try again." }
                                finally { attachingContext = false }
                            }
                        })
                }
            } else {
            (pendingArchiveError ?: loadError ?: status)?.let { error -> item {
                Text(error, color = MaterialTheme.colorScheme.error)
                TextButton(onClick = { LumoSupport.retryPendingArchives(); retry++ }) { Text("Retry") }
            } }
            if (chats.isEmpty() && !loading) item {
                GlassPanel(Modifier.fillMaxWidth()) {
                    Column(Modifier.padding(24.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
                        Icon(Icons.Default.Forum, null, Modifier.size(32.dp), tint = MaterialTheme.colorScheme.primary)
                        Text("Your conversations live here", style = MaterialTheme.typography.titleLarge)
                        Text("Messages and shared photos are saved on this device, with the retention settings you choose.")
                    }
                }
            }
            groups.forEach { group ->
                group.title?.let { title -> item(key = "group-${group.key}") {
                    Text(title, style = MaterialTheme.typography.titleMedium, color = MaterialTheme.colorScheme.primary)
                    if (group.key == ChatOrigin.LEGACY) Text("These older records did not save where the conversation started.", style = MaterialTheme.typography.bodySmall)
                } }
                items(group.chats, key = { it.id }) { chat ->
                    HistoryConversationRow(chat, ChatHistoryPresentation.providerLabel(chat.provider, providers),
                        DateFormat.getDateFormat(context).format(Date(chat.updatedAt)), selecting, chat.id in selectedIds,
                        enabled = pageActive && !bulkBusy, onOpen = { onOpen(chat.id) }, onSelect = { toggleSelection(chat.id) },
                        onContinue = { toTransfer = chat; transferProvider = null },
                        onPin = { togglePins(listOf(chat.id), chat.pinned) }, onDelete = { toDelete = listOf(chat.id) },
                        onNoLearning = { runBulk { LumoSupport.setChatNoLearning(content, chat.id, !chat.noLearning) } })
                }
            }
            if (chats.isNotEmpty()) item(key = "history-delete-unpinned") {
                OutlinedButton(onClick = { deleteUnpinned = true }, enabled = chats.any { !it.pinned } && !bulkBusy,
                    modifier = Modifier.fillMaxWidth()) {
                    Icon(Icons.Default.DeleteOutline, null, Modifier.size(18.dp)); Spacer(Modifier.width(8.dp)); Text("Delete all unpinned chats")
                }
            }
            }
        }
    }
    if (showTrash && pageActive) ChatTrashDialog(content, deletedChats) { showTrash = false }
    toTransfer?.takeIf { pageActive }?.let { chat ->
        HistoryTransferDialog(chat, providers, localOnly, LumoSupport.homeLoading,
            selectedProvider = transferProvider, onSelect = { transferProvider = it },
            currentProviders = { ProviderRegistry.records.value },
            onDismiss = { toTransfer = null },
            onContinue = { provider -> onContinue(chat.id, provider); toTransfer = null })
    }
    toDelete?.takeIf { pageActive }?.let { ids ->
        val pinnedCount = chats.count { it.id in ids && it.pinned }
        AlertDialog(onDismissRequest = { toDelete = null }, title = { Text(if (ids.size == 1) "Delete this conversation?" else "Delete ${ids.size} selected chats?") },
            text = { Text("Saved messages and chat photos will move to Recently deleted while recovery is enabled. Your snapshot gallery is separate." +
                if (pinnedCount > 0) " This includes $pinnedCount pinned ${if (pinnedCount == 1) "chat" else "chats"}." else " You can restore them from Recently deleted while recovery is enabled.") },
            confirmButton = { TextButton(onClick = { toDelete = null; runBulk { LumoSupport.deleteHomeChats(content, ids, includePinned = true); cancelSelection() } }) { Text("Delete") } },
            dismissButton = { TextButton(onClick = { toDelete = null }) { Text("Keep") } })
    }
    toUnpin?.takeIf { pageActive }?.let { ids ->
        AlertDialog(onDismissRequest = { toUnpin = null }, title = { Text("Unpin expired chats?") },
            text = { Text("Some selected chats are older than their retention setting. Unpinning lets retention delete their saved messages and photos. Other selected chats keep their existing expiry dates.") },
            confirmButton = { TextButton(onClick = { toUnpin = null; runBulk { ChatHistoryStore.setPinnedBatch(content, ids, false); ChatHistoryStore.refresh(content) } }) { Text("Unpin") } },
            dismissButton = { TextButton(onClick = { toUnpin = null }) { Text("Keep pinned") } })
    }
    if (deleteUnpinned && pageActive) AlertDialog(onDismissRequest = { deleteUnpinned = false }, title = { Text("Delete all unpinned chats?") },
        text = { Text("${chats.count { !it.pinned }} chats and their saved photos will be deleted from this device. Pinned chats and your snapshot gallery will be kept. Recently deleted lets you recover them while recovery is enabled.") },
        confirmButton = { TextButton(onClick = { deleteUnpinned = false; runBulk { LumoSupport.clearUnpinnedHomeChats(content); cancelSelection() } }) { Text("Delete unpinned") } },
        dismissButton = { TextButton(onClick = { deleteUnpinned = false }) { Text("Keep") } })
}

/** Presentation and total share the header; searching never changes the saved-chat count. */
@Composable
internal fun HistoryLibraryHeader(totalChats: Int, categorized: Boolean, onCategorized: (Boolean) -> Unit,
    enabled: Boolean = true, modifier: Modifier = Modifier) {
    var menuOpen by remember { mutableStateOf(false) }
    LaunchedEffect(enabled) { if (!enabled) menuOpen = false }
    Row(modifier.fillMaxWidth().testTag("history-header").padding(horizontal = 20.dp, vertical = 4.dp),
        verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(6.dp)) {
        Text("Chat history", Modifier.weight(1f).testTag("history-title"), style = MaterialTheme.typography.titleLarge,
            maxLines = 2, overflow = TextOverflow.Ellipsis)
        Box {
            TextButton(onClick = { menuOpen = true }, enabled = enabled, modifier = Modifier.heightIn(min = 48.dp)
                .widthIn(max = 140.dp).testTag("history-presentation")
                .semantics { contentDescription = "Chat history display"; stateDescription = if (categorized) "Categorized" else "Unified" },
                contentPadding = PaddingValues(horizontal = 8.dp)) {
                Text(if (categorized) "Categorized" else "Unified", maxLines = 1, overflow = TextOverflow.Ellipsis)
                Icon(Icons.Default.ArrowDropDown, null, Modifier.size(18.dp))
            }
            DropdownMenu(expanded = menuOpen && enabled, onDismissRequest = { menuOpen = false }) {
                listOf(false to "Unified", true to "Categorized").forEach { (value, label) ->
                    DropdownMenuItem(text = { Text(label) }, onClick = { menuOpen = false; onCategorized(value) },
                        leadingIcon = { RadioButton(selected = categorized == value, onClick = null) },
                        modifier = Modifier.testTag("history-presentation-${if (value) "categorized" else "unified"}"))
                }
            }
        }
        Text(totalChats.toString(), style = MaterialTheme.typography.titleMedium,
            modifier = Modifier.testTag("history-total").semantics { contentDescription = "$totalChats saved chats" }
                .background(MaterialTheme.colorScheme.primaryContainer.copy(alpha = .7f), RoundedCornerShape(18.dp))
                .padding(horizontal = 15.dp, vertical = 9.dp), color = MaterialTheme.colorScheme.onPrimaryContainer)
    }
}

/** One reading column keeps the entire history aligned on wide/foldable displays. */
@Composable
internal fun HistoryContentLayout(modifier: Modifier = Modifier, content: @Composable ColumnScope.() -> Unit) {
    Box(modifier, contentAlignment = Alignment.TopCenter) {
        Column(Modifier.widthIn(max = 760.dp).fillMaxWidth().fillMaxHeight(), content = content)
    }
}

/** Shared by History and its isolated interaction tests; no chat is opened or sent here. */
@Composable
@OptIn(ExperimentalFoundationApi::class)
internal fun HistoryConversationRow(
    chat: ChatSummary, providerLabel: String, date: String, selecting: Boolean, checked: Boolean,
    enabled: Boolean, onOpen: () -> Unit, onSelect: () -> Unit, onContinue: () -> Unit,
    onPin: () -> Unit, onDelete: () -> Unit,
    onNoLearning: () -> Unit = {},
) {
    val context = LocalContext.current
    val content = remember { WorkspaceStore.bound(context) }
    val colors = MaterialTheme.colorScheme
    val title = chat.title.ifBlank { "Conversation" }
    var actionsOpen by remember(chat.id) { mutableStateOf(false) }
    GlassPanel(Modifier.fillMaxWidth().testTag("history-chat:${chat.id}")
        .interfaceEntrance("history-${chat.id}")
        .border(2.dp, if (selecting && checked) colors.primary else Color.Transparent, RoundedCornerShape(18.dp))
        .semantics {
            if (selecting) { selected = checked; stateDescription = if (checked) "Selected" else "Not selected" }
        }
        .combinedClickable(enabled = enabled, role = Role.Button,
            onClickLabel = if (selecting) "Toggle chat selection" else "Open conversation",
            onLongClickLabel = "Select conversation",
            onClick = { if (selecting) onSelect() else onOpen() }, onLongClick = onSelect), radius = 18) {
        Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
            if (selecting) Icon(if (checked) Icons.Default.CheckCircle else Icons.Default.RadioButtonUnchecked,
                null, Modifier.padding(start = 12.dp).size(22.dp), tint = colors.primary)
            Column(Modifier.weight(1f).heightIn(min = 64.dp)
                .padding(start = 14.dp, end = 4.dp, top = 10.dp, bottom = 10.dp), verticalArrangement = Arrangement.spacedBy(3.dp)) {
                Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(5.dp)) {
                    if (chat.pinned) Icon(Icons.Default.PushPin, "Pinned chat", Modifier.size(14.dp), tint = colors.primary)
                    Text(title, style = MaterialTheme.typography.titleSmall, maxLines = 1, overflow = TextOverflow.Ellipsis)
                }
                // Keep the summary's line height stable when background organization completes.
                Text(chat.preview.takeUnless { it.trim().equals(title.trim(), ignoreCase = true) }.orEmpty(),
                    style = MaterialTheme.typography.bodySmall, minLines = 1, maxLines = 1,
                    overflow = TextOverflow.Ellipsis, color = colors.onSurface.copy(alpha = .76f))
                Text("$providerLabel · $date", style = MaterialTheme.typography.labelSmall,
                    maxLines = 1, overflow = TextOverflow.Ellipsis, color = colors.primary)
                if (chat.noLearning) Text("Memory learning off", style = MaterialTheme.typography.labelSmall, color = colors.onSurfaceVariant)
            }
            if (!selecting) Box(Modifier.padding(end = 4.dp)) {
                IconButton(onClick = { actionsOpen = true }, enabled = enabled, modifier = Modifier.size(48.dp)) {
                    Icon(Icons.Default.MoreVert, "Actions for $title", Modifier.size(20.dp))
                }
                val shape = RoundedCornerShape(18.dp)
                val gradient = Brush.linearGradient(listOf(Color(ThemeSupport.glassTop(context)), Color(ThemeSupport.glassBottom(context))))
                DropdownMenu(enabled && actionsOpen, onDismissRequest = { actionsOpen = false }, containerColor = colors.surface.copy(alpha = .85f), shape = shape,
                    modifier = Modifier.background(gradient, shape).border(1.dp, Color(ThemeSupport.glassOutline(context)), shape)) {
                    DropdownMenuItem(text = { Text(if (chat.pinned) "Unpin" else "Pin") }, leadingIcon = { Icon(Icons.Default.PushPin, null) },
                        onClick = { actionsOpen = false; onPin() })
                    DropdownMenuItem(text = { Text("Continue with…") }, leadingIcon = { Icon(Icons.Default.SwapHoriz, null) },
                        onClick = { actionsOpen = false; onContinue() })
                    DropdownMenuItem(text = { Text(if (chat.noLearning) "Allow memory learning" else "Don't learn from this chat") },
                        onClick = { actionsOpen = false; onNoLearning() })
                    DropdownMenuItem(text = { Text("Delete") }, leadingIcon = { Icon(Icons.Default.DeleteOutline, null) },
                        onClick = { actionsOpen = false; onDelete() })
                }
            }
        }
    }
}

@Composable
@OptIn(ExperimentalLayoutApi::class)
internal fun HistorySelectionControls(
    count: Int, allPinned: Boolean, busy: Boolean, onClose: () -> Unit, onSelectAll: () -> Unit,
    onPin: () -> Unit, onDelete: () -> Unit, modifier: Modifier = Modifier,
    onMerge: () -> Unit = {}, onNoLearning: () -> Unit = {}, noLearning: Boolean = false,
) {
    GlassPanel(modifier, radius = 18) {
        Column(Modifier.padding(horizontal = 12.dp, vertical = 4.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                IconButton(onClick = onClose, enabled = !busy) { Icon(Icons.Default.Close, "Close chat selection") }
                Text("$count selected", Modifier.weight(1f), style = MaterialTheme.typography.titleSmall)
                TextButton(onClick = onSelectAll, enabled = !busy) { Text("Select all") }
            }
            if (busy) LinearProgressIndicator(Modifier.fillMaxWidth())
            FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                TextButton(onClick = onMerge, enabled = count in 2..20 && !busy) { Text("Merge and open") }
                TextButton(onClick = onNoLearning, enabled = count > 0 && !busy) { Text(if (noLearning) "Allow learning" else "Don't learn") }
                TextButton(onClick = onPin, enabled = count > 0 && !busy) {
                    Icon(Icons.Default.PushPin, null, Modifier.size(18.dp)); Spacer(Modifier.width(6.dp)); Text(if (allPinned) "Unpin" else "Pin")
                }
                TextButton(onClick = onDelete, enabled = count > 0 && !busy) {
                    Icon(Icons.Default.DeleteOutline, null, Modifier.size(18.dp)); Spacer(Modifier.width(6.dp)); Text("Delete selected")
                }
            }
            if (noLearning) Text("Future learning is off. Existing memory is unchanged.", style = MaterialTheme.typography.labelSmall)
        }
    }
}

/** Preparing a history copy never grants permission to send an online turn. */
@Composable
internal fun HistoryTransferDialog(
    chat: ChatSummary,
    providers: List<ProviderRecord>,
    localOnly: Boolean,
    busy: Boolean,
    selectedProvider: String?,
    onSelect: (String?) -> Unit,
    currentProviders: () -> List<ProviderRecord>,
    onDismiss: () -> Unit,
    onContinue: (ChatProvider) -> Unit,
) {
    fun canTransfer(record: ProviderRecord) = record.enabled && record.id != chat.provider &&
        (chat.imageCount == 0 || record.vision)
    val eligibleProviders = providers.filter { it.enabled && it.id != chat.provider }
    AlertDialog(onDismissRequest = onDismiss, title = { Text("Continue with another assistant") }, text = {
        Column(Modifier.heightIn(max = 360.dp).verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Text("Copy this conversation and its photos to another assistant. The original stays in history. Nothing is sent until you press Send; online assistants will receive the conversation then.")
            if (eligibleProviders.isEmpty()) Text("No other assistant is configured.", style = MaterialTheme.typography.bodySmall)
            eligibleProviders.forEach { record ->
                val canRead = chat.imageCount == 0 || record.vision
                Row(Modifier.fillMaxWidth().clickable(enabled = canRead) { onSelect(record.id) }, verticalAlignment = Alignment.CenterVertically) {
                    RadioButton(selected = selectedProvider == record.id, onClick = null, enabled = canRead)
                    Column(Modifier.weight(1f)) {
                        Text(record.title)
                        Text(if (!canRead) "Does not support photos" else if (record.kind == ProviderKind.LOCAL) "On device"
                            else if (localOnly) "Online · manual Send" else "Online", style = MaterialTheme.typography.bodySmall)
                    }
                }
            }
        }
    }, confirmButton = { TextButton(enabled = eligibleProviders.any { it.id == selectedProvider && canTransfer(it) } && !busy, onClick = {
        // Recheck the live registry: the connection can be removed while this dialog is open.
        val chosen = currentProviders().firstOrNull { it.id == selectedProvider && canTransfer(it) }
        if (chosen != null) onContinue(chosen.provider)
        else onSelect(null)
    }) { Text("Continue") } }, dismissButton = { TextButton(onClick = onDismiss) { Text("Cancel") } })
}

@Composable
fun ChatRetentionSettings() {
    val context = LocalContext.current
    val content = remember { WorkspaceStore.bound(context) }
    var days by remember { mutableIntStateOf(ChatHistoryStore.retentionDays(content)) }
    var saving by remember { mutableStateOf(ChatHistoryStore.savingEnabled(content)) }
    var proposed by remember { mutableStateOf<Int?>(null) }
    fun apply(value: Int) {
        if (value == RetentionChoices.OFF) { ChatHistoryStore.setSavingEnabled(content, false); saving = false }
        else { ChatHistoryStore.setRetentionDays(content, value); ChatHistoryStore.setSavingEnabled(content, true); days = value; saving = true }
        proposed = null
    }
    GlassPanel(Modifier.fillMaxWidth()) {
        Column(Modifier.padding(20.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
            Text("Chat history", style = MaterialTheme.typography.titleMedium)
            Text("Conversations and their photos are stored privately on this device. Pinned chats stay until you unpin or delete them. Opening history sends nothing. Following up with an online assistant sends its relevant history to that provider. Local AI chats stay on your device.", style = MaterialTheme.typography.bodyMedium)
            RetentionSlider("Chat retention", days, saving) { value ->
                if (value == RetentionChoices.OFF || RetentionChoices.shorter(days, value)) proposed = value else apply(value)
            }
        }
    }
    proposed?.let { value -> AlertDialog(onDismissRequest = { proposed = null },
        title = { Text(if (value == RetentionChoices.OFF) "Turn off chat saving?" else "Keep chats for $value days?") },
        text = { Text(if (value == RetentionChoices.OFF) "New and updated chats that use the default won't be saved. Existing chats keep their expiry dates. Separate assistant overrides stay unchanged."
            else "Unpinned conversations older than $value days since their last update and their photos will be deleted now. Pinned chats and separate assistant overrides stay unchanged. This cannot be undone.") },
        confirmButton = { TextButton(onClick = { apply(value) }) { Text("Apply") } }, dismissButton = { TextButton(onClick = { proposed = null }) { Text("Cancel") } }) }
}

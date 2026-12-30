package com.plasticbuild.ripple

import com.plasticbuild.ripple.ui.BlurredAlertDialog as AlertDialog

import android.net.Uri
import androidx.compose.animation.animateContentSize
import androidx.compose.animation.core.snap
import androidx.compose.animation.core.tween
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.PickVisualMediaRequest
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.Image
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyListLayoutInfo
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Add
import androidx.compose.material.icons.filled.Edit
import androidx.compose.material.icons.filled.ArrowUpward
import androidx.compose.material.icons.filled.ArrowDownward
import androidx.compose.material.icons.filled.AttachFile
import androidx.compose.material.icons.filled.AutoAwesome
import androidx.compose.material.icons.filled.InsertDriveFile
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.ContentCopy
import androidx.compose.material.icons.filled.Share
import androidx.compose.material.icons.filled.Stop
import androidx.compose.material.icons.filled.Mic
import androidx.compose.material.icons.filled.Search
import androidx.compose.material.icons.filled.RecordVoiceOver
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.AbsoluteAlignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Outline
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.Shape
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.StrokeJoin
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.input.pointer.PointerEventPass
import androidx.compose.ui.input.nestedscroll.NestedScrollConnection
import androidx.compose.ui.input.nestedscroll.NestedScrollSource
import androidx.compose.ui.input.nestedscroll.nestedScroll
import androidx.compose.ui.input.pointer.changedToDownIgnoreConsumed
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.FocusDirection
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.platform.LocalSoftwareKeyboardController
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.text.TextRange
import androidx.compose.ui.text.input.TextFieldValue
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.LayoutDirection
import com.plasticbuild.ripple.ui.theme.classicGlassDepth
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.collect
import kotlinx.coroutines.launch
import com.plasticbuild.ripple.ui.ChatProviderPicker
import com.plasticbuild.ripple.ui.ChatComposerOverlayLayout
import com.plasticbuild.ripple.ui.composerEditorHeightLimit
import com.plasticbuild.ripple.ui.LocalComposerMenuOpen
import com.plasticbuild.ripple.ui.EnhancedThinkingActivity
import com.plasticbuild.ripple.ui.LocalModelActivity
import com.plasticbuild.ripple.ui.HomeHeaderControl
import com.plasticbuild.ripple.ui.theme.InterfaceProminence
import com.plasticbuild.ripple.ui.theme.interfaceShape
import com.plasticbuild.ripple.ui.theme.interfaceSurface
import com.plasticbuild.ripple.ui.theme.interfaceEntrance

private data class ChatTailObservation(
    val layout: LazyListLayoutInfo,
    val initialized: Boolean,
    val following: Boolean,
    val menuOpen: Boolean,
    val searching: Boolean,
    val scrolling: Boolean,
    val itemCount: Int,
    val busy: Boolean,
    val completion: String?,
    val canScrollForward: Boolean,
    val autoFollow: Boolean,
    val sentRevision: Int,
)

/** The home conversation survives closing a screen search and never sends a blank first turn. */
@Composable
fun LumoHomeChat(
    modifier: Modifier = Modifier,
    onSelectScreen: () -> Unit = {},
    onOpenSnapshots: () -> Unit = {},
    onOpenLink: ((String, Int, String?) -> Unit)? = null,
    onOpenAssistantSettings: () -> Unit = {},
    homeLayoutCompact: Boolean? = null,
    keepHomeHeader: Boolean = false,
    voiceActive: Boolean = true,
    ghostTransitionPending: Boolean = false,
    onHomeGhostChange: (Boolean) -> Unit = {},
    onHomeNewChat: () -> Unit = {},
    homeTopContentPadding: Dp = 0.dp,
    automaticVulkanVisible: Boolean = false
) {
    val context = LocalContext.current
    val url = LumoSupport.homeUrl(context)
    val owner = remember(url) { LumoSupport.conversation(url) }
    // Result launchers must keep their identity while a saved home chat restores.
    LumoChatContent(url, modifier, onSelectScreen, home = true,
        onOpenSnapshots = onOpenSnapshots,
        onOpenLink = onOpenLink?.let { open -> { link, height ->
            try {
                val conversation = owner ?: throw java.io.IOException("Chat closed")
                open(link, height, conversation.browserSessionId())
            } catch (_: java.io.IOException) {
                android.widget.Toast.makeText(context, "This chat has closed. Open a link from your current chat.", android.widget.Toast.LENGTH_SHORT).show()
            }
        } },
        onOpenAssistantSettings = onOpenAssistantSettings,
        homeLayoutCompact = homeLayoutCompact, keepHomeHeader = keepHomeHeader, voiceActive = voiceActive,
        ghostTransitionPending = ghostTransitionPending, onHomeGhostChange = onHomeGhostChange, onHomeNewChat = onHomeNewChat,
        homeTopContentPadding = homeTopContentPadding, automaticVulkanVisible = automaticVulkanVisible)
}

@Composable
fun LumoChat(url: String, modifier: Modifier = Modifier, onSelectScreen: (() -> Unit)? = null, onSubmit: ((String) -> Boolean)? = null, onComposerFocus: (() -> Unit)? = null, beforeComposer: (@Composable () -> Unit)? = null, submissionEnabled: Boolean = true, hostBraveWebsite: Boolean = true, composerHeader: (@Composable (@Composable () -> Unit) -> Unit)? = null, onNewChat: (() -> Unit)? = null, onGhostChange: ((Boolean) -> Unit)? = null, enableChatVoice: Boolean = false, voiceActive: Boolean = true, composerEditsEnabled: Boolean = true, restoreComposerKeyboard: Long? = null, onComposerKeyboardRestored: ((Long) -> Unit)? = null, onComposerFocusChanged: ((Boolean) -> Unit)? = null, automaticVulkanVisible: Boolean = false) {
    key(url) { LumoChatContent(url, modifier, onSelectScreen, onSubmit = onSubmit, onComposerFocus = onComposerFocus, beforeComposer = beforeComposer, submissionEnabled = submissionEnabled, hostBraveWebsite = hostBraveWebsite, composerHeader = composerHeader, onNewChat = onNewChat, onGhostChange = onGhostChange, enableChatVoice = enableChatVoice, voiceActive = voiceActive, composerEditsEnabled = composerEditsEnabled, restoreComposerKeyboard = restoreComposerKeyboard, onComposerKeyboardRestored = onComposerKeyboardRestored, onComposerFocusChanged = onComposerFocusChanged, automaticVulkanVisible = automaticVulkanVisible) }
}

@Composable
internal fun LumoChatContent(
    url: String,
    modifier: Modifier,
    onSelectScreen: (() -> Unit)?,
    home: Boolean = false,
    onOpenSnapshots: () -> Unit = {},
    onOpenLink: ((String, Int) -> Unit)? = null,
    onOpenAssistantSettings: () -> Unit = {},
    onSubmit: ((String) -> Boolean)? = null,
    onComposerFocus: (() -> Unit)? = null,
    conversationOverride: LumoConversation? = null,
    beforeComposer: (@Composable () -> Unit)? = null,
    submissionEnabled: Boolean = true,
    homeLayoutCompact: Boolean? = null,
    keepHomeHeader: Boolean = false,
    voiceActive: Boolean = true,
    ghostTransitionPending: Boolean = false,
    onHomeGhostChange: (Boolean) -> Unit = {},
    onHomeNewChat: () -> Unit = {},
    homeTopContentPadding: Dp = 0.dp,
    hostBraveWebsite: Boolean = true,
    composerHeader: (@Composable (@Composable () -> Unit) -> Unit)? = null,
    onNewChat: (() -> Unit)? = null,
    onGhostChange: ((Boolean) -> Unit)? = null,
    enableChatVoice: Boolean = false,
    composerEditsEnabled: Boolean = true,
    restoreComposerKeyboard: Long? = null,
    onComposerKeyboardRestored: ((Long) -> Unit)? = null,
    onComposerFocusChanged: ((Boolean) -> Unit)? = null,
    automaticVulkanVisible: Boolean = false
) {
    // Instance injection keeps model-free UI checks out of the shared chat/session registry.
    // Every production callsite retains the normal URL lookup.
    val conversation = conversationOverride ?: remember(url) { LumoSupport.conversation(url) }
    val context = LocalContext.current
    // The notice belongs to the exact currently displayed conversation. It is
    // delivered after its accepted turn ends and never changes tool execution.
    val funModeEvent = conversation?.funModeNotice
    when (val notice = funModeEvent?.notice) {
        FunModeNotice.PretendTip -> com.plasticbuild.ripple.ui.FunModeTipDialog {
            conversation?.dismissFunModeNotice(funModeEvent)
        }
        is FunModeNotice.MattBreak -> com.plasticbuild.ripple.ui.FunModeBreakDialog(notice) {
            conversation?.dismissFunModeNotice(funModeEvent)
        }
        null -> Unit
    }
    // Keep the owner that launched the system dialog. Its eventual result must
    // never approve a newer turn or a different chat displayed in the meantime.
    val enhancedThinking = rememberEnhancedThinkingEnabled()
    val showLocalModel = rememberLocalModelDisplayEnabled()
    val permissionOwner = remember { mutableStateOf<Pair<LumoConversation, Long>?>(null) }
    val locationPermission = rememberLauncherForActivityResult(ActivityResultContracts.RequestMultiplePermissions()) {
        val launched = permissionOwner.value
        permissionOwner.value = null
        launched?.first?.completeLocationPermission(launched.second)
    }
    LaunchedEffect(conversation, conversation?.locationPermissionToken) {
        val token = conversation?.locationPermissionToken
        if (conversation != null && token != null) {
            // ActivityResult has only one pending request per launcher. Fail
            // closed while an older system dialog is still returning its result.
            if (permissionOwner.value != null) {
                conversation.cancelLocationPermission(token)
                return@LaunchedEffect
            }
            permissionOwner.value = conversation to token
            try {
                locationPermission.launch(arrayOf(android.Manifest.permission.ACCESS_COARSE_LOCATION,
                    android.Manifest.permission.ACCESS_FINE_LOCATION))
            } catch (_: IllegalStateException) {
                // A host that is closing cannot register/start a system permission request.
                permissionOwner.value = null
                conversation.cancelLocationPermission(token)
            }
        }
    }
    val locationLifecycle=androidx.lifecycle.compose.LocalLifecycleOwner.current.lifecycle
    DisposableEffect(conversation,locationLifecycle) {
        val observer=androidx.lifecycle.LifecycleEventObserver { _,event ->
            if(event==androidx.lifecycle.Lifecycle.Event.ON_PAUSE) {
                conversation?.pauseObjectDetection()
                // Android's location dialog pauses the host itself; keep only that phase alive.
                if (conversation?.locationPermissionPending != true) {
                    conversation?.approveLocationOnce(false)
                    conversation?.pauseForegroundTools()
                }
                conversation?.approveOnlineOnce(false)
                conversation?.chooseOnlineMedia(null)
                conversation?.chooseConversionUpload(false)
            }
        }
        locationLifecycle.addObserver(observer)
        onDispose {
            locationLifecycle.removeObserver(observer)
            conversation?.pauseObjectDetection()
            conversation?.pauseForegroundTools()
            conversation?.approveLocationOnce(false)
            conversation?.cancelLocationPermission()
            conversation?.approveOnlineOnce(false)
            conversation?.chooseOnlineMedia(null)
            conversation?.chooseConversionUpload(false)
        }
    }
    val interfaceTheme = LocalInterfaceTheme.current
    val shape = interfaceShape(20.dp)
    val text = if (home) MaterialTheme.colorScheme.onSurface else Color(ThemeSupport.text(context))
    val outline = Color(ThemeSupport.glassOutline(context))
    val gradient = Brush.linearGradient(listOf(Color(ThemeSupport.glassTop(context)), Color(ThemeSupport.glassBottom(context))))
    val consentMaterial = Modifier.chatMaterial(interfaceShape(28.dp), gradient, outline, prominence = InterfaceProminence.PANEL)
    val mediaToken = conversation?.mediaConsentToken
    conversation?.conversionConsentPending?.let { consent ->
        AlertDialog(onDismissRequest = { conversation.chooseConversionUpload(false, consent.token) },
            modifier = consentMaterial.testTag("conversion-upload-consent"), containerColor = Color.Transparent,
            title = { Text("Use online conversion?", color = text) },
            text = { Text("Local conversion could not finish. Upload ${consent.name} (${(consent.bytes / 1048576.0).let { java.lang.String.format(java.util.Locale.ROOT, "%.1f", it) }} MB) to usa.vertd.vert.sh to convert it to ${consent.target.uppercase(java.util.Locale.ROOT)}? The server will process this file. Permission applies only to this attempt.", color = text, style = MaterialTheme.typography.bodySmall) },
            confirmButton = { Column(Modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                OutlinedButton(modifier = Modifier.fillMaxWidth().testTag("conversion-upload-once"), onClick = { conversation.chooseConversionUpload(true, consent.token) }) { Text("Upload once") }
                OutlinedButton(modifier = Modifier.fillMaxWidth().testTag("conversion-keep-local"), onClick = { conversation.chooseConversionUpload(false, consent.token) }) { Text("Keep local") }
            } })
    }
    if (conversation != null && mediaToken != null) {
        AlertDialog(onDismissRequest = { conversation.chooseOnlineMedia(null, mediaToken) },
            modifier = consentMaterial.testTag("online-media-consent"), containerColor = Color.Transparent,
            title = { Row(verticalAlignment=Alignment.CenterVertically) {
                Text("Share photos",Modifier.weight(1f),color=text)
                IconButton(modifier=Modifier.testTag("online-media-cancel"),onClick={conversation.chooseOnlineMedia(null,mediaToken)}) {
                    Icon(Icons.Default.Close,"Cancel photo sharing",tint=text)
                }
            } },
            text = { Text(if (conversation.ghost) "Ghost keeps original photos on this device. Only a local description is sent, including for earlier photos. It can miss details or reveal private information. The online provider's policies still apply."
                else "Choose for this request and earlier photos. Local descriptions can miss details or include private information.",
                style=MaterialTheme.typography.bodySmall,color=text) },
            confirmButton = { Column(Modifier.fillMaxWidth(),verticalArrangement=Arrangement.spacedBy(8.dp)) {
                (if (conversation.ghost) listOf(OnlineMediaMode.LOCAL_DESCRIPTION) else OnlineMediaMode.entries).forEach { option ->
                    OutlinedButton(modifier=Modifier.fillMaxWidth().testTag("online-media-${option.key}"),
                        onClick={conversation.chooseOnlineMedia(option,mediaToken)}) { Text(option.title) }
                }
            } })
    }
    val locationToken = conversation?.locationConsentToken
    if(conversation != null && locationToken != null) AlertDialog(onDismissRequest={conversation.approveLocationOnce(false, locationToken)},
        modifier = consentMaterial, containerColor = Color.Transparent,
        title={Text("Use your location?", color = text)}, text={Text(conversation.locationConsentDescription, color = text)},
        confirmButton={TextButton(onClick={conversation.approveLocationOnce(true, locationToken)}) { Text("Allow once") }},
        dismissButton={TextButton(onClick={conversation.approveLocationOnce(false, locationToken)}) { Text("Don't allow") }})
    conversation?.onlineConsentPending?.let { helper ->
        val onlineToken = conversation.onlineConsentToken
        val ghostSearch = conversation.onlineConsentSearch
        val imageToolDescription = conversation.onlineConsentImageTool
        val taskingDescription = conversation.onlineConsentTasking
        AlertDialog(onDismissRequest = { conversation.approveOnlineOnce(false, onlineToken) },
            modifier = consentMaterial, containerColor = Color.Transparent,
            title = { Row(verticalAlignment = Alignment.CenterVertically) {
                Text(if (taskingDescription != null) "Use ${helper.title} for tasking once?" else if (ghostSearch != null) "Search online in Ghost?" else if (imageToolDescription != null) "Use ${helper.title} image tools?" else "Check online with ${helper.title}?", Modifier.weight(1f), color = text)
                IconButton(onClick = { conversation.approveOnlineHelp(OnlineHelpApproval.DENY, onlineToken) }) {
                    Icon(Icons.Default.Close, "Stay local", tint = text)
                }
            } },
            text = { Text(if (taskingDescription != null) taskingDescription else if (ghostSearch != null) "${ghostSearch.query}\n\n${ghostSearch.disclosure}"
                else if (imageToolDescription != null) imageToolDescription
                else if (conversation.ghost) "Your latest question and any limited descriptions prepared locally will be sent to ${helper.title} once. Original photos stay on this device. Descriptions may reveal private details. The provider sees your IP address and its policies apply. Search needs separate approval and is limited to Brave or DuckDuckGo."
                else "Your latest question and its attached photos or files will be sent to ${helper.title}. A follow-up search can also share relevant text from the previous turn. " +
                    OnlineSourceSettings.disclosure(context) +
                    "Allow this helper for this conversation, or always allow online help. You can turn asking back on in Multi model mode settings.", color = text) },
            confirmButton = { TextButton(onClick = { conversation.approveOnlineHelp(if (conversation.ghost || taskingDescription != null) OnlineHelpApproval.ONCE else OnlineHelpApproval.CONVERSATION, onlineToken) }) { Text(if (conversation.ghost || taskingDescription != null) "Allow once" else "Allow for this conversation") } },
            dismissButton = { TextButton(onClick = { conversation.approveOnlineHelp(if (conversation.ghost || taskingDescription != null) OnlineHelpApproval.DENY else OnlineHelpApproval.ALWAYS, onlineToken) }) { Text(if (conversation.ghost || taskingDescription != null) "Cancel" else "Always allow") } })
    }
    var attachMenu by remember(url) { mutableStateOf(false) }
    var providerMenu by remember(conversation) { mutableStateOf(false) }
    val routingRevision by ChatRoutingSettings.revision.collectAsState()
    val fusionRevision by LocalFusion.revision.collectAsState()
    // Both Stop and memory pressure revoke a settled pause, even when no turn is running.
    val pauseRevision = conversation?.pauseRevisions?.collectAsState()?.value
    val retryNotice = remember(conversation?.retryNotice, pauseRevision) { conversation?.retryNotice }
    val localOnly = remember(routingRevision) { ChatRoutingSettings.localOnly(context) }
    val fusion = remember(fusionRevision) { LocalFusion.enabled(context) }
    val focus = LocalFocusManager.current
    val keyboard = LocalSoftwareKeyboardController.current
    var panelHeight by remember { mutableIntStateOf(0) }
    fun openLink(target: String) {
        focus.clearFocus(); keyboard?.hide()
        if (onOpenLink != null) onOpenLink(target, panelHeight)
        else try {
            val owner = conversation ?: throw java.io.IOException("Chat closed")
            SearchSupport.chatResultBrowser(context, target, panelHeight, requireNotNull(owner.browserSessionId()))
        } catch (_: java.io.IOException) {
            android.widget.Toast.makeText(context, "This chat has closed. Open a link from your current chat.", android.widget.Toast.LENGTH_SHORT).show()
        }
    }
    val scroll = key(url) { rememberLazyListState() }
    val replyAutoFollow = rememberUpdatedState(rememberChatAutoFollowEnabled())
    val sentTurn = remember(scroll, conversation) { ChatScrollMechanics.SentTurn(conversation?.sentMessageRevision ?: 0) }
    var tailFollowing by rememberSaveable(url) { mutableStateOf(true) }
    var composerMenuVisible by remember(url) { mutableStateOf(false) }
    var transcriptPointerDown by remember(url) { mutableStateOf(false) }
    var manualScrollGeneration by remember(url) { mutableIntStateOf(0) }
    val queuedFollow = remember(scroll) { ChatScrollMechanics.QueuedFollow() }
    fun cancelQueuedFollow(cancelSentTurn: Boolean = true) {
        if (cancelSentTurn) sentTurn.consume(conversation?.sentMessageRevision ?: 0)
        queuedFollow.cancel(scroll.layoutInfo)?.let { target ->
            scroll.requestScrollToItem(target.index, target.offset)
        }
    }
    fun requestChatScroll(index: Int, offset: Int = 0) {
        queuedFollow.beforeRequest(scroll.layoutInfo, scroll.firstVisibleItemIndex, scroll.firstVisibleItemScrollOffset)
        scroll.requestScrollToItem(index, offset)
    }
    val reportComposerMenu = remember(scroll, url) {
        { visible: Boolean ->
            if (visible && !composerMenuVisible) {
                manualScrollGeneration++
                // requestScrollToItem changes its public position before measuring.
                // Restore the captured rendered position, never that queued destination.
                cancelQueuedFollow()
            }
            composerMenuVisible = visible
        }
    }
    val jumpControl = remember(conversation) { ChatJumpControlState() }
    val jumpScroll = remember(scroll, jumpControl) { object : NestedScrollConnection {
        override fun onPreScroll(available: Offset, source: NestedScrollSource): Offset {
            if (source == NestedScrollSource.UserInput && scroll.canScrollBackward && ChatScrollMechanics.isUpward(available.y)) {
                tailFollowing = false
                cancelQueuedFollow()
            }
            return Offset.Zero
        }
        override fun onPostScroll(consumed: Offset, available: Offset, source: NestedScrollSource): Offset {
            if (ChatScrollMechanics.isUpward(consumed.y)) {
                tailFollowing = false
                cancelQueuedFollow()
            }
            jumpControl.consumed(consumed.y, atBottom = !scroll.canScrollForward)
            return Offset.Zero
        }
    } }
    LaunchedEffect(scroll, jumpControl) {
        var leftBottom = false
        snapshotFlow { Triple(scroll.layoutInfo, scroll.canScrollForward, tailFollowing) }.collect { (layout, forward, following) ->
            if (layout.totalItemsCount > 0) {
                if (following) leftBottom = false
                else if (forward) leftBottom = true
                else if (leftBottom && conversation?.searchJumpMessageId == null) {
                    tailFollowing = true
                    leftBottom = false
                }
                if (!forward) {
                    jumpControl.reachedBottom()
                }
            }
        }
    }
    var findInChat by remember(url) { mutableStateOf(false) }
    var highlightedMessageId by remember(url) { mutableStateOf<String?>(null) }
    var searchActionError by remember(url) { mutableStateOf<String?>(null) }
    var initialScrollDone by rememberSaveable(url) { mutableStateOf(false) }
    fun changeProviderMenu(expanded: Boolean) {
        if (expanded) reportComposerMenu(true)
        providerMenu = expanded
    }
    var transcriptHeight by remember(url) { mutableIntStateOf(0) }
    val attachmentScope = rememberCoroutineScope()
    var launchingAttachment by remember { mutableStateOf(false) }
    var attachmentError by remember { mutableStateOf<String?>(null) }
    var modifyingPhoto by remember(conversation) { mutableStateOf<Pair<LumoAttachment, Int>?>(null) }
    var latestAttachmentTarget by rememberSaveable { mutableStateOf<String?>(null) }
    val retainedAttachments by ChatAttachmentOperations.state.collectAsState()
    // A previous recipient may still be unwinding provider IO; only its error belongs in this composer.
    val retainedAttachment = retainedAttachments[url] ?: latestAttachmentTarget?.let(retainedAttachments::get)?.copy(busy = false)
    val attachmentBusy = launchingAttachment || retainedAttachment?.busy == true
    modifyingPhoto?.let { (photo, index) ->
        ImageModificationDialog(photo.name, enabled = conversation != null && !conversation.busy && !attachmentBusy && !conversation.ghost,
            onDismiss = { modifyingPhoto = null }, onSend = { instructions ->
                modifyingPhoto = null
                attachmentScope.launch {
                    try {
                        if (conversation?.modifyPhoto(photo, index, instructions) != true) attachmentError = "That photo could not be selected. Try again from the current chat."
                    } catch (cancelled: CancellationException) { throw cancelled }
                    catch (failure: Exception) { attachmentError = failure.message ?: "The photo edit could not be prepared." }
                }
            })
    }
    var cameraOutput by rememberSaveable { mutableStateOf<String?>(null) }
    var cameraTarget by rememberSaveable { mutableStateOf<String?>(null) }
    var cameraGuard by rememberSaveable { mutableStateOf<String?>(null) }
    var pickerGuard by rememberSaveable { mutableStateOf<String?>(null) }
    var pickerTarget by rememberSaveable { mutableStateOf<String?>(null) }
    var photoPickerGuard by rememberSaveable { mutableStateOf<String?>(null) }
    var photoPickerTarget by rememberSaveable { mutableStateOf<String?>(null) }
    fun finishAttachmentTarget(target: String?) {
        if (home && target != null) attachmentScope.launch {
            snapshotFlow { LumoSupport.homeLoading }.first { !it }
            LumoSupport.finishHomeAttachment(context, target)
        }
    }
    fun receivePickedAttachment(uri: Uri?, target: String?) {
        if (uri != null) {
            latestAttachmentTarget = target; attachmentError = null
            if (target == null) attachmentError = "That conversation is no longer available. Choose the attachment again."
            ChatAttachmentOperations.start(context, target, home, uri, camera = false)
        } else finishAttachmentTarget(target)
    }
    val picker = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        ExternalActivityGuard.finish(context, pickerGuard); pickerGuard = null
        val target = pickerTarget; pickerTarget = null
        receivePickedAttachment(uri, target)
    }
    val photoPicker = rememberLauncherForActivityResult(ActivityResultContracts.PickVisualMedia()) { uri ->
        ExternalActivityGuard.finish(context, photoPickerGuard); photoPickerGuard = null
        val target = photoPickerTarget; photoPickerTarget = null
        receivePickedAttachment(uri, target)
    }
    val camera = rememberLauncherForActivityResult(ActivityResultContracts.TakePicture()) { captured ->
        ExternalActivityGuard.finish(context, cameraGuard); cameraGuard = null
        val uri = AssistantCamera.restore(context, cameraOutput)
        val target = cameraTarget
        cameraOutput = null; cameraTarget = null
        if (uri != null) {
            if (!captured) { AssistantCamera.delete(context, uri); finishAttachmentTarget(target) }
            else {
                latestAttachmentTarget = target; attachmentError = null
                if (target == null) attachmentError = "That conversation is no longer available. Take the photo again."
                ChatAttachmentOperations.start(context, target, home, uri, camera = true)
            }
        } else {
            if (captured) attachmentError = "This camera photo is no longer available. Take another photo."
            finishAttachmentTarget(target)
        }
    }
    fun pickAttachment(photo: Boolean) {
        attachMenu = false; focus.clearFocus(); keyboard?.hide(); attachmentError = null
        latestAttachmentTarget = url; ChatAttachmentOperations.clearError(url)
        attachmentScope.launch {
            launchingAttachment = true
            try {
                if (home) LumoSupport.prepareHomeAttachment(context, url)
                if (photo) {
                    photoPickerTarget = url
                    photoPickerGuard = ExternalActivityGuard.begin(context)
                    photoPicker.launch(PickVisualMediaRequest(ActivityResultContracts.PickVisualMedia.ImageOnly))
                } else {
                    pickerTarget = url
                    pickerGuard = ExternalActivityGuard.begin(context)
                    picker.launch(LumoAttachments.fileTypes)
                }
            } catch (cancelled: CancellationException) { throw cancelled }
            catch (failure: Exception) {
                if (photo) {
                    ExternalActivityGuard.finish(context, photoPickerGuard); photoPickerGuard = null; photoPickerTarget = null
                } else {
                    ExternalActivityGuard.finish(context, pickerGuard); pickerGuard = null; pickerTarget = null
                }
                finishAttachmentTarget(url)
                attachmentError = failure.message ?: if (photo) "The photo picker couldn't open. Try again." else "The file picker couldn't open. Try again."
            } finally { launchingAttachment = false }
        }
    }
    fun takePhoto() {
        attachMenu = false; focus.clearFocus(); keyboard?.hide(); attachmentError = null
        latestAttachmentTarget = url; ChatAttachmentOperations.clearError(url)
        attachmentScope.launch {
            launchingAttachment = true
            try {
                if (home) LumoSupport.prepareHomeAttachment(context, url)
                val uri = AssistantCamera.create(context, transient = conversation?.ghost == true)
                conversation?.trackGhostCamera(uri)
                cameraOutput = uri.toString(); cameraTarget = url
                cameraGuard = ExternalActivityGuard.begin(context)
                camera.launch(uri)
            } catch (cancelled: CancellationException) { throw cancelled }
            catch (failure: Exception) {
                ExternalActivityGuard.finish(context, cameraGuard); cameraGuard = null
                AssistantCamera.restore(context, cameraOutput)?.let { AssistantCamera.delete(context, it) }
                cameraOutput = null; cameraTarget = null
                finishAttachmentTarget(url)
                attachmentError = failure.message ?: "No camera is available. Choose an existing photo instead."
            } finally { launchingAttachment = false }
        }
    }
    val pendingCamera by HomeLauncherActions.pendingCamera.collectAsState()
    val hostState by androidx.lifecycle.compose.LocalLifecycleOwner.current.lifecycle.currentStateFlow.collectAsState()
    LaunchedEffect(home, url, pendingCamera, hostState, LumoSupport.homeLoading) {
        if (home && pendingCamera != null && !LumoSupport.homeLoading &&
            hostState.isAtLeast(androidx.lifecycle.Lifecycle.State.RESUMED) && HomeLauncherActions.consumePendingCamera(url)) takePhoto()
    }
    if (conversation == null) {
        Box(modifier, contentAlignment = Alignment.Center) {
            if (url == LumoSupport.PENDING_ARCHIVE_URL) Column(Modifier.padding(24.dp), horizontalAlignment = Alignment.CenterHorizontally) {
                Text(LumoSupport.pendingArchiveError() ?: if (LumoSupport.hasPendingArchives()) "Saving your previous screen chat. New chats will be available once it is saved."
                    else "Your previous chat is saved. Select the image or text again to start a new chat.", color = text)
                if (LumoSupport.hasPendingArchives()) TextButton(onClick = { LumoSupport.retryPendingArchives() }) { Text("Retry saving") }
            } else Text("Select an image or text to start a Lumo chat.", color = text)
        }
        return
    }
    // A real mounted pane, not Activity state alone, authorizes optional GPU exploration.
    // Hidden Home pager pages and retained CTS panes must explicitly opt out.
    val automaticLifecycle = androidx.lifecycle.compose.LocalLifecycleOwner.current.lifecycle
    val automaticWindow = androidx.compose.ui.platform.LocalWindowInfo.current
    val automaticView = androidx.compose.ui.platform.LocalView.current
    val automaticVisibleNow by rememberUpdatedState<() -> Boolean>({
        automaticVulkanVisible && automaticLifecycle.currentState == androidx.lifecycle.Lifecycle.State.RESUMED &&
            automaticWindow.isWindowFocused && submissionEnabled && !conversation.ghost && !ghostTransitionPending &&
            conversationOverride == null && LumoSupport.conversation(url) === conversation &&
            (!home || !LumoSupport.homeLoading)
    })
    val automaticVisible = automaticVisibleNow()
    val automaticMount = remember(conversation, automaticLifecycle) {
        java.util.concurrent.atomic.AtomicReference<AutomaticVulkanUiRegistration.Mount?>(null)
    }
    var automaticResumeEpoch by remember(conversation, automaticLifecycle) { mutableLongStateOf(0L) }
    DisposableEffect(conversation, automaticLifecycle, automaticView) {
        val observer = androidx.lifecycle.LifecycleEventObserver { _, event ->
            if (event == androidx.lifecycle.Lifecycle.Event.ON_RESUME) automaticResumeEpoch++
            if (event == androidx.lifecycle.Lifecycle.Event.ON_PAUSE || event == androidx.lifecycle.Lifecycle.Event.ON_STOP ||
                event == androidx.lifecycle.Lifecycle.Event.ON_DESTROY) automaticMount.getAndSet(null)?.close()
        }
        val viewObserver = automaticView.viewTreeObserver
        val focusObserver = android.view.ViewTreeObserver.OnWindowFocusChangeListener { focused ->
            if (!focused) automaticMount.getAndSet(null)?.close() else automaticResumeEpoch++
        }
        automaticLifecycle.addObserver(observer)
        viewObserver.addOnWindowFocusChangeListener(focusObserver)
        onDispose {
            automaticLifecycle.removeObserver(observer)
            if (viewObserver.isAlive) viewObserver.removeOnWindowFocusChangeListener(focusObserver)
            automaticMount.getAndSet(null)?.close()
        }
    }
    DisposableEffect(conversation, automaticLifecycle, automaticVisible, automaticResumeEpoch) {
        val mount = if (automaticVisible) conversation.mountAutomaticVulkanUi { automaticVisibleNow() } else null
        automaticMount.set(mount)
        onDispose { automaticMount.compareAndSet(mount, null); mount?.close() }
    }
    val queuedSubmitOwner = remember(conversation, onSubmit) { Any() }
    DisposableEffect(conversation, onSubmit) {
        if (onSubmit != null) conversation.bindQueuedSubmit(queuedSubmitOwner, onSubmit)
        onDispose { conversation.unbindQueuedSubmit(queuedSubmitOwner) }
    }
    if (conversation.queuedMessageEditId != null) AlertDialog(
        onDismissRequest = { conversation.cancelQueuedMessageEdit() },
        title = { Text("Edit queued message") },
        text = { Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
            OutlinedTextField(conversation.queuedMessageEditText, conversation::updateQueuedMessageEdit,
                modifier = Modifier.fillMaxWidth().testTag("chat-queued-edit-text"), maxLines = 8)
            Text("This message stays queued while you edit it.", style = MaterialTheme.typography.bodySmall)
            (conversation.queueEditNotice ?: conversation.queueNotice)?.let { Text(it, color = MaterialTheme.colorScheme.error) }
        } },
        confirmButton = { TextButton(onClick = { conversation.saveQueuedMessageEdit() },
            modifier = Modifier.testTag("chat-queued-edit-save")) { Text("Save") } },
        dismissButton = { TextButton(onClick = { conversation.cancelQueuedMessageEdit() },
            modifier = Modifier.testTag("chat-queued-edit-cancel")) { Text("Cancel") } })
    var taskPlanEpoch by remember(conversation) { mutableLongStateOf(0L) }
    val taskPlanRevision = conversation.taskPlanRevision
    LaunchedEffect(conversation, hostState) {
        if (hostState == androidx.lifecycle.Lifecycle.State.RESUMED) taskPlanEpoch = android.os.SystemClock.elapsedRealtimeNanos()
        else conversation.taskPlanBackground()
    }
    LaunchedEffect(conversation, taskPlanRevision, conversation.busy, hostState, taskPlanEpoch) {
        if (hostState == androidx.lifecycle.Lifecycle.State.RESUMED && taskPlanEpoch > 0) {
            withFrameNanos { }
            conversation.taskPlanForeground(HomeClockActions.activity(context), taskPlanEpoch)
        }
    }
    var draft by conversation::draft
    val draftSelection = conversation.draftSelection.clamped(draft.length)
    var composerValue by remember(conversation) {
        mutableStateOf(TextFieldValue(draft, TextRange(draftSelection.start, draftSelection.end)))
    }
    // An external draft replacement invalidates composition; ordinary IME edits retain it locally.
    val editorValue = if (composerValue.text == draft && composerValue.selection.start == draftSelection.start &&
        composerValue.selection.end == draftSelection.end) composerValue
        else TextFieldValue(draft, TextRange(draftSelection.start, draftSelection.end))
    SideEffect { if (composerValue != editorValue) composerValue = editorValue }
    val editingMessageId = conversation.editingMessageId
    val voiceScope = rememberCoroutineScope()
    // CTS explicitly opts into the same foreground voice session as Home. The
    // summoned assistant keeps its own controller and never creates a second one.
    val voice = if (home || enableChatVoice) remember(conversation) {
        ChatVoiceController(context, conversation, voiceScope, send = { spoken, decision ->
            conversation.send(spoken, explicitOnline = false, onMediaDecision = decision,
                phoneActionHost = HomeClockActions.activity(context))
        })
    } else null
    val permissionVoice = remember { mutableStateOf<Pair<ChatVoiceController, Long>?>(null) }
    val voicePermission = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) { granted ->
        permissionVoice.value?.let { (owner, request) -> owner.permissionResult(request, granted) }
        permissionVoice.value = null
    }
    fun requestVoice(start: Boolean = false) {
        val owner = voice ?: return
        focus.clearFocus(); keyboard?.hide()
        val request = if (start) owner.start() else owner.toggle()
        if (request != null) {
            if (permissionVoice.value != null) { owner.permissionResult(request, false); return }
            permissionVoice.value = owner to request
            try { voicePermission.launch(android.Manifest.permission.RECORD_AUDIO) }
            catch (_: IllegalStateException) { permissionVoice.value = null; owner.permissionResult(request, false) }
        }
    }
    val voiceLifecycle = androidx.lifecycle.compose.LocalLifecycleOwner.current.lifecycle
    val voiceReady by rememberUpdatedState(submissionEnabled && !attachmentBusy && (!home || !LumoSupport.homeLoading) && editingMessageId == null)
    val voiceForeground by rememberUpdatedState(voiceActive && hostState == androidx.lifecycle.Lifecycle.State.RESUMED)
    DisposableEffect(voice, voiceLifecycle) {
        val observer = androidx.lifecycle.LifecycleEventObserver { _, event ->
            if (event == androidx.lifecycle.Lifecycle.Event.ON_PAUSE) voice?.pause(keepPermissionRequest = true)
        }
        voiceLifecycle.addObserver(observer)
        onDispose { voiceLifecycle.removeObserver(observer); voice?.close() }
    }
    LaunchedEffect(voice, voiceActive, editingMessageId) {
        if (!voiceActive || editingMessageId != null) voice?.pause()
    }
    LaunchedEffect(voice) {
        if (voice != null) snapshotFlow {
            listOf(voiceReady, voiceForeground, voice.visible, voice.revision, voice.dictation.listening,
                voice.dictation.revision, voice.dictation.retryAllowed, voice.microphone.enabled,
                voice.microphone.muted, voice.microphone.holding, voice.speaking, voice.preparingSpeech,
                conversation.busy, conversation.mediaConsentPending, conversation.error, conversation.completedReplyId,
                conversation.messages.toList())
        }.collect { voice.advance(voiceReady, voiceForeground) }
    }
    var voiceOptions by remember(conversation) { mutableStateOf(false) }
    if (voiceOptions) AssistantVoiceOptionsDialog { voiceOptions = false }
    val editComposerFocus = remember(conversation) { FocusRequester() }
    var composerFocused by remember(conversation) { mutableStateOf(false) }
    var composerPlaced by remember(conversation) { mutableStateOf(false) }
    LaunchedEffect(conversation, restoreComposerKeyboard, hostState, composerPlaced) {
        val request = restoreComposerKeyboard ?: return@LaunchedEffect
        if (hostState != androidx.lifecycle.Lifecycle.State.RESUMED || !composerPlaced) return@LaunchedEffect
        // Only the exact attached fresh editor receives this one-use intent.
        // A detached/not-yet-focusable node cannot throw out of this effect.
        repeat(3) {
            if (runCatching { editComposerFocus.requestFocus(FocusDirection.Enter) }.getOrDefault(false)) {
                keyboard?.show()
                onComposerKeyboardRestored?.invoke(request)
                return@LaunchedEffect
            }
            withFrameNanos { }
        }
    }
    LaunchedEffect(conversation, editingMessageId) {
        if (editingMessageId != null) {
            withFrameNanos { }
            editComposerFocus.requestFocus()
            keyboard?.show()
        }
    }
    // Restored history stays still; only messages arriving in this visible session enter.
    val existingMessages = remember(conversation) { conversation.messages.map { it.id }.toSet() }
    // Build 60: a menu-started model load would be interrupted and restarted by a Send; wait for it instead.
    val localPreparation by LocalVisionRuntime.preparation.collectAsState()
    val localLoading by LocalVisionRuntime.loadingAndWarming.collectAsState()
    val preparationBlocksSend = LocalModelPreparationText.blocksSend(localPreparation, conversation.provider == ChatProvider.LOCAL)
    fun sendDraft() {
        if (!submissionEnabled || (!conversation.busy && preparationBlocksSend) || home && LumoSupport.homeLoading || attachmentBusy ||
            (draft.isBlank() && conversation.stagedAttachments.isEmpty() && conversation.queuedMessages.isEmpty())) return
        if (conversation.busy) { if (conversation.queueMessage(draft)) draft = ""; return }
        if (conversation.queuedMessages.isNotEmpty()) {
            voice?.beforeTypedSend(); conversation.sendQueued(phoneActionHost = HomeClockActions.activity(context)); return
        }
        val value = draft
        if (conversation.editingMessageId != null) {
            // Editing is an explicit resend of this conversation. Assistant's
            // ordinary onSubmit callback must not reclassify the copied old turn.
            conversation.resendEditedMessage(value, HomeClockActions.activity(context))
            return
        }
        voice?.beforeTypedSend()
        draft = ""
        if (!(onSubmit?.invoke(value) ?: conversation.send(value, explicitOnline = true, phoneActionHost = HomeClockActions.activity(context)))) draft = value
    }
    LaunchedEffect(conversation) { LumoSupport.recordVisibleChat(context, url); conversation.start() }
    var previousAutoFollow by remember(scroll, conversation) { mutableStateOf(replyAutoFollow.value) }
    LaunchedEffect(scroll, conversation, replyAutoFollow.value) {
        val wasEnabled = previousAutoFollow
        previousAutoFollow = replyAutoFollow.value
        if (wasEnabled && !replyAutoFollow.value) {
            manualScrollGeneration++
            cancelQueuedFollow(cancelSentTurn = false)
        }
    }
    LaunchedEffect(scroll, conversation) {
        var observedCompletion = conversation.completedReplyId
        fun observation() = ChatTailObservation(scroll.layoutInfo, initialScrollDone, tailFollowing,
            providerMenu || composerMenuVisible, conversation.searchJumpMessageId != null,
            scroll.isScrollInProgress || transcriptPointerDown, conversation.visibleRows.size + if (conversation.busy) 1 else 0,
            conversation.busy, conversation.completedReplyId, scroll.canScrollForward,
            replyAutoFollow.value, conversation.sentMessageRevision)
        fun target(value: ChatTailObservation) = ChatScrollMechanics.target(value.initialized,
            value.following, value.menuOpen, value.searching, value.scrolling, value.itemCount,
            value.busy, value.completion != observedCompletion, value.canScrollForward,
            autoFollow = value.autoFollow, sentMessage = sentTurn.pending(value.sentRevision))
        snapshotFlow { observation() }.collect { value ->
            if (value.autoFollow) sentTurn.consume(value.sentRevision)
            if (!value.following) observedCompletion = value.completion
            if (target(value) == null) return@collect
            val touchGeneration = manualScrollGeneration
            // Pager can first compose during measure. Recheck the live interaction state
            // after a frame, then request the measured tail of the next layout.
            withFrameNanos { }
            val current = observation()
            val destination = target(current) ?: return@collect
            if (manualScrollGeneration != touchGeneration) {
                sentTurn.consume(current.sentRevision)
                return@collect
            }
            initialScrollDone = true
            requestChatScroll(destination.index, destination.offset)
            sentTurn.consume(current.sentRevision)
            observedCompletion = current.completion
        }
    }
    LaunchedEffect(conversation, conversation.searchJumpMessageId) {
        val id = conversation.searchJumpMessageId ?: return@LaunchedEffect
        val index = conversation.messages.indexOfFirst { it.id == id }
        if (index >= 0) {
            tailFollowing = false
            manualScrollGeneration++
            cancelQueuedFollow()
            withFrameNanos { }
            requestChatScroll(index)
            highlightedMessageId = id
        }
        conversation.searchJumpHandled(id)
    }
    if (findInChat) FindInChatDialog(conversation.messages.toList(), onJump = { id ->
        findInChat = false; focus.clearFocus(); keyboard?.hide(); conversation.jumpToSearchMessage(id)
    }, onDismiss = { findInChat = false })
    fun jumpToBottom() {
        val touchGeneration = manualScrollGeneration
        attachmentScope.launch {
            withFrameNanos { }
            val count = conversation.visibleRows.size + if (conversation.busy) 1 else 0
            if (count > 0 && manualScrollGeneration == touchGeneration && !providerMenu && !composerMenuVisible) {
                tailFollowing = true
                requestChatScroll(count - 1, Int.MAX_VALUE)
            }
        }
    }
    LaunchedEffect(conversation, conversation.visualDocument?.requestOwner) {
        if (conversation.visualDocument == null) return@LaunchedEffect
        focus.clearFocus(); keyboard?.hide()
        // Inline document growth uses the same measured tail policy as text.
        // No independent scroll animation can keep moving behind an open picker.
    }
    // HomeApp owns its IME inset and supplies its unoccluded window-size rule.
    // Screen/overlay chats retain their existing independent inset handling.
    val chatInsets = if (home && homeLayoutCompact != null) Modifier else Modifier.imePadding()
    BoxWithConstraints(modifier.then(chatInsets).onSizeChanged { panelHeight = it.height }, contentAlignment = Alignment.TopCenter) {
        if (hostBraveWebsite) BraveWebsiteHost(conversation.braveWebsite, Modifier.fillMaxSize())
        val googleManualReview = conversation.provider == ChatProvider.GOOGLE && conversation.googleWebsite.pending?.manualWebsite == true
        if (conversation.provider == ChatProvider.GOOGLE) GoogleWebsiteHost(conversation.googleWebsite, Modifier.fillMaxSize())
        if (hostBraveWebsite && conversation.provider == ChatProvider.DUCK) DuckAiWebsiteHost(conversation.duckWebsite, Modifier.fillMaxSize())
        BraveImagesHost(conversation.braveImages, Modifier.fillMaxSize())
        val compact = if (home) homeLayoutCompact ?: (maxHeight < 360.dp) else maxHeight < 360.dp
        val topContentPadding = if (home) homeTopContentPadding.coerceAtLeast(0.dp) else 0.dp
        val topFade = rememberChatTopFade()
        val showAssistantHeader = maxHeight >= 200.dp || home && keepHomeHeader
        val editorHeightLimit = composerEditorHeightLimit(maxHeight, compact,
            with(LocalDensity.current) { MaterialTheme.typography.bodyLarge.lineHeight.toDp() },
            composerHeader != null || home && showAssistantHeader)
        val errorHeight = (maxHeight * .25f).coerceAtMost(180.dp)
        val documentHeight = (if (transcriptHeight > 0) with(LocalDensity.current) { transcriptHeight.toDp() }
            else maxHeight) - 40.dp
        ChatComposerOverlayLayout(
            owner = conversation,
            modifier = Modifier.then(if (googleManualReview) Modifier.clearAndSetSemantics { } else Modifier)
                .widthIn(max = 800.dp).fillMaxSize().padding(horizontal = if (home) 20.dp else 12.dp)
                .padding(top = if (home) 0.dp else if (compact) 2.dp else 8.dp,
                    bottom = if (compact) 2.dp else 8.dp),
            gap = if (compact) 4.dp else 10.dp,
            hasModelHeader = composerHeader != null || home && showAssistantHeader,
            onMenuVisibilityChanged = reportComposerMenu,
            content = {
                Column(Modifier.fillMaxSize(), verticalArrangement = Arrangement.spacedBy(if (compact) 4.dp else 10.dp)) {
            BraveWebsiteControls(conversation.braveWebsite,
                fillDraft = { value -> if (!conversation.busy) draft = value },
                canUseProposal = { proposal -> !conversation.busy && BraveNativeToolReview.supported(context, proposal,
                    conversation.stagedAttachments.toList().ifEmpty { conversation.messages.asReversed().firstNotNullOfOrNull { it.attachments.takeIf(List<LumoAttachment>::isNotEmpty) }.orEmpty() }) })
            if (!home && composerHeader == null && conversation.messages.isNotEmpty()) TextButton(onClick = { findInChat = true }, modifier = Modifier.testTag("find-in-chat")) {
                Icon(Icons.Default.Search, null, Modifier.size(18.dp)); Spacer(Modifier.width(6.dp)); Text("Find in chat")
            }
            searchActionError?.let { Text(it, color = MaterialTheme.colorScheme.error, style = MaterialTheme.typography.bodySmall) }
            if (home && LumoSupport.homeLoading && !ghostTransitionPending) {
                Box(Modifier.weight(1f).fillMaxWidth().padding(top = topContentPadding), contentAlignment = Alignment.Center) {
                    Column(horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.spacedBy(12.dp)) {
                        CircularProgressIndicator(Modifier.size(28.dp))
                        Text("Opening your conversation…", color = text, style = MaterialTheme.typography.bodyMedium)
                    }
                }
            } else if (home && conversation.messages.isEmpty() && !conversation.busy) {
                LumoWelcome(Modifier.weight(1f).fillMaxWidth().padding(top = topContentPadding), text, conversation.provider,
                    onExplain = { draft = "Help me understand " },
                    onTranslate = { draft = "Translate this to English: " },
                    onPdfTools = { conversation.showPdfCapabilities() },
                    onOpenSnapshots = onOpenSnapshots, compactLayout = homeLayoutCompact, ghost = conversation.ghost)
            } else {
                LazyColumn(
                    Modifier.weight(1f).fillMaxWidth().then(if (home) Modifier.chatTopFade(topFade) else Modifier)
                        .onSizeChanged { transcriptHeight = it.height }
                        .testTag("chat-messages").nestedScroll(jumpScroll).pointerInput(url) {
                        awaitPointerEventScope {
                            try {
                                while (true) {
                                    val event = awaitPointerEvent(PointerEventPass.Initial)
                                    if (event.changes.any { it.changedToDownIgnoreConsumed() }) {
                                        manualScrollGeneration++
                                        cancelQueuedFollow()
                                    }
                                    // A hold/tap suspends following without detaching. It also
                                    // prevents another request between down and the first drag.
                                    transcriptPointerDown = event.changes.any { it.pressed }
                                }
                            } finally { transcriptPointerDown = false }
                        }
                    },
                    state = scroll, verticalArrangement = Arrangement.spacedBy(8.dp),
                    // This is list content, so older rows can scroll behind the
                    // floating home controls without clipping below New chat.
                    contentPadding = PaddingValues(top = topContentPadding, bottom = 6.dp)
                ) {
                    items(conversation.visibleRows, key = { it.message.id }) { row ->
                        val message = row.message
                        LumoMessageBubble(message.role == "user", outline,
                            tag = "chat-message-${message.id}", timestamp = message.createdAt,
                            modifier=Modifier.interfaceEntrance(message.id,enabled=message.id !in existingMessages)
                                .then(if (highlightedMessageId == message.id) Modifier.border(2.dp, MaterialTheme.colorScheme.primary, shape) else Modifier)) {
                            if (message.role == "user") Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                                Text("You", Modifier.weight(1f), color = MaterialTheme.colorScheme.primary, style = MaterialTheme.typography.labelMedium)
                                if (message.taskPlanTaskId == null && (!message.displayText.isNullOrBlank() || message.attachments.isNotEmpty())) IconButton(
                                    enabled = !attachmentBusy && (!home || !LumoSupport.homeLoading),
                                    modifier = Modifier.size(36.dp).testTag("chat-edit-${message.id}"),
                                    onClick = { attachMenu = false; conversation.beginMessageEdit(row.ownerId) }) {
                                    Icon(Icons.Default.Edit, "Edit message", Modifier.size(18.dp), tint = text)
                                }
                            }
                            else {
                                val tools = remember(message.tools, message.attachments) {
                                    // Older map replies predate saved tool labels; retain their Maps attribution too.
                                    message.tools.filterNot { it == AssistantPdfVisualTools.CATALOG_MARKER } + if (message.attachments.any {
                                        com.plasticbuild.ripple.maps.AssistantPlaceLookup.places(it).isNotEmpty()
                                    }) listOf("Maps") else emptyList()
                                }
                                LumoSenderLabel(message.replySource?.label ?: ReplySource.UNKNOWN_LABEL, tools)
                                if (showLocalModel && message.id == conversation.completedReplyId)
                                    com.plasticbuild.ripple.ui.LocalComputeActivity(conversation.computeSamples, text)
                            }
                            message.attachments.forEach { attachment ->
                                if (message.role == "assistant" && OnlineEvidenceCard.isCard(attachment)) OnlineEvidenceCardView(attachment, text, ::openLink)
                                else if (message.role == "assistant" && VisualAppearanceCard.read(attachment) != null) VisualAppearanceCarousel(attachment, text,
                                    !conversation.busy, { source -> conversation.retryImageSource(message.id, attachment, source) }, ::openLink)
                                else if(attachment.pdf != null) LocalPdfAttachmentCard(attachment,text,conversation)
                                else {
                                if(attachment.document != null) LocalDocumentAttachmentCard(attachment,text,conversation)
                                val objectCard = if (message.role == "assistant") ObjectDetectionRequest.card(attachment) else null
                                val places = if(message.role == "assistant") com.plasticbuild.ripple.maps.AssistantPlaceLookup.places(attachment) else emptyList()
                                if (objectCard != null) ObjectDetectionCardView(objectCard, ObjectDetectionRequest.sourceImage(objectCard, conversation.messages), text)
                                else if(places.isNotEmpty()) com.plasticbuild.ripple.maps.ChatPlaceMap(places,
                                    deviceLocation = attachment.name == com.plasticbuild.ripple.maps.AssistantPlaceLookup.DEVICE_LOCATION_ATTACHMENT)
                                else
                                if (attachment.images.isEmpty() && attachment.document == null) {
                                    Row(Modifier.padding(top = 8.dp), verticalAlignment = Alignment.CenterVertically) {
                                        Icon(Icons.Default.InsertDriveFile, null, tint = text)
                                        Spacer(Modifier.width(8.dp))
                                        Text(attachment.name, color = text)
                                    }
                                } else attachment.images.forEachIndexed { index, image ->
                                    image.preview?.let { preview ->
                                        Image(preview.asImageBitmap(), if (attachment.images.size > 1) attachment.name + ", page " + (index + 1) else attachment.name,
                                            Modifier.padding(top = 8.dp).sizeIn(maxWidth = 220.dp, maxHeight = 160.dp).clip(RoundedCornerShape(16.dp)), contentScale = ContentScale.Fit)
                                    } ?: Text("Saved photo · preview unavailable", Modifier.padding(top = 8.dp), color = text, style = MaterialTheme.typography.bodySmall)
                                    if (attachment.pdf == null) TextButton(onClick = { modifyingPhoto = attachment to index },
                                        enabled = !conversation.busy && !attachmentBusy && !conversation.ghost,
                                        modifier = Modifier.testTag("modify-image-${message.id}-$index")) { Text("Modify with Lumo", color = text) }
                                }
                                }
                            }
                            if (message.role == "assistant" && conversation.canDescribeCrop(message.id)) {
                                TextButton(onClick = { conversation.describeCropForLumo(message.id) },
                                    enabled = !attachmentBusy) { Text("Send local description to Lumo", color = text) }
                            }
                            message.taskPlan?.let { plan ->
                                LocalTaskPlanControls(plan, { id -> conversation.messages.firstOrNull { it.id == id }?.text },
                                    onContinue = { conversation.continueTaskPlan(plan.id, HomeClockActions.activity(context)) },
                                    onSelectReply = { planId, taskId -> conversation.selectTaskPlanReply(planId, taskId) },
                                    onRetry = { planId, taskId -> conversation.retryTaskPlanTask(planId, taskId) },
                                    onSkip = { planId, taskId -> conversation.skipTaskPlanTask(planId, taskId) },
                                    onCancelRemaining = { conversation.cancelTaskPlan(plan.id) })
                            }
                            message.displayText?.takeIf { it.isNotBlank() }?.let { value ->
                                Spacer(Modifier.height(4.dp))
                                SelectionContainer { LinkedLumoText(value, text, ::openLink) }
                                if (message.role == "assistant") ReplyActions(value, text, conversation.ghost)
                            }
                            if (message.role == "assistant" && AssistantPdfVisualTools.CATALOG_MARKER in message.tools) {
                                InlineDocumentToolPicker(text) { command -> draft = command }
                            }
                            conversation.chatSearchRecommendations[message.id]?.let { recommendation ->
                                recommendation.matches.forEach { match ->
                                    ChatSearchResultCard(match, enabled = !conversation.busy && !LumoSupport.homeLoading,
                                        onJump = {
                                            if (match.summary.workspaceId == conversation.workspaceId && WorkspaceStore.isSelected(WorkspaceStore.bound(context, conversation.workspaceId))) {
                                                LumoSupport.openHomeChat(context, match.summary.id, messageId = match.messageId)
                                                if (!home) context.startActivity(com.plasticbuild.ripple.MainActivity.homeIntent(context))
                                            }
                                        }, onUseContext = {
                                            attachmentScope.launch {
                                                searchActionError = if (conversation.stageChatSearchContext(match.summary.id, recommendation.query)) null
                                                    else "That chat couldn't be attached. Check it is still available, then try again."
                                            }
                                        })
                                }
                            }
                            if (message.role == "assistant" && ChatSearch.NAME in message.tools && message.id !in conversation.chatSearchRecommendations) {
                                val previousQuery = conversation.messages.takeWhile { it.id != message.id }.lastOrNull { it.role == "user" }
                                    ?.displayText?.takeIf(ChatSearch::isHistoryRequest)
                                if (previousQuery != null) TextButton(enabled = !conversation.busy,
                                    onClick = { conversation.send(previousQuery, phoneActionHost = HomeClockActions.activity(context)) }) { Text("Find those chats again") }
                            }
                        }
                    }
                    if (conversation.busy) item(key = "lumo-response") {
                        val documentEvent = conversation.messages.lastOrNull()?.request?.events
                            ?.lastOrNull { it.name == AssistantPdfTools.NAME || it.name == LocalPdfTool.NAME }
                            ?.takeIf { it.phase == ToolPhase.STARTED }
                        val visual = conversation.visualDocument
                        LumoMessageBubble(false, outline, tag = "chat-response", timestamp = conversation.streamingCreatedAt,
                            modifier=Modifier.interfaceEntrance("response-${conversation.submitted}"),
                            fillAvailableWidth = enhancedThinking,
                            fullWidthContent = visual != null || documentEvent != null && conversation.streaming.isEmpty()) {
                            LumoSenderLabel(conversation.streamingReplySource?.label ?: ReplySource.UNKNOWN_LABEL,
                                conversation.streamingTools + listOfNotNull(documentEvent?.name))
                            val progress = if (conversation.preparing) "Preparing attachment" else conversation.progressMessage
                            Spacer(Modifier.height(4.dp))
                            LocalModelActivity(conversation.localModelExecution, showLocalModel, conversation.busy,
                                conversation.preparing, conversation.messages.lastOrNull()?.takeIf { it.role == "user" }?.request?.phase,
                                conversation.provider.isLocal, text)
                            if (showLocalModel) com.plasticbuild.ripple.ui.LocalComputeActivity(conversation.computeSamples, text)
                            if (enhancedThinking && visual == null) {
                                val request = conversation.messages.lastOrNull()?.takeIf {
                                    !conversation.preparing && it.role == "user"
                                }?.request?.takeIf { it.phase == RequestPhase.RUNNING }
                                EnhancedThinkingActivity(
                                    if (request == null) emptyList() else conversation.progressActivity,
                                    request?.events.orEmpty(), text, preparing = conversation.preparing)
                                Spacer(Modifier.height(4.dp))
                            }
                            if (visual != null) {
                                InlineDocumentEditor(visual, text, documentHeight) { conversation.stop() }
                            } else if (documentEvent != null && conversation.streaming.isEmpty()) {
                                InlineDocumentProgress(progress, text) { conversation.stop() }
                            } else {
                                if (!enhancedThinking) {
                                    progress?.let { Text(it, Modifier.semantics { liveRegion = LiveRegionMode.Polite },
                                        color = text.copy(alpha = 0.76f), style = MaterialTheme.typography.labelSmall) }
                                    if (conversation.streaming.isEmpty()) LinearProgressIndicator(Modifier.fillMaxWidth())
                                }
                                if (conversation.streaming.isNotEmpty()) SelectionContainer { LinkedLumoText(conversation.streaming, text, ::openLink) }
                                // Build 60: display-only; never saved, stopped into the chat, or transferred.
                                else if (conversation.recoveryPreview.isNotEmpty()) Column(Modifier.testTag("chat-recovery-preview")) {
                                    Text("From the on-device answer before it stopped. An online helper is finishing; this is not saved.",
                                        color = text.copy(alpha = 0.76f), style = MaterialTheme.typography.labelSmall)
                                    SelectionContainer { LinkedLumoText(conversation.recoveryPreview, text.copy(alpha = 0.86f), ::openLink) }
                                }
                            }
                        }
                    }
                }
            }
            if (retryNotice != null || LumoSupport.storageError(url) != null) Column(
                Modifier.fillMaxWidth().heightIn(max = errorHeight).verticalScroll(rememberScrollState()),
                verticalArrangement = Arrangement.spacedBy(4.dp)
            ) {
            retryNotice?.let { error ->
                Row(Modifier.fillMaxWidth().chatMaterial(shape, gradient, outline, bordered = false).padding(start = 14.dp, end = 6.dp), verticalAlignment = Alignment.CenterVertically) {
                    Text(error, Modifier.weight(1f).padding(vertical = 12.dp), color = text, style = MaterialTheme.typography.bodyMedium)
                    TextButton(onClick = { conversation.retry(explicitOnline = true) }) { Text(conversation.retryLabel) }
                }
            }
            LumoSupport.storageError(url)?.let { failure ->
                Row(Modifier.fillMaxWidth().chatMaterial(shape, gradient, outline, bordered = false).padding(start = 14.dp, end = 6.dp), verticalAlignment = Alignment.CenterVertically) {
                    Text(failure, Modifier.weight(1f).padding(vertical = 10.dp), color = text, style = MaterialTheme.typography.bodySmall)
                    TextButton(onClick = { LumoSupport.retryStorage(context, url) }) { Text("Retry") }
                }
            }
            }
            // Only the current submitted turn owns its failure; a new draft has its own advice.
            val submittedRequest = if (draft.isBlank()) conversation.messages.lastOrNull()
                ?.takeIf { it.role == "user" }?.request else null
            val suggestion = if (home && !conversation.busy) ChatRoutingSettings.onlineSuggestion(
                conversation.provider, fusion, localOnly,
                draft.ifBlank { conversation.messages.lastOrNull { it.role == "user" }?.displayText.orEmpty() },
                draft.isBlank() && conversation.error != null, submittedRequest) else null
            if (suggestion != null) Column(Modifier.fillMaxWidth().heightIn(max = errorHeight).verticalScroll(rememberScrollState())
                .chatMaterial(shape, gradient, outline, bordered = false).padding(horizontal = 14.dp, vertical = 6.dp)) {
                Text(suggestion, color = text, style = MaterialTheme.typography.bodySmall)
                TextButton(onClick = { focus.clearFocus(); keyboard?.hide(); changeProviderMenu(true) }) { Text("Choose online assistant") }
            }
            (attachmentError ?: retainedAttachment?.error)?.let { message -> Text(message, color = MaterialTheme.colorScheme.error, style = MaterialTheme.typography.bodySmall) }
            if (attachmentBusy) LinearProgressIndicator(Modifier.fillMaxWidth())
            conversation.draftNotice?.let {
                Text(it, Modifier.padding(horizontal = 12.dp).testTag("chat-draft-limit"),
                    color = MaterialTheme.colorScheme.error, style = MaterialTheme.typography.bodySmall)
            }
            if (conversation.queuedMessages.isEmpty()) conversation.queueNotice?.let {
                Text(it, Modifier.padding(horizontal = 12.dp), color = MaterialTheme.colorScheme.error, style = MaterialTheme.typography.bodySmall)
            }
            if (conversation.queuedMessages.isNotEmpty()) {
                QueueBar(conversation, submissionEnabled && !attachmentBusy, draft.isNotBlank()) {
                    conversation.sendQueued(includeDraft = false, phoneActionHost = HomeClockActions.activity(context))
                }
            }
            if (conversation.stagedAttachments.isNotEmpty()) {
                PendingChatAttachments(conversation.stagedAttachments, !conversation.busy && !attachmentBusy,
                    text, gradient, outline, conversation::removeStagedAttachment,
                    modify = if (conversation.ghost) null else { photo, index -> modifyingPhoto = photo to index })
            }
            conversation.editNotice?.let { notice ->
                Text(notice, Modifier.fillMaxWidth().testTag("chat-edit-notice"), color = text,
                    style = MaterialTheme.typography.bodySmall)
            }
            if (conversation.canRestorePreviousEditVersion && editingMessageId == null && !conversation.busy) {
                TextButton(onClick = { conversation.restorePreviousEditVersion() },
                    modifier = Modifier.testTag("chat-edit-restore-version")) { Text("Restore previous version") }
            }
            if (editingMessageId != null) Row(
                Modifier.fillMaxWidth().testTag("chat-edit-mode").chatMaterial(shape, gradient, outline, bordered = false)
                    .padding(start = 12.dp, end = 4.dp), verticalAlignment = Alignment.CenterVertically
            ) {
                Column(Modifier.weight(1f).padding(vertical = 8.dp)) {
                    Text("Editing your message", color = text, style = MaterialTheme.typography.labelMedium)
                    if (conversation.editingOlderMessage) Text("Resending keeps the original conversation as a separate version.",
                        color = text.copy(alpha = 0.76f), style = MaterialTheme.typography.bodySmall)
                }
                TextButton(onClick = { conversation.cancelMessageEdit() }, enabled = !conversation.busy,
                    modifier = Modifier.testTag("chat-edit-cancel")) { Text("Cancel edit") }
            }
            beforeComposer?.invoke()
            if (voice?.visible == true) ChatVoicePanel(
                busy = !voiceReady || conversation.busy || conversation.mediaConsentPending,
                listening = voice.dictation.listening, microphoneLevel = voice.dictation.level,
                muted = voice.microphone.muted, speaking = voice.speaking || voice.preparingSpeech,
                transcript = voice.transcript, status = voice.status,
                onDictate = { requestVoice() }, onTemporaryMicrophone = voice::temporary,
                onCancelTemporaryMicrophone = voice::cancelTemporary, onStopReading = voice::stopReading,
                onVoiceOptions = { voice.pause(); voiceOptions = true }, onClose = voice::dismiss)
                }
            },
            composer = {
            Column(
                Modifier.fillMaxWidth().testTag(if (home) "home-composer" else "chat-composer")
                    .chatMaterial(shape, gradient, outline, prominence = InterfaceProminence.CONTROL)
            ) {
                // Overlay model/options choices expand within this same themed composer outline.
                if (composerHeader != null) {
                    composerHeader {
                        HomeComposerActionButtons(
                            showFindInChat = conversation.messages.isNotEmpty(),
                            showGhost = onGhostChange != null && conversation.messages.isEmpty() && !conversation.busy,
                            ghost = conversation.ghost,
                            enabled = submissionEnabled && !attachmentBusy && !conversation.busy &&
                                !conversation.mediaConsentPending && editingMessageId == null,
                            onFindInChat = { voice?.pause(); focus.clearFocus(); keyboard?.hide(); onComposerFocus?.invoke(); findInChat = true },
                            onNewChat = onNewChat?.let { start -> { voice?.dismiss(); focus.clearFocus(); keyboard?.hide(); start() } },
                            onGhostChange = onGhostChange, jumpToLatest = jumpControl.active, onJumpToLatest = ::jumpToBottom)
                    }
                    HorizontalDivider(Modifier.padding(horizontal = 12.dp), color = outline.copy(alpha = .45f))
                }
                // Home's model belongs to the message being composed, within the same outline.
                if (home && showAssistantHeader) {
                    HomeComposerModelRow(showGhost = conversation.messages.isEmpty() && !conversation.busy,
                        ghost = conversation.ghost, enabled = !LumoSupport.homeLoading,
                        showFindInChat = conversation.messages.isNotEmpty(), providerMenu = providerMenu,
                        onProviderMenuChange = { changeProviderMenu(it); if (it) { focus.clearFocus(); keyboard?.hide() } },
                        onOpenSettings = onOpenAssistantSettings, onGhostChange = onHomeGhostChange,
                        onNewChat = onHomeNewChat,
                        onFindInChat = { findInChat = true }, jumpToLatest = jumpControl.active, onJumpToLatest = ::jumpToBottom)
                    HorizontalDivider(Modifier.padding(horizontal = 12.dp), color = outline.copy(alpha = .45f))
                }
                if (!conversation.busy) LocalModelPreparationNotice(conversation.provider == ChatProvider.LOCAL)
                LocalModelLoadingTrack(localLoading || conversation.provider.isLocal &&
                    localPreparation.phase == LocalModelPreparationPhase.LOADING)
                Row(Modifier.fillMaxWidth().padding(6.dp),
                    verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(4.dp)
                ) {
                Box {
                    IconButton(enabled = editingMessageId == null && !conversation.busy && !attachmentBusy && (!home || !LumoSupport.homeLoading), onClick = { attachMenu = true }) {
                        Icon(Icons.Default.AttachFile, "Attach a photo, file or screen selection", tint = text.copy(alpha = if (editingMessageId != null || conversation.busy || attachmentBusy) 0.45f else 1f))
                    }
                    DropdownMenu(attachMenu, onDismissRequest = { attachMenu = false }, containerColor = Color.Transparent,
                        modifier = Modifier.chatMaterial(shape, gradient, outline, prominence = InterfaceProminence.PANEL)) {
                        DropdownMenuItem(text = { Text("Take photo", color = text) }, onClick = ::takePhoto)
                        DropdownMenuItem(text = { Text("Photo", color = text) }, onClick = { pickAttachment(photo = true) })
                        DropdownMenuItem(text = { Text("File", color = text) }, onClick = { pickAttachment(photo = false) })
                        if (onSelectScreen != null) DropdownMenuItem(text = { Text("Select a screen area", color = text) }, onClick = { attachMenu = false; focus.clearFocus(); keyboard?.hide(); onSelectScreen() })
                    }
                }
                BasicTextField(
                    value = editorValue, onValueChange = { edited ->
                        if (composerEditsEnabled && (!home || !LumoSupport.homeLoading)) {
                            draft = edited.text
                            if (conversation.setDraftSelection(edited.text, edited.selection.start, edited.selection.end)) {
                                val selection = conversation.draftSelection
                                composerValue = edited.copy(selection = TextRange(selection.start, selection.end))
                            }
                        }
                    },
                    // Disabling the focused editor closes Android's IME. A Ghost
                    // switch keeps this editor mounted while retiring the owner;
                    // keep its input connection, but reject typing until it settles.
                    enabled = !home || !LumoSupport.homeLoading || ghostTransitionPending,
                    modifier = Modifier.weight(1f).padding(vertical = 10.dp)
                        .heightIn(max = editorHeightLimit).testTag("chat-composer-input")
                        .onGloballyPositioned { composerPlaced = it.isAttached && it.size.width > 0 && it.size.height > 0 }
                        .focusRequester(editComposerFocus).onFocusChanged {
                            composerFocused = it.isFocused
                            onComposerFocusChanged?.invoke(it.isFocused)
                            if (it.isFocused) onComposerFocus?.invoke()
                        },
                    textStyle = MaterialTheme.typography.bodyLarge.copy(color = text),
                    cursorBrush = SolidColor(MaterialTheme.colorScheme.primary), maxLines = if (compact) 2 else 5,
                    keyboardOptions = KeyboardOptions(imeAction = ImeAction.Send),
                    keyboardActions = KeyboardActions(onSend = { sendDraft() }),
                    decorationBox = { field ->
                        Box {
                            if (draft.isEmpty()) Text(chatPromptInvitation(conversation.provider), color = text.copy(alpha = 0.62f), style = MaterialTheme.typography.bodyLarge)
                            field()
                        }
                    }
                )
                if (conversation.busy) IconButton(onClick = { voice?.pause(); conversation.stop() },
                    modifier = Modifier.testTag("chat-queue-stop")) { Icon(Icons.Default.Stop, "Stop response") }
                ChatVoiceStartButton(show = voice != null && draft.isEmpty(), onClick = { requestVoice(start = true) },
                    enabled = voiceActive && voiceReady && !conversation.busy && !conversation.mediaConsentPending,
                    active = voice?.visible == true, text = text)
                val editingReady = editingMessageId != null && !conversation.busy
                Box(if (editingReady) Modifier.widthIn(min = 46.dp, max = 140.dp) else Modifier.size(46.dp)) {
                if (editingReady) FilledTonalButton(
                    onClick = ::sendDraft,
                    enabled = submissionEnabled && (!home || !LumoSupport.homeLoading) && !attachmentBusy && draft.isNotBlank(),
                    modifier = Modifier.heightIn(min = 46.dp).testTag("chat-edit-resend")
                ) { Text("Save & regenerate", maxLines = 2) }
                else {
                    val solidSend = interfaceTheme == ThemeStyle.CLASSIC || interfaceTheme == ThemeStyle.STUDIO
                    FilledIconButton(
                    onClick = { sendDraft() },
                    enabled = (!home || !LumoSupport.homeLoading) && !attachmentBusy && (submissionEnabled && (conversation.busy || !preparationBlocksSend) && (draft.isNotBlank() || conversation.stagedAttachments.isNotEmpty() || conversation.queuedMessages.isNotEmpty())),
                    modifier = Modifier.size(46.dp).then(if (solidSend) Modifier else Modifier.interfaceSurface(23.dp, InterfaceProminence.ACTIVE)),
                    shape = if (interfaceTheme == ThemeStyle.STUDIO) RoundedCornerShape(12.dp) else CircleShape,
                    colors = IconButtonDefaults.filledIconButtonColors(
                        containerColor = if (solidSend) MaterialTheme.colorScheme.primary else Color.Transparent,
                        contentColor = if (solidSend) MaterialTheme.colorScheme.onPrimary else text,
                        disabledContainerColor = if (solidSend) MaterialTheme.colorScheme.primary.copy(alpha = 0.14f) else Color.Transparent,
                        disabledContentColor = text.copy(alpha = 0.4f))
                ) {
                    Icon(Icons.Default.ArrowUpward, when {
                        conversation.busy -> "Queue message"
                        conversation.queuedMessages.isEmpty() -> "Send message"
                        draft.isBlank() -> "Send queued messages"
                        else -> "Send queued messages and draft"
                    })
                }
                }
                }
                }
            }
            },
            footer = null
        )

    }
}

/** Keep the send action above the IME even at the eight-message limit. */
@Composable
private fun QueueBar(chat: LumoConversation, enabled: Boolean, hasDraft: Boolean, sendQueue: () -> Unit) {
    val context = LocalContext.current
    var review by remember(chat) { mutableStateOf(false) }
    val canChange = !chat.queueDispatchPending && chat.queuedMessageEditId == null
    val count = chat.queuedMessages.size
    val colors = MaterialTheme.colorScheme
    Column(Modifier.fillMaxWidth().testTag("chat-queued-messages")
        .background(colors.surfaceContainerHigh, RoundedCornerShape(18.dp)).padding(horizontal = 10.dp)) {
        Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
            TextButton(onClick = { review = chat.pauseQueueForReview() }, enabled = canChange,
                modifier = Modifier.weight(1f).testTag("chat-review-queue")) {
                Text(if (chat.busy && !chat.queueHeld) "Pause & review ($count)" else "Review ($count)",
                    maxLines = 2, overflow = androidx.compose.ui.text.style.TextOverflow.Ellipsis)
            }
            if (chat.busy) {
                Text(if (chat.queueHeld) "Paused" else "Queued",
                    style = MaterialTheme.typography.labelMedium, color = colors.onSurfaceVariant,
                    modifier = Modifier.padding(end = 12.dp))
            } else {
                TextButton(onClick = sendQueue, enabled = enabled && canChange,
                    modifier = Modifier.weight(1f).testTag("chat-send-queued")) {
                    Text(if (hasDraft) "Send queue only" else "Send queued messages", maxLines = 2)
                }
            }
        }
        chat.queueNotice?.let {
            Text(it, Modifier.padding(start = 6.dp, end = 6.dp, bottom = 8.dp),
                maxLines = 2, overflow = androidx.compose.ui.text.style.TextOverflow.Ellipsis,
                style = MaterialTheme.typography.bodySmall, color = colors.onSurfaceVariant)
        }
    }
    if (review) AlertDialog(
        onDismissRequest = { review = false },
        title = { Text("Queued messages ($count)") },
        text = {
            Column(Modifier.fillMaxWidth().verticalScroll(rememberScrollState()),
                verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Text("Automatic sending is paused. Send the queue when you’re ready.",
                    style = MaterialTheme.typography.bodySmall)
                chat.queueNotice?.let { Text(it, style = MaterialTheme.typography.bodySmall) }
                chat.queuedMessages.toList().forEachIndexed { index, part ->
                    key(part.id) {
                        Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                            Text(ChatMessageTime.format(context, part.createdAt) ?: "Message " + (index + 1),
                                Modifier.weight(1f), style = MaterialTheme.typography.labelSmall)
                            IconButton(onClick = {
                                review = false
                                chat.beginQueuedMessageEdit(part.id)
                            }, enabled = canChange, modifier = Modifier.testTag("chat-queued-edit-" + part.id)) {
                                Icon(Icons.Default.Edit, "Edit queued message " + (index + 1))
                            }
                            IconButton(onClick = { chat.removeQueuedMessage(part.id) }, enabled = canChange,
                                modifier = Modifier.testTag("chat-queued-remove-" + part.id)) {
                                Icon(Icons.Default.Close, "Remove queued message " + (index + 1))
                            }
                        }
                        Text(part.text, style = MaterialTheme.typography.bodyMedium)
                    }
                }
            }
        },
        confirmButton = { TextButton(onClick = { review = false }) { Text("Done") } }
    )
}

/** The same foreground microphone gestures as the system assistant, kept beside this chat. */
@Composable
internal fun ChatVoicePanel(busy: Boolean, listening: Boolean, microphoneLevel: Float, muted: Boolean,
    speaking: Boolean, transcript: String, status: String?, onDictate: () -> Unit,
    onTemporaryMicrophone: (Boolean) -> Unit, onCancelTemporaryMicrophone: () -> Unit,
    onStopReading: () -> Unit, onVoiceOptions: () -> Unit, onClose: () -> Unit) {
    val context = LocalContext.current
    val text = Color(ThemeSupport.text(context))
    Column(Modifier.fillMaxWidth().testTag("chat-voice-panel")) {
        Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
            Text("Voice conversation", Modifier.weight(1f), color = text, style = MaterialTheme.typography.labelMedium)
            if (transcript.isNotBlank() && !listening) IconButton(onClick = {
                val copied = CaptureClipboard.write(context, "Voice transcript", transcript, sensitive = true)
                if (!copied || android.os.Build.VERSION.SDK_INT < 33) {
                    android.widget.Toast.makeText(context, if (copied) "Transcript copied" else "Could not copy transcript.",
                        android.widget.Toast.LENGTH_SHORT).show()
                }
            }) { Icon(Icons.Default.ContentCopy, "Copy transcript", tint = text) }
            if (speaking) IconButton(onClick = onStopReading) { Icon(Icons.Default.Stop, "Stop reading", tint = text) }
            IconButton(onClick = onVoiceOptions) { Icon(Icons.Default.RecordVoiceOver, "Assistant voice options", tint = text) }
            IconButton(onClick = onClose) { Icon(Icons.Default.Close, "Close voice conversation", tint = text) }
        }
        AssistantMicrophone(busy, listening, microphoneLevel, muted, onDictate, onTemporaryMicrophone, onCancelTemporaryMicrophone)
        if (transcript.isNotBlank()) Text(transcript, Modifier.fillMaxWidth().heightIn(max = 80.dp)
            .verticalScroll(rememberScrollState()), color = text, style = MaterialTheme.typography.bodyMedium)
        status?.let { Text(it, Modifier.semantics { liveRegion = LiveRegionMode.Polite },
            color = text.copy(alpha = .8f), style = MaterialTheme.typography.bodySmall) }
    }
}

/** A fixed rightmost slot offers privacy before a chat and New Chat afterward. */
@Composable
internal fun HomeComposerModelRow(showGhost: Boolean, ghost: Boolean, enabled: Boolean,
    showFindInChat: Boolean, providerMenu: Boolean, onProviderMenuChange: (Boolean) -> Unit,
    onOpenSettings: () -> Unit, onGhostChange: (Boolean) -> Unit, onNewChat: () -> Unit, onFindInChat: () -> Unit,
    jumpToLatest: Boolean = false, onJumpToLatest: (() -> Unit)? = null) {
    ChatProviderPicker(Modifier.fillMaxWidth(), expanded = providerMenu,
        onExpandedChange = onProviderMenuChange, onOpenSettings = onOpenSettings,
        inlineComposer = true, composerActions = {
            HomeComposerActionButtons(showFindInChat, showGhost, ghost, enabled, onFindInChat, onNewChat, onGhostChange,
                jumpToLatest, onJumpToLatest)
    })
}

/** Home and overlays share the actual targets and glyphs, inside one composer outline. */
@Composable
internal fun HomeComposerActionButtons(showFindInChat: Boolean, showGhost: Boolean, ghost: Boolean,
    enabled: Boolean, onFindInChat: () -> Unit, onNewChat: (() -> Unit)?, onGhostChange: ((Boolean) -> Unit)?,
    jumpToLatest: Boolean = false, onJumpToLatest: (() -> Unit)? = null) {
    if (showFindInChat) IconButton(onClick = onFindInChat,
        modifier = Modifier.size(48.dp).testTag("find-in-chat")) {
        Icon(Icons.Default.Search, "Find in chat", tint = Color(ThemeSupport.text(LocalContext.current)))
    }
    // CTS passes no Ghost callback: privacy stays in its existing top controls.
    if (showGhost && onGhostChange != null || onNewChat != null || onJumpToLatest != null) Box(Modifier.size(48.dp), contentAlignment = Alignment.Center) {
        if (jumpToLatest && onJumpToLatest != null && !LocalComposerMenuOpen.current) IconButton(onClick = onJumpToLatest,
            modifier = Modifier.size(48.dp).testTag("chat-jump-bottom")) {
            Icon(Icons.Default.ArrowDownward, "Jump to bottom of chat", Modifier.size(23.dp), tint = Color(ThemeSupport.text(LocalContext.current)))
        }
        else if (showGhost && onGhostChange != null) GhostChatControls(ghost, enabled, onGhostChange)
        else onNewChat?.let { HomeNewChatControl(enabled, it) }
    }
}

@Composable
internal fun ChatVoiceStartButton(show: Boolean, enabled: Boolean, active: Boolean, text: Color, onClick: () -> Unit) {
    if (show) IconButton(onClick = onClick, enabled = enabled,
        modifier = Modifier.size(46.dp).testTag("chat-voice-start")) {
        Icon(Icons.Default.Mic, "Talk to assistant", tint = if (active) MaterialTheme.colorScheme.primary else text)
    }
}

@Composable
internal fun HomeNewChatControl(enabled: Boolean, onNewChat: () -> Unit) {
    IconButton(onClick = onNewChat, enabled = enabled,
        modifier = Modifier.size(48.dp).testTag("home-new-chat"),
        colors = IconButtonDefaults.iconButtonColors(containerColor = Color.Transparent,
            disabledContainerColor = Color.Transparent,
            contentColor = Color(ThemeSupport.text(LocalContext.current)),
            disabledContentColor = Color(ThemeSupport.text(LocalContext.current)).copy(alpha = .4f))) {
        Icon(Icons.Default.Add, "New chat", Modifier.size(23.dp))
    }
}

@Composable
internal fun GhostChatControls(ghost: Boolean, enabled: Boolean,
    onGhostChange: (Boolean) -> Unit) {
    val text = Color(ThemeSupport.text(LocalContext.current))
    IconToggleButton(checked = ghost, onCheckedChange = onGhostChange, enabled = enabled,
        modifier = Modifier.size(48.dp).testTag("ghost-chat-button")
            .semantics { role = Role.Switch; contentDescription = "Ghost chat"; stateDescription = if (ghost) "On" else "Off"; selected = ghost },
        colors = IconButtonDefaults.iconToggleButtonColors(
            containerColor = Color.Transparent, checkedContainerColor = Color.Transparent,
            disabledContainerColor = Color.Transparent, contentColor = text,
            checkedContentColor = MaterialTheme.colorScheme.primary, disabledContentColor = text.copy(alpha = .4f))) {
        GhostChatGlyph(Modifier.size(23.dp), LocalContentColor.current)
    }
}

/** Code-drawn so the same recognizable ghost stays sharp in the button and welcome mark. */
@Composable
internal fun GhostChatGlyph(modifier: Modifier, tint: Color) {
    Canvas(modifier) {
        val unit = size.minDimension / 24f
        val body = Path().apply {
            moveTo(4f * unit, 21f * unit)
            lineTo(4f * unit, 10f * unit)
            cubicTo(4f * unit, 5.6f * unit, 7.6f * unit, 2f * unit, 12f * unit, 2f * unit)
            cubicTo(16.4f * unit, 2f * unit, 20f * unit, 5.6f * unit, 20f * unit, 10f * unit)
            lineTo(20f * unit, 21f * unit)
            lineTo(16f * unit, 18.5f * unit)
            lineTo(12f * unit, 21f * unit)
            lineTo(8f * unit, 18.5f * unit)
            close()
        }
        drawPath(body, tint.copy(alpha = tint.alpha * .12f))
        drawPath(body, tint, style = Stroke(1.5f * unit, cap = StrokeCap.Round, join = StrokeJoin.Round))
        drawCircle(tint, 1.2f * unit, Offset(9f * unit, 10.5f * unit))
        drawCircle(tint, 1.2f * unit, Offset(15f * unit, 10.5f * unit))
    }
}

/** Tools are attribution beside the sender, never boilerplate added to the reply. */
@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun LumoSenderLabel(providerTitle: String, tools: List<String>) {
    val names = tools.asSequence().map { it.trim() }.filter { it.isNotBlank() && !it.equals(providerTitle, ignoreCase = true) }
        .distinctBy { it.lowercase(java.util.Locale.ROOT) }.take(8).toList()
    FlowRow(horizontalArrangement = Arrangement.spacedBy(4.dp), verticalArrangement = Arrangement.spacedBy(2.dp)) {
        Text(providerTitle, color = MaterialTheme.colorScheme.primary, style = MaterialTheme.typography.labelMedium)
        names.forEach { name ->
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(3.dp)) {
                Icon(Icons.Default.Add, "with", Modifier.size(13.dp), tint = MaterialTheme.colorScheme.primary)
                Text(name, color = MaterialTheme.colorScheme.primary, style = MaterialTheme.typography.labelMedium)
            }
        }
    }
}

@Composable
private fun Modifier.chatMaterial(shape: Shape, gradient: Brush, outline: Color, bordered: Boolean = true,
    prominence: InterfaceProminence = InterfaceProminence.CONTENT): Modifier =
    if (LocalInterfaceTheme.current == ThemeStyle.CLASSIC) classicGlassDepth(shape, prominence).background(gradient, shape)
        .then(if (bordered) Modifier.border(1.dp, outline, shape) else Modifier)
    else interfaceSurface(shape, prominence)

/** Reserve room inside one continuous outline, so tails never overlap text or photos. */
@Composable
internal fun LumoMessageBubble(outgoing: Boolean, outline: Color,
    tag: String,modifier:Modifier=Modifier, fullWidthContent: Boolean = false, fillAvailableWidth: Boolean = false, timestamp: Long = 0L,
    content: @Composable ColumnScope.() -> Unit) {
    val interfaceTheme = LocalInterfaceTheme.current
    val bubble = remember(outgoing, interfaceTheme) {
        if (interfaceTheme == ThemeStyle.STUDIO) RoundedCornerShape(12.dp)
        else LumoMessageShape(outgoing, if (interfaceTheme == ThemeStyle.MINERAL) 16f else 20f)
    }
    val context = LocalContext.current
    val appearance = LocalAppearance.current
    val colors = remember(context, appearance, interfaceTheme) { ChatBubbleMaterial.colors(context).map { Color(it) } }
    val palette = MaterialTheme.colorScheme
    val studio = interfaceTheme == ThemeStyle.STUDIO
    val material = if (studio) {
        Modifier.background(if (outgoing) palette.primaryContainer else palette.surfaceContainerLow, bubble)
    } else Modifier.background(Brush.linearGradient(colors), bubble).border(1.dp, outline, bubble)
    Box(modifier.fillMaxWidth().testTag(tag),
        contentAlignment = if (outgoing) AbsoluteAlignment.CenterRight else AbsoluteAlignment.CenterLeft) {
        Column(
            if (fullWidthContent) Modifier.fillMaxWidth().testTag("$tag-body").padding(vertical = 8.dp)
                .animateContentSize(animationSpec = if (LocalInterfaceAnimations.current) tween(220) else snap())
            else Modifier.then(if (fillAvailableWidth) Modifier.fillMaxWidth() else Modifier)
                .absolutePadding(left = if (outgoing) 24.dp else 0.dp, right = if (outgoing) 0.dp else 24.dp)
                .then(material).testTag("$tag-body")
                .then(if (studio) Modifier.padding(horizontal = 14.dp, vertical = 11.dp)
                    else Modifier.absolutePadding(left = if (outgoing) 12.dp else 20.dp,
                        right = if (outgoing) 20.dp else 12.dp, top = 8.dp, bottom = 8.dp)),
            content = {
                content()
                ChatMessageTime.format(context, timestamp)?.let { label ->
                    Text(label, Modifier.align(Alignment.End).padding(top = 4.dp),
                        color = MaterialTheme.colorScheme.onSurfaceVariant, style = MaterialTheme.typography.labelSmall)
                }
            },
        )
    }
}

@Composable
private fun ReplyActions(reply: String, text: Color, ghost: Boolean) {
    val context = LocalContext.current
    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.End) {
        IconButton(onClick = {
            CaptureClipboard.copyReply(context, reply, ghost)
        }) { Icon(Icons.Default.ContentCopy, "Copy reply", Modifier.size(18.dp), tint = text) }
        IconButton(onClick = {
            val send = android.content.Intent(android.content.Intent.ACTION_SEND)
                .setType("text/plain").putExtra(android.content.Intent.EXTRA_TEXT, reply)
            runCatching { context.startActivity(android.content.Intent.createChooser(send, "Share reply")
                .addFlags(android.content.Intent.FLAG_ACTIVITY_NEW_TASK)) }
                .onFailure { android.widget.Toast.makeText(context, "No sharing app is available", android.widget.Toast.LENGTH_SHORT).show() }
        }) { Icon(Icons.Default.Share, "Share reply", Modifier.size(18.dp), tint = text) }
    }
}

/** Physical user-right / assistant-left placement also stays stable in RTL text. */
private class LumoMessageShape(private val outgoing: Boolean, private val cornerRadius: Float = 20f) : Shape {
    override fun createOutline(size: Size, layoutDirection: LayoutDirection, density: Density): Outline {
        if (size.width <= 0f || size.height <= 0f) return Outline.Generic(Path())
        val tail = with(density) { 8.dp.toPx() }.coerceAtMost(size.width / 8f)
        val right = size.width - tail
        val radius = minOf(with(density) { cornerRadius.dp.toPx() }, right / 2f, size.height / 2f)
        val tailStart = minOf(with(density) { 18.dp.toPx() }, size.height / 2f)
        val join = minOf(with(density) { 5.dp.toPx() }, radius * .4f)
        val bottom = size.height
        val rightTail = outgoing
        fun x(value: Float) = if (rightTail) value else size.width - value
        return Outline.Generic(Path().apply {
            moveTo(x(radius), 0f)
            lineTo(x(right - radius), 0f)
            quadraticBezierTo(x(right), 0f, x(right), radius)
            lineTo(x(right), bottom - tailStart)
            cubicTo(x(right), bottom - tailStart * .35f, x(size.width - tail * .45f), bottom - tail * .1f, x(size.width), bottom)
            cubicTo(x(right + tail * .3f), bottom, x(right - join * .35f), bottom - join * .3f, x(right - join), bottom - join)
            quadraticBezierTo(x(right - radius * .6f), bottom, x(right - radius), bottom)
            lineTo(x(radius), bottom)
            quadraticBezierTo(x(0f), bottom, x(0f), bottom - radius)
            lineTo(x(0f), radius)
            quadraticBezierTo(x(0f), 0f, x(radius), 0f)
            close()
        })
    }
}

private fun chatPromptInvitation(provider: ChatProvider) = if (provider == ChatProvider.BRAVE) provider.title else "Ask ${provider.title}"

@Composable
internal fun LumoWelcome(modifier: Modifier, text: Color, provider: ChatProvider, onExplain: () -> Unit, onTranslate: () -> Unit,
    onPdfTools: () -> Unit, onOpenSnapshots: () -> Unit, compactLayout: Boolean? = null, ghost: Boolean = false) {
    BoxWithConstraints(modifier, contentAlignment = Alignment.Center) {
        val compact = compactLayout ?: (maxHeight < 310.dp)
        if (LocalInterfaceTheme.current == ThemeStyle.STUDIO) {
            StudioWelcome(text, provider, compact, ghost, onExplain, onTranslate, onPdfTools, onOpenSnapshots)
            return@BoxWithConstraints
        }
        Column(Modifier.widthIn(max = 440.dp).verticalScroll(rememberScrollState()).padding(horizontal = 8.dp),
            horizontalAlignment = Alignment.CenterHorizontally,
            verticalArrangement = Arrangement.spacedBy(if (compact) 12.dp else 20.dp)) {
            // Both modes reserve the same mark and disclaimer geometry, including
            // compact layouts, so changing privacy never moves the action buttons.
            run {
                val material = if (LocalInterfaceTheme.current == ThemeStyle.CLASSIC) Modifier
                    .background(Brush.radialGradient(listOf(MaterialTheme.colorScheme.primary.copy(alpha = 0.26f), MaterialTheme.colorScheme.primary.copy(alpha = 0.06f))), CircleShape)
                    .border(1.dp, MaterialTheme.colorScheme.primary.copy(alpha = 0.22f), CircleShape)
                else Modifier.interfaceSurface(38.dp, InterfaceProminence.ACTIVE)
                Column(horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Box(Modifier.size(if (compact) 56.dp else 76.dp).then(material).interfaceEntrance("welcome-mark"), contentAlignment = Alignment.Center) {
                        if (ghost) GhostChatGlyph(Modifier.size(32.dp).testTag("ghost-chat-welcome-mark")
                            .semantics { contentDescription = "Ghost chat" }, MaterialTheme.colorScheme.primary)
                        else Icon(Icons.Default.AutoAwesome, null, Modifier.size(32.dp), tint = MaterialTheme.colorScheme.primary)
                    }
                    Text("Not saved or learned by Ripple. Closing discards this chat and attachments. Originals and copies you save remain. Online provider policies still apply.",
                        Modifier.alpha(if (ghost) 1f else 0f).then(
                            if (ghost) Modifier.testTag("ghost-chat-disclaimer")
                            else Modifier.clearAndSetSemantics { }), color = text.copy(alpha = .7f),
                        style = MaterialTheme.typography.labelSmall, textAlign = TextAlign.Center)
                }
            }
            Column(Modifier.interfaceEntrance("welcome-title",40),horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.spacedBy(10.dp)) {
                Text("What caught your eye?", color = text,
                    style = if (compact) MaterialTheme.typography.headlineSmall else MaterialTheme.typography.headlineMedium,
                    textAlign = TextAlign.Center)
                Text("${chatPromptInvitation(provider)}, or bring a snapshot into the conversation.", color = text.copy(alpha = 0.76f),
                    style = MaterialTheme.typography.bodyLarge, textAlign = TextAlign.Center)
            }
            if (!compact) {
                Row(Modifier.interfaceEntrance("welcome-actions",90),horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    SuggestionChip(onClick = onExplain, label = { Text("Explain something", color = text) })
                    SuggestionChip(onClick = onTranslate, label = { Text("Translate text", color = text) })
                }
                if (CoreTestFeatures.documents) SuggestionChip(onClick = onPdfTools, label = { Text("PDF tools", color = text) },modifier=Modifier.interfaceEntrance("welcome-pdf",130))
            }
        }
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun StudioWelcome(text: Color, provider: ChatProvider, compact: Boolean, ghost: Boolean,
    onExplain: () -> Unit, onTranslate: () -> Unit, onPdfTools: () -> Unit, onOpenSnapshots: () -> Unit) {
    val colors = MaterialTheme.colorScheme
    Column(Modifier.widthIn(max = 440.dp).fillMaxWidth().verticalScroll(rememberScrollState())
        .padding(horizontal = 22.dp, vertical = 12.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp)) {
            Box(Modifier.size(40.dp).background(colors.primaryContainer, RoundedCornerShape(10.dp)),
                contentAlignment = Alignment.Center) {
                if (ghost) GhostChatGlyph(Modifier.size(22.dp).testTag("ghost-chat-welcome-mark")
                    .semantics { contentDescription = "Ghost chat" }, colors.onPrimaryContainer)
                else Icon(Icons.Default.AutoAwesome, null, Modifier.size(22.dp), tint = colors.onPrimaryContainer)
            }
            Text("Start a conversation", color = text,
                style = if (compact) MaterialTheme.typography.headlineSmall else MaterialTheme.typography.headlineMedium)
        }
        if (ghost) Text("Not saved or learned by Ripple. Closing discards this chat and attachments. Originals and copies you save remain. Online provider policies still apply.",
            Modifier.testTag("ghost-chat-disclaimer"), color = text.copy(alpha = .76f),
            style = MaterialTheme.typography.bodySmall)
        Text("${chatPromptInvitation(provider)}, or bring a snapshot into the conversation.",
            color = text.copy(alpha = .76f), style = MaterialTheme.typography.bodyLarge)
        if (!compact) FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            SuggestionChip(onClick = onExplain, label = { Text("Explain something") })
            SuggestionChip(onClick = onTranslate, label = { Text("Translate text") })
            if (CoreTestFeatures.documents) SuggestionChip(onClick = onPdfTools, label = { Text("PDF tools") })
            SuggestionChip(onClick = onOpenSnapshots, label = { Text("Open snapshots") })
        }
    }
}

/** Source links use the configured browser; returning keeps the current chat intact. */
@Composable
private fun LinkedLumoText(value: String, color: Color, onOpen: (String) -> Unit) {
    val open by rememberUpdatedState(onOpen)
    val linkColor = MaterialTheme.colorScheme.primary
    val annotated = remember(value, linkColor) { lumoLinkedText(value, linkColor) { open(it) } }
    Text(annotated, color = color)
}

internal fun lumoLinkedText(value: String, linkColor: Color, onOpen: (String) -> Unit) = lumoMarkdownText(value, linkColor, onOpen)

/* Copyright (C) 2025 AKS-Labs. PlasticBuild customization, GPL-3.0-or-later. */
package com.plasticbuild.ripple.ui

import com.plasticbuild.ripple.ui.DialogBackdropBlur

import android.content.Context
import android.content.Intent
import android.content.SharedPreferences
import android.provider.Settings
import androidx.activity.compose.BackHandler
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.core.MutableTransitionState
import androidx.compose.animation.core.tween
import androidx.compose.animation.core.snap
import androidx.compose.animation.expandHorizontally
import androidx.compose.animation.expandVertically
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.shrinkHorizontally
import androidx.compose.animation.shrinkVertically
import androidx.compose.foundation.background
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.gestures.Orientation
import androidx.compose.foundation.gestures.scrollable
import androidx.compose.foundation.pager.HorizontalPager
import androidx.compose.foundation.pager.PagerState
import androidx.compose.foundation.pager.rememberPagerState
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.automirrored.filled.Chat
import androidx.compose.material.icons.automirrored.filled.KeyboardArrowRight
import androidx.compose.material.icons.filled.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.graphics.TransformOrigin
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalSoftwareKeyboardController
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.layout.positionInParent
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.CustomAccessibilityAction
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.customActions
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.viewinterop.AndroidView
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.compose.LocalLifecycleOwner
import com.plasticbuild.ripple.BuildConfig
import com.plasticbuild.ripple.R
import com.plasticbuild.ripple.RippleAccessibilityService
import com.plasticbuild.ripple.data.SnapshotStore
import com.plasticbuild.ripple.ui.theme.ThemedHomeNavigation
import com.plasticbuild.ripple.ui.theme.InterfaceBackground
import com.plasticbuild.ripple.ui.theme.ChatRippleBackground
import com.plasticbuild.ripple.ui.theme.InterfaceProminence
import com.plasticbuild.ripple.ui.theme.interfaceSurface
import com.plasticbuild.ripple.ui.theme.classicGlassDepth
import com.plasticbuild.ripple.ui.theme.interfaceShape
import com.plasticbuild.ripple.ui.theme.interfaceEntrance
import com.plasticbuild.ripple.*
import kotlinx.coroutines.launch

/** Home keeps expensive settings views detached until their category is opened. */
@Composable
@OptIn(ExperimentalMaterial3Api::class, ExperimentalLayoutApi::class)
fun HomeApp(initialScreen: String, settingsRequest: Int, requestedScreen: String) {
    val context = LocalContext.current
    val animations = LocalInterfaceAnimations.current
    val appearance = LocalAppearance.current
    val oledBlack = appearance.dark && appearance.oledBlack
    val homeMotion = rememberHomeMotionPreferences()
    val workspaceState by com.plasticbuild.ripple.WorkspaceStore.state.collectAsStateWithLifecycle()
    val showNavigationLabels = navigationLabelsEnabled()
    val lifecycle = LocalLifecycleOwner.current.lifecycle
    val lifecycleState by lifecycle.currentStateFlow.collectAsState()
    var accessibility by remember { mutableStateOf(SettingsSession.accessibilityEnabled(context)) }
    var assistant by remember { mutableStateOf(SettingsSession.assistantEnabled(context)) }
    var screen by rememberSaveable { mutableStateOf(if (initialScreen in setOf("settings", "assistant")) initialScreen else "chat") }
    var settingQuery by rememberSaveable { mutableStateOf("") }
    var inlineActivationEditorVisible by remember { mutableStateOf(false) }
    var settingSection by rememberSaveable { mutableStateOf<String?>(null) }
    var aboutOpenedFromHome by rememberSaveable { mutableStateOf(false) }
    var setupStartedUnfinished by rememberSaveable { mutableStateOf(false) }
    var dismissSetupOnReturn by rememberSaveable { mutableStateOf(false) }
    var ghostTransitionPending by remember(workspaceState.active) { mutableStateOf(false) }
    LaunchedEffect(LumoSupport.homeLoading) { if (!LumoSupport.homeLoading) ghostTransitionPending = false }
    val headerConversation = if (accessibility && screen == "chat")
        LumoSupport.conversation(LumoSupport.homeUrl(context)) else null
    val googleManualReview = headerConversation?.provider == ChatProvider.GOOGLE &&
        headerConversation.googleWebsite.pending?.manualWebsite == true
    // A page always belongs to its actual chat; URLs/tokens never restore into a different owner.
    var linkedChatPage by remember { mutableStateOf<Pair<String, String>?>(null) }
    val linkedPage = linkedChatPage?.first
    fun closeLinkedPage() { linkedChatPage = null }
    val homePager = rememberPagerState(initialPage = 1, pageCount = { 3 })
    val snapshotsVisible by remember(homePager) {
        derivedStateOf(structuralEqualityPolicy()) { kotlin.math.abs(homePager.currentPage + homePager.currentPageOffsetFraction - 2f) < 1f }
    }
    val drawerScope = rememberCoroutineScope()
    val keyboard = LocalSoftwareKeyboardController.current
    val focus = LocalFocusManager.current
    fun openPage(page: Int) { focus.clearFocus(); keyboard?.hide(); screen = "chat"; drawerScope.launch {
        if (animations) homePager.animateScrollToPage(page) else homePager.scrollToPage(page)
    } }
    fun openHistory() = openPage(0)
    fun closeHistory() = openPage(1)
    fun navigateBack() {
        settingSection = null
        screen = when (screen) {
            "ocr" -> "languages"
            "languages" -> "processing"
            "maps", "lumo" -> "assistant"
            "prompts" -> "developer"
            "memory" -> "storage"
            "haptics", "battery", "developerai", "developerexperimental", "developercompatibility", "funmodes" -> "developer"
            "patchnotes", "credits", "backups" -> "about"
            "about" -> if (aboutOpenedFromHome) "chat" else "settings"
            "settings" -> "chat"
            else -> "settings"
        }
        if (screen == "chat") aboutOpenedFromHome = false
    }
    // Search belongs to this visit to Settings. Submenu navigation preserves it,
    // while returning Home starts the next Settings visit with an empty search.
    LaunchedEffect(screen) {
        if (screen == "chat") settingQuery = ""
    }
    LaunchedEffect(settingsRequest) {
        if (settingsRequest > 0) {
            settingSection = null
            aboutOpenedFromHome = false
            screen = if (requestedScreen in setOf("settings", "assistant")) requestedScreen else "chat"
            if (screen == "chat") homePager.scrollToPage(if (requestedScreen == "snapshots") 2 else 1)
        }
    }
    LaunchedEffect(Unit) {
        // Restore destinations saved before home adopted a pager.
        if (screen == "gallery" || screen == "history") { homePager.scrollToPage(if (screen == "gallery") 2 else 0); screen = "chat" }
        if (initialScreen == "snapshots") homePager.scrollToPage(2)
    }
    LaunchedEffect(accessibility) {
        if (accessibility) { OcrModels.warm(context); OfflinePackJob.ensure(context) }
    }
    // A lifecycle observer receives a catch-up resume as soon as it attaches.
    // Keep expensive library refreshes independent of navigation and editor state.
    DisposableEffect(lifecycle, context) {
        val observer = LifecycleEventObserver { _, event ->
            if (event == Lifecycle.Event.ON_RESUME) {
                accessibility = SettingsSession.accessibilityEnabled(context)
                assistant = SettingsSession.assistantEnabled(context)
                SnapshotStore.refresh(context)
            }
        }
        lifecycle.addObserver(observer)
        onDispose { lifecycle.removeObserver(observer) }
    }
    val preview = accessibility && (screen == "activation" || screen == "settings" && inlineActivationEditorVisible)
    DisposableEffect(lifecycle, context, preview) {
        fun updatePreview() = RippleAccessibilityService.setSettingsVisible(context,
            preview && lifecycle.currentState.isAtLeast(Lifecycle.State.RESUMED))
        val observer = LifecycleEventObserver { _, event ->
            if (event == Lifecycle.Event.ON_RESUME || event == Lifecycle.Event.ON_PAUSE) updatePreview()
        }
        lifecycle.addObserver(observer)
        if (!lifecycle.currentState.isAtLeast(Lifecycle.State.RESUMED)) updatePreview()
        onDispose {
            lifecycle.removeObserver(observer)
            RippleAccessibilityService.setSettingsVisible(context, false)
        }
    }
    BackHandler(accessibility && screen != "chat") {
        navigateBack()
    }
    if (accessibility && screen == "preferences") {
        FirstRunSetup(review = true, onFinished = {
            dismissSetupOnReturn = setupStartedUnfinished && FirstRunSetupPreferences.completed(context)
            screen = "settings"
        })
        return
    }
    val colors = MaterialTheme.colorScheme
    val studio = LocalInterfaceTheme.current == ThemeStyle.STUDIO
    val keyboardVisible = WindowInsets.isImeVisible
    Surface(Modifier.fillMaxSize(), color = Color.Transparent, contentColor = colors.onSurface) {
        BoxWithConstraints(Modifier.fillMaxSize().semantics {
            if (accessibility) customActions = listOf(CustomAccessibilityAction("Open chat history") { openHistory(); true })
        }.then(if (studio) Modifier.background(colors.background)
            else Modifier.background(if (oledBlack) Brush.verticalGradient(listOf(Color.Black, Color.Black))
                else Brush.verticalGradient(listOf(colors.primaryContainer.copy(alpha = .13f), Color.Transparent,
                    colors.secondaryContainer.copy(alpha = .10f))))).systemBarsPadding()) {
            InterfaceBackground(Modifier.matchParentSize(), active = linkedPage == null &&
                if (screen == "chat") homeMotion.chatBackground else !keyboardVisible)
            if (screen == "chat") ChatRippleBackground(Modifier.matchParentSize(), active = homeMotion.chatBackground &&
                linkedPage == null)
            // Window size chooses the responsive chrome; the animated IME only
            // changes the room for messages and the composer below that chrome.
            val compactHeight = maxHeight < 480.dp
            val keepPortraitHeader = !compactHeight && maxHeight >= maxWidth
            val expandedNavigation = homeNavigationUsesRail(maxWidth)
            val settingsPaneIds = remember { allCategories.map { it.id }.toSet() }
            val twoPaneSettings = expandedNavigation && accessibility &&
                (screen == "settings" || screen in settingsPaneIds)
            BoxWithConstraints(Modifier.fillMaxSize().imePadding()) {
            val availableHeight = maxHeight
            val shortEditor = screen == "chat" && keyboardVisible && availableHeight < 260.dp && !keepPortraitHeader
            val home = screen == "chat"
            val floatingHeader = home && accessibility
            val header: @Composable () -> Unit = {
                Row(Modifier.widthIn(max = 840.dp).fillMaxWidth().then(if (home) Modifier.testTag("home-header") else Modifier)
                    .padding(horizontal = 22.dp, vertical = if (compactHeight) 4.dp else 12.dp), verticalAlignment = Alignment.CenterVertically) {
                    if (!home && accessibility) GlassIconButton("Back", Icons.AutoMirrored.Filled.ArrowBack) { navigateBack() }
                    // Align the brand center with Settings, rather than with both stacked buttons.
                    Column(Modifier.weight(1f).padding(start = if (!home && accessibility) 14.dp else 0.dp)
                        .then(if (home && accessibility) Modifier.alignBy { it.measuredHeight / 2 } else Modifier)) {
                        if (home || !accessibility) {
                            Row(Modifier.heightIn(min = 48.dp).clickable(enabled = home && accessibility, role = Role.Button, onClickLabel = "About Ripple") {
                                focus.clearFocus(); keyboard?.hide(); settingSection = null; aboutOpenedFromHome = true; screen = "about"
                            }.interfaceEntrance("home-brand"), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                                Text("Ripple", color = if (studio) colors.onBackground else colors.primary,
                                    style = when { studio -> MaterialTheme.typography.titleLarge
                                        compactHeight -> MaterialTheme.typography.headlineSmall
                                        else -> MaterialTheme.typography.headlineLarge },
                                    fontWeight = if (studio) FontWeight.Bold else FontWeight.SemiBold,
                                    maxLines = 1, overflow = TextOverflow.Ellipsis, modifier = Modifier.testTag("home-brand-name"))
                            }
                        } else Text(categoryTitle(screen), style = MaterialTheme.typography.titleLarge,
                            fontWeight = FontWeight.SemiBold, maxLines = 1, overflow = TextOverflow.Ellipsis)
                        if (!compactHeight && !home && accessibility) Text(if (screen == "history") "Saved on this device" else "Make it yours", style = MaterialTheme.typography.labelMedium, color = colors.onSurface.copy(alpha = .65f))
                    }
                    if (home && accessibility) Box(Modifier.alignBy { it.measuredWidth / 2 }) {
                        HomeHeaderActions(onOpenSettings = { screen = "settings" })
                    }
                }
            }
            Row(Modifier.fillMaxSize()) {
            if (home && accessibility && expandedNavigation) AnimatedVisibility(visible = !keyboardVisible && !googleManualReview,
                modifier = Modifier.testTag("home-navigation-rail"),
                enter = expandHorizontally(if (animations) tween(180) else snap(), expandFrom = Alignment.Start) +
                    fadeIn(if (animations) tween(120) else snap()),
                exit = shrinkHorizontally(if (animations) tween(180) else snap(), shrinkTowards = Alignment.Start) +
                    fadeOut(if (animations) tween(120) else snap())) {
                HomeNavigationRail(homePager, showNavigationLabels, enabled = !keyboardVisible, onSelect = ::openPage)
            }
            Column(Modifier.weight(1f).fillMaxHeight(), horizontalAlignment = Alignment.CenterHorizontally) {
                if (!floatingHeader && !shortEditor && !googleManualReview) header()
                HomeHeaderOverlay(Modifier.weight(1f).fillMaxWidth(), enabled = floatingHeader, header = {
                    if (!googleManualReview) Column(Modifier.fillMaxWidth(), horizontalAlignment = Alignment.CenterHorizontally) {
                        // A landscape IME can leave less than 150dp. Let editing
                        // use that space; navigation returns when the IME closes.
                        if (!shortEditor) header()
                        com.plasticbuild.ripple.WorkspacePickerControls()
                    }
                }) { headerHeight ->
                Box(Modifier.fillMaxSize(), contentAlignment = Alignment.TopCenter) {
                    when {
                        !accessibility -> WelcomeSetup()
                        screen == "chat" -> key(workspaceState.active) { CompositionLocalProvider(LocalLayoutDirection provides LayoutDirection.Ltr) {
                            HorizontalPager(homePager, Modifier.fillMaxSize(), userScrollEnabled = !keyboardVisible && !googleManualReview, key = { it }) { page ->
                            Box(Modifier.fillMaxSize().graphicsLayer {
                                    // Update only the transform on each drag frame.
                                    val offset = if (homeMotion.curvedPager && animations)
                                        ((homePager.currentPage - page) + homePager.currentPageOffsetFraction).coerceIn(-1f, 1f)
                                    else 0f
                                    val bend = kotlin.math.abs(offset)
                                    rotationY = offset * 26f
                                    scaleX = 1f - .08f * bend
                                    scaleY = 1f - .025f * bend
                                    cameraDistance = 18f * density
                                    transformOrigin = TransformOrigin(if (offset < 0f) 0f else 1f, .5f)
                            }) {
                            when (page) {
                            0 -> Column(Modifier.fillMaxSize().padding(top = headerHeight), horizontalAlignment = Alignment.CenterHorizontally) {
                                ChatHistoryScreen(Modifier.weight(1f).fillMaxWidth(), active = homePager.settledPage == 0 && !homePager.isScrollInProgress,
                                    onOpen = { id -> LumoSupport.openHomeChat(context, id); closeHistory() },
                                    onOpenSearchResult = { id, messageId -> LumoSupport.openHomeChat(context, id, messageId = messageId); closeHistory() },
                                    onContextReady = ::closeHistory,
                                    onContinue = { id, provider -> LumoSupport.openHomeChat(context, id, provider); closeHistory() })
                            }
                            1 -> LumoHomeChat(Modifier.fillMaxSize(), onOpenLink = { url, _, chatSessionId ->
                            if (chatSessionId != null && android.net.Uri.parse(url).scheme in listOf("https", "http")) {
                                linkedChatPage = url to chatSessionId
                            } else {
                                android.widget.Toast.makeText(context, "This chat's browser is unavailable. Open the link from its chat again.", android.widget.Toast.LENGTH_SHORT).show()
                            }
                        }, onOpenSnapshots = { openPage(2) }, onSelectScreen = {
                            android.util.Log.i("HomeScreenSelection", "Main chat attachment action selected")
                            HomeScreenSelection.start(context)
                            }, onOpenAssistantSettings = { screen = "assistant" },
                                homeLayoutCompact = compactHeight || !keepPortraitHeader && availableHeight < 480.dp,
                                keepHomeHeader = keepPortraitHeader,
                                homeTopContentPadding = headerHeight,
                                ghostTransitionPending = ghostTransitionPending,
                                onHomeGhostChange = {
                                    ghostTransitionPending = headerConversation?.let { it.messages.isEmpty() && !it.busy } == true
                                    LumoSupport.setGhostHome(context, it)
                                    if (!LumoSupport.homeLoading) ghostTransitionPending = false
                                },
                                onHomeNewChat = { LumoSupport.resetHome(context) },
                                voiceActive = screen == "chat" && linkedPage == null && homePager.settledPage == 1 && !homePager.isScrollInProgress,
                                automaticVulkanVisible = screen == "chat" && linkedPage == null && homePager.settledPage == 1 &&
                                    !homePager.isScrollInProgress && !ghostTransitionPending && !LumoSupport.homeLoading &&
                                    !ExternalActivityGuard.blocksActivation && lifecycleState == Lifecycle.State.RESUMED)
                            2 -> Column(Modifier.fillMaxSize().padding(top = headerHeight)) {
                                if (workspaceState.enabled) Text("Shared snapshot library", Modifier.padding(horizontal = 20.dp), style = MaterialTheme.typography.labelMedium)
                                SnapshotGallery(Modifier.weight(1f).fillMaxWidth(), active = homePager.settledPage == 2 && !homePager.isScrollInProgress,
                                visible = snapshotsVisible,
                                onAskSnapshots = { owner, ids, question -> LumoSupport.stageHomeSnapshots(owner, ids, question) },
                                onChat = { openPage(1) })
                            }
                            }
                            }
                            }
                        }
                        }
                        twoPaneSettings -> Row(Modifier.fillMaxSize()) {
                            Column(Modifier.width(360.dp).fillMaxHeight()) {
                                SettingsIndex(settingQuery, { settingQuery = it },
                                    animateSetupDismissal = dismissSetupOnReturn, onSetupDismissed = { dismissSetupOnReturn = false },
                                    onInlineActivationVisible = { inlineActivationEditorVisible = it },
                                    selectedCategory = if (screen == "settings") null else screen) { category, section ->
                                    if (category == "preferences") setupStartedUnfinished = !FirstRunSetupPreferences.completed(context)
                                    aboutOpenedFromHome = false
                                    focus.clearFocus(); keyboard?.hide(); settingSection = section; screen = category
                                }
                            }
                            VerticalDivider(color = colors.outlineVariant.copy(alpha = .35f))
                            Box(Modifier.weight(1f).fillMaxHeight(), contentAlignment = Alignment.TopCenter) {
                                if (screen == "settings") Column(Modifier.padding(48.dp).align(Alignment.Center),
                                    horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.spacedBy(12.dp)) {
                                    Icon(Icons.Default.Tune, null, Modifier.size(40.dp), tint = colors.onSurface.copy(alpha = .35f))
                                    Text("Choose a category", color = colors.onSurface.copy(alpha = .6f), style = MaterialTheme.typography.bodyLarge)
                                }
                                else key(screen, settingSection) { SettingsCategory(screen, assistant, settingSection, onOpenOcr = { screen = "ocr" }, open = { category, section ->
                                    focus.clearFocus(); keyboard?.hide(); settingSection = section; screen = category
                                }) }
                            }
                        }
                        screen == "settings" -> SettingsIndex(settingQuery, { settingQuery = it },
                            animateSetupDismissal = dismissSetupOnReturn, onSetupDismissed = { dismissSetupOnReturn = false },
                            onInlineActivationVisible = { inlineActivationEditorVisible = it }) { category, section ->
                            if (category == "preferences") setupStartedUnfinished = !FirstRunSetupPreferences.completed(context)
                            aboutOpenedFromHome = false
                            focus.clearFocus(); keyboard?.hide(); settingSection = section; screen = category
                        }
                        screen == "ocr" -> OcrSettingsScreen { screen = "languages" }
                        else -> key(screen, settingSection) { SettingsCategory(screen, assistant, settingSection, onOpenOcr = { screen = "ocr" }, open = { category, section ->
                            focus.clearFocus(); keyboard?.hide(); settingSection = section; screen = category
                        }) }
                    }
                }
                }
                if (home && accessibility && !expandedNavigation) AnimatedVisibility(visible = !keyboardVisible && !googleManualReview,
                    modifier = Modifier.testTag("home-navigation"),
                    enter = expandVertically(if (animations) tween(180) else snap(), expandFrom = Alignment.Bottom) +
                        fadeIn(if (animations) tween(120) else snap()),
                    exit = shrinkVertically(if (animations) tween(180) else snap(), shrinkTowards = Alignment.Bottom) +
                        fadeOut(if (animations) tween(120) else snap())) {
                    HomePageNavigation(homePager, showNavigationLabels, compactHeight, enabled = !keyboardVisible, onSelect = ::openPage)
                }
            }
            }
            }
        }
    }
    RippleWhatsNew(enabled = screen == "chat" && homePager.settledPage == 1 && !homePager.isScrollInProgress &&
        linkedPage == null && !LumoSupport.homeLoading &&
        HomeLauncherActions.pendingCamera.collectAsState().value == null && !ExternalActivityGuard.blocksActivation &&
        lifecycleState.isAtLeast(Lifecycle.State.RESUMED))
    // Same quiet conditions as What's new; it waits until What's new has been seen.
    AppUpdatePrompt(enabled = screen == "chat" && homePager.settledPage == 1 && !homePager.isScrollInProgress &&
        linkedPage == null && !LumoSupport.homeLoading &&
        HomeLauncherActions.pendingCamera.collectAsState().value == null && !ExternalActivityGuard.blocksActivation &&
        lifecycleState.isAtLeast(Lifecycle.State.RESUMED), ghost = headerConversation?.ghost == true)
    BackHandler(accessibility && screen == "chat" && homePager.currentPage != 1) { openPage(1) }
    linkedChatPage?.let { page ->
        val (url, token) = page
        fun closeOwnedPage() { if (linkedChatPage == page) closeLinkedPage() }
        ModalBottomSheet(onDismissRequest = { closeOwnedPage() }, sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true), containerColor = colors.surface.copy(alpha = .96f), dragHandle = null) {
            Column(Modifier.fillMaxWidth().fillMaxHeight(.95f)) {
                Row(Modifier.fillMaxWidth().padding(horizontal = 18.dp, vertical = 10.dp), verticalAlignment = Alignment.CenterVertically) {
                    Text(android.net.Uri.parse(url).host.orEmpty(), Modifier.weight(1f), style = MaterialTheme.typography.labelLarge, maxLines = 1)
                    GlassIconButton("Close webpage", Icons.Default.Close) { closeOwnedPage() }
                }
                key(page) {
                    SearchBrowser(url, "Linked page", true, Modifier.weight(1f).fillMaxWidth(), onCreated = {}, onDisposed = {},
                        onReturn = { closeOwnedPage() }, chatSessionId = token)
                }
            }
        }
    }
}

/** The fixed tab strip participates in the same drag/snap state as page content. */
@Composable
internal fun HomePageNavigation(homePager: PagerState, showNavigationLabels: Boolean, compactHeight: Boolean,
    enabled: Boolean = true, onSelect: (Int) -> Unit) {
    val colors = MaterialTheme.colorScheme
    val interfaceTheme = LocalInterfaceTheme.current
    CompositionLocalProvider(LocalLayoutDirection provides LayoutDirection.Ltr) {
        Box(Modifier.testTag("home-tab-swipe").scrollable(state = homePager, orientation = Orientation.Horizontal,
            enabled = enabled, reverseDirection = true, flingBehavior = rememberHomeTabFlingBehavior(homePager))) {
            if (interfaceTheme != ThemeStyle.CLASSIC) {
                ThemedHomeNavigation(position = { homePager.currentPage + homePager.currentPageOffsetFraction },
                    selectedPage = homePager.currentPage, showLabels = showNavigationLabels,
                    modifier = Modifier.padding(horizontal = 24.dp, vertical = if (compactHeight) 4.dp else 10.dp)
                        .widthIn(max = 420.dp).fillMaxWidth(), onSelect = onSelect)
            } else GlassPanel(Modifier.padding(horizontal = 24.dp, vertical = if (compactHeight) 4.dp else 10.dp)
                .widthIn(max = 420.dp).fillMaxWidth(), radius = 18) {
                BoxWithConstraints(Modifier.fillMaxWidth().padding(horizontal = 4.dp, vertical = if (showNavigationLabels) 4.dp else 0.dp)) {
                    val cellWidth = (maxWidth - 8.dp) / 3
                    Canvas(Modifier.matchParentSize()) {
                        val width = (size.width - 8.dp.toPx()) / 3
                        val position = (homePager.currentPage + homePager.currentPageOffsetFraction).coerceIn(0f, 2f)
                        drawRoundRect(colors.primaryContainer.copy(alpha = .85f), Offset(position * (width + 4.dp.toPx()), 0f),
                            Size(width, size.height), CornerRadius(14.dp.toPx()))
                    }
                    Row(Modifier.height(IntrinsicSize.Min), horizontalArrangement = Arrangement.spacedBy(4.dp)) {
                        HOME_DESTINATIONS.forEach { destination ->
                            val index = destination.page
                            val label = destination.label
                            val icon = destination.icon
                            val selected = homePager.currentPage == index
                            Column(Modifier.width(cellWidth).fillMaxHeight().clip(RoundedCornerShape(14.dp))
                                .semantics {
                                    this.selected = selected
                                    if (!showNavigationLabels) contentDescription = label
                                }
                                .clickable(role = Role.Button) { onSelect(index) }
                                .heightIn(min = 48.dp).padding(horizontal = 4.dp, vertical = if (showNavigationLabels) 4.dp else 0.dp),
                                horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.Center) {
                                Icon(icon, null, Modifier.size(20.dp), tint = if (selected) colors.onPrimaryContainer else colors.onSurface)
                                if (showNavigationLabels) {
                                    Spacer(Modifier.height(2.dp))
                                    Text(label, color = if (selected) colors.onPrimaryContainer else colors.onSurface,
                                        style = MaterialTheme.typography.labelLarge, textAlign = TextAlign.Center,
                                        maxLines = 2, overflow = TextOverflow.Ellipsis)
                                }
                            }
                        }
                    }
                }
            }
        }
    }
}

@Composable
internal fun GlassPanel(modifier: Modifier = Modifier, radius: Int = 28, content: @Composable ColumnScope.() -> Unit) {
    DialogBackdropBlur()
    if (LocalInterfaceTheme.current != ThemeStyle.CLASSIC) {
        Column(modifier.interfaceSurface(interfaceShape(radius.dp), InterfaceProminence.PANEL), content = content)
        return
    }
    val context = LocalContext.current
    val shape = remember(radius) { RoundedCornerShape(radius.dp) }
    val top = Color(ThemeSupport.glassTop(context))
    val bottom = Color(ThemeSupport.glassBottom(context))
    val dark = com.plasticbuild.ripple.LocalAppearance.current.dark
    // Static reflections give depth without a continuously animated blur/render layer.
    val fill = remember(top, bottom) { Brush.linearGradient(listOf(top, bottom, top.copy(alpha = bottom.alpha))) }
    val rim = remember(dark) { Brush.linearGradient(listOf(
        Color.White.copy(alpha = if (dark) .36f else .82f),
        Color.White.copy(alpha = .07f),
        Color.White.copy(alpha = if (dark) .18f else .46f))) }
    Column(modifier.classicGlassDepth(shape).clip(shape).background(fill).border(1.dp, rim, shape), content = content)
}

@Composable
internal fun HomeHeaderActions(onOpenSettings: () -> Unit) {
    Column(Modifier.width(48.dp).testTag("home-header-actions"), horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.spacedBy(4.dp)) {
        GlassIconButton("Settings", Icons.Default.Settings, onOpenSettings)
    }
}

@Composable
internal fun GlassIconButton(label: String, icon: ImageVector, onClick: () -> Unit) {
    HomeHeaderControl(onClick = onClick) { Icon(icon, label, Modifier.size(23.dp)) }
}

@Composable
private fun WelcomeSetup() {
    var showAccessibilityGuidance by rememberSaveable { mutableStateOf(false) }
    Column(Modifier.widthIn(max = 560.dp).fillMaxWidth().verticalScroll(rememberScrollState()).padding(24.dp), verticalArrangement = Arrangement.spacedBy(22.dp)) {
        Spacer(Modifier.height(36.dp))
        Icon(Icons.Default.AutoAwesome, null, Modifier.size(48.dp), tint = MaterialTheme.colorScheme.primary)
        Text("Start with Ripple.", style = MaterialTheme.typography.headlineLarge, fontWeight = FontWeight.SemiBold)
        Text("Search, copy, and translate what’s on your screen. First, enable the accessibility service so Ripple can capture your selection.", style = MaterialTheme.typography.bodyLarge)
        Button(onClick = { showAccessibilityGuidance = true }, modifier = Modifier.fillMaxWidth()) { Text("Set up accessibility") }
        Text("Your other controls appear after setup. Local text recognition stays on your device.", style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurface.copy(alpha = .7f))
    }
    if (showAccessibilityGuidance) AccessibilitySetupGuidance(onDismiss = { showAccessibilityGuidance = false })
}

private data class Category(val id: String, val name: String, val detail: String, val icon: ImageVector)
private val setupCategory = Category("preferences", "Preference setup", "Choose your assistant, privacy, storage and appearance preferences", Icons.Default.Tune)
private val languagesCategory = Category("languages", "Languages & models", "Offline packs and text recognition", Icons.Default.Language)
private val categories = listOf(
    Category("activation", "Activate overlay", "Gestures, screen profiles, toolbar size", Icons.Default.TouchApp),
    Category("processing", "Text & translation", "Languages, recognition models and online assistance", Icons.Default.Translate),
    Category("search", "Search & browser", "Search sources, cookies, ad blocking and links", Icons.Default.TravelExplore),
    Category("assistant", "Assistant & chat", "Models, connections, maps and screen assistance", Icons.Default.AutoAwesome),
    Category("tools", "AI tools", if (CoreTestFeatures.documents) "Document tools, utilities, images and shared tool controls" else "Utilities, images and shared tool controls", Icons.Default.AutoFixHigh),
    Category("appearance", "Appearance", "Interface themes, app icon, navigation and overlay effects", Icons.Default.Palette),
    Category("storage", "Memory, history & storage", "AI memory, conversations, snapshots and cleanup", Icons.Default.PhotoLibrary),
    Category("reliability", "Reliability & agent status", "Activation, connectivity, loading and observed agent results", Icons.Default.Info),
    Category("about", "About Ripple", "Backups, privacy, credits, and support", Icons.Default.Info)
)
private val assistantSubcategories = listOf(
    // Build 72: chat behavior moved out of the oversized Assistant & chat page.
    Category("chatbehavior", "Chat behavior", "Local-only mode, Ghost chat, background replies and thinking defaults", Icons.Default.Forum),
    Category("maps", "Maps & location", "Nearby places, location access, and your maps app", Icons.Default.Map),
    Category("lumo", "Screen assistance", "Automatic screen analysis and preparing other engines", Icons.Default.DocumentScanner)
)
private val appearanceSubcategories = listOf(
    // Build 72: overlay and chat effects moved out of the oversized Appearance page.
    Category("overlayfx", "Overlay & chat effects", "Circle to Search ripple, edge lighting, chat fade and follow", Icons.Default.Animation)
)
private val developerCategory = Category("developer", "Developer options", "Explicit memory, AI prompts, battery and compatibility diagnostics", Icons.Default.Code)
private val nestedCategories = assistantSubcategories + appearanceSubcategories + listOf(
    languagesCategory,
    Category("prompts", "AI prompts", "General, chat, voice, visual search, copy and translation", Icons.Default.EditNote),
    Category("memory", "AI memory & conversations", "Shared memory, retention, and optimization", Icons.Default.History),
    Category("haptics", "Touch feedback", "Activation, drawing, and toolbar", Icons.Default.Vibration),
    Category("battery", "Battery & runtime", "Process-session runtime and observed device discharge", Icons.Default.BatteryStd),
    Category("backups", "Backup & restore", "Export or import history and settings", Icons.Default.Save),
    Category("patchnotes", "Patch notes", "Browse the archived changes in previous releases", Icons.Default.History),
    Category("credits", "Credits & licenses", "Contributors and open-source licenses", Icons.Default.Info),
    developerCategory
)
private val developerSubcategories = listOf(
    Category("developerai", "AI behavior & diagnostics", "Optional models, explicit memory and response details", Icons.Default.Psychology),
    // Build 60: overlay effects moved to Appearance and Ghost preferences to Assistant & chat.
    Category("developerexperimental", "Experimental", "Hey Ripple wake listening and other previews", Icons.Default.Science),
    Category("developercompatibility", "Compatibility", "Online edit prompts, search-page matching and the update repository", Icons.Default.Build),
    Category("funmodes", "Fun modes", "Optional response styles; Off by default", Icons.Default.Mood)
).filter { CoreTestFeatures.funModes || it.id != "funmodes" }
private val settingsGroups = listOf(
    "Assistant & tools" to listOf("assistant", "tools", "processing", "search"),
    "Device & data" to listOf("activation", "appearance", "storage", "reliability"),
    "Information" to listOf("about")
)
private val allCategories = categories + nestedCategories + developerSubcategories
private data class SettingsIndexRow(val category: Category, val title: String, val detail: String, val section: String?)
private fun categoryTitle(screen: String) = if (screen == "settings") "Settings" else if (screen == "history") "Your conversations" else if (screen == "ocr") "Recognition models" else allCategories.firstOrNull { it.id == screen }?.name ?: "Settings"

@Composable
internal fun SettingsIndex(query: String, onQuery: (String) -> Unit, animateSetupDismissal: Boolean = false,
    onSetupDismissed: () -> Unit = {}, onInlineActivationVisible: (Boolean) -> Unit = {},
    selectedCategory: String? = null, open: (String, String?) -> Unit) {
    val context = LocalContext.current
    val animations = LocalInterfaceAnimations.current
    val developer = developerOptionsEnabled()
    val lifecycle = LocalLifecycleOwner.current.lifecycle
    var defaultAssistant by remember(context) { mutableStateOf(SettingsSession.assistantEnabled(context)) }
    DisposableEffect(lifecycle, context) {
        val observer = LifecycleEventObserver { _, event -> if (event == Lifecycle.Event.ON_RESUME) defaultAssistant = SettingsSession.assistantEnabled(context) }
        lifecycle.addObserver(observer)
        defaultAssistant = SettingsSession.assistantEnabled(context)
        onDispose { lifecycle.removeObserver(observer) }
    }
    val preferences = remember(context) { context.getSharedPreferences("first_run_setup", Context.MODE_PRIVATE) }
    var handled by remember(preferences) { mutableStateOf(FirstRunSetupPreferences.completed(context)) }
    DisposableEffect(preferences) {
        val listener = SharedPreferences.OnSharedPreferenceChangeListener { _, _ -> handled = FirstRunSetupPreferences.completed(context) }
        preferences.registerOnSharedPreferenceChangeListener(listener)
        handled = FirstRunSetupPreferences.completed(context)
        onDispose { preferences.unregisterOnSharedPreferenceChangeListener(listener) }
    }
    val card = remember { MutableTransitionState(!handled || (animateSetupDismissal && animations)) }
    val dismissed by rememberUpdatedState(onSetupDismissed)
    LaunchedEffect(handled, animateSetupDismissal, animations) {
        // Recreate the previous card's footprint before animating the returning
        // settings page. Starting already collapsed would skip the movement.
        if (handled && animateSetupDismissal && animations) withFrameNanos { }
        card.targetState = !handled
    }
    LaunchedEffect(card.isIdle, card.currentState, handled) {
        if (handled && card.isIdle && !card.currentState) dismissed()
    }
    val workspace by WorkspaceStore.state.collectAsStateWithLifecycle()
    val imageProviders by ProviderRegistry.records.collectAsStateWithLifecycle()
    val imageGenerationRevision by ImageGenerationSettings.revision.collectAsStateWithLifecycle()
    val imageSelection = remember(context, imageGenerationRevision) { ImageGenerationSettings.selection(context) }
    val imageGenerationVisible = ImageGenerationSettings.visible(imageProviders, imageSelection)
    val matches = remember(query, handled, developer, imageGenerationVisible) { SettingsSearch.find(query, includeSetup = !handled,
        includeImageGeneration = imageGenerationVisible).filterNot {
        it.category == "preferences" || !developer && SettingsSearch.isDeveloperCategory(it.category)
    } }
    val inlineControls = remember(matches) { SettingsInlineResults.groups(matches) }
    val reportActivation by rememberUpdatedState(onInlineActivationVisible)
    val activationVisible = query.isNotBlank() && inlineControls.any {
        it.target == SettingControlTarget("activation", "overlays")
    }
    // Report the same filtered controls actually rendered below; do not separately
    // reconstruct search ranking, feature visibility or Developer permissions.
    SideEffect { reportActivation(activationVisible) }
    DisposableEffect(Unit) { onDispose { reportActivation(false) } }
    Column(Modifier.widthIn(max = 760.dp).fillMaxWidth().interfaceEntrance("settings-index").padding(horizontal = 20.dp, vertical = 12.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
        Column(Modifier.weight(1f).fillMaxWidth().verticalScroll(rememberScrollState())) {
        AnimatedVisibility(visible = query.isBlank() && !defaultAssistant, exit = shrinkVertically(if (animations) tween(240) else snap()) + fadeOut(if (animations) tween(160) else snap())) {
            Column {
                GlassPanel(Modifier.fillMaxWidth().testTag("settings-default-assistant"), radius = 24) {
                    Column(Modifier.padding(18.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                        Text("Set Ripple as your default assistant", style = MaterialTheme.typography.titleMedium)
                        Text("Open Ripple with your phone’s assistant gesture. Android controls the available buttons and gestures.", style = MaterialTheme.typography.bodySmall)
                        Button(onClick = { AssistantSetup.open(context) }, modifier = Modifier.fillMaxWidth()) { Text("Choose default assistant") }
                    }
                }
                Spacer(Modifier.height(14.dp))
            }
        }
        if (query.isBlank()) AnimatedVisibility(card, exit = shrinkVertically(if (animations) tween(320) else snap(), shrinkTowards = Alignment.Top) + fadeOut(if (animations) tween(180) else snap())) {
            Column {
                GlassPanel(Modifier.fillMaxWidth().testTag("settings-preference-setup"), radius = 24) {
                    Row(Modifier.fillMaxWidth().clickable(enabled = !handled) { open("preferences", null) }.padding(18.dp), verticalAlignment = Alignment.CenterVertically) {
                        Icon(setupCategory.icon, null, Modifier.size(28.dp), tint = MaterialTheme.colorScheme.primary)
                        Column(Modifier.weight(1f).padding(horizontal = 14.dp)) {
                            Text(setupCategory.name, style = MaterialTheme.typography.titleMedium)
                            Text(setupCategory.detail, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurface.copy(alpha = .68f))
                        }
                        Icon(Icons.AutoMirrored.Filled.KeyboardArrowRight, null, Modifier.size(22.dp))
                    }
                }
                Spacer(Modifier.height(14.dp))
            }
        }
        Column(Modifier.fillMaxWidth().testTag("settings-category-group"), verticalArrangement = Arrangement.spacedBy(12.dp)) {
            if (query.isBlank()) {
                val groups = settingsGroups.map { (title, ids) -> title to ids.map { id ->
                    val item = categories.first { it.id == id }
                    SettingsIndexRow(item, item.name, item.detail, null)
                } } + if (developer) listOf("Advanced" to listOf(SettingsIndexRow(developerCategory,
                    developerCategory.name, developerCategory.detail, null))) else emptyList()
            groups.forEachIndexed { groupIndex, (heading, rows) ->
                Text(heading, Modifier.padding(start = 6.dp, top = 4.dp), style = MaterialTheme.typography.labelLarge,
                    color = MaterialTheme.colorScheme.primary)
                GlassPanel(Modifier.fillMaxWidth().interfaceEntrance("settings-group-$heading", 40 * (groupIndex + 1))) {
                    if (rows.isEmpty()) Text("No matching settings. Try voice, vibration, downloads, or retention.", Modifier.padding(24.dp))
                    rows.forEachIndexed { index, row ->
                        val item = row.category
                        Row(Modifier.fillMaxWidth().background(if (item.id == selectedCategory) MaterialTheme.colorScheme.primaryContainer.copy(alpha = .45f) else Color.Transparent)
                            .clickable { open(item.id, row.section) }.padding(18.dp), verticalAlignment = Alignment.CenterVertically) {
                            Box(Modifier.size(42.dp).background(MaterialTheme.colorScheme.primaryContainer.copy(alpha = .60f), RoundedCornerShape(14.dp)), contentAlignment = Alignment.Center) { Icon(item.icon, null, Modifier.size(22.dp), tint = MaterialTheme.colorScheme.onPrimaryContainer) }
                            Column(Modifier.weight(1f).padding(horizontal = 14.dp)) {
                                Text(row.title, style = MaterialTheme.typography.titleMedium)
                                Text(row.detail, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurface.copy(alpha = .68f))
                            }
                            Icon(Icons.AutoMirrored.Filled.KeyboardArrowRight, null, Modifier.size(22.dp))
                        }
                        if (index != rows.lastIndex) HorizontalDivider(Modifier.padding(start = 74.dp, end = 20.dp), color = MaterialTheme.colorScheme.outlineVariant.copy(alpha = .35f))
                    }
                }
            }
            } else {
                Text("Search results", Modifier.padding(start = 6.dp, top = 4.dp),
                    style = MaterialTheme.typography.labelLarge, color = MaterialTheme.colorScheme.primary)
                val controls = inlineControls
                if (controls.isEmpty()) Text("No matching settings. Try voice, vibration, downloads, or retention.", Modifier.padding(24.dp))
                controls.forEach { group -> key(workspace.active, group.target.category, group.target.section) {
                    Column(Modifier.fillMaxWidth().testTag("settings-inline-${group.target.category}-${group.target.section}"),
                        verticalArrangement = Arrangement.spacedBy(10.dp)) {
                        allCategories.firstOrNull { it.id == group.target.category }?.let { category ->
                            Text(category.name, style = MaterialTheme.typography.labelLarge,
                                color = MaterialTheme.colorScheme.primary)
                        }
                        SettingsCategory(group.target.category, defaultAssistant, target = null,
                            onOpenOcr = { open("ocr", null) }, open = open,
                            inlineSections = setOf(group.target.section))
                    }
                } }
            }

        }
        }
        OutlinedTextField(query, { onQuery(it.take(160)) }, Modifier.fillMaxWidth().testTag("settings-search"), singleLine = true, shape = RoundedCornerShape(24.dp), placeholder = { Text("Find a setting") }, leadingIcon = { Icon(Icons.Default.Search, null) },
            trailingIcon = { if (query.isNotEmpty()) IconButton(onClick = { onQuery("") }) { Icon(Icons.Default.Close, "Clear settings search") } })
    }
}

@Composable
private fun SettingsCategory(screen: String, assistant: Boolean, target: String?, onOpenOcr: () -> Unit,
    open: (String, String?) -> Unit, inlineSections: Set<String>? = null) {
    val context = LocalContext.current
    val show: (String) -> Boolean = { inlineSections == null || it in inlineSections }
    val destination = SettingsSearch.destinationCategory(screen, target)
    if (destination != screen) {
        LaunchedEffect(destination, target) { open(destination, target) }
        return
    }
    val developer = developerOptionsEnabled()
    if (!developer && SettingsSearch.isDeveloperCategory(screen)) {
        Text("Developer options are locked.", Modifier.padding(24.dp))
        return
    }
    val scroll = rememberScrollState()
    var targetOffset by remember(target) { mutableStateOf<Int?>(null) }
    var navigated by remember(target) { mutableStateOf(false) }
    LaunchedEffect(targetOffset, scroll.maxValue) {
        if (!navigated && targetOffset != null && scroll.maxValue > 0) {
            scroll.scrollTo(targetOffset!!.coerceIn(0, scroll.maxValue)); navigated = true
        }
    }
    val anchor: (String) -> Modifier = { id -> Modifier.fillMaxWidth().testTag("settings-section-$id").onGloballyPositioned {
        if (target == id && !navigated) targetOffset = it.positionInParent().y.toInt().coerceAtLeast(0)
    } }
    val pageModifier = if (inlineSections == null) Modifier.verticalScroll(scroll).padding(20.dp)
        .interfaceEntrance("settings-$screen-${target.orEmpty()}") else Modifier
    Column(Modifier.widthIn(max = 760.dp).fillMaxWidth().then(pageModifier), verticalArrangement = Arrangement.spacedBy(16.dp)) {
        when (screen) {
            "reliability" -> {
                val loading by LocalVisionRuntime.loadingAndWarming.collectAsStateWithLifecycle()
                ReliabilityStatusPanel(onOpenProviderSettings = { open("assistant", "providers") },
                    onOpenActivationSettings = { open("activation", "overlays") },
                    localLoadingLabel = if (loading) "Local runtime is loading or warming." else null)
            }
            "activation" -> if (show("overlays")) Column(anchor("overlays"), verticalArrangement = Arrangement.spacedBy(16.dp)) {
                Text("Adjust an activation area below. The guides are visible only while you’re on this page.", style = MaterialTheme.typography.bodyMedium)
                Text("Hold an activation area to open Ripple. Adjust the long-press delay in Overlay Settings.", style = MaterialTheme.typography.bodySmall)
                OverlayEditor()
            }
            "processing" -> {
                if (show("languages")) GlassPanel(anchor("languages")) { SettingsSubmenu(languagesCategory) { open("languages", null) } }
                if (show("processing")) AndroidView(factory = { ProcessingSettingsView(it) }, modifier = anchor("processing"))
                if (show("bravewebsite")) Column(anchor("bravewebsite")) { BraveWebsiteSettingsPanel() }
            }
            "search" -> {
                if (show("engines")) Column(anchor("engines"), verticalArrangement = Arrangement.spacedBy(16.dp)) { EngineSettings() }
                if (show("browser")) AndroidView(factory = { SettingsAccess.browserView(it) }, modifier = anchor("browser"))
                if (show("browserprivacy")) Column(anchor("browserprivacy")) { BrowserSettingsControls() }
                if (show("sources")) Column(anchor("sources")) { OnlineSourceSettingsPanel() }
            }
            "languages" -> {
                if (show("packs")) AndroidView(factory = { OfflinePackSettings(it, inlineSections == null) }, modifier = anchor("packs"))
                if (show("ocr")) {
                    if (inlineSections == null) OutlinedButton(onClick = onOpenOcr, modifier = anchor("ocr")) { Text("OCR models & performance") }
                    else Column(anchor("ocr"), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                        OcrProfileChoices()
                        OutlinedButton(onClick = onOpenOcr) { Text("Manage imported OCR models") }
                    }
                }
            }
            "haptics" -> if (show("haptics")) AndroidView(factory = { VibrationSettingsView(it) }, modifier = anchor("haptics"))
            "appearance" -> {
                if (show("theme")) GlassPanel(anchor("theme")) { Column(Modifier.padding(20.dp)) { InterfaceThemePicker() } }
                if (show("blur")) Column(anchor("blur")) { BackdropBlurSettings() }
                // Both search destinations open the same card at its page-level position.
                if (show("animations") || show("motion")) GlassPanel(anchor(if (target == "motion") "motion" else "animations")) {
                    Column(Modifier.padding(20.dp)) {
                        Text("Animations", style = MaterialTheme.typography.titleMedium)
                        InterfaceAnimationToggle()
                        HorizontalDivider(Modifier.padding(vertical = 8.dp))
                        Column(Modifier.padding(start = 12.dp)) {
                            Text("Home effects", style = MaterialTheme.typography.titleSmall)
                            HomeMotionSettingsControls(enabled = rememberInterfaceAnimationPreference())
                        }
                    }
                }
                if (show("navigation")) Column(anchor("navigation")) { NavigationAppearanceSettings() }
                // Build 72: overlay and chat effects live in their own submenu.
                if (show("appearancemenus")) GlassPanel(anchor("appearancemenus")) {
                    Column(Modifier.padding(8.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                        appearanceSubcategories.forEach { category -> SettingsSubmenu(category) { open(category.id, null) } }
                    }
                }
            }
            "overlayfx" -> {
                // Build 60: Assistant and Circle to Search overlay effects moved here from Developer options.
                if (show("ctsripple")) Column(anchor("ctsripple")) { CtsRippleAppearanceSettings() }
                if (show("ctsripplespeed")) Column(anchor("ctsripplespeed")) { CtsRippleDeveloperSettings() }
                if (show("chattopfade")) Column(anchor("chattopfade")) { ChatTopFadeSettings() }
                if (show("chatautofollow")) Column(anchor("chatautofollow")) { ChatAutoFollowSettings() }
            }
            "assistant" -> {
                if (show("assistantmenus")) GlassPanel(anchor("assistantmenus")) {
                    Column(Modifier.padding(8.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                        assistantSubcategories.forEach { category -> SettingsSubmenu(category) { open(category.id, null) } }
                    }
                }
                if (show("phone")) Column(anchor("phone")) { AssistantSetupSettings(assistant) }
                if (show("providers")) Column(anchor("providers")) { ProviderSettings() }
                if (show("privacy")) Column(anchor("privacy")) { PrivacySettings() }
                if (show("help")) Column(anchor("help")) { AssistantHelpSettingsPanel() }
                if (show("models")) Column(anchor("models")) { LocalAiSettings() }
                if (show("imports")) Column(anchor("imports")) { ImportedModelSettings() }
            }
            "chatbehavior" -> {
                // Build 72: behavior controls moved here from the oversized Assistant & chat page.
                if (show("localmode")) Column(anchor("localmode")) { ManualOnlineSettings() }
                // Build 60: Ghost preferences are a main setting.
                if (show("keepghost")) Column(anchor("keepghost")) { KeepGhostModeToggle() }
                if (show("backgroundresponse")) Column(anchor("backgroundresponse")) { BackgroundResponseToggle() }
                if (show("thinkingdefault")) Column(anchor("thinkingdefault")) { LocalThinkingDefaultSettings() }
            }
            "tools" -> AiToolsSettingsPanel({ id -> anchor(if (id == "overview" && target == "documents") "documents" else id) }, visibleSections = inlineSections) { enabled ->
                if (!enabled) com.plasticbuild.ripple.LumoSupport.pauseTaskPlans()
            }
            "maps" -> {
                if (show("places")) GlassPanel(anchor("places")) { Column(Modifier.padding(20.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                    Text("Places in AI chat", style = MaterialTheme.typography.titleMedium)
                    Text("Ask Local AI where the nearest Dunkin donuts is, or ask it to find a place in a city. Ripple shows matching places on a map in the conversation.")
                    Text("Nearby searches use one location fix with your permission. Place lookup and map tiles need an online connection; Local only blocks them. Results may not include every nearby business.", style = MaterialTheme.typography.bodySmall)
                } }
                if (show("location")) GlassPanel(anchor("location")) { Column(Modifier.padding(20.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
                    com.plasticbuild.ripple.maps.AiLocationSettingsPanel()
                    com.plasticbuild.ripple.maps.MapPermissionStatus()
                } }
                if (show("maps")) GlassPanel(anchor("maps")) { Column(Modifier.padding(20.dp)) { com.plasticbuild.ripple.maps.DefaultMapsAppSettings() } }
            }
            "memory" -> {
                if (show("memory")) Column(anchor("memory")) { UserMemorySettings() }
                if (show("optimizer")) Column(anchor("optimizer")) { ChatHistoryOptimizerSettings() }
                if (show("history")) Column(anchor("history")) { ChatRetentionSettings() }
            }
            "prompts" -> {
                Text("AI prompts", style = MaterialTheme.typography.titleMedium)
                Text("General instructions combine with the current task prompt. Choose All assistants or edit one assistant separately.", style = MaterialTheme.typography.bodySmall)
                AssistantPromptSettingsPanel(visibleSections = inlineSections) { id -> anchor(if (id == "visualprompt" && target in setOf("localprompt", "lumoprompt")) target!! else id) }
            }
            "lumo" -> {
                if (show("background")) Column(anchor("background")) { BackgroundAnalysisSettings() }
                if (show("preload")) AndroidView(factory = { SearchPreloadSettingsView(it) }, modifier = anchor("preload"))
            }
            "storage" -> {
                if (show("usage")) Column(anchor("usage")) { AppStorageBreakdown() }
                if (show("memorymenus")) GlassPanel(anchor("memorymenus")) {
                    SettingsSubmenu(nestedCategories.first { it.id == "memory" }) { open("memory", null) }
                }
                if (show("workspaces")) Column(anchor("workspaces")) { com.plasticbuild.ripple.WorkspacesSettingsControls() }
                if (show("storage")) Column(anchor("storage")) { SnapshotStorageSettings() }
            }
            "developer" -> {
                Text("Advanced controls", style = MaterialTheme.typography.titleMedium)
                Text("Choose a group below. Opening Developer options does not enable extra processing or permissions.", style = MaterialTheme.typography.bodySmall)
                if (show("diagnostics")) GlassPanel(anchor("diagnostics")) {
                    Column(Modifier.padding(8.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                        (developerSubcategories + listOf("prompts", "battery", "haptics").map { id ->
                            nestedCategories.first { it.id == id }
                        }).forEach { category -> SettingsSubmenu(category) { open(category.id, null) } }
                    }
                }
                OutlinedButton(onClick = { DeveloperOptions.setEnabled(context, false); open("settings", null) }, modifier = Modifier.fillMaxWidth()) { Text("Hide Developer options") }
            }
            "developerai" -> {
                if (show("optionalmodels")) Column(anchor("optionalmodels")) { OptionalModelsToggle() }
                if (show("explicitmemory")) Column(anchor("explicitmemory")) { ExplicitMemorySettings() }
                if (show("enhancedthinking")) Column(anchor("enhancedthinking")) { EnhancedThinkingSettings() }
                if (show("localstreaming")) Column(anchor("localstreaming")) { LocalAnswerStreamingSettings() }
                if (show("localreplylimit")) Column(anchor("localreplylimit")) { LocalReplyLimitSettings() }
                if (show("preparememory")) Column(anchor("preparememory")) { LocalAiRamSettings() }
                if (show("vulkancompute")) Column(anchor("vulkancompute")) { VulkanComputeVisibilitySettings() }
                if (show("npucompute")) Column(anchor("npucompute")) { GenieXRuntimeSettings(); RetiredLiteRtStorageSettings(); ExperimentalAutomaticSettings(); DirectAutomaticSettings() }
                if (show("localbenchmark")) Column(anchor("localbenchmark")) { LocalBenchmarkSettingsPanel() }
                if (show("showlocalmodel")) Column(anchor("showlocalmodel")) { LocalModelDisplaySettings() }
                if (show("debugmode")) Column(anchor("debugmode")) { DebugDiagnosticsSettings() }
            }
            "developerexperimental" -> {
                if (show("capturetools")) Column(anchor("capturetools")) { CaptureToolSettings() }
                if (show("memorycleaner")) Column(anchor("memorycleaner")) { MemoryCleanerSettings() }
                if (show("wakeword")) GlassPanel(anchor("wakeword"), radius = 24) {
                    Column(Modifier.padding(20.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
                        Text("Experimental features", style = MaterialTheme.typography.titleMedium)
                        Text("Previews that may change or use extra battery. Turning one on is the only authorization it gets.", style = MaterialTheme.typography.bodySmall)
                        com.plasticbuild.ripple.WakeWordSettings(assistant)
                    }
                }
                if (show("rambler")) GlassPanel(anchor("rambler"), radius = 24) {
                    Column(Modifier.padding(20.dp)) { RamblerSettings() }
                }
            }
            "developercompatibility" -> {
                if (show("updaterepository")) GlassPanel(anchor("updaterepository")) { Column(Modifier.padding(20.dp)) { AppUpdateRepositorySettings() } }
                if (show("editcompatibility")) Column(anchor("editcompatibility")) { com.plasticbuild.ripple.MessageEditSettingsControls() }
                if (show("patterns")) SourcePatternSettings(anchor("patterns"), initiallyExpanded = target == "patterns" || inlineSections != null)
            }
            "funmodes" -> if (CoreTestFeatures.funModes && show("funmodes")) FunModeSettingsDialog(onDismiss = { if (inlineSections == null) open("developer", null) }, inline = inlineSections != null)
            "battery" -> if (show("battery")) Column(anchor("battery")) { BatteryUsageSettings() }
            "backups" -> if (show("backups")) Column(anchor("backups")) { BackupSettings() }
            "patchnotes" -> if (show("patchnotes")) Column(anchor("patchnotes"), verticalArrangement = Arrangement.spacedBy(16.dp)) { RipplePatchNotes() }
            "credits" -> if (show("credits")) Column(anchor("credits")) { RippleCredits() }
            "about" -> {
                var logoTaps by remember { mutableIntStateOf(0) }
                if (show("about")) GlassPanel(anchor("about")) {
                    Column(Modifier.padding(22.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                            Icon(painterResource(R.drawable.ripple_brand_mark), contentDescription = "Ripple logo",
                                tint = MaterialTheme.colorScheme.onSurface, modifier = Modifier.width(80.dp).height(58.dp)
                                    .testTag("about-ripple-logo").clickable(role = Role.Button) {
                                        if (developer) android.widget.Toast.makeText(context, "Developer options are already enabled", android.widget.Toast.LENGTH_SHORT).show()
                                        else {
                                            logoTaps++
                                            if (logoTaps >= 10) {
                                                DeveloperOptions.setEnabled(context, true)
                                                android.widget.Toast.makeText(context, "Developer options enabled", android.widget.Toast.LENGTH_SHORT).show()
                                            } else if (logoTaps >= 7) android.widget.Toast.makeText(context, "${10 - logoTaps} more taps to enable Developer options", android.widget.Toast.LENGTH_SHORT).show()
                                        }
                                    })
                            Text("Ripple", style = MaterialTheme.typography.headlineSmall)
                        }
                        Text("Ripple ${BuildConfig.VERSION_NAME} · PlasticBuild")
                        Text("Your on-device assistant, screen search and saved conversations.", style = MaterialTheme.typography.bodyMedium)
                    }
                }
                if (show("backups")) GlassPanel(anchor("backups")) { SettingsSubmenu(nestedCategories.first { it.id == "backups" }) { open("backups", null) } }
                if (show("appupdates")) GlassPanel(anchor("appupdates")) { Column(Modifier.padding(20.dp)) { AppUpdateSettings() } }
                if (show("releases")) GlassPanel(anchor("releases")) { SettingsSubmenu(nestedCategories.first { it.id == "patchnotes" }) { open("patchnotes", null) } }
                if (show("credits")) GlassPanel(anchor("credits")) { SettingsSubmenu(nestedCategories.first { it.id == "credits" }) { open("credits", null) } }
                if (show("privacyinfo")) AndroidView(factory = { SettingsAccess.privacyView(it) }, modifier = anchor("privacyinfo"))
                if (show("donation")) AndroidView(factory = { DonationView(it) }, modifier = anchor("donation"))
            }
        }
    }
}

@Composable
private fun KeepGhostModeToggle() {
    val context = LocalContext.current
    val revision by GhostPreferences.revision.collectAsState()
    val enabled = remember(context, revision) { GhostPreferences.keepOn(context) }
    GlassPanel(Modifier.fillMaxWidth()) {
        Row(Modifier.fillMaxWidth().padding(20.dp), verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(12.dp)) {
            Column(Modifier.weight(1f)) {
                Text("Keep Ghost mode on", style = MaterialTheme.typography.titleMedium)
                Text("Open Ghost now and use it for new chats and app restarts. The Ghost button beside the model selector can override this for a fresh chat. Turning this off keeps the current Ghost private until you start a new chat or close the app.",
                    style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
            }
            Switch(enabled, { LumoSupport.setKeepGhostOn(context, it) },
                enabled = !LumoSupport.homeLoading && !LumoSupport.workspaceChanging,
                modifier = Modifier.testTag("keep-ghost-mode-on"))
        }
    }
}

@Composable
private fun OptionalModelsToggle() {
    val context = LocalContext.current
    val revision by OptionalModelSettings.revision.collectAsState()
    val enabled = remember(context, revision) { OptionalModelSettings.enabled(context) }
    GlassPanel(Modifier.fillMaxWidth()) {
        Row(Modifier.fillMaxWidth().padding(20.dp), verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(12.dp)) {
            Column(Modifier.weight(1f)) {
                Text("Show optional models", style = MaterialTheme.typography.titleMedium)
                Text("Show LFM3 VL 2B, Qwen3.5 2B, and LFM3 VL 2B Q8 in model choices. Balanced, Bonsai 2, High Quality, and Ultra Efficient 9B stay available. Downloads still require your approval.",
                    style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
            }
            Switch(enabled, { OptionalModelSettings.setEnabled(context, it) }, modifier = Modifier.testTag("show-optional-models"))
        }
    }
}

@Composable
private fun SettingsSubmenu(category: Category, onClick: () -> Unit) {
    Row(Modifier.fillMaxWidth().heightIn(min = 64.dp).clickable(role = Role.Button, onClick = onClick).padding(16.dp),
        verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp)) {
        Icon(category.icon, null, Modifier.size(24.dp), tint = MaterialTheme.colorScheme.primary)
        Column(Modifier.weight(1f)) {
            Text(category.name, style = MaterialTheme.typography.titleMedium)
            Text(category.detail, style = MaterialTheme.typography.bodySmall)
        }
        Icon(Icons.AutoMirrored.Filled.KeyboardArrowRight, null, Modifier.size(22.dp))
    }
}

@Composable
private fun RippleCredits() {
    val context = LocalContext.current
    GlassPanel(Modifier.fillMaxWidth()) {
        Column(Modifier.padding(22.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
            Text("Ripple", style = MaterialTheme.typography.titleLarge)
            Text("PlasticBuild · Ripple development, customization and branding.")
            Text("Ripple application code is GPL-3.0-or-later. Required copyright, license and source notices are retained in the source distribution and bundled notices.")
            Text("Libraries & model contributors", style = MaterialTheme.typography.titleMedium)
            Text("Local image grounding uses LOCUS by Muhammad Talha and Qwen3-VL by the Qwen team, under Apache 2.0. Its Rust runtime uses mistral.rs and Candle; preprocessing retains PyTorch attribution. Model files are an optional direct download from Hugging Face.", style = MaterialTheme.typography.bodyMedium)
            Text("AndroidX, Kotlin, Material, ML Kit, Tesseract, llama.cpp, whisper.cpp, MapLibre, LiteRT, PDFBox-Android, Apache PDFBox, OkHttp, Okio, Mozilla GeckoView and their contributors power Ripple. Library and model licenses remain their respective licenses; bundled notices ship with the app. Optional downloaded models have separate license terms.", style = MaterialTheme.typography.bodyMedium)
            Text("Map data © OpenStreetMap contributors. Basemap and map-library attribution is also shown with the map.", style = MaterialTheme.typography.bodySmall)
        }
    }
}

@Composable
private fun BackgroundResponseToggle() {
    val context = LocalContext.current
    val preferences = remember(context) { context.getSharedPreferences("circle_custom", Context.MODE_PRIVATE) }
    var enabled by remember(preferences) { mutableStateOf(BackgroundResponseSettings.enabled(context)) }
    DisposableEffect(preferences) {
        val listener = SharedPreferences.OnSharedPreferenceChangeListener { _, key ->
            if (key == null || key == BackgroundResponseSettings.KEY) enabled = BackgroundResponseSettings.enabled(context)
        }
        preferences.registerOnSharedPreferenceChangeListener(listener)
        onDispose { preferences.unregisterOnSharedPreferenceChangeListener(listener) }
    }
    GlassPanel(Modifier.fillMaxWidth()) {
        Row(Modifier.padding(20.dp), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp)) {
            Column(Modifier.weight(1f)) {
                Text("Finish responses in background", style = MaterialTheme.typography.titleMedium)
                Text("Let an already submitted chat response finish after you leave Ripple, with up to 150 seconds spent outside Ripple per response. Returning to Ripple pauses this budget; an expired response needs Retry. A visible notification offers Stop. This can use battery; Android may stop it. Maps and location requests pause when you leave. Voice listening and automatic screen analysis keep their separate controls.", style = MaterialTheme.typography.bodySmall)
            }
            Switch(enabled, onCheckedChange = { BackgroundResponseSettings.setEnabled(context, it) }, modifier = Modifier.semantics { contentDescription = "Finish responses in background" })
        }
    }
}

private const val NAVIGATION_LABELS_KEY = "show_home_navigation_labels"

@Composable
private fun ManualOnlineSettings() {
    val context = LocalContext.current
    val revision by ChatRoutingSettings.revision.collectAsState()
    val localOnly = remember(revision) { ChatRoutingSettings.localOnly(context) }
    GlassPanel(Modifier.fillMaxWidth(), radius = 24) {
        Row(Modifier.fillMaxWidth().padding(20.dp), verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(12.dp)) {
            Column(Modifier.weight(1f)) {
                Text("Local only", style = MaterialTheme.typography.titleMedium)
                Text("Online selections wait until you press Send. Automatic online processing and help stay off.", style = MaterialTheme.typography.bodySmall)
            }
            Switch(localOnly, onCheckedChange = { ChatRoutingSettings.setLocalOnly(context, it) },
                modifier = Modifier.semantics { contentDescription = "Local only: require manual online Send" })
        }
    }
}

@Composable
private fun navigationLabelsEnabled(): Boolean {
    val context = LocalContext.current
    val prefs = remember(context) { context.getSharedPreferences("circle_custom", Context.MODE_PRIVATE) }
    var enabled by remember(prefs) { mutableStateOf(prefs.getBoolean(NAVIGATION_LABELS_KEY, false)) }
    DisposableEffect(prefs) {
        val listener = SharedPreferences.OnSharedPreferenceChangeListener { _, key ->
            if (key == NAVIGATION_LABELS_KEY) enabled = prefs.getBoolean(NAVIGATION_LABELS_KEY, false)
        }
        prefs.registerOnSharedPreferenceChangeListener(listener)
        enabled = prefs.getBoolean(NAVIGATION_LABELS_KEY, false)
        onDispose { prefs.unregisterOnSharedPreferenceChangeListener(listener) }
    }
    return enabled
}

@Composable
private fun NavigationAppearanceSettings() {
    val context = LocalContext.current
    val labels = navigationLabelsEnabled()
    GlassPanel(Modifier.fillMaxWidth()) {
        Column(Modifier.padding(20.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Text("Appearance", style = MaterialTheme.typography.titleMedium)
            Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                Column(Modifier.weight(1f).padding(end = 12.dp)) {
                    Text("Show navigation labels", style = MaterialTheme.typography.bodyLarge)
                    Text("Hide the History, Chat and Snapshots labels for a smaller bottom bar.", style = MaterialTheme.typography.bodySmall)
                }
                Switch(labels, onCheckedChange = {
                    context.getSharedPreferences("circle_custom", Context.MODE_PRIVATE).edit().putBoolean(NAVIGATION_LABELS_KEY, it).apply()
                }, modifier = Modifier.semantics { contentDescription = "Show navigation labels" })
            }
            HorizontalDivider(Modifier.padding(vertical = 8.dp))
            LauncherIconPicker()
        }
    }
}

@Composable
private fun EngineSettings() {
    val context = LocalContext.current
    val prefs = remember(context) { context.getSharedPreferences("ui_prefs", Context.MODE_PRIVATE) }
    val custom = remember(context) { context.getSharedPreferences("circle_custom", Context.MODE_PRIVATE) }
    var revision by remember { mutableIntStateOf(0) }
    DisposableEffect(prefs, custom) {
        val listener = SharedPreferences.OnSharedPreferenceChangeListener { _, key -> if (key == CustomBrowserEngines.KEY || key == "search_engine_order" || key?.startsWith("engine_enabled_") == true) revision++ }
        prefs.registerOnSharedPreferenceChangeListener(listener); custom.registerOnSharedPreferenceChangeListener(listener)
        onDispose { prefs.unregisterOnSharedPreferenceChangeListener(listener); custom.unregisterOnSharedPreferenceChangeListener(listener) }
    }
    val providerRecords by ProviderRegistry.records.collectAsStateWithLifecycle()
    val order = remember(revision, providerRecords) { EngineSupport.orderedNames(context) }
    val startsCircle = order.firstOrNull { EngineSupport.enabled(context, it) }
    fun move(from: Int, to: Int) {
        if (from !in order.indices || to !in order.indices) return
        val next = order.toMutableList().apply { add(to, removeAt(from)) }
        prefs.edit().putString("search_engine_order", next.joinToString(",")).apply()
    }
    CustomBrowserEngineSettings()
    Text("The first enabled engine starts a new Circle to Search. Use the arrows to change the order.", style = MaterialTheme.typography.bodyMedium)
    Text("Brave AI researches current web sources. Selected photos go directly to Brave according to your Online photo-sharing settings. Local only requires an explicit Send; Ghost keeps original screen images on your device.", style = MaterialTheme.typography.bodySmall)
    GlassPanel(Modifier.fillMaxWidth()) {
        order.forEachIndexed { index, name ->
            Row(Modifier.fillMaxWidth().padding(horizontal = 14.dp, vertical = 4.dp), verticalAlignment = Alignment.CenterVertically) {
                val label = EngineSupport.label(name)
                Column(Modifier.weight(1f)) {
                    Text(label, style = MaterialTheme.typography.titleMedium)
                    if (name == startsCircle) Text("Starts Circle to Search", style = MaterialTheme.typography.bodySmall)
                }
                if (!CustomBrowserEngines.isId(name)) Switch(EngineSupport.enabled(context, name), { enabled -> if (!EngineSupport.setEnabled(context, name, enabled)) android.widget.Toast.makeText(context, "Keep at least one search engine enabled", android.widget.Toast.LENGTH_SHORT).show() }, Modifier.semantics { contentDescription = "Enable $label" })
                IconButton(onClick = { move(index, index - 1) }, enabled = index > 0) { Icon(Icons.Default.KeyboardArrowUp, "Move $label up") }
                IconButton(onClick = { move(index, index + 1) }, enabled = index < order.lastIndex) { Icon(Icons.Default.KeyboardArrowDown, "Move $label down") }
            }
        }
    }
}

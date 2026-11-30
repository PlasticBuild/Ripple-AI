package com.plasticbuild.ripple

import com.plasticbuild.ripple.ui.BlurredAlertDialog as AlertDialog

import android.content.SharedPreferences
import androidx.compose.foundation.layout.*
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.platform.LocalSoftwareKeyboardController
import androidx.compose.ui.platform.testTag
import com.plasticbuild.ripple.ui.ComposerProviderPicker
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.plasticbuild.ripple.ui.ChatTransferDialog
import com.plasticbuild.ripple.ui.FusionDownloadDialog
import com.plasticbuild.ripple.ui.rememberLocalModelReadiness
import com.plasticbuild.ripple.ui.ProviderModelDialog
import com.plasticbuild.ripple.ui.ProviderSelectionMenu
import com.plasticbuild.ripple.ui.LocalThinkingModeMenuRow
import com.plasticbuild.ripple.ui.captureChrome
import com.plasticbuild.ripple.ui.theme.InterfaceProminence
import com.plasticbuild.ripple.ui.theme.interfaceSurface

/** Proposed choice stays unsent; local preparation is applied only after a validated session transfer. */
internal data class AssistantProviderChoice(val provider: ChatProvider, val fusion: Boolean = false, val profileId: String? = null, val automatic: Boolean = false,
    val review: AgentTransferReview? = null) {
    fun title(): String = if (provider == ChatProvider.LOCAL) {
        if (fusion) "Fusion" else if (automatic) "Local AI · Automatic" else profileId?.let { id -> LocalModelManager.profiles.firstOrNull { it.id == id }?.let { "Local AI · ${it.title}" } } ?: "Local AI"
    } else provider.title

    /** Changing Fusion stops preparation, so settle it before starting an explicit manual load. */
    internal fun applyLocalSelection(setFusion: (Boolean) -> Unit, selectAutomatic: () -> Unit,
        selectAndPrepare: (String) -> Unit) {
        if (provider != ChatProvider.LOCAL) return
        setFusion(fusion)
        if (fusion) return
        if (automatic) selectAutomatic() else profileId?.let(selectAndPrepare)
    }
}

/** Reflect cooperation policies without merging them with local Fusion selection. */
@Composable
internal fun rememberMultiModelActive(provider: ChatProvider): Boolean {
    val context = LocalContext.current
    var revision by remember { mutableIntStateOf(0) }
    DisposableEffect(context) {
        val prefs = context.getSharedPreferences("circle_custom", 0)
        val listener = SharedPreferences.OnSharedPreferenceChangeListener { _, key ->
            if (key in setOf(AssistantHelpSettings.LOCAL_KEY, AssistantHelpSettings.ONLINE_KEY,
                    PrivacyProcessingSettings.KEY, ChatRoutingSettings.LOCAL_ONLY_KEY)) revision++
        }
        prefs.registerOnSharedPreferenceChangeListener(listener)
        onDispose { prefs.unregisterOnSharedPreferenceChangeListener(listener) }
    }
    return remember(context, provider, revision) { AssistantHelpSettings.multiModelActive(context, provider) }
}

@Composable
internal fun AssistantProviderPicker(conversation: LumoConversation?, busy: Boolean,
    onInteraction: () -> Unit, onChoose: (AssistantProviderChoice, Boolean) -> Unit, onOpenSettings: () -> Unit,
    localModelsOnly: Boolean = false, modifier: Modifier = Modifier.fillMaxWidth(), compactLabel: Boolean = false,
    inlineComposer: Boolean = false, providerLocked: Boolean = false,
    onReviewedContinue: ((AssistantProviderChoice) -> Unit)? = null,
    composerActions: @Composable RowScope.() -> Unit = {}) {
    val context = LocalContext.current
    val focus = LocalFocusManager.current
    val keyboard = LocalSoftwareKeyboardController.current
    val records by ProviderRegistry.records.collectAsStateWithLifecycle()
    val fusionRevision by LocalFusion.revision.collectAsStateWithLifecycle()
    val routingRevision by ChatRoutingSettings.revision.collectAsStateWithLifecycle()
    val modelState by LocalModelManager.status.collectAsStateWithLifecycle()
    val selectionRevision by LocalModelManager.selectionRevision.collectAsStateWithLifecycle()
    val visibilityRevision by OptionalModelSettings.revision.collectAsStateWithLifecycle()
    val fusion = remember(fusionRevision) { LocalFusion.enabled(context) }
    val localOnly = remember(routingRevision) { ChatRoutingSettings.localOnly(context) }
    val profile = remember(modelState.profileId, selectionRevision, fusionRevision) { LocalModelManager.selectedProfile(context) }
    val automatic = remember(selectionRevision, profile.id) { LocalModelManager.automatic(context) }
    val readiness = rememberLocalModelReadiness(if (automatic) "automatic" else profile.id, records.mapNotNull { it.localModelId.takeIf(String::isNotBlank) }.toSet())
    val modelChoices = remember(context, visibilityRevision, readiness) {
        OptionalModelSettings.chatChoices(OptionalModelSettings.enabled(context), readiness)
    }
    val selected = conversation?.provider ?: ChatProvider.LOCAL
    val multiModel = rememberMultiModelActive(selected)
    val lumoRevision by LumoModelSettings.revision.collectAsStateWithLifecycle()
    val lumoModel = remember(lumoRevision) { LumoModelSettings.get(context) }
    val duckRevision by DuckAiSettings.revision.collectAsStateWithLifecycle()
    val duckModel = remember(duckRevision) { DuckAiWebsiteContract.models.firstOrNull { it.id == DuckAiSettings.model(context) } }
    var expanded by remember(conversation) { mutableStateOf(false) }
    var proposed by remember(conversation) { mutableStateOf<AssistantProviderChoice?>(null) }
    var fusionOffer by remember { mutableStateOf(false) }
    var needsModel by remember { mutableStateOf(false) }
    var choosingModel by remember { mutableStateOf<ProviderRecord?>(null) }
    LaunchedEffect(Unit) { runCatching { ProviderRegistry.refresh(context) } }
    LaunchedEffect(busy) { if (busy) expanded = false }
    val current = AssistantProviderChoice(selected, selected == ChatProvider.LOCAL && fusion,
        profile.id.takeIf { selected == ChatProvider.LOCAL && !fusion && !automatic }, selected == ChatProvider.LOCAL && !fusion && automatic)
    fun choose(choice: AssistantProviderChoice) {
        if (busy || conversation == null || localModelsOnly && choice.provider != ChatProvider.LOCAL ||
            providerLocked && choice.provider != selected) return
        onInteraction(); expanded = false
        if (choice == current) return
        if (choice.fusion && readiness != null && !readiness.usable("automatic", fusion = true)) {
            fusionOffer = true; return
        }
        if (selected == choice.provider || !conversation.needsProviderTransferChoice()) onChoose(choice, true) else proposed = choice
    }
    val classic = LocalInterfaceTheme.current == ThemeStyle.CLASSIC
    val selector: @Composable () -> Unit = {
        TextButton(onClick = {
            if (!busy) onInteraction()
            if (inlineComposer && !expanded) { focus.clearFocus(); keyboard?.hide() }
            expanded = !expanded
        }, enabled = !busy || selected.isLocal,
            contentPadding = if (compactLabel || inlineComposer) PaddingValues(horizontal = 8.dp, vertical = 8.dp) else ButtonDefaults.TextButtonContentPadding,
            modifier = Modifier.heightIn(min = 48.dp).then(if (inlineComposer) Modifier else if (compactLabel) Modifier.captureChrome(20.dp)
                else if (classic) Modifier else Modifier.interfaceSurface(20.dp, InterfaceProminence.CONTROL))
                .testTag("assistant-model-selector").semantics {
                    contentDescription = "${current.title()}${if (multiModel) ", Multi model mode" else ""}, ${if (selected.isLocal) "local" else "online"}, choose assistant${if (inlineComposer) "" else " dropdown"}"
                    stateDescription = if (expanded) "Expanded" else "Collapsed"
                }) {
            if (!compactLabel && !inlineComposer) {
                Icon(if (selected.isLocal) Icons.Default.PhoneAndroid else Icons.Default.CloudQueue, null, Modifier.size(18.dp))
                Spacer(Modifier.width(8.dp))
            }
            val label = if (selected == ChatProvider.DUCK) "Duck.ai · " + (duckModel?.title ?: "Choose model") else if (selected == ChatProvider.LUMO) lumoModel.title else if (compactLabel && selected == ChatProvider.LOCAL) { if (fusion) "Fusion" else if (automatic) "Automatic" else profile.title } else current.title()
            Text(label + if (multiModel) " · Multi model" else "", Modifier.weight(1f, fill = false),
                style = if (inlineComposer) MaterialTheme.typography.titleSmall else LocalTextStyle.current,
                maxLines = 1, overflow = TextOverflow.Ellipsis)
            Spacer(Modifier.width(if (compactLabel) 4.dp else 8.dp))
            Icon(if (expanded) Icons.Default.ExpandLess else Icons.Default.ExpandMore, null, Modifier.size(if (inlineComposer) 18.dp else 24.dp))
        }
    }
    val choices: @Composable ColumnScope.() -> Unit = {
            if (selected.isLocal) {
                LocalThinkingModeMenuRow { if (!busy) onInteraction() }
                HorizontalDivider()
            }
            records.firstOrNull { it.id == selected.key }?.let { record ->
                com.plasticbuild.ripple.ui.ProviderCapabilityLine(record, Modifier.padding(horizontal = 16.dp, vertical = 8.dp))
                HorizontalDivider()
            }
            Row(Modifier.padding(horizontal = 16.dp, vertical = 8.dp), verticalAlignment = Alignment.CenterVertically) {
                Column(Modifier.weight(1f)) {
                    Text("Local only", style = MaterialTheme.typography.titleSmall)
                    Text("Online requests wait for you to press Send", style = MaterialTheme.typography.bodySmall)
                }
                Switch(localOnly, onCheckedChange = { onInteraction(); ChatRoutingSettings.setLocalOnly(context, it) },
                    modifier = Modifier.semantics { contentDescription = "Local only: require manual online Send" })
            }
            HorizontalDivider()
            if (!providerLocked || selected == ChatProvider.LOCAL) {
            DropdownMenuItem(text = { Column { Text("Fusion"); Text("Choose among installed local models", style = MaterialTheme.typography.bodySmall) } },
                enabled = !busy && readiness != null, leadingIcon = { Icon(Icons.Default.AutoAwesome, null) },
                trailingIcon = { if (current.fusion) Icon(Icons.Default.Check, "Selected") },
                onClick = { choose(AssistantProviderChoice(ChatProvider.LOCAL, fusion = true)) })
            if (selected == ChatProvider.LOCAL) {
                LocalModelPreferenceMenu(fusion, !busy && readiness != null, readiness) { onInteraction(); expanded = false }
                if (fusion) DropdownMenuItem(text = { Text("Use single model mode") }, enabled = !busy,
                    onClick = { onInteraction(); LocalFusion.setEnabled(context, false); expanded = false })
            } else {
            DropdownMenuItem(text = { Column {
                Text("Local AI · Automatic")
                Text("Choose a suitable installed pack", style = MaterialTheme.typography.bodySmall)
            } }, enabled = !busy && readiness != null, leadingIcon = { Icon(Icons.Default.PhoneAndroid, null) },
                onClick = { if (readiness?.usable("automatic", false) == true) choose(AssistantProviderChoice(ChatProvider.LOCAL, automatic = true))
                    else { onInteraction(); expanded = false; needsModel = true } })
            modelChoices.forEach { item ->
                DropdownMenuItem(text = { Column {
                    Text("Local AI · ${item.title}")
                    Text(item.modelName + if (item.optionalLarge) " · Optional larger pack" else "", style = MaterialTheme.typography.bodySmall)
                } },
                    enabled = !busy && readiness != null, leadingIcon = { Icon(Icons.Default.PhoneAndroid, null) },
                    trailingIcon = { if (selected == ChatProvider.LOCAL && !fusion && profile.id == item.id) Icon(Icons.Default.Check, "Selected") },
                    onClick = { choose(AssistantProviderChoice(ChatProvider.LOCAL, profileId = item.id)) })
            }
            }
            }
            records.filter { !providerLocked && !localModelsOnly && it.enabled && it.provider != ChatProvider.LOCAL &&
                OptionalModelSettings.chatProviderVisible(it, readiness) }.forEach { record ->
                DropdownMenuItem(text = { Column {
                    Text(record.title)
                    Text(if (record.kind == ProviderKind.LOCAL) "Offline · imported model" else if (record.kind == ProviderKind.GOOGLE_WEBSITE) "Website chat" else if (record.kind == ProviderKind.DUCK_WEBSITE) "Website chat · six models" else if (record.userOwnedServer) "Your server · off device" + (if (localOnly) " · manual Send" else "") else if (localOnly) "Online · manual Send" else "Online", style = MaterialTheme.typography.bodySmall)
                } }, enabled = !busy, leadingIcon = { Icon(if (record.kind == ProviderKind.LOCAL) Icons.Default.PhoneAndroid else Icons.Default.CloudQueue, null) },
                    trailingIcon = { if (selected == record.provider) Icon(Icons.Default.Check, "Selected") }, onClick = {
                        if (record.kind == ProviderKind.LOCAL && readiness?.installedImports?.contains(record.localModelId) != true) {
                            onInteraction(); expanded = false; needsModel = true
                        } else choose(AssistantProviderChoice(record.provider))
                    })
            }
            HorizontalDivider()
            if (selected == ChatProvider.LUMO) {
                Text("Lumo model", Modifier.padding(horizontal = 12.dp, vertical = 4.dp), style = MaterialTheme.typography.labelLarge)
                LumoModelMenu(!busy) { onInteraction(); expanded = false }
                HorizontalDivider()
            }
            if (selected == ChatProvider.DUCK) {
                Text("Duck.ai model", Modifier.padding(horizontal = 12.dp, vertical = 4.dp), style = MaterialTheme.typography.labelLarge)
                DuckAiModelMenu(!busy) { onInteraction(); expanded = false }
                HorizontalDivider()
            }
            records.firstOrNull { it.provider == selected && it.kind !in setOf(ProviderKind.LOCAL, ProviderKind.LUMO, ProviderKind.BRAVE_WEBSITE, ProviderKind.GOOGLE_WEBSITE, ProviderKind.DUCK_WEBSITE) }?.let { record ->
                DropdownMenuItem(text = { Column {
                    Text("${record.title} model")
                    Text(record.effectiveModel + if (record.preferredModel.isNotBlank()) " · Preferred" else "", style = MaterialTheme.typography.bodySmall)
                } }, enabled = !busy, onClick = { onInteraction(); expanded = false; choosingModel = record })
            }
            DropdownMenuItem(text = { Column {
                Text(if (localModelsOnly) "Model settings" else "Models and Multi model settings")
                if (!localModelsOnly) Text(if (multiModel) "Cooperation enabled for this assistant" else "Configure local + online cooperation", style = MaterialTheme.typography.bodySmall)
            } }, leadingIcon = { Icon(Icons.Default.Settings, null) },
                onClick = { onInteraction(); expanded = false; onOpenSettings() })
    }
    if (inlineComposer) ComposerProviderPicker(modifier.testTag("overlay-composer-model-picker"), expanded = expanded,
        onDismiss = { expanded = false }, controls = { Box(Modifier.weight(1f)) { selector() }; composerActions() }, choices = choices)
    else Box(modifier) {
        selector()
        ProviderSelectionMenu(expanded, onDismiss = { expanded = false }, content = choices)
    }
    if (fusionOffer) readiness?.let { ready ->
        fun proceed(download: Boolean) {
            fusionOffer = false
            if (busy || conversation == null) return
            if (download) LocalModelManager.downloadAll(context)
            val choice = AssistantProviderChoice(ChatProvider.LOCAL, fusion = true)
            if (selected == ChatProvider.LOCAL || !conversation.needsProviderTransferChoice()) onChoose(choice, true) else proposed = choice
        }
        FusionDownloadDialog(LocalModelManager.standardProfiles.filter { it.id !in ready.installedProfiles }, ready.installedProfiles.isNotEmpty(),
            onDownload = { proceed(true) }, onContinue = { fusionOffer = false }, onDismiss = { fusionOffer = false })
    }
    proposed?.let { choice ->
        val available = !busy && records.any { it.id == choice.provider.key && it.enabled }
        fun apply(continueChat: Boolean, review: AgentTransferReview? = null) {
            if (available) {
                val reviewed = onReviewedContinue
                if (continueChat && choice.provider in setOf(ChatProvider.GOOGLE, ChatProvider.DUCK) && reviewed != null) reviewed(choice.copy(review = review))
                else onChoose(choice.copy(review = review), continueChat)
            }
            proposed = null
        }
        key(choice) {
            ChatTransferDialog(title = "Switch to ${choice.title()}?",
                explanation = if (choice.provider.isLocal) "Bring your messages and photos, or start fresh. The original chat stays in history."
                    else if (choice.provider == ChatProvider.DUCK) "Continue approves this visible text as context for your next Duck.ai Send. New chat starts without this history. Duck.ai’s Terms stay under your control on its website; nothing is accepted or sent while switching. Unsupported attachments stay in Ripple."
                    else if (choice.provider == ChatProvider.GOOGLE) "Continue keeps this conversation and approves its visible text as context for your next Google AI Send. New chat starts without this history. Supported latest-turn photos use Google’s real upload form; unsupported files stay in Ripple. Nothing is sent while switching."
                    else if (choice.provider == ChatProvider.BRAVE) "Keep your native messages and attachments, or start fresh. Brave AI receives the visible text of each new message, and of earlier messages only as your online review settings allow. A single photo attached to a new message can be uploaded as a re-encoded copy, never in Ghost; earlier attachments and other files stay in Ripple. Nothing is sent when switching."
                    else "Bring your messages and photos, or start fresh. Nothing is sent to ${choice.provider.title} until you press Send. Automatic speech submission stops when you switch.",
                canContinue = available && (conversation?.messages?.isNotEmpty() == true || conversation?.stagedAttachments?.isNotEmpty() == true || conversation?.draft?.isNotBlank() == true),
                canStartNew = available, onDismiss = { proposed = null }, onContinue = { apply(true) }, onNewChat = { apply(false) },
                previewHistory = conversation?.historyMessages(), onReviewedContinue = { apply(true, it) })
        }
    }
    if (needsModel) AlertDialog(onDismissRequest = { needsModel = false }, title = { Text("Set up Local AI") },
        text = { Text("Download a local model or restore the imported model in Settings. Selecting a model never downloads it automatically.") },
        confirmButton = { TextButton(onClick = { needsModel = false; onOpenSettings() }) { Text("Model settings") } },
        dismissButton = { TextButton(onClick = { needsModel = false }) { Text("Later") } })
    choosingModel?.let { record -> ProviderModelDialog(record) { choosingModel = null } }
}

/* PlasticBuild additions, GPL-3.0-or-later. */
package com.plasticbuild.ripple.ui

import com.plasticbuild.ripple.ui.BlurredAlertDialog as AlertDialog

import android.content.SharedPreferences
import androidx.compose.foundation.clickable
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.launch
import java.io.IOException
import com.plasticbuild.ripple.*

@Composable
@OptIn(ExperimentalLayoutApi::class)
internal fun ChatProviderPicker(modifier: Modifier = Modifier, expanded: Boolean,
    onExpandedChange: (Boolean) -> Unit, onOpenSettings: () -> Unit,
    inlineComposer: Boolean = false, composerActions: @Composable RowScope.() -> Unit = {}) {
    val context = LocalContext.current
    val records by ProviderRegistry.records.collectAsStateWithLifecycle()
    val readiness = rememberLocalModelReadiness(importedIds = records.mapNotNull {
        it.localModelId.takeIf(String::isNotBlank) }.toSet())
    val fusionRevision by LocalFusion.revision.collectAsStateWithLifecycle()
    val routingRevision by ChatRoutingSettings.revision.collectAsStateWithLifecycle()
    val fusion = remember(fusionRevision) { LocalFusion.enabled(context) }
    val localOnly = remember(routingRevision) { ChatRoutingSettings.localOnly(context) }
    LaunchedEffect(Unit) { runCatching { ProviderRegistry.refresh(context) } }
    val selected = LumoSupport.currentHomeProvider()
    val multiModel = rememberMultiModelActive(selected)
    var proposed by remember { mutableStateOf<ChatProviderSelection?>(null) }
    var needsModel by remember { mutableStateOf(false) }
    var fusionOffer by rememberSaveable { mutableStateOf(false) }
    var choosingModel by remember { mutableStateOf<ProviderRecord?>(null) }
    val currentChat = LumoSupport.currentHomeId()?.let { LumoSupport.conversation(LumoSupport.homeUrl(context)) }
    val canSwitch = !LumoSupport.homeLoading && currentChat?.busy != true
    val lumoRevision by LumoModelSettings.revision.collectAsStateWithLifecycle()
    val lumoModel = remember(lumoRevision) { LumoModelSettings.get(context) }
    val duckRevision by DuckAiSettings.revision.collectAsStateWithLifecycle()
    val duckModel = remember(duckRevision) { DuckAiWebsiteContract.models.firstOrNull { it.id == DuckAiSettings.model(context) } }
    val title = if (selected == ChatProvider.LOCAL && fusion) "Fusion" else if (selected == ChatProvider.LUMO) lumoModel.title else if (selected == ChatProvider.DUCK) "Duck.ai · " + (duckModel?.title ?: "Choose model") else selected.title
    fun applyChoice(choice: ChatProviderSelection) {
        if (selected == choice.provider) {
            if (selected == ChatProvider.LOCAL) LocalFusion.setEnabled(context, choice.fusion)
        } else if (currentChat?.needsProviderTransferChoice() != true) {
            // Continue preserves unsent drafts/files, but never starts a request.
            LumoSupport.changeHomeProvider(context, choice.provider, continueChat = true,
                fusion = choice.fusion.takeIf { choice.provider == ChatProvider.LOCAL })
        } else proposed = choice
    }
    fun choose(choice: ChatProviderSelection) {
        if (!canSwitch) return
        onExpandedChange(false)
        val record = records.firstOrNull { it.id == choice.provider.key } ?: return
        val fusionReady = { LocalModelCatalog.fusionReady(LocalModelCatalog.fusionCandidates
            .filter { LocalModelManager.installedModel(context, it.id) != null }.map { it.id }.toSet(),
            OptionalModelSettings.enabled(context)) }
        if (choice.fusion && !fusionReady()) { fusionOffer = true; return }
        val available = when {
            record.kind != ProviderKind.LOCAL -> true
            record.localModelId.isNotBlank() -> record.vision && ImportedLocalModels.files(context, record.localModelId) != null
            choice.fusion -> fusionReady()
            LocalModelManager.automatic(context) -> LocalModelManager.profiles.any {
                it.automaticEligible && (OptionalModelSettings.enabled(context) || LocalModelCatalog.defaultModel(it)) &&
                    LocalModelManager.installedModel(context, it.id) != null
            }
            else -> LocalModelManager.installedModel(context, LocalModelManager.selectedProfile(context).id) != null
        }
        if (!available) { needsModel = true; return }
        applyChoice(choice)
    }
    val selector: @Composable () -> Unit = {
        TextButton(onClick = { onExpandedChange(!expanded) }, modifier = Modifier.heightIn(min = 48.dp)
            .testTag("chat-model-selector")
            .semantics {
                contentDescription = "$title${if (multiModel) ", Multi model mode" else ""}, choose assistant${if (inlineComposer) "" else " dropdown"}"
                stateDescription = if (expanded) "Expanded" else "Collapsed"
            }, colors = ButtonDefaults.textButtonColors(contentColor = MaterialTheme.colorScheme.onSurface.copy(alpha = .84f)),
            contentPadding = PaddingValues(horizontal = 10.dp, vertical = 8.dp), shape = RoundedCornerShape(16.dp)) {
            Text(title, Modifier.weight(1f, fill = false), style = MaterialTheme.typography.titleSmall, maxLines = 1, overflow = TextOverflow.Ellipsis)
            if (multiModel) {
                Spacer(Modifier.width(6.dp))
                Text("· Multi model", color = MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = .72f),
                    style = MaterialTheme.typography.labelSmall, maxLines = 1)
            }
            Spacer(Modifier.width(5.dp))
            Icon(if (expanded) Icons.Default.ExpandLess else Icons.Default.ExpandMore, null, Modifier.size(18.dp),
                tint = MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = .72f))
        }
    }
    val choices: @Composable ColumnScope.() -> Unit = {
        records.firstOrNull { it.id == selected.key }?.let { record ->
            ProviderCapabilityLine(record, Modifier.padding(horizontal = 16.dp, vertical = 8.dp))
            HorizontalDivider()
        }
        if (selected.isLocal) {
            LocalThinkingModeMenuRow()
            HorizontalDivider()
        }
        Row(Modifier.padding(horizontal = 16.dp, vertical = 8.dp), verticalAlignment = Alignment.CenterVertically) {
            Column(Modifier.weight(1f)) {
                Text("Local only", style = MaterialTheme.typography.titleSmall)
                Text("Online requests wait for you to press Send", style = MaterialTheme.typography.bodySmall)
            }
            Switch(localOnly, onCheckedChange = { ChatRoutingSettings.setLocalOnly(context, it) },
                modifier = Modifier.semantics { contentDescription = "Local only for chat" })
        }
        HorizontalDivider()
        DropdownMenuItem(text = { Column {
            Text("Fusion")
            Text("Choose among installed local models only", style = MaterialTheme.typography.bodySmall)
        } }, onClick = { choose(ChatProviderSelection(ChatProvider.LOCAL, true)) }, enabled = canSwitch,
            leadingIcon = { Icon(Icons.Default.AutoAwesome, null) },
            trailingIcon = { if (selected == ChatProvider.LOCAL && fusion) Icon(Icons.Default.Check, "Selected") })
        records.filter { it.enabled && (it.provider == ChatProvider.LOCAL ||
            OptionalModelSettings.chatProviderVisible(it, readiness)) }.forEach { record ->
            DropdownMenuItem(text = { Column {
                Text(record.title)
                if (record.provider == ChatProvider.LOCAL) Text("Use your Automatic or saved model selection", style = MaterialTheme.typography.bodySmall)
                else if (record.userOwnedServer) Text("Your server · off device", style = MaterialTheme.typography.bodySmall)
                else if (record.kind == ProviderKind.GOOGLE_WEBSITE) Text("Website chat", style = MaterialTheme.typography.bodySmall)
                else if (record.kind == ProviderKind.DUCK_WEBSITE) Text("Website chat · six models", style = MaterialTheme.typography.bodySmall)
            } }, enabled = canSwitch, onClick = { choose(ChatProviderSelection(record.provider)) },
                leadingIcon = { Icon(if (record.kind == ProviderKind.LOCAL) Icons.Default.PhoneAndroid else Icons.Default.CloudQueue, null) },
                trailingIcon = { if (selected == record.provider && !(selected == ChatProvider.LOCAL && fusion)) Icon(Icons.Default.Check, "Selected") })
        }
        HorizontalDivider()
        if (selected == ChatProvider.LOCAL) {
            LocalModelPreferenceMenu(fusion, canSwitch, readiness) { onExpandedChange(false) }
            if (fusion) DropdownMenuItem(text = { Text("Use single model mode") }, enabled = canSwitch,
                onClick = { LocalFusion.setEnabled(context, false); onExpandedChange(false) })
            HorizontalDivider()
        }
        if (selected == ChatProvider.LUMO) {
            Text("Lumo model", Modifier.padding(horizontal = 12.dp, vertical = 4.dp), style = MaterialTheme.typography.labelLarge)
            LumoModelMenu(canSwitch) { onExpandedChange(false) }
            HorizontalDivider()
        }
        if (selected == ChatProvider.DUCK) {
            Text("Duck.ai model", Modifier.padding(horizontal = 12.dp, vertical = 4.dp), style = MaterialTheme.typography.labelLarge)
            DuckAiModelMenu(canSwitch) { onExpandedChange(false) }
            HorizontalDivider()
        }
        records.firstOrNull { it.provider == selected && it.kind !in setOf(ProviderKind.LOCAL, ProviderKind.LUMO, ProviderKind.BRAVE_WEBSITE, ProviderKind.GOOGLE_WEBSITE, ProviderKind.DUCK_WEBSITE) }?.let { record ->
            DropdownMenuItem(text = { Column {
                Text("${record.title} model")
                Text(record.effectiveModel + if (record.preferredModel.isNotBlank()) " · Preferred" else "", style = MaterialTheme.typography.bodySmall)
            } }, enabled = canSwitch, onClick = { onExpandedChange(false); choosingModel = record })
        }
        DropdownMenuItem(text = { Column {
            Text("Models and Multi model settings")
            Text(if (multiModel) "Cooperation enabled for this assistant" else "Configure local + online cooperation", style = MaterialTheme.typography.bodySmall)
        } }, leadingIcon = { Icon(Icons.Default.Settings, null) },
            onClick = { onExpandedChange(false); onOpenSettings() })
    }
    if (inlineComposer) {
        ComposerProviderPicker(modifier, expanded, onDismiss = { onExpandedChange(false) },
            controls = {
                Box(Modifier.weight(1f).testTag("home-model-picker")) { selector() }
                composerActions()
            }, choices = choices)
    } else Box(modifier) {
        selector()
        ProviderSelectionMenu(expanded, onDismiss = { onExpandedChange(false) }, content = choices)
    }
    if (fusionOffer) {
        val missing = readiness?.let { ready -> LocalModelManager.standardProfiles.filter { it.id !in ready.installedProfiles } }
        fun proceed(download: Boolean) {
            fusionOffer = false
            if (!canSwitch) return
            if (download) LocalModelManager.downloadAll(context)
            applyChoice(ChatProviderSelection(ChatProvider.LOCAL, true))
        }
        if (missing != null) FusionDownloadDialog(missing, readiness?.installedProfiles?.isNotEmpty() == true,
            onDownload = { proceed(true) }, onContinue = { fusionOffer = false }, onDismiss = { fusionOffer = false })
    }
    proposed?.let { choice ->
        val provider = choice.provider
        val allowed = canSwitch && records.any { it.id == provider.key && it.enabled }
        fun change(continueChat: Boolean, review: AgentTransferReview? = null) {
            if (canSwitch && ProviderRegistry.records.value.any { it.id == provider.key && it.enabled })
                LumoSupport.changeHomeProvider(context, provider, continueChat, if (provider == ChatProvider.LOCAL) choice.fusion else null,
                    reviewedWebsiteHistory = continueChat && provider in setOf(ChatProvider.GOOGLE, ChatProvider.DUCK), review = review)
            proposed = null
        }
        key(choice) {
            ChatTransferDialog(title = "Switch to ${if (choice.fusion) "Fusion" else provider.title}?",
                explanation = if (provider == ChatProvider.DUCK) "Continue approves this visible text as context for your next Duck.ai Send. New chat starts without this history. Duck.ai’s Terms stay under your control on its website; nothing is accepted or sent while switching. Unsupported attachments stay in Ripple."
                    else if (provider == ChatProvider.GOOGLE) "Continue keeps this conversation and approves its visible text as context for your next Google AI Send. New chat starts without this history. Supported latest-turn photos use Google’s real upload form; unsupported files stay in Ripple. Nothing is sent while switching."
                    else if (!provider.isLocal) "Bring your messages and photos, or start fresh. History is sent to ${provider.title} only when you send your next message." else "Bring your messages and photos, or start fresh. The original chat stays in history.",
                canContinue = allowed && (currentChat?.messages?.isNotEmpty() == true || currentChat?.stagedAttachments?.isNotEmpty() == true || currentChat?.draft?.isNotBlank() == true),
                canStartNew = allowed, onDismiss = { proposed = null }, onContinue = { change(true) }, onNewChat = { change(false) },
                previewHistory = currentChat?.historyMessages(), onReviewedContinue = { change(true, it) })
        }
    }
    if (needsModel) AlertDialog(onDismissRequest = { needsModel = false }, title = { Text("Set up on-device AI") }, text = {
        Text("Choose and download a Local AI model first. Fast is the smallest option. Chat model choices show downloaded chat-and-photo packs. Enable Show optional models in Developer options to download extra packs from model settings.")
    }, confirmButton = { TextButton(onClick = { needsModel = false; onOpenSettings() }) { Text("Model settings") } }, dismissButton = { TextButton(onClick = { needsModel = false }) { Text("Later") } })
    choosingModel?.let { record -> ProviderModelDialog(record) { choosingModel = null } }
}

private data class ChatProviderSelection(val provider: ChatProvider, val fusion: Boolean = false)

@Composable
internal fun LocalAiSettings() {
    val context = LocalContext.current
    val records by ProviderRegistry.records.collectAsStateWithLifecycle()
    val state by LocalModelManager.status.collectAsStateWithLifecycle()
    val downloadPlan by LocalModelManager.downloadPlan.collectAsStateWithLifecycle()
    val localStopped by LocalVisionRuntime.paused.collectAsStateWithLifecycle()
    val fusionRevision by LocalFusion.revision.collectAsStateWithLifecycle()
    val selectionRevision by LocalModelManager.selectionRevision.collectAsStateWithLifecycle()
    val visibilityRevision by OptionalModelSettings.revision.collectAsStateWithLifecycle()
    val lastUsed by LocalModelManager.lastUsedModel.collectAsStateWithLifecycle()
    val fusion = remember(fusionRevision) { LocalFusion.enabled(context) }
    var defaultProvider by remember { mutableStateOf(LocalAiPreferences.provider(context)) }
    var confirmDelete by remember { mutableStateOf<Pair<String, Boolean>?>(null) }
    var removalError by remember { mutableStateOf<String?>(null) }
    val modelRemovalScope = rememberCoroutineScope()
    var showDetails by remember { mutableStateOf(false) }
    var fusionOffer by rememberSaveable { mutableStateOf(false) }
    var downloadAllOffer by rememberSaveable { mutableStateOf(false) }
    var objectDetection by remember { mutableStateOf(ObjectDetectionSettings.enabled(context)) }
    var detectorProfile by remember { mutableStateOf(ObjectDetectionSettings.profile(context)) }
    LaunchedEffect(Unit) { LocalVisionRuntime.initialize(context); LocalModelManager.refresh(context) }
    val savedProfile = remember(selectionRevision, state.profileId) { LocalModelManager.selectedProfile(context) }
    val automatic = remember(selectionRevision, savedProfile.id) { LocalModelManager.automatic(context) }
    val preferred = remember(fusionRevision) { LocalFusion.preferredProfileId(context) }
    val modelChoices = remember(visibilityRevision, savedProfile.id, automatic, fusion, preferred) {
        OptionalModelSettings.profiles(context, if (fusion) preferred else savedProfile.id.takeUnless { automatic })
    }
    var inspectedProfileId by remember { mutableStateOf(savedProfile.id) }
    val profile = if (fusion || automatic) modelChoices.firstOrNull { it.id == inspectedProfileId } ?: modelChoices.first() else savedProfile
    val readiness = rememberLocalModelReadiness(profile.id, records.mapNotNull { it.localModelId.takeIf(String::isNotBlank) }.toSet())
    val ready = readiness?.installedProfiles?.contains(profile.id) == true
    val missing = readiness?.let { loaded -> LocalModelManager.standardProfiles.filter { it.id !in loaded.installedProfiles } }
    val selectedState = state.takeIf { it.profileId == profile.id }
    val working = selectedState?.phase == LocalModelPhase.DOWNLOADING || selectedState?.phase == LocalModelPhase.VERIFYING
    val queueWorking = downloadPlan.phase == LocalModelDownloadPhase.DOWNLOADING || downloadPlan.phase == LocalModelDownloadPhase.VERIFYING
    val transferWorking = state.phase == LocalModelPhase.DOWNLOADING || state.phase == LocalModelPhase.VERIFYING
    val otherTransfer = LocalModelManager.profiles.firstOrNull { it.id == state.profileId && it.id != profile.id }
        ?.takeIf { transferWorking || state.phase == LocalModelPhase.ERROR ||
            state.phase == LocalModelPhase.IDLE && (state.downloadedBytes > 0L || !state.message.isNullOrBlank()) }
    val otherTransferWorking = otherTransfer != null && transferWorking
    GlassPanel(Modifier.fillMaxWidth()) {
        Column(Modifier.padding(20.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
            Icon(Icons.Default.PhoneAndroid, null, tint = MaterialTheme.colorScheme.primary, modifier = Modifier.size(30.dp))
            Text("Local AI", style = MaterialTheme.typography.titleLarge)
            LocalInferenceSettings()
            HorizontalDivider()
            Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                Column(Modifier.weight(1f)) {
                    Text("Fusion mode", style = MaterialTheme.typography.titleMedium)
                    Text("Choose one installed local model for the task and phone resources. Online cooperation is configured separately in Multi model mode.", style = MaterialTheme.typography.bodySmall)
                }
                Switch(checked = fusion, enabled = fusion || readiness != null, onCheckedChange = { enabled ->
                    val currentReadiness = readiness
                    if (!enabled) LocalFusion.setEnabled(context, false)
                    else if (currentReadiness != null) {
                        if (currentReadiness.usable("automatic", fusion = true,
                            showOptional = OptionalModelSettings.enabled(context))) LocalFusion.setEnabled(context, true)
                        else fusionOffer = true
                    }
                })
            }
            if (fusion) {
                Text("Fusion uses any two or more installed chat-and-photo packs (" + LocalModelCatalog.fusionCandidates
                    .filter { OptionalModelSettings.enabled(context) || LocalModelCatalog.defaultModel(it) }
                    .joinToString { it.title } + "). Text-only and Qualcomm NPU packs stay manual because they cannot answer photo requests. With Thinking mode off, Automatic favors Fast for everyday text and starts with Balanced for factual or explanatory requests when it fits. Complex tasking decisions, Thinking mode and photos keep task-based selection. Your preferred pack is used when installed and safe. Models never run together or download automatically; imported assistants keep their assigned model. Dedicated OCR and translation remain separate.", style = MaterialTheme.typography.bodySmall)
                val coordinator = LocalFusion.bonsaiCoordinatorEnabled(context)
                val bonsaiInstalled = readiness?.installedProfiles?.contains("bonsai2_4b_q2") == true
                Row(Modifier.fillMaxWidth().testTag("fusion-bonsai-coordinator")
                    .toggleable(coordinator, enabled = coordinator || bonsaiInstalled, role = Role.Switch) {
                        LocalFusion.setBonsaiCoordinatorEnabled(context, it)
                    }.padding(vertical = 4.dp), verticalAlignment = Alignment.CenterVertically) {
                    Column(Modifier.weight(1f)) {
                        Text("Bonsai 2 primary with fallback", style = MaterialTheme.typography.titleMedium)
                        Text("On by default. Installed Bonsai 2 answers eligible plain-text Fusion chats first. Its closed simple/complex prepass delegates complex requests to a same-device benchmark-ranked capable pack, and a failure before any answer permits one bounded local retry. Your preferred pack and memory, battery and thermal safeguards still apply. Photos skip the prepass. Online access, tool actions and downloads stay separate.", style = MaterialTheme.typography.bodySmall)
                        if (!bonsaiInstalled) Text("Install the optional Bonsai 2 pack to enable primary routing.", style = MaterialTheme.typography.labelSmall)
                    }
                    Spacer(Modifier.width(12.dp))
                    Switch(coordinator, onCheckedChange = null, enabled = coordinator || bonsaiInstalled)
                }
            }
            if (missing != null) LocalModelDownloads(downloadPlan, missing.isEmpty(),
                onDownloadAll = { downloadAllOffer = true }, onPause = { LocalModelManager.pauseAll() },
                onResume = { LocalModelManager.downloadAll(context) })
            else Text("Checking installed models...", style = MaterialTheme.typography.bodySmall)
            Text(if (fusion) "Choose your preferred Fusion pack below. Automatic follows the available resources; your single-model choice stays saved separately."
                else "With Thinking mode off, Automatic favors Fast for everyday text and starts with Balanced for factual or explanatory requests when installed and safe. Complex tasking decisions, Thinking mode and photos keep task-based selection. One installed pack is enough, or select a specific model. Downloads are optional and stay on this device.")
            lastUsed?.let { used ->
                Text("Last used: ${used.profile.title} · ${used.task.label}" + if (used.fusion) " · Fusion" else "", style = MaterialTheme.typography.labelMedium, color = MaterialTheme.colorScheme.primary)
                Text(used.reason, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
            }
            Row(Modifier.fillMaxWidth().clickable {
                if (fusion) LocalFusion.setPreferredProfile(context, null) else LocalModelManager.selectAutomatic(context)
            }.padding(vertical = 4.dp),
                verticalAlignment = Alignment.CenterVertically) {
                RadioButton(if (fusion) preferred == null else automatic, onClick = null)
                Column(Modifier.padding(start = 8.dp)) {
                    Text("Automatic")
                    if (!fusion) Text("Use an installed pack that fits this phone", style = MaterialTheme.typography.bodySmall)
                }
            }
            LocalAutomaticTaskingSettings(automatic && !fusion)
            modelChoices.forEach { choice ->
                val fusionSelectable = !fusion || choice.automaticEligible
                val installed = readiness?.installedProfiles?.contains(choice.id) == true
                Row(Modifier.fillMaxWidth().clickable {
                    if (fusion) {
                        if (choice.automaticEligible) LocalFusion.setPreferredProfile(context, choice.id)
                        inspectedProfileId = choice.id
                    }
                    else LocalModelManager.selectProfile(context, choice.id)
                }.padding(vertical = 4.dp),
                    verticalAlignment = Alignment.CenterVertically) {
                    RadioButton(selected = if (fusion) preferred == choice.id else !automatic && savedProfile.id == choice.id, onClick = null, enabled = fusionSelectable)
                    Column(Modifier.weight(1f).padding(start = 8.dp)) {
                        Text(choice.title, style = MaterialTheme.typography.titleMedium)
                        Text(choice.modelName, style = MaterialTheme.typography.bodyMedium)
                        Text("${choice.megabytes} MB · " + (if (installed) "Installed" else if (choice.supportsImages) "Chat + vision" else "Text only") +
                            (if (choice.optionalLarge) " · Optional" else "") +
                            (if (!fusionSelectable) " · Manual only (not a Fusion pack)" else ""), style = MaterialTheme.typography.bodySmall)
                    }
                    if (installed) Icon(Icons.Default.CheckCircle, "${choice.title} installed", Modifier.size(20.dp), tint = MaterialTheme.colorScheme.primary)
                }
            }
            // Retired Private AI text packs are not offered as choices, but downloaded files stay manageable.
            val retiredOnPhone = LocalModelCatalog.profiles.filter { LocalModelCatalog.retiredFromChoices(it) &&
                readiness?.installedProfiles?.contains(it.id) == true && !(it.id == savedProfile.id && !automatic && !fusion) }
            if (retiredOnPhone.isNotEmpty()) {
                Text("Retired text packs on this phone", style = MaterialTheme.typography.titleSmall)
                Text("These text-only packs are no longer offered as model choices. Their files stay on this phone until you remove them.", style = MaterialTheme.typography.bodySmall)
                retiredOnPhone.forEach { pack ->
                    Row(Modifier.fillMaxWidth().testTag("retired-pack-${pack.id}"), verticalAlignment = Alignment.CenterVertically) {
                        Text("${pack.title} · ${pack.megabytes} MB", Modifier.weight(1f), style = MaterialTheme.typography.bodyMedium)
                        TextButton(enabled = !transferWorking && !queueWorking, onClick = { confirmDelete = pack.id to false }) { Text("Remove") }
                    }
                }
            }
            Text(profile.summary, style = MaterialTheme.typography.bodyMedium)
            if (profile.minimumMemoryMiB != null) {
                Text("Conservative free-memory budget: ${profile.minimumMemoryMiB} MiB. Ripple checks available memory and heat before loading; this estimate does not guarantee that every device can run the pack.", style = MaterialTheme.typography.bodySmall)
                Text(if (profile.optionalLarge) "Larger packs use more memory and may answer more slowly. Download this pack individually; standard-model downloads never include it. Dedicated OCR and translation remain available without it." else "Quality is part of the standard download and can take part in Fusion with any other installed chat-and-photo pack. It can also run alone when selected and installed. Dedicated OCR and translation remain separate.", style = MaterialTheme.typography.bodySmall)
            }
            else if (profile.id != "quality") Text("These smaller assistants focus on simple chat and photo questions; multilingual and small-text accuracy varies. Use the dedicated OCR and translation tools for reliable text extraction and language packs.", style = MaterialTheme.typography.bodySmall)
            Text(if (fusion) "Changing the preference stops the current local reply. Fusion stays on and uses another installed pack if resources require it. Approved downloads continue."
                else "Changing models stops the current local reply and pauses any model download. Installed packs and saved chats are kept. It never switches to an online service.", style = MaterialTheme.typography.bodySmall)
            otherTransfer?.let { transfer ->
                Text("${transfer.title} download", style = MaterialTheme.typography.titleSmall)
                SetupOptionalModelDownload(transfer, state, queueWorking || transferWorking,
                    onDownload = { LocalModelManager.downloadPack(context, transfer.id) },
                    onPause = { LocalModelManager.cancel() })
            }
            if (readiness == null) {
                // Keep transfer controls available while a changed installation is rechecked.
                if ((queueWorking || working) && !otherTransferWorking) OutlinedButton(onClick = { LocalModelManager.pauseAll() }) { Text("Pause download") }
            } else if (ready) {
                Text(if (profile.supportsImages) "${profile.title} is installed for offline chat and photos" else "${profile.title} is installed for offline text only", style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.primary)
                OutlinedButton(enabled = !transferWorking && !queueWorking,
                    onClick = { confirmDelete = profile.id to false }) { Text("Remove ${profile.title} model") }
            } else if (queueWorking) {
                Text(if (profile.optionalLarge) "Standard packs are downloading. Pause them before downloading ${profile.title} individually."
                    else "${profile.title} is included in the standard model download queue above.", style = MaterialTheme.typography.bodyMedium)
            } else if (otherTransferWorking) {
                Text("${otherTransfer?.title} is downloading. Pause that transfer before downloading ${profile.title}.", style = MaterialTheme.typography.bodyMedium)
            } else if (working && selectedState != null) {
                LinearProgressIndicator(progress = { selectedState.progress }, modifier = Modifier.fillMaxWidth())
                Text(if (selectedState.phase == LocalModelPhase.VERIFYING) "Verifying ${profile.title} files…" else
                    "${profile.title}: ${selectedState.downloadedBytes / 1_000_000} / ${profile.megabytes} MB", style = MaterialTheme.typography.labelMedium)
                OutlinedButton(onClick = { LocalModelManager.cancel() }) { Text("Pause download") }
            } else {
                Button(onClick = { LocalModelManager.downloadPack(context, profile.id) }) {
                    Text(if ((selectedState?.downloadedBytes ?: 0L) > 0) "Resume ${profile.title} download" else "Download ${profile.title} · ${profile.megabytes} MB")
                }
                Text("Uses your current connection and continues in the background. Pause here or in the download notification. Only the selected pack downloads; other installed models are kept.", style = MaterialTheme.typography.bodySmall)
            }
            if (readiness != null && LocalModelStorageRecovery.canDiscardPartial(ready, working || queueWorking || otherTransferWorking, selectedState?.downloadedBytes ?: 0L)) {
                OutlinedButton(onClick = { confirmDelete = profile.id to true }) { Text("Discard ${profile.title} download") }
            }
            selectedState?.message?.let { Text(it, style = MaterialTheme.typography.bodySmall, color = if (selectedState.phase == LocalModelPhase.ERROR) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.onSurfaceVariant) }
            removalError?.let { Text(it, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.error) }
            TextButton(onClick = { showDetails = !showDetails }) { Text(if (showDetails) "Hide model details" else "Model details") }
            if (showDetails) Text(profile.source, style = MaterialTheme.typography.bodySmall)
            OutlinedButton(onClick = { LocalVisionRuntime.stop(context) }) {
                Icon(Icons.Default.StopCircle, null, Modifier.size(18.dp))
                Spacer(Modifier.width(8.dp))
                Text("Stop Local AI")
            }
            if (localStopped) Text("Local AI stopped and its memory is being released. It starts again only when you make a new local request. Saved models and chats are kept.", style = MaterialTheme.typography.bodySmall)
            Text("Optional memory learning and history optimization wait until the phone is idle and charging on Wi-Fi.", style = MaterialTheme.typography.bodySmall)
            HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant.copy(alpha = .5f))
            Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                Column(Modifier.weight(1f)) {
                    Text("Object detection", style = MaterialTheme.typography.titleMedium)
                    Text("Find common objects on-device. Local AI can use their labels and positions alongside the photo. The small detector is bundled and runs only during analysis.", style = MaterialTheme.typography.bodySmall)
                }
                Switch(objectDetection, onCheckedChange = { objectDetection = it; ObjectDetectionSettings.setEnabled(context, it) },
                    modifier = Modifier.semantics { contentDescription = "On-device object detection" })
            }
            if (objectDetection) {
                ObjectDetectionSettings.Profile.entries.forEach { choice ->
                    Row(Modifier.fillMaxWidth().clickable {
                        ObjectDetectionSettings.setProfile(context, choice); detectorProfile = choice
                    }, verticalAlignment = Alignment.CenterVertically) {
                        RadioButton(detectorProfile == choice, onClick = null)
                        Column(Modifier.padding(start = 8.dp)) {
                            Text(choice.title)
                            Text(when (choice) {
                                ObjectDetectionSettings.Profile.FAST -> "EfficientDet-Lite0 · 320 px"
                                ObjectDetectionSettings.Profile.BALANCED -> "EfficientDet-Lite1 · 384 px · more detail"
                                ObjectDetectionSettings.Profile.QUALITY -> "EfficientDet-Lite2 · 448 px · more detail, slower"
                            }, style = MaterialTheme.typography.bodySmall)
                        }
                    }
                }
                Text("All three detectors are bundled and stay offline. They recognize common object classes, not breeds or identities. Larger models may improve detail but are not guaranteed to be correct.", style = MaterialTheme.typography.bodySmall)
            }
            HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant.copy(alpha = .5f))
            Text("Default for new chats", style = MaterialTheme.typography.titleMedium)
            // Build 60: Local AI is selectable as the default whenever an installed pack can really be used,
            // independent of the current Fusion/single-model mode. The saved model choice is never changed here.
            val manualId = if (LocalModelManager.automatic(context)) null else LocalModelManager.selectedProfile(context).id
            val currentReady = readiness?.usable(manualId ?: "automatic", LocalFusion.enabled(context)) == true
            records.filter { it.enabled }.forEach { record ->
                val provider = record.provider
                val enabled = record.kind != ProviderKind.LOCAL || if (record.localModelId.isBlank())
                    readiness?.viableChoiceExists(manualId, com.plasticbuild.ripple.LiteRtNpuPolicy.supportedDevice()) == true
                    else record.localModelId in readiness?.installedImports.orEmpty()
                Row(Modifier.fillMaxWidth().clickable(enabled = enabled) {
                    LocalAiPreferences.setProvider(context, provider); defaultProvider = provider
                }, verticalAlignment = Alignment.CenterVertically) {
                    RadioButton(selected = provider == defaultProvider, onClick = null, enabled = enabled)
                    Text("${provider.title} · " + if (record.kind == ProviderKind.LOCAL) "Offline" else "Online", Modifier.padding(start = 10.dp), color = MaterialTheme.colorScheme.onSurface.copy(alpha = if (enabled) 1f else .45f))
                }
                if (record.kind == ProviderKind.LOCAL && record.localModelId.isBlank() && enabled && !currentReady)
                    Text("Your current Local AI model setting cannot answer yet (its pack is missing, or Fusion needs two chat-and-photo packs). Choose an installed model above; Ripple does not change it for you.",
                        Modifier.padding(start = 34.dp), style = MaterialTheme.typography.bodySmall)
            }
            Text("Existing conversations keep their chosen assistant. Local chats never fall back to online processing.", style = MaterialTheme.typography.bodySmall)
        }
    }
    if (downloadAllOffer && missing != null) {
        FusionDownloadDialog(missing, readiness?.installedProfiles?.isNotEmpty() == true,
            onDownload = { LocalModelManager.downloadAll(context); downloadAllOffer = false },
            onContinue = { downloadAllOffer = false }, onDismiss = { downloadAllOffer = false }, forFusion = false)
    }
    if (fusionOffer && missing != null) {
        fun proceed(download: Boolean) {
            fusionOffer = false
            LocalFusion.setEnabled(context, true)
            if (download) LocalModelManager.downloadAll(context)
        }
        FusionDownloadDialog(missing, readiness?.installedProfiles?.isNotEmpty() == true,
            onDownload = { proceed(true) }, onContinue = { fusionOffer = false }, onDismiss = { fusionOffer = false })
    }
    confirmDelete?.let { (id, partialOnly) ->
        val model = LocalModelManager.profiles.first { it.id == id }
        AlertDialog(onDismissRequest = { confirmDelete = null }, title = { Text(if (partialOnly) "Discard ${model.title} download?" else "Remove ${model.title}?") },
            text = { Text(if (partialOnly) "Remove the saved download files for ${model.title} to free storage. Other packs and saved conversations are kept. Downloading this pack will start again."
                else "This removes only the ${model.megabytes} MB ${model.title} pack. Other models and saved conversations are kept. It must be downloaded again before it can be used.") },
            confirmButton = { TextButton(onClick = {
                removalError = null
                if (partialOnly) modelRemovalScope.launch {
                    try { LocalModelManager.discardPartial(context, id) }
                    catch (cancelled: CancellationException) { throw cancelled }
                    catch (failure: IOException) { removalError = failure.message ?: "Could not discard this download." }
                } else LocalModelManager.delete(context, id)
                confirmDelete = null
            }) { Text(if (partialOnly) "Discard download" else "Remove") } },
            dismissButton = { TextButton(onClick = { confirmDelete = null }) { Text("Keep") } })
    }
}

@Composable
internal fun LocalAutomaticTaskingSettings(automatic: Boolean) {
    AutomaticTaskingAiSettings(automatic)
}

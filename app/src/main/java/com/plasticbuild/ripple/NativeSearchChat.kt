package com.plasticbuild.ripple

import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.plasticbuild.ripple.ui.rememberLocalModelReadiness
import com.plasticbuild.ripple.ui.LocalCaptureModelReadiness
import com.plasticbuild.ripple.MainActivity

/** Setup is explicit: selecting an offline tab never downloads a model or sends the crop online. */
@Composable
fun NativeSearchChat(url: String, modifier: Modifier = Modifier, guardLocalModel: Boolean = true, onSelectScreen: (() -> Unit)? = null, onSubmit: ((String) -> Boolean)? = null, onComposerFocus: (() -> Unit)? = null, beforeComposer: (@Composable () -> Unit)? = null, submissionEnabled: Boolean = true, hostBraveWebsite: Boolean = true, composerHeader: (@Composable (@Composable () -> Unit) -> Unit)? = null, onNewChat: (() -> Unit)? = null, onGhostChange: ((Boolean) -> Unit)? = null, enableChatVoice: Boolean = false, voiceActive: Boolean = true, composerEditsEnabled: Boolean = true, restoreComposerKeyboard: Long? = null, onComposerKeyboardRestored: ((Long) -> Unit)? = null, onComposerFocusChanged: ((Boolean) -> Unit)? = null, automaticVulkanVisible: Boolean = false) {
    val context = LocalContext.current
    val conversation = LumoSupport.conversation(url)
    val attachmentStates by ChatAttachmentOperations.state.collectAsState()
    val pickerBusy = conversation?.busy == true || attachmentStates[url]?.busy == true || !submissionEnabled
    val modelStatus by LocalModelManager.status.collectAsStateWithLifecycle()
    val selectionRevision by LocalModelManager.selectionRevision.collectAsStateWithLifecycle()
    val fusionRevision by LocalFusion.revision.collectAsStateWithLifecycle()
    val lifecycle = LocalLifecycleOwner.current.lifecycle
    val lifecycleState by lifecycle.currentStateFlow.collectAsState()
    var resume by remember { mutableIntStateOf(0) }
    DisposableEffect(lifecycle) {
        val observer = LifecycleEventObserver { _, event -> if (event == Lifecycle.Event.ON_RESUME) resume++ }
        lifecycle.addObserver(observer)
        onDispose { lifecycle.removeObserver(observer) }
    }
    val fusion = remember(fusionRevision) { LocalFusion.enabled(context) }
    val localModelPage = guardLocalModel && conversation?.provider == ChatProvider.LOCAL
    val selection = if (localModelPage) remember(modelStatus.profileId, selectionRevision, fusionRevision, resume) { LocalModelManager.selectionKey(context) } else null
    val captureReadiness = LocalCaptureModelReadiness.current
    val readiness = if (localModelPage) {
        if (captureReadiness?.matches(selection!!, fusion) == true) captureReadiness.readiness
        else rememberLocalModelReadiness(selection!!)
    } else null
    val ready = !localModelPage || readiness?.usable(selection!!, fusion) == true
    val waitingForReturn = guardLocalModel && conversation != null && conversation.provider == ChatProvider.LOCAL && ready &&
        lifecycleState != Lifecycle.State.RESUMED && conversation.messages.isEmpty() && !conversation.busy
    val modelComposer: (@Composable (@Composable () -> Unit) -> Unit)? = composerHeader ?: if (conversation != null) ({ actions ->
                AssistantProviderPicker(conversation, busy = pickerBusy, onInteraction = {},
                    onChoose = { choice, _ ->
                        if (!pickerBusy && choice.provider == ChatProvider.LOCAL) {
                            choice.applyLocalSelection(
                                setFusion = { LocalFusion.setEnabled(context, it) },
                                selectAutomatic = { LocalModelManager.selectAutomatic(context) },
                                selectAndPrepare = { LocalModelManager.selectAndPrepareProfile(context, it) })
                        }
                    }, onOpenSettings = { context.startActivity(MainActivity.modelSettingsIntent(context)) },
                    localModelsOnly = localModelPage, providerLocked = !localModelPage, inlineComposer = true,
                    composerActions = { actions() })
    }) else null
    Column(modifier) {
        if (ready && !waitingForReturn) LumoChat(url, Modifier.weight(1f).fillMaxWidth(), onSelectScreen, onSubmit, onComposerFocus, beforeComposer, submissionEnabled, hostBraveWebsite = hostBraveWebsite, composerHeader = modelComposer, onNewChat = onNewChat, onGhostChange = onGhostChange, enableChatVoice = enableChatVoice, voiceActive = voiceActive, composerEditsEnabled = composerEditsEnabled, restoreComposerKeyboard = restoreComposerKeyboard, onComposerKeyboardRestored = onComposerKeyboardRestored, onComposerFocusChanged = onComposerFocusChanged, automaticVulkanVisible = automaticVulkanVisible)
        else Column(Modifier.weight(1f).fillMaxWidth().verticalScroll(rememberScrollState()).padding(24.dp), verticalArrangement = Arrangement.Center,
        horizontalAlignment = Alignment.CenterHorizontally) {
        Text(if (waitingForReturn) "Local AI is ready" else if (readiness == null) "Checking installed models…" else "Set up Local AI", style = MaterialTheme.typography.titleLarge, color = Color(ThemeSupport.text(context)))
        Spacer(Modifier.height(12.dp))
        Text(if (waitingForReturn) "Return to screen search to analyze your selection." else if (readiness == null) "Checking this device's installed model packs. Nothing is being downloaded or sent online."
            else "Install a local model in settings to search this selection on your device. Automatic uses a suitable installed pack; one pack is enough. Fusion requires at least two installed chat and photo packs. This tab does not send the selection to an online assistant or image host.",
            textAlign = TextAlign.Center, color = Color(ThemeSupport.text(context)))
        Spacer(Modifier.height(16.dp))
        if (!waitingForReturn) Button(onClick = { context.startActivity(MainActivity.modelSettingsIntent(context)) }) { Text("Model settings") }
        }
    }
}

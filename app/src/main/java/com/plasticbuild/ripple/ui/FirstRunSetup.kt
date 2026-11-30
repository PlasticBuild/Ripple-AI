package com.plasticbuild.ripple.ui

import com.plasticbuild.ripple.ui.BlurredAlertDialog as AlertDialog

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.filled.Close
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import com.plasticbuild.ripple.ui.theme.RippleTheme
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.launch
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import com.plasticbuild.ripple.*
import kotlin.math.roundToInt

/** Opaque setup has its own palette; wallpaper contrast never changes its text colors. */
@Composable
internal fun FirstRunSetup(review: Boolean = false,
    onDownloadPack: ((android.content.Context, String) -> Unit)? = null, onFinished: () -> Unit) {
    RippleTheme(wallpaperContrast = false) { PreferenceSetupContent(review, onDownloadPack, onFinished) }
}

@Composable
private fun PreferenceSetupContent(review: Boolean,
    onDownloadPack: ((android.content.Context, String) -> Unit)?, onFinished: () -> Unit) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val finished by rememberUpdatedState(onFinished)
    var completed by remember { mutableStateOf(false) }
    val handledAtEntry = rememberSaveable { FirstRunSetupPreferences.completed(context) }
    fun complete() { if (!completed) { completed = true; finished() } }
    // A save may finish while rotation disposes its original composition.
    DisposableEffect(context, review) {
        val prefs = context.getSharedPreferences("first_run_setup", android.content.Context.MODE_PRIVATE)
        fun hasFinished() = if (review) !handledAtEntry && FirstRunSetupPreferences.completed(context)
            else !FirstRunSetupPreferences.pending(context)
        val listener = android.content.SharedPreferences.OnSharedPreferenceChangeListener { _, _ -> if (hasFinished()) complete() }
        prefs.registerOnSharedPreferenceChangeListener(listener)
        if (hasFinished()) complete()
        onDispose { prefs.unregisterOnSharedPreferenceChangeListener(listener) }
    }
    var original by rememberSaveable { mutableStateOf<FirstRunChoices?>(null) }
    var choices by rememberSaveable { mutableStateOf<FirstRunChoices?>(null) }
    var step by rememberSaveable { mutableIntStateOf(0) }
    var saving by remember { mutableStateOf(false) }
    var error by remember { mutableStateOf<String?>(null) }
    var confirm by remember { mutableStateOf(false) }
    var offerFusion by rememberSaveable { mutableStateOf(false) }
    var offerDownloads by rememberSaveable { mutableStateOf(false) }
    var downloadStarted by rememberSaveable { mutableStateOf(false) }
    val headings = listOf("Your assistant", "Screen & browsing", "Memory & history", "Saved snapshots", "Look & feel")
    LaunchedEffect(Unit) {
        if (choices == null) try {
            val loaded = if (review) withContext(Dispatchers.IO) { FirstRunSetupPreferences.load(context) } else FirstRunChoices()
            original = loaded; choices = loaded
        } catch (cancelled: CancellationException) { throw cancelled }
        catch (_: Exception) { error = "Preferences couldn't be loaded. Close setup and try again." }
    }
    fun finish() { if (!saving) { if (!review) FirstRunSetupPreferences.skip(context); complete() } }
    fun skipSetup() { if (!saving) { FirstRunSetupPreferences.skip(context); complete() } }
    fun save(confirmed: Boolean = false) {
        val selected = choices ?: return
        if (saving) return
        if (review && !confirmed && original?.let { FirstRunSetupPreferences.needsConfirmation(it, selected) } == true) { confirm = true; return }
        saving = true; error = null
        scope.launch {
            try {
                if (FirstRunSetupPreferences.apply(context, selected, review, confirmed || !review,
                        preserveModelDownloads = downloadStarted)) complete()
                else error = "Setup is no longer pending. Close and review preferences in Settings."
            } catch (cancelled: CancellationException) { throw cancelled }
            catch (failure: Exception) { error = failure.message ?: "Preferences couldn't be saved. Please retry." }
            finally { saving = false; confirm = false }
        }
    }
    BackHandler { if (!saving) { if (step > 0) step-- else finish() } }
    val colors = MaterialTheme.colorScheme
    val compactScroll = key(step) { rememberScrollState() }
    Surface(Modifier.fillMaxSize(), color = colors.surface, contentColor = colors.onSurface) {
        BoxWithConstraints(Modifier.fillMaxSize().background(Brush.verticalGradient(listOf(colors.primaryContainer.copy(alpha = .25f), colors.surface)))
            .systemBarsPadding().imePadding(), contentAlignment = Alignment.TopCenter) {
            val compact = maxHeight < 360.dp || (LocalDensity.current.fontScale > 1.5f && maxHeight < 500.dp)
            // In short or large-font windows the complete form scrolls. A fixed
            // header/footer must never squeeze its preference controls to zero.
            Column(Modifier.widthIn(max = 760.dp).fillMaxSize()
                .then(if (compact) Modifier.verticalScroll(compactScroll) else Modifier)
                .padding(horizontal = 20.dp, vertical = 10.dp)) {
                Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                    if (step > 0) IconButton(onClick = { step-- }, enabled = !saving) { Icon(Icons.AutoMirrored.Filled.ArrowBack, "Previous preferences") }
                    Column(Modifier.weight(1f)) {
                        Text(if (review) "Preference setup" else "Make Ripple yours", style = MaterialTheme.typography.titleLarge, fontWeight = FontWeight.SemiBold)
                        Text("${step + 1} of ${headings.size} · ${headings[step]}", style = MaterialTheme.typography.labelLarge, color = colors.primary)
                    }
                    IconButton(onClick = ::finish, enabled = !saving) { Icon(Icons.Default.Close, if (review) "Cancel preference changes" else "Skip setup") }
                }
                LinearProgressIndicator(progress = { (step + 1f) / headings.size }, modifier = Modifier.fillMaxWidth().padding(vertical = 12.dp))
                val selected = choices
                if (selected == null) Box((if (compact) Modifier.heightIn(min = 96.dp) else Modifier.weight(1f)).fillMaxWidth(), contentAlignment = Alignment.Center) {
                    if (error == null) CircularProgressIndicator() else Text(error!!, color = colors.error)
                } else key(step) {
                    Column((if (compact) Modifier else Modifier.weight(1f).verticalScroll(rememberScrollState())).fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(16.dp)) {
                        if (step == 0) Text(if (review) "Your current choices are loaded. Changes apply only when you save."
                            else "Choose what suits you, or skip to keep the defaults. You can review these choices in Settings.")
                        when (step) {
                            0 -> AssistantPreferences(selected, { choices = it }, onFusion = {
                                choices = selected.copy(chatProvider = "local", fusion = true)
                                offerFusion = !LocalModelCatalog.fusionReady(LocalModelCatalog.fusionCandidates
                                    .filter { LocalModelManager.installedModel(context, it.id) != null }.map { it.id }.toSet(),
                                    OptionalModelSettings.enabled(context))
                            }, onDownloadAll = { offerDownloads = true }, onResumeDownloads = {
                                LocalModelManager.downloadAll(context); downloadStarted = true
                            }, onDownloadModel = { id ->
                                try {
                                    if (onDownloadPack == null) LocalModelManager.downloadPack(context, id)
                                    else onDownloadPack(context, id)
                                    downloadStarted = true
                                } catch (cancelled: CancellationException) { throw cancelled }
                                catch (failure: Exception) { error = failure.message ?: "Model download couldn't start. Please retry in Settings." }
                            })
                            1 -> ScreenPreferences(selected) { choices = it }
                            2 -> MemoryPreferences(selected) { choices = it }
                            3 -> {
                                Text("Save captures", style = MaterialTheme.typography.titleMedium)
                                CaptureSaveModeChoice(selected.snapshotSaving) { choices = selected.copy(snapshotSaving = it) }
                                Text("Off/manual saves only when you tap Save capture or Save in Translate.")
                                RetentionSlider("Snapshot retention", selected.snapshotRetention, true, allowOff = false) { choices = selected.copy(snapshotRetention = it) }
                                Text("Snapshots stay in Ripple's hidden folder, outside your phone's Photos gallery. Pinned snapshots stay until you remove them.")
                                SetupToggle("Analyze saved snapshots", "Save local OCR, translations and AI descriptions while idle and charging, using installed models.", selected.snapshotAnalysis) { choices = selected.copy(snapshotAnalysis = it) }
                            }
                            4 -> {
                                SetupToggle("Show navigation labels", "Hide History, Chat and Snapshots names for a shorter home bar.", selected.navigationLabels) { choices = selected.copy(navigationLabels = it) }
                                SetupHaptic("Activation vibration", selected.activationHaptic, selected.activationStrength, { choices = selected.copy(activationHaptic = it) }, { choices = selected.copy(activationStrength = it) })
                                SetupHaptic("Toolbar vibration", selected.toolbarHaptic, selected.toolbarStrength, { choices = selected.copy(toolbarHaptic = it) }, { choices = selected.copy(toolbarStrength = it) })
                                SetupHaptic("Drawing vibration", selected.drawingHaptic, selected.drawingStrength, { choices = selected.copy(drawingHaptic = it) }, { choices = selected.copy(drawingStrength = it) })
                                Text("Ripple follows your phone's theme and Material You colors. Overlay placement, engine order, custom connections and editable AI prompts remain in Settings.")
                            }
                        }
                        if (downloadStarted && step != 0) Text("Model downloads started. Progress and pause controls are on the first setup page and in Assistant & chat settings.", color = colors.primary)
                        error?.let { Text(it, color = colors.error) }
                        Spacer(Modifier.height(8.dp))
                    }
                }
                Row(Modifier.fillMaxWidth().padding(top = 10.dp), horizontalArrangement = Arrangement.spacedBy(12.dp), verticalAlignment = Alignment.CenterVertically) {
                    TextButton(onClick = ::skipSetup, enabled = !saving) { Text(if (review) "Skip setup" else "Skip") }
                    Spacer(Modifier.weight(1f))
                    Button(onClick = { if (step < headings.lastIndex) step++ else save() }, enabled = choices != null && !saving) {
                        Text(if (saving) "Saving…" else if (step < headings.lastIndex) "Next" else "Save choices")
                    }
                }
            }
        }
    }
    if (offerFusion || offerDownloads) {
        val readiness = rememberLocalModelReadiness(choices?.modelProfile.orEmpty())
        val missing = readiness?.let { ready -> LocalModelManager.standardProfiles.filter { it.id !in ready.installedProfiles } }
        if (missing != null) FusionDownloadDialog(missing, readiness?.installedProfiles?.isNotEmpty() == true,
            onDownload = { LocalModelManager.downloadAll(context); downloadStarted = true; offerFusion = false; offerDownloads = false },
            onContinue = { if (offerFusion) choices = choices?.copy(fusion = false); offerFusion = false; offerDownloads = false },
            onDismiss = { if (offerFusion) choices = choices?.copy(fusion = false); offerFusion = false; offerDownloads = false }, forFusion = offerFusion)
    }
    if (confirm) AlertDialog(onDismissRequest = { if (!saving) confirm = false }, title = { Text("Apply storage and memory changes?") },
        text = { Text("Shorter retention can delete older saved items. Turning saving off stops new items being saved. Changing shared memory reorganizes which assistants can receive the notes.") },
        confirmButton = { TextButton(onClick = { save(true) }, enabled = !saving) { Text("Apply changes") } },
        dismissButton = { TextButton(onClick = { confirm = false }, enabled = !saving) { Text("Keep reviewing") } })
}

@Composable
private fun AssistantPreferences(s: FirstRunChoices, update: (FirstRunChoices) -> Unit, onFusion: () -> Unit,
    onDownloadAll: () -> Unit, onResumeDownloads: () -> Unit, onDownloadModel: (String) -> Unit) {
    val context = LocalContext.current
    val readiness = rememberLocalModelReadiness(s.modelProfile)
    val plan by LocalModelManager.downloadPlan.collectAsState()
    val modelState by LocalModelManager.status.collectAsState()
    // Setup stays focused even when Developer settings expose optional packs elsewhere.
    val modelChoices = LocalModelManager.standardProfiles
    val missing = readiness?.let { ready -> LocalModelManager.standardProfiles.filter { it.id !in ready.installedProfiles } }
    val downloading = plan.phase in setOf(LocalModelDownloadPhase.DOWNLOADING, LocalModelDownloadPhase.VERIFYING) ||
        modelState.phase in setOf(LocalModelPhase.DOWNLOADING, LocalModelPhase.VERIFYING)
    SetupSection("Default for new chats") {
        SetupChoice(s.chatProvider == "lumo", "Lumo · online", "Messages and attachments you send go to Proton Lumo.") { update(s.copy(chatProvider = "lumo", localOnly = false)) }
        SetupChoice(s.chatProvider == "local" && !s.fusion, "Local AI", "Chat and photos stay on-device after a model download.") { update(s.copy(chatProvider = "local", fusion = false)) }
        SetupChoice(s.chatProvider == "local" && s.fusion, "Fusion", "Choose from installed local models for each task.", onFusion)
        if (s.chatProvider !in setOf("local", "lumo")) SetupChoice(true, ChatProvider.fromKey(s.chatProvider).title, "Keep your connected assistant.") {}
    }
    SetupSection(if (s.fusion) "Local model packs" else "Local AI model") {
        if (s.fusion) Text("Fusion needs at least two installed chat-and-photo packs; the standard download provides three. This selection is kept for single model mode; choose Fusion’s preferred pack in model settings.", style = MaterialTheme.typography.bodySmall)
        SetupChoice(s.automaticModel, "Automatic", "Use an installed model that fits this phone. One installed pack is enough; this never starts a download.") { update(s.copy(automaticModel = true)) }
        modelChoices.forEach { model ->
            SetupChoice(!s.automaticModel && s.modelProfile == model.id, "${model.title} · ${model.modelName}",
                "${model.megabytes} MB · " + (if (model.optionalLarge) "Optional larger pack. " else "") + model.summary) { update(s.copy(modelProfile = model.id, automaticModel = false)) }
            if (model.minimumMemoryMiB != null) Text("Conservative free-memory budget: ${model.minimumMemoryMiB} MiB. Available memory and heat are checked before loading; larger packs may run slowly.", style = MaterialTheme.typography.bodySmall)
            if (model.optionalLarge && readiness != null && model.id !in readiness.installedProfiles) {
                SetupOptionalModelDownload(model, modelState, downloading,
                    onDownload = { onDownloadModel(model.id) }, onPause = { LocalModelManager.cancel() })
            }
        }
    }
    if (missing != null) LocalModelDownloads(plan, missing.isEmpty(), onDownloadAll, onPause = { LocalModelManager.pauseAll() }, onResume = onResumeDownloads)
    else Text("Checking installed models...", style = MaterialTheme.typography.bodySmall)
    SetupToggle("Local only for chat", "Keep automatic work local. Online selections wait for your explicit Send.", s.localOnly) { update(s.copy(localOnly = it, chatProvider = if (it) "local" else s.chatProvider)) }
    SetupSection("Online photo sharing") {
        OnlineMediaChoices(if(s.privacy) com.plasticbuild.ripple.OnlineMediaMode.LOCAL_DESCRIPTION else com.plasticbuild.ripple.OnlineMediaMode.ERASE_METADATA,
            s.onlineMediaAsk, { update(s.copy(privacy=it==com.plasticbuild.ripple.OnlineMediaMode.LOCAL_DESCRIPTION)) },
            { update(s.copy(onlineMediaAsk=it)) })
    }
    SetupSection("Multi model mode") {
        Text("Fusion stays on-device. These choices let local and online assistants cooperate.", style = MaterialTheme.typography.bodySmall)
        SetupToggle("Local help for online chats", "An online assistant can ask Local AI to inspect attached files.", s.localHelper) { update(s.copy(localHelper = it)) }
        SetupToggle("Online help for local chats", "Ask before sending by default. Review consent in Multi model mode settings. Local only blocks online helpers.", s.onlineHelper, !s.localOnly) { update(s.copy(onlineHelper = it)) }
    }
    Text("Choosing preferences doesn't send a request or download a model. Setup offers Fast, Balanced and Quality. More models are available later with Show optional models in Developer settings. Downloads keep your draft and saved model choices unchanged and continue when you leave setup.", style = MaterialTheme.typography.bodySmall)
}

/** A named pack transfer is independent of the form's uncommitted model choice. */
@Composable
internal fun SetupOptionalModelDownload(model: LocalModelProfile, state: LocalModelStatus?, transfersBusy: Boolean,
    onDownload: () -> Unit, onPause: () -> Unit) {
    val transfer = state?.takeIf { it.profileId == model.id }
    val active = transfer?.phase in setOf(LocalModelPhase.DOWNLOADING, LocalModelPhase.VERIFYING)
    val savedBytes = transfer?.downloadedBytes ?: 0L
    if (active && transfer != null) {
        LinearProgressIndicator(progress = { transfer.progress }, modifier = Modifier.fillMaxWidth())
        Text(if (transfer.phase == LocalModelPhase.VERIFYING) "Verifying ${model.title} files…" else
            "${model.title}: ${savedBytes / 1_000_000} / ${model.megabytes} MB", style = MaterialTheme.typography.bodySmall)
        OutlinedButton(onClick = onPause) { Text("Pause ${model.title} download") }
    } else {
        OutlinedButton(enabled = !transfersBusy, onClick = onDownload) {
            Text(if (savedBytes > 0L) "Resume ${model.title} download" else "Download ${model.title} · ${model.megabytes} MB")
        }
        if (savedBytes > 0L) Text("${savedBytes / 1_000_000} / ${model.megabytes} MB saved", style = MaterialTheme.typography.bodySmall)
    }
    transfer?.message?.takeIf { it.isNotBlank() }?.let { message ->
        Text(message, style = MaterialTheme.typography.bodySmall,
            color = if (transfer.phase == LocalModelPhase.ERROR) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.onSurfaceVariant)
    }
}

@Composable
private fun ScreenPreferences(s: FirstRunChoices, update: (FirstRunChoices) -> Unit) {
    ProcessingChoices("Copy Text default", s.screenMode) { update(s.copy(screenMode = it)) }
    ProcessingChoices("Translate default", s.translationMode) { update(s.copy(translationMode = it)) }
    Text("Local uses dedicated offline OCR and installed translation packs. Online assistance can automatically send a captured screen over Wi-Fi or cellular when its feature is enabled.", style = MaterialTheme.typography.bodySmall)
    SetupSection("Automatic text assistance") {
        SetupToggle("Local AI for Copy Text", "Prepare AI text recognition when Local AI is selected.", s.localCopy) { update(s.copy(localCopy = it)) }
        SetupToggle("Local AI for Translate", "Prepare AI translations when Local AI is selected.", s.localTranslate) { update(s.copy(localTranslate = it)) }
        SetupToggle("Online AI for Copy Text", "Send the captured screen when Online is selected.", s.onlineCopy) { update(s.copy(onlineCopy = it)) }
        SetupToggle("Online AI for Translate", "Send the captured screen when Online is selected.", s.onlineTranslate) { update(s.copy(onlineTranslate = it)) }
    }
    SetupToggle("Use default browser for links", "On: use your default browser. Off: use the application browser.", s.defaultBrowser) { update(s.copy(defaultBrowser = it)) }
    SetupToggle("Prepare other search engines", "Prepare enabled engines and Local AI while viewing a selection. Web engines may upload it; Local AI stays on-device.", s.preload) { update(s.copy(preload = it)) }
    SetupToggle("Background AI analysis", "Analyze one captured screen with the provider selected in Screen assist, separately from selected-area preloading. Online providers require Online mode.", s.backgroundLumo) { update(s.copy(backgroundLumo = it)) }
}

@Composable
private fun MemoryPreferences(s: FirstRunChoices, update: (FirstRunChoices) -> Unit) {
    SetupRetention("Chat history", s.historyRetention) { update(s.copy(historyRetention = it)) }
    SetupToggle("Shared memory", "Keep preferences and things to remember between chats.", s.memoryEnabled) { update(s.copy(memoryEnabled = it)) }
    SetupToggle("One shared memory document", "On: enabled assistants share notes. Off: each keeps separate notes.", s.unifiedMemory, s.memoryEnabled) { update(s.copy(unifiedMemory = it)) }
    SetupSection("Local AI memory") {
        SetupToggle("Learn from local chats", "Learn personal facts you state while idle and charging on Wi-Fi.", s.learnLocal, s.memoryEnabled) { update(s.copy(learnLocal = it)) }
        SetupToggle("Share memory with Local AI", "Use relevant notes in on-device replies.", s.shareLocal, s.memoryEnabled) { update(s.copy(shareLocal = it)) }
        SetupRetention("Local memory retention", s.memoryLocalRetention, s.memoryEnabled) { update(s.copy(memoryLocalRetention = it)) }
    }
    SetupSection("Lumo memory") {
        SetupToggle("Learn from Lumo chats", "Learn from saved messages while idle and charging on Wi-Fi.", s.learnOnline, s.memoryEnabled) { update(s.copy(learnOnline = it)) }
        SetupToggle("Share memory with Lumo", "Send relevant notes with your next Lumo message.", s.shareOnline, s.memoryEnabled) { update(s.copy(shareOnline = it)) }
        SetupRetention("Lumo memory retention", s.memoryOnlineRetention, s.memoryEnabled) { update(s.copy(memoryOnlineRetention = it)) }
    }
    SetupToggle("Optimize saved history", "Compress and organize history while idle and charging on Wi-Fi.", s.historyOptimizer) { update(s.copy(historyOptimizer = it)) }
    Text("Custom assistants have separate controls in Settings. Notes you write yourself stay until you remove them.", style = MaterialTheme.typography.bodySmall)
}

@Composable
private fun SetupSection(title: String, content: @Composable ColumnScope.() -> Unit) {
    Surface(shape = RoundedCornerShape(18.dp), color = MaterialTheme.colorScheme.surfaceContainer, modifier = Modifier.fillMaxWidth()) {
        Column(Modifier.padding(16.dp).selectableGroup(), verticalArrangement = Arrangement.spacedBy(5.dp)) { Text(title, style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.SemiBold); content() }
    }
}
@Composable
private fun SetupChoice(selected: Boolean, title: String, detail: String, choose: () -> Unit) {
    Row(Modifier.fillMaxWidth().selectable(selected, onClick = choose, role = Role.RadioButton).heightIn(min = 48.dp).padding(vertical = 6.dp), verticalAlignment = Alignment.CenterVertically) {
        RadioButton(selected, onClick = null)
        Column(Modifier.weight(1f).padding(start = 12.dp)) { Text(title, style = MaterialTheme.typography.bodyLarge, fontWeight = FontWeight.Medium); Text(detail, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant) }
    }
}
@Composable
private fun SetupToggle(title: String, detail: String, value: Boolean, enabled: Boolean = true, change: (Boolean) -> Unit) {
    Row(Modifier.fillMaxWidth().heightIn(min = 48.dp).padding(vertical = 6.dp), verticalAlignment = Alignment.CenterVertically) {
        Column(Modifier.weight(1f).padding(end = 12.dp)) { Text(title, style = MaterialTheme.typography.bodyLarge); Text(detail, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant) }
        Switch(value, change, enabled = enabled, modifier = Modifier.semantics { contentDescription = title })
    }
}
@Composable
private fun ProcessingChoices(title: String, current: ProcessingMode, change: (ProcessingMode) -> Unit) {
    SetupSection(title) {
        listOf(ProcessingMode.LOCAL, ProcessingMode.LOCAL_AI, ProcessingMode.ONLINE, ProcessingMode.BRAVE).forEach { mode ->
            SetupChoice(current == mode, mode.title,
                when (mode) { ProcessingMode.LOCAL -> "Dedicated on-device recognition and translation."; ProcessingMode.LOCAL_AI -> "Your selected on-device assistant."; ProcessingMode.ONLINE -> "Your configured online assistant, Lumo by default."; ProcessingMode.BRAVE -> "Brave AI receives local OCR text only; the screenshot stays on this device." }) { change(mode) }
        }
    }
}
@Composable
private fun SetupRetention(title: String, value: Int, enabled: Boolean = true, select: (Int) -> Unit) {
    RetentionSlider(title, if (value == RetentionChoices.OFF) 30 else value, value != RetentionChoices.OFF, enabled, select = select)
}
@Composable
private fun SetupHaptic(title: String, enabled: Boolean, strength: Int, toggle: (Boolean) -> Unit, change: (Int) -> Unit) {
    SetupSection(title) {
        SetupToggle("Enable $title", "Follows the phone's touch-feedback setting.", enabled, change = toggle)
        Text("Intensity · $strength%", color = MaterialTheme.colorScheme.primary)
        Slider(strength.toFloat(), { change(it.roundToInt()) }, valueRange = 0f..100f, enabled = enabled, modifier = Modifier.semantics { contentDescription = "$title intensity" })
    }
}

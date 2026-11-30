package com.plasticbuild.ripple.ui

import com.plasticbuild.ripple.ui.BlurredAlertDialog as AlertDialog

import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Add
import androidx.compose.material.icons.filled.ArrowDropDown
import androidx.compose.material.icons.filled.DeleteOutline
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.launch
import kotlinx.coroutines.Job
import com.plasticbuild.ripple.*

/** Connections are explicit recipients; adding one never sends a chat or screen. */
@Composable
internal fun ProviderSettings() {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val records by ProviderRegistry.records.collectAsStateWithLifecycle()
    var adding by remember { mutableStateOf<ProviderKind?>(null) }
    var removing by remember { mutableStateOf<ProviderRecord?>(null) }
    var choosingModel by remember { mutableStateOf<ProviderRecord?>(null) }
    val lumoRevision by LumoModelSettings.revision.collectAsStateWithLifecycle()
    val lumoModel = remember(lumoRevision) { LumoModelSettings.get(context) }
    var lumoModelMenu by remember { mutableStateOf(false) }
    var busy by remember { mutableStateOf(false) }
    var error by remember { mutableStateOf<String?>(null) }
    LaunchedEffect(Unit) {
        try { ProviderRegistry.refresh(context) }
        catch (cancelled: CancellationException) { throw cancelled }
        catch (_: Exception) { error = "Saved connections couldn't be read. Try opening these settings again." }
    }
    GlassPanel(Modifier.fillMaxWidth()) {
        Column(Modifier.padding(20.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
            Text("Your assistants", style = MaterialTheme.typography.titleLarge)
            Text("Connect a cloud assistant or your own server through the same chat interface and privacy controls.")
            Box {
                OutlinedButton(onClick = { lumoModelMenu = true }, enabled = !busy) {
                    Text("Lumo model: ${lumoModel.title}"); Spacer(Modifier.width(8.dp)); Icon(Icons.Default.ArrowDropDown, null)
                }
                DropdownMenu(expanded = lumoModelMenu, onDismissRequest = { lumoModelMenu = false }) {
                    LumoModelMenu(!busy) { lumoModelMenu = false }
                }
            }
            Text("Applies to your next Lumo request. Ripple initially selects Lite. Proton currently defaults to Max and may fall back to Lite at its daily Max limit. Availability and usage limits are controlled by Lumo; Ripple shows a service error when a requested model is unavailable.", style = MaterialTheme.typography.bodySmall)
            records.filter { it.id !in setOf("lumo", "local", "ask_brave", "google_ai", "duck_ai") }.forEach { record ->
                key(record.id) {
                    Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                        Column(Modifier.weight(1f)) {
                            Text(record.title, style = MaterialTheme.typography.titleMedium)
                            if (record.effectiveModel.isNotBlank()) Text(record.effectiveModel + if (record.preferredModel.isNotBlank()) " · Preferred" else "", style = MaterialTheme.typography.bodySmall)
                            Text(if (record.kind == ProviderKind.LOCAL) "On device" else (if (record.userOwnedServer) "Your server · off device · " else "Cloud/API · ") + android.net.Uri.parse(record.endpoint).host.orEmpty(), style = MaterialTheme.typography.labelSmall)
                        }
                        IconButton(onClick = { removing = record }, enabled = !busy) { Icon(Icons.Default.DeleteOutline, "Remove ${record.title}") }
                    }
                    if (record.kind != ProviderKind.LOCAL) TextButton(onClick = { choosingModel = record }, enabled = !busy) { Text("Choose model for ${record.title}") }
                    ProviderCapabilityLine(record)
                    ProviderHistoryRetention(record)
                    HorizontalDivider()
                }
            }
            OutlinedButton(onClick = { adding = ProviderKind.OPENAI }, enabled = !busy) {
                Icon(Icons.Default.Add, null, Modifier.size(18.dp)); Spacer(Modifier.width(8.dp)); Text("Add online assistant")
            }
            OutlinedButton(onClick = { adding = ProviderKind.LM_STUDIO }, enabled = !busy) {
                Icon(Icons.Default.Add, null, Modifier.size(18.dp)); Spacer(Modifier.width(8.dp)); Text("Add LM Studio / My AI server")
            }
            Text("Cloud API connections may have separate charges. A website subscription does not automatically grant API access. API tokens stay encrypted on this device. Your own server runs off device and its logging policies still apply.", style = MaterialTheme.typography.bodySmall)
            Text("New connections start with memory sharing and learning off. Adjust them in Memory, history & storage.", style = MaterialTheme.typography.bodySmall)
            error?.let { Text(it, color = MaterialTheme.colorScheme.error) }
        }
    }
    adding?.let { initialKind -> AddProviderDialog(initialKind) { adding = null } }
    choosingModel?.let { record -> ProviderModelDialog(record) { choosingModel = null } }
    removing?.let { record ->
        AlertDialog(onDismissRequest = { if (!busy) removing = null }, title = { Text("Remove ${record.title}?") },
            text = { Text(if (record.kind == ProviderKind.LOCAL) "This removes the assistant profile. Model files, chats, snapshots, and memory remain." else "This removes the connection and its saved key. Chats, snapshots, and memory remain. You can choose another assistant to continue a saved chat.") },
            confirmButton = { TextButton(enabled = !busy, onClick = {
                busy = true
                scope.launch {
                    try { ProviderRegistry.remove(context, record.id); removing = null; error = null }
                    catch (cancelled: CancellationException) { throw cancelled }
                    catch (_: Exception) { error = "The connection couldn't be removed. Try again." }
                    finally { busy = false }
                }
            }) { Text("Remove") } }, dismissButton = { TextButton(enabled = !busy, onClick = { removing = null }) { Text("Keep") } })
    }
}

@Composable
private fun ProviderHistoryRetention(record: ProviderRecord) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    var days by remember(record.id) { mutableIntStateOf(ProviderPolicy.historyRetentionDays(context, record.id)) }
    var saving by remember(record.id) { mutableStateOf(ProviderPolicy.historyEnabled(context, record.id)) }
    var inherited by remember(record.id) { mutableStateOf(ProviderPolicy.historyUsesDefault(context, record.id)) }
    var proposed by remember { mutableStateOf<Int?>(null) }
    fun refreshHistory() { scope.launch { runCatching { ChatHistoryStore.refresh(context) } } }
    fun apply(value: Int) {
        if (value == -2) {
            ProviderPolicy.setHistoryRetentionDays(context, record.id, -1)
            days = ProviderPolicy.historyRetentionDays(context, record.id)
            saving = ProviderPolicy.historyEnabled(context, record.id)
            inherited = true; proposed = null; refreshHistory(); return
        } else if (value == RetentionChoices.OFF) { ProviderPolicy.setHistoryEnabled(context, record.id, false); saving = false }
        else { ProviderPolicy.setHistoryRetentionDays(context, record.id, value); ProviderPolicy.setHistoryEnabled(context, record.id, true); days = value; saving = true }
        inherited = false; proposed = null; refreshHistory()
    }
    TextButton(onClick = {
        if (RetentionChoices.shorter(days, ChatHistoryStore.retentionDays(context))) proposed = -2 else apply(-2)
    }, enabled = !inherited) { Text(if (inherited) "Using chat-history default" else "Use chat-history default") }
    RetentionSlider("${record.title} chat retention", days, saving) { value ->
        if (value == RetentionChoices.OFF || RetentionChoices.shorter(days, value)) proposed = value else apply(value)
    }
    proposed?.let { value -> AlertDialog(onDismissRequest = { proposed = null }, title = { Text("Change chat retention?") },
        text = { Text(if (value == -2) "Using the default removes unpinned ${record.title} chats older than ${ChatHistoryStore.retentionDays(context)} days and their photos. Pinned chats are kept. This cannot be undone."
            else if (value == RetentionChoices.OFF) "Stops saving new and updated ${record.title} chats. Existing saved chats retain their expiry dates."
            else "Unpinned ${record.title} chats older than $value days and their photos will be deleted now. Pinned chats are kept. This cannot be undone.") },
        confirmButton = { TextButton(onClick = { apply(value) }) { Text("Apply") } },
        dismissButton = { TextButton(onClick = { proposed = null }) { Text("Cancel") } }) }
}

@Composable
private fun AddProviderDialog(initialKind: ProviderKind, dismiss: () -> Unit) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    var kind by remember { mutableStateOf(initialKind) }
    var serviceMenu by remember { mutableStateOf(false) }
    var title by remember { mutableStateOf("") }
    var model by remember { mutableStateOf("") }
    var endpoint by remember { mutableStateOf("") }
    // Never put credentials in a saved-instance-state bundle.
    var secret by remember { mutableStateOf("") }
    var vision by remember { mutableStateOf(initialKind != ProviderKind.LM_STUDIO) }
    var connectionJob by remember { mutableStateOf<Job?>(null) }
    var checking by remember { mutableStateOf(false) }
    var connectionChecked by remember { mutableStateOf(false) }
    var busy by remember { mutableStateOf(false) }
    var error by remember { mutableStateOf<String?>(null) }
    var models by remember { mutableStateOf<List<ProviderModelChoice>>(emptyList()) }
    var modelMenu by remember { mutableStateOf(false) }
    val names = mapOf(ProviderKind.OPENAI to "OpenAI / ChatGPT models", ProviderKind.GEMINI to "Google Gemini", ProviderKind.CLAUDE to "Claude", ProviderKind.GROK to "Grok / xAI", ProviderKind.OPENAI_COMPATIBLE to "Compatible API", ProviderKind.LM_STUDIO to "LM Studio / My AI server")
    AlertDialog(onDismissRequest = { if (checking) connectionJob?.cancel() else if (!busy) dismiss() }, title = { Text(if (kind == ProviderKind.LM_STUDIO) "Add your AI server" else "Add online assistant") }, text = {
        Column(Modifier.fillMaxWidth().verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(12.dp)) {
            Text("Adding a connection does not send a chat or select it. Choose this assistant explicitly before sending.")
            if (kind == ProviderKind.LM_STUDIO) Text("Enable authentication in your server. Use a reachable HTTPS endpoint with normal certificate validation, directly or over a private VPN. LM Studio's default HTTP address is not encrypted; an API token does not encrypt HTTP. Android localhost is this phone. Ripple does not enable cleartext or bypass certificates, and never falls back to a cloud server.", style = MaterialTheme.typography.bodySmall)
            Box {
                OutlinedButton(onClick = { serviceMenu = true }, enabled = !busy, modifier = Modifier.fillMaxWidth()) {
                    Text(names.getValue(kind), Modifier.weight(1f))
                    Icon(Icons.Default.ArrowDropDown, "Choose online assistant service", Modifier.size(24.dp))
                }
                DropdownMenu(serviceMenu, onDismissRequest = { serviceMenu = false }) {
                    names.forEach { (value, label) -> DropdownMenuItem(text = { Text(label) }, onClick = { kind = value; serviceMenu = false; error = null; models = emptyList(); model = ""; vision = value != ProviderKind.LM_STUDIO; connectionChecked = false }) }
                }
            }
            OutlinedTextField(title, { title = it.take(60) }, label = { Text("Name in Ripple") }, enabled = !busy, singleLine = true)
            OutlinedTextField(model, { model = it.take(160); if (kind == ProviderKind.LM_STUDIO) vision = false }, label = { Text("Model ID") }, supportingText = { Text(if (kind == ProviderKind.LM_STUDIO) "Exact ID advertised by your server; listed does not mean loaded or vision-capable." else "Use a model your API account can access.") }, enabled = !busy, singleLine = true)
            if (kind in setOf(ProviderKind.OPENAI_COMPATIBLE, ProviderKind.LM_STUDIO)) OutlinedTextField(endpoint, { endpoint = it.take(2048); connectionChecked = false; models = emptyList(); if (kind == ProviderKind.LM_STUDIO) vision = false }, label = { Text(if (kind == ProviderKind.LM_STUDIO) "Server HTTPS URL (root or /v1)" else "HTTPS API base URL") }, enabled = !busy, singleLine = true)
            OutlinedTextField(secret, { secret = it.take(8192); connectionChecked = false; models = emptyList() }, label = { Text(if (kind == ProviderKind.LM_STUDIO) "Server API token" else "API key") }, visualTransformation = PasswordVisualTransformation(), keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Password, autoCorrectEnabled = false), enabled = !busy, singleLine = true)
            Text("Test/load models sends only the API token to the chosen endpoint for GET /models. No chat, photo, prompt or tool request is sent. A reachable private network is enough for your server; public internet is not required.", style = MaterialTheme.typography.bodySmall)
            OutlinedButton(enabled = !busy && secret.length >= 8 && (kind !in setOf(ProviderKind.OPENAI_COMPATIBLE, ProviderKind.LM_STUDIO) || endpoint.isNotBlank()), onClick = {
                busy = true; checking = true; error = null; connectionChecked = false
                connectionJob = scope.launch {
                    try { models = ProviderModelCatalog.fetch(context, kind, secret, endpoint); modelMenu = true; connectionChecked = true }
                    catch (cancelled: CancellationException) { throw cancelled }
                    catch (failure: Exception) { error = failure.message ?: "Models couldn't be loaded. Enter your exact API model ID." }
                    finally { busy = false; checking = false; connectionJob = null }
                }
            }) { Text(if (kind == ProviderKind.LM_STUDIO) "Test connection / list models" else "Load available models") }
            if (connectionChecked && kind == ProviderKind.LM_STUDIO) Text("Server reached. These are advertised model IDs; no model was loaded or tested for photos.", style = MaterialTheme.typography.bodySmall)
            if (models.isNotEmpty()) Box {
                TextButton(onClick = { modelMenu = true }, enabled = !busy) { Text("Choose from ${models.size} models") }
                DropdownMenu(modelMenu, onDismissRequest = { modelMenu = false }, modifier = Modifier.heightIn(max = 300.dp)) {
                    models.forEach { choice -> DropdownMenuItem(text = { Text(choice.id) }, onClick = { model = choice.id; modelMenu = false; if (kind == ProviderKind.LM_STUDIO) vision = false }) }
                }
            }
            Row(verticalAlignment = Alignment.CenterVertically) { Text(if (kind == ProviderKind.LM_STUDIO) "I verified this model accepts photos" else "Model accepts photos", Modifier.weight(1f)); Switch(vision, { vision = it }, enabled = !busy) }
            error?.let { Text(it, color = MaterialTheme.colorScheme.error) }
            if (busy) LinearProgressIndicator(Modifier.fillMaxWidth())
        }
    }, confirmButton = {
        TextButton(enabled = !busy && title.isNotBlank() && model.isNotBlank() && secret.isNotBlank(), onClick = {
            busy = true; error = null
            scope.launch {
                try { ProviderRegistry.addOnline(context, title, kind, model, secret, if (kind in setOf(ProviderKind.OPENAI_COMPATIBLE, ProviderKind.LM_STUDIO)) endpoint else "", vision); secret = ""; dismiss() }
                catch (cancelled: CancellationException) { throw cancelled }
                catch (failure: IllegalArgumentException) { error = failure.message ?: "Check the connection details." }
                catch (_: Exception) { error = "The connection couldn't be saved. Try again." }
                finally { busy = false }
            }
        }) { Text("Add") }
    }, dismissButton = { TextButton(enabled = !busy || checking, onClick = { if (checking) connectionJob?.cancel() else dismiss() }) { Text(if (checking) "Stop" else "Cancel") } })
}

@Composable
internal fun ProviderModelDialog(record: ProviderRecord, dismiss: () -> Unit) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    var model by remember(record.id) { mutableStateOf(if (record.userOwnedServer) record.effectiveModel else record.model) }
    var verifiedVision by remember(record.id) { mutableStateOf(record.vision) }
    var connectionJob by remember { mutableStateOf<Job?>(null) }
    var checking by remember { mutableStateOf(false) }
    var models by remember(record.id) { mutableStateOf<List<ProviderModelChoice>>(emptyList()) }
    var busy by remember { mutableStateOf(false) }
    var error by remember { mutableStateOf<String?>(null) }
    val records by ProviderRegistry.records.collectAsStateWithLifecycle()
    val current = records.firstOrNull { it.id == record.id } ?: record
    val choices = (listOf(ProviderModelChoice(current.model, current.model)) +
        current.preferredModel.takeIf(String::isNotBlank)?.let { listOf(ProviderModelChoice(it, it)) }.orEmpty() + models).distinctBy { it.id }
    AlertDialog(onDismissRequest = { if (checking) connectionJob?.cancel() else if (!busy) dismiss() }, title = { Text("${record.title} model") }, text = {
        Column(Modifier.fillMaxWidth().verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(10.dp)) {
            Text("Changes apply to the next submitted request. Hold a model to prefer it; hold it again to return to your saved selection.")
            if (record.userOwnedServer) {
                Text("Photo support belongs to the exact model. Changing or preferring a model clears its previous photo permission; confirm support before enabling it again. Your server is off device and may keep logs.", style = MaterialTheme.typography.bodySmall)
                Row(verticalAlignment = Alignment.CenterVertically) { Text("I verified this model accepts photos", Modifier.weight(1f)); Switch(verifiedVision, { verifiedVision = it }, enabled = !busy) }
            }
            if (current.preferredModel.isNotBlank()) Text("Preferred: ${current.preferredModel}", color = MaterialTheme.colorScheme.primary)
            OutlinedTextField(model, { model = it.take(160); if (record.userOwnedServer) verifiedVision = false }, enabled = !busy, singleLine = true, label = { Text("Exact API model ID") })
            Text("Load models contacts this provider with its saved API key. No chat or attachments are sent. Account access and photo support can differ by model.", style = MaterialTheme.typography.bodySmall)
            OutlinedButton(enabled = !busy, onClick = {
                busy = true; checking = true; error = null
                connectionJob = scope.launch {
                    try { models = ProviderModelCatalog.fetch(context, record.kind, ProviderRegistry.credential(context, record.id), record.endpoint) }
                    catch (cancelled: CancellationException) { throw cancelled }
                    catch (failure: Exception) { error = failure.message ?: "The model list couldn't be loaded." }
                    finally { busy = false; checking = false; connectionJob = null }
                }
            }) { Text("Load available models") }
            choices.forEach { choice ->
                PreferredModelChoice(choice.id, model == choice.id, current.preferredModel == choice.id, !busy,
                    onClick = { model = choice.id; if (record.userOwnedServer) verifiedVision = false }, onLongClick = {
                        busy = true; error = null
                        scope.launch {
                            try { ProviderRegistry.togglePreferredModel(context, record.id, choice.id); dismiss() }
                            catch (cancelled: CancellationException) { throw cancelled }
                            catch (failure: Exception) { error = failure.message ?: "The preferred model couldn't be saved." }
                            finally { busy = false }
                        }
                    })
            }
            if (busy) LinearProgressIndicator(Modifier.fillMaxWidth())
            error?.let { Text(it, color = MaterialTheme.colorScheme.error) }
        }
    }, confirmButton = { TextButton(enabled = !busy && model.isNotBlank(), onClick = {
        busy = true; error = null
        scope.launch {
            try { ProviderRegistry.updateModel(context, record.id, model, verifiedVision.takeIf { record.userOwnedServer }); dismiss() }
            catch (cancelled: CancellationException) { throw cancelled }
            catch (failure: Exception) { error = failure.message ?: "The model choice couldn't be saved." }
            finally { busy = false }
        }
    }) { Text("Save") } }, dismissButton = { TextButton(enabled = !busy || checking, onClick = { if (checking) connectionJob?.cancel() else dismiss() }) { Text(if (checking) "Stop" else "Cancel") } })
}

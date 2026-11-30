package com.plasticbuild.ripple.ui

import com.plasticbuild.ripple.ui.BlurredAlertDialog as AlertDialog

import android.net.Uri
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.launch
import com.plasticbuild.ripple.*

@Composable
internal fun ImportedModelSettings() {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val models by ImportedLocalModels.models.collectAsStateWithLifecycle()
    val status by ImportedLocalModels.status.collectAsStateWithLifecycle()
    var importing by rememberSaveable { mutableStateOf(false) }
    var binding by remember { mutableStateOf<ImportedLocalModel?>(null) }
    var removing by remember { mutableStateOf<ImportedLocalModel?>(null) }
    var error by remember { mutableStateOf<String?>(null) }
    val working = status.phase in setOf(LocalImportPhase.COPYING, LocalImportPhase.VALIDATING)
    LaunchedEffect(Unit) { ImportedLocalModels.refresh(context) }
    GlassPanel(Modifier.fillMaxWidth()) {
        Column(Modifier.padding(20.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
            Text("Your local models", style = MaterialTheme.typography.titleLarge)
            Text("Import a compatible chat model and its vision file. Each assistant stays linked to the model you chose; importing another never replaces existing chats.")
            if (working) {
                if (status.totalBytes > 0 && status.phase == LocalImportPhase.COPYING)
                    LinearProgressIndicator(progress = { (status.copiedBytes.toFloat() / status.totalBytes).coerceIn(0f, 1f) }, modifier = Modifier.fillMaxWidth())
                else LinearProgressIndicator(Modifier.fillMaxWidth())
                Text(if (status.phase == LocalImportPhase.VALIDATING) "Checking compatibility and running an offline test…" else "Copying model files… ${status.copiedBytes / 1_000_000} MB")
                TextButton(onClick = { ImportedLocalModels.cancel() }) { Text("Cancel import") }
            }
            models.forEach { model -> key(model.id) {
                Text(model.name, style = MaterialTheme.typography.titleMedium)
                Text("${(model.modelBytes + model.projectorBytes) / 1_000_000} MB · Private on this device", style = MaterialTheme.typography.bodySmall)
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    OutlinedButton(onClick = { binding = model }, enabled = !working) { Text("Add assistant") }
                    TextButton(onClick = { removing = model }, enabled = !working) { Text("Delete files") }
                }
                HorizontalDivider()
            } }
            OutlinedButton(onClick = { importing = true }, enabled = !working) { Text("Import model files") }
            Text("Currently supports Qwen3.5-0.8B-compatible GGUF chat models with their matching vision projector. Other model families need a compatible runtime before they can be used.", style = MaterialTheme.typography.bodySmall)
            (error ?: status.message)?.let { Text(it, color = if (error != null || status.phase == LocalImportPhase.ERROR) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.onSurfaceVariant, style = MaterialTheme.typography.bodySmall) }
        }
    }
    if (importing) ImportModelDialog { importing = false }
    binding?.let { model ->
        var title by remember(model.id) { mutableStateOf("Local AI · ${model.name}".take(60)) }
        var saving by remember { mutableStateOf(false) }
        AlertDialog(onDismissRequest = { if (!saving) binding = null }, title = { Text("Add local assistant") },
            text = { OutlinedTextField(title, { title = it.take(60) }, label = { Text("Name in Ripple") }, enabled = !saving, singleLine = true) },
            confirmButton = { TextButton(enabled = !saving && title.isNotBlank(), onClick = {
                saving = true
                scope.launch {
                    try { ProviderRegistry.addLocal(context, title, model.id); binding = null; error = null }
                    catch (cancelled: CancellationException) { throw cancelled }
                    catch (failure: Exception) { error = failure.message ?: "This assistant couldn't be saved."; binding = null }
                    finally { saving = false }
                }
            }) { Text("Add") } }, dismissButton = { TextButton(enabled = !saving, onClick = { binding = null }) { Text("Cancel") } })
    }
    removing?.let { model -> AlertDialog(onDismissRequest = { removing = null }, title = { Text("Delete ${model.name}?") },
        text = { Text("This removes the model files. Chats and memory stay saved, but assistants using this model cannot reply until you choose another model in a new assistant profile.") },
        confirmButton = { TextButton(onClick = { ImportedLocalModels.delete(context, model.id); removing = null }) { Text("Delete files") } },
        dismissButton = { TextButton(onClick = { removing = null }) { Text("Keep") } }) }
}

@Composable
private fun ImportModelDialog(dismiss: () -> Unit) {
    val context = LocalContext.current
    var name by rememberSaveable { mutableStateOf("") }
    var model by rememberSaveable { mutableStateOf<String?>(null) }
    var projector by rememberSaveable { mutableStateOf<String?>(null) }
    var modelGuard by rememberSaveable { mutableStateOf<String?>(null) }
    var projectorGuard by rememberSaveable { mutableStateOf<String?>(null) }
    var pickerError by remember { mutableStateOf<String?>(null) }
    val pickModel = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        ExternalActivityGuard.finish(context, modelGuard); modelGuard = null
        model = uri?.toString() ?: model
    }
    val pickProjector = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        ExternalActivityGuard.finish(context, projectorGuard); projectorGuard = null
        projector = uri?.toString() ?: projector
    }
    AlertDialog(onDismissRequest = dismiss, title = { Text("Import local model") }, text = {
        Column(Modifier.fillMaxWidth().verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(12.dp)) {
            Text("Choose two compatible GGUF files. Ripple copies and checks them privately, then tests text and image input offline.")
            OutlinedTextField(name, { name = it.take(60) }, label = { Text("Model name") }, singleLine = true)
            OutlinedButton(onClick = {
                try { pickerError = null; modelGuard = ExternalActivityGuard.begin(context); pickModel.launch(arrayOf("*/*")) }
                catch (failure: Exception) { ExternalActivityGuard.finish(context, modelGuard); modelGuard = null; pickerError = failure.message ?: "The file picker couldn't be opened." }
            }, modifier = Modifier.fillMaxWidth()) { Text(if (model == null) "Choose chat model" else "Chat model selected · Change") }
            OutlinedButton(onClick = {
                try { pickerError = null; projectorGuard = ExternalActivityGuard.begin(context); pickProjector.launch(arrayOf("*/*")) }
                catch (failure: Exception) { ExternalActivityGuard.finish(context, projectorGuard); projectorGuard = null; pickerError = failure.message ?: "The file picker couldn't be opened." }
            }, modifier = Modifier.fillMaxWidth()) { Text(if (projector == null) "Choose vision projector" else "Vision file selected · Change") }
            pickerError?.let { Text(it, color = MaterialTheme.colorScheme.error) }
            Text("The original files stay where they are. Keep this app open until validation finishes.", style = MaterialTheme.typography.bodySmall)
        }
    }, confirmButton = { TextButton(enabled = name.isNotBlank() && model != null && projector != null && model != projector, onClick = {
        ImportedLocalModels.importModel(context, name.trim(), Uri.parse(model), Uri.parse(projector)); dismiss()
    }) { Text("Import") } }, dismissButton = { TextButton(onClick = dismiss) { Text("Cancel") } })
}

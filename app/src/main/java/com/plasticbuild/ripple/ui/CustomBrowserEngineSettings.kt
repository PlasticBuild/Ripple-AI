package com.plasticbuild.ripple.ui

import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Add
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.ui.unit.dp
import com.plasticbuild.ripple.CustomBrowserEngine
import com.plasticbuild.ripple.CustomBrowserEngines
import com.plasticbuild.ripple.CustomBrowserUrlPolicy
import com.plasticbuild.ripple.EngineSupport

/** Browser-only destinations; API models are configured in the separate provider settings. */
@Composable
internal fun CustomBrowserEngineSettings() {
    val context = LocalContext.current
    val records by CustomBrowserEngines.records.collectAsState()
    LaunchedEffect(context) { CustomBrowserEngines.initialize(context) }
    var editing by remember { mutableStateOf<CustomBrowserEngine?>(null) }
    var adding by remember { mutableStateOf(false) }
    var deleting by remember { mutableStateOf<CustomBrowserEngine?>(null) }
    var error by remember { mutableStateOf<String?>(null) }
    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
        Text("Your search websites", style = MaterialTheme.typography.titleMedium)
        Text("Add a website to the Circle to Search browser picker. This does not add an AI model. For photos, the site must have its own image upload control; select Use selected area there.",
            style = MaterialTheme.typography.bodySmall)
        records.forEach { record ->
            Surface(shape = MaterialTheme.shapes.medium, tonalElevation = 1.dp) {
                Column(Modifier.fillMaxWidth().padding(12.dp)) {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Column(Modifier.weight(1f)) {
                            Text(record.title, style = MaterialTheme.typography.titleSmall)
                            Text(CustomBrowserUrlPolicy.origin(CustomBrowserUrlPolicy.landingUrl(record.urlTemplate)).orEmpty(),
                                style = MaterialTheme.typography.bodySmall)
                        }
                        Switch(record.enabled, { value ->
                            error = if (EngineSupport.setEnabled(context, record.id, value)) null else "Keep at least one search destination enabled."
                        }, Modifier.semantics { contentDescription = "Enable ${record.title}" })
                    }
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        TextButton(onClick = { editing = record }) { Text("Edit") }
                        TextButton(onClick = { deleting = record }) { Text("Delete") }
                    }
                }
            }
        }
        error?.let { Text(it, color = MaterialTheme.colorScheme.error, style = MaterialTheme.typography.bodySmall) }
        OutlinedButton(onClick = { adding = true }, enabled = records.size < CustomBrowserEngines.MAX_ENGINES) {
            Icon(Icons.Default.Add, null); Spacer(Modifier.width(8.dp)); Text("Add search website")
        }
    }
    if (adding || editing != null) CustomBrowserEngineEditor(editing, onDismiss = { adding = false; editing = null })
    deleting?.let { record ->
        BlurredAlertDialog(onDismissRequest = { deleting = null }, title = { Text("Delete ${record.title}?") },
            text = { Text("This removes the website from Circle to Search and cancels its pending selected-image handoff.") },
            confirmButton = { TextButton(onClick = { CustomBrowserEngines.delete(context, record.id); deleting = null }) { Text("Delete") } },
            dismissButton = { TextButton(onClick = { deleting = null }) { Text("Cancel") } })
    }
}

@Composable
private fun CustomBrowserEngineEditor(record: CustomBrowserEngine?, onDismiss: () -> Unit) {
    val context = LocalContext.current
    var title by remember(record?.id) { mutableStateOf(record?.title.orEmpty()) }
    var template by remember(record?.id) { mutableStateOf(record?.urlTemplate.orEmpty()) }
    var error by remember(record?.id) { mutableStateOf<String?>(null) }
    BlurredAlertDialog(onDismissRequest = onDismiss,
        title = { Text(if (record == null) "Add search website" else "Edit search website") },
        text = {
            Column(Modifier.verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(12.dp)) {
                OutlinedTextField(title, { title = it.take(64); error = null }, label = { Text("Name") },
                    singleLine = true, modifier = Modifier.fillMaxWidth())
                OutlinedTextField(template, { template = it.take(4096); error = null }, label = { Text("HTTPS website or search URL") },
                    keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Uri), minLines = 2, maxLines = 4,
                    modifier = Modifier.fillMaxWidth())
                Text("Use {query} where search words go, or enter the site's homepage.", style = MaterialTheme.typography.bodySmall)
                Text("Example: https://example.com/search?q={query}. A homepage opens without sending search words. Photos stay in Ripple until you use the site's own upload control and choose Use selected area.",
                    style = MaterialTheme.typography.bodySmall)
                error?.let { Text(it, color = MaterialTheme.colorScheme.error, style = MaterialTheme.typography.bodySmall) }
            }
        },
        confirmButton = { TextButton(onClick = {
            error = CustomBrowserUrlPolicy.nameError(title) ?: CustomBrowserUrlPolicy.urlError(template)
            if (error == null) try { CustomBrowserEngines.save(context, record?.id, title, template); onDismiss() }
            catch (failure: IllegalArgumentException) { error = failure.message ?: "The website could not be saved." }
        }) { Text("Save") } },
        dismissButton = { TextButton(onClick = onDismiss) { Text("Cancel") } })
}

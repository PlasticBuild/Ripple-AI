package com.plasticbuild.ripple.ui

import androidx.compose.foundation.layout.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.plasticbuild.ripple.*

@Composable
internal fun ImageGenerationSettingsPanel() {
    val context = LocalContext.current
    val records by ProviderRegistry.records.collectAsStateWithLifecycle()
    val revision by ImageGenerationSettings.revision.collectAsStateWithLifecycle()
    val saved = remember(context, revision) { ImageGenerationSettings.selection(context) }
    if (!ImageGenerationSettings.visible(records, saved)) return
    val candidates = remember(records) { ImageGenerationSettings.candidates(records) }
    var providerId by remember(saved) { mutableStateOf(saved.providerId) }
    var model by remember(saved) { mutableStateOf(saved.model) }
    var menu by remember { mutableStateOf(false) }
    var error by remember { mutableStateOf<String?>(null) }
    val selected = candidates.firstOrNull { it.id == providerId }
    GlassPanel(Modifier.fillMaxWidth().testTag("image-generation-settings")) {
        Column(Modifier.padding(20.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
            Text("Online image generation", style = MaterialTheme.typography.titleLarge)
            Text("Choose where new image requests go. This choice is separate from your chat assistant.", style = MaterialTheme.typography.bodySmall)
            if (saved.providerId != "lumo" && candidates.none { it.id == saved.providerId }) Text(
                "Your saved image connection is unavailable or no longer supports image generation. Choose Lumo or another available connection, then save to restore image requests.",
                modifier = Modifier.testTag("image-generation-recovery"), style = MaterialTheme.typography.bodySmall)
            Box {
                OutlinedButton(onClick = { menu = true }, modifier = Modifier.fillMaxWidth().testTag("image-generation-provider")) {
                    Text(selected?.title ?: "Selected connection unavailable")
                }
                DropdownMenu(menu, onDismissRequest = { menu = false }) {
                    candidates.forEach { candidate -> DropdownMenuItem(text = { Text(candidate.title) }, onClick = {
                        providerId = candidate.id
                        model = if (candidate.id == saved.providerId) saved.model else ""
                        menu = false; error = null
                    }) }
                }
            }
            if (providerId != "lumo" && selected != null) OutlinedTextField(model, { model = it.take(160); error = null },
                modifier = Modifier.fillMaxWidth().testTag("image-generation-model"), singleLine = true,
                label = { Text("Image-generation model ID") }, supportingText = { Text("Enter an image-capable model your API account can access. A chat model may not generate images.") })
            else if (providerId == "lumo") Text("Lumo uses its selected model and native image tool. Availability depends on your Lumo session.", style = MaterialTheme.typography.bodySmall)
            if (candidates.size == 1) Text("Only Lumo is currently available. Added OpenAI, Gemini, Grok and compatible image APIs can be selected here.", style = MaterialTheme.typography.bodySmall)
            Text("Only your new image prompt is sent for generation. Local only blocks online generation. Editing photos uses Lumo and its separate sharing approval.", style = MaterialTheme.typography.bodySmall)
            error?.let { Text(it, color = MaterialTheme.colorScheme.error) }
            Button(onClick = {
                try { ImageGenerationSettings.set(context, providerId, model, records); error = null }
                catch (failure: IllegalArgumentException) { error = failure.message ?: "Choose an image provider and model." }
            }, enabled = selected != null && (providerId == "lumo" || ImageGenerationSettings.validModel(selected.kind, model.trim())) &&
                ImageGenerationSettings.Selection(providerId, if (providerId == "lumo") "" else model.trim()) != saved,
                modifier = Modifier.testTag("image-generation-save")) { Text("Save image provider") }
        }
    }
}

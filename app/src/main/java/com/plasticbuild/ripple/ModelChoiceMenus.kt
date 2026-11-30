package com.plasticbuild.ripple

import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.layout.*
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Check
import androidx.compose.material.icons.filled.Star
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.Alignment
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.plasticbuild.ripple.ui.rememberLocalModelReadiness

/** Manual installed choices may load locally; Automatic/Fusion choices change preferences only. */
@Composable
internal fun LocalModelPreferenceMenu(fusion: Boolean, enabled: Boolean,
    readiness: LocalModelReadiness? = rememberLocalModelReadiness(), onSelected: () -> Unit) {
    val context = LocalContext.current
    val revision by LocalFusion.revision.collectAsStateWithLifecycle()
    val selectionRevision by LocalModelManager.selectionRevision.collectAsStateWithLifecycle()
    val visibilityRevision by OptionalModelSettings.revision.collectAsStateWithLifecycle()
    val status by LocalModelManager.status.collectAsStateWithLifecycle()
    val preparation by LocalVisionRuntime.preparation.collectAsStateWithLifecycle()
    val preferred = remember(revision) { LocalFusion.preferredProfileId(context) }
    val selected = remember(status.profileId, selectionRevision) { LocalModelManager.selectedProfile(context).id }
    val automatic = remember(selectionRevision, status.profileId) { LocalModelManager.automatic(context) }
    val choices = remember(context, visibilityRevision, readiness, fusion) {
        OptionalModelSettings.chatChoices(OptionalModelSettings.enabled(context), readiness, fusion,
            directCompatibility = DirectHexagonAvailability.available())
    }
    Text(if (fusion) "Fusion preference (Fusion still chooses each reply)" else "Local AI model", Modifier.padding(horizontal = 12.dp, vertical = 4.dp), style = MaterialTheme.typography.labelLarge)
    DropdownMenuItem(text = { Column {
        Text("Automatic")
        Text("Choose an installed model for available resources", style = MaterialTheme.typography.bodySmall)
    } }, enabled = enabled, modifier = Modifier.testTag(if (fusion) "fusion-preferred-automatic" else "local-model-automatic"),
        trailingIcon = { if (if (fusion) preferred == null else automatic) Icon(Icons.Default.Check, "Selected") },
        onClick = { if (fusion) LocalFusion.setPreferredProfile(context, null) else LocalModelManager.selectAutomatic(context); onSelected() })
    choices.forEachIndexed { index, profile ->
        if (!fusion && DirectHexagonAvailability.available() && LocalModelCatalog.retiredFromChoices(profile) &&
            (index == 0 || !LocalModelCatalog.retiredFromChoices(choices[index - 1])))
            Text("Installed compatibility models (Direct Hexagon)", Modifier.padding(horizontal = 12.dp, vertical = 4.dp), style = MaterialTheme.typography.labelLarge)
        DropdownMenuItem(text = { Column {
            Text(profile.title)
            Text(if (!fusion && !automatic && preparation.profileId == profile.id)
                preparation.label ?: profile.modelName else profile.modelName, style = MaterialTheme.typography.bodySmall)
        } }, enabled = enabled, modifier = Modifier.testTag("local-model-${profile.id}"),
            trailingIcon = { if (profile.id == if (fusion) preferred else selected.takeUnless { automatic }) Icon(Icons.Default.Check, "Selected") },
            onClick = {
                if (fusion) LocalFusion.setPreferredProfile(context, profile.id)
                else LocalModelManager.selectAndPrepareProfile(context, profile.id)
                onSelected()
            })
    }
    if (fusion) Text("This is a preference, not a fixed model: it applies when installed and safe to load, and memory, heat or battery pressure can choose a smaller pack. Fusion stays on. To always use one model, turn Fusion off and choose it as the Local AI model.", Modifier.padding(horizontal = 12.dp, vertical = 4.dp), style = MaterialTheme.typography.bodySmall)
    else if (!automatic) Text("Choosing an installed model starts loading it now; progress appears inside the chat bar.", Modifier.padding(horizontal = 12.dp, vertical = 4.dp), style = MaterialTheme.typography.bodySmall)
}

/** Build 60: an explicit manual model load keeps running after the menu closes; this shows it beside the composer. */
@Composable
internal fun LocalModelPreparationNotice(localChat: Boolean, modifier: Modifier = Modifier) {
    val preparation by LocalVisionRuntime.preparation.collectAsStateWithLifecycle()
    var readyShown by remember { mutableStateOf<Long?>(null) }
    LaunchedEffect(preparation) {
        if (preparation.phase == LocalModelPreparationPhase.READY) { readyShown = preparation.request; kotlinx.coroutines.delay(4_000); readyShown = null }
    }
    if (!localChat) return
    if (preparation.phase == LocalModelPreparationPhase.READY && readyShown != preparation.request) return
    val message = LocalModelPreparationText.message(preparation) ?: return
    Row(modifier.fillMaxWidth().padding(horizontal = 12.dp, vertical = 6.dp).testTag("local-model-preparation"),
        verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        if (preparation.phase == LocalModelPreparationPhase.LOADING) CircularProgressIndicator(Modifier.size(16.dp), strokeWidth = 2.dp)
        Text(message, Modifier.weight(1f), style = MaterialTheme.typography.bodySmall)
        if (preparation.phase == LocalModelPreparationPhase.LOADING)
            TextButton(onClick = { LocalVisionRuntime.cancelManualPreparation() }, modifier = Modifier.testTag("local-model-preparation-cancel")) { Text("Cancel") }
    }
}

/** Shared indeterminate track while the selected local runtime loads or warms. */
@Composable
internal fun LocalModelLoadingTrack(loading: Boolean, modifier: Modifier = Modifier) {
    Box(modifier.fillMaxWidth().height(2.dp).padding(horizontal = 12.dp).testTag("local-model-loading-track")) {
        if (loading) LinearProgressIndicator(Modifier.fillMaxWidth().testTag("local-model-loading-progress"),
            color = MaterialTheme.colorScheme.primary, trackColor = MaterialTheme.colorScheme.primary.copy(alpha = .12f))
    }
}

/** Pure text and Send-gating rules for [LocalModelPreparationNotice]. */
internal object LocalModelPreparationText {
    fun title(state: LocalModelPreparationState): String? =
        LocalModelCatalog.profiles.firstOrNull { it.id == state.profileId }?.title
    fun message(state: LocalModelPreparationState): String? {
        val name = title(state)
        if (state.operation == LocalModelPreparationOperation.PREPARE_FILES) return when (state.phase) {
            LocalModelPreparationPhase.IDLE -> null
            LocalModelPreparationPhase.LOADING -> if (state.stopping) "Stopping model preparation…" else
                "Preparing ${name ?: "the selected model"} for first use. Your original download and chat are kept."
            LocalModelPreparationPhase.READY -> "Model files prepared"
            LocalModelPreparationPhase.ERROR -> "Could not prepare ${name ?: "the selected model"}. Choose it again to retry."
        }
        return when (state.phase) {
            LocalModelPreparationPhase.IDLE -> null
            LocalModelPreparationPhase.LOADING -> "Loading ${name ?: "the selected model"} on this device. Send is available when it is ready; your chat is kept."
            LocalModelPreparationPhase.READY -> "${name ?: "The selected model"} is loaded and ready."
            LocalModelPreparationPhase.ERROR -> "Could not load ${name ?: "the selected model"}. Send a message to try again, or choose another model."
        }
    }
    /** Sending during a load would interrupt it and start over; wait for it in a local chat only. Stop is never gated. */
    fun blocksSend(state: LocalModelPreparationState, localChat: Boolean): Boolean =
        localChat && state.phase == LocalModelPreparationPhase.LOADING
}

@Composable
internal fun LumoModelMenu(enabled: Boolean, onSelected: () -> Unit) {
    val context = LocalContext.current
    val revision by LumoModelSettings.revision.collectAsStateWithLifecycle()
    val selected = remember(revision) { LumoModelSettings.get(context) }
    val preferred = remember(revision) { LumoModelSettings.preferred(context) }
    Text("Hold a model to prefer it; hold it again to use your saved selection.", Modifier.padding(horizontal = 12.dp, vertical = 8.dp), style = MaterialTheme.typography.bodySmall)
    LumoModel.entries.forEach { model ->
        PreferredModelChoice(model.title, selected == model, preferred == model, enabled,
            Modifier.testTag("lumo-model-${model.id}"),
            onClick = { LumoModelSettings.set(context, model); onSelected() },
            onLongClick = { LumoModelSettings.togglePreferred(context, model); onSelected() })
    }
}

/** One gesture owner so a long press never also performs the ordinary selection. */
@OptIn(ExperimentalFoundationApi::class)
@Composable
internal fun PreferredModelChoice(title: String, selected: Boolean, preferred: Boolean, enabled: Boolean,
    modifier: Modifier = Modifier, onClick: () -> Unit, onLongClick: () -> Unit) {
    Row(modifier.fillMaxWidth().heightIn(min = 48.dp).combinedClickable(enabled = enabled,
        onClick = onClick, onLongClick = onLongClick,
        onLongClickLabel = if (preferred) "Clear preferred model" else "Make preferred model")
        .padding(horizontal = 12.dp, vertical = 8.dp), verticalAlignment = Alignment.CenterVertically) {
        Column(Modifier.weight(1f)) {
            Text(title, color = MaterialTheme.colorScheme.onSurface.copy(alpha = if (enabled) 1f else .38f))
            if (preferred) Text("Preferred", style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.primary)
        }
        if (preferred) Icon(Icons.Default.Star, "Preferred model", Modifier.size(20.dp), tint = MaterialTheme.colorScheme.primary)
        else if (selected) Icon(Icons.Default.Check, "Selected", Modifier.size(20.dp))
    }
}

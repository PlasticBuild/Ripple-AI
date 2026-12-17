package com.plasticbuild.ripple.ui

import androidx.compose.foundation.layout.*
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.platform.LocalSoftwareKeyboardController
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.plasticbuild.ripple.*
import com.plasticbuild.ripple.data.SearchEngine

/** Presentation only: agent choices and a provider's supported model choices are separate. */
internal object CapturePickerPresentation {
    enum class ModelMenu { LOCAL, LUMO, DUCK, CUSTOM, NONE }
    fun agentLabel(engine: SearchEngine, displayName: String): String = when (engine) {
        SearchEngine.LocalAI -> "Local AI"
        SearchEngine.Google -> "Google AI"
        SearchEngine.Lumo -> "Lumo"
        else -> displayName
    }
    fun modelMenu(engine: SearchEngine): ModelMenu = when (engine) {
        SearchEngine.LocalAI -> ModelMenu.LOCAL
        SearchEngine.Lumo -> ModelMenu.LUMO
        SearchEngine.DuckAi -> ModelMenu.DUCK
        is SearchEngine.Custom -> ModelMenu.CUSTOM
        else -> ModelMenu.NONE
    }
    fun modelLabel(engine: SearchEngine, agentLabel: String, fusion: Boolean, automatic: Boolean,
        localTitle: String, lumoTitle: String, duckTitle: String = "Choose model", customTitle: String = agentLabel): String = when (modelMenu(engine)) {
        ModelMenu.LOCAL -> when { fusion -> "Fusion"; automatic -> "Automatic"; else -> localTitle }
        ModelMenu.LUMO -> lumoTitle
        ModelMenu.DUCK -> duckTitle
        ModelMenu.CUSTOM -> customTitle
        ModelMenu.NONE -> agentLabel
    }
}

/** Capture header: only changes agents through the existing capture-owner handoff. */
@Composable
internal fun CaptureAgentPicker(selected: SearchEngine, engines: List<SearchEngine>, busy: Boolean,
    onChoose: (SearchEngine) -> Unit, modifier: Modifier = Modifier, initializing: Boolean = false, needsSelection: Boolean = false) {
    val context = LocalContext.current
    val focus = LocalFocusManager.current
    val keyboard = LocalSoftwareKeyboardController.current
    var expanded by remember(selected) { mutableStateOf(false) }
    val records by ProviderRegistry.records.collectAsStateWithLifecycle()
    val label = if (needsSelection) "Choose engine" else if (initializing) "Loading engines…" else CapturePickerPresentation.agentLabel(selected, selected.getDisplayName(context))
    LaunchedEffect(busy) { if (busy) expanded = false }
    Box(modifier) {
        TextButton(onClick = {
            if (!expanded) { focus.clearFocus(); keyboard?.hide() }
            expanded = !expanded
        }, enabled = !busy,
            colors = ButtonDefaults.textButtonColors(
                containerColor = MaterialTheme.colorScheme.surfaceContainerHigh,
                contentColor = MaterialTheme.colorScheme.onSurface,
                disabledContainerColor = MaterialTheme.colorScheme.surfaceContainerHigh,
                disabledContentColor = MaterialTheme.colorScheme.onSurfaceVariant),
            contentPadding = PaddingValues(horizontal = 12.dp, vertical = 8.dp),
            modifier = Modifier.heightIn(min = 48.dp).testTag("screen-search-agent-selector")
                .semantics { contentDescription = "$label, choose screen search agent" }) {
            Text(label, Modifier.weight(1f, fill = false), maxLines = 1, overflow = TextOverflow.Ellipsis,
                style = MaterialTheme.typography.titleSmall)
            Spacer(Modifier.width(5.dp))
            Icon(if (expanded) Icons.Default.ExpandLess else Icons.Default.ExpandMore, null, Modifier.size(18.dp))
        }
        ProviderSelectionMenu(expanded, onDismiss = { expanded = false }) {
            Text("Screen search agents", Modifier.padding(horizontal = 12.dp, vertical = 8.dp), style = MaterialTheme.typography.labelLarge)
            val selectedProvider = CaptureProviderRoutes.nativeProvider(selected.name) ?: if (selected == SearchEngine.Google) ChatProvider.GOOGLE else null
            engines.forEach { engine ->
                val engineLabel = CapturePickerPresentation.agentLabel(engine, engine.getDisplayName(context))
                DropdownMenuItem(text = { Text(engineLabel) }, enabled = !busy,
                    modifier = Modifier.testTag("screen-search-agent-${engine.name}"),
                    leadingIcon = { Icon(if (engine == SearchEngine.LocalAI) Icons.Default.PhoneAndroid else Icons.Default.Search, null) },
                    trailingIcon = {
                        Row(verticalAlignment = androidx.compose.ui.Alignment.CenterVertically) {
                            if (!initializing && !needsSelection && engine == selected) Icon(Icons.Default.Check, "Selected")
                            IconButton(onClick = {
                                expanded = false
                                if (EngineSupport.startWith(context, engine.name)) android.widget.Toast.makeText(context,
                                    "Next Circle to Search starts with $engineLabel", android.widget.Toast.LENGTH_SHORT).show()
                            }, enabled = !busy && EngineSupport.enabled(context, engine.name),
                                modifier = Modifier.testTag("screen-search-start-with-${engine.name}")) {
                                Icon(Icons.Default.KeyboardArrowUp, "Use $engineLabel for new Circle to Search")
                            }
                        }
                    },
                    onClick = { expanded = false; onChoose(engine) })
            }
            records.firstOrNull { it.id == selectedProvider?.key }?.let {
                HorizontalDivider()
                ProviderCapabilityLine(it, Modifier.padding(horizontal = 12.dp, vertical = 8.dp))
            }
        }
    }
}

/** Composer header: only the selected agent's existing model/mode controls, never an agent handoff. */
@Composable
internal fun CaptureModelPicker(selected: SearchEngine, busy: Boolean, modelBusy: Boolean,
    modifier: Modifier = Modifier, actions: @Composable RowScope.() -> Unit = {}) {
    val context = LocalContext.current
    val focus = LocalFocusManager.current
    val keyboard = LocalSoftwareKeyboardController.current
    var expanded by remember(selected) { mutableStateOf(false) }
    val kind = CapturePickerPresentation.modelMenu(selected)
    val records by ProviderRegistry.records.collectAsStateWithLifecycle()
    val custom = (selected as? SearchEngine.Custom)?.let { route -> records.firstOrNull { it.id == route.providerId } }
    var customModelOpen by remember(selected) { mutableStateOf(false) }
    val fusionRevision by LocalFusion.revision.collectAsStateWithLifecycle()
    val selectionRevision by LocalModelManager.selectionRevision.collectAsStateWithLifecycle()
    val modelStatus by LocalModelManager.status.collectAsStateWithLifecycle()
    val lumoRevision by LumoModelSettings.revision.collectAsStateWithLifecycle()
    val duckRevision by DuckAiSettings.revision.collectAsStateWithLifecycle()
    val local = kind == CapturePickerPresentation.ModelMenu.LOCAL
    val fusion = if (local) remember(fusionRevision) { LocalFusion.enabled(context) } else false
    val automatic = if (local) remember(selectionRevision, modelStatus.profileId) { LocalModelManager.automatic(context) } else false
    val profile = if (local) remember(selectionRevision, modelStatus.profileId) { LocalModelManager.selectedProfile(context) } else null
    val selection = if (automatic) "automatic" else profile?.id
    val captureReadiness = LocalCaptureModelReadiness.current
    // Only Local AI inspects managed models, reusing its existing capture-owned readiness.
    val readiness = if (!local) null else if (captureReadiness?.matches(requireNotNull(selection), fusion) == true)
        captureReadiness.readiness else rememberLocalModelReadiness(requireNotNull(selection))
    val lumoTitle = if (kind == CapturePickerPresentation.ModelMenu.LUMO)
        remember(lumoRevision) { LumoModelSettings.get(context).title } else ""
    val duckTitle = if (kind == CapturePickerPresentation.ModelMenu.DUCK)
        remember(duckRevision) { DuckAiWebsiteContract.models.firstOrNull { it.id == DuckAiSettings.model(context) }?.title ?: "Choose model" } else ""
    val label = CapturePickerPresentation.modelLabel(selected,
        CapturePickerPresentation.agentLabel(selected, selected.getDisplayName(context)),
        fusion, automatic, profile?.title.orEmpty(), lumoTitle, duckTitle,
        custom?.effectiveModel?.takeIf(String::isNotBlank) ?: custom?.title ?: "Unavailable provider")
    val customModelAvailable = custom?.let { it.enabled && it.kind != ProviderKind.LOCAL } == true
    val hasChoices = kind != CapturePickerPresentation.ModelMenu.NONE && (kind != CapturePickerPresentation.ModelMenu.CUSTOM || customModelAvailable)
    LaunchedEffect(busy,modelBusy,custom) {
        if (busy) expanded = false
        if (busy || modelBusy) customModelOpen = false
        if (!customModelAvailable) customModelOpen = false
    }
    if (customModelOpen && customModelAvailable && !busy && !modelBusy)
        ProviderModelDialog(requireNotNull(custom)) { customModelOpen = false }
    ComposerProviderPicker(modifier.fillMaxWidth(), expanded && hasChoices, onDismiss = { expanded = false },
        controls = {
            Box(Modifier.weight(1f)) {
                if (hasChoices) TextButton(onClick = {
                    if (!expanded) { focus.clearFocus(); keyboard?.hide() }
                    if (kind == CapturePickerPresentation.ModelMenu.CUSTOM) customModelOpen = true else expanded = !expanded
                }, enabled = !busy && (kind != CapturePickerPresentation.ModelMenu.CUSTOM || !modelBusy), contentPadding = PaddingValues(horizontal = 8.dp, vertical = 8.dp),
                    modifier = Modifier.heightIn(min = 48.dp).testTag("screen-search-model-selector")
                        .semantics { contentDescription = "$label, choose model or mode for the current agent" }) {
                    Text(label, Modifier.weight(1f, fill = false), maxLines = 1, overflow = TextOverflow.Ellipsis,
                        style = MaterialTheme.typography.titleSmall)
                    Spacer(Modifier.width(5.dp))
                    Icon(if (expanded) Icons.Default.ExpandLess else Icons.Default.ExpandMore, null, Modifier.size(18.dp))
                } else Text(label, Modifier.padding(horizontal = 8.dp, vertical = 8.dp)
                    .testTag("screen-search-agent-context"), maxLines = 1, overflow = TextOverflow.Ellipsis,
                    style = MaterialTheme.typography.titleSmall, color = MaterialTheme.colorScheme.onSurface)
            }
            actions()
        }, choices = {
            when (kind) {
                CapturePickerPresentation.ModelMenu.LOCAL -> {
                    LocalThinkingModeMenuRow()
                    DropdownMenuItem(text = { Text("Fusion") }, enabled = !busy && !modelBusy && readiness?.usable("automatic", true) == true,
                        modifier = Modifier.testTag("screen-search-model-fusion"),
                        trailingIcon = { if (fusion) Icon(Icons.Default.Check, "Selected") },
                        onClick = { LocalFusion.setEnabled(context, true); expanded = false })
                    LocalModelPreferenceMenu(fusion, !busy && !modelBusy && readiness != null, readiness) { expanded = false }
                    if (fusion) DropdownMenuItem(text = { Text("Use single model mode") }, enabled = !busy && !modelBusy,
                        onClick = { LocalFusion.setEnabled(context, false); expanded = false })
                }
                CapturePickerPresentation.ModelMenu.LUMO -> LumoModelMenu(!busy && !modelBusy) { expanded = false }
                CapturePickerPresentation.ModelMenu.DUCK -> DuckAiModelMenu(!busy && !modelBusy) { expanded = false }
                CapturePickerPresentation.ModelMenu.CUSTOM -> Unit
                CapturePickerPresentation.ModelMenu.NONE -> Unit
            }
            if (hasChoices) {
                HorizontalDivider()
                DropdownMenuItem(text = { Text("Model settings") }, leadingIcon = { Icon(Icons.Default.Settings, null) },
                    onClick = { expanded = false; context.startActivity(MainActivity.modelSettingsIntent(context)) })
            }
        })
}

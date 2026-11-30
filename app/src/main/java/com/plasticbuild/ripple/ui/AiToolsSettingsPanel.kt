package com.plasticbuild.ripple.ui

import androidx.compose.foundation.layout.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.plasticbuild.ripple.*

/** Emits sections directly into the settings page so search anchors use page coordinates. */
@Composable
internal fun AiToolsSettingsPanel(
    section: (String) -> Modifier = { Modifier.fillMaxWidth() },
    visibleSections: Set<String>? = null,
    onPlansEnabledChanged: (Boolean) -> Unit,
) {
    val show: (String) -> Boolean = { visibleSections == null || it in visibleSections }
    val context = LocalContext.current
    val imageProviders by ProviderRegistry.records.collectAsStateWithLifecycle()
    val imageRevision by ImageGenerationSettings.revision.collectAsStateWithLifecycle()
    val imageSelection = remember(context, imageRevision) { ImageGenerationSettings.selection(context) }

    if (show("overview")) GlassPanel(section("overview")) {
        Column(Modifier.padding(20.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
            Text("Tools in AI chat", style = MaterialTheme.typography.titleMedium)
            Text("Ask for a tool in chat or attach a supported file. Local tools run on this device; some need an installed model or language pack. Online tools require a connection and follow Local only and your sharing approvals.", style = MaterialTheme.typography.bodySmall)
            if (CoreTestFeatures.documents) Column {
                Text("Document tools", style = MaterialTheme.typography.titleSmall)
                Text("Edit, scan and convert supported files inside chat with the optional local Document tool pack. Import or remove the ZIP with Document tool pack below; removal frees its stored space. Missing tools ask you to install the pack. Review returned files before Save or Share; originals are kept. Online conversion fallback asks before each upload.", style = MaterialTheme.typography.bodySmall)
            }
        }
    }
    // Build 60: the install/remove entry lives with the document tools instead of Developer options.
    if (CoreTestFeatures.documents && show("documentpack")) GlassPanel(section("documentpack")) { Column(Modifier.padding(20.dp)) { DocumentToolPackSettings() } }
    if (CoreTestFeatures.documents && show("pdfocr")) Column(section("pdfocr")) { PdfOcrSettingsControls() }
    if (CoreTestFeatures.conversions && show("conversionfallback")) Column(section("conversionfallback")) { ConversionFallbackToggle() }
    if (show("localutilities")) GlassPanel(section("localutilities")) {
        Column(Modifier.padding(20.dp)) { LocalUtilitySettingsControls() }
    }
    if (show("scenarios")) GlassPanel(section("scenarios")) { LocalScenarioSettingsControls() }
    if (show("taskplans")) GlassPanel(section("taskplans")) {
        Column(Modifier.padding(20.dp)) { MultiRequestPlansSettingsControls(onPlansEnabledChanged) }
    }
    if (show("imagesearch")) GlassPanel(section("imagesearch")) {
        Column(Modifier.padding(20.dp)) { ImageSearchSettingsControls() }
    }
    if (show("imagegeneration") && ImageGenerationSettings.visible(imageProviders, imageSelection)) {
        Column(section("imagegeneration")) { ImageGenerationSettingsPanel() }
    }

}

@Composable
private fun ConversionFallbackToggle() {
    val context = LocalContext.current
    val revision by ConversionFallbackSettings.revision.collectAsState()
    val routingRevision by ChatRoutingSettings.revision.collectAsState()
    val enabled = remember(revision) { ConversionFallbackSettings.enabled(context) }
    val localOnly = remember(routingRevision) { ChatRoutingSettings.localOnly(context) }
    GlassPanel(Modifier.fillMaxWidth(), radius = 24) {
        Row(Modifier.fillMaxWidth().padding(20.dp), verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(12.dp)) {
            Column(Modifier.weight(1f)) {
                Text("Online conversion fallback", style = MaterialTheme.typography.titleMedium)
                Text("Offer server conversion when local conversion cannot finish. Asks before each file upload. Disabled in Local only.",
                    style = MaterialTheme.typography.bodySmall)
            }
            Switch(enabled, onCheckedChange = { ConversionFallbackSettings.setEnabled(context, it) }, enabled = !localOnly,
                modifier = Modifier.testTag("online-conversion-fallback").semantics { contentDescription = "Online conversion fallback" })
        }
    }
}

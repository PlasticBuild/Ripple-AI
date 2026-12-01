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

/** Read-only source/eligibility preview. Metadata checks never download, select or load a model. */
@Composable
internal fun NpuCapabilitySettings() {
    var expanded by remember { mutableStateOf(false) }
    val context = LocalContext.current
    val revision by LocalInferencePreferences.revision.collectAsStateWithLifecycle()
    val selection by LocalModelManager.selectionRevision.collectAsStateWithLifecycle()
    val installations by LocalModelManager.installationRevision.collectAsStateWithLifecycle()
    val fusionRevision by LocalFusion.revision.collectAsStateWithLifecycle()
    val capabilities = remember { LocalNpuCapabilities.all() }
    var installed by remember { mutableStateOf(emptySet<String>()) }
    var runtimeDetected by remember { mutableStateOf(emptyMap<LocalNpuProvider, Boolean>()) }
    LaunchedEffect(context, expanded, revision, installations, selection) {
        if (expanded) {
            val detected = kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) {
                capabilities.filter { LocalModelManager.installedModel(context,it.profile.id)!=null }.map { it.profile.id }.toSet() to
                    mapOf(LocalNpuProvider.GENIEX to (GenieXAvailability.enabled && GenieXRuntimePack.installed(context)),
                        LocalNpuProvider.LITERT_LM to LiteRtNpuPolicy.runtimePackaged(java.io.File(context.applicationInfo.nativeLibraryDir)))
            }
            installed = detected.first; runtimeDetected = detected.second
        }
    }
    val backend = remember(context, revision) { LocalInferencePreferences.backend(context) }
    val provider = remember(context, revision) { LocalInferencePreferences.npuProvider(context) }
    val automatic = remember(context, selection) { LocalModelManager.automatic(context) }
    val fusion = remember(context, fusionRevision) { LocalFusion.enabled(context) }
    Column(Modifier.fillMaxWidth().testTag("npu-capability-inventory"), verticalArrangement = Arrangement.spacedBy(6.dp)) {
        Text("NPU model coverage", style = MaterialTheme.typography.titleMedium)
        if (BuildConfig.DIRECT_HEXAGON_ENABLED) Text("${capabilities.count { DirectNpuPresentation.catalogCompatible(it.profile) }} catalog-compatible GGUF packs. Direct Hexagon uses NPU language generation and CPU photo encoding. Each completed reply must pass its runtime execution checks.", style=MaterialTheme.typography.bodySmall)
        else Text("${capabilities.size} catalog packs; ${capabilities.count { it.textPathAdmitted }} exact experimental text paths. " +
            "Photos are not admitted on NPU. Build 63 phone qualification and operation-placement measurements are pending. " +
            "A requested or loaded NPU backend does not prove which operations ran there.",
            style = MaterialTheme.typography.bodySmall)
        Text("Rows preview each pack under the current compute/provider settings. File presence is a metadata check; the worker still verifies hashes, memory and request compatibility. Observed request backends remain in diagnostics.",
            style = MaterialTheme.typography.bodySmall)
        TextButton(onClick = { expanded = !expanded }, modifier = Modifier.testTag("npu-capability-expand")) {
            Text(if (expanded) "Hide model coverage and pins" else "Show model coverage and pins")
        }
        if (expanded) capabilities.forEach { capability ->
            Text(capability.profile.title, style = MaterialTheme.typography.titleSmall)
            if (BuildConfig.DIRECT_HEXAGON_ENABLED && DirectNpuPresentation.catalogCompatible(capability.profile)) {
                Text(DirectNpuPresentation.summary(capability.profile,true,DirectHexagonRuntimePack.supportedDevice(),BuildConfig.DIRECT_HEXAGON_RELEASE_QUALIFIED),style=MaterialTheme.typography.bodySmall,modifier=Modifier.testTag("npu-capability-${capability.profile.id}"))
                Text(if (capability.profile.id !in installed) "The managed model is not installed." else "File presence is not load authority. Memory, ownership, request shape and exact runtime pins are checked before use. Automatic needs a matching completed local comparison.",style=MaterialTheme.typography.bodySmall)
                Text("Runtime: ${DirectHexagonPolicy.RUNTIME_REVISION} · manifest ${DirectHexagonRuntimePack.MANIFEST_SHA}",style=MaterialTheme.typography.bodySmall)
            } else {
            Text(NpuCapabilityText.summary(capability, GenieXAvailability.enabled), style = MaterialTheme.typography.bodySmall,
                modifier = Modifier.testTag("npu-capability-${capability.profile.id}"))
            Text(NpuAdmissionText.summary(LocalNpuAdmission.preview(capability, backend, provider,
                GenieXAvailability.enabled, GenieXRuntimePack.supportedDevice(), automatic, fusion,
                capability.profile.id in installed, capability.provider?.let { runtimeDetected[it] } == true)),
                style = MaterialTheme.typography.bodySmall, modifier = Modifier.testTag("npu-eligibility-${capability.profile.id}"))
            if (capability.textPathAdmitted) Text(NpuCapabilityText.provenance(capability), style = MaterialTheme.typography.bodySmall)
            }
        }
    }
}

internal object NpuAdmissionText {
    fun summary(status: LocalNpuAdmissionStatus): String {
        val detail = when (status.reason) {
            LocalNpuAdmissionReason.CPU_SELECTED -> "Rust CPU is selected; NPU is not requested."
            LocalNpuAdmissionReason.VULKAN_SELECTED -> "Vulkan is selected; NPU is not requested."
            LocalNpuAdmissionReason.AUTOMATIC_COMPUTE -> "Automatic uses conservative CPU or a measured CPU/Vulkan choice; it does not admit NPU."
            LocalNpuAdmissionReason.LITERT_REQUIRES_NPU -> "This .litertlm pack requires Qualcomm NPU with LiteRT-LM; Rust CPU, Vulkan and Automatic cannot load it."
            LocalNpuAdmissionReason.GENIEX_NOT_IN_BUILD -> "This build has no GenieX bridge. A saved NPU choice keeps this same GGUF model on Rust CPU."
            LocalNpuAdmissionReason.AUTOMATIC_MODEL -> if (status.route == LocalNpuAdmissionRoute.SAME_MODEL_CPU)
                "Model Automatic excludes NPU; this GGUF request keeps its CPU path." else "This NPU-only pack requires a manual model choice."
            LocalNpuAdmissionReason.FUSION -> if (status.route == LocalNpuAdmissionRoute.SAME_MODEL_CPU)
                "Fusion excludes NPU; this GGUF request keeps its CPU path." else "This NPU-only pack cannot run through Fusion."
            LocalNpuAdmissionReason.UNSUPPORTED_DEVICE -> "Current NPU admission requires an ARM64 Snapdragon SM8750 phone with Android 12 or later."
            LocalNpuAdmissionReason.MODEL_NOT_ADMITTED -> "No NPU integration is admitted for this exact pack. Future GGUF partial offload needs architecture and operation checks; format alone is not proof."
            LocalNpuAdmissionReason.PROVIDER_MISMATCH -> "The selected NPU provider does not match this exact pack. The request is refused; the provider is not changed silently."
            LocalNpuAdmissionReason.MODEL_NOT_INSTALLED -> "The exact managed NPU model is not detected as installed."
            LocalNpuAdmissionReason.RUNTIME_NOT_DETECTED -> "The required NPU runtime files are not detected."
            LocalNpuAdmissionReason.EXACT_EXPERIMENTAL_TEXT -> "Exact experimental text path admitted by source policy. Files are detected; full worker validation and a compatible text request are still required."
        }
        return "Eligibility preview: $detail This is not an observed backend or operation-placement result."
    }
}

internal object NpuCapabilityText {
    fun summary(capability: LocalNpuCapability, genieX: Boolean): String {
        val path = when (capability.manualRoute(genieX)) {
            LocalNpuCatalogRoute.EXPERIMENTAL_GENIEX -> "Exact experimental GenieX text path; manual model and GenieX provider required."
            LocalNpuCatalogRoute.EXPERIMENTAL_LITERT_LM -> "Exact experimental LiteRT-LM text path; manual model and LiteRT-LM provider required."
            LocalNpuCatalogRoute.SAME_MODEL_CPU -> if (capability.provider == LocalNpuProvider.GENIEX)
                "GenieX is not enabled in this build. A saved NPU choice uses this same GGUF model on Rust CPU."
                else "No admitted NPU path for this exact pack. A saved NPU choice uses this same GGUF model on Rust CPU."
            LocalNpuCatalogRoute.UNSUPPORTED -> "No admitted NPU path for this exact pack; an explicit unsupported NPU request is refused."
        }
        val visibility = when (capability.visibility) {
            LocalNpuCatalogVisibility.ORDINARY -> "Ordinary model."
            LocalNpuCatalogVisibility.RETIRED -> "Retired from ordinary model choices; existing files remain recognized."
            LocalNpuCatalogVisibility.DEVELOPER -> "Developer-only model."
        }
        return "${capability.profile.id} · $visibility $path NPU photos: unavailable. " +
            "Operation placement, speed and answer quality: unqualified for Build 63."
    }

    fun provenance(capability: LocalNpuCapability): String = buildString {
        append("Pinned source: ${capability.profile.source}\nRevision: ${capability.profile.revision}\n")
        capability.profile.files.forEach { file ->
            append("${file.name} · ${file.size} bytes\nSHA-256: ${file.sha256}\n")
        }
        when (capability.provider) {
            LocalNpuProvider.GENIEX -> append("GenieX ${capability.runtimeVersion} · runtime manifest SHA-256: ${GenieXRuntimePack.MANIFEST_SHA}")
            LocalNpuProvider.LITERT_LM -> {
                append("LiteRT-LM ${capability.runtimeVersion} · pinned Qualcomm native files:")
                LiteRtNpuPolicy.RUNTIME.forEach { append("\n${it.name} · ${it.bytes} bytes · SHA-256: ${it.sha256}") }
            }
            LocalNpuProvider.DIRECT_HEXAGON -> append("Direct Hexagon diagnostic; no catalog qualification.")
            null -> append("No NPU runtime is admitted for this artifact.")
        }
        append("\nThese are source pins, not evidence of an installed file or successful NPU execution.")
    }
}

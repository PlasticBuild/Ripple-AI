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

/** The compute panel follows the effective Fusion preference, not an unrelated saved single-model choice. */
internal fun localComputeProfile(selected: LocalModelProfile, fusion: Boolean, preferredProfileId: String?,
    bonsaiPrimary: Boolean, bonsaiInstalled: Boolean): LocalModelProfile {
    if (!fusion) return selected
    return preferredProfileId?.let(LocalModelCatalog::requireProfile)
        ?: LocalModelCatalog.bonsai2.takeIf { bonsaiPrimary && bonsaiInstalled } ?: selected
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
internal fun LocalInferenceSettings() {
    val context=LocalContext.current
    val revision by LocalInferencePreferences.revision.collectAsStateWithLifecycle()
    val backend=remember(context,revision) { LocalInferencePreferences.backend(context) }
    val selection by LocalModelManager.selectionRevision.collectAsStateWithLifecycle()
    val installations by LocalModelManager.installationRevision.collectAsStateWithLifecycle()
    val fusionRevision by LocalFusion.revision.collectAsStateWithLifecycle()
    val provider=remember(context,revision) { LocalInferencePreferences.npuProvider(context) }
    var npuInstalled by remember(context) { mutableStateOf(false) }
    LaunchedEffect(context,revision,selection,installations) { npuInstalled=kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) {
        if (provider==LocalNpuProvider.LITERT_LM) LiteRtNpuPolicy.runtimePackaged(java.io.File(context.applicationInfo.nativeLibraryDir))
        else GenieXRuntimePack.installed(context)
    } }
    val capability=remember(context,selection,installations,fusionRevision) {
        LocalNpuCapabilities.of(localComputeProfile(LocalModelManager.selectedProfile(context), LocalFusion.enabled(context),
            LocalFusion.preferredProfileId(context), LocalFusion.bonsaiCoordinatorEnabled(context),
            LocalModelManager.installedModel(context, LocalModelCatalog.bonsai2.id) != null))
    }
    fun preview(choice: RustInferenceWorkerBackend) = LocalNpuAdmission.preview(capability, choice, provider,
        GenieXAvailability.enabled, GenieXRuntimePack.supportedDevice(), LocalModelManager.automatic(context),
        LocalFusion.enabled(context), LocalModelManager.installedModel(context,capability.profile.id)!=null, npuInstalled)
    // Read the revision so a Fusion toggle invalidates the eligibility preview without changing a preference.
    val status=remember(context,revision,selection,installations,fusionRevision,npuInstalled,provider) { preview(backend) }
    val npuEligible=preview(RustInferenceWorkerBackend.QUALCOMM_NPU).explicitNpuSelectionEligible
    Column(Modifier.fillMaxWidth(),verticalArrangement=Arrangement.spacedBy(6.dp)) {
        Text("Local chat compute",style=MaterialTheme.typography.titleMedium)
        Text("These choices apply to chat replies. Find on screen has its own CPU/NPU choice.", style=MaterialTheme.typography.bodySmall)
        val rustProfile=RustInferenceWorkerProfile.forCatalogId(capability.profile.id)
        if (!rustProfile.supportsRustCpu) Text("This pack's IQ2/IQ3 weights require the qualified Hexagon NPU. Automatic uses that exact path when this build and phone support it; the Rust CPU and Vulkan loaders are not offered.", style=MaterialTheme.typography.bodySmall, color=MaterialTheme.colorScheme.onSurfaceVariant)
        else if (!rustProfile.supportsVulkan) Text("Bonsai 2's Q2_0 weights support Rust CPU and the qualified Hexagon NPU. Vulkan is not offered because this engine has no Q2_0 offload path.", style=MaterialTheme.typography.bodySmall, color=MaterialTheme.colorScheme.onSurfaceVariant)
        if (BuildConfig.DIRECT_HEXAGON_ENABLED) Text(if (BuildConfig.DIRECT_HEXAGON_RELEASE_QUALIFIED)
            "Direct Hexagon runs language generation on the NPU for supported installed models. Photos use CPU encoding. There is no CPU language fallback. Changes apply next reply."
            else "Direct Hexagon is a diagnostic path. Completed replies require NPU language execution evidence; photos use CPU encoding. There is no CPU language fallback.", style=MaterialTheme.typography.bodySmall)
        Text(if (BuildConfig.DIRECT_HEXAGON_ENABLED) "Automatic keeps the existing CPU/Vulkan policy unless a completed local comparison from Optimize Automatic mode favors Direct Hexagon for this exact model and request size. Comparisons are explicit and use fixed synthetic samples. Other NPU providers retain their separate model restrictions."
            else if (GenieXAvailability.enabled) "Automatic starts conservatively on Rust CPU; repeated comparable CPU/Vulkan timings can favor Vulkan. It does not automatically try NPU. Developer options can show explicit CPU, Vulkan and Qualcomm NPU choices. The legacy GenieX provider admits only its separate pinned Qwen 0.8B Q4_0 text pack. Model Automatic and Fusion exclude NPU, except for the separate explicit Developer experiment. Changes apply to the next reply."
            else "Automatic starts conservatively on Rust CPU; repeated comparable CPU/Vulkan timings can favor Vulkan. It does not automatically try NPU. Developer options can show explicit CPU, Vulkan and Qualcomm NPU choices. Direct Hexagon is not enabled in this build. Disabled legacy NPU settings do not enable another provider. Changes apply to the next reply.",
            style=MaterialTheme.typography.bodySmall,color=MaterialTheme.colorScheme.onSurfaceVariant)
        if (backend != RustInferenceWorkerBackend.LLAMA_CPP_HEXAGON &&
            !(BuildConfig.DIRECT_HEXAGON_ENABLED && backend == RustInferenceWorkerBackend.AUTOMATIC)) Text(NpuAdmissionText.summary(status),style=MaterialTheme.typography.bodySmall,
            modifier=Modifier.testTag(if (status.route==LocalNpuAdmissionRoute.SAME_MODEL_CPU)
                "local-compute-npu-cpu-note" else "local-compute-eligibility-note"))
        FlowRow(horizontalArrangement=Arrangement.spacedBy(8.dp)) {
            LocalInferencePreferences.visibleBackends(context, rustProfile).forEach { choice ->
                FilterChip(backend==choice,onClick={LocalInferencePreferences.setBackend(context,choice)},
                    enabled=(choice!=RustInferenceWorkerBackend.QUALCOMM_NPU || npuEligible) &&
                        (choice!=RustInferenceWorkerBackend.LLAMA_CPP_HEXAGON || DirectHexagonAvailability.available()),
                    label={Text(when(choice) { RustInferenceWorkerBackend.CPU->"Rust CPU"
                        RustInferenceWorkerBackend.AUTOMATIC->"Automatic"; RustInferenceWorkerBackend.VULKAN->"Vulkan"
                        RustInferenceWorkerBackend.QUALCOMM_NPU->"Qualcomm NPU"
                        RustInferenceWorkerBackend.LLAMA_CPP_HEXAGON->if (BuildConfig.DIRECT_HEXAGON_RELEASE_QUALIFIED) "Hexagon NPU" else "Direct Hexagon (diagnostic)" })},
                    modifier=Modifier.testTag("local-compute-${choice.name.lowercase()}"))
            }
        }
    }
}

@Composable
internal fun ExperimentalAutomaticSettings() {
    // The overlap answers on GenieX NPU; without GenieX in this build it is not offered (its saved choice is kept).
    if (!GenieXAvailability.enabled) return
    val context = LocalContext.current
    val revision by LocalHeterogeneousPreferences.revision.collectAsStateWithLifecycle()
    val enabled = remember(context, revision) { LocalHeterogeneousPreferences.enabled(context) }
    var available by remember(context) { mutableStateOf(false) }
    var refresh by remember(context) { mutableIntStateOf(0) }
    val installations by LocalModelManager.installationRevision.collectAsStateWithLifecycle()
    LaunchedEffect(context, installations, refresh) {
        available = kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) {
            GenieXRuntimePack.supportedDevice() && GenieXRuntimePack.installed(context) &&
                LocalModelManager.installedModel(context, LocalModelCatalog.smallestProfile.id) != null &&
                LocalModelManager.installedModel(context, RustInferenceNpuPolicy.PROFILE_ID) != null
        }
    }
    Column(Modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(6.dp)) {
        Row(Modifier.fillMaxWidth(), verticalAlignment = androidx.compose.ui.Alignment.CenterVertically) {
            Text("Experimental Automatic overlap", Modifier.weight(1f), style = MaterialTheme.typography.titleMedium)
            Switch(enabled, onCheckedChange = { LocalHeterogeneousPreferences.setEnabled(context, it) },
                enabled = enabled || available, modifier = Modifier.testTag("experimental-automatic-overlap"))
        }
        if (!available) TextButton(onClick = { refresh++ }) { Text("Check installed experiment prerequisites") }
        Text("Off by default. For a fresh ordinary Local Automatic text turn with Thinking off, no added memory or saved-photo context, Fast tasking selected, and local tasking on, briefly load Fast CPU and Qwen 0.8B Q4_0 NPU together. The tasker process dies before the NPU answer starts. Requires both installed packs, the NPU runtime, a cool foreground phone and at least 4.5 GiB free memory before startup. Unsupported inputs keep ordinary routing before startup; configured online recovery still requires normal permission and both experimental processes confirmed retired. No hidden CPU retry. Fusion, manual choices, photos, tools, added memory and earlier chat history keep their existing paths. Speed and answer quality are unverified.",
            style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
    }
}

@Composable
internal fun VulkanComputeVisibilitySettings() {
    val context=LocalContext.current
    val revision by LocalInferencePreferences.revision.collectAsStateWithLifecycle()
    val enabled=remember(context,revision) { LocalInferencePreferences.showVulkan(context) }
    Column(Modifier.fillMaxWidth(),verticalArrangement=Arrangement.spacedBy(6.dp)) {
        Row(Modifier.fillMaxWidth(),verticalAlignment=androidx.compose.ui.Alignment.CenterVertically) {
            Text("Show CPU and Vulkan compute",Modifier.weight(1f),style=MaterialTheme.typography.titleMedium)
            Switch(enabled,onCheckedChange={LocalInferencePreferences.setShowVulkan(context,it)},
                modifier=Modifier.testTag("show-vulkan-compute"))
        }
        Text("Show explicit CPU and Vulkan choices in Local compute. Automatic stays visible and starts on CPU; repeated comparable timings can favor Vulkan. Vulkan uses the GPU with the Rust engine; performance depends on the device and model. Hiding this option preserves an already selected backend.",
            style=MaterialTheme.typography.bodySmall,color=MaterialTheme.colorScheme.onSurfaceVariant)
    }
}

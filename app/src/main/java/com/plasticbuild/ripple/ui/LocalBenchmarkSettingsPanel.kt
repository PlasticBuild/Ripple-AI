package com.plasticbuild.ripple.ui

import androidx.compose.foundation.layout.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import com.plasticbuild.ripple.*
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import java.util.Locale

/** Developer options › AI behavior: on-device model/engine benchmark with fixed synthetic input. */
@Composable internal fun LocalBenchmarkSettingsPanel() {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val lifecycle = LocalLifecycleOwner.current.lifecycle
    val installed by LocalModelManager.installationRevision.collectAsState()
    val packs = remember(installed) {
        LocalModelCatalog.profiles.filter { !it.developerOnly &&
            LocalModelManager.installedModel(context, it.id) != null }
    }
    val engines = remember { linkedSetOf(RustInferenceWorkerBackend.CPU, RustInferenceWorkerBackend.VULKAN) }
    var selectedEngines by remember { mutableStateOf(engines.toSet()) }
    val hexagonAvailable = remember { DirectHexagonAvailability.available() }
    val genieXAvailable = remember { GenieXAvailability.enabled }
    var includePhotos by remember { mutableStateOf(false) }
    var job by remember { mutableStateOf<Job?>(null) }
    var message by remember { mutableStateOf("") }
    val progress by LocalBenchmarkSuite.progress.collectAsState()
    val persisted by LocalBenchmarkSuite.report.collectAsState()
    LaunchedEffect(Unit) { LocalBenchmarkSuite.loadPersisted(context) }
    DisposableEffect(lifecycle) {
        val observer = LifecycleEventObserver { _, event ->
            if (event == Lifecycle.Event.ON_PAUSE || event == Lifecycle.Event.ON_STOP || event == Lifecycle.Event.ON_DESTROY) job?.cancel()
        }
        lifecycle.addObserver(observer)
        onDispose { lifecycle.removeObserver(observer); job?.cancel() }
    }
    val busy = job?.isActive == true
    Column(Modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(8.dp)) {
        Text("Local model benchmark", style = MaterialTheme.typography.titleMedium)
        Text("Measures the installed packs you choose on each engine with a fixed greeting and, optionally, one generated red square. " +
            "Nothing you typed is read or replayed. This can take a long time; keep the app open and let other Local AI work finish first. " +
            "Completed CPU and Vulkan rows also teach Automatic mode what is faster on this device.",
            style = MaterialTheme.typography.bodySmall)
        if (packs.isEmpty()) {
            Text("Install a local model pack first.", style = MaterialTheme.typography.bodySmall)
            return@Column
        }
        Text("Engines", style = MaterialTheme.typography.titleSmall)
        Row(verticalAlignment = Alignment.CenterVertically) {
            Checkbox(checked = RustInferenceWorkerBackend.CPU in selectedEngines, enabled = !busy,
                onCheckedChange = { selectedEngines = if (it) selectedEngines + RustInferenceWorkerBackend.CPU else selectedEngines - RustInferenceWorkerBackend.CPU })
            Text("CPU")
        }
        Row(verticalAlignment = Alignment.CenterVertically) {
            Checkbox(checked = RustInferenceWorkerBackend.VULKAN in selectedEngines, enabled = !busy,
                onCheckedChange = { selectedEngines = if (it) selectedEngines + RustInferenceWorkerBackend.VULKAN else selectedEngines - RustInferenceWorkerBackend.VULKAN })
            Text("Vulkan")
        }
        if (hexagonAvailable) Row(verticalAlignment = Alignment.CenterVertically) {
            Checkbox(checked = RustInferenceWorkerBackend.LLAMA_CPP_HEXAGON in selectedEngines, enabled = !busy,
                onCheckedChange = { selectedEngines = if (it) selectedEngines + RustInferenceWorkerBackend.LLAMA_CPP_HEXAGON else selectedEngines - RustInferenceWorkerBackend.LLAMA_CPP_HEXAGON })
            Text("Hexagon NPU (packs with a supported architecture)")
        }
        if (genieXAvailable) Row(verticalAlignment = Alignment.CenterVertically) {
            Checkbox(checked = RustInferenceWorkerBackend.QUALCOMM_NPU in selectedEngines, enabled = !busy,
                onCheckedChange = { selectedEngines = if (it) selectedEngines + RustInferenceWorkerBackend.QUALCOMM_NPU else selectedEngines - RustInferenceWorkerBackend.QUALCOMM_NPU })
            Text("Qualcomm NPU (Qwen3.5 0.8B text pack)")
        }
        Row(verticalAlignment = Alignment.CenterVertically) {
            Checkbox(checked = includePhotos, enabled = !busy, onCheckedChange = { includePhotos = it })
            Text("Include one fixed photo case per chat-and-photo pack")
        }
        val planned = remember(packs, selectedEngines, includePhotos, installed) {
            LocalBenchmarkSuite.casesFor(context, selectedEngines, includePhotos)
        }
        Text("Planned: ${planned.size} cases (one cold and two warm runs each).",
            style = MaterialTheme.typography.bodySmall)
        if (busy) {
            LinearProgressIndicator(Modifier.fillMaxWidth())
            Text(progress.label, style = MaterialTheme.typography.bodySmall)
            OutlinedButton(onClick = { job?.cancel() }) { Text("Stop") }
        } else Button(enabled = planned.isNotEmpty(), onClick = {
            if (!lifecycle.currentState.isAtLeast(Lifecycle.State.RESUMED)) return@Button
            message = ""
            job = scope.launch {
                try {
                    LocalBenchmarkSuite.run(context, planned)
                    message = "Benchmark complete."
                } catch (cancelled: CancellationException) {
                    message = "Stopped. Completed rows are kept."; throw cancelled
                } catch (failure: Exception) {
                    message = failure.message ?: "Benchmark unavailable."
                }
            }
        }) { Text("Run benchmark") }
        if (message.isNotEmpty()) Text(message, style = MaterialTheme.typography.bodySmall)
        val rows = persisted
        if (!rows.isNullOrEmpty()) {
            Text("Fastest engine per pack on this device", style = MaterialTheme.typography.titleSmall)
            LocalBenchmarkSuite.bestEnginePerPack(rows).forEach { rank ->
                Text("${rank.title}: ${rank.backend} — ${String.format(Locale.US, "%.1f", rank.tokensPerSecond)} tokens/s",
                    style = MaterialTheme.typography.bodySmall)
            }
            val efficiency = LocalBenchmarkSuite.efficiencyPerPack(rows)
            if (efficiency.isNotEmpty()) {
                Text("Worker memory efficiency (sampled PSS)", style = MaterialTheme.typography.titleSmall)
                efficiency.forEach { rank ->
                    Text("${rank.title}: ${rank.backend} — ${String.format(Locale.US, "%.1f", rank.tokensPerSecondPerGiB!!)} tokens/s/GiB; " +
                        "worker PSS ${String.format(Locale.US, "%.1f", rank.workerPeakPssKiB!! / 1024.0)} MiB",
                        style = MaterialTheme.typography.bodySmall)
                }
                Text("Throughput per GiB of sampled worker memory; this is not a battery estimate.",
                    style = MaterialTheme.typography.bodySmall)
                Text("Fusion text fallback uses this device's speed ranking first and memory efficiency as the tie-breaker. Incomplete rows are excluded.",
                    style = MaterialTheme.typography.bodySmall)
            }
            Text("All measurements", style = MaterialTheme.typography.titleSmall)
            rows.forEach { row ->
                val detail = when (row.status) {
                    "complete" -> "${row.outputTokens ?: 0} tokens in ${row.totalMillis ?: 0} ms" +
                        (row.loadMillis?.let { ", load $it ms" } ?: "") +
                        (row.loadedBackend?.let { ", ran on $it" } ?: "")
                    else -> row.status + (row.message?.let { ": $it" } ?: "")
                }
                Text("${LocalModelCatalog.requireProfile(row.profileId).title} · ${row.backend}" +
                    "${if (row.photo) " · photo" else ""}${if (row.warm) " · warm" else " · cold"} — $detail",
                    style = MaterialTheme.typography.bodySmall)
            }
        }
    }
}

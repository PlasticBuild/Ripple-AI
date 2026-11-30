package com.plasticbuild.ripple.ui

import com.plasticbuild.ripple.ui.BlurredAlertDialog as AlertDialog

import android.text.format.Formatter
import androidx.compose.foundation.layout.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.plasticbuild.ripple.GenieXAvailability
import com.plasticbuild.ripple.GenieXRuntimePack
import com.plasticbuild.ripple.LocalInferencePreferences
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

@Composable
internal fun GenieXRuntimeSettings() {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val revision by LocalInferencePreferences.revision.collectAsStateWithLifecycle()
    val shown = remember(context, revision) { LocalInferencePreferences.showNpu(context) }
    val supported = remember { GenieXRuntimePack.supportedDevice() }
    var installed by remember { mutableStateOf(false) }
    var bytes by remember { mutableLongStateOf(0L) }
    var refresh by remember { mutableIntStateOf(0) }
    var progress by remember { mutableFloatStateOf(0f) }
    var operation by remember { mutableStateOf<Job?>(null) }
    var message by remember { mutableStateOf<String?>(null) }
    var removePrompt by remember { mutableStateOf(false) }
    LaunchedEffect(context, refresh) {
        val result = withContext(Dispatchers.IO) { GenieXRuntimePack.installed(context) to GenieXRuntimePack.storedBytes(context) }
        installed = result.first; bytes = result.second
    }
    Column(Modifier.fillMaxWidth().testTag("qualcomm-npu-settings"), verticalArrangement = Arrangement.spacedBy(8.dp)) {
        Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
            Text("Show legacy Qualcomm NPU compute", Modifier.weight(1f), style = MaterialTheme.typography.titleMedium)
            Switch(shown, onCheckedChange = { LocalInferencePreferences.setShowNpu(context, it) }, enabled = supported,
                modifier = Modifier.testTag("show-npu-compute"))
        }
        val genieX = GenieXAvailability.enabled
        Text(if (genieX) "Experimental Hexagon option for Local compute. GenieX admits only the exact Qwen3.5 0.8B Q4_0 text pack below and uses its own sampling defaults; some operations can still run on the CPU. Rust CPU remains the default."
            else "Legacy NPU runtime storage. Direct Hexagon is a separate Local compute choice on supported phones. No runtime is downloaded automatically.", style = MaterialTheme.typography.bodySmall)
        if (!supported) Text("This first experimental integration supports Snapdragon 8 Elite (SM8750) phones.", style = MaterialTheme.typography.bodySmall)
        // Without GenieX in this build only an earlier download is shown, so it can be removed.
        if ((genieX && shown) || installed || bytes > 0L) {
            Text(if (installed) "GenieX NPU runtime installed · ${Formatter.formatFileSize(context, bytes)}"
                else if (bytes > 0L) "Partial GenieX NPU runtime · ${Formatter.formatFileSize(context, bytes)}"
                else "NPU runtime not installed", style = MaterialTheme.typography.bodyMedium, modifier = Modifier.testTag("npu-runtime-status"))
            Text(if (genieX) "Optional GenieX $VERSION_LABEL runtime: an 82 MB download from Qualcomm’s official GitHub release, about 217 MB installed. Models download separately. Your prompts and files stay on your phone."
                else "GenieX is not available in this build and this runtime is not used. Remove it to free storage.", style = MaterialTheme.typography.bodySmall)
            if (operation != null) {
                LinearProgressIndicator(progress = { progress }, modifier = Modifier.fillMaxWidth())
                TextButton(onClick = { operation?.cancel() }) { Text("Cancel") }
            } else Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                if (!installed && genieX) OutlinedButton(onClick = {
                    progress = 0f; message = null
                    operation = scope.launch {
                        try {
                            GenieXRuntimePack.install(context) { current, total ->
                                progress = (current.toDouble() / total).toFloat()
                            }
                            message = "NPU runtime installed. Select the Qwen qualification model, GenieX provider and Qualcomm NPU separately."
                        } catch (cancelled: CancellationException) { throw cancelled }
                        catch (_: Exception) { message = "Could not install the NPU runtime. Check your connection and free storage, then try again." }
                        finally { operation = null; refresh++ }
                    }
                }, enabled = supported, modifier = Modifier.testTag("npu-runtime-download")) { Text("Download runtime") }
                if (bytes > 0L) TextButton(onClick = { removePrompt = true }, modifier = Modifier.testTag("npu-runtime-remove")) { Text("Remove runtime") }
            }
            message?.let { Text(it, style = MaterialTheme.typography.bodySmall) }
        }
        if (genieX && shown) GenieXTextModelSettings()
        NpuCapabilitySettings()
    }
    if (removePrompt) AlertDialog(onDismissRequest = { removePrompt = false }, title = { Text("Remove NPU runtime?") },
        text = { Text("Local AI will stop before Ripple removes the optional runtime. Downloaded models and chats stay on your device.") },
        confirmButton = { TextButton(onClick = {
            removePrompt = false
            operation = scope.launch {
                try { GenieXRuntimePack.remove(context); message = "NPU runtime removed." }
                catch (cancelled: CancellationException) { throw cancelled }
                catch (_: Exception) { message = "The runtime is still in use or its files changed. Stop local AI and try again." }
                finally { operation = null; refresh++ }
            }
        }) { Text("Remove") } }, dismissButton = { TextButton(onClick = { removePrompt = false }) { Text("Keep") } })
}

private const val VERSION_LABEL = "0.8.0"

package com.plasticbuild.ripple.ui

import androidx.compose.foundation.layout.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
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

/** Visible opt-in synthetic comparison, available only with the enabled, supported Direct capability. */
@Composable internal fun DirectAutomaticSettings() {
    if (!DirectHexagonAvailability.available()) return
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val lifecycle = LocalLifecycleOwner.current.lifecycle
    val installed by LocalModelManager.installationRevision.collectAsState()
    val choices = remember(installed) { LocalModelCatalog.profiles.filter {
        !it.developerOnly && it.files.all { file -> file.name.endsWith(".gguf") } && LocalModelManager.installedModel(context, it.id) != null
    } }
    var selected by remember { mutableStateOf(LocalModelManager.selectedProfile(context).id) }
    val profile = choices.firstOrNull { it.id == selected } ?: choices.firstOrNull()
    var photo by remember { mutableStateOf(false) }
    var menu by remember { mutableStateOf(false) }
    var job by remember { mutableStateOf<Job?>(null) }
    var message by remember { mutableStateOf("") }
    val busy = job?.isActive == true
    DisposableEffect(lifecycle) {
        val observer = LifecycleEventObserver { _, event ->
            if (event == Lifecycle.Event.ON_PAUSE || event == Lifecycle.Event.ON_STOP || event == Lifecycle.Event.ON_DESTROY) {
                job?.cancel()
            }
        }
        lifecycle.addObserver(observer)
        onDispose { lifecycle.removeObserver(observer); job?.cancel() }
    }
    Column(Modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(8.dp)) {
        Text("Optimize Automatic mode", style = MaterialTheme.typography.titleMedium)
        Text("Compare the installed model using a fixed question or red image. No chats are replayed. This may take several minutes; other Local AI work must be idle.", style = MaterialTheme.typography.bodySmall)
        Box {
            OutlinedButton(enabled = !busy && choices.isNotEmpty(), onClick = { menu = true }) { Text(profile?.title ?: "Install a model first") }
            DropdownMenu(expanded = menu, onDismissRequest = { menu = false }) {
                choices.forEach { row -> DropdownMenuItem(text = { Text(row.title) }, onClick = { selected = row.id; photo = false; menu = false }) }
            }
        }
        Row { Checkbox(checked = photo && profile?.supportsImages == true,
            enabled = !busy && profile?.supportsImages == true, onCheckedChange = { photo = it })
            Text("Compare a fixed red image", Modifier.padding(top = 12.dp)) }
        if (busy) {
            LinearProgressIndicator(Modifier.fillMaxWidth())
            OutlinedButton(onClick = { job?.cancel() }) { Text("Stop") }
        } else Button(enabled = profile != null, onClick = {
            val row = profile ?: return@Button
            if (!lifecycle.currentState.isAtLeast(Lifecycle.State.RESUMED)) return@Button
            message = "Starting comparison..."
            job = scope.launch {
                try {
                    check(lifecycle.currentState.isAtLeast(Lifecycle.State.RESUMED))
                    message = LocalVisionRuntime.optimizeAutomatic(context, row.id, photo) { done, backend, warm ->
                    message = "${done + 1}/12 - ${if (backend == RustInferenceWorkerBackend.CPU) "CPU" else "Direct Hexagon"} - ${if (warm) "warm" else "cold"}"
                } }
                catch (cancelled: CancellationException) { message = "Stopped. Automatic keeps only previously validated results."; throw cancelled }
                catch (_: Exception) { message = "Comparison unavailable. Keep the app open, let other Local AI work finish, and check model preparation and available memory." }
            }
        }) { Text("Compare engines") }
        if (message.isNotEmpty()) Text(message, style = MaterialTheme.typography.bodySmall)
    }
}

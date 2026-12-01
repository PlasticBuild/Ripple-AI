package com.plasticbuild.ripple.ui

import android.content.SharedPreferences
import android.text.format.Formatter
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.unit.dp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import com.plasticbuild.ripple.DeveloperOptions
import com.plasticbuild.ripple.ManualIdleModelRelease
import com.plasticbuild.ripple.MemoryCleanerExperiments
import com.plasticbuild.ripple.MemoryCleanerUiOperation
import com.plasticbuild.ripple.SelectedAppStopAndroid
import com.plasticbuild.ripple.developerOptionsEnabled
import java.util.function.BooleanSupplier
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import com.plasticbuild.ripple.ui.BlurredAlertDialog as AlertDialog

/** Developer-only manual tools. Composition/preferences never dispatch a platform or runtime action. */
@Composable
internal fun MemoryCleanerSettings() {
    val context = LocalContext.current
    val application = context.applicationContext
    val lifecycle = LocalLifecycleOwner.current.lifecycle
    val developer = developerOptionsEnabled()
    val preferences = remember(application) { application.getSharedPreferences("circle_custom", 0) }
    var settings by remember(preferences) { mutableStateOf(MemoryCleanerExperiments.state(application)) }
    val scope = rememberCoroutineScope()
    val operation = remember(application, lifecycle) { MemoryCleanerUiOperation() }
    var busy by remember(operation) { mutableStateOf(false) }
    var notice by remember(operation) { mutableStateOf<String?>(null) }
    var choices by remember(operation) { mutableStateOf<List<SelectedAppStopAndroid.Candidate>?>(null) }
    var pending by remember(operation) { mutableStateOf<SelectedAppStopAndroid.ReviewedRequest?>(null) }
    var sessionToken by rememberSaveable { mutableStateOf<String?>(null) }
    var sessionTarget by rememberSaveable { mutableStateOf<String?>(null) }

    fun foreground() = lifecycle.currentState.isAtLeast(Lifecycle.State.RESUMED) && DeveloperOptions.enabled(application)
    fun selectedEnabled() = foreground() && MemoryCleanerExperiments.selectedAppsEnabled(application)
    fun ownEnabled() = foreground() && MemoryCleanerExperiments.manualIdleReleaseEnabled(application)
    fun samsungEnabled() = foreground() && MemoryCleanerExperiments.samsungShortcutEnabled(application)

    DisposableEffect(preferences) {
        val listener = SharedPreferences.OnSharedPreferenceChangeListener { _, key ->
            if (key == null || key in MemoryCleanerExperiments.keys) settings = MemoryCleanerExperiments.state(application)
        }
        preferences.registerOnSharedPreferenceChangeListener(listener)
        onDispose { preferences.unregisterOnSharedPreferenceChangeListener(listener) }
    }
    DisposableEffect(operation, lifecycle) {
        val observer = LifecycleEventObserver { _, event ->
            if (event in setOf(Lifecycle.Event.ON_PAUSE, Lifecycle.Event.ON_STOP, Lifecycle.Event.ON_DESTROY)) {
                operation.cancel(); pending = null; choices = null
            }
        }
        lifecycle.addObserver(observer)
        onDispose { lifecycle.removeObserver(observer); operation.close() }
    }

    fun runUi(enabled: () -> Boolean, action: suspend (current: () -> Boolean) -> Unit) {
        operation.launch(scope, enabled, { busy = it }) { current ->
            try { action(current) }
            catch (cancelled: CancellationException) { throw cancelled }
            catch (_: Exception) { if (current()) notice = "The manual action could not be completed. No success was confirmed." }
        }
    }
    fun showExternal(result: SelectedAppStopAndroid.Result, acceptNewToken: Boolean) {
        if (acceptNewToken && (sessionToken == null || result.status !in setOf(
                SelectedAppStopAndroid.Status.REFUSED, SelectedAppStopAndroid.Status.FAILED))) {
            sessionToken = result.token
            sessionTarget = result.targetPackage
        } else if (result.token == sessionToken && result.targetPackage != null) sessionTarget = result.targetPackage
        val detail = when (result.status) {
            SelectedAppStopAndroid.Status.MANUAL_REQUIRED -> "This handoff requires manual App info action. Complete Force stop yourself if the system offers it, then return and check the stopped state. No automatic stopping is enabled."
            SelectedAppStopAndroid.Status.STOPPED_VERIFIED -> "The selected app's stopped state was verified. This is not a measurement of RAM freed."
            SelectedAppStopAndroid.Status.ALREADY_STOPPED -> "The selected app was already marked stopped. No new stop was performed."
            SelectedAppStopAndroid.Status.RUNNING -> "The explicit handoff is pending. No completion is confirmed."
            SelectedAppStopAndroid.Status.REFUSED -> "The handoff was refused: the target, review or enabled state changed, or another handoff is pending."
            SelectedAppStopAndroid.Status.CANCELLED -> "This handoff was cancelled. No further system action is requested."
            SelectedAppStopAndroid.Status.FAILED -> "The system handoff failed. Stopping was not confirmed."
            SelectedAppStopAndroid.Status.UNKNOWN -> "No current matching handoff could be confirmed."
            else -> "No stopped state was confirmed."
        }
        notice = result.targetPackage?.let { "$it: $detail" } ?: detail
    }

    if (!developer) {
        Text("Unlock Developer options to use these manual experiments.")
        return
    }
    GlassPanel(Modifier.fillMaxWidth().testTag("memory-cleaner-experiments")) {
        Column(Modifier.padding(20.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
            Text("Memory cleaner experiments", style = MaterialTheme.typography.titleLarge)
            Text("All options are off by default. A switch only enables its manual button; opening or restoring this screen never runs cleanup.",
                style = MaterialTheme.typography.bodySmall)
            MemoryExperimentToggle("Release Ripple's idle Local AI", settings.manualIdleRelease, !busy,
                "Only an idle joined model can be released. Active replies, queues and background work are kept. A warm model must reload afterward, which can make the next answer slower.") {
                MemoryCleanerExperiments.setManualIdleReleaseEnabled(application, it)
            }
            OutlinedButton(enabled = settings.manualIdleRelease && !busy, onClick = {
                runUi(::ownEnabled) { current ->
                    val result = ManualIdleModelRelease.run(application) {
                        DeveloperOptions.enabled(application) && MemoryCleanerExperiments.manualIdleReleaseEnabled(application)
                    }
                    if (current()) {
                        val status = when (result.outcome) {
                            ManualIdleModelRelease.Outcome.RETIRED -> "Ripple's idle model retirement was joined. The next Local AI answer may reload it."
                            ManualIdleModelRelease.Outcome.DISABLED -> "The manual release experiment is disabled."
                            ManualIdleModelRelease.Outcome.NO_CHANGE_OR_BUSY_OR_UNCONFIRMED -> "No idle retirement was confirmed. Ripple may be busy or have no eligible idle worker."
                            ManualIdleModelRelease.Outcome.FAILED -> "Idle model retirement could not be confirmed."
                        }
                        fun size(bytes: Long?) = bytes?.let { Formatter.formatShortFileSize(application, it) } ?: "unavailable"
                        notice = if (result.beforeAvailableBytes != null || result.afterAvailableBytes != null)
                            "$status Whole-device available RAM: ${size(result.beforeAvailableBytes)} → ${size(result.afterAvailableBytes)}. Other apps also affect these readings."
                        else status
                    }
                }
            }, modifier = Modifier.testTag("memory-cleaner-release-idle")) { Text(if (busy) "Working…" else "Run idle release") }

            HorizontalDivider()
            MemoryExperimentToggle("Selected-app system tools", settings.selectedApps, !busy,
                "Choose apps explicitly, then open App info for one reviewed app. No automated Force stop profile is enabled. Stopping an app can interrupt its work.") {
                MemoryCleanerExperiments.setSelectedAppsEnabled(application, it)
            }
            OutlinedButton(enabled = settings.selectedApps && !busy, onClick = {
                runUi(::selectedEnabled) { current ->
                    val available = withContext(Dispatchers.IO) { SelectedAppStopAndroid.candidates(application) }
                    if (current()) choices = available
                }
            }) { Text("Choose apps (${settings.selectedPackages.size})") }
            for (pkg in settings.selectedPackages.sorted()) {
                Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    Text(pkg, modifier = Modifier.weight(1f), style = MaterialTheme.typography.bodySmall)
                    TextButton(enabled = settings.selectedApps && !busy, onClick = {
                        runUi(::selectedEnabled) { current ->
                            val reviewed = withContext(Dispatchers.IO) { SelectedAppStopAndroid.review(application, listOf(pkg)) }
                            if (current() && pkg in MemoryCleanerExperiments.selectedPackages(application)) pending = reviewed
                        }
                    }) { Text("App info") }
                }
            }
            if (sessionToken != null) {
                Text("Current handoff: ${sessionTarget ?: "package not confirmed"}", style = MaterialTheme.typography.bodySmall)
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    TextButton(enabled = settings.selectedApps && !busy, onClick = {
                        val token = sessionToken
                        if (token != null && selectedEnabled()) showExternal(
                            SelectedAppStopAndroid.verifyStopped(application, token, BooleanSupplier { selectedEnabled() }), false)
                    }) { Text("Check stopped state") }
                    TextButton(enabled = !busy, onClick = {
                        val token = sessionToken
                        if (token != null && foreground()) {
                            showExternal(SelectedAppStopAndroid.cancel(token), false); sessionToken = null; sessionTarget = null
                        }
                    }) { Text("Cancel handoff") }
                }
            }

            HorizontalDivider()
            MemoryExperimentToggle("Device memory shortcut", settings.samsungShortcut, !busy,
                "Open Samsung Device care when available, otherwise device Settings. Run any system cleanup there yourself; Ripple does not claim it cleaned RAM.") {
                MemoryCleanerExperiments.setSamsungShortcutEnabled(application, it)
            }
            OutlinedButton(enabled = settings.samsungShortcut && !busy, onClick = {
                if (samsungEnabled()) notice = if (SelectedAppStopAndroid.openSamsungDeviceCare(context, BooleanSupplier { samsungEnabled() }))
                    "Device settings opened. No cleanup result is confirmed by Ripple."
                else "The device settings shortcut is unavailable."
            }) { Text("Open device memory settings") }
            notice?.let { Text(it, style = MaterialTheme.typography.bodySmall) }
        }
    }

    choices?.let { available ->
        AlertDialog(onDismissRequest = { choices = null }, title = { Text("Choose apps") }, text = {
            if (available.isEmpty()) Text("No eligible visible apps. Protected or system-hidden apps are not offered.")
            else LazyColumn(Modifier.heightIn(max = 360.dp)) {
                items(available, key = { it.packageName }) { app ->
                    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        Checkbox(app.packageName in settings.selectedPackages, onCheckedChange = { selected ->
                            val changed = MemoryCleanerExperiments.selectedPackages(application).toMutableSet()
                            if (selected) changed.add(app.packageName) else changed.remove(app.packageName)
                            MemoryCleanerExperiments.setSelectedPackages(application, changed)
                        })
                        Column(Modifier.weight(1f)) {
                            Text(app.label); Text(app.packageName, style = MaterialTheme.typography.bodySmall)
                        }
                    }
                }
            }
        }, confirmButton = { TextButton(onClick = { choices = null }) { Text("Done") } })
    }
    pending?.let { reviewed ->
        val target = reviewed.targets.singleOrNull()
        AlertDialog(onDismissRequest = { pending = null }, title = { Text("Open this app's settings?") },
            text = { Text(target?.let { "${it.label}\n${it.packageName}\n\nReview Force stop in the system App info screen. Ripple will not press it automatically. Unsaved work in that app may be interrupted if you stop it." }
                ?: "This review no longer contains exactly one app.") },
            confirmButton = { TextButton(enabled = target != null && !busy && settings.selectedApps, onClick = {
                if (target != null && selectedEnabled() && target.packageName in MemoryCleanerExperiments.selectedPackages(application)) {
                    pending = null
                    val result = SelectedAppStopAndroid.begin(context, reviewed, BooleanSupplier {
                        selectedEnabled() && target.packageName in MemoryCleanerExperiments.selectedPackages(application)
                    })
                    showExternal(result, true)
                }
            }) { Text("Open App info") } },
            dismissButton = { TextButton(onClick = { pending = null }) { Text("Cancel") } })
    }
}

@Composable
private fun MemoryExperimentToggle(title: String, checked: Boolean, enabled: Boolean, detail: String, set: (Boolean) -> Unit) {
    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(12.dp)) {
        Column(Modifier.weight(1f)) {
            Text(title, style = MaterialTheme.typography.titleMedium)
            Text(detail, style = MaterialTheme.typography.bodySmall)
        }
        Switch(checked, onCheckedChange = set, enabled = enabled)
    }
}

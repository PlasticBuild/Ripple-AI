package com.plasticbuild.ripple.ui

import com.plasticbuild.ripple.ui.BlurredAlertDialog as AlertDialog

import android.content.Intent
import android.provider.Settings
import androidx.compose.foundation.layout.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.repeatOnLifecycle
import kotlinx.coroutines.delay
import com.plasticbuild.ripple.BatteryUsageTracker
import java.text.DateFormat
import java.util.Date

@Composable
internal fun BatteryUsageSettings() {
    val context = LocalContext.current
    val lifecycle = LocalLifecycleOwner.current.lifecycle
    var snapshot by remember(context) { mutableStateOf(BatteryUsageTracker.snapshot(context)) }
    var resetConfirmation by remember { mutableStateOf(false) }
    LaunchedEffect(lifecycle, context) {
        lifecycle.repeatOnLifecycle(Lifecycle.State.RESUMED) {
            while (true) { snapshot = BatteryUsageTracker.snapshot(context); delay(2_000) }
        }
    }
    GlassPanel(Modifier.fillMaxWidth()) {
        Column(Modifier.padding(20.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
            Text("Battery & runtime", style = MaterialTheme.typography.titleMedium)
            Text("Current Ripple process session, since ${DateFormat.getDateTimeInstance(DateFormat.SHORT, DateFormat.SHORT).format(Date(snapshot.startedAtMillis))}.", style = MaterialTheme.typography.bodySmall)
            Text("Process session elapsed: ${runtimeDuration(snapshot.elapsedMillis)}")
            Text("Visible activity time: ${runtimeDuration(snapshot.foregroundMillis)}")
            Text("Time without a visible Ripple activity: ${runtimeDuration((snapshot.elapsedMillis - snapshot.foregroundMillis).coerceAtLeast(0))}")
            Text("Ripple process CPU time: ${snapshot.processCpuMillis} ms")
            HorizontalDivider()
            Text("Device battery: ${snapshot.batteryPercent?.let { "$it%" } ?: "Unavailable"}${when (snapshot.pluggedIn) { true -> " · Plugged in"; false -> " · On battery"; null -> "" }}")
            Text("Observed device discharge: ${snapshot.observedDischargePoints} percentage points")
            Text("Observed device charge loss: ${snapshot.observedDischargeMicroAmpHours?.let { "$it µAh" } ?: "Charge counter unavailable on this device"}")
            Text("${snapshot.batterySamples} battery broadcasts observed. Charging intervals are excluded from discharge totals.", style = MaterialTheme.typography.bodySmall)
            Text("Battery readings cover the whole phone while this process is alive, including other apps and the display. They cannot isolate Ripple’s battery use. Android’s battery settings provide system estimates. CPU time can exceed elapsed time when several cores work together. Measurements reset when the process restarts; this tracker adds no background service or polling.", style = MaterialTheme.typography.bodySmall)
            OutlinedButton(onClick = { runCatching { context.startActivity(Intent("android.intent.action.POWER_USAGE_SUMMARY")) }.onFailure { runCatching { context.startActivity(Intent(Settings.ACTION_SETTINGS)) } } }, modifier = Modifier.fillMaxWidth()) { Text("Android battery usage") }
            // Build 60: Android exposes no per-app battery percentage to apps. Its own App info page
            // (Battery) shows the system's estimate for Ripple when one exists; Ripple never computes one.
            OutlinedButton(onClick = { runCatching { context.startActivity(Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS,
                android.net.Uri.fromParts("package", context.packageName, null))) } }, modifier = Modifier.fillMaxWidth()) { Text("Ripple in Android App info (Battery)") }
            Text("Any per-app battery figure comes from Android, not Ripple. The device readings above are never a measure of Ripple's own use.", style = MaterialTheme.typography.bodySmall)
            OutlinedButton(onClick = { resetConfirmation = true }, modifier = Modifier.fillMaxWidth()) { Text("Reset session measurements") }
        }
    }
    if (resetConfirmation) AlertDialog(onDismissRequest = { resetConfirmation = false }, title = { Text("Reset measurements?") },
        text = { Text("Start a new measurement period now. App settings and conversations are kept.") },
        confirmButton = { TextButton(onClick = { BatteryUsageTracker.reset(context); snapshot = BatteryUsageTracker.snapshot(context); resetConfirmation = false }) { Text("Reset") } },
        dismissButton = { TextButton(onClick = { resetConfirmation = false }) { Text("Cancel") } })
}

private fun runtimeDuration(milliseconds: Long): String {
    val seconds = milliseconds / 1_000
    return when { seconds >= 3_600 -> "${seconds / 3_600}h ${(seconds % 3_600) / 60}m ${seconds % 60}s"; seconds >= 60 -> "${seconds / 60}m ${seconds % 60}s"; else -> "${seconds}s" }
}

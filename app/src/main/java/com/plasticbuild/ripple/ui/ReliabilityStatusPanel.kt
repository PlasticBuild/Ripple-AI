package com.plasticbuild.ripple.ui

import android.content.Intent
import android.provider.Settings
import androidx.compose.foundation.layout.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.unit.dp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import com.plasticbuild.ripple.*
import java.text.DateFormat
import java.util.Date

@Composable
internal fun ProviderCapabilityLine(record: ProviderRecord, modifier: Modifier = Modifier) {
    val context = LocalContext.current
    val observations by ProviderHealth.state.collectAsState()
    val description = remember(record) { ProviderCapabilities.describe(record) }
    val modelKey = when (record.kind) {
        ProviderKind.LUMO -> LumoModelSettings.get(context).id
        ProviderKind.DUCK_WEBSITE -> DuckAiSettings.model(context)
        else -> record.effectiveModel
    }
    val observation = observations[record.id]?.takeIf { it.modelKey.isBlank() || it.modelKey == modelKey }
    Column(modifier, verticalArrangement = Arrangement.spacedBy(3.dp)) {
        Text(description.photoInput, style = MaterialTheme.typography.bodySmall)
        Text(description.photoResults, style = MaterialTheme.typography.bodySmall)
        Text(description.connection, style = MaterialTheme.typography.bodySmall)
        Text(if (observation == null && record.kind == ProviderKind.LOCAL) "No local request observed this app session." else ProviderHealth.summary(observation), style = MaterialTheme.typography.bodySmall,
            color = if (observation?.phase == ProviderObservationPhase.FAILED) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.onSurfaceVariant)
        observation?.let { Text("Observed ${DateFormat.getDateTimeInstance(DateFormat.SHORT, DateFormat.SHORT).format(Date(it.observedAt))}", style = MaterialTheme.typography.labelSmall) }
    }
}

/** Passive status page. Refresh reads Android state; it never tests a provider or changes a setting. */
@Composable
internal fun ReliabilityStatusPanel(
    modifier: Modifier = Modifier,
    onOpenProviderSettings: () -> Unit,
    onOpenActivationSettings: () -> Unit,
    localLoadingLabel: String? = null,
) {
    val context = LocalContext.current
    val owner = LocalLifecycleOwner.current
    var activation by remember { mutableStateOf(RippleAccessibilityService.activationHealth()) }
    var network by remember(context) { mutableStateOf(DeviceConnectivity.read(context)) }
    var actionError by remember { mutableStateOf<String?>(null) }
    val providers by ProviderRegistry.records.collectAsState()
    fun refresh() { activation = RippleAccessibilityService.activationHealth(); network = DeviceConnectivity.read(context) }
    DisposableEffect(owner, context) {
        val observer = LifecycleEventObserver { _, event -> if (event == Lifecycle.Event.ON_RESUME) refresh() }
        owner.lifecycle.addObserver(observer)
        onDispose { owner.lifecycle.removeObserver(observer) }
    }
    fun settings(action: String) {
        actionError = if (runCatching { context.startActivity(Intent(action).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)) }.isFailure)
            "This device could not open that settings screen. Open it from Android Settings." else null
    }
    Column(modifier.fillMaxWidth().testTag("reliability-status"), verticalArrangement = Arrangement.spacedBy(12.dp)) {
        Text("Reliability and agent status", style = MaterialTheme.typography.titleLarge)
        Text("Uses Android state and requests already made in this app session. Refresh does not contact an agent or send any chat data.", style = MaterialTheme.typography.bodySmall)
        TextButton(onClick = ::refresh) { Text("Refresh status") }
        listOf(ReliabilityStatus.activation(activation), ReliabilityStatus.network(network)).forEach { finding ->
            Card(Modifier.fillMaxWidth()) { Column(Modifier.padding(12.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                Text(finding.title, style = MaterialTheme.typography.titleMedium)
                Text(finding.detail, style = MaterialTheme.typography.bodyMedium)
                when (finding.action) {
                    ReliabilityAction.ACCESSIBILITY -> TextButton(onClick = { settings(Settings.ACTION_ACCESSIBILITY_SETTINGS) }) { Text("Open Accessibility settings") }
                    ReliabilityAction.ACTIVATION -> TextButton(onClick = onOpenActivationSettings) { Text("Activation areas") }
                    ReliabilityAction.NETWORK -> TextButton(onClick = { settings(Settings.ACTION_WIRELESS_SETTINGS) }) { Text("Network settings") }
                    ReliabilityAction.PROVIDERS -> TextButton(onClick = onOpenProviderSettings) { Text("Agent connections") }
                    ReliabilityAction.NONE -> Unit
                }
            } }
        }
        localLoadingLabel?.takeIf { it.isNotBlank() }?.let {
            Text("Local model", style = MaterialTheme.typography.titleMedium)
            Text(it, style = MaterialTheme.typography.bodyMedium)
        }
        TextButton(onClick = onOpenProviderSettings) { Text("Manage agent connections") }
        providers.filter { it.enabled }.forEach { record ->
            Card(Modifier.fillMaxWidth()) { Column(Modifier.padding(12.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                Text(record.title, style = MaterialTheme.typography.titleMedium)
                ProviderCapabilityLine(record)
            } }
        }
        actionError?.let { Text(it, color = MaterialTheme.colorScheme.error) }
    }
}

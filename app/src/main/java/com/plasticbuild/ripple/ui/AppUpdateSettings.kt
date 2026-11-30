package com.plasticbuild.ripple.ui

import com.plasticbuild.ripple.ui.BlurredAlertDialog as AlertDialog

import android.content.SharedPreferences
import android.text.format.Formatter
import androidx.compose.foundation.layout.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.LifecycleResumeEffect
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.plasticbuild.ripple.AppUpdateState
import com.plasticbuild.ripple.AppUpdates
import com.plasticbuild.ripple.BuildConfig
import com.plasticbuild.ripple.LumoSupport
import com.plasticbuild.ripple.RippleReleaseNotes

/** About > App updates. Checking is optional; download and install are always explicit. Repository setup is in Developer options. */
@Composable
internal fun AppUpdateSettings() {
    val context = LocalContext.current
    val state by AppUpdates.state.collectAsStateWithLifecycle()
    val revision by AppUpdates.revision.collectAsStateWithLifecycle()
    val automatic = remember(context, revision) { AppUpdates.automaticChecks(context) }
    val repository = remember(context, revision) { AppUpdates.repository(context).slug }
    Column(Modifier.fillMaxWidth().testTag("app-updates"), verticalArrangement = Arrangement.spacedBy(8.dp)) {
        Text("App updates", style = MaterialTheme.typography.titleMedium)
        Text("Ripple checks the public GitHub releases of $repository. Only the release list and the APK are requested; no chat data is sent. Nothing downloads or installs unless you choose, and Android asks you to confirm the install.",
            style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
        Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
            Column(Modifier.weight(1f)) {
                Text("Check when Ripple opens", style = MaterialTheme.typography.bodyLarge)
                Text("At most once a day; never in Ghost, Local only, Data Saver or offline.", style = MaterialTheme.typography.bodySmall)
            }
            Switch(automatic, { AppUpdates.setAutomaticChecks(context, it) }, modifier = Modifier.testTag("app-updates-automatic"))
        }
        AppUpdateStatus(state)
        AppUpdateActions(state, onCheck = { AppUpdates.check(context, ghost = homeGhost(context)) }, onLater = null,
            ghost = { homeGhost(context) })
    }
}

/** Developer options › Compatibility: which public GitHub repository the updater reads. No token field exists. */
@Composable
internal fun AppUpdateRepositorySettings() {
    val context = LocalContext.current
    val revision by AppUpdates.revision.collectAsStateWithLifecycle()
    val repository = remember(context, revision) { AppUpdates.repository(context).slug }
    var draft by remember(repository) { mutableStateOf(repository) }
    var invalid by remember { mutableStateOf(false) }
    Column(Modifier.fillMaxWidth().testTag("app-update-repository-settings"), verticalArrangement = Arrangement.spacedBy(8.dp)) {
        Text("App update repository", style = MaterialTheme.typography.titleMedium)
        Text("The public GitHub releases Ripple checks for updates. Normal update controls stay in About Ripple.",
            style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
        OutlinedTextField(draft, { draft = it; invalid = false }, singleLine = true, isError = invalid,
            label = { Text("Release repository (owner/name)") }, modifier = Modifier.fillMaxWidth().testTag("app-updates-repository"),
            supportingText = { if (invalid) Text("Use a public GitHub owner/name.") })
        TextButton(enabled = draft.trim() != repository, onClick = { invalid = !AppUpdates.setRepository(context, draft) }) { Text("Save repository") }
    }
}

/** Launch prompt: Update / Later for an eligible automatic check, then download progress and Install if the user chose Update. */
@Composable
internal fun AppUpdatePrompt(enabled: Boolean, ghost: Boolean) {
    val context = LocalContext.current
    val state by AppUpdates.state.collectAsStateWithLifecycle()
    var following by remember { mutableStateOf(false) }
    val notes = remember(context) { RippleReleaseNotes.preferences(context) }
    var whatsNewPending by remember(context) { mutableStateOf(RippleReleaseNotes.pending(notes, BuildConfig.VERSION_CODE)) }
    DisposableEffect(notes) {
        val listener = SharedPreferences.OnSharedPreferenceChangeListener { _, key ->
            if (key == null || key == RippleReleaseNotes.SEEN_KEY) whatsNewPending = RippleReleaseNotes.pending(notes, BuildConfig.VERSION_CODE)
        }
        notes.registerOnSharedPreferenceChangeListener(listener)
        onDispose { notes.unregisterOnSharedPreferenceChangeListener(listener) }
    }
    // Ghost is reported live: entering it cancels update network work and withdraws an unanswered prompt.
    LaunchedEffect(ghost) { AppUpdates.setGhost(context, ghost) }
    LaunchedEffect(enabled) { if (enabled) AppUpdates.launchCheck(context, ghost) }
    val current = state
    val offered = current is AppUpdateState.Available && current.prompt
    val visible = enabled && !ghost && !whatsNewPending && (offered || (following && current.release != null &&
        current !is AppUpdateState.Available))
    if (!visible) return
    val later = { following = false; AppUpdates.later(context) }
    AlertDialog(onDismissRequest = { if (offered) later() else { following = false } }, modifier = Modifier.testTag("app-update-prompt"),
        title = { Text("Ripple update available") },
        text = { Column(verticalArrangement = Arrangement.spacedBy(8.dp)) { AppUpdateStatus(current) } },
        confirmButton = {
            if (offered) TextButton(onClick = { following = true; AppUpdates.download(context, ghost) }) { Text("Update") }
            else AppUpdateActions(current, onCheck = null, onLater = null, ghost = { ghost })
        },
        dismissButton = {
            if (offered || current is AppUpdateState.Ready) TextButton(onClick = later) { Text("Later") }
            else if (current !is AppUpdateState.Downloading) TextButton(onClick = { following = false }) { Text("Close") }
        })
}

@Composable
private fun AppUpdateStatus(state: AppUpdateState) {
    val context = LocalContext.current
    val release = state.release
    val size = release?.let { Formatter.formatShortFileSize(context, it.asset.bytes) }
    Text(when (state) {
        AppUpdateState.Idle -> "Installed: Ripple ${BuildConfig.VERSION_NAME} (version code ${BuildConfig.VERSION_CODE})."
        AppUpdateState.Checking -> "Checking GitHub releases…"
        AppUpdateState.UpToDate -> "Ripple is up to date."
        is AppUpdateState.Available -> "${state.release.title} is available (version code ${state.release.versionCode}, $size). Update downloads it over your current connection."
        is AppUpdateState.Downloading -> "Downloading ${Formatter.formatShortFileSize(context, state.bytes)} of $size…"
        is AppUpdateState.Ready -> "Downloaded and verified: same app, same signing key and a newer version. Install when ready."
        is AppUpdateState.Installing -> "Waiting for Android's installer. Confirm there to update."
        is AppUpdateState.Failed -> state.message
    }, style = MaterialTheme.typography.bodyMedium, modifier = Modifier.testTag("app-update-status"))
    if (state is AppUpdateState.Downloading && release != null)
        LinearProgressIndicator(progress = { (state.bytes.toDouble() / release.asset.bytes).toFloat().coerceIn(0f, 1f) },
            modifier = Modifier.fillMaxWidth())
}

@Composable
private fun AppUpdateActions(state: AppUpdateState, onCheck: (() -> Unit)?, onLater: (() -> Unit)?, ghost: () -> Boolean) {
    val context = LocalContext.current
    var resumed by remember { mutableIntStateOf(0) }
    LifecycleResumeEffect(Unit) { resumed++; onPauseOrDispose { } }
    val canInstall = remember(state, resumed) { AppUpdates.canInstall(context) }
    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        when (state) {
            is AppUpdateState.Available -> TextButton(onClick = { AppUpdates.download(context, ghost()) }, modifier = Modifier.testTag("app-update-download")) { Text("Update") }
            is AppUpdateState.Downloading -> TextButton(onClick = { AppUpdates.cancel() }) { Text("Cancel") }
            is AppUpdateState.Ready -> if (canInstall) TextButton(onClick = { AppUpdates.install(context) },
                modifier = Modifier.testTag("app-update-install")) { Text("Install") }
                else TextButton(onClick = { AppUpdates.openInstallPermission(context) }) { Text("Allow installs") }
            is AppUpdateState.Failed -> if (state.release != null) TextButton(onClick = { AppUpdates.download(context, ghost()) }) { Text("Retry") }
            else -> Unit
        }
        if (onCheck != null && state !is AppUpdateState.Checking && state !is AppUpdateState.Downloading &&
            state !is AppUpdateState.Installing && state !is AppUpdateState.Ready)
            TextButton(onClick = onCheck, modifier = Modifier.testTag("app-update-check")) { Text("Check now") }
        if (onLater != null) TextButton(onClick = onLater) { Text("Later") }
    }
    if (state is AppUpdateState.Ready && !canInstall)
        Text("Allow Ripple under Android's Install unknown apps, then return here.", style = MaterialTheme.typography.bodySmall)
}

private fun homeGhost(context: android.content.Context): Boolean =
    runCatching { LumoSupport.conversation(LumoSupport.homeUrl(context))?.ghost == true }.getOrDefault(true)

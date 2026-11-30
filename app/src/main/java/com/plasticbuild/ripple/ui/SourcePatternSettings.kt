package com.plasticbuild.ripple.ui

import android.content.Context
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.ExpandLess
import androidx.compose.material.icons.filled.ExpandMore
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.platform.LocalSoftwareKeyboardController
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import com.plasticbuild.ripple.SourcePatternStatus
import com.plasticbuild.ripple.SourcePatternUpdater
import java.text.DateFormat
import java.util.Date

/** The test seam replaces only persistence/fetching; the actual controls and lifecycle stay intact. */
internal interface SourcePatternSettingsActions {
    val state: StateFlow<SourcePatternStatus>
    fun refresh(context: Context): SourcePatternStatus
    fun configure(context: Context, url: String): SourcePatternStatus
    suspend fun check(context: Context): SourcePatternStatus
    fun reset(context: Context): SourcePatternStatus
}

private object StoredSourcePatternActions : SourcePatternSettingsActions {
    override val state get() = SourcePatternUpdater.state
    override fun refresh(context: Context) = SourcePatternUpdater.refresh(context)
    override fun configure(context: Context, url: String) = SourcePatternUpdater.configure(context, url)
    override suspend fun check(context: Context) = SourcePatternUpdater.check(context)
    override fun reset(context: Context) = SourcePatternUpdater.reset(context)
}

private enum class PatternSettingsOperation { SAVE, CHECK, RESET }

/** Only the explicit Check update action contacts the configured feed. */
@Composable
@OptIn(ExperimentalLayoutApi::class)
internal fun SourcePatternSettings(modifier: Modifier = Modifier, initiallyExpanded: Boolean = false,
    actions: SourcePatternSettingsActions = StoredSourcePatternActions) {
    val context = LocalContext.current.applicationContext
    val scope = rememberCoroutineScope()
    val focus = LocalFocusManager.current
    val keyboard = LocalSoftwareKeyboardController.current
    val status by actions.state.collectAsStateWithLifecycle()
    var expanded by rememberSaveable { mutableStateOf(initiallyExpanded) }
    var draft by rememberSaveable { mutableStateOf(status.feedUrl) }
    var draftEdited by rememberSaveable { mutableStateOf(false) }
    var initialized by remember(actions, context) { mutableStateOf(false) }
    var operation by remember { mutableStateOf<PatternSettingsOperation?>(null) }
    var localError by remember { mutableStateOf<String?>(null) }
    LaunchedEffect(actions, context) {
        try {
            val loaded = withContext(Dispatchers.IO) { actions.refresh(context) }
            if (!draftEdited) draft = loaded.feedUrl
        } catch (cancelled: CancellationException) { throw cancelled }
        catch (failure: Exception) { localError = failure.message?.take(300) ?: "Source-pattern settings couldn't be loaded." }
        finally { initialized = true }
    }
    val busy = !initialized || operation != null || status.busy
    fun act(next: PatternSettingsOperation, task: suspend () -> Unit) {
        if (busy || operation != null) return
        operation = next; localError = null
        focus.clearFocus(); keyboard?.hide()
        scope.launch {
            try { task() }
            catch (cancelled: CancellationException) { throw cancelled }
            catch (failure: Exception) { localError = failure.message?.take(300) ?: "The source-pattern action couldn't finish. Try again." }
            finally { operation = null }
        }
    }
    GlassPanel(modifier.testTag("source-pattern-settings")) {
        Row(Modifier.fillMaxWidth().testTag("source-pattern-toggle")
            .semantics { stateDescription = if (expanded) "Expanded" else "Collapsed" }
            .clickable(role = Role.Button) { expanded = !expanded }.padding(20.dp),
            verticalAlignment = Alignment.CenterVertically) {
            Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                Text("Search-page compatibility", style = MaterialTheme.typography.titleMedium)
                Text(if (status.usingBundled) "Bundled patterns · Version ${status.version}" else "Saved patterns · Version ${status.version}",
                    style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
            }
            Icon(if (expanded) Icons.Default.ExpandLess else Icons.Default.ExpandMore, null)
        }
        if (expanded) Column(Modifier.fillMaxWidth().padding(start = 20.dp, end = 20.dp, bottom = 20.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp)) {
            Text("Update page rules to keep search menus styled after supported websites change.", style = MaterialTheme.typography.bodyMedium)
            Text("Updates change only search-page matching. They never change OCR, models, cookies, CAPTCHA handling or permissions.",
                style = MaterialTheme.typography.bodySmall)
            Text("No update feed is configured by default, and nothing checks automatically. Save a trusted HTTPS update-feed URL, then check it manually.",
                style = MaterialTheme.typography.bodySmall)
            OutlinedTextField(draft, { draft = it.take(2_048); draftEdited = true },
                modifier = Modifier.fillMaxWidth().testTag("source-pattern-url"), enabled = !busy,
                label = { Text("HTTPS update-feed URL", color = MaterialTheme.colorScheme.onSurface.copy(alpha = if (busy) .38f else 1f)) },
                placeholder = { Text("Paste your update-feed URL", color = MaterialTheme.colorScheme.onSurfaceVariant) },
                keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Uri), singleLine = true,
                supportingText = { Text("Leave blank and save to disable checks. Saving never contacts the feed.", color = MaterialTheme.colorScheme.onSurfaceVariant) })
            FlowRow(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                OutlinedButton(enabled = !busy, onClick = {
                    val url = draft
                    act(PatternSettingsOperation.SAVE) {
                        val saved = withContext(Dispatchers.IO) { actions.configure(context, url) }
                        draft = saved.feedUrl; draftEdited = false
                    }
                }) { Text("Save URL", color = MaterialTheme.colorScheme.onSurface.copy(alpha = if (busy) .38f else 1f)) }
                Button(enabled = !busy && status.feedUrl.isNotBlank() && draft == status.feedUrl, onClick = {
                    act(PatternSettingsOperation.CHECK) { actions.check(context) }
                }) { Text("Check update") }
                TextButton(enabled = !busy, onClick = {
                    act(PatternSettingsOperation.RESET) { withContext(Dispatchers.IO) { actions.reset(context) } }
                }) { Text("Reset bundled patterns", color = MaterialTheme.colorScheme.onSurface.copy(alpha = if (busy) .38f else 1f)) }
            }
            if (!busy && draft != status.feedUrl) Text("Save the URL before checking for an update.", style = MaterialTheme.typography.bodySmall)
            if (busy) LinearProgressIndicator(Modifier.fillMaxWidth())
            Text(when {
                !initialized -> "Status: Loading saved settings…"
                operation == PatternSettingsOperation.SAVE -> "Status: Saving URL…"
                operation == PatternSettingsOperation.RESET -> "Status: Restoring bundled patterns…"
                operation == PatternSettingsOperation.CHECK || status.busy -> "Status: Checking update…"
                localError != null -> "Status: Action not completed"
                status.error != null -> "Status: Update failed; saved patterns are unchanged"
                status.feedUrl.isBlank() -> "Status: No update feed configured"
                else -> "Status: Ready to check manually"
            }, style = MaterialTheme.typography.bodyMedium)
            val updated = status.lastUpdateMillis?.let { DateFormat.getDateTimeInstance(DateFormat.MEDIUM, DateFormat.SHORT).format(Date(it)) } ?: "Never"
            Text("Last successful update: $updated", style = MaterialTheme.typography.bodySmall)
            (localError ?: status.error)?.let { Text(it, color = MaterialTheme.colorScheme.error, style = MaterialTheme.typography.bodySmall) }
            Text("Checking uses your current connection. Failed checks keep the last validated patterns. Reset restores bundled patterns and keeps your saved feed URL.",
                style = MaterialTheme.typography.bodySmall)
        }
    }
}

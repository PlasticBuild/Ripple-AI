package com.plasticbuild.ripple.ui

import com.plasticbuild.ripple.ui.BlurredAlertDialog as AlertDialog

import android.widget.Toast
import android.content.Context
import androidx.compose.foundation.layout.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import com.plasticbuild.ripple.BrowserPrivacy
import com.plasticbuild.ripple.BrowserPrivacySettings
import com.plasticbuild.ripple.OnlinePrivacySettings

/** Settings never open a site. Clearing requires a separate, explicit action. */
@Composable
internal fun BrowserSettingsControls(
    clearCookies: (Context, (Boolean) -> Unit) -> Unit = { context, complete -> BrowserPrivacy.clearRegularChatCookies(context, complete) },
) {
    val context = LocalContext.current
    val revision by BrowserPrivacySettings.revision.collectAsState()
    val cookies = remember(context, revision) { BrowserPrivacySettings.acceptFirstPartyCookies(context) }
    val adblock = remember(context, revision) { BrowserPrivacySettings.enabled(context) }
    val telemetryRevision by OnlinePrivacySettings.revision.collectAsState()
    val telemetry = remember(context, telemetryRevision) { OnlinePrivacySettings.enabled(context) }
    val retry = remember(context, revision) { BrowserPrivacySettings.automaticAdBlockRetry(context) }
    var confirmClear by remember { mutableStateOf(false) }
    var clearing by remember { mutableStateOf(false) }
    val scope = rememberCoroutineScope()
    Column(Modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(16.dp)) {
        GlassPanel(Modifier.fillMaxWidth()) {
            Column(Modifier.padding(20.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
                BrowserSettingSwitch("Save first-party cookies", cookies,
                    "Cookies are small pieces of website data that keep you signed in and remember website preferences. Off by default: sites cannot send or save cookies in Ripple while this is off.",
                    "browser-save-cookies") { BrowserPrivacySettings.setAcceptFirstPartyCookies(context, it) }
                Text("When enabled, each normal chat keeps its own cookies on this device. Chats never share cookies. Ghost cookies are temporary and discarded with that chat. Google searches started in Ripple use separate temporary sessions. Third-party cookies are always blocked.",
                    style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                Text("Turning this off stops cookie use but keeps previously saved cookies until you clear them. These controls apply to Ripple's browser; an external browser has its own settings.",
                    style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                OutlinedButton(onClick = { confirmClear = true }, enabled = !clearing,
                    modifier = Modifier.testTag("browser-clear-chat-cookies")) {
                    Text(if (clearing) "Clearing cookies…" else "Clear saved chat cookies")
                }
                HorizontalDivider()
                BrowserSettingSwitch("Block known telemetry", telemetry,
                    "Block known analytics and measurement endpoints in Ripple's online searches, embedded pages and AI connections, including known Google endpoints. On by default. This cannot stop every form of provider logging.",
                    "online-block-telemetry") { OnlinePrivacySettings.setEnabled(context, it) }
                Text("Essential requests still reach the selected service, which can see your query, submitted content and IP address. Ad blocking may block some of the same endpoints. External browsers and apps use their own settings.",
                    style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                Text("Google searches started in Ripple use separate temporary sessions. Challenges, image uploads and result categories keep the same session until that search is closed or replaced. Other engines and chat sign-ins keep their existing sessions. Google app and external-browser sessions are managed by those apps.",
                    style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                HorizontalDivider()
                BrowserSettingSwitch("Block ads and trackers", adblock,
                    "Block common ad and tracker requests using a list included with Ripple.",
                    "browser-adblock") { BrowserPrivacySettings.setEnabled(context, it) }
                HorizontalDivider()
                BrowserSettingSwitch("Automatically retry failed pages", retry,
                    "If a page fails after resources were blocked, retry once with page ad blocking temporarily off. Cookie restrictions and known telemetry blocking keep their selected settings. Opening another page restores page ad blocking.",
                    "browser-adblock-retry", enabled = adblock) { BrowserPrivacySettings.setAutomaticAdBlockRetry(context, it) }
            }
        }
    }
    if (confirmClear) AlertDialog(
        onDismissRequest = { confirmClear = false },
        title = { Text("Clear saved chat cookies?") },
        text = { Text("This signs you out of websites in all normal chats and closes their open browser pages. Chat messages and original files stay saved. Other browsers and non-chat search cookies are unaffected.") },
        confirmButton = { TextButton(onClick = {
            confirmClear = false
            clearing = true
            clearCookies(context) { success ->
                // The settings screen may have closed before WebView finishes clearing.
                if (scope.coroutineContext[kotlinx.coroutines.Job]?.isActive == true) {
                    clearing = false
                    Toast.makeText(context, if (success) "Saved chat cookies cleared" else "Could not clear every chat's cookies. Try again.", Toast.LENGTH_LONG).show()
                }
            }
        }, modifier = Modifier.testTag("browser-confirm-clear-cookies")) { Text("Clear cookies") } },
        dismissButton = { TextButton(onClick = { confirmClear = false },
            modifier = Modifier.testTag("browser-cancel-clear-cookies")) { Text("Cancel") } })
}

@Composable
private fun BrowserSettingSwitch(title: String, checked: Boolean, detail: String, tag: String,
    enabled: Boolean = true, onChange: (Boolean) -> Unit) {
    Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(12.dp)) {
        Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(4.dp)) {
            Text(title, style = MaterialTheme.typography.titleMedium)
            Text(detail, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
        }
        Switch(checked, onChange, enabled = enabled, modifier = Modifier.testTag(tag).semantics { contentDescription = title })
    }
}

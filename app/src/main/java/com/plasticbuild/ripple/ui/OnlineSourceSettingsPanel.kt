package com.plasticbuild.ripple.ui

import android.content.SharedPreferences
import androidx.compose.foundation.layout.*
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.ArrowDownward
import androidx.compose.material.icons.filled.ArrowUpward
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.unit.dp
import com.plasticbuild.ripple.OnlineSource
import com.plasticbuild.ripple.OnlineSourceSettings
import com.plasticbuild.ripple.SearxngSettings

/** All information-source choices together; toggling a source never starts a request. */
@Composable
internal fun OnlineSourceSettingsPanel() {
    val context = LocalContext.current
    var revision by remember { mutableIntStateOf(0) }
    DisposableEffect(context) {
        val prefs = context.getSharedPreferences("circle_custom", 0)
        val listener = SharedPreferences.OnSharedPreferenceChangeListener { _, key ->
            if (key == null || key in OnlineSourceSettings.keys) revision++
        }
        prefs.registerOnSharedPreferenceChangeListener(listener)
        onDispose { prefs.unregisterOnSharedPreferenceChangeListener(listener) }
    }
    val sourceStates = remember(context, revision) { OnlineSource.active.associateWith { OnlineSourceSettings.enabled(context, it) } }
    val preferPrivacy = remember(context, revision) { OnlineSourceSettings.preferPrivacy(context) }
    val sourceOrder = remember(context, revision) { OnlineSourceSettings.order(context) }
    val customOrder = remember(context, revision) { OnlineSourceSettings.hasCustomOrder(context) }
    GlassPanel(Modifier.fillMaxWidth().testTag("local-ai-online-sources")) {
        Column(Modifier.padding(20.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
            Text("Web search sources", style = MaterialTheme.typography.titleLarge)
            Text("Approved lookups send your text query to these sources. Ripple reads public HTTPS result pages according to your selected research depth. Brave AI uses its public website and may conduct its own remote research. Photos and chat history are not sent to these source lookups. Local only and online-help consent still apply.", style = MaterialTheme.typography.bodySmall)
            Text("Ghost chats use enabled Brave and DuckDuckGo only and ask permission for each request. Google, Brave AI, SearXNG and the online assistant's own web search are unavailable in Ghost.", style = MaterialTheme.typography.bodySmall)
            Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                Column(Modifier.weight(1f).padding(end = 12.dp)) {
                    Text("Prefer privacy-focused sources", style = MaterialTheme.typography.titleMedium)
                    Text(if (customOrder) "A saved ranking takes priority. Reset the ranking to use this default."
                        else "Default order: enabled Brave and DuckDuckGo before Google. Naming a source uses only that source.",
                        style = MaterialTheme.typography.bodySmall)
                }
                Switch(preferPrivacy, { OnlineSourceSettings.setPreferPrivacy(context, it) }, enabled = !customOrder,
                    modifier = Modifier.testTag("source-privacy-order"))
            }
            Text("Search priority", style = MaterialTheme.typography.titleMedium)
            Text("Move sources up or down to save your ranking. The first enabled, allowed source is preferred; later sources keep their order for additional evidence or fallback. Source switches, Local only, consent and Ghost restrictions still apply.",
                style = MaterialTheme.typography.bodySmall)
            if (customOrder) TextButton(onClick = { OnlineSourceSettings.resetOrder(context) },
                modifier = Modifier.testTag("source-order-reset")) { Text("Reset ranking to default") }
            sourceOrder.forEachIndexed { index, source ->
                val id = source.name.lowercase(java.util.Locale.ROOT)
                Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                    Column(Modifier.weight(1f).padding(end = 8.dp)) {
                        Text("Include ${source.title} sources", style = MaterialTheme.typography.titleMedium)
                        Text("Priority ${index + 1}", style = MaterialTheme.typography.bodySmall)
                    }
                    Switch(sourceStates[source] == true, { OnlineSourceSettings.setEnabled(context, source, it) },
                        enabled = source != OnlineSource.SEARXNG || SearxngSettings.snapshot(context).textVerified,
                        modifier = Modifier.testTag("source-$id"))
                    IconButton(onClick = { OnlineSourceSettings.move(context, source, -1) }, enabled = index > 0,
                        modifier = Modifier.testTag("source-up-$id")) {
                        Icon(Icons.Default.ArrowUpward, contentDescription = "Move ${source.title} up")
                    }
                    IconButton(onClick = { OnlineSourceSettings.move(context, source, 1) }, enabled = index < sourceOrder.lastIndex,
                        modifier = Modifier.testTag("source-down-$id")) {
                        Icon(Icons.Default.ArrowDownward, contentDescription = "Move ${source.title} down")
                    }
                }
            }
            SearxngSettingsPanel()
            OnlineResearchSettingsPanel()
        }
    }
}

package com.plasticbuild.ripple.ui

import android.content.SharedPreferences
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.unit.dp
import com.plasticbuild.ripple.ResearchBudget
import com.plasticbuild.ripple.ResearchMode
import com.plasticbuild.ripple.ResearchSettings
import com.plasticbuild.ripple.ResearchFocus
import com.plasticbuild.ripple.ResearchDateWindow

/** Depth changes the next admitted lookup, never starts a search by itself. */
@Composable
internal fun OnlineResearchSettingsPanel() {
    val context = LocalContext.current
    var selected by remember(context) { mutableStateOf(ResearchSettings.mode(context)) }
    var filters by remember(context) { mutableStateOf(ResearchSettings.filters(context)) }
    var domains by remember(context) { mutableStateOf(filters.selectedDomains.joinToString(", ")) }
    var domainError by remember { mutableStateOf(false) }
    DisposableEffect(context) {
        val prefs = context.getSharedPreferences("circle_custom", 0)
        val listener = SharedPreferences.OnSharedPreferenceChangeListener { _, key ->
            if (key == null || key in ResearchSettings.keys) {
                selected = ResearchSettings.mode(context)
                filters = ResearchSettings.filters(context)
                if (key == null || key == ResearchSettings.DOMAINS_KEY) domains = filters.selectedDomains.joinToString(", ")
            }
        }
        prefs.registerOnSharedPreferenceChangeListener(listener)
        onDispose { prefs.unregisterOnSharedPreferenceChangeListener(listener) }
    }
    Column(Modifier.fillMaxWidth().testTag("research-settings"), verticalArrangement = Arrangement.spacedBy(4.dp)) {
        Text("Research depth", style = MaterialTheme.typography.titleMedium)
        Text("Choose how much web evidence Ripple gathers. Your selected sources and privacy settings still apply.",
            style = MaterialTheme.typography.bodySmall)
        ResearchMode.entries.forEach { mode ->
            val title = when (mode) {
                ResearchMode.FAST -> "Fast"
                ResearchMode.BALANCED -> "Balanced"
                ResearchMode.DEEP -> "Deep"
            }
            val summary = when (mode) {
                ResearchMode.FAST -> "A quick lookup with fewer pages."
                ResearchMode.BALANCED -> "Everyday searches with the first useful source."
                ResearchMode.DEEP -> "Compare more sources and read more pages; takes longer."
            }
            val pages = ResearchBudget.forMode(mode).maxPages
            val select = { ResearchSettings.setMode(context, mode); selected = ResearchSettings.mode(context) }
            Row(Modifier.fillMaxWidth().clickable(onClick = select).padding(vertical = 6.dp)
                .testTag("research-mode-${mode.name.lowercase(java.util.Locale.ROOT)}"),
                verticalAlignment = Alignment.CenterVertically) {
                RadioButton(selected == mode, onClick = select)
                Column(Modifier.weight(1f).padding(start = 8.dp)) {
                    Text(title, style = MaterialTheme.typography.bodyLarge)
                    Text("$summary Up to $pages ${if (pages == 1) "page" else "pages"}.", style = MaterialTheme.typography.bodySmall)
                }
            }
        }
        HorizontalDivider(Modifier.padding(vertical = 8.dp))
        Text("Web research sources", style = MaterialTheme.typography.titleMedium)
        Text("Filters apply to links retrieved by Ripple research in every chat interface. They do not filter photo search or a website agent's own replies. Active filters prevent an unfiltered research fallback.", style = MaterialTheme.typography.bodySmall)
        ResearchFocus.entries.forEach { focus ->
            Row(Modifier.fillMaxWidth().clickable { ResearchSettings.setFocus(context, focus) }.padding(vertical = 2.dp)
                .testTag("research-focus-${focus.name.lowercase(java.util.Locale.ROOT)}"), verticalAlignment = Alignment.CenterVertically) {
                RadioButton(filters.focus == focus, onClick = { ResearchSettings.setFocus(context, focus) })
                Text(focus.title, Modifier.padding(start = 8.dp))
            }
        }
        if (filters.focus == ResearchFocus.OFFICIAL || filters.focus == ResearchFocus.SELECTED) {
            Text(if (filters.focus == ResearchFocus.OFFICIAL) "Enter the publishers' documentation domains, such as developer.android.com. Ripple checks domain membership; it does not certify that a publisher is official." else "Only these domains and their subdomains can supply research evidence.", style = MaterialTheme.typography.bodySmall)
            OutlinedTextField(value = domains, onValueChange = { if (it.length <= 3100) domains = it; domainError = false },
                modifier = Modifier.fillMaxWidth().testTag("research-domain-input"), label = { Text("Domains, separated by commas") },
                isError = domainError, maxLines = 4,
                supportingText = { Text(if (domainError) "Use up to 12 public host names without paths, ports or wildcards." else "Changes apply after Save domains.") })
            TextButton(onClick = { domainError = !ResearchSettings.setDomains(context, domains) }) { Text("Save domains") }
        } else if (filters.domains.isNotEmpty()) Text("Included domains: ${filters.domains.joinToString()}", style = MaterialTheme.typography.bodySmall)
        Text("Publication date", style = MaterialTheme.typography.titleSmall)
        ResearchDateWindow.entries.forEach { date ->
            Row(Modifier.fillMaxWidth().clickable { ResearchSettings.setDate(context, date) }.padding(vertical = 2.dp), verticalAlignment = Alignment.CenterVertically) {
                RadioButton(filters.dateWindow == date, onClick = { ResearchSettings.setDate(context, date) })
                Text(date.title, Modifier.padding(start = 8.dp))
            }
        }
        if (filters.requiresDate) Text("Only pages with an explicit publication date in this window are retained. Undated, conflicting and future dates are excluded. Dates are declared by the page; limited page-reading budgets may leave no results.", style = MaterialTheme.typography.bodySmall)
        if (filters.active) Text("Brave AI website research is skipped while filters are active because its answer cannot be constrained to verified filtered pages.", style = MaterialTheme.typography.bodySmall)
        filters.configurationError?.let { Text(it, color = MaterialTheme.colorScheme.error, style = MaterialTheme.typography.bodySmall) }
    }
}

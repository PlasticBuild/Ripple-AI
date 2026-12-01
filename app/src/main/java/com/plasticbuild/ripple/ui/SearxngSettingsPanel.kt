package com.plasticbuild.ripple.ui

import android.content.SharedPreferences
import androidx.compose.foundation.layout.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.unit.dp
import com.plasticbuild.ripple.ChatRoutingSettings
import com.plasticbuild.ripple.SearxngSearch
import com.plasticbuild.ripple.SearxngSettings
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch

/** Merely opening or editing this panel cannot contact a server. */
@Composable
internal fun SearxngSettingsPanel() {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    var revision by remember { mutableIntStateOf(0) }
    DisposableEffect(context) {
        val prefs = context.getSharedPreferences("circle_custom", 0)
        val listener = SharedPreferences.OnSharedPreferenceChangeListener { _, _ -> revision++ }
        prefs.registerOnSharedPreferenceChangeListener(listener)
        onDispose { prefs.unregisterOnSharedPreferenceChangeListener(listener) }
    }
    val saved = remember(context, revision) { SearxngSettings.snapshot(context) }
    val localOnly = remember(context, revision) { ChatRoutingSettings.localOnly(context) }
    var endpoint by remember(context) { mutableStateOf(saved.endpoint) }
    var status by remember { mutableStateOf<String?>(null) }
    var busy by remember { mutableStateOf(false) }
    var testJob by remember { mutableStateOf<Job?>(null) }
    Column(Modifier.fillMaxWidth().testTag("searxng-settings"), verticalArrangement = Arrangement.spacedBy(10.dp)) {
        Text("Your SearXNG server", style = MaterialTheme.typography.titleMedium)
        Text("Optional and off until you save, test and enable it. Use a public HTTPS server that supports JSON search. Private LAN addresses, login-only servers and HTTP are not supported. Text queries go to this server; photos and chat history do not.", style = MaterialTheme.typography.bodySmall)
        OutlinedTextField(endpoint, { endpoint = it.take(1600); status = null }, label = { Text("HTTPS server URL") },
            supportingText = { Text("Server root or deployment subpath, without /search or query parameters.") },
            modifier = Modifier.fillMaxWidth().testTag("searxng-endpoint"), enabled = !busy, singleLine = true)
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            OutlinedButton(onClick = {
                runCatching { SearxngSettings.save(context, endpoint) }.onSuccess {
                    endpoint = it.endpoint
                    status = if (it.endpoint.isEmpty()) "Configuration removed. SearXNG is off." else "Saved. Test the server before enabling it."
                }.onFailure { status = it.message ?: "Invalid server URL." }
            }, enabled = !busy && endpoint != saved.endpoint, modifier = Modifier.testTag("searxng-save")) { Text("Save") }
            OutlinedButton(onClick = {
                val captured = SearxngSettings.snapshot(context)
                busy = true; status = "Testing text and image results…"
                testJob = scope.launch {
                    try {
                        val allowed = { SearxngSettings.current(context, captured) && !ChatRoutingSettings.localOnly(context) }
                        val text = SearxngSearch.probe(captured, SearxngSearch.Category.TEXT, allowed)
                        val images = SearxngSearch.probe(captured, SearxngSearch.Category.IMAGES, allowed)
                        if (SearxngSettings.recordVerification(context, captured,
                                text.checked && text.text.isNotEmpty(), images.checked && images.images.isNotEmpty()))
                            status = "Text: ${text.detail}\nImages: ${images.detail}\n" +
                                if (text.checked && text.text.isNotEmpty()) "Test complete. Enable SearXNG when ready." else "Text verification did not pass; SearXNG remains off."
                        else status = "Settings changed. Results were discarded; test the current server again."
                    } catch (cancelled: CancellationException) { status = "Test cancelled. No new verification was saved."; throw cancelled }
                    catch (_: Exception) { status = "The connection test could not complete. Check the server and retry." }
                    finally { busy = false; testJob = null }
                }
            }, enabled = !busy && !localOnly && saved.endpoint.isNotEmpty() && endpoint == saved.endpoint,
                modifier = Modifier.testTag("searxng-test")) { Text("Test text and images") }
            if (busy) TextButton(onClick = { testJob?.cancel() }) { Text("Cancel") }
        }
        Text("Test sends only the sample query “${SearxngSearch.TEST_QUERY}” in the general and images categories. JSON access and usable results are checked separately; no image is uploaded.", style = MaterialTheme.typography.bodySmall)
        if (localOnly) Text("Local only is on. Turn it off before explicitly testing an online server.", style = MaterialTheme.typography.bodySmall)
        Text(if (saved.textVerified) "Text verified · image links ${if (saved.imagesVerified) "verified" else "not verified"}. " +
            if (saved.enabled) "SearXNG is on." else "Enable it in the source list above when ready."
            else "A successful text-result test is required before enabling SearXNG.", style = MaterialTheme.typography.bodySmall)
        status?.let { Text(it, style = MaterialTheme.typography.bodySmall, modifier = Modifier.testTag("searxng-status")) }
    }
}

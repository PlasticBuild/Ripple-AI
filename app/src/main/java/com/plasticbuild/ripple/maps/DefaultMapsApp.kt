package com.plasticbuild.ripple.maps

import com.plasticbuild.ripple.ui.BlurredAlertDialog as AlertDialog

import android.content.Context
import android.content.Intent
import android.net.Uri
import android.content.pm.PackageManager
import androidx.compose.foundation.selection.selectable
import androidx.compose.ui.semantics.Role
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.ui.platform.testTag
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

/** Explicit user choice; an uninstalled/disabled choice falls back to the system chooser. */
internal object DefaultMapsApp {
    const val KEY = "default_maps_package"
    data class App(val packageName: String, val label: String)
    fun selected(context: Context): String = context.getSharedPreferences("circle_custom", 0).getString(KEY, "").orEmpty()
    fun select(context: Context, packageName: String) {
        context.getSharedPreferences("circle_custom", 0).edit().putString(KEY, packageName).apply()
    }
    private fun geoIntent() = Intent(Intent.ACTION_VIEW, Uri.parse("geo:0,0?q=place"))
    @Suppress("DEPRECATION")
    fun installed(context: Context): List<App> = context.packageManager.queryIntentActivities(geoIntent(), PackageManager.MATCH_DEFAULT_ONLY)
        .filter { it.activityInfo.enabled && it.activityInfo.applicationInfo.enabled && it.activityInfo.exported }
        .map { App(it.activityInfo.packageName, it.loadLabel(context.packageManager).toString().trim().ifBlank { it.activityInfo.packageName }) }
        .distinctBy { it.packageName }.sortedWith(compareBy({ it.label.lowercase(java.util.Locale.ROOT) }, { it.packageName }))
    fun preferredIntent(context: Context, uri: Uri, choice: String = selected(context)): Intent? {
        if (choice.isBlank()) return null
        val request = Intent(Intent.ACTION_VIEW, uri).setPackage(choice).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        val resolved = request.resolveActivity(context.packageManager) ?: return null
        return request.takeIf { resolved.packageName == choice }
    }
    fun openIntent(context: Context, uri: Uri): Intent = preferredIntent(context, uri)
        ?: Intent.createChooser(Intent(Intent.ACTION_VIEW, uri), "Choose maps app")
}

@Composable
fun DefaultMapsAppSettings() {
    val context = LocalContext.current
    var selected by remember { mutableStateOf(DefaultMapsApp.selected(context)) }
    var choosing by remember { mutableStateOf(false) }
    val apps by produceState<List<DefaultMapsApp.App>?>(null, choosing) {
        value = withContext(Dispatchers.IO) { runCatching { DefaultMapsApp.installed(context) }.getOrDefault(emptyList()) }
    }
    Column(Modifier.fillMaxWidth()) {
        Text("Default maps app", style = MaterialTheme.typography.titleMedium)
        Text("Open places from AI chat in this app.", style = MaterialTheme.typography.bodySmall)
        OutlinedButton(onClick = { choosing = true }) {
            Text(when {
                selected.isEmpty() -> "Choose when first needed"
                apps == null -> "Checking installed maps apps…"
                else -> apps?.firstOrNull { it.packageName == selected }?.label ?: "Unavailable app — choose another"
            })
        }
    }
    if (choosing) DefaultMapsAppPicker(onDismiss = { choosing = false }, onChoose = {
        DefaultMapsApp.select(context, it); selected = it; choosing = false
    }, allowReset = true)
}

@Composable
internal fun DefaultMapsAppPicker(
    onDismiss: () -> Unit, onChoose: (String) -> Unit, allowReset: Boolean = false
) {
    val context = LocalContext.current
    val apps by produceState<List<DefaultMapsApp.App>?>(null) {
        value = withContext(Dispatchers.IO) { runCatching { DefaultMapsApp.installed(context) }.getOrDefault(emptyList()) }
    }
    MapsAppChooser(apps, DefaultMapsApp.selected(context), onDismiss, onChoose, allowReset)
}

@Composable
internal fun MapsAppChooser(
    apps: List<DefaultMapsApp.App>?, selected: String,
    onDismiss: () -> Unit, onChoose: (String) -> Unit, allowReset: Boolean = false
) {
    val labels = remember(apps) { apps.orEmpty().groupingBy { it.label.lowercase(java.util.Locale.ROOT) }.eachCount() }
    AlertDialog(onDismissRequest = onDismiss, title = { Text("Choose maps app") },
        text = { Column(Modifier.verticalScroll(rememberScrollState())) {
            Text("Your choice will be remembered. Change it later in Maps & location settings.")
            Column(Modifier.selectableGroup()) { apps?.forEach { app ->
                Row(
                    Modifier.fillMaxWidth().heightIn(min = 56.dp).testTag("maps-app-" + app.packageName)
                        .selectable(selected = selected == app.packageName, role = Role.RadioButton,
                            onClick = { onChoose(app.packageName) })
                        .padding(vertical = 8.dp),
                    verticalAlignment = androidx.compose.ui.Alignment.CenterVertically
                ) {
                    RadioButton(selected == app.packageName, onClick = null)
                    Column(Modifier.padding(start = 12.dp)) {
                        Text(app.label)
                        if ((labels[app.label.lowercase(java.util.Locale.ROOT)] ?: 0) > 1) {
                            Text(app.packageName, style = MaterialTheme.typography.bodySmall)
                        }
                    }
                }
            } ?: Text("Checking installed maps apps…") }
            if(apps?.isEmpty() == true) Text("No installed app can open map places.")
            if(allowReset) TextButton(onClick = { onChoose("") }) { Text("Clear default and ask next time") }
        } }, confirmButton = { TextButton(onClick = onDismiss) { Text("Cancel") } })
}

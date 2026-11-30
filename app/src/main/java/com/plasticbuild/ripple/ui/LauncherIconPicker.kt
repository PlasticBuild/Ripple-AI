package com.plasticbuild.ripple.ui

import android.view.View
import android.widget.ImageView
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.unit.dp
import androidx.compose.ui.viewinterop.AndroidView
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import com.plasticbuild.ripple.LauncherIconChoice
import com.plasticbuild.ripple.LauncherIconSettings

@Composable
internal fun LauncherIconPicker() {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val revision by LauncherIconSettings.revision.collectAsState()
    val selected by produceState<LauncherIconChoice?>(null, context, revision) {
        value = withContext(Dispatchers.IO) { LauncherIconSettings.current(context) }
    }
    var changing by remember { mutableStateOf(false) }
    var error by remember { mutableStateOf<String?>(null) }
    Column(Modifier.fillMaxWidth().selectableGroup(), verticalArrangement = Arrangement.spacedBy(4.dp)) {
        Text("App icon", style = MaterialTheme.typography.titleMedium)
        Text("Choose the icon shown in your phone's app launcher. Your launcher may take a moment to refresh.",
            style = MaterialTheme.typography.bodySmall)
        LauncherIconChoice.choices.forEach { choice ->
            val active = selected == choice
            Row(Modifier.fillMaxWidth().heightIn(min = 72.dp)
                .selectable(active, enabled = !changing && selected != null, role = Role.RadioButton) {
                    if (!active) {
                        changing = true
                        error = null
                        scope.launch {
                            try { withContext(Dispatchers.IO) { LauncherIconSettings.select(context, choice) } }
                            catch (cancel: CancellationException) { throw cancel }
                            catch (failure: Exception) { error = failure.message ?: "Couldn't change the app icon." }
                            finally { changing = false }
                        }
                    }
                }.padding(vertical = 6.dp), verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(14.dp)) {
                // AdaptiveIconDrawable is supported by ImageView, not painterResource's XML parser.
                AndroidView(factory = { ImageView(it).apply {
                    scaleType = ImageView.ScaleType.FIT_CENTER
                    importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
                } }, update = { it.setImageResource(choice.resource) }, modifier = Modifier.size(52.dp))
                Text(choice.title, modifier = Modifier.weight(1f), style = MaterialTheme.typography.bodyLarge)
                RadioButton(active, onClick = null, enabled = !changing)
            }
        }
        Text("This changes Ripple's app-drawer entry. If your launcher keeps an old home screen tile, remove that tile and add Ripple again from the app drawer.",
            style = MaterialTheme.typography.bodySmall)
        error?.let { Text(it, color = MaterialTheme.colorScheme.error, style = MaterialTheme.typography.bodySmall) }
    }
}

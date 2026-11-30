package com.plasticbuild.ripple.ui

import com.plasticbuild.ripple.ui.BlurredAlertDialog as AlertDialog

import android.content.SharedPreferences
import android.widget.Toast
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.unit.dp
import com.plasticbuild.ripple.BuildConfig
import com.plasticbuild.ripple.FunModeDonation
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import com.plasticbuild.ripple.RippleReleaseNote
import com.plasticbuild.ripple.RippleReleaseNotes

@Composable
internal fun RippleWhatsNew(enabled: Boolean, version: Int = BuildConfig.VERSION_CODE) {
    val context = LocalContext.current
    val preferences = remember(context) { RippleReleaseNotes.preferences(context) }
    var pending by remember(context, version) { mutableStateOf(RippleReleaseNotes.pending(preferences, version)) }
    var note by remember(context, version) { mutableStateOf<RippleReleaseNote?>(null) }
    DisposableEffect(preferences, version) {
        val listener = SharedPreferences.OnSharedPreferenceChangeListener { _, key ->
            if (key == null || key == RippleReleaseNotes.SEEN_KEY) pending = RippleReleaseNotes.pending(preferences, version)
        }
        preferences.registerOnSharedPreferenceChangeListener(listener)
        pending = RippleReleaseNotes.pending(preferences, version)
        onDispose { preferences.unregisterOnSharedPreferenceChangeListener(listener) }
    }
    LaunchedEffect(context, version, pending) {
        if (pending) note = withContext(Dispatchers.IO) {
            runCatching { RippleReleaseNotes.forVersion(RippleReleaseNotes.load(context), version) }.getOrNull()
        }
    }
    val current = note
    if (enabled && pending && current != null) {
        val dismiss = {
            RippleReleaseNotes.acknowledge(preferences, version)
            pending = false
        }
        AlertDialog(onDismissRequest = dismiss, modifier = Modifier.testTag("whats-new-dialog"),
            title = { Text("What’s new · ${RippleReleaseNotes.archiveTitle(current.title)}") },
            text = {
                Column(Modifier.heightIn(max = 420.dp).verticalScroll(rememberScrollState())) {
                    Text(RippleReleaseNotes.displayBody(current), style = MaterialTheme.typography.bodyMedium)
                }
            },
            confirmButton = { TextButton(onClick = dismiss) { Text("Got it") } },
            dismissButton = {
                TextButton(enabled = FunModeDonation.available(context), onClick = {
                    if (!FunModeDonation.open(context)) {
                        Toast.makeText(context, "No browser available", Toast.LENGTH_SHORT).show()
                    }
                }) { Text("Donate") }
            })
    }
}

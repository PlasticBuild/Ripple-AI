package com.plasticbuild.ripple

import com.plasticbuild.ripple.ui.DialogBackdropBlur

import android.content.Context
import android.content.Intent
import android.provider.Settings
import android.widget.Toast
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.RecordVoiceOver
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import com.plasticbuild.ripple.ui.GlassPanel

/** Opening Settings itself does not bind a TTS engine; the explicit options dialog does. */
@Composable
internal fun AssistantVoiceSettingsButton() {
    var show by remember { mutableStateOf(false) }
    OutlinedButton(onClick = { show = true }, modifier = Modifier.fillMaxWidth()) {
        Icon(Icons.Default.RecordVoiceOver, null, Modifier.size(20.dp))
        Spacer(Modifier.width(8.dp))
        Text("Assistant voice")
    }
    if (show) AssistantVoiceOptionsDialog { show = false }
}

@Composable
internal fun AssistantVoiceOptionsDialog(onDismiss: () -> Unit) {
    val context = LocalContext.current
    val lifecycle = LocalLifecycleOwner.current.lifecycle
    val prefs = remember(context) { context.getSharedPreferences("circle_custom", Context.MODE_PRIVATE) }
    var options by remember(context) { mutableStateOf(AssistantVoicePreferences.load(context)) }
    var speech by remember(context) { mutableStateOf<AssistantSpeech?>(null) }
    var expanded by remember { mutableStateOf(false) }
    DisposableEffect(prefs) {
        val listener = android.content.SharedPreferences.OnSharedPreferenceChangeListener { _, key ->
            if (key in setOf(AssistantVoicePreferences.ENGINE, AssistantVoicePreferences.VOICE,
                    AssistantVoicePreferences.RATE, AssistantVoicePreferences.PITCH)) options = AssistantVoicePreferences.load(context)
        }
        prefs.registerOnSharedPreferenceChangeListener(listener)
        onDispose { prefs.unregisterOnSharedPreferenceChangeListener(listener) }
    }
    DisposableEffect(context, lifecycle) {
        fun release() { speech?.close(); speech = null }
        fun prepare() {
            if (speech == null && lifecycle.currentState.isAtLeast(Lifecycle.State.RESUMED))
                speech = AssistantSpeech(context).also { it.prepareVoices() }
        }
        val observer = LifecycleEventObserver { _, event ->
            if (event == Lifecycle.Event.ON_RESUME) prepare()
            else if (event == Lifecycle.Event.ON_PAUSE || event == Lifecycle.Event.ON_DESTROY) release()
        }
        lifecycle.addObserver(observer); prepare()
        onDispose { lifecycle.removeObserver(observer); release() }
    }
    val active = speech
    val voices = active?.voices.orEmpty()
    val selected = voices.firstOrNull { it.name == options.voice && options.engine == active?.voiceEngine }
    // Observable configuration locale (recomposes on a locale change); same value as the default locale otherwise.
    val locale = LocalConfiguration.current.locales[0]
    val fallback = active?.let { AssistantVoiceSelection.choose(voices, it.voiceEngine, it.defaultVoiceName, options, locale) }
    fun stop() { active?.stop() }
    fun dismiss() { stop(); onDismiss() }
    Dialog(onDismissRequest = ::dismiss, properties = DialogProperties(usePlatformDefaultWidth = false)) {
        DialogBackdropBlur()
        BoxWithConstraints(Modifier.fillMaxSize().safeDrawingPadding().imePadding().padding(16.dp), contentAlignment = Alignment.Center) {
            GlassPanel(Modifier.widthIn(max = 560.dp).fillMaxWidth().heightIn(max = maxHeight), radius = 28) {
                Column(Modifier.verticalScroll(rememberScrollState()).padding(20.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
                    Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                        Text("Assistant voice", Modifier.weight(1f), style = MaterialTheme.typography.titleLarge)
                        IconButton(onClick = ::dismiss) { Icon(Icons.Default.Close, "Close voice options") }
                    }
                    Text("Choose an installed offline voice from your phone's text-to-speech engine. No voices are downloaded here.", style = MaterialTheme.typography.bodySmall)
                    WhisperModelSettingsButton()
                    VoiceChoice("System default (offline)", options.voice.isBlank(),
                        "Uses Android's default voice when it works offline; otherwise an installed offline alternative.") {
                        stop(); AssistantVoicePreferences.systemDefault(context)
                    }
                    if (active?.loadingVoices == true || active == null) LinearProgressIndicator(Modifier.fillMaxWidth())
                    if (options.voice.isNotBlank() && selected == null && active?.loadingVoices == false) {
                        Text("Your saved voice is unavailable in the current engine. An installed offline fallback will be used; the saved choice is kept.",
                            style = MaterialTheme.typography.bodySmall)
                    }
                    if (voices.isNotEmpty()) {
                        OutlinedButton(onClick = { expanded = !expanded }, modifier = Modifier.fillMaxWidth()) {
                            Text(if (expanded) "Hide installed voices" else selected?.let { "Voice: ${it.languageLabel()}" } ?: "Choose installed voice (${voices.size})")
                        }
                        if (expanded) LazyColumn(Modifier.fillMaxWidth().heightIn(max = 240.dp)) {
                            items(voices, key = { it.name }) { voice ->
                                VoiceChoice(voice.languageLabel(), selected?.name == voice.name, voice.name) {
                                    stop(); active?.voiceEngine?.takeIf { it.isNotBlank() }?.let { engine ->
                                        AssistantVoicePreferences.select(context, engine, voice.name)
                                    }
                                }
                            }
                        }
                        fallback?.let { Text("Will use: ${it.languageLabel()} · ${it.name}", style = MaterialTheme.typography.labelSmall) }
                    } else if (active?.loadingVoices != true) {
                        TextButton(onClick = {
                            if (lifecycle.currentState.isAtLeast(Lifecycle.State.RESUMED)) {
                                val retry = speech ?: AssistantSpeech(context).also { speech = it }
                                retry.prepareVoices()
                            }
                        }) { Text("Retry installed voices") }
                    }
                    VoiceAdjustment("Speaking rate", options.rate) { stop(); AssistantVoicePreferences.setRate(context, it) }
                    VoiceAdjustment("Pitch", options.pitch) { stop(); AssistantVoicePreferences.setPitch(context, it) }
                    TextButton(onClick = { stop(); AssistantVoicePreferences.resetAdjustments(context) }) { Text("Reset rate and pitch") }
                    Button(enabled = active != null && !active.loadingVoices && fallback != null,
                        onClick = { if (active?.speaking == true) active.stop() else active?.preview() }, modifier = Modifier.fillMaxWidth()) {
                        Text(if (active?.speaking == true) "Stop preview" else "Preview voice")
                    }
                    active?.status?.let { Text(it, style = MaterialTheme.typography.bodySmall) }
                    OutlinedButton(onClick = { active?.close(); speech = null; AssistantVoiceSystemSettings.open(context) }, modifier = Modifier.fillMaxWidth()) {
                        Text("Android voice settings")
                    }
                    Text("Add or change voices in Android settings, then return here. Preview stops when you leave this window.", style = MaterialTheme.typography.bodySmall)
                }
            }
        }
    }
}

@Composable
private fun VoiceChoice(title: String, selected: Boolean, detail: String, choose: () -> Unit) {
    Row(Modifier.fillMaxWidth().heightIn(min = 56.dp).selectable(selected, role = Role.RadioButton, onClick = choose),
        verticalAlignment = Alignment.CenterVertically) {
        RadioButton(selected, onClick = null)
        Column(Modifier.weight(1f).padding(start = 8.dp, top = 6.dp, bottom = 6.dp)) {
            Text(title, style = MaterialTheme.typography.bodyLarge)
            Text(detail, style = MaterialTheme.typography.bodySmall)
        }
    }
}

@Composable
private fun VoiceAdjustment(label: String, saved: Float, save: (Float) -> Unit) {
    var value by remember(saved) { mutableFloatStateOf(saved) }
    val locale = LocalConfiguration.current.locales[0]
    Text("$label · ${String.format(locale, "%.2f", value)}×", style = MaterialTheme.typography.titleSmall)
    Slider(value, onValueChange = { value = it }, valueRange = .5f..2f, steps = 29,
        onValueChangeFinished = { save(value) }, modifier = Modifier.semantics { contentDescription = label })
}

internal object AssistantVoiceSystemSettings {
    fun open(context: Context) {
        var token: String? = null
        try {
            token = ExternalActivityGuard.begin(context)
            // AOSP's TTS settings action is not available on every vendor; use a standard fallback.
            for (action in listOf("com.android.settings.TTS_SETTINGS", Settings.ACTION_ACCESSIBILITY_SETTINGS, Settings.ACTION_SETTINGS)) {
                try { context.startActivity(Intent(action).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)); return }
                catch (_: android.content.ActivityNotFoundException) { }
                catch (_: SecurityException) { }
            }
        } catch (_: Exception) { }
        ExternalActivityGuard.finish(context, token)
        Toast.makeText(context, "Open Android Settings and search for Text-to-speech to install an offline voice.", Toast.LENGTH_LONG).show()
    }
}

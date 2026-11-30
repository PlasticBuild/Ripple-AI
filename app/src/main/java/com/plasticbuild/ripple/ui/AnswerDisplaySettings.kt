package com.plasticbuild.ripple.ui

import android.content.SharedPreferences
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import com.plasticbuild.ripple.ChatTopFade
import com.plasticbuild.ripple.ChatAutoFollowPreferences
import com.plasticbuild.ripple.LocalReplyLimitPreferences
import com.plasticbuild.ripple.LocalAnswerStreaming
import com.plasticbuild.ripple.rememberChatAutoFollowEnabled
import com.plasticbuild.ripple.rememberChatTopFade
import kotlin.math.roundToInt

@Composable
internal fun LocalThinkingDefaultSettings() {
    val context = LocalContext.current
    val prefs = remember(context) { context.getSharedPreferences("circle_custom", 0) }
    var enabled by remember(context) { mutableStateOf(LocalReplyLimitPreferences.capture(context).thinking) }
    DisposableEffect(context, prefs) {
        val listener = SharedPreferences.OnSharedPreferenceChangeListener { _, key ->
            if (key == null || key == LocalReplyLimitPreferences.THINKING_KEY)
                enabled = LocalReplyLimitPreferences.capture(context).thinking
        }
        prefs.registerOnSharedPreferenceChangeListener(listener)
        enabled = LocalReplyLimitPreferences.capture(context).thinking
        onDispose { prefs.unregisterOnSharedPreferenceChangeListener(listener) }
    }
    GlassPanel(Modifier.fillMaxWidth()) {
        Column(Modifier.padding(20.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
            Text("Thinking mode by default", style = MaterialTheme.typography.titleMedium)
            Text("Allow longer answers on supported local models. Off by default. This is the same saved choice as Thinking mode in the chat model menu, and it applies to your next local reply. Model and context limits still apply. Online assistants keep their own behavior; private reasoning is not displayed.",
                style = MaterialTheme.typography.bodySmall)
            Switch(enabled, onCheckedChange = { LocalReplyLimitPreferences.setThinking(context, it) },
                modifier = Modifier.testTag("local-thinking-default").semantics { contentDescription = "Thinking mode by default" })
        }
    }
}

@Composable
internal fun ChatAutoFollowSettings() {
    val context = LocalContext.current
    val enabled = rememberChatAutoFollowEnabled()
    GlassPanel(Modifier.fillMaxWidth()) {
        Column(Modifier.padding(20.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
            Text("Follow chat replies", style = MaterialTheme.typography.titleMedium)
            Text("Off by default: sending a message shows your new turn, then the view stays still while the reply grows and finishes. Turn on to follow incoming replies to the bottom. Applies to Ripple chats in the app and screen search.",
                style = MaterialTheme.typography.bodySmall)
            Switch(enabled, onCheckedChange = { ChatAutoFollowPreferences.setEnabled(context, it) },
                modifier = Modifier.testTag("chat-auto-follow").semantics { contentDescription = "Follow chat replies" })
        }
    }
}

@Composable
internal fun LocalAnswerStreamingSettings() {
    val context = LocalContext.current
    var enabled by remember(context) { mutableStateOf(LocalAnswerStreaming.enabled(context)) }
    GlassPanel(Modifier.fillMaxWidth()) { Column(Modifier.padding(20.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
        Text("Stream local answers", style = MaterialTheme.typography.titleMedium)
        Text("Show answer text as the local model generates it. A short safety buffer keeps incomplete words and internal records private. Routing and tool decisions stay hidden. On by default; an earlier Off choice is kept.", style = MaterialTheme.typography.bodySmall)
        Switch(enabled, onCheckedChange = { enabled = it; LocalAnswerStreaming.setEnabled(context, it) },
            modifier = Modifier.testTag("local-answer-streaming"))
    } }
}

@Composable
internal fun ChatTopFadeSettings() {
    val context = LocalContext.current
    val saved = rememberChatTopFade()
    var draft by remember(saved) { mutableFloatStateOf(saved.toFloat()) }
    GlassPanel(Modifier.fillMaxWidth()) { Column(Modifier.padding(20.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
        Text("Chat top fade", style = MaterialTheme.typography.titleMedium)
        Text("Fade messages beneath Ripple and the top controls. This affects only the main chat transcript. Set to 0 to disable; larger values make the fade reach farther down.", style = MaterialTheme.typography.bodySmall)
        Text("${draft.roundToInt()} dp", style = MaterialTheme.typography.labelLarge)
        Slider(draft, onValueChange = { draft = it }, valueRange = 0f..ChatTopFade.MAX_DP.toFloat(),
            onValueChangeFinished = { ChatTopFade.setExtent(context, draft.roundToInt()) },
            modifier = Modifier.testTag("chat-top-fade"))
    } }
}

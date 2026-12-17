package com.plasticbuild.ripple

import androidx.compose.animation.animateContentSize
import androidx.compose.foundation.background
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.verticalScroll
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.snap
import androidx.compose.animation.core.tween
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.semantics.*
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.plasticbuild.ripple.ui.CaptureIconControl

/** Compact native controls shared with the CTS assistant pane; no persistent microphone service. */
@Composable
internal fun AssistantControls(busy: Boolean, hasScreen: Boolean, listening: Boolean,
    speaking: Boolean, status: String?, onDictate: () -> Unit, onCamera: () -> Unit,
    onScreen: () -> Unit, onSpeak: () -> Unit, searchService: String = "Local AI",
    transcript: String = "", microphoneLevel: Float = 0f, muted: Boolean = true,
    onTemporaryMicrophone: (Boolean) -> Unit = {}, onCancelTemporaryMicrophone: () -> Unit = {}, showMicrophone: Boolean = true) {
    val text = Color(ThemeSupport.text(LocalContext.current))
    val captionScroll = rememberScrollState()
    LaunchedEffect(transcript) {
        withFrameNanos { }
        captionScroll.scrollTo(captionScroll.maxValue)
    }
    val motion = LocalInterfaceAnimations.current
    Column(Modifier.fillMaxWidth().padding(horizontal = 10.dp, vertical = 4.dp)
        .background(MaterialTheme.colorScheme.surface.copy(alpha = .78f), RoundedCornerShape(20.dp))
        .padding(horizontal = 12.dp, vertical = 8.dp)
        .then(if (motion) Modifier.animateContentSize(tween(160)) else Modifier)) {
        Row(Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()), verticalAlignment = Alignment.CenterVertically) {
            if (showMicrophone) AssistantMicrophone(busy,listening,microphoneLevel,muted,onDictate,onTemporaryMicrophone,onCancelTemporaryMicrophone)
            CaptureIconControl(Icons.Default.PhotoCamera, "Take photo", enabled = !busy, onClick = onCamera)
            CaptureIconControl(Icons.Default.Screenshot, "Attach current screen", enabled = !busy && hasScreen, onClick = onScreen)
            CaptureIconControl(if (speaking) Icons.Default.Stop else Icons.Default.VolumeUp,
                if (speaking) "Stop reading" else "Read reply aloud offline", onClick = onSpeak)
        }
        if (transcript.isNotBlank()) Column(Modifier.fillMaxWidth().heightIn(max = 104.dp).padding(vertical = 4.dp)
            .background(text.copy(alpha = .08f), RoundedCornerShape(16.dp))
            .verticalScroll(captionScroll).padding(horizontal = 12.dp, vertical = 8.dp)) {
            Text(transcript, color = text, style = MaterialTheme.typography.bodyMedium)
        }
        Text("Say “search for…” to use $searchService", color = text.copy(alpha = .8f), style = MaterialTheme.typography.labelSmall)
        status?.let { Text(it, color = text, style = MaterialTheme.typography.bodySmall, maxLines = 2, overflow = TextOverflow.Ellipsis) }

    }
}

@Composable
internal fun AssistantMicrophone(busy: Boolean, listening: Boolean, microphoneLevel: Float, muted: Boolean,
    onDictate: () -> Unit, onTemporaryMicrophone: (Boolean) -> Unit, onCancelTemporaryMicrophone: () -> Unit) {
    val text = Color(ThemeSupport.text(LocalContext.current))
    val accent = Color(ThemeSupport.accent(LocalContext.current))
    val canInteract = !busy || !muted || listening
    val canInteractNow by rememberUpdatedState(canInteract)
    val tap by rememberUpdatedState(onDictate)
    val hold by rememberUpdatedState(onTemporaryMicrophone)
    val cancelHold by rememberUpdatedState(onCancelTemporaryMicrophone)
    val level by animateFloatAsState(if (listening) microphoneLevel.coerceIn(0f, 1f) else 0f,
        if (LocalInterfaceAnimations.current) tween(80) else snap(), label = "Microphone input level")
    Row(Modifier.fillMaxWidth().padding(horizontal = 12.dp), horizontalArrangement = Arrangement.Center) {
            Box(Modifier.size(80.dp).semantics {
                role = Role.Button
                contentDescription = if (muted) "Unmute microphone; hold to talk temporarily" else "Mute microphone"
                stateDescription = if (listening) "Listening" else if (muted) "Muted" else "Waiting"
                if(!canInteract)disabled()
                onClick { if(canInteract)tap(); canInteract }
            }.pointerInput(Unit) {
                detectTapGestures(onTap = { if(canInteractNow)tap() }, onLongPress = { if(canInteractNow)hold(true) },
                    onPress = { var released=false; try { released=tryAwaitRelease() } finally { if(released)hold(false) else cancelHold() } })
            }, contentAlignment = Alignment.Center) {
                Canvas(Modifier.size(76.dp)) {
                    if (listening) {
                        drawCircle(accent.copy(alpha = .12f + .2f * level))
                        drawCircle(accent.copy(alpha = .7f), radius = size.minDimension * (.30f + .17f * level), style = Stroke(2.dp.toPx()))
                    }
                }
                Icon(if (muted && !listening) Icons.Default.MicOff else Icons.Default.Mic, null, tint = if (listening) accent else text, modifier = Modifier.size(36.dp))
            }
    }
}

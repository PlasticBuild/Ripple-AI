/* PlasticBuild additions, GPL-3.0-or-later. */
package com.plasticbuild.ripple.ui

import com.plasticbuild.ripple.ui.DialogBackdropBlur

import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.spring
import androidx.compose.animation.core.tween
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.focusable
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.gestures.awaitHorizontalDragOrCancellation
import androidx.compose.foundation.gestures.awaitHorizontalTouchSlopOrCancellation
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.ArrowForward
import androidx.compose.material.icons.filled.Close
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.AbsoluteAlignment
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.input.key.KeyEventType
import androidx.compose.ui.input.key.key
import androidx.compose.ui.input.key.onKeyEvent
import androidx.compose.ui.input.key.type
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.input.pointer.changedToUpIgnoreConsumed
import androidx.compose.ui.input.pointer.positionChange
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.semantics.CustomAccessibilityAction
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.customActions
import androidx.compose.ui.semantics.disabled
import androidx.compose.ui.semantics.onClick
import androidx.compose.ui.semantics.role
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import com.plasticbuild.ripple.ThemeSupport
import kotlin.math.roundToInt

/** Touch confirmation is distinct from its explicit accessible action. A track tap never confirms. */
internal class SlideConfirmationGate {
    var offset = 0f; private set
    private var tracking = false
    private var dragged = false
    private var committed = false
    fun begin(x: Float, thumbWidth: Float, travel: Float, enabled: Boolean): Boolean {
        offset = 0f; dragged = false
        tracking = enabled && !committed && travel > 0f && x in 0f..thumbWidth
        return tracking
    }
    fun move(delta: Float, travel: Float) {
        if (!tracking || !delta.isFinite() || travel <= 0f) return
        dragged = true
        offset = (offset + delta).coerceIn(0f, travel)
    }
    fun release(travel: Float, enabled: Boolean, finalDelta: Float = 0f): Boolean {
        // Some touch streams carry the last movement only on UP. Count it only
        // after a real drag; a thumb tap/down-up jump must never confirm.
        if (tracking && dragged) move(finalDelta, travel)
        val complete = tracking && dragged && enabled && !committed && travel > 0f && offset / travel >= .95f
        tracking = false; dragged = false
        if (complete) committed = true else offset = 0f
        return complete
    }
    fun cancel() { tracking = false; dragged = false; offset = 0f }
    fun accessibleConfirm(enabled: Boolean): Boolean {
        if (!enabled || committed) return false
        committed = true; tracking = false
        return true
    }
}

@Composable
internal fun ChatTransferDialog(title: String, explanation: String, canContinue: Boolean,
    canStartNew: Boolean, onDismiss: () -> Unit, onContinue: () -> Unit, onNewChat: () -> Unit,
    previewHistory: List<com.plasticbuild.ripple.LumoMessage>? = null,
    onReviewedContinue: ((com.plasticbuild.ripple.AgentTransferReview) -> Unit)? = null,
    requiredAttachmentMessageId: String? = null) {
    val context = LocalContext.current
    val colors = MaterialTheme.colorScheme
    var submitted by remember { mutableStateOf(false) }
    var preview by remember { mutableStateOf(false) }
    var reviewedHistory by remember { mutableStateOf<List<com.plasticbuild.ripple.LumoMessage>?>(null) }
    var question by remember { mutableStateOf("") }
    var summary by remember { mutableStateOf("") }
    var attachments by remember { mutableStateOf<Set<String>>(emptySet()) }
    val previewCurrent = !preview || reviewedHistory != null && previewHistory != null &&
        com.plasticbuild.ripple.AgentTransferReview.sameTranscript(reviewedHistory!!, previewHistory)
    val shape = RoundedCornerShape(28.dp)
    val gradient = Brush.linearGradient(listOf(Color(ThemeSupport.glassTop(context)), Color(ThemeSupport.glassBottom(context))))
    Dialog(onDismissRequest = onDismiss, properties = DialogProperties(usePlatformDefaultWidth = false)) {
        DialogBackdropBlur()
        BoxWithConstraints(Modifier.fillMaxWidth().padding(16.dp), contentAlignment = Alignment.Center) {
            // The actions remain reachable on landscape and at large font sizes.
            Column(Modifier.widthIn(max = 560.dp).fillMaxWidth().heightIn(max = maxHeight.coerceAtMost(640.dp))
                .clip(shape).background(colors.surface.copy(alpha = .85f)).background(gradient)
                .border(1.dp, Color(ThemeSupport.glassOutline(context)), shape)
                .verticalScroll(rememberScrollState()).padding(20.dp), verticalArrangement = Arrangement.spacedBy(16.dp)) {
                CompositionLocalProvider(LocalContentColor provides colors.onSurface, LocalLayoutDirection provides LayoutDirection.Ltr) {
                    Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                        Text(title, Modifier.weight(1f), style = MaterialTheme.typography.titleLarge)
                        IconButton(onClick = onDismiss, modifier = Modifier.size(48.dp).background(colors.surface.copy(alpha = .35f), CircleShape)
                            .border(1.dp, colors.outlineVariant.copy(alpha = .5f), CircleShape)) {
                            Icon(Icons.Default.Close, "Close switch assistant dialog")
                        }
                    }
                    Text(explanation, style = MaterialTheme.typography.bodyMedium)
                    if (previewHistory?.any { it.role == "user" } == true && onReviewedContinue != null) {
                        TextButton(onClick = {
                            preview = !preview
                            if (preview) {
                                reviewedHistory = previewHistory.toList()
                                question = previewHistory.last { it.role == "user" }.let { it.displayText ?: it.text }
                                summary = ""
                                attachments = com.plasticbuild.ripple.AgentTransferReview.attachments(previewHistory).map { it.first }.toSet()
                            }
                        }, enabled = !submitted) { Text(if (preview) "Close context preview" else "Preview / edit context") }
                    }
                    if (preview) {
                        Text("Earlier messages stay in the handoff. Editing the latest question removes its old reply from the copied context. The original chat stays unchanged.", style = MaterialTheme.typography.bodySmall)
                        Text("${reviewedHistory.orEmpty().size} messages in context", style = MaterialTheme.typography.labelMedium)
                        reviewedHistory.orEmpty().dropLast(1).takeLast(6).forEach {
                            Text("${it.role}: ${(it.displayText ?: it.text).take(400)}", style = MaterialTheme.typography.bodySmall)
                        }
                        OutlinedTextField(question, { if (it.length <= 16000) question = it }, label = { Text("Latest question") }, minLines = 2, maxLines = 6, modifier = Modifier.fillMaxWidth())
                        OutlinedTextField(summary, { if (it.length <= 8000) summary = it }, label = { Text("Optional context summary") }, minLines = 2, maxLines = 5, modifier = Modifier.fillMaxWidth())
                        com.plasticbuild.ripple.AgentTransferReview.attachments(reviewedHistory.orEmpty()).forEach { (id, name) ->
                            Row(verticalAlignment = Alignment.CenterVertically) {
                                val required = requiredAttachmentMessageId != null && id.startsWith("$requiredAttachmentMessageId:")
                                Checkbox(id in attachments, { selected -> attachments = if (selected) attachments + id else attachments - id }, enabled = !required)
                                Text(name + if (required) " · original selection" else "", style = MaterialTheme.typography.bodySmall)
                            }
                        }
                        if (!previewCurrent) Text("The conversation changed. Close and reopen the preview before continuing.", color = colors.error)
                    }
                    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(10.dp), verticalAlignment = Alignment.CenterVertically) {
                        SlideToContinue(Modifier.weight(1.75f), canContinue && !submitted && previewCurrent && (!preview || question.isNotBlank())) {
                            if (!submitted && canContinue && previewCurrent) {
                                submitted = true
                                if (preview && reviewedHistory != null && onReviewedContinue != null)
                                    onReviewedContinue(com.plasticbuild.ripple.AgentTransferReview(reviewedHistory!!, question, summary, attachments))
                                else onContinue()
                            }
                        }
                        OutlinedButton(onClick = { if (!submitted && canStartNew) { submitted = true; onNewChat() } }, enabled = canStartNew && !submitted,
                            modifier = Modifier.weight(1f).heightIn(min = 64.dp),
                            contentPadding = PaddingValues(horizontal = 10.dp, vertical = 12.dp)) {
                            Text("New chat", textAlign = TextAlign.Center)
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun SlideToContinue(modifier: Modifier, enabled: Boolean, onContinue: () -> Unit) {
    val colors = MaterialTheme.colorScheme
    val density = LocalDensity.current
    val thumb = 48.dp
    val thumbPx = with(density) { thumb.toPx() }
    val inset = 4.dp
    val insetPx = with(density) { inset.toPx() }
    var width by remember { mutableIntStateOf(0) }
    var height by remember { mutableIntStateOf(0) }
    val travel = (width - thumbPx - 2 * insetPx).coerceAtLeast(0f)
    val gate = remember { SlideConfirmationGate() }
    var progress by remember { mutableFloatStateOf(0f) }
    var dragging by remember { mutableStateOf(false) }
    val currentEnabled by rememberUpdatedState(enabled)
    val currentContinue by rememberUpdatedState(onContinue)
    val shown by animateFloatAsState(progress, if (dragging) tween(0) else spring(stiffness = 600f), label = "Continue slider return")
    val currentShown by rememberUpdatedState(shown)
    fun confirmAccessible(): Boolean {
        if (!gate.accessibleConfirm(currentEnabled)) return false
        progress = 1f; currentContinue(); return true
    }
    LaunchedEffect(enabled, width, height) { gate.cancel(); progress = 0f; dragging = false }
    val shape = RoundedCornerShape(32.dp)
    Box(modifier.heightIn(min = 64.dp).onSizeChanged { width = it.width; height = it.height }.clip(shape)
        .background(colors.primaryContainer.copy(alpha = if (enabled) .36f else .15f))
        .border(1.dp, colors.outlineVariant.copy(alpha = if (enabled) .70f else .3f), shape)
        .semantics(mergeDescendants = true) {
            role = Role.Button
            contentDescription = "Slide right to continue chat"
            stateDescription = if (enabled) "Slide the arrow to the right edge" else "Unavailable"
            if (!enabled) disabled()
            else {
                onClick(label = "Continue chat") { confirmAccessible() }
                customActions = listOf(CustomAccessibilityAction("Continue chat") { confirmAccessible() })
            }
        }.onKeyEvent {
            if (it.key in listOf(Key.Enter, Key.NumPadEnter, Key.Spacebar) && currentEnabled) {
                if (it.type == KeyEventType.KeyUp) confirmAccessible()
                true
            } else false
        }.focusable(enabled)
        .pointerInput(enabled, travel, height) {
            try {
            awaitEachGesture {
                val down = awaitFirstDown(requireUnconsumed = false)
                // Only the physical left thumb starts a slide, never the far end.
                val onThumb = down.position.y in ((height - thumbPx) / 2f)..((height + thumbPx) / 2f)
                if (gate.begin(down.position.x - insetPx, thumbPx, travel, currentEnabled && onThumb && currentShown < .01f)) {
                    val start = awaitHorizontalTouchSlopOrCancellation(down.id) { change, _ ->
                        change.consume(); dragging = true
                        gate.move(change.position.x - down.position.x, travel); progress = gate.offset / travel
                    }
                    if (start != null) {
                        var pointer = start.id
                        var finalDelta: Float? = null
                        while (true) {
                            val change = awaitHorizontalDragOrCancellation(pointer) ?: break
                            if (change.changedToUpIgnoreConsumed()) {
                                finalDelta = change.positionChange().x
                                change.consume()
                                break
                            }
                            gate.move(change.positionChange().x, travel); progress = gate.offset / travel; change.consume()
                            pointer = change.id
                        }
                        dragging = false
                        if (finalDelta != null && gate.release(travel, currentEnabled, finalDelta)) { progress = 1f; currentContinue() }
                        else { gate.cancel(); progress = 0f }
                    } else { gate.cancel(); dragging = false; progress = 0f }
                }
            }
            } finally { gate.cancel(); progress = 0f; dragging = false }
        }, contentAlignment = Alignment.Center) {
        Text("Slide to continue", Modifier.padding(start = thumb + 10.dp, end = 12.dp, top = 12.dp, bottom = 12.dp),
            color = colors.onSurface.copy(alpha = (if (enabled) 1f else .38f) * (1f - shown.coerceIn(0f, 1f))),
            style = MaterialTheme.typography.labelLarge, textAlign = TextAlign.Center)
        Box(Modifier.align(AbsoluteAlignment.CenterLeft).offset { IntOffset((insetPx + shown.coerceIn(0f, 1f) * travel).roundToInt(), 0) }
            .size(thumb).background(colors.primary.copy(alpha = if (enabled) .92f else .24f), CircleShape), contentAlignment = Alignment.Center) {
            Icon(Icons.Default.ArrowForward, null, tint = colors.onPrimary.copy(alpha = if (enabled) 1f else .55f))
        }
    }
}

package com.plasticbuild.ripple

import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.unit.dp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import com.plasticbuild.ripple.ui.BlurredAlertDialog as AlertDialog

/** Hidden owned provider page; the native explicit Send owns exactly one Ask/Send action. */
@Composable
internal fun DuckAiWebsiteHost(broker: DuckAiWebsiteBroker, modifier: Modifier = Modifier) {
    val lifecycle = LocalLifecycleOwner.current.lifecycle
    val mount = remember(broker, lifecycle) { Any() }
    DisposableEffect(broker, lifecycle, mount) {
        broker.attach(mount, lifecycle.currentState.isAtLeast(Lifecycle.State.RESUMED))
        val observer = LifecycleEventObserver { _, event ->
            if (event == Lifecycle.Event.ON_RESUME) broker.resumed(mount)
            else if (event in setOf(Lifecycle.Event.ON_PAUSE, Lifecycle.Event.ON_STOP, Lifecycle.Event.ON_DESTROY)) broker.paused(mount)
        }
        lifecycle.addObserver(observer)
        onDispose { lifecycle.removeObserver(observer); broker.detach(mount) }
    }
    val request = broker.pending
    if (request?.reviewHistory == true && request.wire == null) {
        AlertDialog(onDismissRequest = { broker.clearTransient() }, title = { Text("Continue this chat with Duck.ai?") },
            text = { Column(Modifier.heightIn(max = 440.dp).verticalScroll(rememberScrollState())) {
                Text("Duck.ai processes the text online. Continue sends exactly these visible messages. New chat sends only your current question; older messages remain in Ripple.")
                if (request.historyError == null) SelectionContainer { Text(request.history.joinToString("\n\n") { (if (it.role == "user") "You: " else "Assistant: ") + it.text }) }
                else Text(request.historyError + "\n\nCurrent question:\n" + request.history.last().text)
            } }, confirmButton = { TextButton(enabled = request.historyError == null, onClick = { broker.review(request, true) }) { Text("Continue") } },
            dismissButton = { Row { TextButton(onClick = { broker.review(request, false) }) { Text("New chat") }; TextButton(onClick = { broker.clearTransient() }) { Text("Cancel") } } })
        return
    }
    if (!broker.started) return
    val epoch = broker.pageEpoch
    val page = remember(broker, epoch) { broker.page() }
    key(page) { AndroidView(factory = { page.attach() }, modifier = modifier.alpha(0f).clearAndSetSemantics {}) }
}

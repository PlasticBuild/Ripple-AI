package com.plasticbuild.ripple

import android.view.MotionEvent
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.*
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.InsertDriveFile
import androidx.compose.material3.*
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.key
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalFocusManager
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.viewinterop.AndroidView
import org.mozilla.geckoview.GeckoView

/** The conversation/host owns the session. Releasing this view never closes or publishes it. */
@Composable
internal fun InlineDocumentEditor(state: InlinePdfVisualState, text: Color, availableHeight: Dp,
    onCancel: () -> Unit) {
    val focus = LocalFocusManager.current
    val lifecycle = LocalLifecycleOwner.current.lifecycle
    val focusTrace = remember(state.requestOwner) { InlineDocumentFocusTrace.create() }
    DisposableEffect(state, lifecycle, focus) {
        val observer = LifecycleEventObserver { _, event ->
            if (event == Lifecycle.Event.ON_PAUSE || event == Lifecycle.Event.ON_STOP || event == Lifecycle.Event.ON_DESTROY) {
                state.retireViewFocus()
                focus.clearFocus(force = true)
            }
        }
        lifecycle.addObserver(observer)
        onDispose { lifecycle.removeObserver(observer) }
    }
    InlineDocumentEditorLayout(state.title, text, availableHeight, onCancel) {
        key(state.requestOwner) { AndroidView(
            factory = { context -> GeckoView(context).apply {
                setViewBackend(GeckoView.BACKEND_TEXTURE_VIEW)
                focusTrace?.attach(this)
                setSession(state.session)
                setOnTouchListener { view, event ->
                    // Drawing and page selection belong to the editor, rather than the outer chat list.
                    view.parent?.requestDisallowInterceptTouchEvent(
                        event.actionMasked != MotionEvent.ACTION_UP && event.actionMasked != MotionEvent.ACTION_CANCEL)
                    false
                }
            } },
            modifier = Modifier.fillMaxSize().inlineDocumentViewportBoundary(focusTrace),
            onRelease = { view -> focusTrace?.release(view); view.setOnTouchListener(null); view.releaseSession() },
            update = { view ->
                if (view.session !== state.session) { view.releaseSession(); view.setSession(state.session) }
            },
        ) }
    }
}

/** Native chrome is separate from the owned renderer, which keeps its identity during reflow. */
@Composable
internal fun InlineDocumentEditorLayout(title: String, text: Color, availableHeight: Dp,
    onCancel: () -> Unit, content: @Composable BoxScope.() -> Unit) {
    // A compact/IME-obscured transcript can scroll this item instead of crushing its page tools.
    Column(Modifier.fillMaxWidth().height(availableHeight.coerceIn(360.dp, 1080.dp))
        .testTag("chat-document-editor"), verticalArrangement = Arrangement.spacedBy(8.dp)) {
        InlineDocumentHeader(title, text, onCancel)
        Text("Edit below, then return your files to chat.", color = text.copy(alpha = .76f),
            style = MaterialTheme.typography.bodySmall)
        Box(Modifier.weight(1f).fillMaxWidth().clipToBounds()
            .background(MaterialTheme.colorScheme.surface).testTag("chat-document-editor-content"),
            content = content)
    }
}

@Composable
internal fun InlineDocumentHeader(title: String, text: Color, onCancel: () -> Unit) {
    Row(Modifier.fillMaxWidth().testTag("chat-document-header"),
        verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        Icon(Icons.Default.InsertDriveFile, null, Modifier.size(20.dp), tint = MaterialTheme.colorScheme.primary)
        Text(title, Modifier.weight(1f), color = text, style = MaterialTheme.typography.titleSmall)
        TextButton(onClick = onCancel, modifier = Modifier.testTag("chat-document-cancel")) { Text("Cancel") }
    }
}

package com.plasticbuild.ripple

import android.view.View
import android.view.ViewGroup
import android.widget.FrameLayout
import androidx.activity.ComponentActivity
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.ComposeView
import androidx.compose.ui.platform.ViewCompositionStrategy
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.unit.dp
import com.plasticbuild.ripple.ui.theme.RippleTheme

/** Whole-screen translation runs in its own window over CTS. When its provider is Ask Brave, that
 * window must own the request-scoped website page: the covered CTS host pauses and cancels on
 * ON_PAUSE, so it could never finish a translation started here. */
internal object ScreenTranslationBrave {
    private val match = FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT)

    /** Returns the activity content: the unchanged translation view plus, with a capture processor, its Brave host. */
    @JvmStatic fun content(activity: ComponentActivity, translation: View, processing: ScreenProcessing?, owner: Any): View {
        (translation.parent as? ViewGroup)?.removeView(translation)
        val frame = FrameLayout(activity)
        if (processing == null) { frame.addView(translation, FrameLayout.LayoutParams(match)); return frame }
        processing.braveWebsite.claimHost(owner)
        val compose = ComposeView(activity).apply {
            setViewCompositionStrategy(ViewCompositionStrategy.DisposeOnViewTreeLifecycleDestroyed)
        }
        // The hidden reader sits below the translation canvas, so automatic reading never blocks
        // touches. Only a review that needs the person (opened website or a page challenge) comes forward.
        frame.addView(compose, FrameLayout.LayoutParams(match))
        frame.addView(translation, FrameLayout.LayoutParams(match))
        var front = false
        compose.setContent { RippleTheme {
            BraveTranslationLayer(processing, owner) { wanted ->
                if (wanted != front) { front = wanted; if (wanted) compose.bringToFront() else translation.bringToFront() }
            }
        } }
        return frame
    }

    /** Releases this window's claim; the pending page (if any) is cancelled with its host. */
    @JvmStatic fun release(processing: ScreenProcessing?, owner: Any) { processing?.braveWebsite?.releaseHost(owner) }

    internal fun needsPerson(request: BraveWebsiteBroker.Request?): Boolean =
        request != null && request.prompt != null && (request.manual || request.error != null)
}

@Composable
private fun BraveTranslationLayer(processing: ScreenProcessing, owner: Any, foreground: (Boolean) -> Unit) {
    val broker = processing.braveWebsite
    val request = broker.pending?.takeIf { broker.hostedBy(owner) }
    val front = ScreenTranslationBrave.needsPerson(request)
    SideEffect { foreground(front) }
    Box(Modifier.fillMaxSize()) {
        BraveWebsiteHost(broker, Modifier.fillMaxSize(), owner)
        if (request != null && front && !request.manual) Column(Modifier.align(Alignment.Center).padding(24.dp).widthIn(max = 420.dp)
            .background(MaterialTheme.colorScheme.surface, RoundedCornerShape(20.dp)).padding(16.dp).testTag("translation-brave-attention"),
            verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Text("Brave AI needs attention", style = MaterialTheme.typography.titleMedium)
            Text(request.error.orEmpty(), style = MaterialTheme.typography.bodySmall)
            Text("Local translation results stay on this screen.", style = MaterialTheme.typography.bodySmall)
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                TextButton(onClick = { broker.openWebsite(request) }) { Text("Open Brave AI website") }
                // Only this capture switches to Local; the saved translation preference is unchanged.
                TextButton(onClick = { processing.selectForFeature(ProcessingMode.LOCAL, true) }) { Text("Use local translation") }
            }
        }
    }
}

package com.plasticbuild.ripple.ui

import androidx.compose.foundation.layout.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.delay

/** Progress replaces the existing caption, never inserts a new row above the list. */
@Composable
internal fun LibraryProgressHeader(
    idleText: String,
    status: String?,
    fraction: Float?,
    modifier: Modifier = Modifier,
    active: Boolean = true,
) {
    val pendingWork = active && status != null
    var showWork by remember { mutableStateOf(false) }
    LaunchedEffect(pendingWork) {
        showWork = false
        // Most cached library reads finish before this. A canceled page visit
        // cannot leave a delayed indicator behind or flash it on the next page.
        if (pendingWork) {
            delay(300)
            showWork = true
        }
    }
    val displayedStatus = status.takeIf { pendingWork && showWork }
    Column(modifier.testTag("library-progress-header"), verticalArrangement = Arrangement.spacedBy(4.dp)) {
        Text(displayedStatus ?: idleText, style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurface.copy(alpha = .72f),
            minLines = 2, maxLines = 2, overflow = TextOverflow.Ellipsis)
        // Keep only this tiny track slot, not a blank banner. The useful caption
        // remains after work finishes and the progress semantics disappear.
        Box(Modifier.fillMaxWidth().height(4.dp)) {
            if (displayedStatus != null) {
                val progressModifier = Modifier.fillMaxWidth().height(4.dp).testTag("library-work-progress")
                if (fraction != null || !active || !com.plasticbuild.ripple.LocalInterfaceAnimations.current)
                    LinearProgressIndicator(progress = { (fraction ?: 0f).coerceIn(0f, 1f) }, modifier = progressModifier)
                else LinearProgressIndicator(modifier = progressModifier)
            }
        }
    }
}

package com.plasticbuild.ripple

import androidx.compose.foundation.layout.*
import androidx.compose.material3.*
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp

/** Document work stays in the transcript, with the same controls as its expanded editor. */
@Composable
internal fun InlineDocumentProgress(progress: String?, text: Color, onCancel: () -> Unit) {
    Column(Modifier.fillMaxWidth().testTag("chat-document-task"),
        verticalArrangement = Arrangement.spacedBy(8.dp)) {
        InlineDocumentHeader("Working on your file", text, onCancel)
        Text(progress?.takeIf(String::isNotBlank) ?: "Preparing your document…",
            Modifier.semantics { liveRegion = LiveRegionMode.Polite },
            color = text.copy(alpha = 0.76f), style = MaterialTheme.typography.bodySmall)
        if (LocalInterfaceAnimations.current) {
            LinearProgressIndicator(Modifier.fillMaxWidth(), color = MaterialTheme.colorScheme.primary,
                trackColor = text.copy(alpha = 0.10f))
        } else {
            // Status remains readable without an indeterminate animation or a false completion value.
            HorizontalDivider(Modifier.fillMaxWidth(), thickness = 2.dp, color = MaterialTheme.colorScheme.primary)
        }
    }
}

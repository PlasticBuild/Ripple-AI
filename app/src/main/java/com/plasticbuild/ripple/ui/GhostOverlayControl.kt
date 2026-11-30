package com.plasticbuild.ripple.ui

import androidx.compose.foundation.layout.*
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.*
import androidx.compose.ui.unit.dp
import com.plasticbuild.ripple.GhostChatGlyph

/** Fixed footprint: changing privacy never moves the surrounding capture controls. */
@Composable
internal fun GhostOverlayControl(ghost: Boolean, enabled: Boolean, onChange: (Boolean) -> Unit) {
    val colors = MaterialTheme.colorScheme
    // Selected privacy uses the glyph tint, never a different solid button body.
    val ink = if (ghost) colors.primary else colors.onSurface
    CaptureRoundControl(Modifier.testTag("overlay-ghost-toggle")
        .semantics {
            contentDescription = "Ghost mode"
            stateDescription = if (ghost) "On" else "Off"
            selected = ghost
        }, checked = ghost, enabled = enabled, onCheckedChange = onChange) {
        GhostChatGlyph(Modifier.size(26.dp), ink.copy(alpha = if (enabled) 1f else .45f))
    }
}

package com.plasticbuild.ripple.ui

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.statusBars
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Size

/**
 * Cover the frozen system clock underneath Android's live status bar. This is a
 * display-only sibling above the screenshot AND the Copy Text AndroidView: it
 * never changes the captured pixels, content bounds, or recognition coordinates.
 * The theme already chooses live status-bar icon contrast for this surface.
 */
@Composable
internal fun CapturedStatusBarProtection(
    modifier: Modifier = Modifier,
    insets: WindowInsets = WindowInsets.statusBars
) {
    val surface = MaterialTheme.colorScheme.surface.copy(alpha = 1f)
    Canvas(modifier.fillMaxSize()) {
        // Read during drawing so current visible insets are used without a
        // composition/layout delay. Hidden immersive bars report zero.
        val top = insets.getTop(this).toFloat().coerceIn(0f, size.height)
        if (top > 0f) drawRect(surface, size = Size(size.width, top))
    }
}

package com.plasticbuild.ripple.ui

import androidx.compose.foundation.layout.Box
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.compositionLocalOf
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.layout.Layout
import androidx.compose.ui.unit.Constraints
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp

/**
 * Bound both the editor's real size and its intrinsic height. BasicTextField's
 * maxLines bounds its visible text, but a long draft can still advertise a much
 * taller intrinsic body to the surrounding composer. That must not consume the
 * choices' entire budget. The editor keeps its own text scrolling and all text.
 *
 * Use the current chat viewport (after its IME handling), and the theme's line
 * height converted through the current density so larger fonts keep a readable
 * line. Very small windows keep that line even when every control cannot fit.
 */
internal fun composerEditorHeightLimit(availableHeight: Dp, compact: Boolean,
    lineHeight: Dp, hasModelHeader: Boolean = true): Dp {
    val line = lineHeight.takeIf { it.value.isFinite() && it > 0.dp } ?: 24.dp
    val visibleText = line * (if (compact) 2 else 5)
    // Selector buttons have a 48dp minimum, 16dp text padding and 12dp row padding.
    val header = if (hasModelHeader) maxOf(48.dp, line + 16.dp) + 13.dp else 0.dp
    val choices = if (hasModelHeader) maxOf(96.dp, line * 2 + 16.dp) else 0.dp
    // Editor padding is 20dp, with another 12dp around the input/send row.
    val available = availableHeight.takeIf { it.value.isFinite() }?.coerceAtLeast(0.dp) ?: 0.dp
    return (available - header - choices - 32.dp).coerceIn(line, visibleText)
}

/** Per-composer, synchronous measurement data; never snapshot state or a callback into composition. */
internal class ComposerOverlayMeasure {
    var choicesHeight = 0
    var choicesLimit: Int? = null
}

internal val LocalComposerOverlayMeasure = compositionLocalOf<ComposerOverlayMeasure?> { null }
internal val LocalComposerMenuOpen = compositionLocalOf { false }
internal val LocalComposerMenuVisibility = compositionLocalOf<((Boolean) -> Unit)?> { null }

/** The full chat owns hit testing. Only the collapsed composer reserves transcript space;
 * its real, full-height surface is placed above that reservation over the unchanged messages.
 */
@Composable
internal fun ChatComposerOverlayLayout(
    owner: Any,
    modifier: Modifier = Modifier,
    gap: Dp,
    hasModelHeader: Boolean,
    onMenuVisibilityChanged: ((Boolean) -> Unit)? = null,
    content: @Composable () -> Unit,
    composer: @Composable () -> Unit,
    footer: (@Composable () -> Unit)? = null,
) {
    val metrics = remember(owner) { ComposerOverlayMeasure() }
    CompositionLocalProvider(LocalComposerOverlayMeasure provides metrics,
        LocalComposerMenuVisibility provides onMenuVisibilityChanged) {
        Layout(modifier = modifier, content = {
            Box { content() }
            Box { composer() }
            if (footer != null) Box { footer() }
        }) { children, constraints ->
            check(constraints.hasBoundedWidth && constraints.hasBoundedHeight)
            val width = constraints.maxWidth
            val height = constraints.maxHeight
            val spacing = gap.roundToPx()
            val footerPlaceable = children.getOrNull(2)?.measure(Constraints.fixedWidth(width).copy(maxHeight = height))
            val footerHeight = footerPlaceable?.height ?: 0
            val footerGap = if (footerHeight > 0) spacing else 0
            // The picker's intrinsic height is its control row only. Text-field,
            // preparation and other body growth still contribute normally.
            val collapsedIntrinsic = children[1].minIntrinsicHeight(width)
            val limit = (height - footerHeight - footerGap - collapsedIntrinsic).coerceAtLeast(0)
            metrics.choicesLimit = limit
            // A generous bound avoids squeezing body controls. Including the
            // menu limit in these constraints invalidates cached descendant
            // measurements when the viewport/footer/body changes the limit.
            val measureHeight = (height.toLong() + limit)
                .coerceAtMost((Constraints.Infinity - 1).toLong()).toInt()
            val composerPlaceable = children[1].measure(Constraints.fixedWidth(width).copy(maxHeight = measureHeight))
            val menuHeight = if (hasModelHeader) metrics.choicesHeight else 0
            val reserved = (composerPlaceable.height - menuHeight).coerceAtLeast(0)
            val contentHeight = (height - footerHeight - footerGap - reserved - spacing).coerceAtLeast(0)
            val contentPlaceable = children[0].measure(Constraints.fixed(width, contentHeight))
            layout(width, height) {
                contentPlaceable.placeRelative(0, 0)
                footerPlaceable?.placeRelative(0, height - footerHeight)
                // Place last: the entire expanding outline and its clickable
                // choices cover the transcript, within this full-size parent.
                composerPlaceable.placeRelative(0, height - footerHeight - footerGap - composerPlaceable.height)
            }
        }
    }
}

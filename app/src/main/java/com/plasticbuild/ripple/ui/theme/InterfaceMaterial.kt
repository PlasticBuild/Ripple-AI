package com.plasticbuild.ripple.ui.theme

import com.plasticbuild.ripple.ui.DialogBackdropBlur

import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawWithCache
import androidx.compose.ui.draw.shadow
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Shape
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.drawscope.withTransform
import androidx.compose.ui.graphics.drawOutline
import androidx.compose.ui.graphics.lerp
import androidx.compose.ui.graphics.luminance
import androidx.compose.ui.graphics.toArgb
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import com.plasticbuild.ripple.LocalInterfaceTheme
import com.plasticbuild.ripple.InterfaceTheme
import com.plasticbuild.ripple.ThemeStyle
import com.plasticbuild.ripple.ThemeSupport

/** Content stays quiet; stronger light belongs to controls and the selected lens. */
enum class InterfaceProminence { CONTENT, PANEL, CONTROL, ACTIVE }

@Composable
fun interfaceShape(cornerRadius: Dp): Shape {
    DialogBackdropBlur()
    val style = LocalInterfaceTheme.current
    return remember(style, cornerRadius) {
        RoundedCornerShape(InterfaceTheme.cornerRadiusDp(style, cornerRadius.value).dp)
    }
}

@Composable
fun Modifier.interfaceSurface(cornerRadius: Dp = 20.dp,
    prominence: InterfaceProminence = InterfaceProminence.CONTROL, pressed: Boolean = false,
    clearBackdrop: Boolean = false): Modifier =
    interfaceSurface(interfaceShape(cornerRadius), prominence, pressed, clearBackdrop)

/**
 * Classic is deliberately a no-op: callers retain their exact previous drawing chain.
 * New styles use cached vector outlines, with no backdrop readback, bitmap blur,
 * shader, idle animation or per-frame allocations. The dimensional rim is an
 * optical illustration, not a claim of physically refracting the captured screen.
 */
@Composable
fun Modifier.interfaceSurface(shape: Shape, prominence: InterfaceProminence = InterfaceProminence.CONTROL,
    pressed: Boolean = false, clearBackdrop: Boolean = false): Modifier {
    DialogBackdropBlur()
    val style = LocalInterfaceTheme.current
    if (style == ThemeStyle.CLASSIC) return this
    val colors = MaterialTheme.colorScheme
    val dark = colors.surface.luminance() < .35f
    val palette = remember(style, prominence, pressed, clearBackdrop, colors.surface, colors.primary, colors.secondary, colors.tertiary, colors.outline, dark) {
        interfaceMaterialPalette(style, prominence, pressed, colors.surface, colors.primary, colors.secondary, colors.tertiary, colors.outline, dark, clearBackdrop)
    }
    val elevation = when {
        style == ThemeStyle.STUDIO || style == ThemeStyle.MINERAL || style == ThemeStyle.GRAPHITE || prominence == InterfaceProminence.CONTENT -> 0.dp
        style == ThemeStyle.PAPER -> if (pressed) 1.dp else if (prominence == InterfaceProminence.ACTIVE) 3.dp else 2.dp
        pressed -> 1.dp
        prominence == InterfaceProminence.ACTIVE -> 7.dp
        prominence == InterfaceProminence.CONTROL -> 4.dp
        else -> 2.dp
    }
    return shadow(elevation, shape, clip = false,
        ambientColor = Color.Black.copy(alpha = if (dark) .28f else .12f),
        spotColor = Color.Black.copy(alpha = if (pressed) .12f else if (dark) .32f else .19f)).clip(shape).drawWithCache {
        val outline = shape.createOutline(size, layoutDirection, this)
        val end = Offset(size.width.coerceAtLeast(1f), size.height.coerceAtLeast(1f))
        val edge = (if (prominence == InterfaceProminence.CONTENT) 1.dp else 1.25.dp).toPx()
        val thickness = minOf(4.dp.toPx(), size.height * .06f)
        val body = Brush.linearGradient(listOf(palette.top, palette.body, palette.bottom), end = end)
        val litRim = Brush.linearGradient(
            0f to palette.highlight, .35f to palette.highlight.copy(alpha = palette.highlight.alpha * .55f),
            .6f to palette.outline.copy(alpha = .30f), 1f to palette.shade, end = end)
        val underside = Brush.verticalGradient(
            0f to Color.Transparent, .68f to Color.Transparent, 1f to palette.shade.copy(alpha = palette.shade.alpha * .45f))
        // Only small portions of the rim carry spectral color; the reading zone is neutral.
        val fringe = Brush.linearGradient(
            0f to Color.Transparent, .12f to palette.secondaryRim, .26f to Color.Transparent,
            .73f to Color.Transparent, .87f to palette.tertiaryRim, 1f to Color.Transparent, end = end)
        // A small reflection follows the existing curved outline, leaving the reading zone quiet.
        val glint = Brush.radialGradient(listOf(palette.highlight, palette.highlight.copy(alpha = palette.highlight.alpha * .22f), Color.Transparent),
            center = Offset(size.width * .07f, size.height * .03f), radius = minOf(size.width * .52f, size.height * 1.6f).coerceAtLeast(1f))
        val inset = 1.75.dp.toPx()
        val inner = shape.createOutline(androidx.compose.ui.geometry.Size((size.width - inset * 2).coerceAtLeast(0f),
            (size.height - inset * 2).coerceAtLeast(0f)), layoutDirection, this)
        val innerRim = Brush.verticalGradient(0f to palette.highlight.copy(alpha = palette.highlight.alpha * .10f),
            .40f to Color.Transparent, 1f to palette.shade.copy(alpha = palette.shade.alpha * .22f))
        onDrawBehind {
            drawOutline(outline, body)
            if (style == ThemeStyle.PRISMATIC) {
                drawOutline(outline, underside, style = Stroke(thickness))
                drawOutline(outline, litRim, style = Stroke(edge * 2f))
                if (prominence != InterfaceProminence.CONTENT) drawOutline(outline, fringe, style = Stroke(edge * .85f))
                drawOutline(outline, glint, style = Stroke(edge * if (pressed) 1.4f else 2.1f))
                if (prominence != InterfaceProminence.CONTENT && size.minDimension > inset * 4) withTransform({ translate(inset, inset) }) {
                    drawOutline(inner, innerRim, style = Stroke(.65.dp.toPx()))
                }
            } else {
                // Graphite is resolved opaque RGB: do not apply the optical rim's alpha here.
                drawOutline(outline, palette.outline, style = Stroke(edge * 2f))
            }
        }
    }
}

/** Static sculpted edges for the existing Classic fill; it never samples content or adds a clock.
 * Place before a caller's clip/background so the small cast shadow can extend outside the panel.
 * Reflections occupy only its outer two dp, preserving content and current contrast/color choices.
 */
@Composable
fun Modifier.classicGlassDepth(shape: Shape, prominence: InterfaceProminence = InterfaceProminence.PANEL,
    pressed: Boolean = false): Modifier {
    if (LocalInterfaceTheme.current != ThemeStyle.CLASSIC) return this
    val dark = MaterialTheme.colorScheme.surface.luminance() < .35f
    val elevated = prominence == InterfaceProminence.CONTROL || prominence == InterfaceProminence.ACTIVE
    val elevation = if (prominence == InterfaceProminence.CONTENT) 0.dp else if (pressed) 1.dp else if (elevated) 4.dp else 2.dp
    return shadow(elevation, shape, clip = false,
        ambientColor = Color.Black.copy(alpha = if (dark) .22f else .10f),
        spotColor = Color.Black.copy(alpha = if (dark) .28f else .16f)).drawWithCache {
        val outline = shape.createOutline(size, layoutDirection, this)
        val rim = Brush.linearGradient(0f to Color.White.copy(alpha = if (dark) .48f else .76f),
            .29f to Color.White.copy(alpha = .10f), .65f to Color.Transparent,
            1f to Color.Black.copy(alpha = if (dark) .32f else .13f), end = Offset(size.width, size.height))
        val glint = Brush.radialGradient(listOf(Color.White.copy(alpha = if (dark) .62f else .86f), Color.Transparent),
            center = Offset(size.width * .06f, size.height * .04f), radius = minOf(size.width * .42f, size.height * 1.4f).coerceAtLeast(1f))
        onDrawWithContent {
            drawContent()
            drawOutline(outline, rim, style = Stroke(1.8.dp.toPx()))
            if (prominence != InterfaceProminence.CONTENT) drawOutline(outline, glint, style = Stroke(2.2.dp.toPx()))
        }
    }
}

internal data class InterfaceMaterialPalette(val body: Color, val top: Color, val bottom: Color,
    val highlight: Color, val shade: Color, val outline: Color, val secondaryRim: Color, val tertiaryRim: Color)

internal fun interfaceMaterialPalette(style: ThemeStyle, prominence: InterfaceProminence, pressed: Boolean,
    surface: Color, primary: Color, secondary: Color, tertiary: Color, outline: Color, dark: Boolean,
    clearBackdrop: Boolean = false): InterfaceMaterialPalette {
    val selected = prominence == InterfaceProminence.ACTIVE
    if (style == ThemeStyle.STUDIO) {
        val emphasis = if (selected) .20f else if (pressed) .12f else .025f
        val fill = lerp(surface, primary, emphasis).copy(alpha = 1f)
        return InterfaceMaterialPalette(fill, fill, fill, Color.Transparent, Color.Transparent,
            outline.copy(alpha = if (selected) .32f else .16f), Color.Transparent, Color.Transparent)
    }
    if (style == ThemeStyle.GRAPHITE) {
        val body = Color((if (selected || pressed) lerp(surface, primary, if (selected) .12f else .07f)
            else surface).copy(alpha = 1f).toArgb())
        val keyline = Color(ThemeSupport.structuralOutline(
            (if (selected || pressed) primary else outline).toArgb(), body.toArgb(),
            (if (dark) Color.White else Color.Black).toArgb()))
        return InterfaceMaterialPalette(body, body, body, Color.Transparent, Color.Transparent,
            keyline, Color.Transparent, Color.Transparent)
    }
    if (style == ThemeStyle.PAPER) {
        val body = lerp(surface, primary, if (selected) .065f else if (pressed) .04f else .008f).copy(alpha = 1f)
        return InterfaceMaterialPalette(body,
            lerp(body, Color.White, if (dark) .02f else .03f).copy(alpha = 1f),
            lerp(body, Color.Black, .015f).copy(alpha = 1f), Color.Transparent, Color.Transparent,
            if (selected || pressed) primary.copy(alpha = .55f) else outline.copy(alpha = .28f),
            Color.Transparent, Color.Transparent)
    }
    if (style == ThemeStyle.MINERAL) {
        val neutral = lerp(surface, if (dark) Color.White else Color.Black, if (dark) .035f else .018f)
        val body = lerp(neutral, primary, if (selected) .10f else if (pressed) .06f else .015f).copy(alpha = 1f)
        return InterfaceMaterialPalette(body, body, body, Color.Transparent, Color.Transparent,
            outline.copy(alpha = if (selected || pressed) .62f else .36f), Color.Transparent, Color.Transparent)
    }
    val reading = prominence == InterfaceProminence.CONTENT || prominence == InterfaceProminence.PANEL
    val base = lerp(surface, primary, if (selected) .10f else .025f)
    // Only an assistant's outer captured-screen frame requests this; actual text
    // bubbles keep the stronger CONTENT body. Mineral intentionally stays matte.
    val alpha = if (clearBackdrop) { if (dark) .54f else .64f }
        else if (reading) .96f else if (pressed) .92f else .86f
    val body = base.copy(alpha = alpha)
    val top = lerp(base, Color.White, if (reading) .025f else if (dark) .085f else .10f).copy(alpha = alpha)
    val bottom = lerp(base, Color.Black, if (reading) .025f else .14f).copy(alpha = alpha)
    val optical = when (prominence) {
        InterfaceProminence.CONTENT -> .20f
        InterfaceProminence.PANEL -> .38f
        InterfaceProminence.CONTROL -> .64f
        InterfaceProminence.ACTIVE -> .84f
    }
    return InterfaceMaterialPalette(body, top, bottom,
        Color.White.copy(alpha = (optical + if (pressed) .10f else 0f).coerceAtMost(.94f)),
        Color.Black.copy(alpha = if (dark) .52f else .32f), outline.copy(alpha = .32f),
        secondary.copy(alpha = optical * .70f), tertiary.copy(alpha = optical * .65f))
}

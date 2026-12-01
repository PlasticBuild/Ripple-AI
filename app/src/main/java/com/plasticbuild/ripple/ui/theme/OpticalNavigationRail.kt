package com.plasticbuild.ripple.ui.theme

import android.animation.ValueAnimator
import android.graphics.Canvas as AndroidCanvas
import android.graphics.Paint as AndroidPaint
import android.graphics.RuntimeShader
import android.os.Build
import androidx.annotation.RequiresApi
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.tween
import androidx.compose.animation.core.snap
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.interaction.collectIsPressedAsState
import androidx.compose.foundation.background
import androidx.compose.animation.animateColorAsState
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.Chat
import androidx.compose.material.icons.filled.History
import androidx.compose.material.icons.filled.PhotoLibrary
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.MotionDurationScale
import androidx.compose.ui.draw.drawWithCache
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.drawscope.drawIntoCanvas
import androidx.compose.ui.graphics.luminance
import androidx.compose.ui.graphics.lerp
import androidx.compose.ui.graphics.nativeCanvas
import androidx.compose.ui.graphics.toArgb
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.dp
import com.plasticbuild.ripple.LocalInterfaceTheme
import com.plasticbuild.ripple.LocalInterfaceAnimations
import com.plasticbuild.ripple.ThemeStyle
import com.plasticbuild.ripple.ThemeSupport
import kotlin.math.PI
import kotlin.math.min
import kotlin.math.sin

/**
 * One moving lens over its own recorded-by-shader rail environment. This samples
 * and bends that rail, not arbitrary app/wallpaper pixels. Text is drawn afterward.
 * No clocks, captures, per-frame bitmap allocations, or idle animations.
 */
@Composable
fun ThemedHomeNavigation(position: () -> Float, selectedPage: Int, showLabels: Boolean,
    modifier: Modifier = Modifier, onSelect: (Int) -> Unit) {
    val style = LocalInterfaceTheme.current
    if (style == ThemeStyle.STUDIO) {
        StudioHomeNavigation(selectedPage, showLabels, modifier, onSelect)
        return
    }
    if (style == ThemeStyle.GRAPHITE || style == ThemeStyle.PAPER) {
        SolidHomeNavigation(selectedPage, showLabels, modifier, onSelect)
        return
    }
    val colors = MaterialTheme.colorScheme
    val optical = style == ThemeStyle.PRISMATIC
    val selected = selectedPage.coerceIn(0, 2)
    val inputs = remember { List(3) { MutableInteractionSource() } }
    val pressed by inputs[selected].collectIsPressedAsState()
    val motionAllowed = LocalInterfaceAnimations.current
    val press = animateFloatAsState(if (pressed && motionAllowed) 1f else 0f,
        animationSpec = if (motionAllowed) tween(if (pressed) 120 else 220) else snap(), label = "Navigation lens compression")
    val latestPosition = rememberUpdatedState(position)
    val latestSelected = rememberUpdatedState(selected)
    val motionScale = rememberCoroutineScope().coroutineContext[MotionDurationScale]
    val dock = remember(colors.surfaceContainer, colors.primary, colors.onSurface) {
        glassDockColors(colors.surfaceContainer, colors.primary, colors.onSurface)
    }
    val palette = remember(colors, optical, dock) { RailPalette((if (optical) dock.body else colors.primary).toArgb(), colors.secondary.toArgb(),
        colors.tertiary.toArgb(), colors.surface.toArgb(), colors.surfaceContainer.toArgb(),
        colors.secondaryContainer.toArgb(), colors.outlineVariant.toArgb(), colors.scrim.toArgb(),
        (if (optical) Color.White else if (colors.surface.luminance() > colors.onSurface.luminance()) colors.surface else colors.onSurface).toArgb()) }
    CompositionLocalProvider(LocalLayoutDirection provides LayoutDirection.Ltr) {
        Row(modifier.widthIn(min = 144.dp, max = 420.dp).fillMaxWidth().height(IntrinsicSize.Min)
            .selectableGroup().testTag("themed-home-navigation")
            .drawWithCache {
                // Cache construction never reads pager/press state: only draw is invalidated during travel.
                val painter = RailPainter(size.width, size.height, density, palette, optical)
                onDrawBehind {
                    val motion = motionAllowed && (motionScale?.scaleFactor ?: 1f) > 0f && ValueAnimator.areAnimatorsEnabled()
                    val geometry = OpticalLensGeometry.calculate(size.width, size.height, density,
                        latestPosition.value(), latestSelected.value, press.value, motion, optical)
                    drawIntoCanvas { painter.draw(it.nativeCanvas, geometry) }
                }
            }, verticalAlignment = Alignment.CenterVertically) {
            val labels = listOf("History", "Chat", "Snapshots")
            val icons = listOf(Icons.Default.History, Icons.AutoMirrored.Filled.Chat, Icons.Default.PhotoLibrary)
            labels.forEachIndexed { index, label ->
                val active = selected == index
                val foreground = if (optical) dock.ink else if (active) colors.onSecondaryContainer else colors.onSurface
                Column(Modifier.weight(1f).fillMaxHeight()
                    .selectable(active, interactionSource = inputs[index], indication = null, role = Role.Tab) { onSelect(index) }
                    .semantics { contentDescription = label }
                    .heightIn(min = if (showLabels) 58.dp else 48.dp)
                    .padding(horizontal = 4.dp, vertical = if (showLabels) 8.dp else 0.dp),
                    verticalArrangement = Arrangement.Center, horizontalAlignment = Alignment.CenterHorizontally) {
                    Icon(icons[index], null, Modifier.size(22.dp), tint = foreground)
                    if (showLabels) {
                        Spacer(Modifier.height(3.dp))
                        Text(label, Modifier.clearAndSetSemantics { }, color = foreground,
                            style = MaterialTheme.typography.labelMedium,
                            fontWeight = if (active) FontWeight.SemiBold else FontWeight.Medium,
                            textAlign = TextAlign.Center, maxLines = 2, overflow = TextOverflow.Ellipsis)
                    }
                }
            }
        }
    }
}

@Composable
private fun StudioHomeNavigation(selectedPage: Int, showLabels: Boolean, modifier: Modifier, onSelect: (Int) -> Unit) {
    val colors = MaterialTheme.colorScheme
    val labels = listOf("History", "Chat", "Snapshots")
    val icons = listOf(Icons.Default.History, Icons.AutoMirrored.Filled.Chat, Icons.Default.PhotoLibrary)
    Column(modifier.selectableGroup().testTag("themed-home-navigation")) {
        Box(Modifier.fillMaxWidth().height(1.dp).background(colors.outlineVariant))
        Row(Modifier.fillMaxWidth()) {
            labels.forEachIndexed { index, label ->
                val selected = selectedPage == index
                val ink = if (selected) colors.primary else colors.onSurfaceVariant
                Column(Modifier.weight(1f).heightIn(min = 48.dp)
                    .selectable(selected, role = Role.Tab) { onSelect(index) }
                    .semantics { contentDescription = label },
                    horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.Center) {
                    Box(Modifier.width(24.dp).height(2.dp)
                        .background(if (selected) colors.primary else Color.Transparent))
                    Icon(icons[index], null, Modifier.padding(top = 5.dp).size(20.dp), tint = ink)
                    if (showLabels) Text(label, Modifier.clearAndSetSemantics { }.padding(bottom = 4.dp),
                        color = ink, style = MaterialTheme.typography.labelSmall, maxLines = 1,
                        overflow = TextOverflow.Ellipsis)
                }
            }
        }
    }
}

/** Opaque tab materials share bounds and semantics; transitions settle once after selection. */
@Composable
private fun SolidHomeNavigation(selectedPage: Int, showLabels: Boolean, modifier: Modifier,
    onSelect: (Int) -> Unit) {
    val colors = MaterialTheme.colorScheme
    val graphite = LocalInterfaceTheme.current == ThemeStyle.GRAPHITE
    val graphiteIndicator = if (graphite) Color(ThemeSupport.structuralOutline(
        colors.primary.toArgb(), colors.surface.toArgb(), colors.onSurface.toArgb())) else Color.Transparent
    val motion = LocalInterfaceAnimations.current
    val shape = interfaceShape(24.dp)
    val labels = listOf("History", "Chat", "Snapshots")
    val icons = listOf(Icons.Default.History, Icons.AutoMirrored.Filled.Chat, Icons.Default.PhotoLibrary)
    CompositionLocalProvider(LocalLayoutDirection provides LayoutDirection.Ltr) {
        Row(modifier.widthIn(min = 144.dp, max = 420.dp).fillMaxWidth().height(IntrinsicSize.Min)
            .selectableGroup().testTag("themed-home-navigation")
            .interfaceSurface(shape, InterfaceProminence.PANEL).padding(4.dp),
            horizontalArrangement = Arrangement.spacedBy(4.dp)) {
            labels.forEachIndexed { index, label ->
                val selected = selectedPage.coerceIn(0, 2) == index
                val fill by animateColorAsState(
                    if (selected && !graphite) colors.secondaryContainer else Color.Transparent,
                    if (motion) tween(160) else snap(), label = "Navigation selection")
                val foreground = if (selected) {
                    if (graphite) colors.primary else colors.onSecondaryContainer
                } else colors.onSurface
                val cellShape = interfaceShape(20.dp)
                Column(Modifier.weight(1f).fillMaxHeight().heightIn(min = if (showLabels) 58.dp else 48.dp)
                    .clip(cellShape)
                    .background(fill, cellShape)
                    .selectable(selected, role = Role.Tab) { onSelect(index) }
                    .semantics { contentDescription = label }
                    .padding(horizontal = 4.dp, vertical = if (showLabels) 7.dp else 4.dp),
                    horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.Center) {
                    Icon(icons[index], null, Modifier.size(22.dp), tint = foreground)
                    if (showLabels) Text(label, Modifier.clearAndSetSemantics { }.padding(top = 3.dp),
                        color = foreground, style = MaterialTheme.typography.labelMedium,
                        fontWeight = if (selected) FontWeight.SemiBold else FontWeight.Medium,
                        textAlign = TextAlign.Center, maxLines = 2, overflow = TextOverflow.Ellipsis)
                    if (graphite) Box(Modifier.padding(top = 3.dp).width(22.dp).height(2.dp)
                        .background(if (selected) graphiteIndicator else Color.Transparent, interfaceShape(1.dp)))
                }
            }
        }
    }
}

internal data class GlassDockColors(val body: Color, val lens: Color, val ink: Color)

/** Neutral glass retains the selected dynamic accent; ink must work on both resting and raised glass. */
internal fun glassDockColors(surface: Color, accent: Color, preferredInk: Color): GlassDockColors {
    val dark = surface.luminance() < .35f
    var body = lerp(surface, accent, if (dark) .10f else .075f).copy(alpha = 1f)
    var lens = lerp(body, Color.White, if (dark) .085f else .045f)
    fun contrast(ink: Color, backing: Color) = (maxOf(ink.luminance(), backing.luminance()) + .05f) /
        (minOf(ink.luminance(), backing.luminance()) + .05f)
    fun minimum(ink: Color) = minOf(contrast(ink, body), contrast(ink, lens))
    val preferred = preferredInk.copy(alpha = 1f)
    val ink = if (minimum(preferred) >= 4.5f) preferred else listOf(Color.White, Color.Black).maxBy(::minimum)
    // A custom middle-gray surface can straddle the black/white contrast threshold.
    // Move that neutral body slightly, keeping its accent tint, rather than lowering text contrast.
    repeat(16) {
        if (minimum(ink) < 4.5f) {
            body = lerp(body, if (ink.luminance() > body.luminance()) Color.Black else Color.White, .035f)
            lens = lerp(body, Color.White, if (dark) .085f else .045f)
        }
    }
    return GlassDockColors(body, lens, ink)
}

/** Finite, bounded geometry shared by the body, sampled optics, highlight and shadow. */
internal data class OpticalLensGeometry(val left: Float, val top: Float, val right: Float, val bottom: Float,
    val radius: Float, val travel: Float, val press: Float, val shadowRadius: Float, val shadowDrop: Float) {
    val width get() = right - left
    val height get() = bottom - top
    val centerX get() = (left + right) / 2f
    companion object {
        fun calculate(width: Float, height: Float, density: Float, position: Float, selected: Int,
            press: Float, motion: Boolean, optical: Boolean = true): OpticalLensGeometry {
            val w = width.coerceAtLeast(1f); val h = height.coerceAtLeast(1f)
            val d = density.coerceAtLeast(.1f)
            // Position follows the finger even when decorative animation is disabled.
            // The permission only gates autonomous/optical deformation below.
            val p = (if (position.isFinite()) position else selected.toFloat()).coerceIn(0f, 2f)
            val travel = if (motion && optical) sin((p % 1f) * PI).toFloat().coerceIn(0f, 1f) else 0f
            val pressure = if (motion && press.isFinite() && optical) press.coerceIn(0f, 1f) else 0f
            val edge = min(3f * d, w * .02f)
            val cell = w / 3f
            val lensWidth = (cell - 2f * edge).coerceAtLeast(1f) * (1f + .10f * travel - .025f * pressure)
            val halfWidth = min(lensWidth / 2f, (w / 2f - edge).coerceAtLeast(.1f))
            val halfHeight = ((h - 4f * d).coerceAtLeast(1f) / 2f) * (1f - .045f * travel - .055f * pressure)
            val x = (cell * (p + .5f)).coerceIn(edge + halfWidth, w - edge - halfWidth)
            val radius = min(min(halfWidth, halfHeight), if (optical) halfHeight * .88f else 14f * d)
            return OpticalLensGeometry(x - halfWidth, h / 2f - halfHeight, x + halfWidth, h / 2f + halfHeight,
                radius, travel, pressure, (5.2f - 1.8f * pressure + travel) * d, (3.0f - pressure) * d)
        }
    }
}

internal data class RailPalette(val primary: Int, val secondary: Int, val tertiary: Int, val canvas: Int,
    val matte: Int, val selected: Int, val outline: Int, val shadow: Int, val highlight: Int)

/** Owns paints/shaders for a single size/palette. No resources scale with display area. */
private class RailPainter(private val width: Float, private val height: Float, private val density: Float,
    private val palette: RailPalette, private val optical: Boolean) {
    private val fill = AndroidPaint(AndroidPaint.ANTI_ALIAS_FLAG)
    private val edge = AndroidPaint(AndroidPaint.ANTI_ALIAS_FLAG).apply { style = AndroidPaint.Style.STROKE; strokeWidth = density }
    private val shadow = AndroidPaint(AndroidPaint.ANTI_ALIAS_FLAG)
    private val fallbackLens = android.graphics.LinearGradient(0f, 0f, 0f, height.coerceAtLeast(1f),
        intArrayOf(mix(palette.primary, palette.highlight, .085f), palette.primary, mix(palette.primary, palette.shadow, .10f)),
        floatArrayOf(0f, .5f, 1f), android.graphics.Shader.TileMode.CLAMP)
    private val rim = AndroidPaint(AndroidPaint.ANTI_ALIAS_FLAG).apply {
        style = AndroidPaint.Style.STROKE; strokeWidth = density * 1.25f
        shader = android.graphics.LinearGradient(0f, 0f, width.coerceAtLeast(1f), height.coerceAtLeast(1f),
            intArrayOf(alpha(palette.highlight, .72f), alpha(palette.highlight, .13f), alpha(palette.shadow, .25f)),
            floatArrayOf(0f, .40f, 1f), android.graphics.Shader.TileMode.CLAMP)
    }
    private var sampled = if (optical && Build.VERSION.SDK_INT >= 33)
        runCatching { OpticalRailShaders(width, height, density, palette) }.getOrNull() else null

    fun draw(canvas: AndroidCanvas, lens: OpticalLensGeometry) {
        val inset = if (optical) min(7f * density, height * .14f) else 0f
        val radius = if (optical) (height - inset * 2f) / 2f else min(18f * density, height / 2f)
        if (optical) {
            shadow.color = alpha(palette.shadow, .12f)
            shadow.setShadowLayer(4f * density, density * .7f, 2.5f * density, alpha(palette.shadow, .22f))
            canvas.drawRoundRect(0f, inset, width, height - inset, radius, radius, shadow)
        }
        fill.color = if (optical) palette.primary else palette.matte
        fill.shader = null
        canvas.drawRoundRect(0f, inset, width, height - inset, radius, radius, fill)
        val renderer = sampled
        if (renderer != null && Build.VERSION.SDK_INT >= 33 && canvas.isHardwareAccelerated) {
            try {
                renderer.drawRail(canvas)
                drawRailEdge(canvas, inset, radius)
                drawShadow(canvas, lens)
                renderer.drawLens(canvas, lens)
                return
            } catch (_: RuntimeException) { sampled = null } // OEM graphics fallback stays readable.
        }
        if (optical) drawShadow(canvas, lens)
        fill.color = if (optical) mix(palette.primary, palette.highlight, .07f) else palette.selected
        fill.shader = if (optical) fallbackLens else null
        canvas.drawRoundRect(lens.left, lens.top, lens.right, lens.bottom, lens.radius, lens.radius, fill)
        edge.color = if (optical) alpha(palette.highlight, .72f) else palette.outline
        edge.shader = if (optical) rim.shader else null
        canvas.drawRoundRect(lens.left + density / 2, lens.top + density / 2,
            lens.right - density / 2, lens.bottom - density / 2, lens.radius, lens.radius, edge)
        if (optical) drawRailEdge(canvas, inset, radius)
    }

    private fun drawRailEdge(canvas: AndroidCanvas, inset: Float, radius: Float) {
        val border = density * .65f
        canvas.drawRoundRect(border, inset + border, width - border, height - inset - border,
            (radius - border).coerceAtLeast(0f), (radius - border).coerceAtLeast(0f), rim)
    }

    private fun drawShadow(canvas: AndroidCanvas, lens: OpticalLensGeometry) {
        shadow.color = alpha(palette.shadow, .14f)
        shadow.setShadowLayer(lens.shadowRadius, density * .75f, lens.shadowDrop, alpha(palette.shadow, .30f))
        canvas.drawRoundRect(lens.left, lens.top, lens.right, lens.bottom, lens.radius, lens.radius, shadow)
    }

    private fun alpha(color: Int, value: Float) = (color and 0x00ffffff) or ((value * 255).toInt() shl 24)
    private fun mix(a: Int, b: Int, weight: Float): Int = Color(
        android.graphics.Color.red(a) / 255f * (1 - weight) + android.graphics.Color.red(b) / 255f * weight,
        android.graphics.Color.green(a) / 255f * (1 - weight) + android.graphics.Color.green(b) / 255f * weight,
        android.graphics.Color.blue(a) / 255f * (1 - weight) + android.graphics.Color.blue(b) / 255f * weight).toArgb()
}

/** The child shader is the exact environment drawn on the rail, sampled at displaced coordinates. */
@RequiresApi(33)
internal class OpticalRailShaders(private val width: Float, private val height: Float,
    private val density: Float, palette: RailPalette) {
    private val inset = min(7f * density, height * .14f)
    private val rail = RuntimeShader(RAIL_PROGRAM).apply {
        setFloatUniform("bounds", 0f, inset, width, height - inset)
        setColorUniform("baseColor", palette.primary)
        setColorUniform("secondColor", palette.secondary)
        setColorUniform("thirdColor", palette.tertiary)
        setColorUniform("lightColor", palette.highlight)
    }
    private val lens = RuntimeShader(LENS_PROGRAM).apply {
        setInputShader("environment", rail)
        setFloatUniform("density", density)
        setColorUniform("lightColor", palette.highlight)
        setColorUniform("shadeColor", palette.shadow)
    }
    private val railPaint = AndroidPaint(AndroidPaint.ANTI_ALIAS_FLAG).apply { shader = rail }
    private val lensPaint = AndroidPaint(AndroidPaint.ANTI_ALIAS_FLAG).apply { shader = lens }

    fun drawRail(canvas: AndroidCanvas) {
        val radius = (height - inset * 2) / 2
        canvas.drawRoundRect(0f, inset, width, height - inset, radius, radius, railPaint)
    }

    fun drawLens(canvas: AndroidCanvas, shape: OpticalLensGeometry, refractionScale: Float = 1f) {
        lens.setFloatUniform("bounds", shape.left, shape.top, shape.right, shape.bottom)
        lens.setFloatUniform("radius", shape.radius)
        lens.setFloatUniform("pressure", shape.press)
        lens.setFloatUniform("travel", shape.travel)
        lens.setFloatUniform("refraction", refractionScale.coerceIn(0f, 1f))
        canvas.drawRect(shape.left - 1f, shape.top - 1f, shape.right + 1f, shape.bottom + 1f, lensPaint)
    }

    companion object {
        internal const val RAIL_PROGRAM = """
            uniform float4 bounds;
            layout(color) uniform half4 baseColor;
            layout(color) uniform half4 secondColor;
            layout(color) uniform half4 thirdColor;
            layout(color) uniform half4 lightColor;
            half4 main(float2 xy) {
                float2 extent = max(bounds.zw - bounds.xy, float2(1.0));
                float2 uv = (xy - bounds.xy) / extent;
                float ribbonDistance = (uv.y - 0.30 - 0.17 * sin(uv.x * 5.4)) / 0.16;
                float lineDistance = (uv.y - 0.73 - 0.12 * sin(uv.x * 7.0)) / 0.018;
                float ribbon = exp(-ribbonDistance * ribbonDistance);
                float filament = exp(-lineDistance * lineDistance);
                half3 color = mix(baseColor.rgb, secondColor.rgb, half(ribbon * 0.09));
                color = mix(color, thirdColor.rgb, half(filament * 0.22));
                color = mix(color, lightColor.rgb, half(clamp(1.0 - uv.y, 0.0, 1.0) * 0.055));
                // drawRail clips the painted capsule. The larger lens samples this
                // continuous field beyond it, without dark canvas-shaped cutouts.
                return half4(color, 1.0);
            }
        """
        internal const val LENS_PROGRAM = """
            uniform shader environment;
            uniform float4 bounds;
            uniform float radius;
            uniform float density;
            uniform float pressure;
            uniform float travel;
            uniform float refraction;
            layout(color) uniform half4 lightColor;
            layout(color) uniform half4 shadeColor;
            half4 main(float2 xy) {
                float2 center = (bounds.xy + bounds.zw) * 0.5;
                float2 halfSize = max((bounds.zw - bounds.xy) * 0.5, float2(0.5));
                float2 p = xy - center;
                float2 q = abs(p) - halfSize + radius;
                float2 outside = max(q, float2(0.0));
                float distance = length(outside) + min(max(q.x, q.y), 0.0) - radius;
                float2 normal = length(outside) > 0.001 ? normalize(outside) * sign(p)
                    : (q.x > q.y ? float2(sign(p.x), 0.0) : float2(0.0, sign(p.y)));
                float rimWidth = max(3.0 * density, min(8.0 * density, halfSize.y * 0.28));
                float edge = 1.0 - smoothstep(0.0, rimWidth, -distance);
                float thickness = (1.0 - pressure * 0.18 + travel * 0.08);
                float2 sampleAt = center + p * (1.0 - 0.035 * (1.0 - edge) * refraction)
                    - normal * rimWidth * 0.56 * edge * edge * thickness * refraction;
                float2 split = normal * density * 0.7 * edge * edge * thickness * refraction;
                half3 transmitted = half3(environment.eval(sampleAt + split).r,
                    environment.eval(sampleAt).g, environment.eval(sampleAt - split).b);
                float lit = max(dot(normal, normalize(float2(-0.7, -1.0))), 0.0);
                float underside = max(dot(normal, normalize(float2(0.4, 1.0))), 0.0);
                float rimDistance = (-distance - density * 0.75) / max(density * 0.65, 0.5);
                float rim = exp(-rimDistance * rimDistance);
                half3 color = mix(transmitted, lightColor.rgb, half(0.025 + edge * lit * 0.12));
                color = mix(color, shadeColor.rgb, half(edge * underside * 0.17 * thickness));
                color = mix(color, lightColor.rgb, half(rim * (0.28 + lit * 0.54 + pressure * 0.08)));
                float2 glare = (p + halfSize * float2(0.68, 0.82)) / max(halfSize * float2(0.42, 0.36), float2(1.0));
                float glint = exp(-dot(glare, glare)) * edge;
                color = mix(color, lightColor.rgb, half(glint * 0.22));
                float coverage = 1.0 - smoothstep(-0.8, 0.8, distance);
                return half4(color * half(coverage), half(coverage));
            }
        """
    }
}

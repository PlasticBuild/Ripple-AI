package com.plasticbuild.ripple.ui.theme

import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.Path
import android.graphics.RadialGradient
import android.graphics.Shader
import androidx.compose.foundation.layout.Box
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.drawWithCache
import androidx.compose.ui.graphics.drawscope.drawIntoCanvas
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.graphics.nativeCanvas
import androidx.compose.ui.graphics.toArgb
import androidx.compose.ui.semantics.clearAndSetSemantics
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import com.plasticbuild.ripple.LocalInterfaceAnimations
import com.plasticbuild.ripple.LocalInterfaceTheme
import com.plasticbuild.ripple.ThemeStyle
import kotlin.math.PI
import kotlin.math.cos
import kotlin.math.max
import kotlin.math.sin

/**
 * Place once behind a visible screen's content. No wallpaper capture, bitmap blur,
 * worker, network or model work. The phase is read only in drawing, so its bounded
 * clock does not recompose chat messages or settings. Pass active=false for an
 * inactive pager page even if its host Activity is resumed.
 */
@Composable
fun InterfaceBackground(modifier: Modifier = Modifier, active: Boolean = true) {
    val style = LocalInterfaceTheme.current
    if (style == ThemeStyle.STUDIO) return
    val pattern = InterfaceBackgroundPattern.forStyle(style)
    val permission = LocalInterfaceAnimations.current && active && pattern.animated
    val colors = MaterialTheme.colorScheme
    val phase = remember { mutableFloatStateOf(0f) }
    val backdrop = modifier.clearAndSetSemantics { }.backgroundMotion(permission, style, pattern.periodMillis, phase)
    Box(backdrop.drawWithCache {
        val painter = InterfaceBackgroundPainter(size.width, size.height, density, style,
            colors.primary.toArgb(), colors.secondary.toArgb(), colors.tertiary.toArgb())
        onDrawBehind {
            drawIntoCanvas { painter.draw(it.nativeCanvas, phase.floatValue) }
        }
    })
}

/** Record only the moving backdrop on each tick. Default layer properties need
 * no offscreen bitmap. Losing focus removes the effect and the layer together. */
@Composable
internal fun Modifier.backgroundMotion(enabled: Boolean, style: ThemeStyle, periodMillis: Long,
    phase: MutableFloatState): Modifier {
    if (!enabled || periodMillis <= 0L) return this
    val running = remember(style, periodMillis) { mutableStateOf(true) }
    LaunchedEffect(style, periodMillis) {
        runInterfaceMotion(true, periodMillis, initialPhase = phase.floatValue,
            frame = { withFrameNanos { it } }, pause = { delay(INTERFACE_FRAME_DELAY_MS) }) { phase.floatValue = it }
        running.value = false
    }
    return if (running.value) graphicsLayer { } else this
}

/** A bounded 30 Hz draw clock, aligned to display frames; never recomposes screen contents. */
internal const val INTERFACE_FRAME_DELAY_MS = 33L

internal enum class InterfaceBackgroundPattern(val periodMillis: Long, val animated: Boolean = true) {
    SOFT_RIPPLES(60_000L), LIGHT_CAUSTICS(65_000L), MATTE_CONTOURS(90_000L),
    GRAPHITE_RULES(36_000L), PAPER_WASH(48_000L), STILL(0L, false);
    companion object {
        fun forStyle(style: ThemeStyle) = when (style) {
            ThemeStyle.CLASSIC -> SOFT_RIPPLES
            ThemeStyle.PRISMATIC -> LIGHT_CAUSTICS
            ThemeStyle.MINERAL -> MATTE_CONTOURS
            ThemeStyle.GRAPHITE -> GRAPHITE_RULES
            ThemeStyle.PAPER -> PAPER_WASH
            ThemeStyle.STUDIO -> STILL
        }
    }
}

/** Injectable frame source makes cancellation and zero-work disabled behavior testable. */
internal suspend fun runInterfaceMotion(enabled: Boolean, periodMillis: Long, initialPhase: Float = 0f,
    frame: suspend () -> Long, pause: suspend () -> Unit, update: (Float) -> Unit) {
    if (!enabled) return
    var previous = frame()
    var phase = initialPhase.takeIf { it.isFinite() }?.coerceIn(0f, 1f) ?: 0f
    // Decorative motion is an entrance effect. Hold its last frame until this
    // surface becomes active again. No idle timer or frame subscriber remains.
    var elapsed = 0f
    val cruise = 4_000f
    val coast = 2_000f
    while (currentCoroutineContext().isActive && elapsed < cruise + coast) {
        pause()
        val now = frame()
        // Stalled frame delivery must not produce a jump or a catch-up burst.
        val deltaMillis = ((now - previous).coerceAtLeast(0L) / 1_000_000f).coerceAtMost(150f)
        previous = now
        val end = (elapsed + deltaMillis).coerceAtMost(cruise + coast)
        // Integrate a linear slowdown so 60 Hz and 120 Hz panels settle alike.
        val from = (elapsed - cruise).coerceAtLeast(0f)
        val to = (end - cruise).coerceAtLeast(0f)
        val advance = end - elapsed - (to * to - from * from) / (2f * coast)
        elapsed = end
        phase = (phase + advance / periodMillis.coerceAtLeast(1_000L)) % 1f
        update(phase)
    }
}

/** Cached small vector objects; storage is independent of screen resolution. */
internal class InterfaceBackgroundPainter(
    private val width: Float, private val height: Float, private val density: Float,
    private val style: ThemeStyle, primary: Int, secondary: Int, tertiary: Int
) {
    private val radius = max(width, height).coerceAtLeast(1f) * .62f
    private val colors = intArrayOf(primary, secondary, tertiary)
    private val haze = Array(3) { i -> Paint(Paint.ANTI_ALIAS_FLAG).apply {
        shader = RadialGradient(0f, 0f, radius,
            intArrayOf(alpha(colors[i], .085f), alpha(colors[i], .038f), alpha(colors[i], 0f)),
            floatArrayOf(0f, .45f, 1f), Shader.TileMode.CLAMP)
    } }
    private val ripple = Array(2) { i -> Paint(Paint.ANTI_ALIAS_FLAG).apply {
        shader = RadialGradient(0f, 0f, radius,
            intArrayOf(alpha(colors[i], 0f), alpha(colors[i], .015f), alpha(colors[i], if (i == 0) .10f else .052f), alpha(colors[i], 0f)),
            floatArrayOf(0f, .42f, .68f, 1f), Shader.TileMode.CLAMP)
    } }
    private val diffuseWidths = floatArrayOf(18f,9f,3f)
    private val diffuseStrengths = floatArrayOf(.016f,.025f,.035f)
    private val contours = Array(3) { i -> Array(3) { layer -> Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = alpha(colors[i],diffuseStrengths[layer])
        style = Paint.Style.STROKE;strokeWidth=density*diffuseWidths[layer]
    } } }
    private val path = Path()

    fun draw(canvas: Canvas, phase: Float) {
        if (width <= 0f || height <= 0f) return
        val p = (phase % 1f) * (2 * PI).toFloat()
        when (style) {
            ThemeStyle.CLASSIC -> {
                glow(canvas, width * (.17f + .05f * sin(p)), height * (.22f + .04f * cos(p)), 1f, 1f, haze[0])
                glow(canvas, width * (.85f + .04f * cos(p)), height * (.77f + .04f * sin(p)), .8f, 1f, haze[1])
                // One soft concentric pulse expands every 15 seconds. It fades to
                // zero before wrapping; ChatRippleBackground owns no Classic
                // layer or clock. Cached radial paint supplies its diffuse rim.
                val cycle = ((phase * 4f) % 1f).coerceIn(0f, 1f)
                val scale = .15f + 1.15f * cycle
                ripple[0].alpha = (255f * sin(cycle * PI).toFloat()).toInt().coerceIn(0, 255)
                glow(canvas, width * .5f, height * .5f, scale, scale, ripple[0])
            }
            ThemeStyle.PRISMATIC -> {
                // Slow overlapping light fields suggest caustics; they do not sample/refraction-warp content.
                glow(canvas, width * (.16f + .14f * sin(p)), height * (.25f + .06f * cos(p)), .74f, .42f, haze[0])
                glow(canvas, width * (.87f + .08f * cos(p)), height * (.50f + .12f * sin(p)), .42f, .92f, haze[2])
                glow(canvas, width * (.50f + .35f * sin(p)), height * (.68f + .08f * cos(p)), 1.1f, .28f, ripple[1])
            }
            ThemeStyle.MINERAL -> {
                glow(canvas, width * .82f, height * .62f, .80f, 1.20f, haze[1])
                glow(canvas, width * (.50f + .30f * sin(p)), height * .52f, 1.0f, .58f, ripple[1])
                for (i in 0..2) {
                    val y = height * (.28f + i * .23f) + sin(p + i) * height * .025f
                    val bend = cos(p + i * 1.8f) * height * .055f
                    path.reset()
                    path.moveTo(-width * .08f, y)
                    path.cubicTo(width * .24f, y - height * .11f + bend,
                        width * .69f, y + height * .12f - bend, width * 1.08f, y + height * .035f)
                    contours[i].forEach { canvas.drawPath(path,it) }
                }
            }
            ThemeStyle.GRAPHITE -> {
                // Orthogonal light fields and ruled parallax keep the instrument
                // geometry; content, control fills and structural keylines stay still.
                glow(canvas, width * (.50f + .32f * sin(p)), height * .48f, .30f, 1.2f, haze[0])
                glow(canvas, width * .56f, height * (.50f + .28f * cos(p)), 1.1f, .25f, haze[1])
                for (i in 1..3) {
                    val y = height * (i / 4f + .025f * sin(p + i * .7f))
                    canvas.drawLine(width * .06f, y, width * .94f, y, contours[1][2])
                }
            }
            ThemeStyle.PAPER -> {
                // Broad, overlapping washes drift like light over layered paper;
                // there is no moving text, page curl, edge sweep or extra clock.
                glow(canvas, width * (.65f + .30f * sin(p)), height * (.30f + .20f * cos(p)), .85f, 1.1f, haze[1])
                glow(canvas, width * (.30f + .24f * cos(p)), height * (.65f + .22f * sin(p)), 1.1f, .72f, haze[0])
            }
            ThemeStyle.STUDIO -> Unit
        }
    }

    private fun glow(canvas: Canvas, x: Float, y: Float, scaleX: Float, scaleY: Float, paint: Paint) {
        val save = canvas.save()
        canvas.translate(x, y)
        canvas.scale(scaleX, scaleY)
        canvas.drawCircle(0f, 0f, radius, paint)
        canvas.restoreToCount(save)
    }

    private fun alpha(color: Int, opacity: Float) = (color and 0xffffff) or ((opacity * 255).toInt() shl 24)
}

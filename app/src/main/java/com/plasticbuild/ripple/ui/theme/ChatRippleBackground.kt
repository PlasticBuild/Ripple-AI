package com.plasticbuild.ripple.ui.theme

import androidx.compose.foundation.layout.Box
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.drawWithCache
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.semantics.clearAndSetSemantics
import kotlinx.coroutines.delay
import com.plasticbuild.ripple.LocalInterfaceAnimations
import com.plasticbuild.ripple.LocalInterfaceTheme
import com.plasticbuild.ripple.ThemeStyle
import kotlin.math.PI
import kotlin.math.cos
import kotlin.math.sin

/** A draw-only 30 Hz clock: message layout and scroll position are unaffected. */
@Composable
fun ChatRippleBackground(modifier: Modifier = Modifier, active: Boolean) {
    val style = LocalInterfaceTheme.current
    // Classic, Graphite and Paper each have their complete moving backdrop in
    // InterfaceBackground. Do not create an extra drawing layer or clock.
    if (style == ThemeStyle.CLASSIC || style == ThemeStyle.GRAPHITE || style == ThemeStyle.PAPER || style == ThemeStyle.STUDIO) return
    val allowed = active && LocalInterfaceAnimations.current
    val phase = remember { mutableFloatStateOf(0f) }
    val colors = MaterialTheme.colorScheme
    LaunchedEffect(allowed, style) {
        val period = when (style) {
            ThemeStyle.CLASSIC, ThemeStyle.GRAPHITE, ThemeStyle.PAPER, ThemeStyle.STUDIO -> 16_000L
            ThemeStyle.PRISMATIC -> 24_000L
            ThemeStyle.MINERAL -> 40_000L
        }
        runInterfaceMotion(allowed, period, phase.floatValue,
            frame = { withFrameNanos { it } }, pause = { delay(INTERFACE_FRAME_DELAY_MS) }) { phase.floatValue = it }
    }
    Box(modifier.clearAndSetSemantics { }.drawWithCache {
        val wash = Brush.radialGradient(listOf(colors.primary.copy(alpha = .10f), colors.tertiary.copy(alpha = .035f),
            colors.primary.copy(alpha = 0f)), radius = size.maxDimension * .8f)
        // Wide, very faint layers diffuse each rim; the center never becomes a
        // hard opaque hairline. These cached vector strokes need no blur bitmap.
        val strokes = listOf(Stroke(18f*density),Stroke(10f*density),Stroke(4f*density),Stroke(1.2f*density))
        val strengths = floatArrayOf(.018f,.025f,.035f,.045f)
        val contour = Path()
        onDrawBehind {
            val angle = phase.floatValue * (2 * PI).toFloat()
            val center = Offset(size.width * (.5f + .12f * sin(angle)), size.height * (.47f + .08f * cos(angle)))
            drawCircle(wash, radius = size.maxDimension * .8f, center = center)
            when (style) {
            ThemeStyle.CLASSIC -> repeat(5) { index ->
                val progress = (phase.floatValue + index / 5f) % 1f
                val width = size.width * (.30f + 1.7f * progress)
                val height = size.height * (.12f + .74f * progress)
                val opacity = sin(progress * PI).toFloat()
                val color=if(index%2==0)colors.primary else colors.tertiary
                val topLeft=Offset(center.x-width/2f,center.y-height/2f)
                val bounds=Size(width,height)
                strokes.forEachIndexed { layer,stroke ->
                    drawOval(color.copy(alpha=opacity*strengths[layer]),topLeft=topLeft,size=bounds,style=stroke)
                }
            }
            ThemeStyle.PRISMATIC -> repeat(3) { index ->
                // Passing ribbons of light give glass a directional movement.
                val shift = sin(angle + index * 2.1f) * size.width * .18f
                val x = size.width * (.12f + index * .36f) + shift
                contour.reset()
                contour.moveTo(x - size.width * .4f, -size.height * .1f)
                contour.cubicTo(x + size.width * .55f, size.height * .25f,
                    x - size.width * .45f, size.height * .72f, x + size.width * .4f, size.height * 1.1f)
                val color = if (index % 2 == 0) colors.secondary else colors.tertiary
                strokes.forEachIndexed { layer, stroke ->
                    drawPath(contour, color.copy(alpha = strengths[layer] * .85f), style = stroke)
                }
            }
            ThemeStyle.MINERAL -> repeat(4) { index ->
                // Matte contours breathe in place rather than radiating rings.
                val y = size.height * (.18f + index * .22f)
                val bend = sin(angle + index * .9f) * size.height * .045f
                contour.reset()
                contour.moveTo(-size.width * .1f, y + bend)
                contour.cubicTo(size.width * .25f, y - size.height * .08f - bend,
                    size.width * .72f, y + size.height * .10f + bend, size.width * 1.1f, y - bend)
                strokes.forEachIndexed { layer, stroke ->
                    drawPath(contour, colors.secondary.copy(alpha = strengths[layer] * .65f), style = stroke)
                }
            }
            ThemeStyle.GRAPHITE, ThemeStyle.PAPER, ThemeStyle.STUDIO -> Unit
            }
        }
    })
}

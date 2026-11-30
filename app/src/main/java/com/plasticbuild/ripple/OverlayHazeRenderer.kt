package com.plasticbuild.ripple

import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.ComposeShader
import android.graphics.LinearGradient
import android.graphics.Matrix
import android.graphics.Paint
import android.graphics.PorterDuff
import android.graphics.RadialGradient
import android.graphics.RectF
import android.graphics.Shader
import kotlin.math.PI
import kotlin.math.sin

/** Small cached vector material: no screenshot sampling, bitmap, blur or offscreen layer. */
internal class OverlayHazeRenderer(primary: Int, secondary: Int, tertiary: Int, private val density: Float,
    edgeIntensity: Int = 100, rippleIntensity: Int = 100, @Suppress("UNUSED_PARAMETER") edgeBreathing: Boolean = true) {
    constructor(context: Context) : this(OverlayHazePreferences.palette(context), context.resources.displayMetrics.density,
        OverlayHazePreferences.edgeIntensity(context), OverlayHazePreferences.rippleIntensity(context),
        OverlayHazePreferences.edgeBreathing(context))
    private constructor(palette: OverlayHazePalette, density: Float, edgeIntensity: Int, rippleIntensity: Int,
        edgeBreathing: Boolean) : this(palette.primary, palette.secondary, palette.tertiary, density,
            edgeIntensity, rippleIntensity, edgeBreathing)

    private val edgeStrength = edgeIntensity.coerceIn(0, 200) / 100f
    private val rippleStrength = rippleIntensity.coerceIn(0, 200) / 100f

    private val colors = intArrayOf(primary, secondary, tertiary, secondary)
    private val bands = Array(4) { RectF() }
    private val paints = Array(4) { Paint(Paint.ANTI_ALIAS_FLAG) }
    private val edgeShaders = arrayOfNulls<Shader>(4)
    private val gatedShaders = arrayOfNulls<Shader>(4)
    private val radialMatrix = Matrix()
    private val reveal = RadialGradient(0f, 0f, 1f, intArrayOf(Color.BLACK, Color.BLACK, Color.TRANSPARENT),
        floatArrayOf(0f, 1f - OverlayHazeGeometry.REVEAL_FEATHER, 1f), Shader.TileMode.CLAMP)
    private val ripple = RadialGradient(0f, 0f, 1f,
        intArrayOf(alpha(primary, 0f), alpha(secondary, 0f), alpha(primary, .13f * rippleStrength),
            alpha(tertiary, .06f * rippleStrength), alpha(tertiary, 0f)),
        floatArrayOf(0f, .64f, .82f, .93f, 1f), Shader.TileMode.CLAMP)
    private val ripplePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { shader = ripple }
    private var width = 0f
    private var height = 0f

    fun resize(width: Float, height: Float) {
        val w = width.takeIf { it.isFinite() && it > 0f } ?: 0f
        val h = height.takeIf { it.isFinite() && it > 0f } ?: 0f
        if (w == this.width && h == this.height) return
        this.width = w; this.height = h
        val depth = minOf(OverlayHazeGeometry.edgeDepth(w, h, density), 3f * density)
        if (depth <= 0f) return
        bands[0].set(0f, 0f, w, depth)
        bands[1].set(w - depth, 0f, w, h)
        bands[2].set(0f, h - depth, w, h)
        bands[3].set(0f, 0f, depth, h)
        val starts = floatArrayOf(0f, 0f, w, 0f, 0f, h, 0f, 0f)
        val ends = floatArrayOf(0f, depth, w - depth, 0f, 0f, h - depth, depth, 0f)
        val alongEnds = floatArrayOf(w, 0f, 0f, h, w, 0f, 0f, h)
        // A narrow, stationary outline replaces the travelling perimeter sweep.
        // Its colors and intensity remain linked to the saved appearance choices.
        for (i in bands.indices) {
            val fade = LinearGradient(starts[i * 2], starts[i * 2 + 1], ends[i * 2], ends[i * 2 + 1],
                intArrayOf(alpha(Color.BLACK, .26f * edgeStrength), alpha(Color.BLACK, .12f * edgeStrength), Color.TRANSPARENT),
                floatArrayOf(0f, .35f, 1f), Shader.TileMode.CLAMP)
            val sweep = LinearGradient(0f, 0f, alongEnds[i * 2], alongEnds[i * 2 + 1],
                intArrayOf(colors[i], colors[(i + 1) % colors.size], colors[(i + 2) % colors.size]),
                null, Shader.TileMode.CLAMP)
            edgeShaders[i] = ComposeShader(sweep, fade, PorterDuff.Mode.DST_IN)
            gatedShaders[i] = ComposeShader(edgeShaders[i]!!, reveal, PorterDuff.Mode.DST_IN)
        }
    }

    /** Same coordinates/progress produce the same material in native and Compose callers. */
    @Suppress("UNUSED_PARAMETER")
    fun draw(canvas: Canvas, revealProgress: Float = 1f, showRipple: Boolean = false, idlePhase: Float = 0f,
        showEdges: Boolean = true, breathPhase: Float = 0f, alphaScale: Float = 1f) {
        if (width <= 0f || height <= 0f || !showEdges && !showRipple) return
        val p = revealProgress.takeIf { it.isFinite() }?.coerceIn(0f, 1f) ?: 1f
        if (p <= 0f) return
        val radius = OverlayHazeGeometry.radius(width, height, p)
        radialMatrix.setScale(radius, radius)
        radialMatrix.postTranslate(width * .5f, height * .5f)
        reveal.setLocalMatrix(radialMatrix)
        ripple.setLocalMatrix(radialMatrix)
        val edgeAlpha = alphaScale.takeIf { it.isFinite() }?.coerceIn(0f, 1f) ?: 1f
        if (showEdges && edgeStrength > 0f) for (i in bands.indices) {
            paints[i].shader = if (p < 1f) gatedShaders[i] else edgeShaders[i]
            paints[i].alpha = (255f * .85f * edgeAlpha).toInt()
            canvas.drawRect(bands[i], paints[i])
        }
        if (showRipple && rippleStrength > 0f && p < 1f) {
            ripplePaint.alpha = (255f * sin(p * PI).toFloat() * edgeAlpha).toInt().coerceIn(0, 255)
            canvas.drawCircle(width * .5f, height * .5f, radius, ripplePaint)
        }
    }

    private fun alpha(color: Int, opacity: Float) = (color and 0xffffff) or ((opacity.coerceIn(0f, 1f) * 255).toInt() shl 24)
}

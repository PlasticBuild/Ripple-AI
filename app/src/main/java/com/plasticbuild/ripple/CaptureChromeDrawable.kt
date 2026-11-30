package com.plasticbuild.ripple

import android.content.Context
import android.graphics.Canvas
import android.graphics.ColorFilter
import android.graphics.LinearGradient
import android.graphics.Paint
import android.graphics.Path
import android.graphics.PixelFormat
import android.graphics.RadialGradient
import android.graphics.Rect
import android.graphics.RectF
import android.graphics.Shader
import android.graphics.drawable.Drawable
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.toArgb
import com.plasticbuild.ripple.ui.theme.InterfaceProminence
import com.plasticbuild.ripple.ui.theme.interfaceMaterialPalette
import com.plasticbuild.ripple.ui.theme.rippleColorScheme

/** The held preview and interactive capture use the same cached control material.
 * Movement belongs to the parent; it must never replace the material's own alpha.
 * This renders local colors/paths only and never samples the captured screen.
 */
internal class CaptureChromeDrawable(context: Context, requestedRadius: Float) : Drawable() {
    private val style = InterfaceTheme.current(context)
    private val density = context.resources.displayMetrics.density
    private val radius = ThemeSupport.cornerRadius(context, requestedRadius)
    private val frame = RectF()
    private val inner = RectF()
    private val clip = Path()
    private val waveClip = Path()
    private val body = Paint(Paint.ANTI_ALIAS_FLAG)
    private val baseRim = Paint(Paint.ANTI_ALIAS_FLAG).apply { this.style = Paint.Style.STROKE }
    private val rim = Paint(Paint.ANTI_ALIAS_FLAG).apply { this.style = Paint.Style.STROKE }
    private val underside = Paint(Paint.ANTI_ALIAS_FLAG).apply { this.style = Paint.Style.STROKE }
    private val fringe = Paint(Paint.ANTI_ALIAS_FLAG).apply { this.style = Paint.Style.STROKE }
    private val glint = Paint(Paint.ANTI_ALIAS_FLAG).apply { this.style = Paint.Style.STROKE }
    private val innerRim = Paint(Paint.ANTI_ALIAS_FLAG).apply { this.style = Paint.Style.STROKE }
    private val palette = rippleColorScheme(context).let { colors ->
        interfaceMaterialPalette(style, InterfaceProminence.CONTROL, false,
            Color(ThemeSupport.copyGlass(context)).copy(alpha = 1f), colors.primary,
            colors.secondary, colors.tertiary, Color(ThemeSupport.glassOutline(context)), ThemeSupport.isDark(context))
    }
    // Capture/assistant chrome floats over another app, even with AMOLED or a
    // matte app theme. Keep that screen visible from the very first paint.
    private val dark = ThemeSupport.isDark(context)
    private val fillColors = intArrayOf(
        Color(ThemeSupport.glassTop(context)).copy(alpha = if (dark) .30f else .34f).toArgb(),
        Color(ThemeSupport.copyGlass(context)).copy(alpha = if (dark) .22f else .26f).toArgb(),
        Color(ThemeSupport.glassBottom(context)).copy(alpha = if (dark) .26f else .30f).toArgb())
    private val outline = if (style == ThemeStyle.CLASSIC) ThemeSupport.glassOutline(context) else palette.outline.toArgb()
    private val baseOutline = (outline and 0xffffff) or (android.graphics.Color.alpha(outline).coerceIn(48, 96) shl 24)
    private var opacity = 255

    override fun onBoundsChange(bounds: Rect) {
        frame.set(bounds)
        clip.reset(); clip.addRoundRect(frame, radius, radius, Path.Direction.CW)
        val x = frame.right.coerceAtLeast(frame.left + 1f)
        val y = frame.bottom.coerceAtLeast(frame.top + 1f)
        body.shader = LinearGradient(frame.left, frame.top, x, y, fillColors, null, Shader.TileMode.CLAMP)
        val edge = 1.25f * density
        // A quiet, always-visible outline keeps the control recognizable before
        // the expanding wave reaches its decorative prismatic reflections.
        baseRim.strokeWidth = density
        baseRim.color = baseOutline
        rim.strokeWidth = if (style == ThemeStyle.CLASSIC) density else edge * 2f
        if (style == ThemeStyle.PRISMATIC) {
            rim.shader = LinearGradient(frame.left, frame.top, x, y,
                intArrayOf(palette.highlight.toArgb(), palette.highlight.copy(alpha = palette.highlight.alpha * .55f).toArgb(),
                    palette.outline.copy(alpha = .30f).toArgb(), palette.shade.toArgb()),
                floatArrayOf(0f, .35f, .6f, 1f), Shader.TileMode.CLAMP)
            underside.shader = LinearGradient(frame.left, frame.top, frame.left, y,
                intArrayOf(0, 0, palette.shade.copy(alpha = palette.shade.alpha * .45f).toArgb()),
                floatArrayOf(0f, .68f, 1f), Shader.TileMode.CLAMP)
            underside.strokeWidth = minOf(4f * density, frame.height() * .06f)
            fringe.shader = LinearGradient(frame.left, frame.top, x, y,
                intArrayOf(0, palette.secondaryRim.toArgb(), 0, 0, palette.tertiaryRim.toArgb(), 0),
                floatArrayOf(0f, .12f, .26f, .73f, .87f, 1f), Shader.TileMode.CLAMP)
            fringe.strokeWidth = edge * .85f
            glint.shader = RadialGradient(frame.left + frame.width() * .07f, frame.top + frame.height() * .03f,
                minOf(frame.width() * .52f, frame.height() * 1.6f).coerceAtLeast(1f),
                intArrayOf(palette.highlight.toArgb(), palette.highlight.copy(alpha = palette.highlight.alpha * .22f).toArgb(), 0),
                null, Shader.TileMode.CLAMP)
            glint.strokeWidth = edge * 2.1f
            innerRim.shader = LinearGradient(frame.left, frame.top, frame.left, y,
                intArrayOf(palette.highlight.copy(alpha = palette.highlight.alpha * .10f).toArgb(), 0,
                    palette.shade.copy(alpha = palette.shade.alpha * .22f).toArgb()),
                floatArrayOf(0f, .4f, 1f), Shader.TileMode.CLAMP)
            innerRim.strokeWidth = .65f * density
        } else rim.color = outline
        inner.set(frame); inner.inset(1.75f * density, 1.75f * density)
    }

    override fun draw(canvas: Canvas) = draw(canvas, 0f, 0f, Float.POSITIVE_INFINITY)

    /** The screen-centred wave is supplied in this drawable's local coordinates.
     * Only decorative reflections are clipped; the body and base affordance stay visible.
     * Infinity is normal chrome (no ripple, reduced motion, or a finished entrance).
     */
    fun draw(canvas: Canvas, waveCenterX: Float, waveCenterY: Float, waveRadius: Float) {
        if (frame.isEmpty || opacity == 0) return
        val save = canvas.save()
        canvas.clipPath(clip)
        body.alpha = opacity
        canvas.drawRoundRect(frame, radius, radius, body)
        if (style == ThemeStyle.PRISMATIC) {
            baseRim.alpha = android.graphics.Color.alpha(baseOutline) * opacity / 255
            canvas.drawRoundRect(frame, radius, radius, baseRim)
            val decorations = canvas.save()
            if (waveRadius.isFinite()) {
                waveClip.rewind()
                if (waveRadius > 0f && waveCenterX.isFinite() && waveCenterY.isFinite())
                    waveClip.addCircle(waveCenterX, waveCenterY, waveRadius, Path.Direction.CW)
                canvas.clipPath(waveClip)
            }
            underside.alpha = opacity; rim.alpha = opacity; fringe.alpha = opacity
            glint.alpha = opacity; innerRim.alpha = opacity
            canvas.drawRoundRect(frame, radius, radius, underside)
            canvas.drawRoundRect(frame, radius, radius, rim)
            canvas.drawRoundRect(frame, radius, radius, fringe)
            canvas.drawRoundRect(frame, radius, radius, glint)
            if (inner.width() > 0 && inner.height() > 0) canvas.drawRoundRect(inner,
                (radius - 1.75f * density).coerceAtLeast(0f), (radius - 1.75f * density).coerceAtLeast(0f), innerRim)
            canvas.restoreToCount(decorations)
        } else {
            // Preserve the outline's intrinsic alpha when applying drawable alpha.
            rim.alpha = android.graphics.Color.alpha(outline) * opacity / 255
            canvas.drawRoundRect(frame, radius, radius, rim)
        }
        canvas.restoreToCount(save)
    }

    override fun setAlpha(alpha: Int) { opacity = alpha.coerceIn(0, 255); invalidateSelf() }
    override fun getAlpha() = opacity
    override fun setColorFilter(filter: ColorFilter?) {
        body.colorFilter = filter; baseRim.colorFilter = filter; rim.colorFilter = filter; underside.colorFilter = filter
        fringe.colorFilter = filter; glint.colorFilter = filter; innerRim.colorFilter = filter
        invalidateSelf()
    }
    @Suppress("DEPRECATION") override fun getOpacity() = PixelFormat.TRANSLUCENT
}

package com.plasticbuild.ripple

import android.content.Context
import android.view.WindowManager
import com.plasticbuild.ripple.data.OverlaySegment
import kotlin.math.roundToInt

/** One projection is shared by the live window and its dimension controls. */
internal object ActivationGeometry {
    const val MIN_HEIGHT_DP = 10f
    const val MAX_HEIGHT_DP = 100f
    const val DEFAULT_HEIGHT_DP = 40f
    fun project(segment: OverlaySegment, width: Int, height: Int, density: Float): OverlaySegment {
        val w = width.coerceAtLeast(1)
        val h = height.coerceAtLeast(1)
        val rw = segment.ruleReferenceWidth.takeIf { it > 0 } ?: w
        val rh = segment.ruleReferenceHeight.takeIf { it > 0 } ?: h
        val sx = w.toFloat() / rw
        val sy = h.toFloat() / rh
        val projectedWidth = (segment.width * sx).roundToInt().coerceIn(1, w)
        val fixedHeight = segment.heightDp.isFinite() && segment.heightDp > 0f
        val heightDp = (if (fixedHeight) segment.heightDp else segment.height * sy / safeDensity(density))
            .coerceIn(MIN_HEIGHT_DP, MAX_HEIGHT_DP)
        val projectedHeight = (heightDp * safeDensity(density)).roundToInt().coerceIn(1, h)
        // A bottom-aligned dp target must remain at the bottom when its height
        // stays fixed while the display's available height changes.
        val projectedY = if (segment.yOffset + segment.height == rh) h - projectedHeight else if (fixedHeight) {
            val travel = (rh - segment.height).coerceAtLeast(0)
            if (travel == 0) 0 else (segment.yOffset.toFloat() / travel * (h - projectedHeight)).roundToInt()
        } else (segment.yOffset * sy).roundToInt()
        return segment.copy(width = projectedWidth, height = projectedHeight,
            xOffset = (segment.xOffset * sx).roundToInt().coerceIn(0, w - projectedWidth),
            yOffset = projectedY.coerceIn(0, h - projectedHeight))
    }

    fun rebase(segment: OverlaySegment, width: Int, height: Int, density: Float): OverlaySegment {
        val projected = project(segment, width, height, density)
        return projected.copy(ruleReferenceWidth = width.coerceAtLeast(1), ruleReferenceHeight = height.coerceAtLeast(1),
            heightDp = (segment.heightDp.takeIf { it.isFinite() && it > 0f }
                ?: (projected.height / safeDensity(density))).coerceIn(MIN_HEIGHT_DP, MAX_HEIGHT_DP))
    }

    fun withHeight(segment: OverlaySegment, dp: Float, width: Int, height: Int, density: Float): OverlaySegment {
        val base = rebase(segment, width, height, density)
        val configuredDp = dp.takeIf { it.isFinite() }?.coerceIn(MIN_HEIGHT_DP, MAX_HEIGHT_DP)
            ?: base.heightDp
        val pixels = (configuredDp * safeDensity(density)).roundToInt().coerceIn(1, height.coerceAtLeast(1))
        val bottomAligned = base.yOffset + base.height == height
        return base.copy(height = pixels, heightDp = configuredDp,
            yOffset = if (bottomAligned) height - pixels else base.yOffset.coerceAtMost(height - pixels))
    }

    fun apply(context: Context, params: WindowManager.LayoutParams, segment: OverlaySegment) {
        val metrics = ActivationDisplays.currentMetrics(context)
        val projected = project(segment, metrics.widthPixels, metrics.heightPixels, metrics.density)
        params.width = projected.width; params.height = projected.height
        params.x = projected.xOffset; params.y = projected.yOffset
        OverlayRules.fit(context, params, metrics.widthPixels, metrics.heightPixels)
    }

    private fun safeDensity(value: Float) = value.takeIf { it.isFinite() && it > 0f } ?: 1f
}

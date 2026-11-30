package com.plasticbuild.ripple

import kotlin.math.hypot
import kotlin.math.min
import kotlin.math.cos
import kotlin.math.PI

/** Pure geometry shared by the held native capture and the Compose layer. */
internal object OverlayHazeGeometry {
    const val MIN_DURATION_MS = 100
    const val MAX_DURATION_MS = 5_000
    const val DEFAULT_DURATION_MS = 600
    const val REVEAL_FEATHER = .12f
    const val BREATH_DURATION_MS = 4_200L
    const val MIN_BREATH_DURATION_MS = 1_000
    const val MAX_BREATH_DURATION_MS = 20_000
    const val DEFAULT_BREATH_DURATION_MS = 4_200

    /** Starts at full strength for a seamless capture handover; never flashes or goes dark. */
    fun breathingStrength(phase: Float): Float =
        if (phase.isFinite()) .86f + .14f * cos((phase % 1f) * (2 * PI).toFloat()) else 1f

    /** Continuous around the viewport, including the angle wrap and corners. */
    fun spatialBreathingStrength(position: Float, phase: Float): Float =
        if (position.isFinite() && phase.isFinite())
            .84f + .16f * cos((position - phase) * (2 * PI).toFloat()) else 1f

    fun breathingDuration(value: Int) = value.coerceIn(MIN_BREATH_DURATION_MS, MAX_BREATH_DURATION_MS)
    fun duration(value: Int) = value.coerceIn(MIN_DURATION_MS, MAX_DURATION_MS)

    fun radius(width: Float, height: Float, progress: Float): Float {
        if (!width.isFinite() || !height.isFinite() || width <= 0f || height <= 0f) return 0f
        val p = progress.takeIf { it.isFinite() }?.coerceIn(0f, 1f) ?: 1f
        return hypot(width * .5f, height * .5f) * p
    }

    fun edgeDepth(width: Float, height: Float, density: Float): Float {
        if (!width.isFinite() || !height.isFinite() || width <= 0f || height <= 0f) return 0f
        val d = density.takeIf { it.isFinite() && it > 0f } ?: 1f
        return min(36f * d, min(width, height) * .12f)
    }

    /** Zero outside the expanding circle; corners are reached after side centres. */
    fun revealAt(x: Float, y: Float, width: Float, height: Float, progress: Float): Float {
        val r = radius(width, height, progress)
        if (r <= 0f || !x.isFinite() || !y.isFinite()) return 0f
        if (progress >= 1f || !progress.isFinite()) return 1f
        val distance = hypot(x - width * .5f, y - height * .5f)
        return ((r - distance) / (r * REVEAL_FEATHER)).coerceIn(0f, 1f)
    }
}

/** The capture owner supplies one monotonic timestamp through preview handover/rotation. */
internal data class CaptureEffectSession(val startUptimeMillis: Long) {
    fun progress(nowUptimeMillis: Long, durationMillis: Int): Float {
        // Bad or future extras must not create a delayed/replayed entrance.
        if (startUptimeMillis <= 0L || nowUptimeMillis < startUptimeMillis) return 1f
        val elapsed = (nowUptimeMillis - startUptimeMillis).coerceAtMost(60_000L)
        return (elapsed.toFloat() / OverlayHazeGeometry.duration(durationMillis)).coerceIn(0f, 1f)
    }
}

/** Render configuration is independent of whether the owner can run a clock yet. */
internal object OverlayHazeMotionPolicy {
    fun entranceAllowed(enabled: Boolean, systemAnimations: Boolean, powerSave: Boolean, composeScale: Float) =
        enabled && systemAnimations && !powerSave && composeScale > 0f

    fun clockAllowed(entranceAllowed: Boolean, lifecycleMotionAllowed: Boolean, active: Boolean) =
        entranceAllowed && lifecycleMotionAllowed && active
}

package com.plasticbuild.ripple

/** Bounded compositor radius. Zero leaves a window's existing treatment intact. */
internal object BackdropBlurPolicy {
    const val MAX_RADIUS_PX = 144
    @JvmStatic fun radiusPx(amountDp: Int, density: Float, inheritedPx: Int = 0): Int {
        if (!density.isFinite() || density <= 0f) return inheritedPx.coerceIn(0, MAX_RADIUS_PX)
        return (inheritedPx + (amountDp.coerceIn(0, 32) * density).toInt()).coerceIn(0, MAX_RADIUS_PX)
    }

    /** App-owned RenderEffect replay is independent of Android's cross-window blur switch.
     * Its caller must still clip to the panel and draw foreground ink afterwards. There is
     * no capture copy, continuous clock or extra screenshot request for Battery Saver.
     */
    @JvmStatic fun captureRadiusPx(amountDp: Int, density: Float, active: Boolean, sdkInt: Int): Int =
        if (active && sdkInt >= 31) radiusPx(amountDp, density) else 0

    /** Cross-window surfaces still obey the platform's availability and Battery Saver gates. */
    @JvmStatic fun windowRadiusPx(amountDp: Int, density: Float, active: Boolean,
        crossWindowEnabled: Boolean, powerSave: Boolean, sdkInt: Int): Int =
        if (active && sdkInt >= 31 && crossWindowEnabled && !powerSave) radiusPx(amountDp, density) else 0
}

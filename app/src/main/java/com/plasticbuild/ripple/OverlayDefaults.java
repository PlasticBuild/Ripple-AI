package com.plasticbuild.ripple;

/** Initial activation area in full-display coordinates; saved overlays keep their own geometry. */
final class OverlayDefaults {
    private OverlayDefaults() {}

    static int[] bottomCenter(int screenWidth, int screenHeight, float density) {
        int displayWidth = Math.max(1, screenWidth);
        int displayHeight = Math.max(1, screenHeight);
        float scale = Float.isFinite(density) && density > 0 ? density : 1f;
        int width = Math.max(1, Math.min(displayWidth, Math.round(128 * scale)));
        int height = Math.max(1, Math.min(displayHeight, Math.round(40 * scale)));
        return new int[] { width, height, (displayWidth - width) / 2, displayHeight - height };
    }
}

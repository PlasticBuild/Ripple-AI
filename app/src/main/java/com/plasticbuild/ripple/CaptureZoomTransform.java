package com.plasticbuild.ripple;

/** One borrowed image, no pixels/caches. All coordinates remain in original image space. */
public final class CaptureZoomTransform {
    public static final float MIN_ZOOM = 1f, MAX_ZOOM = 5f;
    private final int imageWidth, imageHeight;
    private float width, height, zoom = 1f, panX, panY;

    public CaptureZoomTransform(int imageWidth, int imageHeight) {
        if (imageWidth <= 0 || imageHeight <= 0) throw new IllegalArgumentException("Invalid capture size");
        this.imageWidth = imageWidth; this.imageHeight = imageHeight;
        width = imageWidth; height = imageHeight;
    }
    private static boolean finite(float value) { return !Float.isNaN(value) && !Float.isInfinite(value); }
    private static float clamp(float value, float lower, float upper) { return Math.max(lower, Math.min(upper, value)); }
    public float getZoom() { return zoom; }
    public float getScale() { return Math.min(width / imageWidth, height / imageHeight) * zoom; }
    public float getLeft() { return (width - imageWidth * getScale()) / 2f + panX; }
    public float getTop() { return (height - imageHeight * getScale()) / 2f + panY; }
    public float getRight() { return getLeft() + imageWidth * getScale(); }
    public float getBottom() { return getTop() + imageHeight * getScale(); }
    /** Transform the whole centered-fit Compose layer around its top-left origin. */
    public float getLayerTranslationX() { return (width - width * zoom) / 2f + panX; }
    public float getLayerTranslationY() { return (height - height * zoom) / 2f + panY; }
    public float viewX(float imageX) { return getLeft() + imageX * getScale(); }
    public float viewY(float imageY) { return getTop() + imageY * getScale(); }
    public float imageX(float viewX) { return (viewX - getLeft()) / getScale(); }
    public float imageY(float viewY) { return (viewY - getTop()) / getScale(); }
    private void clampPan() {
        float x = Math.max(0f, (imageWidth * getScale() - width) / 2f);
        float y = Math.max(0f, (imageHeight * getScale() - height) / 2f);
        panX = clamp(panX, -x, x); panY = clamp(panY, -y, y);
    }
    /** Preserve the viewed image center across an inset/orientation change, then bound it. */
    public boolean resize(float newWidth, float newHeight) {
        if (!finite(newWidth) || !finite(newHeight) || newWidth <= 0 || newHeight <= 0) return false;
        if (width == newWidth && height == newHeight) return false;
        float centerX = imageX(width / 2f), centerY = imageY(height / 2f);
        width = newWidth; height = newHeight;
        panX = (imageWidth / 2f - centerX) * getScale();
        panY = (imageHeight / 2f - centerY) * getScale();
        clampPan(); return true;
    }
    /** Keep the previous centroid's image point under the new centroid, without rotation. */
    public boolean gesture(float previousX, float previousY, float currentX, float currentY, float factor) {
        if (!finite(previousX) || !finite(previousY) || !finite(currentX) || !finite(currentY) ||
            !finite(factor) || factor <= 0f) return false;
        float anchorX = imageX(previousX), anchorY = imageY(previousY);
        float oldZoom = zoom, oldPanX = panX, oldPanY = panY;
        zoom = clamp(zoom * Math.min(factor, MAX_ZOOM / MIN_ZOOM), MIN_ZOOM, MAX_ZOOM);
        panX = currentX - anchorX * getScale() - (width - imageWidth * getScale()) / 2f;
        panY = currentY - anchorY * getScale() - (height - imageHeight * getScale()) / 2f;
        clampPan(); return oldZoom != zoom || oldPanX != panX || oldPanY != panY;
    }
    public void reset() { zoom = 1f; panX = panY = 0f; }
}

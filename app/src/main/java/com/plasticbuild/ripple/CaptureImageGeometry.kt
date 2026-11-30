package com.plasticbuild.ripple

/** Shared centered-fit transform for the frozen image, drawing and OCR hit targets. */
internal class CaptureImageGeometry(imageWidth: Int, imageHeight: Int, viewportWidth: Float, viewportHeight: Float) {
    init { require(imageWidth > 0 && imageHeight > 0 && viewportWidth > 0 && viewportHeight > 0) }
    val scale = minOf(viewportWidth / imageWidth, viewportHeight / imageHeight)
    val left = (viewportWidth - imageWidth * scale) / 2f
    val top = (viewportHeight - imageHeight * scale) / 2f
    private val width = imageWidth
    private val height = imageHeight
    fun imageX(x: Float) = ((x - left) / scale).toInt().coerceIn(0, width)
    fun imageY(y: Float) = ((y - top) / scale).toInt().coerceIn(0, height)
    fun viewX(x: Int) = left + x * scale
    fun viewY(y: Int) = top + y * scale
}

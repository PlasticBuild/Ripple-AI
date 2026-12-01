package com.plasticbuild.ripple

import android.graphics.Bitmap
import android.graphics.Rect

/** Immutable image-pixel bounds owned by one frozen capture, independent of search/chat UI state. */
internal data class CaptureSaveRegion private constructor(val left: Int, val top: Int, val right: Int, val bottom: Int) {
    init { require(left >= 0 && top >= 0 && right > left && bottom > top) }
    fun rectangle() = Rect(left, top, right, bottom)

    /** A selected area must never fall back to the original image on invalid bounds or crop failure. */
    fun crop(source: Bitmap): Bitmap {
        require(!source.isRecycled && right <= source.width && bottom <= source.height) { "The selected capture area is no longer available." }
        return Bitmap.createBitmap(source, left, top, right - left, bottom - top)
    }

    companion object {
        fun from(rectangle: Rect, imageWidth: Int, imageHeight: Int): CaptureSaveRegion {
            require(imageWidth > 0 && imageHeight > 0 && rectangle.left >= 0 && rectangle.top >= 0 &&
                rectangle.right <= imageWidth && rectangle.bottom <= imageHeight &&
                rectangle.left < rectangle.right && rectangle.top < rectangle.bottom) { "Select an area inside the captured screen." }
            return CaptureSaveRegion(rectangle.left, rectangle.top, rectangle.right, rectangle.bottom)
        }
    }
}

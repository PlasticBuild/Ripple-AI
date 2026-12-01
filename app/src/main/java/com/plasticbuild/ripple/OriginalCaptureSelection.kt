package com.plasticbuild.ripple

import kotlinx.coroutines.ensureActive
import kotlin.coroutines.coroutineContext

/** Immutable original-image geometry. Display zoom and model crop coordinates never enter here. */
internal data class OriginalCaptureArea(val left: Int, val top: Int, val right: Int, val bottom: Int) {
    fun requireInside(width: Int, height: Int) {
        require(width > 0 && height > 0 && left >= 0 && top >= 0 &&
            left < right && right <= width && top < bottom && bottom <= height)
    }
}

/** Joins the capture owner's existing OCR cache. This class cannot recognize or crop an image. */
internal class OriginalCaptureSelection<Owner : Any, Read>(
    private val owner: Owner,
    private val width: Int,
    private val height: Int,
    private val isCurrent: () -> Boolean,
    private val awaitOriginal: suspend () -> Read,
    private val dimensions: (Read) -> Pair<Int, Int>,
) {
    private suspend fun checkOwner(expected: Owner) {
        coroutineContext.ensureActive()
        check(expected === owner && isCurrent()) { "Capture owner changed" }
    }

    suspend fun read(expected: Owner): Read {
        checkOwner(expected)
        val value = awaitOriginal()
        checkOwner(expected)
        check(dimensions(value) == (width to height)) { "OCR is not from the original capture" }
        return value
    }

    suspend fun <Selected> select(expected: Owner, area: OriginalCaptureArea,
        route: (Read, OriginalCaptureArea) -> Selected): Selected {
        area.requireInside(width, height)
        val value = read(expected)
        checkOwner(expected)
        val selected = route(value, area)
        checkOwner(expected)
        return selected
    }
}

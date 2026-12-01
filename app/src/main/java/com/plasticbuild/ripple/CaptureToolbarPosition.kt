package com.plasticbuild.ripple

import android.graphics.Bitmap
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import java.io.Closeable
import java.util.WeakHashMap

/** Presentation only: shared by tools for one capture, never a saved preference. */
class CaptureToolbarPosition private constructor(initiallyAtTop: Boolean = false, private val groupName: String = "toolbar") {
    var atTop by mutableStateOf(initiallyAtTop)
        private set
    private val observers = LinkedHashSet<Runnable>()

    fun toggle() = dock(!atTop)

    /** A swipe chooses an edge; repeating the same direction is a no-op. */
    fun dock(top: Boolean) {
        if (atTop == top) return
        atTop = top
        observers.toList().forEach(Runnable::run)
    }

    fun observe(observer: Runnable): Closeable {
        observers.add(observer)
        observer.run()
        return Closeable { observers.remove(observer) }
    }

    val moveLabel: String get() = if (atTop) "Move $groupName to bottom" else "Move $groupName to top"

    companion object {
        // Values contain neither a bitmap nor a Context; completed captures can be collected.
        private val captures = WeakHashMap<Bitmap, CaptureToolbarPosition>()
        private val headers = WeakHashMap<Bitmap, CaptureToolbarPosition>()
        @JvmStatic @Synchronized fun forCapture(capture: Bitmap?): CaptureToolbarPosition =
            if (capture == null) CaptureToolbarPosition()
            else captures.getOrPut(capture) { CaptureToolbarPosition() }

        /** Close, Ghost, Share and Find keep their own edge across tools for this capture. */
        @JvmStatic @Synchronized fun forHeader(capture: Bitmap?): CaptureToolbarPosition =
            if (capture == null) CaptureToolbarPosition(true, "controls")
            else headers.getOrPut(capture) { CaptureToolbarPosition(true, "controls") }
    }
}

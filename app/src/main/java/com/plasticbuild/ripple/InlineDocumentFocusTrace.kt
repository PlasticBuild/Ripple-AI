package com.plasticbuild.ripple

import android.graphics.Rect as AndroidRect
import android.util.Log
import android.view.View
import android.view.ViewTreeObserver
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.layout.LayoutCoordinates
import androidx.compose.ui.layout.boundsInWindow
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import java.util.concurrent.atomic.AtomicInteger
import kotlin.math.roundToInt

/** Temporary debug-only metadata observer. It never changes focus, input, layout or scrolling. */
internal class InlineDocumentFocusTrace private constructor() {
    private enum class Event { ATTACH, FOCUS, VIEWPORT, RECT_VISIBLE, RECT_CLIPPED, RECT_UNPLACED, RELEASE }
    private enum class Owner { NONE, EDITOR, OTHER }
    private val id = nextId.incrementAndGet()
    private var view: View? = null
    private var observer: ViewTreeObserver? = null
    private var visible = "none"
    private var full = "none"
    private var count = 0
    private var capped = false
    private val previous = mutableMapOf<Event, String>()
    private val focusListener = ViewTreeObserver.OnGlobalFocusChangeListener { old, new ->
        observe { record(Event.FOCUS, owner(old), owner(new)) }
    }
    private val attachListener = object : View.OnAttachStateChangeListener {
        override fun onViewAttachedToWindow(view: View) = observe { listen(view) }
        override fun onViewDetachedFromWindow(view: View) = observe { unlisten() }
    }

    fun attach(view: View) = observe {
        if (this.view === view) return@observe
        check(this.view == null)
        this.view = view
        view.addOnAttachStateChangeListener(attachListener)
        if (view.isAttachedToWindow) listen(view)
        record(Event.ATTACH)
    }

    fun release(view: View) {
        // Removal is not conditional on log budget or debug output succeeding.
        if (this.view !== view) return
        observe { record(Event.RELEASE) }
        unlisten()
        observe { view.removeOnAttachStateChangeListener(attachListener) }
        this.view = null
        previous.clear()
    }

    fun viewport(visible: Rect, full: Rect) = observe {
        this.visible = rect(visible)
        this.full = rect(full)
        record(Event.VIEWPORT)
    }

    fun position(coordinates: LayoutCoordinates) = observe {
        if (coordinates.isAttached) viewport(coordinates.boundsInWindow(clipBounds = true),
            coordinates.boundsInWindow(clipBounds = false))
    }

    fun rectangle(fullyVisible: Boolean) = observe {
        record(if (fullyVisible) Event.RECT_VISIBLE else Event.RECT_CLIPPED)
    }

    fun unplacedRectangle() = observe { record(Event.RECT_UNPLACED) }

    private fun listen(view: View) {
        val current = view.viewTreeObserver
        if (observer === current) return
        unlisten()
        current.addOnGlobalFocusChangeListener(focusListener)
        observer = current
    }

    private fun unlisten() {
        val old = observer
        observer = null
        observe { old?.takeIf { it.isAlive }?.removeOnGlobalFocusChangeListener(focusListener) }
    }

    private fun owner(target: View?): Owner {
        if (target == null) return Owner.NONE
        val owned = view ?: return Owner.OTHER
        var current: View? = target
        while (current != null) {
            if (current === owned) return Owner.EDITOR
            current = current.parent as? View
        }
        return Owner.OTHER
    }

    private fun record(event: Event, old: Owner = Owner.NONE, new: Owner = owner(view?.findFocus())) {
        val owned = view ?: return
        val origin = IntArray(2)
        owned.getLocationInWindow(origin)
        val nativeVisible = AndroidRect()
        val nativeShown = owned.getGlobalVisibleRect(nativeVisible)
        val insets = ViewCompat.getRootWindowInsets(owned)
        val ime = insets?.isVisible(WindowInsetsCompat.Type.ime())
        val imeBottom = insets?.getInsets(WindowInsetsCompat.Type.ime())?.bottom ?: -1
        // All fields are fixed enums, booleans or bounded pixel geometry. No view toString,
        // text, class names, URL, file name, request owner or job capability enters the log.
        val value = "old=${old.name} new=${new.name} focused=${owned.hasFocus()} " +
            "native=${bounded(origin[0])},${bounded(origin[1])},${bounded(owned.width)},${bounded(owned.height)} " +
            "shown=$nativeShown nativeVisible=${bounded(nativeVisible.left)},${bounded(nativeVisible.top)},${bounded(nativeVisible.right)},${bounded(nativeVisible.bottom)} " +
            "visible=$visible full=$full ime=${ime ?: "unknown"} imeBottom=${bounded(imeBottom)}"
        if (previous[event] == value) return
        previous[event] = value
        if (event != Event.RELEASE && count >= 62) {
            if (!capped) { capped = true; count++; Log.d(TAG, "view=$id event=CAP") }
            return
        }
        if (count >= 64) return
        count++
        Log.d(TAG, "view=$id event=${event.name} $value")
    }

    private inline fun observe(block: () -> Unit) {
        try { block() } catch (_: RuntimeException) { /* Diagnostics cannot interrupt the editor. */ }
    }

    private fun rect(value: Rect): String = listOf(value.left, value.top, value.right, value.bottom)
        .joinToString(",") { if (it.isFinite()) bounded(it.roundToInt()).toString() else "0" }
    private fun bounded(value: Int): Int = value.coerceIn(-100_000, 100_000)

    companion object {
        private const val TAG = "RipplePdfFocus"
        private val nextId = AtomicInteger()
        fun create(): InlineDocumentFocusTrace? = if (BuildConfig.DEBUG) InlineDocumentFocusTrace() else null
    }
}

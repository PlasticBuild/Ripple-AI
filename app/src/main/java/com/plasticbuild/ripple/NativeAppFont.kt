package com.plasticbuild.ripple

import android.content.Context
import android.graphics.Typeface
import android.os.Looper
import android.view.View
import android.view.ViewGroup
import android.view.ViewTreeObserver
import android.webkit.WebView
import android.widget.TextView
import androidx.annotation.MainThread
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.ui.platform.LocalView
import java.util.WeakHashMap
import org.mozilla.geckoview.GeckoView

/** The owner is window-root identity, so nested palettes share one native effect. */
private val LocalNativeAppFontRoot = staticCompositionLocalOf<View?> { null }

/** A separately rooted dialog/window can own its effect while a same-root theme inherits it. */
@Composable
fun WithNativeAppFont(font: AppFont, content: @Composable () -> Unit) {
    val root = LocalView.current.rootView
    if (LocalNativeAppFontRoot.current !== root) ApplyNativeAppFont(font)
    CompositionLocalProvider(LocalNativeAppFontRoot provides root, content = content)
}

/** App-owned Android text widgets; document/browser contents retain their own typography. */
@Composable
fun ApplyNativeAppFont(font: AppFont) {
    val root = LocalView.current.rootView
    val latestFont = rememberUpdatedState(font)
    val applier = remember(root) { NativeAppFontApplier(root.context.applicationContext) }
    DisposableEffect(root, applier) {
        var observer: ViewTreeObserver? = null
        val layout = ViewTreeObserver.OnGlobalLayoutListener { applier.apply(root, latestFont.value) }
        fun removeLayoutListener() {
            val previous = observer
            previous?.takeIf { it.isAlive }?.removeOnGlobalLayoutListener(layout)
            // Android can merge a floating observer into a new attached observer.
            root.viewTreeObserver.takeIf { it !== previous && it.isAlive }
                ?.removeOnGlobalLayoutListener(layout)
            observer = null
        }
        fun addLayoutListener() {
            removeLayoutListener()
            observer = root.viewTreeObserver.also { it.addOnGlobalLayoutListener(layout) }
            applier.apply(root, latestFont.value)
        }
        val attachment = object : View.OnAttachStateChangeListener {
            override fun onViewAttachedToWindow(view: View) = addLayoutListener()
            override fun onViewDetachedFromWindow(view: View) = removeLayoutListener()
        }
        root.addOnAttachStateChangeListener(attachment)
        addLayoutListener()
        onDispose {
            root.removeOnAttachStateChangeListener(attachment)
            removeLayoutListener()
            applier.restore()
        }
    }
    SideEffect { applier.apply(root, font) }
}

/** Weak keys track views; values contain only immutable typefaces, never Activity or text. */
internal class NativeAppFontApplier(
    context: Context,
    private val resolve: ((AppFont, Int, Int) -> Typeface?)? = null,
    private val skipSubtree: (View) -> Boolean = { it is GeckoView || it is WebView },
) {
    private val appContext = context.applicationContext
    private class Original(val typeface: Typeface?, var applied: Typeface? = null)
    private val originals = WeakHashMap<TextView, Original>()
    private var applying = false

    @MainThread
    fun apply(root: View, font: AppFont) {
        check(Looper.myLooper() == Looper.getMainLooper())
        if (applying) return
        applying = true
        try {
            if (font == AppFont.SYSTEM) restoreTracked() else visit(root, font)
        } finally {
            applying = false
        }
    }

    private fun visit(view: View, font: AppFont) {
        if (skipSubtree(view)) return
        if (view is TextView) {
            val actual = view.typeface
            // An owner can restyle/recycle its native widget while this effect is active.
            // Keep that new original instead of restoring an obsolete captured face.
            val original = originals[view]?.takeIf { actual === it.applied }
                ?: Original(actual).also { originals[view] = it }
            val style = original.typeface?.style ?: Typeface.NORMAL
            val weight = original.typeface?.weight ?: if (style and Typeface.BOLD != 0) 700 else 400
            val resolver = resolve
            val target = if (resolver != null) resolver(font, style, weight)
                else font.nativeTypeface(appContext, style, weight)
            if (target == null) {
                if (actual === original.applied && actual !== original.typeface) view.typeface = original.typeface
                originals.remove(view)
            } else {
                // One-argument setter preserves fake-bold/skew, selection, Editable and focus.
                if (actual !== target) view.typeface = target
                original.applied = target
            }
        }
        if (view is ViewGroup) for (index in 0 until view.childCount) visit(view.getChildAt(index), font)
    }

    @MainThread
    fun restore() {
        check(Looper.myLooper() == Looper.getMainLooper())
        if (applying) return
        applying = true
        try { restoreTracked() } finally { applying = false }
    }

    private fun restoreTracked() {
        for ((view, original) in originals) {
            // A recycled widget may have moved into a document/browser-owned subtree.
            var ancestor: View? = view
            var excluded = false
            while (ancestor != null) {
                if (skipSubtree(ancestor)) { excluded = true; break }
                ancestor = ancestor.parent as? View
            }
            if (!excluded && view.typeface === original.applied && view.typeface !== original.typeface)
                view.typeface = original.typeface
        }
        originals.clear()
    }
}

/** Attach-scoped font ownership for app-native roots outside RippleTheme (for example Dialog panels). */
class NativeAppFontBinding private constructor(private val root: View) : AutoCloseable {
    private val applier = NativeAppFontApplier(root.context.applicationContext)
    private var closed = false
    private var observer: ViewTreeObserver? = null
    private val layout = ViewTreeObserver.OnGlobalLayoutListener {
        if (root.isAttachedToWindow) refresh()
    }
    private val attachment = object : View.OnAttachStateChangeListener {
        override fun onViewAttachedToWindow(view: View) = attach()
        override fun onViewDetachedFromWindow(view: View) {
            removeLayoutListener()
            applier.restore()
        }
    }
    private val appearance: AppearanceObserver

    init {
        check(Looper.myLooper() == Looper.getMainLooper())
        root.addOnAttachStateChangeListener(attachment)
        appearance = AppearanceObserver.observe(root) { if (!closed && root.isAttachedToWindow) refresh() }
        if (root.isAttachedToWindow) attach() else refresh() // Before the first native measurement.
    }

    private fun refresh() {
        if (!closed) applier.apply(root, AppearancePreferences.font(root.context))
    }

    private fun attach() {
        if (closed) return
        removeLayoutListener()
        observer = root.viewTreeObserver.also { it.addOnGlobalLayoutListener(layout) }
        refresh()
    }

    private fun removeLayoutListener() {
        val previous = observer
        previous?.takeIf { it.isAlive }?.removeOnGlobalLayoutListener(layout)
        root.viewTreeObserver.takeIf { it !== previous && it.isAlive }
            ?.removeOnGlobalLayoutListener(layout)
        observer = null
    }

    @MainThread
    override fun close() {
        check(Looper.myLooper() == Looper.getMainLooper())
        if (closed) return
        closed = true
        root.removeOnAttachStateChangeListener(attachment)
        removeLayoutListener()
        appearance.close() // Removes queued refresh and registered preference/configuration callbacks.
        applier.restore()
        if (root.getTag(R.id.ripple_native_app_font_binding) === this)
            root.setTag(R.id.ripple_native_app_font_binding, null)
    }

    companion object {
        /** One binding per exact app-owned root; no global View registry or Activity callback. */
        @JvmStatic @MainThread
        fun bind(root: View): NativeAppFontBinding {
            check(Looper.myLooper() == Looper.getMainLooper())
            val existing = root.getTag(R.id.ripple_native_app_font_binding)
            if (existing is NativeAppFontBinding && !existing.closed) return existing
            check(existing == null)
            return NativeAppFontBinding(root).also { root.setTag(R.id.ripple_native_app_font_binding, it) }
        }
    }
}

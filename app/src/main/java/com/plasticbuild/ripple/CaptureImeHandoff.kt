package com.plasticbuild.ripple

import android.os.Build
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.view.View
import android.view.ViewTreeObserver
import android.view.Window
import android.view.WindowManager
import androidx.core.view.ViewCompat
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsAnimationCompat
import androidx.core.view.WindowInsetsCompat
import java.io.Closeable

/**
 * One-shot keyboard handoff underneath the service's above-IME capture cover.
 * Install immediately after Activity.onCreate, before edge-to-edge/content.
 * onBlocked must close the capture before removing its cover; a timeout never
 * grants permission to expose controls over a visible or unobserved keyboard.
 */
internal class CaptureImeHandoff(
    private val window: Window,
    private val onReady: () -> Unit,
    private val onBlocked: () -> Unit,
) : Closeable {
    private val decor = window.decorView
    private val handler = Handler(Looper.getMainLooper())
    private val state = CaptureImeHandoffState()
    private var started = false
    private var closed = false
    private var observedTree: ViewTreeObserver? = null
    private var deadline: CaptureImeHandoffDeadline? = null

    private val timeout = object : Runnable {
        override fun run() {
            if (closed) return
            val remaining = deadline?.remainingMillis(SystemClock.uptimeMillis()) ?: return
            if (remaining > 0L) handler.postDelayed(this, remaining)
            else complete(state.onTimeout())
        }
    }
    private val draw = ViewTreeObserver.OnPreDrawListener {
        if (!closed) {
            val insets = ViewCompat.getRootWindowInsets(decor)
            val visible = insets?.isVisible(WindowInsetsCompat.Type.ime())
            if (visible != null) state.onInsets(visible)
            requestHideWhenReady()
            complete(state.onDraw(visible))
            // A second observation is needed even when the capture itself is
            // static and reduced motion means there is no continuing animator.
            if (!closed) ViewCompat.postInvalidateOnAnimation(decor)
        }
        true
    }
    private val attach = object : View.OnAttachStateChangeListener {
        override fun onViewAttachedToWindow(view: View) {
            if (closed) return
            observeDraws()
            ViewCompat.requestApplyInsets(view)
        }
        override fun onViewDetachedFromWindow(view: View) = Unit
    }
    private val animation = object : WindowInsetsAnimationCompat.Callback(
        WindowInsetsAnimationCompat.Callback.DISPATCH_MODE_CONTINUE_ON_SUBTREE,
    ) {
        override fun onPrepare(animation: WindowInsetsAnimationCompat) {
            if (!closed && (animation.typeMask and WindowInsetsCompat.Type.ime()) != 0)
                state.onAnimationPrepared(animation)
        }
        override fun onProgress(
            insets: WindowInsetsCompat,
            runningAnimations: MutableList<WindowInsetsAnimationCompat>,
        ): WindowInsetsCompat {
            if (!closed) state.onInsets(insets.isVisible(WindowInsetsCompat.Type.ime()))
            return insets
        }
        override fun onEnd(animation: WindowInsetsAnimationCompat) {
            if (closed || (animation.typeMask and WindowInsetsCompat.Type.ime()) == 0) return
            state.onAnimationEnded(animation)
            ViewCompat.requestApplyInsets(decor)
            ViewCompat.postInvalidateOnAnimation(decor)
        }
    }

    fun start() {
        check(Looper.myLooper() == Looper.getMainLooper())
        if (started || closed) return
        started = true
        deadline = CaptureImeHandoffDeadline(SystemClock.uptimeMillis())
        handler.postDelayed(timeout, CaptureImeHandoffDeadline.WINDOW_START_TIMEOUT_MS)
        // Android 10's compat IME insets need resize while observing the hide.
        // The native cover hides this temporary layout; ready restores NOTHING.
        val adjustment = if (Build.VERSION.SDK_INT == 29)
            WindowManager.LayoutParams.SOFT_INPUT_ADJUST_RESIZE
        else WindowManager.LayoutParams.SOFT_INPUT_ADJUST_NOTHING
        window.setSoftInputMode(adjustment or
            WindowManager.LayoutParams.SOFT_INPUT_STATE_UNCHANGED)
        ViewCompat.setWindowInsetsAnimationCallback(decor, animation)
        ViewCompat.setOnApplyWindowInsetsListener(decor) { view, insets ->
            if (!closed) {
                state.onInsets(insets.isVisible(WindowInsetsCompat.Type.ime()))
                requestHideWhenReady()
            }
            // Preserve DecorView's normal inset handling and child dispatch.
            ViewCompat.onApplyWindowInsets(view, insets)
        }
        decor.addOnAttachStateChangeListener(attach)
        observeDraws()
        state.onFocus(decor.hasWindowFocus())
        ViewCompat.requestApplyInsets(decor)
    }

    /** Forward Activity.onWindowFocusChanged; no focus or touch is injected. */
    fun onWindowFocusChanged(hasFocus: Boolean) {
        if (!started || closed) return
        state.onFocus(hasFocus)
        requestHideWhenReady()
        ViewCompat.postInvalidateOnAnimation(decor)
    }

    private fun requestHideWhenReady() {
        if (closed || !state.requestHideIfReady()) return
        // A slow first Activity layout/focus is not time spent hiding the IME.
        // Keep a separate startup bound, then allow the real hide and its final
        // draws to settle without uncovering a visible or unobserved keyboard.
        if (deadline?.startHide(SystemClock.uptimeMillis()) != true) {
            complete(state.onTimeout())
            return
        }
        handler.removeCallbacks(timeout)
        handler.postDelayed(timeout, CaptureImeHandoffDeadline.HIDE_SETTLE_TIMEOUT_MS)
        WindowCompat.getInsetsController(window, decor).hide(WindowInsetsCompat.Type.ime())
    }

    private fun observeDraws() {
        val tree = decor.viewTreeObserver
        if (observedTree === tree) return
        observedTree?.takeIf { it.isAlive }?.removeOnPreDrawListener(draw)
        observedTree = tree
        tree.addOnPreDrawListener(draw)
    }

    private fun complete(outcome: CaptureImeHandoffState.Outcome?) {
        if (closed || outcome == null) return
        close()
        if (outcome == CaptureImeHandoffState.Outcome.READY) {
            window.setSoftInputMode(WindowManager.LayoutParams.SOFT_INPUT_ADJUST_NOTHING or
                WindowManager.LayoutParams.SOFT_INPUT_STATE_ALWAYS_HIDDEN)
            onReady()
        } else onBlocked()
    }

    override fun close() {
        if (closed) return
        closed = true
        state.close()
        handler.removeCallbacks(timeout)
        observedTree?.takeIf { it.isAlive }?.removeOnPreDrawListener(draw)
        observedTree = null
        if (started) {
            decor.removeOnAttachStateChangeListener(attach)
            ViewCompat.setOnApplyWindowInsetsListener(decor, null)
            ViewCompat.setWindowInsetsAnimationCallback(decor, null)
        }
    }

}

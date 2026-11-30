package com.plasticbuild.ripple

import android.os.Handler
import android.os.Build
import android.os.SystemClock
import android.content.Context
import android.view.View
import android.view.WindowInsets
import android.view.WindowManager

/** A completed hold captures while the same activation window retains the physical touch.
 * In Android's mandatory navigation band a display-only preview opens immediately;
 * its Activity waits for release, so the navigation monitor can restore the source task.
 * No touch is injected or transferred to the source app.
 */
internal class ActivationCaptureGate(private val handler: Handler) {
    private var eligible = false
    private var waitForRelease = false
    private var pending: (() -> Unit)? = null
    private var scheduled: Runnable? = null
    private var heldThreshold: Runnable? = null
    private var holdStartedAt = 0L
    private var holdAllowed = false
    private var completedHoldClaimed = false
    private var completedHoldInNavigation = false
    private var releasedAt: Long? = null
    private var heldLaunch: (() -> Unit)? = null
    private var heldLaunchRegistered = false
    var onCapturedHoldCancelled: (() -> Unit)? = null
    var retainsTouch = false
        private set
    val capturedHoldValid get() = completedHoldClaimed
    val needsHeldPreview get() = completedHoldClaimed && completedHoldInNavigation && retainsTouch
    internal val holdDownUptimeMs get() = holdStartedAt

    fun down(inNavigationArea: Boolean) {
        cancel()
        eligible = true
        waitForRelease = inNavigationArea
        holdStartedAt = SystemClock.uptimeMillis()
        holdAllowed = true
    }

    /** Schedule from DOWN; Android's system hold setting must not postpone this threshold. */
    fun whenHoldReady(delayMs: Long = LONG_HOLD_MS, action: () -> Unit) {
        if (!eligible || !holdAllowed || heldThreshold != null) return
        val task = Runnable {
            heldThreshold = null
            if (eligible && holdAllowed) action()
        }
        heldThreshold = task
        val duration = OverlayLaunchDelay.normalize(delayMs.coerceIn(Int.MIN_VALUE.toLong(), Int.MAX_VALUE.toLong()).toInt())
        handler.postDelayed(task, (holdStartedAt + duration - SystemClock.uptimeMillis()).coerceAtLeast(0L))
    }

    /** Finger drift cancels only the hold; a configured swipe can still be recognized. */
    fun cancelHold() {
        holdAllowed = false
        heldThreshold?.let(handler::removeCallbacks)
        heldThreshold = null
    }

    fun capture(completedHold: Boolean = false, action: () -> Unit) {
        if (!eligible || (completedHold && !holdAllowed)) return
        // Claim before dispatch: duplicate callbacks or the eventual UP cannot
        // start a second capture, even if the action re-enters window updates.
        eligible = false
        if (completedHold) {
            completedHoldClaimed = true
            completedHoldInNavigation = waitForRelease
            // Keep the original touch owner. Merely retaining it is insufficient
            // if an Activity interrupts Android's active bottom-edge nav animation.
            retainsTouch = true
            action()
        } else if (waitForRelease) pending = action else action()
    }

    fun up() {
        eligible = false
        cancelHold()
        waitForRelease = false
        retainsTouch = false
        releasedAt = SystemClock.uptimeMillis()
        heldLaunch?.let { action -> heldLaunch = null; scheduleHeldLaunch(action) }
        val action = pending ?: return
        pending = null
        val task = Runnable { scheduled = null; action() }
        scheduled = task
        handler.postDelayed(task, NAVIGATION_SETTLE_MS)
    }

    fun cancel() {
        val notify = completedHoldClaimed
        cancelHold()
        eligible = false
        waitForRelease = false
        retainsTouch = false
        pending = null
        scheduled?.let(handler::removeCallbacks)
        scheduled = null
        completedHoldClaimed = false
        completedHoldInNavigation = false
        releasedAt = null
        heldLaunch = null
        heldLaunchRegistered = false
        if (notify) onCapturedHoldCancelled?.invoke()
    }

    fun touchCancelled() = cancel()

    /** Screenshot/preview are already ready; launch the Activity without interrupting nav. */
    fun afterHeldRelease(action: () -> Unit): Boolean {
        if (!completedHoldClaimed || heldLaunchRegistered) return false
        heldLaunchRegistered = true
        if (completedHoldInNavigation && retainsTouch) heldLaunch = action
        else scheduleHeldLaunch(action)
        return true
    }

    private fun scheduleHeldLaunch(action: () -> Unit) {
        val delay = if (completedHoldInNavigation)
            (NAVIGATION_SETTLE_MS - (SystemClock.uptimeMillis() - (releasedAt ?: SystemClock.uptimeMillis()))).coerceAtLeast(0L)
        else 0L
        if (delay == 0L) { if (completedHoldClaimed) action(); return }
        val task = Runnable { scheduled = null; if (completedHoldClaimed) action() }
        scheduled = task
        handler.postDelayed(task, delay)
    }

    companion object {
        internal const val NAVIGATION_SETTLE_MS = 350L
        internal const val LONG_HOLD_MS = 1_200L

        fun inNavigationArea(view: View, rawY: Float, screenHeight: Int): Boolean {
            val band = navigationBand(displayNavigationInset(view.context, screenHeight),
                overlayNavigationInset(view), view.resources.displayMetrics.density)
            return rawY >= screenHeight - band
        }

        private fun displayNavigationInset(context: Context, screenHeight: Int): Int? {
            // WindowMetrics belongs to the full display-bound accessibility
            // window context, unlike rootWindowInsets clipped to the tiny hit area.
            return if (Build.VERSION.SDK_INT >= 30) runCatching {
                context.getSystemService(WindowManager::class.java)?.maximumWindowMetrics?.let { metrics ->
                    if (metrics.bounds.height() != screenHeight) null else maxOf(
                        metrics.windowInsets.getInsets(WindowInsets.Type.mandatorySystemGestures()).bottom,
                        metrics.windowInsets.getInsetsIgnoringVisibility(WindowInsets.Type.navigationBars()).bottom)
                }
            }.getOrNull() else null
        }

        private fun overlayNavigationInset(view: View?): Int? {
            @Suppress("DEPRECATION")
            return view?.rootWindowInsets?.let {
                maxOf(it.mandatorySystemGestureInsets.bottom, it.systemWindowInsetBottom)
            }
        }

        internal fun navigationBand(displayBottom: Int?, overlayBottom: Int?, density: Float): Int =
            // A valid zero means navigation is elsewhere/absent, not missing data.
            displayBottom?.coerceAtLeast(0) ?: maxOf(overlayBottom ?: 0, (48f * density).toInt())
    }
}

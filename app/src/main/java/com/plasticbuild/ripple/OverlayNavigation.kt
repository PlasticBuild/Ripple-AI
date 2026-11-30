package com.plasticbuild.ripple

import android.app.Activity
import android.app.ActivityManager
import android.accessibilityservice.AccessibilityService
import android.content.Context
import android.content.Intent
import android.os.Build
import android.os.SystemClock
import android.view.accessibility.AccessibilityWindowInfo
import com.plasticbuild.ripple.OverlayActivity
import java.lang.ref.WeakReference

/** Keep capture in its own task; closing only removes CTS and never navigates the source app. */
internal object OverlayNavigation {
    internal const val EXTRA_VISIBLE_HOLD = "ripple_hold_preview_visible"
    var captureOpen = false
        private set
    var trackingVisibility = false
        private set
    private var quietUntil = 0L
    private var owner = WeakReference<Activity>(null)
    private var captureTaskId: Int? = null
    fun opened(activity: Activity? = null) {
        owner = WeakReference(activity)
        captureTaskId = activity?.taskId
        trackingVisibility = true
        captureOpen = true
    }
    fun resumed(activity: Activity) {
        if (owner.get() === activity) captureOpen = true
    }
    fun backgroundCapture() { owner.get()?.takeUnless { it.isFinishing }?.moveTaskToBack(true) }
    fun closed(activity: Activity? = null) {
        if (activity != null && owner.get() !== activity) return
        captureOpen = false
        trackingVisibility = false
        owner.clear()
        captureTaskId = null
        quietUntil = SystemClock.uptimeMillis() + 400L
    }
    fun blocksActivation() = captureOpen || SystemClock.uptimeMillis() < quietUntil

    /** Called on lifecycle/window transitions, never by a timer or a scroll/content event. */
    fun refreshVisibility(service: AccessibilityService): Boolean {
        if (!trackingVisibility) return false
        if (OverlayActivity.visible) return updateTaskVisibility(true)
        val task = captureTaskId?.let { id ->
            runCatching {
                service.getSystemService(ActivityManager::class.java)?.appTasks
                    ?.mapNotNull { runCatching { it.taskInfo }.getOrNull() }
                    ?.firstOrNull { it.taskId == id }
            }.getOrNull()
        }
        val activity = owner.get()
        // A removed task/dead Activity must not retain captureOpen indefinitely.
        // Held previews have no Activity yet and keep their independent owner.
        if (captureTaskId != null && task == null && (activity == null || activity.isFinishing || activity.isDestroyed)) {
            closed()
            return true
        }
        // Visibility includes activities placed above CTS in its task: Translate, the
        // document picker, and browser-owned Custom Tabs. Home leaves that task intact.
        if (Build.VERSION.SDK_INT >= 32 && task != null) return updateTaskVisibility(task.isVisible)
        val packageName = task?.topActivity?.packageName ?: owner.get()?.packageName ?: return false
        return updateTaskVisibility(legacyWindowVisibility(packageName, runCatching { service.windows }.getOrDefault(emptyList())))
    }

    internal fun updateTaskVisibility(visible: Boolean?): Boolean {
        if (!trackingVisibility || visible == null || captureOpen == visible) return false
        captureOpen = visible
        // Do not let the gesture that left CTS immediately activate another capture.
        if (!visible) quietUntil = SystemClock.uptimeMillis() + 400L
        return true
    }

    internal fun legacyWindowVisibility(topPackage: String, windows: List<AccessibilityWindowInfo>): Boolean? {
        var sawApplication = false
        for (window in windows) {
            if (window.type != AccessibilityWindowInfo.TYPE_APPLICATION) continue
            val root = runCatching { window.root }.getOrNull() ?: continue
            val windowPackage = try { root.packageName?.toString() } finally {
                @Suppress("DEPRECATION")
                root.recycle()
            }
            if (windowPackage == topPackage) return true
            if (!windowPackage.isNullOrBlank()) sawApplication = true
        }
        // Missing roots happen briefly during transitions; don't expose activation
        // through a CTS child merely because the accessibility snapshot isn't ready.
        return if (sawApplication) false else null
    }
    fun intent(context: Context, searchMode: Boolean? = null, trigger: String? = null) =
        Intent(context, OverlayActivity::class.java).apply {
            // Capturing the screen must not tell the source app the user has left it.
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_NO_ANIMATION or Intent.FLAG_ACTIVITY_EXCLUDE_FROM_RECENTS or Intent.FLAG_ACTIVITY_NO_USER_ACTION)
            searchMode?.let { putExtra("EXTRA_SEARCH_MODE_OVERRIDE", it) }
            trigger?.let { putExtra("triggered_by", it) }
        }

    fun close(activity: Activity) {
        if (activity.isFinishing) return
        // Moving this task behind Home changes Android's return target after a
        // full-screen child (such as Translate). Finishing preserves task order.
        activity.finish()
    }
}

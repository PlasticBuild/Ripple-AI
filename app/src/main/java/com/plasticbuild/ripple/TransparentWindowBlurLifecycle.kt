package com.plasticbuild.ripple

import android.app.Activity
import android.app.Application
import android.os.Bundle

/** Applies the same preference to translucent app activities without retaining an activity list. */
internal object TransparentWindowBlurLifecycle {
    internal fun isCaptureHost(type: Class<out Activity>): Boolean =
        type == OverlayActivity::class.java || type == AssistantActivity::class.java ||
        type == TranslateActivity::class.java || type == TextSearchResultsActivity::class.java ||
        type == SelectedTextSearchActivity::class.java || type == NativeSearchActivity::class.java ||
        type == TileTriggerActivity::class.java

    fun install(application: Application) {
        application.registerActivityLifecycleCallbacks(object : Application.ActivityLifecycleCallbacks {
            override fun onActivityCreated(activity: Activity, state: Bundle?) {
                // MainActivity's SettingsWindow owns its inherited wallpaper glass radius.
                if (isCaptureHost(activity.javaClass)) {
                    WindowBackdropBlur.release(activity.window)
                    return
                }
                if (activity is MainActivity) return
                val attributes = activity.obtainStyledAttributes(intArrayOf(android.R.attr.windowIsTranslucent))
                val translucent = try { attributes.getBoolean(0, false) } finally { attributes.recycle() }
                if (translucent) WindowBackdropBlur.install(activity.window)
            }
            override fun onActivityDestroyed(activity: Activity) = WindowBackdropBlur.release(activity.window)
            override fun onActivityStarted(activity: Activity) = Unit
            override fun onActivityResumed(activity: Activity) = Unit
            override fun onActivityPaused(activity: Activity) = Unit
            override fun onActivityStopped(activity: Activity) = Unit
            override fun onActivitySaveInstanceState(activity: Activity, state: Bundle) = Unit
        })
    }
}

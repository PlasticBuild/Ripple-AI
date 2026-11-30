package com.plasticbuild.ripple

import android.app.Activity
import android.content.res.Configuration
import android.os.Looper
import android.view.View
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class AppearanceObserverTest {
    @Test fun attachedAppearanceEventsRepaintWithoutReplacingViewAndDetachStopsObservation() {
        val controller = Robolectric.buildActivity(Activity::class.java).setup()
        val activity = controller.get()
        val prefs = activity.getSharedPreferences("circle_custom", 0)
        prefs.edit().clear().commit()
        val control = View(activity)
        control.tag = "preserved-selection"
        activity.setContentView(control)
        var paints = 0
        val observer = AppearanceObserver.observe(control) { paints++ }
        try {
            observer.onViewAttachedToWindow(control)
            shadowOf(Looper.getMainLooper()).idle()
            assertEquals(1, paints)
            AppearancePreferences.setMode(activity, AppearanceMode.DARK)
            AppearancePreferences.setMaterialYou(activity, false)
            AppearancePreferences.setCustomAccent(activity, AccentChoice.ROSE.color)
            AppearancePreferences.setOledBlack(activity, false)
            shadowOf(Looper.getMainLooper()).idle()
            assertEquals("Coalesce the four appearance writes into one paint", 2, paints)
            assertEquals("preserved-selection", control.tag)
            prefs.edit().putString("main_chat_id", "unrelated-chat").commit()
            shadowOf(Looper.getMainLooper()).idle()
            assertEquals(2, paints)
            observer.onConfigurationChanged(Configuration(activity.resources.configuration))
            shadowOf(Looper.getMainLooper()).idle()
            assertEquals(3, paints)
            observer.onViewDetachedFromWindow(control)
            AppearancePreferences.setMode(activity, AppearanceMode.LIGHT)
            observer.onConfigurationChanged(Configuration())
            shadowOf(Looper.getMainLooper()).idle()
            assertEquals(3, paints)
            observer.onViewAttachedToWindow(control)
            shadowOf(Looper.getMainLooper()).idle()
            assertEquals(4, paints)
            observer.close()
            AppearancePreferences.setMode(activity, AppearanceMode.DARK)
            observer.onViewAttachedToWindow(control)
            shadowOf(Looper.getMainLooper()).idle()
            assertEquals(4, paints)
        } finally { observer.close(); controller.pause().stop().destroy() }
    }
}

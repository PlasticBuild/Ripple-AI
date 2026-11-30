package com.plasticbuild.ripple

import android.app.Activity
import android.graphics.Color
import android.graphics.drawable.ColorDrawable
import android.view.WindowManager
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], manifest = Config.NONE)
class AssistantWindowSurfaceTest {
    @Test fun assistantWindowRemovesDimAndBlurWithoutChangingInputOwnership() {
        val controller = Robolectric.buildActivity(Activity::class.java).setup()
        try {
            val window = controller.get().window
            window.addFlags(WindowManager.LayoutParams.FLAG_DIM_BEHIND or WindowManager.LayoutParams.FLAG_BLUR_BEHIND or WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN)
            window.attributes = window.attributes.apply { dimAmount = .8f }
            AssistantWindowSurface.apply(window)
            assertEquals(0, window.attributes.flags and (WindowManager.LayoutParams.FLAG_DIM_BEHIND or WindowManager.LayoutParams.FLAG_BLUR_BEHIND))
            assertEquals(0f, window.attributes.dimAmount, 0f)
            assertTrue(window.attributes.flags and WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN != 0)
            assertEquals(Color.TRANSPARENT, (shadowOf(window).backgroundDrawable as ColorDrawable).color)
        } finally { controller.pause().stop().destroy() }
    }
}

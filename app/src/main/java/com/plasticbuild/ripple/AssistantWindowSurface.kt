package com.plasticbuild.ripple

import android.graphics.Color
import android.graphics.drawable.ColorDrawable
import android.view.Window
import android.view.WindowManager

/** The existing translucent assistant theme shows the previous app through its light capture material. */
internal object AssistantWindowSurface {
    fun apply(window: Window) {
        window.setBackgroundDrawable(ColorDrawable(Color.TRANSPARENT))
        window.clearFlags(WindowManager.LayoutParams.FLAG_DIM_BEHIND or WindowManager.LayoutParams.FLAG_BLUR_BEHIND)
        window.attributes = window.attributes.apply { dimAmount = 0f }
        WindowBackdropBlur.release(window)
    }
}

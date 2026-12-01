package com.plasticbuild.ripple

import android.content.Context
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.toArgb

/** One translucent body for user, completed assistant and streaming assistant rows. */
internal object ChatBubbleMaterial {
    fun colors(context: Context): IntArray {
        val dark = ThemeSupport.isDark(context)
        return intArrayOf(
            Color(ThemeSupport.glassTop(context)).copy(alpha = if (dark) .30f else .34f).toArgb(),
            Color(ThemeSupport.copyGlass(context)).copy(alpha = if (dark) .22f else .26f).toArgb(),
            Color(ThemeSupport.glassBottom(context)).copy(alpha = if (dark) .26f else .30f).toArgb())
    }
}

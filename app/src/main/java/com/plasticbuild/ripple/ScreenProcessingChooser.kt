package com.plasticbuild.ripple

import android.view.Gravity
import android.view.View
import android.widget.*
import kotlin.math.roundToInt

/** Small session-only picker shared by the copy and translation canvases. */
internal object ScreenProcessingChooser {
    internal fun modes(allowOnline: Boolean) = listOf(ProcessingMode.LOCAL, ProcessingMode.LOCAL_AI, ProcessingMode.ONLINE, ProcessingMode.BRAVE)
        .filter { allowOnline || !it.isOnline }

    fun show(anchor: View, state: ProcessingState, translation: Boolean, allowOnline: Boolean,
        select: (ProcessingMode) -> Unit): PopupWindow {
        val context = anchor.context
        fun dp(value: Int) = (value * context.resources.displayMetrics.density).roundToInt()
        val ink = ThemeSupport.text(context)
        val menu = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(8), dp(8), dp(8), dp(8))
            background = ThemeSupport.glassDrawable(context)
        }
        val scroll = ScrollView(context).apply { addView(menu) }
        val frame = android.graphics.Rect().also(anchor::getWindowVisibleDisplayFrame)
        val width = dp(236).coerceAtMost((frame.width() - dp(16)).coerceAtLeast(dp(120)))
        val height = dp(228).coerceAtMost((frame.height() - dp(16)).coerceAtLeast(dp(96)))
        val popup = PopupWindow(scroll, width, height, true).apply {
            setBackgroundDrawable(android.graphics.drawable.ColorDrawable(android.graphics.Color.TRANSPARENT))
            isOutsideTouchable = true
            elevation = dp(8).toFloat()
        }
        val selected = when {
            translation && !state.translationAssisted -> ProcessingMode.LOCAL
            !translation && !state.copyAssisted -> ProcessingMode.LOCAL
            else -> state.preferred
        }
        modes(allowOnline).forEach { mode ->
            menu.addView(Button(context).apply {
                isAllCaps = false; textSize = 14f
                val send = mode.isOnline && state.localOnly
                text = if (send) "Send to ${state.title(mode)}" else (if (mode == selected) "✓  " else "") + state.title(mode)
                contentDescription = if (send) "Send this ${if (state.selectedTextActive) "selected text" else "screen"} to ${state.title(mode)} once for ${if (translation) "translation" else "Copy Text"}"
                    else "Use ${state.title(mode)} for ${if (translation) "translation" else "Copy Text"} this capture"
                setTextColor(ink); gravity = Gravity.CENTER_VERTICAL or Gravity.START
                background = ThemeSupport.glassDrawable(context)
                setOnClickListener { popup.dismiss(); select(mode) }
            }, LinearLayout.LayoutParams(-1, dp(48)).apply { bottomMargin = dp(4) })
        }
        menu.addView(TextView(context).apply {
            text = "This capture only · Settings sets the default"
            textSize = 12f; setTextColor(ink); setPadding(dp(8), dp(4), dp(8), dp(4))
        })
        popup.showAsDropDown(anchor, 0, -anchor.height - height, Gravity.CENTER_HORIZONTAL)
        return popup
    }
}

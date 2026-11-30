package com.plasticbuild.ripple

import android.graphics.Rect
import android.graphics.drawable.ColorDrawable
import android.view.Gravity
import android.view.View
import android.widget.Button
import android.widget.LinearLayout
import android.widget.PopupWindow
import android.widget.ScrollView
import android.widget.TextView
import kotlin.math.roundToInt

/** Token-owned popup also works on the accessibility overlay's native tool views. */
internal object ScreenMediaConsent {
    fun show(anchor: View, defaultKey: String, decide: (OnlineMediaMode?) -> Unit): PopupWindow {
        val context = anchor.context
        fun dp(value: Int) = (value * context.resources.displayMetrics.density).roundToInt()
        val ink = ThemeSupport.text(context)
        var delivered = false
        val body = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(18), dp(16), dp(18), dp(16))
            background = ThemeSupport.glassDrawable(context)
            contentDescription = "Screen photo sharing choices"
        }
        fun text(value: String, size: Float) { body.addView(TextView(context).apply {
            text = value; textSize = size; setTextColor(ink); setPadding(0, dp(4), 0, dp(8))
        }) }
        text("Share screen", 20f)
        text("Send with hidden metadata removed, or keep this tool local. Close to cancel.", 14f)
        val scroll = ScrollView(context).apply { addView(body) }
        val frame = Rect().also(anchor::getWindowVisibleDisplayFrame)
        val popup = PopupWindow(scroll, dp(356).coerceAtMost((frame.width() - dp(24)).coerceAtLeast(dp(160))),
            dp(300).coerceAtMost((frame.height() - dp(24)).coerceAtLeast(dp(160))), true).apply {
            setBackgroundDrawable(ColorDrawable(android.graphics.Color.TRANSPARENT))
            isOutsideTouchable = true; elevation = dp(12).toFloat()
            setOnDismissListener { if (!delivered) { delivered = true; decide(null) } }
        }
        fun finish(value: OnlineMediaMode?) { if (!delivered) { delivered = true; decide(value) }; popup.dismiss() }
        OnlineMediaMode.entries.forEach { mode ->
            body.addView(Button(context).apply {
                text = if(mode == OnlineMediaMode.ERASE_METADATA) mode.title else "Keep on this device"
                isAllCaps = false; textSize = 15f; setTextColor(ink)
                contentDescription = "Screen ${mode.title}"
                setOnClickListener { finish(mode) }
            }, LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT))
        }
        popup.showAtLocation(anchor, Gravity.CENTER, 0, 0)
        return popup
    }
}

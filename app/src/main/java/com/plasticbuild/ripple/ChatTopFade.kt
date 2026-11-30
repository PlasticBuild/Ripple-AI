package com.plasticbuild.ripple

import android.content.Context
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.drawWithCache
import androidx.compose.ui.graphics.BlendMode
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.CompositingStrategy
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.platform.LocalContext

internal object ChatTopFade {
    const val KEY = "chat_top_fade_dp"
    const val DEFAULT_DP = 96
    const val MAX_DP = 200
    fun extent(context: Context): Int = try {
        context.getSharedPreferences("circle_custom", 0).getInt(KEY, DEFAULT_DP).coerceIn(0, MAX_DP)
    } catch (_: ClassCastException) { DEFAULT_DP }
    fun setExtent(context: Context, value: Int) {
        context.getSharedPreferences("circle_custom", 0).edit().putInt(KEY, value.coerceIn(0, MAX_DP)).apply()
    }
}

@Composable
internal fun rememberChatTopFade(): Int {
    val context = LocalContext.current
    val prefs = remember(context) { context.getSharedPreferences("circle_custom", 0) }
    var extent by remember(context) { mutableIntStateOf(ChatTopFade.extent(context)) }
    DisposableEffect(context, prefs) {
        val listener = android.content.SharedPreferences.OnSharedPreferenceChangeListener { _, key ->
            if (key == null || key == ChatTopFade.KEY) extent = ChatTopFade.extent(context)
        }
        prefs.registerOnSharedPreferenceChangeListener(listener)
        onDispose { prefs.unregisterOnSharedPreferenceChangeListener(listener) }
    }
    return extent
}

/** A visual-only mask on the transcript; layout, scrolling, hit targets and semantics remain intact. */
internal fun Modifier.chatTopFade(extentDp: Int): Modifier = if (extentDp <= 0) this else
    graphicsLayer(compositingStrategy = CompositingStrategy.Offscreen).drawWithCache {
        val fade = (extentDp.coerceAtMost(ChatTopFade.MAX_DP) * density).coerceAtMost(size.height)
        val mask = Brush.verticalGradient(0f to Color.Transparent, .45f to Color.Black.copy(alpha = .08f),
            1f to Color.Black, startY = 0f, endY = fade.coerceAtLeast(1f))
        onDrawWithContent { drawContent(); drawRect(mask, blendMode = BlendMode.DstIn) }
    }

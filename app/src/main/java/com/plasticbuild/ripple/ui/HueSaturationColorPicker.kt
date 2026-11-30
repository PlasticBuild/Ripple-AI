package com.plasticbuild.ripple.ui

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.focusable
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.widthIn
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Slider
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.input.key.KeyEventType
import androidx.compose.ui.input.key.key
import androidx.compose.ui.input.key.onKeyEvent
import androidx.compose.ui.input.key.type
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.CustomAccessibilityAction
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.customActions
import androidx.compose.ui.semantics.disabled
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.unit.dp
import kotlin.math.cos
import kotlin.math.hypot
import kotlin.math.roundToInt
import kotlin.math.sin

/** Shared opaque-color control. The caller owns its draft and decides when to save it. */
@Composable
internal fun HueSaturationColorPicker(
    color: Int,
    onColorChange: (Int) -> Unit,
    modifier: Modifier = Modifier,
    enabled: Boolean = true,
    testTagPrefix: String = "color-picker",
) {
    val opaqueColor = color or 0xff000000.toInt()
    var hsv by remember { mutableStateOf(WheelColor.fromArgb(opaqueColor)) }
    var lastEmitted by remember { mutableIntStateOf(opaqueColor) }
    // Keep hue/saturation while selecting black or gray, where RGB alone loses that intent.
    LaunchedEffect(opaqueColor) {
        if (opaqueColor != lastEmitted) {
            hsv = WheelColor.fromArgb(opaqueColor)
            lastEmitted = opaqueColor
        }
    }
    val change: (WheelColor) -> Unit = { next ->
        if (enabled) {
            hsv = next
            val nextColor = next.toArgb()
            if (nextColor != lastEmitted) {
                lastEmitted = nextColor
                onColorChange(nextColor)
            }
        }
    }
    val currentColor by rememberUpdatedState(hsv)
    val currentChange by rememberUpdatedState(change)
    val spectrum = remember { listOf(Color.Red, Color.Yellow, Color.Green, Color.Cyan, Color.Blue, Color.Magenta, Color.Red) }
    val outline = MaterialTheme.colorScheme.outlineVariant
    Column(modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(4.dp)) {
        Text("Hue and saturation", style = MaterialTheme.typography.labelLarge)
        Box(Modifier.fillMaxWidth(), contentAlignment = Alignment.Center) {
            Canvas(Modifier.widthIn(max = 280.dp).fillMaxWidth().aspectRatio(1f)
                .testTag("$testTagPrefix-wheel")
                .semantics {
                    contentDescription = "Color wheel"
                    stateDescription = "Hue ${hsv.hue.roundToInt()} degrees, saturation ${(hsv.saturation * 100f).roundToInt()} percent"
                    if (!enabled) disabled() else customActions = listOf(
                        CustomAccessibilityAction("Increase hue") { change(hsv.withHue(hsv.hue + 5f)); true },
                        CustomAccessibilityAction("Decrease hue") { change(hsv.withHue(hsv.hue - 5f)); true },
                        CustomAccessibilityAction("Increase saturation") { change(hsv.copy(saturation = (hsv.saturation + .05f).coerceAtMost(1f))); true },
                        CustomAccessibilityAction("Decrease saturation") { change(hsv.copy(saturation = (hsv.saturation - .05f).coerceAtLeast(0f))); true },
                    )
                }
                .onKeyEvent { event ->
                    if (!enabled || event.type != KeyEventType.KeyDown) false else when (event.key) {
                        Key.DirectionRight -> { change(hsv.withHue(hsv.hue + 5f)); true }
                        Key.DirectionLeft -> { change(hsv.withHue(hsv.hue - 5f)); true }
                        Key.DirectionUp -> { change(hsv.copy(saturation = (hsv.saturation + .05f).coerceAtMost(1f))); true }
                        Key.DirectionDown -> { change(hsv.copy(saturation = (hsv.saturation - .05f).coerceAtLeast(0f))); true }
                        else -> false
                    }
                }.focusable(enabled)
                .pointerInput(enabled) {
                    if (!enabled) return@pointerInput
                    awaitEachGesture {
                        val down = awaitFirstDown()
                        val gestureSize = size
                        val centerX = gestureSize.width / 2f
                        val centerY = gestureSize.height / 2f
                        val radius = minOf(gestureSize.width, gestureSize.height) / 2f - 12.dp.toPx()
                        if (radius > 0f && hypot(down.position.x - centerX, down.position.y - centerY) <= radius) {
                            down.consume()
                            fun select(position: Offset) {
                                ColorWheelMath.atPoint(position.x, position.y, centerX, centerY, radius, currentColor)?.let(currentChange)
                            }
                            select(down.position)
                            while (true) {
                                val event = awaitPointerEvent()
                                val pointer = event.changes.firstOrNull { it.id == down.id } ?: break
                                // A second finger cancels this picker gesture instead of selecting arbitrarily.
                                if (size != gestureSize || event.changes.count { it.pressed } > 1 || pointer.isConsumed) break
                                select(pointer.position)
                                pointer.consume()
                                if (!pointer.pressed) break
                            }
                        }
                    }
                }) {
                val radius = size.minDimension / 2f - 12.dp.toPx()
                if (radius > 0f) {
                    drawCircle(Brush.sweepGradient(spectrum, center), radius)
                    drawCircle(Brush.radialGradient(listOf(Color.White, Color.Transparent), center, radius), radius)
                    drawCircle(Color.Black.copy(alpha = 1f - hsv.brightness), radius)
                    drawCircle(outline, radius, style = Stroke(1.dp.toPx()))
                    val angle = Math.toRadians(hsv.hue.toDouble())
                    val marker = center + Offset(cos(angle).toFloat(), sin(angle).toFloat()) * (radius * hsv.saturation)
                    drawCircle(Color.Black, 10.dp.toPx(), marker)
                    drawCircle(Color.White, 8.dp.toPx(), marker)
                    drawCircle(Color(hsv.toArgb()), 5.dp.toPx(), marker)
                    if (!enabled) drawCircle(Color.Gray.copy(alpha = .5f), radius)
                }
            }
        }
        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
            Text("Brightness", style = MaterialTheme.typography.labelLarge)
            Text("${(hsv.brightness * 100f).roundToInt()}%", style = MaterialTheme.typography.labelLarge)
        }
        Slider(value = hsv.brightness, onValueChange = { change(hsv.copy(brightness = it)) }, enabled = enabled,
            modifier = Modifier.fillMaxWidth().testTag("$testTagPrefix-brightness")
                .semantics { contentDescription = "Color brightness" })
    }
}

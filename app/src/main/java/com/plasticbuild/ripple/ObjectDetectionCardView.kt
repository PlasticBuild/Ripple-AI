package com.plasticbuild.ripple

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.Image
import androidx.compose.foundation.layout.*
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.nativeCanvas
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import kotlin.math.roundToInt

/** The saved result references the user's original photo; its pixels and JPEG remain unchanged. */
@Composable
internal fun ObjectDetectionCardView(card: ObjectDetectionCard, image: LumoImage?, text: Color) {
    val result = card.result
    val preview = image?.preview?.takeUnless { it.isRecycled }
    val numberPaint = remember { android.graphics.Paint(android.graphics.Paint.ANTI_ALIAS_FLAG).apply {
        color = android.graphics.Color.WHITE; typeface = android.graphics.Typeface.DEFAULT_BOLD
    } }
    Column(Modifier.fillMaxWidth().padding(top = 8.dp).testTag("object-detector-card"),
        verticalArrangement = Arrangement.spacedBy(6.dp)) {
        Text("Object detector · On device", color = text, style = MaterialTheme.typography.titleSmall)
        Text("${result.boxes.size} detections · ${result.elapsedMs} ms", color = text, style = MaterialTheme.typography.labelMedium)
        if (preview != null) BoxWithConstraints(Modifier.fillMaxWidth(), contentAlignment = Alignment.Center) {
            val aspect = result.width.toFloat() / result.height
            val displayWidth = minOf(maxWidth, 360.dp * aspect)
            Box(Modifier.width(displayWidth).aspectRatio(aspect).testTag("object-detector-image")) {
                Image(preview.asImageBitmap(), "Original submitted photo", Modifier.matchParentSize(), contentScale = ContentScale.FillBounds)
                Canvas(Modifier.matchParentSize().semantics { contentDescription = "Object detection boxes over the submitted photo" }) {
                    val outer = 5.dp.toPx(); val inner = 2.dp.toPx()
                    result.boxes.forEachIndexed { index, box ->
                        val left = box.left * size.width; val top = box.top * size.height
                        val bounds = androidx.compose.ui.geometry.Size((box.right - box.left) * size.width, (box.bottom - box.top) * size.height)
                        val origin = androidx.compose.ui.geometry.Offset(left, top)
                        drawRect(Color.Black, origin, bounds, style = Stroke(outer))
                        drawRect(Color.White, origin, bounds, style = Stroke(inner))
                        numberPaint.textSize = 12.dp.toPx()
                        val label = (index + 1).toString()
                        val labelWidth = numberPaint.measureText(label) + 8.dp.toPx()
                        val labelHeight = 19.dp.toPx()
                        val x = left.coerceAtMost((size.width - labelWidth).coerceAtLeast(0f))
                        val y = top.coerceAtMost((size.height - labelHeight).coerceAtLeast(0f))
                        drawRect(Color.Black.copy(alpha = .88f), androidx.compose.ui.geometry.Offset(x, y), androidx.compose.ui.geometry.Size(labelWidth, labelHeight))
                        drawContext.canvas.nativeCanvas.drawText(label, x + 4.dp.toPx(), y + 14.dp.toPx(), numberPaint)
                    }
                }
            }
        } else Text("Original photo preview unavailable. Saved detections are listed below.", color = text, style = MaterialTheme.typography.bodySmall)
        if (result.boxes.isNotEmpty()) Text(result.boxes.mapIndexed { index, box ->
            "${index + 1}. ${box.label} · ${(box.confidence * 100).roundToInt()}%"
        }.joinToString("\n"), Modifier.testTag("object-detector-labels"), color = text, style = MaterialTheme.typography.bodySmall)
    }
}

package com.plasticbuild.ripple.ui

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.graphics.Bitmap
import android.graphics.Rect
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import com.plasticbuild.ripple.*
import com.plasticbuild.ripple.data.BitmapRepository
import com.plasticbuild.ripple.ocr.TesseractEngine
import com.plasticbuild.ripple.ui.components.CopyTextOverlayManager
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext

internal data class CaptureToolRequest(val action: CaptureAction, val area: Rect)
private data class InspectedCapture(val read: CaptureTextRead, val selection: CaptureInspection.Selection,
    val text: String, val table: CaptureTableResult?, val recovered: List<CaptureTableWord> = emptyList())

/** Capture owns its bitmap and shared OCR job. This dialog owns only a cancellable waiter. */
@Composable
internal fun CaptureTextToolDialog(image: Bitmap, request: CaptureToolRequest,
    manager: CopyTextOverlayManager?, onSelectArea: () -> Unit, onDismiss: () -> Unit) {
    val context = LocalContext.current
    var prepared by remember(image, request) { mutableStateOf<InspectedCapture?>(null) }
    var error by remember(image, request) { mutableStateOf<String?>(null) }
    var retry by remember(image, request) { mutableIntStateOf(0) }
    var inspect by remember(image, request) { mutableStateOf(request.action == CaptureAction.INSPECT_TEXT) }
    LaunchedEffect(image, request, retry) {
        prepared = null; error = null
        try {
            val result = manager?.inspectText(image) ?: TesseractEngine.extractRead(context, image)
            val inspection = withContext(Dispatchers.Default) {
                val selected = CaptureInspection.select(result.nodes.flatMap { it.words }, request.area)
                val ordinary = if (request.action == CaptureAction.COPY_TABLE) CaptureTable.fromOcrWords(selected.words).let {
                    if (selected.edgeWords > 0) it.withIssue(CaptureTableIssue.SELECTION_EDGE) else it
                } else null
                fun value(word: CopyOcr.TableWord) = CaptureTableWord(word.text,
                    CaptureTableBounds(word.left.toFloat(), word.top.toFloat(), word.right.toFloat(), word.bottom.toFloat()), word.confidence)
                val evidence = result.tableEvidence
                val recovery = if (ordinary != null && evidence != null) CaptureTableNumericRecovery.suggest(ordinary,
                    CaptureTableNumericRecovery.Evidence(evidence.primaryLatinAnchors.map(::value),
                        evidence.rejectedDigits.map(::value), evidence.complete), CaptureTableBounds(request.area.left.toFloat(),
                            request.area.top.toFloat(), request.area.right.toFloat(), request.area.bottom.toFloat())) else null
                InspectedCapture(result, selected, CopyOcr.selectionText(selected.words), recovery?.table ?: ordinary, recovery?.recovered.orEmpty())
            }
            ensureActive()
            if (!image.isRecycled) prepared = inspection else error = "This capture is no longer available."
        } catch (cancelled: CancellationException) { throw cancelled }
        catch (_: Exception) { error = "Couldn't read this capture. Try again or select another area." }
        catch (_: OutOfMemoryError) { error = "Not enough memory to read this capture. Close this tool and try again." }
    }
    fun copy(label: String, value: String) {
        (context.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager)
            .setPrimaryClip(ClipData.newPlainText(label, value))
        BitmapRepository.acceptCopyText(image)
    }
    val result = prepared?.read
    val selection = prepared?.selection
    if (result == null || selection == null) {
        BlurredAlertDialog(onDismissRequest = onDismiss, title = { Text(request.action.label) },
            text = { Column { if (error == null) { CircularProgressIndicator(); Text("Reading captured text…") } else Text(error!!) } },
            confirmButton = { if (error != null) TextButton({ retry++ }) { Text("Retry") } },
            dismissButton = { TextButton(onDismiss) { Text("Close") } })
        return
    }
    if (!inspect) {
        val table = prepared?.table ?: return
        CaptureTablePreview(table, onDismiss, { format, value -> copy("Table · $format", value) },
            onInspectOriginal = { inspect = true })
        return
    }
    val readingText = prepared?.text.orEmpty()
    Dialog(onDismissRequest = onDismiss, properties = DialogProperties(usePlatformDefaultWidth = false)) {
        DialogBackdropBlur()
        Surface(Modifier.fillMaxWidth().padding(16.dp).widthIn(max = 620.dp).heightIn(max = 700.dp), shape = MaterialTheme.shapes.large) {
            Column(Modifier.padding(16.dp)) {
                Text("Inspect text", style = MaterialTheme.typography.titleLarge)
                LazyColumn(Modifier.weight(1f, fill = false).heightIn(max = 500.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                    item { AcceptedWordImage(image, request.area, selection.words, prepared?.recovered.orEmpty()) }
                    item {
                        Text(if (prepared?.recovered?.isNotEmpty() == true)
                            "Original capture with cyan accepted-word boxes and amber low-confidence digit suggestions. The view shows your selected area; OCR read the original ${result.inputWidth} × ${result.inputHeight} capture."
                            else "Original capture with accepted word boxes. The view shows your selected area; OCR read the original ${result.inputWidth} × ${result.inputHeight} capture.")
                        Text("${result.reader} · ${result.profile} · ${result.elapsedMillis} ms · ${selection.words.size} words", style = MaterialTheme.typography.bodySmall)
                        Text("Additional OCR passes may preprocess regions. Their intermediate images are not retained.", style = MaterialTheme.typography.bodySmall)
                        if (prepared?.recovered?.isNotEmpty() == true) Text("Cyan: accepted OCR. Amber: low-confidence digit cells retained only for table review; not ordinary Copy Text. Check each against the original.", color = MaterialTheme.colorScheme.error)
                        prepared?.recovered.orEmpty().forEach { digit -> Text("Table-only digit ${digit.text} · score ${digit.confidence}", style = MaterialTheme.typography.bodySmall) }
                        result.stages.forEach { Text(it, style = MaterialTheme.typography.bodySmall) }
                        result.warnings.forEach { Text(it, color = MaterialTheme.colorScheme.error, style = MaterialTheme.typography.bodySmall) }
                        if (selection.edgeWords > 0) Text("${selection.edgeWords} words cross the selection edge. Whole words are preserved; select a wider area to review them.")
                    }
                    item {
                        if (readingText.isEmpty()) Text("No accepted words in this area.")
                        else SelectionContainer { Text(readingText) }
                    }
                    item { Text("Word boxes and reader scores", style = MaterialTheme.typography.titleSmall)
                        Text("Scores describe the reader's confidence, not a guaranteed accuracy percentage.", style = MaterialTheme.typography.bodySmall) }
                    itemsIndexed(selection.words) { index, word ->
                        val b = word.bounds(); val score = word.confidence().takeIf { it.isFinite() }?.let { "%.3f".format(it) } ?: "unavailable"
                        Text("${index + 1}. ${word.text()}\nBox ${b.left.toInt()}, ${b.top.toInt()} – ${b.right.toInt()}, ${b.bottom.toInt()} · score $score", style = MaterialTheme.typography.bodySmall)
                    }
                }
                Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
                    TextButton(onSelectArea) { Text("Select area") }
                    TextButton({ copy("Captured text", readingText) }, enabled = readingText.isNotEmpty()) { Text(if (prepared?.recovered?.isNotEmpty() == true) "Copy accepted text" else "Copy text") }
                }
                Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.End) {
                    if (request.action == CaptureAction.COPY_TABLE) TextButton({ inspect = false }) { Text("Table preview") }
                    TextButton(onDismiss) { Text("Close") }
                }
            }
        }
    }
}

@Composable
internal fun AcceptedWordImage(image: Bitmap, area: Rect, words: List<OcrWord> = emptyList(), recovered: List<CaptureTableWord> = emptyList()) {
    if (image.isRecycled || area.isEmpty) return
    val source = remember(image) { image.asImageBitmap() }
    Canvas(Modifier.fillMaxWidth().height(220.dp).background(Color.Black)) {
        val scale = minOf(size.width / area.width(), size.height / area.height())
        val width = area.width() * scale; val height = area.height() * scale
        val x = (size.width - width) / 2; val y = (size.height - height) / 2
        drawImage(source, srcOffset = IntOffset(area.left, area.top), srcSize = IntSize(area.width(), area.height()),
            dstOffset = IntOffset(x.toInt(), y.toInt()), dstSize = IntSize(width.toInt().coerceAtLeast(1), height.toInt().coerceAtLeast(1)))
        recovered.forEach { word ->
            val b = word.bounds
            val left = maxOf(b.left, area.left.toFloat()); val right = minOf(b.right, area.right.toFloat())
            val top = maxOf(b.top, area.top.toFloat()); val bottom = minOf(b.bottom, area.bottom.toFloat())
            if (right > left && bottom > top) drawRect(Color(0xffffbf00), Offset(x + (left - area.left) * scale, y + (top - area.top) * scale),
                Size((right - left) * scale, (bottom - top) * scale), style = Stroke(2.dp.toPx()))
        }
        words.forEach { word ->
            val b = word.bounds()
            val left = maxOf(b.left, area.left.toFloat()); val right = minOf(b.right, area.right.toFloat())
            val top = maxOf(b.top, area.top.toFloat()); val bottom = minOf(b.bottom, area.bottom.toFloat())
            drawRect(Color.Cyan, Offset(x + (left - area.left) * scale, y + (top - area.top) * scale),
                Size((right - left) * scale, (bottom - top) * scale), style = Stroke(1.5.dp.toPx()))
        }
    }
}

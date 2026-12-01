/* PlasticBuild additions, GPL-3.0-or-later. */
package com.plasticbuild.ripple.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import com.plasticbuild.ripple.CaptureTableFormat
import com.plasticbuild.ripple.CaptureTableIssue
import com.plasticbuild.ripple.CaptureTableResult

/**
 * Transient review only. The capture owner supplies an already-completed OCR result and owns all
 * callbacks; opening this dialog never reads a clipboard, saves history/files, uploads or reruns OCR.
 */
@Composable
internal fun CaptureTablePreview(
    result: CaptureTableResult,
    onDismiss: () -> Unit,
    onCopy: (CaptureTableFormat, String) -> Unit,
    onInspectOriginal: (() -> Unit)? = null,
) {
    var reviewed by remember(result) { mutableStateOf(false) }
    var showSource by remember(result) { mutableStateOf(false) }
    var selectedCell by remember(result) { mutableStateOf<Pair<Int, Int>?>(null) }
    val colors = MaterialTheme.colorScheme
    val canCopy = result.canExport && (!result.reviewRequired || reviewed)
    Dialog(onDismissRequest = onDismiss, properties = DialogProperties(usePlatformDefaultWidth = false)) {
        DialogBackdropBlur()
        BoxWithConstraints(Modifier.fillMaxWidth().padding(16.dp), contentAlignment = Alignment.Center) {
            Surface(Modifier.widthIn(max = 720.dp).fillMaxWidth().heightIn(max = maxHeight.coerceAtMost(720.dp)),
                shape = RoundedCornerShape(24.dp), tonalElevation = 6.dp) {
                Column(Modifier.verticalScroll(rememberScrollState()).padding(20.dp),
                    verticalArrangement = Arrangement.spacedBy(12.dp)) {
                    Text("Table preview", style = MaterialTheme.typography.titleLarge)
                    Text("Suggested grid from recognized text. Check it against the original selection; OCR does not identify table headers.",
                        style = MaterialTheme.typography.bodyMedium)
                    Text("${result.rows.size} rows · ${result.columnCount} columns · ${result.sourceWordCount} recognized items",
                        style = MaterialTheme.typography.labelLarge)
                    if (result.reviewRequired) {
                        Surface(color = colors.errorContainer, shape = RoundedCornerShape(12.dp)) {
                            Column(Modifier.padding(12.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                                Text("Review needed", style = MaterialTheme.typography.titleSmall)
                                result.issues.forEach { issue -> Text("• ${explanation(issue)}", style = MaterialTheme.typography.bodySmall) }
                                if (result.canExport) Text("No merged or wrapped cells were reconstructed. Inspect the source or select a smaller region if alignment is wrong.",
                                    style = MaterialTheme.typography.bodySmall)
                            }
                        }
                    }
                    if (result.rows.isNotEmpty()) {
                        Text("Scroll sideways for more columns. Tap a cell for its full text.", style = MaterialTheme.typography.bodySmall)
                        val horizontal = rememberScrollState()
                        // Fixed viewport and lazy rows avoid laying out a full long table at once.
                        CompositionLocalProvider(LocalLayoutDirection provides LayoutDirection.Ltr) {
                        Box(Modifier.fillMaxWidth().height(240.dp).border(1.dp, colors.outlineVariant)
                            .horizontalScroll(horizontal)) {
                            LazyColumn(Modifier.width(44.dp + 160.dp * result.columnCount)) {
                                item {
                                    Row(Modifier.background(colors.surfaceVariant)) {
                                        Text("Row", Modifier.width(44.dp).padding(8.dp), style = MaterialTheme.typography.labelSmall)
                                        repeat(result.columnCount) { column ->
                                            Text("Column ${column + 1}", Modifier.width(160.dp).padding(8.dp), style = MaterialTheme.typography.labelSmall)
                                        }
                                    }
                                }
                                itemsIndexed(result.rows) { rowIndex, row ->
                                    Row {
                                        Text("${rowIndex + 1}", Modifier.width(44.dp).padding(8.dp), style = MaterialTheme.typography.labelSmall)
                                        row.forEachIndexed { columnIndex, cell ->
                                            Text(cell.text.ifEmpty { "—" }, Modifier.width(160.dp)
                                                .border(.5.dp, colors.outlineVariant)
                                                .clickable { selectedCell = rowIndex to columnIndex }
                                                .semantics {
                                                    contentDescription = "Row ${rowIndex + 1}, column ${columnIndex + 1}: " +
                                                        if (cell.sourceIndices.isEmpty()) "empty cell" else cell.text
                                                }.padding(8.dp), maxLines = 4, overflow = TextOverflow.Ellipsis,
                                                style = MaterialTheme.typography.bodySmall,
                                                color = if (cell.sourceIndices.isEmpty()) colors.onSurfaceVariant else colors.onSurface)
                                        }
                                    }
                                }
                            }
                        }
                        }
                    }
                    if (result.canExport && result.reviewRequired) {
                        Row(Modifier.fillMaxWidth().clickable { reviewed = !reviewed }, verticalAlignment = Alignment.CenterVertically) {
                            Checkbox(checked = reviewed, onCheckedChange = { reviewed = it })
                            Text(when {
                                CaptureTableIssue.LOW_CONFIDENCE_NUMERIC in result.issues -> "I checked the alignment and highlighted digits"
                                CaptureTableIssue.NUMERIC_UNRESOLVED in result.issues -> "I checked the alignment and possible missing numbers"
                                else -> "I reviewed the suggested alignment"
                            }, style = MaterialTheme.typography.bodyMedium)
                        }
                    }
                    if (result.canExport) {
                        Text("Empty cells stay in place. Markdown adds a blank header rather than treating the first row as one. TSV uses quoted fields for embedded tabs or newlines.",
                            style = MaterialTheme.typography.bodySmall)
                        CaptureTableFormat.entries.forEach { format ->
                            OutlinedButton(onClick = { if (canCopy) onCopy(format, result.export(format)) },
                                enabled = canCopy, modifier = Modifier.fillMaxWidth()) {
                                Text("Copy ${if (format == CaptureTableFormat.MARKDOWN) "Markdown" else format.name}")
                            }
                        }
                    }
                    onInspectOriginal?.let { inspect ->
                        OutlinedButton(onClick = inspect, modifier = Modifier.fillMaxWidth()) { Text("Inspect original selection") }
                    }
                    if (result.originalWords.isNotEmpty()) {
                        TextButton(onClick = { showSource = !showSource }) {
                            Text(if (showSource) "Hide recognized source text" else "Show recognized source text")
                        }
                        if (showSource) {
                            Text(if (CaptureTableIssue.LOW_CONFIDENCE_NUMERIC in result.issues) "OCR items used by this suggestion, including the disclosed low-confidence digits; each item is separated by a line here." else "Original OCR items in source order; each item is separated by a line here.", style = MaterialTheme.typography.bodySmall)
                            val original = remember(result) { result.originalText }
                            SelectionContainer {
                                Text(original, Modifier.heightIn(max = 220.dp).verticalScroll(rememberScrollState()),
                                    style = MaterialTheme.typography.bodySmall)
                            }
                        }
                    }
                    TextButton(onClick = onDismiss, modifier = Modifier.align(Alignment.End)) { Text("Close") }
                }
            }
        }
    }
    selectedCell?.let { (row, column) ->
        val cell = result.rows[row][column]
        AlertDialog(onDismissRequest = { selectedCell = null },
            title = { Text("Row ${row + 1}, column ${column + 1}") },
            text = {
                SelectionContainer {
                    Text(if (cell.sourceIndices.isEmpty()) "Empty cell" else cell.text,
                        Modifier.heightIn(max = 360.dp).verticalScroll(rememberScrollState()))
                }
            }, confirmButton = { TextButton(onClick = { selectedCell = null }) { Text("Close") } })
    }
}

private fun explanation(issue: CaptureTableIssue): String = when (issue) {
    CaptureTableIssue.LOW_CONFIDENCE_NUMERIC -> "Low-confidence digit cells were retained using same-reader table structure. Check every amber box against the original before copying."
    CaptureTableIssue.NUMERIC_UNRESOLVED -> "Some rejected numeric candidates could not be safely placed. Check the original; empty cells may contain unread values."
    CaptureTableIssue.EMPTY -> "No accepted text was found in this selection."
    CaptureTableIssue.INPUT_LIMIT -> "The selection exceeds the table size limit. Select a smaller region; no partial table can be copied."
    CaptureTableIssue.INVALID_INPUT -> "Some text has invalid geometry or an empty value. No partial table can be copied."
    CaptureTableIssue.SINGLE_ROW -> "Only one row supports this alignment."
    CaptureTableIssue.SINGLE_COLUMN -> "Separate columns could not be established."
    CaptureTableIssue.SPARSE_COLUMN -> "Some columns are supported by only one row."
    CaptureTableIssue.AMBIGUOUS_ROWS -> "Some text could belong to more than one row."
    CaptureTableIssue.AMBIGUOUS_COLUMNS -> "Some text could belong to more than one column."
    CaptureTableIssue.OVERLAPPING_WORDS -> "Recognized boxes overlap; values may be duplicated or misaligned."
    CaptureTableIssue.MERGED_OR_WRAPPED -> "Merged cells or wrapped lines may be present; they are not automatically reconstructed."
    CaptureTableIssue.MULTILINE_TEXT -> "Some OCR items contain multiple lines."
    CaptureTableIssue.RTL -> "Right-to-left table ordering is not supported; this grid follows visual left-to-right columns."
    CaptureTableIssue.SELECTION_EDGE -> "Some recognized words cross the selection edge. Their complete text was kept."
}

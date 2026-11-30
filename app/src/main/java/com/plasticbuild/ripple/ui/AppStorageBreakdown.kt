package com.plasticbuild.ripple.ui

import android.text.format.Formatter
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.CancellationException
import com.plasticbuild.ripple.AppStorageInventory
import com.plasticbuild.ripple.AppStorageSnapshot
import java.text.NumberFormat

/** All workspaces are measured together, off the main thread; this panel never deletes files. */
@Composable
internal fun AppStorageBreakdown() {
    val context = LocalContext.current
    var refresh by remember { mutableIntStateOf(0) }
    var snapshot by remember { mutableStateOf<AppStorageSnapshot?>(null) }
    var loading by remember { mutableStateOf(true) }
    var error by remember { mutableStateOf(false) }
    LaunchedEffect(context, refresh) {
        loading = true; error = false
        try { snapshot = AppStorageInventory.measure(context) }
        catch (cancel: CancellationException) { throw cancel }
        catch (_: Exception) { error = true }
        finally { loading = false }
    }
    val palette = listOf(MaterialTheme.colorScheme.primary, MaterialTheme.colorScheme.tertiary,
        Color(0xFF4098D7), Color(0xFF55A97B), Color(0xFFCB8E43), Color(0xFFA77AC9),
        MaterialTheme.colorScheme.secondary, MaterialTheme.colorScheme.outline)
    GlassPanel(Modifier.fillMaxWidth().testTag("app-storage-breakdown")) {
        Column(Modifier.padding(20.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
            Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                Text("App storage", Modifier.weight(1f), style = MaterialTheme.typography.titleLarge)
                TextButton(onClick = { refresh++ }, enabled = !loading,
                    modifier = Modifier.testTag("refresh-app-storage")) { Text("Refresh") }
            }
            snapshot?.let { data ->
                val total = data.totalBytes
                Text(Formatter.formatFileSize(context, total), style = MaterialTheme.typography.headlineMedium)
                Text(if (data.androidTotal) "Total reported by Android · all workspaces" else "Measured app files · all workspaces",
                    style = MaterialTheme.typography.bodySmall)
                val chartDescription = data.slices.filter { it.bytes > 0 }.joinToString(". ") {
                    "${it.category.title}: ${Formatter.formatFileSize(context, it.bytes)}"
                }.ifEmpty { "No app files measured" }
                val emptyColor = MaterialTheme.colorScheme.surfaceVariant
                Canvas(Modifier.fillMaxWidth().height(184.dp).testTag("app-storage-pie")
                    .semantics { contentDescription = chartDescription }) {
                    val diameter = minOf(size.width, size.height)
                    val origin = Offset((size.width - diameter) / 2, (size.height - diameter) / 2)
                    if (total == 0L) drawCircle(emptyColor, diameter / 2, center)
                    else {
                        var start = -90f
                        data.slices.forEachIndexed { index, slice ->
                            val sweep = (slice.bytes.toDouble() / total * 360).toFloat()
                            if (sweep > 0) drawArc(palette[index], start, sweep, true, origin, Size(diameter, diameter))
                            start += sweep
                        }
                    }
                }
                val percent = NumberFormat.getPercentInstance().apply { maximumFractionDigits = 1 }
                data.slices.forEachIndexed { index, slice ->
                    Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                        Box(Modifier.size(10.dp).background(palette[index], CircleShape))
                        Spacer(Modifier.width(10.dp))
                        Text(slice.category.title, Modifier.weight(1f), style = MaterialTheme.typography.bodyMedium)
                        Spacer(Modifier.width(12.dp))
                        Text("${Formatter.formatFileSize(context, slice.bytes)} · ${percent.format(if (total == 0L) 0.0 else slice.bytes.toDouble() / total)}",
                            style = MaterialTheme.typography.labelMedium)
                    }
                }
                Text("App and bundled tools includes the installed APK, built-in PDF and conversion engines, bundled models and Android's compiled code.",
                    style = MaterialTheme.typography.bodySmall)
                data.notes.forEach { Text(it, style = MaterialTheme.typography.bodySmall) }
            }
            if (loading) Text(if (snapshot == null) "Measuring storage…" else "Refreshing storage…", style = MaterialTheme.typography.bodySmall)
            if (error) Text("Storage could not be measured. Tap Refresh to try again.", color = MaterialTheme.colorScheme.error,
                style = MaterialTheme.typography.bodySmall)
        }
    }
}

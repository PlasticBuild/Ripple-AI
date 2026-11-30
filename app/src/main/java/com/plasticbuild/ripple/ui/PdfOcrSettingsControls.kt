package com.plasticbuild.ripple.ui

import androidx.compose.foundation.layout.*
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.RadioButton
import androidx.compose.material3.Text
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.unit.dp
import com.plasticbuild.ripple.PdfOcrSettings

@Composable
internal fun PdfOcrSettingsControls() {
    val context = LocalContext.current
    val revision by PdfOcrSettings.revision.collectAsState()
    val selected = remember(context, revision) { PdfOcrSettings.selected(context) }
    GlassPanel(Modifier.fillMaxWidth()) {
        Column(Modifier.padding(20.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
            Text("PDF OCR engine", style = MaterialTheme.typography.titleMedium)
            Text("Choose the offline text reader for newly opened PDF tools and new PDF requests in chat. Open tools keep their current reader. This does not change Circle to Search.",
                style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
            Column(Modifier.fillMaxWidth().selectableGroup()) {
                PdfOcrSettings.choices.forEach { engine ->
                    Row(Modifier.fillMaxWidth().heightIn(min = 48.dp)
                        .testTag("pdf-ocr-${engine.id}")
                        .selectable(selected == engine, role = Role.RadioButton) { PdfOcrSettings.select(context, engine) }
                        .padding(vertical = 8.dp), verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                        RadioButton(selected == engine, onClick = null)
                        Text(engine.label, style = MaterialTheme.typography.bodyMedium)
                    }
                }
            }
            Text("Tesseract keeps the PDF language and recognition options. Screen OCR offers the Balanced or Quality readers from Circle to Search and detects languages automatically; screen Auto is not a PDF option yet; character whitelists and custom page-segmentation modes are unavailable.",
                style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
        }
    }
}

package com.plasticbuild.ripple

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.unit.dp

@Composable
internal fun OnlineEvidenceCardView(attachment: LumoAttachment, text: Color, openLink: (String) -> Unit) {
    val records = OnlineEvidenceCard.read(attachment) ?: return
    Surface(shape = MaterialTheme.shapes.medium, color = text.copy(alpha = 0.05f)) {
        Column(Modifier.fillMaxWidth().padding(12.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
            Text("Research sources", color = text, style = MaterialTheme.typography.titleSmall)
            records.forEach { row ->
                Column {
                    TextButton(onClick = { openLink(row.url) }) {
                        Text("[${row.id}] ${row.title}", color = text)
                    }
                    Text("${row.source.title} · ${row.kind.label}", color = text.copy(alpha = 0.75f), style = MaterialTheme.typography.labelSmall)
                    // The complete destination is visible before the user chooses to open it.
                    Text(row.url, color = text.copy(alpha = 0.75f), style = MaterialTheme.typography.bodySmall)
                    if (row.excerpt.isNotBlank()) Text(row.excerpt, color = text, style = MaterialTheme.typography.bodySmall)
                }
            }
        }
    }
}

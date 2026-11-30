package com.plasticbuild.ripple.ui

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.ExpandLess
import androidx.compose.material.icons.filled.ExpandMore
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import com.plasticbuild.ripple.RippleReleaseNote
import com.plasticbuild.ripple.RippleReleaseNotes

/** Bundled release history; opening About never fetches a website or changes app settings. */
@Composable
internal fun RipplePatchNotes() {
    val context = LocalContext.current
    var notes by remember { mutableStateOf<List<RippleReleaseNote>?>(null) }
    var failed by remember { mutableStateOf(false) }
    LaunchedEffect(context) {
        val loaded = withContext(Dispatchers.IO) {
            runCatching { RippleReleaseNotes.load(context) }
        }
        notes = loaded.getOrNull(); failed = loaded.isFailure
    }
    Text("Previous releases", style = MaterialTheme.typography.titleLarge)
    Text("Archived release notes from this project, newest first. Tap a build to read its changes. They describe each release at the time; later changes can replace earlier behavior. Releases without surviving notes are not reconstructed.", style = MaterialTheme.typography.bodySmall)
    when {
        failed -> Text("The bundled release history could not be opened.", color = MaterialTheme.colorScheme.error)
        notes == null -> Text("Loading release history…")
        else -> notes.orEmpty().forEach { note ->
            key(note.title, note.versionCode) { RipplePatchNoteEntry(note) }
        }
    }
}

@Composable
private fun RipplePatchNoteEntry(note: RippleReleaseNote) {
    var expanded by rememberSaveable(note.title, note.versionCode) { mutableStateOf(false) }
    val title = RippleReleaseNotes.archiveTitle(note.title)
    GlassPanel(Modifier.fillMaxWidth()) {
        Row(Modifier.fillMaxWidth()
            .semantics { stateDescription = if (expanded) "Expanded" else "Collapsed" }
            .clickable(role = Role.Button, onClickLabel = if (expanded) "Collapse $title notes" else "Expand $title notes") {
                expanded = !expanded
            }
            .heightIn(min = 56.dp).padding(horizontal = 20.dp, vertical = 16.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(16.dp)) {
            Text(title, Modifier.weight(1f), style = MaterialTheme.typography.titleMedium)
            Icon(if (expanded) Icons.Default.ExpandLess else Icons.Default.ExpandMore,
                contentDescription = null, tint = MaterialTheme.colorScheme.onSurfaceVariant)
        }
        if (expanded) {
            Text(RippleReleaseNotes.displayBody(note), Modifier.padding(start = 20.dp, end = 20.dp, bottom = 20.dp),
                style = MaterialTheme.typography.bodyMedium)
        }
    }
}

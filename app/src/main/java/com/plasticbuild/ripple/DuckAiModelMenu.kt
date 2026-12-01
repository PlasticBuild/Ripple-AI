package com.plasticbuild.ripple

import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.platform.LocalContext
import androidx.lifecycle.compose.collectAsStateWithLifecycle

/** Website choices from observed Duck.ai controls, never API model credentials. */
@Composable
internal fun DuckAiModelMenu(enabled: Boolean, onSelected: () -> Unit) {
    val context = LocalContext.current
    val revision by DuckAiSettings.revision.collectAsStateWithLifecycle()
    val selected = remember(revision) { DuckAiSettings.model(context) }
    DuckAiWebsiteContract.models.forEach { model ->
        DropdownMenuItem(text = { Text(model.title + if (model.id == selected) " · Selected" else "") },
            enabled = enabled, onClick = { DuckAiSettings.setModel(context, model.id); onSelected() })
    }
}

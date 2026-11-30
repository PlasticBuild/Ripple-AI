package com.plasticbuild.ripple.ui

import androidx.compose.foundation.border
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.LocalContentColor
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp

/** The main chat and summoned assistant share popup material, with their own anchors/state. */
@Composable
internal fun ProviderSelectionMenu(expanded: Boolean, onDismiss: () -> Unit,
    content: @Composable ColumnScope.() -> Unit) {
    val shape = RoundedCornerShape(24.dp)
    DropdownMenu(expanded, onDismissRequest = onDismiss, shape = shape,
        containerColor = MaterialTheme.colorScheme.surfaceContainer.copy(alpha = .98f),
        modifier = Modifier.widthIn(min = 220.dp, max = 340.dp).heightIn(max = 440.dp)
            .border(1.dp, MaterialTheme.colorScheme.outlineVariant.copy(alpha = .14f), shape),
        content = {
            CompositionLocalProvider(LocalContentColor provides MaterialTheme.colorScheme.onSurface) {
                content()
            }
        })
}

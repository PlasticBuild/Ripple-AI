package com.plasticbuild.ripple.ui

import com.plasticbuild.ripple.ui.BlurredAlertDialog as AlertDialog

import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import com.plasticbuild.ripple.AppFont
import com.plasticbuild.ripple.AppearancePreferences
import com.plasticbuild.ripple.LocalAppearance

/** Previews use their own local family; selecting a font never recreates a chat. */
@Composable
internal fun AppFontPicker() {
    val context = LocalContext.current
    val font = LocalAppearance.current.font
    var open by remember { mutableStateOf(false) }
    Row(Modifier.fillMaxWidth().heightIn(min = 56.dp), verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(12.dp)) {
        Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(4.dp)) {
            Text("App font", style = MaterialTheme.typography.titleMedium)
            Text("Applies to Ripple’s interface and the name beside the logo. All fonts work offline.",
                style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
        }
        TextButton(onClick = { open = true }, modifier = Modifier.widthIn(max = 160.dp).testTag("appearance-font-picker")) {
            Text(font.title, maxLines = 2)
        }
    }
    if (open) AlertDialog(onDismissRequest = { open = false }, title = { Text("App font") },
        text = {
            LazyColumn(Modifier.fillMaxWidth().heightIn(max = 420.dp).selectableGroup()
                .testTag("appearance-font-options")) {
                items(AppFont.entries, key = { it.id }) { choice ->
                    val selected = choice == font
                    Row(Modifier.fillMaxWidth().heightIn(min = 76.dp).testTag("appearance-font-${choice.id}")
                        .selectable(selected, role = Role.RadioButton) {
                            AppearancePreferences.setFont(context, choice)
                            open = false
                        }.padding(vertical = 8.dp), verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                        Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                            Text(choice.title, style = MaterialTheme.typography.labelLarge)
                            Text("Ripple · Aa 123", fontFamily = choice.family,
                                fontWeight = if (choice.forceBold) FontWeight.Bold else FontWeight.Normal,
                                style = MaterialTheme.typography.bodyLarge)
                            if (choice == AppFont.DEFAULT) Text("Default", style = MaterialTheme.typography.labelSmall,
                                color = MaterialTheme.colorScheme.primary)
                        }
                        RadioButton(selected, onClick = null)
                    }
                }
            }
        }, confirmButton = { TextButton(onClick = { open = false }) { Text("Close") } })
}

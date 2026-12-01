package com.plasticbuild.ripple.ui

import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.KeyboardArrowDown
import androidx.compose.material.icons.filled.KeyboardArrowUp
import androidx.compose.material3.*
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import com.plasticbuild.ripple.CaptureActions

@Composable
internal fun CaptureActionsDialog(configuration: CaptureActions.Configuration,
    onChange: (CaptureActions.Configuration) -> Unit, onDismiss: () -> Unit) {
    BlurredAlertDialog(onDismissRequest = onDismiss, title = { Text("Capture actions") },
        text = {
            Column(Modifier.fillMaxWidth().heightIn(max = 450.dp).verticalScroll(rememberScrollState())) {
                Text("Choose which actions appear and change their order.")
                configuration.ordered.forEachIndexed { index, action ->
                    Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                        Checkbox(action.id !in configuration.hidden,
                            { onChange(configuration.enable(action, it)) })
                        Text(action.label, Modifier.weight(1f))
                        IconButton({ onChange(configuration.move(action, -1)) }, enabled = index > 0) {
                            Icon(Icons.Default.KeyboardArrowUp, "Move ${action.label} earlier")
                        }
                        IconButton({ onChange(configuration.move(action, 1)) }, enabled = index < configuration.ordered.lastIndex) {
                            Icon(Icons.Default.KeyboardArrowDown, "Move ${action.label} later")
                        }
                    }
                }
            }
        }, confirmButton = { TextButton(onDismiss) { Text("Done") } },
        dismissButton = { TextButton({ onChange(CaptureActions.decode(null, null)) }) { Text("Reset") } })
}

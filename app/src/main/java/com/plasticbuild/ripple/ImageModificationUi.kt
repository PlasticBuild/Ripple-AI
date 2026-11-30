package com.plasticbuild.ripple

import com.plasticbuild.ripple.ui.BlurredAlertDialog as AlertDialog

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp

/** Choosing a photo opens an instruction draft; only the dialog's explicit Send submits an edit. */
@Composable
internal fun ImageModificationDialog(name: String, enabled: Boolean, onDismiss: () -> Unit, onSend: (String) -> Unit) {
    var instructions by remember(name) { mutableStateOf("") }
    AlertDialog(onDismissRequest = onDismiss, title = { Text("Modify with Lumo") }, text = {
        Column(Modifier.heightIn(max = 360.dp).verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(12.dp)) {
            Text(name, style = MaterialTheme.typography.labelLarge, maxLines = 2, overflow = TextOverflow.Ellipsis)
            Text("Describe your changes. This online edit sends this photo with metadata removed to Lumo. Your original stays available.")
            OutlinedTextField(value = instructions, onValueChange = { instructions = it.take(2000) },
                modifier = Modifier.fillMaxWidth().testTag("image-edit-instructions"), label = { Text("What would you like to change?") }, minLines = 3, maxLines = 7)
        }
    }, confirmButton = {
        TextButton(onClick = { onSend(instructions.trim()) }, enabled = enabled && instructions.isNotBlank(),
            modifier = Modifier.testTag("image-edit-send")) { Text("Edit with Lumo") }
    }, dismissButton = { TextButton(onClick = onDismiss) { Text("Cancel") } })
}

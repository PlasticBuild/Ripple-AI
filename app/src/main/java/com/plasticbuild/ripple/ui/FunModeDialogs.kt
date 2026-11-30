package com.plasticbuild.ripple.ui

import com.plasticbuild.ripple.ui.BlurredAlertDialog as AlertDialog

import android.widget.Toast
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.unit.dp
import com.plasticbuild.ripple.*

@Composable
internal fun FunModeSettingsDialog(inline: Boolean = false, onDismiss: () -> Unit) {
    val context = LocalContext.current
    var draft by remember(context) { mutableStateOf(FunModePreferences.capture(context).id) }
    var customModes by remember(context) { mutableStateOf(FunModePreferences.customModes(context)) }
    var editor by remember { mutableStateOf<CustomFunMode?>(null) }
    var editing by remember { mutableStateOf(false) }
    var venmo by remember(context) { mutableStateOf(FunModePreferences.jjVenmo(context)) }
    val apply: () -> Unit = {
        FunModePreferences.save(context, draft)
        FunModePreferences.saveJjVenmo(context, venmo)
        onDismiss()
    }
    val choices: @Composable () -> Unit = {
            Column(if (inline) Modifier.selectableGroup() else Modifier.heightIn(max = 640.dp).verticalScroll(rememberScrollState()).selectableGroup()) {
                Text("Choose one character. Changes apply to the next user message.",
                    style = MaterialTheme.typography.bodySmall)
                FunMode.entries.filter { it != FunMode.CUSTOM }.forEach { choice ->
                    Row(Modifier.fillMaxWidth().selectable(selected = draft == choice.id,
                        role = Role.RadioButton, onClick = { draft = choice.id })
                        .testTag("fun-mode-${choice.id}").heightIn(min = 48.dp).padding(vertical = 4.dp),
                        verticalAlignment = androidx.compose.ui.Alignment.CenterVertically) {
                        RadioButton(selected = draft == choice.id, onClick = null)
                        Spacer(Modifier.width(10.dp))
                        Text(choice.title, Modifier.weight(1f))
                    }
                    if (choice == FunMode.JJ && draft == FunMode.JJ.id) {
                        Row(Modifier.fillMaxWidth().padding(start = 24.dp)
                            .toggleable(value = venmo, enabled = draft == FunMode.JJ.id, role = Role.Switch,
                                onValueChange = { venmo = it }).testTag("fun-mode-jj-venmo")
                            .padding(vertical = 4.dp), verticalAlignment = androidx.compose.ui.Alignment.CenterVertically) {
                            Column(Modifier.weight(1f)) {
                                Text("Use Venmo for custom tips", style = MaterialTheme.typography.bodyMedium)
                                Text("James-Carmichael-55", style = MaterialTheme.typography.bodySmall,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant)
                            }
                            Switch(checked = venmo, enabled = draft == FunMode.JJ.id, onCheckedChange = null)
                        }
                    }
                }
                customModes.forEach { choice ->
                    Row(Modifier.fillMaxWidth().heightIn(min = 48.dp),
                        verticalAlignment = androidx.compose.ui.Alignment.CenterVertically) {
                        Row(Modifier.weight(1f).selectable(selected = draft == choice.id,
                            role = Role.RadioButton, onClick = { draft = choice.id })
                            .testTag("fun-mode-${choice.id}").padding(vertical = 4.dp),
                            verticalAlignment = androidx.compose.ui.Alignment.CenterVertically) {
                            RadioButton(selected = draft == choice.id, onClick = null)
                            Spacer(Modifier.width(10.dp))
                            Text(choice.name, Modifier.weight(1f))
                        }
                        TextButton(onClick = { editor = choice; editing = true },
                            modifier = Modifier.testTag("fun-custom-edit-${choice.id}")) { Text("Edit") }
                    }
                }
                TextButton(onClick = { editor = null; editing = true },
                    enabled = customModes.size < CustomFunModes.MAX_MODES,
                    modifier = Modifier.testTag("fun-custom-add")) { Text("Create custom mode") }
                Text("Up to 12 custom modes can be saved.", style = MaterialTheme.typography.bodySmall)
                Text(if (customModes.any { it.id == draft }) FunMode.CUSTOM.detail else FunMode.fromId(draft).detail,
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.padding(top = 8.dp))
            }
    }
    if (inline) GlassPanel(Modifier.fillMaxWidth()) {
        Column(Modifier.padding(20.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
            Text("Fun Modes", style = MaterialTheme.typography.titleMedium)
            choices()
            TextButton(onClick = apply, modifier = Modifier.testTag("fun-mode-apply")) { Text("Apply") }
        }
    } else AlertDialog(onDismissRequest = onDismiss,
        title = { Text("Fun Modes") }, text = choices,
        confirmButton = { TextButton(onClick = apply,
            modifier = Modifier.testTag("fun-mode-apply")) { Text("Apply") } },
        dismissButton = { TextButton(onClick = onDismiss) { Text("Cancel") } })
    if (editing) CustomFunModeEditor(editor, onDismiss = { editing = false }, onSaved = { saved ->
        customModes = FunModePreferences.customModes(context)
        if (editor == null) draft = saved.id
        editing = false
    }, onDeleted = { deleted ->
        customModes = FunModePreferences.customModes(context)
        if (draft == deleted.id) draft = FunMode.OFF.id
        editing = false
    })
}

@Composable
private fun CustomFunModeEditor(existing: CustomFunMode?, onDismiss: () -> Unit,
    onSaved: (CustomFunMode) -> Unit, onDeleted: (CustomFunMode) -> Unit) {
    val context = LocalContext.current
    var name by remember(existing?.id) { mutableStateOf(existing?.name.orEmpty()) }
    var instructions by remember(existing?.id) { mutableStateOf(existing?.instructions.orEmpty()) }
    var error by remember { mutableStateOf<String?>(null) }
    var confirmDelete by remember { mutableStateOf(false) }
    AlertDialog(onDismissRequest = onDismiss,
        title = { Text(if (existing == null) "Create custom mode" else "Edit custom mode") },
        text = {
            Column(Modifier.heightIn(max = 520.dp).verticalScroll(rememberScrollState()),
                verticalArrangement = Arrangement.spacedBy(12.dp)) {
                OutlinedTextField(name, { name = it; error = null }, label = { Text("Name") },
                    singleLine = true, isError = name.length > CustomFunModes.MAX_NAME,
                    supportingText = { Text("${name.length}/48") }, modifier = Modifier.testTag("fun-custom-name"))
                OutlinedTextField(instructions, { instructions = it; error = null },
                    label = { Text("Reply instructions") }, minLines = 4, maxLines = 8,
                    isError = instructions.length > CustomFunModes.MAX_INSTRUCTIONS,
                    supportingText = { Text("${instructions.length}/2000") },
                    modifier = Modifier.testTag("fun-custom-instructions"))
                Text("Applies to conversational replies from your next message. Privacy, permissions and tool rules still apply.",
                    style = MaterialTheme.typography.bodySmall)
                error?.let { Text(it, color = MaterialTheme.colorScheme.error) }
                if (existing != null) TextButton(onClick = { confirmDelete = true },
                    modifier = Modifier.testTag("fun-custom-delete")) { Text("Delete") }
            }
        },
        confirmButton = { TextButton(onClick = {
            val result = FunModePreferences.upsertCustom(context, existing?.id, name, instructions)
            result.mode?.let(onSaved) ?: run { error = result.error }
        }, modifier = Modifier.testTag("fun-custom-save")) { Text("Save") } },
        dismissButton = { TextButton(onClick = onDismiss) { Text("Cancel") } })
    if (confirmDelete && existing != null) AlertDialog(onDismissRequest = { confirmDelete = false },
        title = { Text("Delete ${existing.name}?") },
        text = { Text("Deleting the selected custom mode switches fun modes off.") },
        confirmButton = { TextButton(onClick = {
            FunModePreferences.deleteCustom(context, existing.id)
            onDeleted(existing)
        }, modifier = Modifier.testTag("fun-custom-delete-confirm")) { Text("Delete") } },
        dismissButton = { TextButton(onClick = { confirmDelete = false }) { Text("Cancel") } })
}

/** Caller retains the exact live-turn notice; dismissing never blocks core chat. */
@OptIn(ExperimentalLayoutApi::class)
@Composable
internal fun FunModeTipDialog(onDismiss: () -> Unit) {
    val context = LocalContext.current
    val donationAvailable = remember(context) { FunModeDonation.available(context, forTip = true) }
    AlertDialog(onDismissRequest = onDismiss, title = { Text("Optional Tip") },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
                Text("Enjoying the conversation? Choose an optional tip.")
                FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    listOf(15, 20, 25).forEach { percent ->
                        OutlinedButton(onClick = {
                            Toast.makeText(context, "Thanks!", Toast.LENGTH_SHORT).show()
                            onDismiss()
                        }, modifier = Modifier.testTag("fun-tip-$percent")) { Text("$percent%") }
                    }
                }
                OutlinedButton(onClick = {
                    if (!FunModeDonation.open(context, forTip = true)) Toast.makeText(context, "No donation page is available.", Toast.LENGTH_SHORT).show()
                    onDismiss()
                }, enabled = donationAvailable, modifier = Modifier.testTag("fun-tip-custom")) { Text("Custom amount") }
                Text(if (FunModePreferences.jjVenmo(context))
                    "Preset tips are for fun; no payment is taken. Custom amount opens James's Venmo page."
                    else "Preset tips are for fun; no payment is taken. Custom amount opens Ripple's donation page.",
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant)
            }
        },
        confirmButton = { TextButton(onClick = onDismiss, modifier = Modifier.testTag("fun-tip-dismiss")) { Text("Dismiss") } })
}

@Composable
internal fun FunModeBreakDialog(notice: FunModeNotice.MattBreak, onDismiss: () -> Unit) {
    AlertDialog(onDismissRequest = onDismiss, title = { Text("Matt needs a break") },
        text = { Text(notice.text) },
        confirmButton = { TextButton(onClick = onDismiss, modifier = Modifier.testTag("fun-break-dismiss")) { Text("Keep chatting") } })
}

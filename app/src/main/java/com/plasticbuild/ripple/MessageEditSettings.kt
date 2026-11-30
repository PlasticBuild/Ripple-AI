package com.plasticbuild.ripple

import android.content.Context
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.material3.Checkbox
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag

internal object MessageEditPreferences {
    const val KEY = "online_edit_compatibility_prompt"
    fun enabled(context: Context) = WorkspaceStore.base(context)
        .getSharedPreferences("circle_custom", Context.MODE_PRIVATE).getBoolean(KEY, false)
    fun instruction(regeneration: Boolean, local: Boolean, enabled: Boolean): String =
        if (regeneration && (local || enabled)) LocalMessageEdit.REGENERATION_INSTRUCTION else ""
}

/** This optional compatibility hint never replaces rebuilding the actual request prefix. */
@Composable internal fun MessageEditSettingsControls() {
    val context = LocalContext.current
    val preferences = remember(context) { WorkspaceStore.base(context).getSharedPreferences("circle_custom", Context.MODE_PRIVATE) }
    var enabled by remember(preferences) { mutableStateOf(preferences.getBoolean(MessageEditPreferences.KEY, false)) }
    var failure by remember { mutableStateOf(false) }
    Column {
        Row(Modifier.fillMaxWidth()) {
            Checkbox(enabled, onCheckedChange = { next ->
                val saved = preferences.edit().putBoolean(MessageEditPreferences.KEY, next).commit()
                failure = !saved
                if (saved) enabled = next
            }, modifier = Modifier.testTag("online-edit-compatibility-enabled"))
            Column {
                Text("Online edit compatibility prompt")
                Text("Add a hidden reminder when regenerating an edited message with an online provider. The request always uses only the rebuilt conversation.",
                    style = MaterialTheme.typography.bodySmall)
            }
        }
        if (failure) Text("This setting couldn't be saved. Try again.")
    }
}

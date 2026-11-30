package com.plasticbuild.ripple

import android.content.Context
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.material3.Checkbox
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

/** A device-local preview preference, independent of online, memory and workspace permissions. */
internal object LocalUtilitySettings {
    const val KEY = "assistant_local_utilities_enabled"
    private val changes = MutableStateFlow(0L)
    val revision: StateFlow<Long> = changes.asStateFlow()
    private fun preferences(context: Context) = WorkspaceStore.base(context)
        .getSharedPreferences("circle_custom", Context.MODE_PRIVATE)

    fun enabled(context: Context): Boolean = try { preferences(context).getBoolean(KEY, false) }
        catch (_: ClassCastException) { false }

    @Synchronized fun setEnabled(context: Context, enabled: Boolean) {
        val preferences = preferences(context)
        if (preferences.contains(KEY) && LocalUtilitySettings.enabled(context) == enabled && preferences.all[KEY] is Boolean) return
        if (preferences.edit().putBoolean(KEY, enabled).commit()) changes.value++
    }
}

@Composable internal fun LocalUtilitySettingsControls() {
    val context = LocalContext.current
    val revision by LocalUtilitySettings.revision.collectAsState()
    val enabled = remember(context, revision) { LocalUtilitySettings.enabled(context) }
    Row(Modifier.fillMaxWidth()) {
        Checkbox(checked = enabled, onCheckedChange = { LocalUtilitySettings.setEnabled(context, it) },
            modifier = Modifier.testTag("local-utilities-enabled"))
        Column {
            Text("Local utilities (preview)")
            Text("Run text, list, number, date, color and image tools on this device. " +
                "Ask directly in chat; results follow this chat's privacy settings. No PineTools upload or connection is used.",
                style = MaterialTheme.typography.bodySmall)
        }
    }
}

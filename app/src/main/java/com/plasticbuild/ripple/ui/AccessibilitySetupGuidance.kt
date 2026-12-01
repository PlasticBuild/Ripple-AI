package com.plasticbuild.ripple.ui

import android.content.Context
import android.content.Intent
import android.net.Uri
import android.provider.Settings
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import com.plasticbuild.ripple.ui.BlurredAlertDialog as AlertDialog

/** Android owns both settings pages and all approval; no permission is changed here. */
internal object AccessibilitySetupSettings {
    fun accessibilityIntent() = Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
    fun appInfoIntent(packageName: String) = Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS,
        Uri.fromParts("package", packageName, null)).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)

    fun open(context: Context, intent: Intent): Boolean = try {
        context.startActivity(intent)
        true
    } catch (_: android.content.ActivityNotFoundException) { false }
      catch (_: SecurityException) { false }
}

/** Restricted-settings steps follow https://support.google.com/android/answer/12623953 . */
@Composable
internal fun AccessibilitySetupGuidance(onDismiss: () -> Unit,
    openSettings: ((Intent) -> Boolean)? = null) {
    val context = LocalContext.current
    var error by remember { mutableStateOf<String?>(null) }
    fun open(intent: Intent, close: Boolean) {
        if (openSettings?.invoke(intent) ?: AccessibilitySetupSettings.open(context, intent)) {
            error = null
            if (close) onDismiss()
        } else error = "This settings page couldn't be opened. Open Android Settings manually, then find Accessibility or Ripple's App info."
    }
    AlertDialog(onDismissRequest = onDismiss,
        title = { Text("Enable Ripple in Accessibility") },
        text = {
            Column(Modifier.heightIn(max = 420.dp).verticalScroll(rememberScrollState()),
                verticalArrangement = Arrangement.spacedBy(14.dp)) {
                Text("Ripple uses accessibility access to capture your screen when you activate it, read screen content, and respond to your chosen activation controls. Android also grants the ability to interact with apps using gestures. You can then search, copy or translate your selection.")
                Text("In Android Accessibility settings, look for Installed apps or Downloaded apps, select Ripple, then turn it on and review Android's confirmation. The names and steps can vary by phone.")
                Text("If Ripple is greyed out or Android shows Restricted setting or App denied access, open Ripple's App info. In the three-dot menu, choose Allow restricted settings if that option is available and you trust this installation. Follow Android's confirmation, then return to Accessibility and select Ripple again.")
                Text("Ripple can't approve or enable this access for you. You can choose Not now and return later.", style = MaterialTheme.typography.bodySmall)
                error?.let { Text(it, color = MaterialTheme.colorScheme.error) }
            }
        },
        confirmButton = { TextButton(onClick = { open(AccessibilitySetupSettings.accessibilityIntent(), close = true) }) {
            Text("Open accessibility settings")
        } },
        dismissButton = {
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                TextButton(onClick = { open(AccessibilitySetupSettings.appInfoIntent(context.packageName), close = false) }) { Text("App info") }
                TextButton(onClick = onDismiss) { Text("Not now") }
            }
        })
}

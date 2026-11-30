package com.plasticbuild.ripple.ui

import android.content.SharedPreferences
import androidx.compose.foundation.layout.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import androidx.compose.foundation.selection.selectable
import androidx.compose.ui.semantics.Role
import com.plasticbuild.ripple.OnlineMediaMode
import com.plasticbuild.ripple.OnlineMediaSettings

@Composable
internal fun PrivacySettings() {
    val context=LocalContext.current
    var mode by remember { mutableStateOf(OnlineMediaSettings.mode(context)) }
    var ask by remember { mutableStateOf(OnlineMediaSettings.askEveryTime(context)) }
    DisposableEffect(context) {
        val prefs=context.getSharedPreferences("circle_custom",0)
        val listener=SharedPreferences.OnSharedPreferenceChangeListener { _, key ->
            if(key == null || key in OnlineMediaSettings.keys) {
                mode=OnlineMediaSettings.mode(context); ask=OnlineMediaSettings.askEveryTime(context)
            }
        }
        prefs.registerOnSharedPreferenceChangeListener(listener)
        onDispose { prefs.unregisterOnSharedPreferenceChangeListener(listener) }
    }
    GlassPanel(Modifier.fillMaxWidth()) {
        Column(Modifier.padding(20.dp),verticalArrangement=Arrangement.spacedBy(10.dp)) {
            OnlineMediaChoices(mode,ask,
                { OnlineMediaSettings.setMode(context,it); mode=it },
                { OnlineMediaSettings.setAskEveryTime(context,it); ask=it })
            Text("Applies to photos and screenshots Ripple sends to online AI, including photos from earlier chat turns. Local AI keeps photos on-device and does not ask. Your typed text is unchanged.",style=MaterialTheme.typography.bodySmall)
            Text("Local descriptions can miss details and still contain private information. They are sent online with your chat text and permitted shared memory. This option also summarizes chat documents. For screen Copy Text and Translate, it keeps OCR and translation local; it does not replace OCR with a description. Failures never upload the original. Already shared files cannot be recalled.",style=MaterialTheme.typography.bodySmall)
            Text("Browser image searches are separate. Their app-prepared photo uploads have metadata removed. Video attachments are not supported.",style=MaterialTheme.typography.bodySmall)
        }
    }
}

@Composable
internal fun OnlineMediaChoices(mode: OnlineMediaMode, ask: Boolean, onMode: (OnlineMediaMode) -> Unit, onAsk: (Boolean) -> Unit) {
    Text("Photos sent to online AI",style=MaterialTheme.typography.titleLarge)
    Text("Default sharing choice",style=MaterialTheme.typography.labelLarge)
    OnlineMediaMode.entries.forEach { option ->
        Row(Modifier.fillMaxWidth().selectable(selected=mode==option,role=Role.RadioButton,onClick={onMode(option)}).padding(vertical=6.dp),
            verticalAlignment=Alignment.CenterVertically) {
            RadioButton(selected=mode==option,onClick=null)
            Column(Modifier.weight(1f).padding(start=8.dp)) {
                Text(option.title,style=MaterialTheme.typography.bodyLarge)
                Text(option.description,style=MaterialTheme.typography.bodySmall)
            }
        }
    }
    Row(Modifier.fillMaxWidth(),verticalAlignment=Alignment.CenterVertically) {
        Column(Modifier.weight(1f)) {
            Text("Ask every time",style=MaterialTheme.typography.bodyLarge)
            Text("Choose before Ripple sends a photo or screenshot to online AI. Cancel keeps your draft, pending attachments and local screen results.",style=MaterialTheme.typography.bodySmall)
        }
        Switch(checked=ask,onCheckedChange=onAsk)
    }
}

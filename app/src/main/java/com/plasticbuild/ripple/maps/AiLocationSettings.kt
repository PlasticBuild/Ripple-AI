package com.plasticbuild.ripple.maps

import android.content.Context
import androidx.compose.foundation.layout.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext

internal object AiLocationSettings {
    const val KEY = "ai_location_without_asking"
    fun automatic(context: Context) = context.getSharedPreferences("circle_custom",0).getBoolean(KEY,false)
    fun setAutomatic(context: Context, value: Boolean) { context.getSharedPreferences("circle_custom",0).edit().putBoolean(KEY,value).apply() }
}

@Composable
fun AiLocationSettingsPanel() {
    val context=LocalContext.current
    var automatic by remember { mutableStateOf(AiLocationSettings.automatic(context)) }
    Column(Modifier.fillMaxWidth()) {
        Text("AI location access", style=MaterialTheme.typography.titleMedium)
        Row(Modifier.fillMaxWidth(), verticalAlignment=Alignment.CenterVertically) {
            Text("Allow AI to use my location without asking", Modifier.weight(1f))
            Switch(automatic, onCheckedChange={ automatic=it; AiLocationSettings.setAutomatic(context,it) })
        }
        Text("Off by default: nearby places and local weather ask first. Android location permission is still required. Each requested lookup uses one location fix; no background tracking. Weather shares an approximate area with Open-Meteo, or your explicitly chosen search source.",style=MaterialTheme.typography.bodySmall)
    }
}

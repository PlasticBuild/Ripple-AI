/* Ripple / Maps integration. GPL-3.0-or-later. */
package com.plasticbuild.ripple.maps

import android.content.Intent
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import com.plasticbuild.ripple.R
import com.plasticbuild.ripple.ui.theme.RippleTheme
import com.plasticbuild.ripple.ThemeSupport

/** Exported entry point. Incoming content is previewed, never submitted or navigated automatically. */
class PlaceShareActivity : ComponentActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        ThemeSupport.initialize(this)
        val place = incoming(intent)
        setContent { RippleTheme {
            Surface(Modifier.fillMaxSize()) {
                Column(Modifier.safeDrawingPadding().verticalScroll(rememberScrollState()).padding(24.dp), verticalArrangement = Arrangement.spacedBy(16.dp)) {
                    Text(stringResource(R.string.ripple_maps_shared_place), style = MaterialTheme.typography.headlineSmall)
                    if (place == null) Text(stringResource(R.string.ripple_maps_unreadable_share))
                    else {
                        Text(MapsBridge.displayTitle(this@PlaceShareActivity, place), style = MaterialTheme.typography.titleLarge)
                        if (place.hasCoordinates) Text(MapCoordinateDisplay.format(place.latitude!!, place.longitude!!))
                        Text(stringResource(R.string.ripple_maps_preview_hint))
                        OutlinedButton(onClick = { MapsBridge.open(this@PlaceShareActivity, place, false) }, modifier = Modifier.fillMaxWidth()) { Text(stringResource(R.string.ripple_maps_open_maps)) }
                        OutlinedButton(onClick = { MapsBridge.useInChat(this@PlaceShareActivity, place) }, modifier = Modifier.fillMaxWidth()) { Text(stringResource(R.string.ripple_maps_use_chat)) }
                    }
                    TextButton(onClick = { finish() }) { Text(stringResource(R.string.ripple_maps_close)) }
                }
            }
        } }
    }

    companion object {
        internal fun incoming(intent: Intent?): MapPlace? = runCatching {
            when (intent?.action) {
                MapsPlaceContract.RIPPLE_OPEN_PLACE -> MapsPlaceContract.read(intent)
                Intent.ACTION_SEND -> if (intent.type == "text/plain") MapsPlaceContract.fromSharedText(intent.getStringExtra(Intent.EXTRA_TEXT)) else null
                Intent.ACTION_VIEW -> MapsPlaceContract.parseGeo(intent.dataString.orEmpty())
                else -> null
            }
        }.getOrNull()
    }
}

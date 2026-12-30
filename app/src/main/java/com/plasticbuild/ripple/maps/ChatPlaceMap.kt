package com.plasticbuild.ripple.maps

import android.app.Activity
import android.app.KeyguardManager
import android.content.Intent
import androidx.compose.foundation.layout.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import org.maplibre.android.MapLibre
import org.maplibre.android.maps.MapView
import org.maplibre.android.maps.Style
import org.maplibre.android.camera.CameraUpdateFactory
import org.maplibre.android.geometry.LatLng
import org.maplibre.android.geometry.LatLngBounds
import org.maplibre.android.annotations.MarkerOptions
import com.plasticbuild.ripple.ChatRoutingSettings
import com.plasticbuild.ripple.ExternalActivityGuard

/** Only visible chat cards own a renderer; paused/background conversations own no GPS. */
@Composable
internal fun ChatPlaceMap(places: List<MapPlace>, deviceLocation: Boolean = false) {
    if (places.isEmpty()) return
    val context=LocalContext.current
    val lifecycle=LocalLifecycleOwner.current.lifecycle
    val routing by ChatRoutingSettings.revision.collectAsState()
    val permitted=remember(routing) { !ChatRoutingSettings.localOnly(context) }
    var error by remember(places) { mutableStateOf<String?>(null) }
    var expanded by remember(places) { mutableStateOf(false) }
    // A local GPS answer must not silently disclose its area to a tile provider.
    var mapRequested by remember(places, deviceLocation) { mutableStateOf(!deviceLocation) }
    var choosingPlace by remember(places) { mutableStateOf<MapPlace?>(null) }
    var launchError by remember(places) { mutableStateOf<String?>(null) }
    fun openPlace(place: MapPlace, chosen: String? = null) {
        launchError = null
        val activity=context as? Activity
        if(activity?.getSystemService(KeyguardManager::class.java)?.isDeviceLocked==true) {
            launchError="Unlock your phone, then open this place."; activity.requestDismissKeyguardCompat(); return
        }
        var token:String?=null
        try {
            val request = DefaultMapsApp.preferredIntent(context, place.geoUri(), chosen ?: DefaultMapsApp.selected(context))
            if (request == null) {
                choosingPlace = place
                return
            }
            if(activity!=null) { token=ExternalActivityGuard.begin(activity,request.`package`); activity.startActivity(request) }
            else context.startActivity(request.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
        } catch (_: Exception) {
            ExternalActivityGuard.finish(context, token)
            launchError = "Couldn’t open the selected app. Choose another maps app."
            choosingPlace = place
            return
        }
        if (chosen != null) DefaultMapsApp.select(context, chosen)
    }
    val palette=RippleMapPalette.from(context)
    val style by produceState<String?>(null, places, palette, permitted, mapRequested) { if(permitted && mapRequested)try { value=RippleMapStyle.load(context,palette) }
        catch(cancelled:kotlinx.coroutines.CancellationException) { throw cancelled }
        catch(_:Exception) { error="Map tiles are unavailable. Place buttons still work." } }
    Column(Modifier.fillMaxWidth().padding(top=8.dp)) {
        if (permitted && mapRequested && style != null) {
            val view=remember(places,style) { MapLibre.getInstance(context); MapView(context).apply { onCreate(null) } }
            var active by remember(view) { mutableStateOf(true) }
            DisposableEffect(view,lifecycle) {
                fun resume() { view.onStart(); view.onResume() }
                if(lifecycle.currentState.isAtLeast(Lifecycle.State.RESUMED))resume()
                val observer=LifecycleEventObserver { _, event -> when(event) {
                    Lifecycle.Event.ON_START -> view.onStart()
                    Lifecycle.Event.ON_RESUME -> view.onResume()
                    Lifecycle.Event.ON_PAUSE -> view.onPause()
                    Lifecycle.Event.ON_STOP -> view.onStop()
                    else -> Unit
                } }
                lifecycle.addObserver(observer)
                onDispose { active=false; lifecycle.removeObserver(observer); view.onPause(); view.onStop(); view.onDestroy() }
            }
            AndroidView(factory={view.apply { getMapAsync { map ->
                if(!active)return@getMapAsync
                map.uiSettings.isCompassEnabled=false
                map.setStyle(Style.Builder().fromJson(requireNotNull(style))) {
                    if(!active)return@setStyle
                    places.forEach { map.addMarker(MarkerOptions().position(LatLng(it.latitude!!,it.longitude!!)).title(it.title)) }
                    if(places.size==1)map.moveCamera(CameraUpdateFactory.newLatLngZoom(LatLng(places[0].latitude!!,places[0].longitude!!),14.0))
                    else map.moveCamera(CameraUpdateFactory.newLatLngBounds(LatLngBounds.Builder().includes(places.map { LatLng(it.latitude!!,it.longitude!!) }).build(),36))
                }
            } } },modifier=Modifier.fillMaxWidth().height(if(expanded)320.dp else 200.dp))
            TextButton(onClick={expanded=!expanded}) { Text(if(expanded) "Smaller map" else "Larger map") }
        } else if (permitted && !mapRequested) {
            TextButton(onClick = { mapRequested = true }) { Text("Show map") }
        } else Text(if(permitted) error ?: "Preparing place map…" else "Map tiles paused while Local only is on.")
        places.forEach { place ->
            Text(place.title, style=MaterialTheme.typography.bodyMedium)
            OutlinedButton(onClick={ openPlace(place) }) { Text("Open in maps app") }
        }
        launchError?.let { Text(it) }
        Text(if (deviceLocation) "© OpenStreetMap contributors" else "© OpenStreetMap contributors · Photon place search. Results may be incomplete.",style=MaterialTheme.typography.labelSmall)
    }
    choosingPlace?.let { place -> DefaultMapsAppPicker(onDismiss = { choosingPlace=null }, onChoose = { selected ->
        choosingPlace = null; openPlace(place, selected)
    }) }
}
private fun Activity.requestDismissKeyguardCompat() { getSystemService(KeyguardManager::class.java)?.requestDismissKeyguard(this,null) }

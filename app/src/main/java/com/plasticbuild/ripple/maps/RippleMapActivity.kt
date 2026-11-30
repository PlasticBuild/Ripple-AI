/* Ripple / Maps integration. GPL-3.0-or-later. */
package com.plasticbuild.ripple.maps

import android.content.Context
import android.content.Intent
import android.content.res.Configuration
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.*
import androidx.compose.material3.*
import androidx.compose.material.icons.filled.MyLocation
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.platform.LocalSoftwareKeyboardController
import androidx.compose.ui.unit.dp
import com.plasticbuild.ripple.R
import androidx.compose.ui.viewinterop.AndroidView
import com.plasticbuild.ripple.ui.theme.RippleTheme
import org.maplibre.android.MapLibre
import org.maplibre.android.annotations.Marker
import org.maplibre.android.annotations.MarkerOptions
import org.maplibre.android.camera.CameraUpdateFactory
import org.maplibre.android.geometry.LatLng
import org.maplibre.android.maps.MapLibreMap
import org.maplibre.android.maps.MapView
import org.maplibre.android.maps.Style
import com.plasticbuild.ripple.ThemeSupport
import com.plasticbuild.ripple.ExternalActivityGuard
import androidx.lifecycle.lifecycleScope
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch

/** Interactive native map with explicit one-time foreground location; no background tracking. */
@OptIn(ExperimentalLayoutApi::class)
class RippleMapActivity : ComponentActivity() {
    private var mapView: MapView? = null
    private var map: MapLibreMap? = null
    private var marker: Marker? = null
    private var selected by mutableStateOf<MapPlace?>(null)
    private var query by mutableStateOf("")
    private var error by mutableStateOf<String?>(null)
    private var loadState by mutableStateOf(MapLoadState())
    private val styleReady get() = loadState.styleReady
    private var styleJob: Job? = null
    private var locationJob: Job? = null
    private var locationGeneration = 0
    private var locating by mutableStateOf(false)
    private var locationError by mutableStateOf<String?>(null)
    private var pendingLocationRequest = false
    private val locationPermission = registerForActivityResult(ActivityResultContracts.RequestMultiplePermissions()) {
        if(MapDeviceLocation.allowed(this)) {
            pendingLocationRequest = true
            if(mapResumed) locateOnce()
        } else locationError = getString(R.string.ripple_maps_location_denied)
    }
    private var requestedPalette: RippleMapPalette? = null
    private val styleRequests = MapStyleRequestGate()
    // Persist intent before MapView/style callbacks, not the native camera's intermediate position.
    private val cameraIntent = MapCameraIntent()
    private var mapResumed = false
    private val renderListener = MapView.OnDidFinishRenderingMapListener { fully ->
        if (!isDestroyed && !isFinishing && mapResumed) loadState = loadState.rendered(fully)
    }
    private val cameraListener = MapLibreMap.OnCameraMoveStartedListener { reason ->
        if (!isDestroyed && !isFinishing && mapResumed) {
            if (reason == MapLibreMap.OnCameraMoveStartedListener.REASON_API_GESTURE)
                cameraIntent.userOverride()
            loadState = loadState.cameraChanged()
        }
    }
    private var pickerGuardToken: String? = null
    private var pickerResultRevision by mutableIntStateOf(0)
    private val picker = registerForActivityResult(ActivityResultContracts.StartActivityForResult()) { result ->
        ExternalActivityGuard.finish(this, pickerGuardToken)
        pickerGuardToken = null
        pickerResultRevision++
        if (result.resultCode == RESULT_OK) {
            val place = MapsPlaceContract.read(result.data)
            if (place?.hasCoordinates == true) select(place, center = true)
            else error = getString(R.string.ripple_maps_picker_bad_result)
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        ThemeSupport.initialize(this)
        selected = savedInstanceState?.getBundle("place")?.let { MapsPlaceContract.read(Intent().putExtras(it)) }
            ?: MapsPlaceContract.read(intent)
        query = savedInstanceState?.getString("query") ?: selected?.query.orEmpty()
        cameraIntent.restore(if (savedInstanceState == null) selected?.hasCoordinates == true
            else savedInstanceState.getBoolean("center_pending", false))
        pickerGuardToken = savedInstanceState?.getString("picker_guard")
        try {
            MapLibre.getInstance(this)
            mapView = MapView(this).also { view ->
                view.onCreate(savedInstanceState)
                view.addOnDidFinishRenderingMapListener(renderListener)
                view.addOnDidFailLoadingMapListener { if (!isDestroyed && !isFinishing) error = getString(R.string.ripple_maps_map_load_failed) }
                view.getMapAsync { ready ->
                    if (isDestroyed || isFinishing) return@getMapAsync
                    map = ready
                    ready.addOnCameraMoveStartedListener(cameraListener)
                    ready.uiSettings.isAttributionEnabled = true
                    ready.addOnMapLongClickListener { point ->
                        cameraIntent.userOverride()
                        select(MapPlace(point.latitude, point.longitude, getString(R.string.ripple_maps_dropped_pin)), center = false)
                        true
                    }
                    if (savedInstanceState == null && selected?.hasCoordinates != true)
                        ready.moveCamera(CameraUpdateFactory.newLatLngZoom(LatLng(20.0, 0.0), 1.5))
                    loadStyle()
                }
            }
        } catch (_: Exception) { error = getString(R.string.ripple_maps_map_start_failed) }
        setContent { RippleTheme {
            val configuration = Configuration(LocalConfiguration.current)
            val colors = MaterialTheme.colorScheme
            val palette = remember(configuration, colors) { RippleMapPalette.from(this@RippleMapActivity) }
            LaunchedEffect(palette) { if (map != null && requestedPalette != palette) loadStyle(palette) }
            val focus = LocalFocusManager.current
            val keyboard = LocalSoftwareKeyboardController.current
            LaunchedEffect(pickerResultRevision) {
                if (pickerResultRevision > 0) { focus.clearFocus(force = true); keyboard?.hide() }
            }
            Surface(Modifier.fillMaxSize()) {
                RippleMapLayout(Modifier.fillMaxSize().safeDrawingPadding(),
                    controls = {
                            Row(Modifier.fillMaxWidth().padding(horizontal = 12.dp), verticalAlignment = Alignment.CenterVertically) {
                                IconButton(onClick = ::requestMyLocation, enabled = !locating) {
                                    if(locating)CircularProgressIndicator(Modifier.size(24.dp),strokeWidth=2.dp)
                                    else Icon(androidx.compose.material.icons.Icons.Default.MyLocation, stringResource(R.string.ripple_maps_my_location))
                                }
                                Text(stringResource(R.string.ripple_maps_title), Modifier.weight(1f), style = MaterialTheme.typography.titleLarge)
                                TextButton(onClick = { finish() }) { Text(stringResource(R.string.ripple_maps_close)) }
                            }
                            Row(Modifier.fillMaxWidth().padding(horizontal = 12.dp), verticalAlignment = Alignment.CenterVertically) {
                                OutlinedTextField(query, onValueChange = { if (it.length <= 500 && it.none(Char::isISOControl)) query = it },
                                    modifier = Modifier.weight(1f), singleLine = true, label = { Text(stringResource(R.string.ripple_maps_place_or_address)) })
                                TextButton(onClick = {
                                    focus.clearFocus(force = true)
                                    keyboard?.hide()
                                    pickPlace()
                                }) { Text(stringResource(R.string.ripple_maps_find)) }
                            }
                            error?.let { message ->
                                Row(Modifier.padding(horizontal = 12.dp), verticalAlignment = Alignment.CenterVertically) {
                                    Text(message, Modifier.weight(1f), color = MaterialTheme.colorScheme.error)
                                    TextButton(onClick = { error = null; if (map == null) recreate() else loadStyle() }) { Text(stringResource(R.string.ripple_maps_retry)) }
                                }
                            }
                            locationError?.let { message ->
                                Row(Modifier.padding(horizontal=12.dp),verticalAlignment=Alignment.CenterVertically) {
                                    Text(message,Modifier.weight(1f),color=MaterialTheme.colorScheme.error)
                                    TextButton(onClick=::requestMyLocation,enabled=!locating) { Text(stringResource(R.string.ripple_maps_retry)) }
                                }
                            }
                            selected?.let { place ->
                                Column(Modifier.fillMaxWidth().padding(12.dp)) {
                                    Text(MapsBridge.displayTitle(this@RippleMapActivity, place), style = MaterialTheme.typography.titleMedium, maxLines = 2)
                                    if (!place.hasCoordinates) Text(stringResource(R.string.ripple_maps_resolve_query), style = MaterialTheme.typography.bodySmall)
                                    FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                                        Button(onClick = { MapsBridge.open(this@RippleMapActivity, place, true) }) { Text(stringResource(R.string.ripple_maps_directions)) }
                                        OutlinedButton(onClick = { MapsBridge.useInChat(this@RippleMapActivity, place) }) { Text(stringResource(R.string.ripple_maps_use_chat)) }
                                    }
                                }
                            } ?: Text(stringResource(R.string.ripple_maps_pin_hint), Modifier.padding(12.dp), style = MaterialTheme.typography.bodySmall)
                            Text(stringResource(R.string.ripple_maps_privacy), Modifier.padding(horizontal = 12.dp, vertical = 4.dp), style = MaterialTheme.typography.bodySmall)
                            Text(stringResource(R.string.ripple_maps_attribution), Modifier.padding(horizontal = 12.dp, vertical = 4.dp), style = MaterialTheme.typography.labelSmall)
                    }, mapContent = {
                            mapView?.let { view -> AndroidView(factory = { view }, modifier = Modifier.fillMaxSize()) }
                            if (error == null) MapLoadingStatus(loadState,
                                Modifier.align(Alignment.BottomStart).padding(start = 8.dp, bottom = 36.dp))
                            Row(Modifier.align(Alignment.TopEnd).padding(8.dp), horizontalArrangement = Arrangement.spacedBy(4.dp)) {
                                FilledTonalButton(onClick = { cameraIntent.userOverride(map) { it.animateCamera(CameraUpdateFactory.zoomIn()) } }) { Text("+") }
                                FilledTonalButton(onClick = { cameraIntent.userOverride(map) { it.animateCamera(CameraUpdateFactory.zoomOut()) } }) { Text("−") }
                            }
                    }
                )
            }
        } }
    }

    private fun requestMyLocation() {
        if (locating || !mapResumed) return
        if (MapDeviceLocation.allowed(this)) locateOnce()
        else locationPermission.launch(arrayOf(android.Manifest.permission.ACCESS_FINE_LOCATION, android.Manifest.permission.ACCESS_COARSE_LOCATION))
    }

    private fun locateOnce() {
        pendingLocationRequest = false
        if (!mapResumed || locating || isFinishing) return
        val turn = ++locationGeneration
        locating = true; locationError = null
        locationJob = lifecycleScope.launch {
            try {
                val fix = kotlinx.coroutines.withTimeoutOrNull(15_000) { MapDeviceLocation.current(this@RippleMapActivity) }
                if (!mapResumed || isFinishing || isDestroyed) return@launch
                if (fix == null) locationError = getString(R.string.ripple_maps_location_unavailable)
                else {
                    val precise = androidx.core.content.ContextCompat.checkSelfPermission(this@RippleMapActivity,
                        android.Manifest.permission.ACCESS_FINE_LOCATION) == android.content.pm.PackageManager.PERMISSION_GRANTED
                    select(MapPlace(fix.latitude, fix.longitude, getString(if(precise)R.string.ripple_maps_my_location else R.string.ripple_maps_approximate_location)), center = true)
                }
            } catch (cancelled: CancellationException) { throw cancelled }
            catch (_: Exception) { if(mapResumed) locationError = getString(R.string.ripple_maps_location_unavailable) }
            finally { if(turn==locationGeneration){locating = false; locationJob = null} }
        }
    }

    private fun loadStyle(palette: RippleMapPalette = RippleMapPalette.from(this)) {
        val owner = map ?: return
        if (isDestroyed || isFinishing) return
        val ticket = styleRequests.next()
        styleJob?.cancel()
        requestedPalette = palette
        loadState = loadState.styleLoading()
        mapView?.setBackgroundColor(palette.land)
        styleJob = lifecycleScope.launch {
            try {
                val json = RippleMapStyle.load(applicationContext, palette)
                if (!styleRequests.accepts(ticket) || isDestroyed || isFinishing || map !== owner) return@launch
                owner.setStyle(Style.Builder().fromJson(json)) {
                    if (styleRequests.accepts(ticket) && !isDestroyed && !isFinishing && map === owner) {
                        loadState = loadState.styleLoaded(); error = null; selected?.let { select(it, false) }
                    }
                }
            } catch (cancelled: CancellationException) { throw cancelled }
            catch (_: Exception) {
                if (styleRequests.accepts(ticket) && !isDestroyed && !isFinishing) error = getString(R.string.ripple_maps_map_load_failed)
            }
        }
    }

    private fun select(place: MapPlace, center: Boolean) {
        selected = place
        if (!place.hasCoordinates) { cameraIntent.userOverride(); return }
        if (center) cameraIntent.request()
        if (!styleReady) return
        val ready = map ?: return
        marker?.let(ready::removeMarker)
        val point = LatLng(place.latitude!!, place.longitude!!)
        marker = ready.addMarker(MarkerOptions().position(point).title(MapsBridge.displayTitle(this, place)))
        centerSelectionIfReady()
    }

    private fun centerSelectionIfReady() {
        if (!mapResumed || !styleReady || isDestroyed || isFinishing) return
        val ready = map ?: return
        val place = selected?.takeIf { it.hasCoordinates } ?: return
        val ticket = cameraIntent.begin() ?: return
        val point = LatLng(place.latitude!!, place.longitude!!)
        ready.animateCamera(CameraUpdateFactory.newLatLngZoom(point, 15.0), object : MapLibreMap.CancelableCallback {
            override fun onFinish() {
                if (!isDestroyed && !isFinishing && map === ready) cameraIntent.completed(ticket)
            }
            override fun onCancel() {
                if (!isDestroyed && !isFinishing && map === ready) cameraIntent.cancelled(ticket)
            }
        })
    }

    private fun pickPlace() {
        val request = MapsPlaceContract.write(Intent(MapsPlaceContract.PICK_PLACE).setPackage(MapsPlaceContract.MAPS_PACKAGE),
            query.trim().takeIf(String::isNotBlank)?.let { MapPlace(query = it) } ?: selected)
        if (request.resolveActivity(packageManager) == null) { error = getString(R.string.ripple_maps_picker_missing); return }
        try {
            pickerGuardToken = ExternalActivityGuard.begin(this)
            picker.launch(request)
        } catch (_: Exception) {
            ExternalActivityGuard.finish(this, pickerGuardToken)
            pickerGuardToken = null
            error = getString(R.string.ripple_maps_picker_failed)
        }
    }

    override fun onStart() { super.onStart(); mapView?.onStart() }
    override fun onResume() {
        super.onResume(); mapResumed = true; mapView?.onResume()
        if(pendingLocationRequest)locateOnce()
        val palette = RippleMapPalette.from(this)
        if (map != null && requestedPalette != palette) loadStyle(palette)
        else centerSelectionIfReady()
    }
    override fun onPause() {
        mapResumed = false
        locationGeneration++; locationJob?.cancel(); locationJob=null; locating=false
        cameraIntent.pause()
        map?.cancelTransitions()
        mapView?.onPause(); super.onPause()
    }
    override fun onStop() { mapView?.onStop(); super.onStop() }
    override fun onLowMemory() { super.onLowMemory(); mapView?.onLowMemory() }
    override fun onSaveInstanceState(outState: Bundle) {
        mapView?.onSaveInstanceState(outState)
        selected?.let { outState.putBundle("place", MapsPlaceContract.write(Intent(), it).extras) }
        outState.putString("query", query)
        outState.putBoolean("center_pending", cameraIntent.pending)
        outState.putString("picker_guard", pickerGuardToken)
        super.onSaveInstanceState(outState)
    }
    override fun onDestroy() {
        locationJob?.cancel(); pendingLocationRequest=false
        styleRequests.close(); styleJob?.cancel(); styleJob = null
        if (isFinishing) { ExternalActivityGuard.finish(this, pickerGuardToken); pickerGuardToken = null }
        cameraIntent.pause()
        map?.removeOnCameraMoveStartedListener(cameraListener)
        mapView?.removeOnDidFinishRenderingMapListener(renderListener)
        map = null; marker = null; mapView?.onDestroy(); mapView = null; super.onDestroy()
    }

    companion object {
        internal fun intent(context: Context, place: MapPlace? = null) = MapsPlaceContract.write(Intent(context, RippleMapActivity::class.java), place)
        @JvmStatic fun open(context: Context) { context.startActivity(intent(context).also { if (context !is android.app.Activity) it.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK) }) }
    }
}

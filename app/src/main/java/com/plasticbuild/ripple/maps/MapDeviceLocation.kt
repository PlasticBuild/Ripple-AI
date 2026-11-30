package com.plasticbuild.ripple.maps

import android.Manifest
import android.annotation.SuppressLint
import android.content.Context
import android.content.pm.PackageManager
import android.location.Location
import android.location.LocationManager
import android.location.LocationListener
import android.os.Build
import android.os.Bundle
import android.os.Looper
import android.os.CancellationSignal
import androidx.core.content.ContextCompat
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException

/** One explicit foreground fix. Cancellation releases the provider; no tracking or storage. */
internal object MapDeviceLocation {
    fun allowed(context: Context): Boolean =
        ContextCompat.checkSelfPermission(context, Manifest.permission.ACCESS_COARSE_LOCATION) == PackageManager.PERMISSION_GRANTED ||
            ContextCompat.checkSelfPermission(context, Manifest.permission.ACCESS_FINE_LOCATION) == PackageManager.PERMISSION_GRANTED

    @SuppressLint("MissingPermission")
    suspend fun current(context: Context): Location? {
        check(allowed(context)) { "Location permission is required." }
        val manager = context.getSystemService(LocationManager::class.java) ?: return null
        val provider = chooseProvider(manager.getProviders(true)) ?: return null
        return suspendCancellableCoroutine { continuation ->
            val cancellation = CancellationSignal()
            val legacy = object : LocationListener {
                override fun onLocationChanged(location: Location) {
                    manager.removeUpdates(this)
                    if (continuation.isActive) continuation.resume(location.takeIf { valid(it.latitude, it.longitude) })
                }
                override fun onProviderDisabled(provider: String) {
                    manager.removeUpdates(this)
                    if (continuation.isActive) continuation.resume(null)
                }
                override fun onProviderEnabled(provider: String) = Unit
                @Deprecated("Android 10 compatibility")
                override fun onStatusChanged(provider: String?, status: Int, extras: Bundle?) = Unit
            }
            continuation.invokeOnCancellation {
                cancellation.cancel()
                runCatching { manager.removeUpdates(legacy) }
            }
            try {
                if (continuation.isActive) {
                    if (Build.VERSION.SDK_INT >= 30) manager.getCurrentLocation(provider, cancellation, ContextCompat.getMainExecutor(context)) { location ->
                        if (continuation.isActive) continuation.resume(location?.takeIf { valid(it.latitude, it.longitude) })
                    } else {
                        @Suppress("DEPRECATION")
                        manager.requestSingleUpdate(provider, legacy, Looper.getMainLooper())
                    }
                }
            } catch (error: Exception) { if (continuation.isActive) continuation.resumeWithException(error) }
        }
    }

    internal fun chooseProvider(enabled: List<String>): String? =
        listOf("fused", LocationManager.NETWORK_PROVIDER, LocationManager.GPS_PROVIDER).firstOrNull { it in enabled }
    internal fun valid(latitude: Double, longitude: Double): Boolean =
        latitude.isFinite() && longitude.isFinite() && latitude in -90.0..90.0 && longitude in -180.0..180.0
}

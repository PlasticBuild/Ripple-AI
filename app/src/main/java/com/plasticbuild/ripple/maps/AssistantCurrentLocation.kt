package com.plasticbuild.ripple.maps

import android.Manifest
import android.app.KeyguardManager
import android.content.Context
import android.content.pm.PackageManager
import androidx.core.content.ContextCompat
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withTimeoutOrNull
import java.io.IOException

/** One app-owned foreground fix, not an online model or place-search request. */
internal object AssistantCurrentLocation {
    const val DISCLOSURE = "Allow one location fix to show your current location? This lookup stays on your phone and does not send your location to a search engine or AI. Opening the map uses your map provider. Android location permission is also required."
    private val polite = Regex("^(?:(?:please|can you|could you|would you|will you|I want you to)\\s+)+", RegexOption.IGNORE_CASE)
    private val unsafe = Regex("\\b(?:don't|do not|never|pretend|example|if|unless|when)\\b|[\\r\\n\\u0060;]", RegexOption.IGNORE_CASE)
    private val action = Regex("^(?:where am I|(?:what is|what's|where is|show|show me|tell me|find) my (?:current |present |GPS )?location|(?:show|tell) me where I am|use (?:the |my )?gps(?: tool)? to (?:show|find)(?: me)? my (?:current )?location)$", RegexOption.IGNORE_CASE)
    fun requested(text: String?): Boolean {
        val value = text?.trim()?.takeIf { it.length in 1..950 && it.none(Char::isISOControl) } ?: return false
        if (unsafe.containsMatchIn(value) || value.startsWith('"') || value.startsWith('“') || value.startsWith('\'')) return false
        return action.matches(polite.replaceFirst(value, "").trimEnd('.', '!', '?'))
    }
    suspend fun fix(context: Context, authorize: suspend (String) -> Boolean, status: (String?) -> Unit = {},
        locate: suspend () -> Pair<Double, Double>? = {
            if (!MapDeviceLocation.allowed(context)) throw IOException("Allow Android location access to show your current location.")
            MapDeviceLocation.current(context)?.let { it.latitude to it.longitude }
        }): MapPlace {
        requireUnlocked(context)
        if (!authorize(DISCLOSURE)) throw IOException("Location was not approved. No location was read or sent.")
        currentCoroutineContext().ensureActive(); requireUnlocked(context)
        status("Getting your current location…")
        val point = withTimeoutOrNull(8_000) { locate() }
            ?: throw IOException("No location fix was available. Check Location is on and try again.")
        currentCoroutineContext().ensureActive(); requireUnlocked(context)
        if (!MapDeviceLocation.valid(point.first, point.second)) throw IOException("The location fix was invalid. Try again.")
        val precise = ContextCompat.checkSelfPermission(context, Manifest.permission.ACCESS_FINE_LOCATION) == PackageManager.PERMISSION_GRANTED
        return MapPlace(point.first, point.second, if (precise) "Your current location" else "Your approximate location")
    }
    private fun requireUnlocked(context: Context) {
        if (context.getSystemService(KeyguardManager::class.java)?.isDeviceLocked == true)
            throw IOException("Unlock your phone before showing your current location.")
    }
}

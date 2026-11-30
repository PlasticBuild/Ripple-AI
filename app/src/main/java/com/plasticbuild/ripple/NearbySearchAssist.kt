package com.plasticbuild.ripple

import android.app.KeyguardManager
import android.content.Context
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withTimeoutOrNull
import com.plasticbuild.ripple.maps.AssistantPlaceLookup
import com.plasticbuild.ripple.maps.MapDeviceLocation
import java.io.IOException
import java.util.Locale
import kotlin.math.round

internal data class NearbySearchContext(val query: String, val reference: String)
/** Explicit named-source nearby text search only. No photos, geocoder or saved fix. */
internal object NearbySearchAssist {
    fun localQuery(history: List<LumoMessage>): String? {
        history.lastOrNull()?.takeIf { it.role == "user" && it.attachments.isEmpty() && it.displayText != null } ?: return null
        if (OnlineLookupIntent.preferredSource(history) == null) return null
        val requested = OnlineLookupIntent.task(history) ?: return null
        // Named cities retain their area and do not request device location.
        val place = AssistantPlaceLookup.query(requested) ?: return null
        return requested.takeIf { AssistantPlaceLookup.needsLocation(place) }
    }
    suspend fun prepare(context: Context, query: String, source: OnlineSource,
        authorize: (suspend (String) -> Boolean)?, status: (String?) -> Unit = {},
        locate: (suspend () -> Pair<Double, Double>?)? = null): NearbySearchContext {
        require(query.isNotBlank() && query.length <= AssistantHelpProtocol.MAX_TASK && query.none(Char::isISOControl))
        fun allowed() { requireAllowed(context, source); if (locate == null) DeviceConnectivity.requireOnline(context, "Nearby online search") }
        allowed()
        val disclosure = "Allow one location fix for this nearby search? Only an approximate area is added to your " +
            source.title + " search and shared with the selected online assistant. No background tracking. Android location permission is also required."
        if (authorize?.invoke(disclosure) != true) throw IOException("Location was not approved. Include a city in your question instead.")
        currentCoroutineContext().ensureActive(); allowed()
        status("Getting your approximate location for " + source.title + "…")
        val point = withTimeoutOrNull(8_000) {
            if (locate != null) locate() else {
                if (!MapDeviceLocation.allowed(context)) throw IOException("Allow Android location access, or include a city in your place question.")
                MapDeviceLocation.current(context)?.let { it.latitude to it.longitude }
            }
        } ?: throw IOException("No location fix was available. Include a city in your question.")
        currentCoroutineContext().ensureActive(); allowed()
        if (!MapDeviceLocation.valid(point.first, point.second)) throw IOException("The location fix was invalid. Include a city instead.")
        val area = String.format(Locale.ROOT, "%.2f,%.2f", round(point.first * 100) / 100, round(point.second * 100) / 100)
        return NearbySearchContext("$query near $area",
            "\n\nRipple obtained one approved approximate device location for this physical-place question: $area. " +
                "Use the requested " + source.title + " results for that area. Location is available for this request; " +
                "do not claim to lack GPS and do not invent nearest places, opening hours or distances when results do not verify them. " +
                "Do not repeat coordinates unless the user asks.")
    }
    private fun requireAllowed(context: Context, source: OnlineSource) {
        if (ChatRoutingSettings.localOnly(context)) throw IOException("Local only is on. Nearby online search stopped; nothing was sent.")
        if (!OnlineSourceSettings.allowed(context, source)) throw IOException(OnlineSourceSettings.unavailableMessage(source))
        if (context.getSystemService(KeyguardManager::class.java)?.isDeviceLocked == true)
            throw IOException("Unlock your phone before requesting a nearby online search.")
    }
}

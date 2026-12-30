/* Ripple / Maps integration. GPL-3.0-or-later. */
package com.plasticbuild.ripple.maps

import android.app.Activity
import android.content.ActivityNotFoundException
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.widget.Toast
import com.plasticbuild.ripple.R
import com.plasticbuild.ripple.LumoSupport
import com.plasticbuild.ripple.NativeSearchActivity
import com.plasticbuild.ripple.ExternalActivityGuard

internal object MapsBridge {
    /** Reuse Maps' existing MainActivity even when Ripple or another Maps screen is on top. */
    private fun mapsLaunchIntent(action: String) = Intent(action)
        .setPackage(MapsPlaceContract.MAPS_PACKAGE)
        .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP or Intent.FLAG_ACTIVITY_SINGLE_TOP)

    fun displayTitle(context: Context, place: MapPlace): String =
        place.label.ifBlank { place.query.ifBlank { context.getString(R.string.ripple_maps_selected_place) } }

    fun openIntent(place: MapPlace, navigate: Boolean) = MapsPlaceContract.write(
        mapsLaunchIntent(MapsPlaceContract.OPEN_PLACE), place,
        if (navigate) MapsPlaceContract.NAVIGATE else MapsPlaceContract.BROWSE)

    internal fun legacyIntent(place: MapPlace) = mapsLaunchIntent(Intent.ACTION_VIEW).setData(place.geoUri())

    internal class Destination internal constructor(request: Intent, val targetPackage: String?) {
        private val request = Intent(request)
        fun launchIntent(): Intent = Intent(request)
    }

    /** Resolve once, before acquiring a lease, so its package matches the exact launch. */
    fun resolve(activity: Activity, place: MapPlace, navigate: Boolean, chosenPackage: String? = null): Destination {
        val preferred = DefaultMapsApp.preferredIntent(activity, place.geoUri(),
            chosenPackage ?: DefaultMapsApp.selected(activity))
        if(preferred != null) {
            if(preferred.`package` == MapsPlaceContract.MAPS_PACKAGE) {
                val direct=openIntent(place,navigate)
                if(direct.resolveActivity(activity.packageManager) != null) return Destination(direct,MapsPlaceContract.MAPS_PACKAGE)
            }
            return Destination(preferred,preferred.`package`)
        }
        // An explicit tap authorizes one recipient only, even if the app was just removed.
        if (chosenPackage != null) throw ActivityNotFoundException("Selected maps app is unavailable")
        return resolve(place,navigate) { it.resolveActivity(activity.packageManager) }
    }

    internal fun resolve(place: MapPlace, navigate: Boolean, resolver: (Intent) -> ComponentName?): Destination {
        val requests = listOf(openIntent(place, navigate), legacyIntent(place), Intent(Intent.ACTION_VIEW, place.geoUri()))
        for (request in requests) {
            val component = resolver(request) ?: continue
            val chooser = component.packageName in setOf("android", "com.android.intentresolver") ||
                component.className.substringAfterLast('.').let { it == "ResolverActivity" || it == "ChooserActivity" }
            // Keep Android's chooser implicit: its eventual recipient is not known yet.
            // The host-task lease protects selection; do not guess an external package.
            return if (chooser) Destination(request, null)
                else Destination(Intent(request).setComponent(component), component.packageName)
        }
        throw ActivityNotFoundException("No map activity can handle this place")
    }

    /** Caller owns the single lease. Do not resolve again or acquire another one. */
    fun openOrThrow(activity: Activity, destination: Destination) {
        activity.startActivity(destination.launchIntent())
    }

    fun open(activity: Activity, place: MapPlace, navigate: Boolean) {
        var token: String? = null
        try {
            val destination = resolve(activity, place, navigate)
            token = ExternalActivityGuard.begin(activity, destination.targetPackage)
            openOrThrow(activity, destination)
            // ExternalActivityGuard releases on actual host resume/destruction, including recreation.
        }
        catch (_: ActivityNotFoundException) {
            ExternalActivityGuard.finish(activity, token)
            Toast.makeText(activity, R.string.ripple_maps_install_maps, Toast.LENGTH_LONG).show()
        }
        catch (_: Exception) {
            ExternalActivityGuard.finish(activity, token)
            Toast.makeText(activity, R.string.ripple_maps_open_failed, Toast.LENGTH_LONG).show()
        }
    }

    /** Empty initial selection cannot auto-submit. Only an explicit chat Send starts a request. */
    fun useInChat(activity: Activity, place: MapPlace) {
        val url = prepareDraft(activity, place)
        if (url == null) {
            Toast.makeText(activity, R.string.ripple_maps_pending_chat, Toast.LENGTH_LONG).show()
            return
        }
        NativeSearchActivity.open(activity, url)
    }

    internal fun prepareDraft(context: Context, place: MapPlace): String? {
        val url = LumoSupport.prepareLocalDraft(context)
        val chat = LumoSupport.conversation(url) ?: return null
        chat.draft = place.referenceText(displayTitle(context, place))
        return url
    }
}

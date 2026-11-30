package com.plasticbuild.ripple.maps

import android.app.Activity
import android.content.ActivityNotFoundException
import android.content.ComponentName
import android.content.Intent
import android.util.AtomicFile
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import com.plasticbuild.ripple.ExternalActivityGuard
import java.io.File

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class MapsBridgeRoutingTest {
    private val place = MapPlace(41.1, 29.0, "İstanbul & Harbor")
    private val maps = ComponentName("app.vela", "app.vela.MainActivity")
    private val other = ComponentName("org.test.maps", "org.test.maps.MapActivity")

    @Test fun preferredMapsResolvesOnceAndPreservesExplicitNavigationMode() {
        val seen = mutableListOf<Intent>()
        val route = MapsBridge.resolve(place, true) { seen += Intent(it); maps }
        assertEquals(1, seen.size)
        assertEquals("app.vela", route.targetPackage)
        val request = route.launchIntent()
        assertEquals(maps, request.component)
        assertEquals(MapsPlaceContract.OPEN_PLACE, request.action)
        assertEquals(MapsPlaceContract.NAVIGATE, request.getStringExtra(MapsPlaceContract.MODE))
        assertEquals(place, MapsPlaceContract.read(request))
    }

    @Test fun olderCompanionUsesItsGeoRouteAndSameResolvedPackage() {
        val seen = mutableListOf<Intent>()
        val route = MapsBridge.resolve(place, false) {
            seen += Intent(it)
            if (it.action == Intent.ACTION_VIEW) maps else null
        }
        assertEquals(2, seen.size)
        assertEquals("app.vela", route.targetPackage)
        assertEquals(maps, route.launchIntent().component)
        assertEquals(place.geoUri(), route.launchIntent().data)
        assertTrue(route.launchIntent().flags and Intent.FLAG_ACTIVITY_NEW_TASK != 0)
    }

    @Test fun defaultOtherMapIsPinnedAsBothLaunchAndGuardDestination() {
        val seen = mutableListOf<Intent>()
        val route = MapsBridge.resolve(place, false) {
            seen += Intent(it)
            if (it.`package` == null) other else null
        }
        assertEquals(3, seen.size)
        assertEquals("org.test.maps", route.targetPackage)
        assertEquals(other, route.launchIntent().component)
        assertEquals(place.geoUri(), route.launchIntent().data)
        assertEquals(0, route.launchIntent().flags)
        assertNull(route.launchIntent().extras)
    }

    @Test fun chooserKeepsUserChoiceImplicitWithoutGuessingAMapPackage() {
        for (chooser in listOf(ComponentName("android", "com.android.internal.app.ResolverActivity"),
            ComponentName("com.android.intentresolver", "com.android.intentresolver.ChooserActivity"),
            ComponentName("com.vendor.resolver", "com.vendor.resolver.ResolverActivity"))) {
            val route = MapsBridge.resolve(place, false) { if (it.`package` == null) chooser else null }
            assertNull(route.targetPackage)
            assertNull(route.launchIntent().component)
            assertNull(route.launchIntent().`package`)
            assertEquals(Intent.ACTION_VIEW, route.launchIntent().action)
            assertEquals(place.geoUri(), route.launchIntent().data)
        }
    }

    @Test fun noHandlerFailsBeforeAnyLeaseOrLaunchCanBeCreated() {
        var resolves = 0
        assertThrows(ActivityNotFoundException::class.java) {
            MapsBridge.resolve(place, false) { resolves++; null }
        }
        assertEquals(3, resolves)
    }

    @Test fun resolvedDestinationCannotBeChangedByMutatingReturnedIntent() {
        val route = MapsBridge.resolve(place, false) { maps }
        route.launchIntent().setComponent(other).setData(android.net.Uri.parse("geo:0,0"))
        assertEquals(maps, route.launchIntent().component)
        assertEquals(place, MapsPlaceContract.read(route.launchIntent()))
        assertEquals("app.vela", route.targetPackage)
    }

    class Host : Activity() {
        val launched = mutableListOf<Intent>()
        override fun startActivity(intent: Intent) { launched += Intent(intent) }
    }

    @Test fun launchingResolvedRouteDoesNotResolveAgainOrAcquireASecondLease() {
        val app = RuntimeEnvironment.getApplication()
        val record = File(app.noBackupFilesDir, "external-activity-leases.json")
        ExternalActivityGuard.resetForTest()
        AtomicFile(record).delete()
        val host = Robolectric.buildActivity(Host::class.java).setup()
        var notifications = 0
        val observer = ExternalActivityGuard.observeVisibility(Runnable { notifications++ })
        try {
            var resolves = 0
            val route = MapsBridge.resolve(place, false) { resolves++; if (it.`package` == null) other else null }
            val token = ExternalActivityGuard.begin(host.get(), route.targetPackage)
            MapsBridge.openOrThrow(host.get(), route)
            assertEquals(3, resolves)
            assertEquals(1, notifications)
            assertEquals(other, host.get().launched.single().component)
            val leases = JSONObject(record.readText()).getJSONArray("leases")
            assertEquals(1, leases.length())
            assertEquals(token, leases.getJSONObject(0).getString("token"))
            assertEquals("org.test.maps", leases.getJSONObject(0).getString("targetPackage"))
        } finally {
            observer.close()
            host.pause().stop().destroy()
            ExternalActivityGuard.resetForTest()
            AtomicFile(record).delete()
        }
    }
}

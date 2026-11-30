package com.plasticbuild.ripple.maps

import android.Manifest
import android.location.Location
import android.location.LocationManager
import android.os.Looper
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.async
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [29, 35], manifest = Config.NONE)
class MapLocationLifecycleTest {
    private val app get() = RuntimeEnvironment.getApplication()
    private val manager get() = app.getSystemService(LocationManager::class.java)
    @Before fun prepareApproximateProvider() {
        shadowOf(app).grantPermissions(Manifest.permission.ACCESS_COARSE_LOCATION)
        shadowOf(app).denyPermissions(Manifest.permission.ACCESS_FINE_LOCATION)
        shadowOf(manager).setProviderEnabled("fused", false)
        shadowOf(manager).setProviderEnabled("gps", false)
        shadowOf(manager).setProviderEnabled("network", true)
    }

    @Test(timeout = 10_000) fun oneExplicitFixSupportsApproximatePermissionAndUnsubscribes() = runBlocking {
        val request = async(start = CoroutineStart.UNDISPATCHED) { MapDeviceLocation.current(app) }
        val fix = Location("network").apply { latitude=41.0; longitude=29.0; accuracy=1_000f }
        shadowOf(manager).simulateLocation(fix)
        shadowOf(Looper.getMainLooper()).idle()
        assertEquals(41.0, request.await()!!.latitude, 0.0)
        assertTrue(shadowOf(manager).getLocationUpdateListeners("network").isEmpty())
    }

    @Test(timeout = 10_000) fun cancellingTheForegroundTaskReleasesAllRequestsAndRejectsLateFix() = runBlocking {
        val request = async(start = CoroutineStart.UNDISPATCHED) { MapDeviceLocation.current(app) }
        assertFalse(request.isCompleted)
        request.cancel(); request.join()
        assertTrue(shadowOf(manager).getLocationUpdateListeners("network").isEmpty())
        shadowOf(manager).simulateLocation(Location("network").apply { latitude=41.0; longitude=29.0 })
        shadowOf(Looper.getMainLooper()).idle()
        assertTrue(request.isCancelled)
    }
}

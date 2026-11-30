package com.plasticbuild.ripple

import android.net.ConnectivityManager
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config

/** A missing connection is detected before consent/GPS or a live transport. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], manifest = Config.NONE)
class OfflineToolsGuardTest {
    private val app get() = RuntimeEnvironment.getApplication()
    @Before fun disconnect() {
        app.getSharedPreferences("circle_custom", 0).edit().clear().commit()
        assertTrue(EngineSupport.setEnabled(app, "Google", true))
        OnlineSourceSettings.setEnabled(app, OnlineSource.GOOGLE, true)
        shadowOf(app.getSystemService(ConnectivityManager::class.java)).setActiveNetworkInfo(null)
        assertEquals(false, DeviceConnectivity.read(app).internet)
    }

    @Test fun liveWeatherFailsBeforeAskingForLocation() = runBlocking {
        var asked = false
        val failure = runCatching { WeatherAssist.prepare(app, "weather today", null, { asked = true; true }) }.exceptionOrNull()
        assertFalse(asked)
        assertTrue(failure?.message.orEmpty().contains("needs an internet connection"))
        assertTrue(failure?.message.orEmpty().contains("Nothing was sent"))
    }

    @Test fun liveNearbySearchFailsBeforeAskingForLocation() = runBlocking {
        var asked = false
        val failure = runCatching { NearbySearchAssist.prepare(app, "nearest pharmacy", OnlineSource.GOOGLE,
            { asked = true; true }) }.exceptionOrNull()
        assertFalse(asked)
        assertTrue(failure?.message.orEmpty().contains("needs an internet connection"))
    }

    @Test fun liveTextSearchFailsClearlyWhileInjectedFixtureTransportStillRuns() = runBlocking {
        val failure = runCatching { OnlineSourceSearch.lookup(app, "fixture question", OnlineSource.GOOGLE) }.exceptionOrNull()
        assertTrue(failure?.message.orEmpty().contains("needs an internet connection"))
        var fetched = false
        OnlineSourceSearch.lookup(app, "fixture question", OnlineSource.GOOGLE, fetch = { _, _ -> fetched = true; emptyList() })
        assertTrue(fetched)
    }
}

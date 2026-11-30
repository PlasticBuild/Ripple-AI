package com.plasticbuild.ripple.maps
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
@RunWith(RobolectricTestRunner::class)
@Config(sdk=[35], manifest=Config.NONE)
class AiLocationSettingsTest {
    private val app=RuntimeEnvironment.getApplication()
    @Test fun locationAlwaysAsksByDefaultAndExplicitOptInCanBeRevoked() {
        app.getSharedPreferences("circle_custom",0).edit().remove(AiLocationSettings.KEY).commit()
        assertFalse(AiLocationSettings.automatic(app))
        AiLocationSettings.setAutomatic(app,true); assertTrue(AiLocationSettings.automatic(app))
        AiLocationSettings.setAutomatic(app,false); assertFalse(AiLocationSettings.automatic(app))
    }
    @Test fun onlyExplicitNearbyQueriesNeedDeviceLocation() {
        assertTrue(AssistantPlaceLookup.needsLocation("cafes near me"))
        assertTrue(AssistantPlaceLookup.needsLocation("shops nearby"))
        assertFalse(AssistantPlaceLookup.needsLocation("cafes in Paris"))
        assertFalse(AssistantPlaceLookup.needsLocation("Eiffel Tower"))
    }
    @Test fun missingConsentBlocksAllNearbyTransportBeforeGps()=kotlinx.coroutines.runBlocking {
        com.plasticbuild.ripple.ChatRoutingSettings.setLocalOnly(app,false)
        var requests=0
        val failure=runCatching { AssistantPlaceLookup.lookup(app,"cafes near me") { requests++; emptyList() } }.exceptionOrNull()
        assertNotNull(failure);assertTrue(failure!!.message!!.contains("not approved")); assertEquals(0,requests)
    }
}

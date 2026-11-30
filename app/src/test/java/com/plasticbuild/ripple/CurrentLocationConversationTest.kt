package com.plasticbuild.ripple

import android.Manifest
import android.location.Location
import android.location.LocationManager
import android.os.Looper
import kotlinx.coroutines.*
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import com.plasticbuild.ripple.maps.AssistantPlaceLookup

/** Real chat submission/consent/GPS path with synthetic coordinates; no model or network. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], manifest = Config.NONE)
class CurrentLocationConversationTest {
    private val app get() = RuntimeEnvironment.getApplication()
    private val manager get() = app.getSystemService(LocationManager::class.java)
    @Before fun reset() {
        app.getSharedPreferences("circle_custom",0).edit().clear().commit()
        ForegroundReplyFixture.pin(app)
        ChatRoutingSettings.setLocalOnly(app,true)
        shadowOf(app).grantPermissions(Manifest.permission.ACCESS_COARSE_LOCATION)
        shadowOf(app).denyPermissions(Manifest.permission.ACCESS_FINE_LOCATION)
        shadowOf(manager).setProviderEnabled("fused",false)
        shadowOf(manager).setProviderEnabled("gps",false)
        shadowOf(manager).setProviderEnabled("network",true)
    }
    private fun chat(provider: ChatProvider) = LumoConversation(app,null,null,homeChat=true,provider=provider,
        completion=ChatCompletionBackend { _,_,_,_,_->error("Current location must not invoke any AI") },
        placeLookup={ _,_->error("Current location must not contact a place search service") })
    private fun runMainTest(block: suspend CoroutineScope.() -> Unit) = runBlocking {
        val work=CoroutineScope(SupervisorJob()+Dispatchers.Main.immediate)
        val result=work.async(start=CoroutineStart.UNDISPATCHED) { block() }
        try {
            withTimeout(15_000) {
                while(!result.isCompleted) { shadowOf(Looper.getMainLooper()).idleFor(java.time.Duration.ofMillis(10)); delay(5) }
            }
            result.await()
        } finally { work.cancel() }
    }
    private suspend fun waitUntil(condition: () -> Boolean) {
        withTimeout(5_000) { while(!condition()) delay(1) }
    }
    @Test fun localProviderUsesOneApprovedFixUnderLocalOnly() = runMainTest { assertUsesOneFix(ChatProvider.LOCAL) }
    @Test fun onlineProviderUsesOneApprovedLocalFixWithoutInvokingTheProvider() = runMainTest { assertUsesOneFix(ChatProvider.LUMO) }
    private suspend fun assertUsesOneFix(provider: ChatProvider) {
        val owner=chat(provider)
        try {
            assertTrue(owner.send("Where is my current location?"))
            waitUntil { owner.locationConsentPending }
            assertTrue(owner.locationConsentDescription.contains("Opening the map"))
            owner.approveLocationOnce(true)
            waitUntil { shadowOf(manager).getLocationUpdateListeners("network").isNotEmpty() }
            shadowOf(manager).simulateLocation(Location("network").apply { latitude=42.361234;longitude=-71.061234;accuracy=1_000f })
            waitUntil { !owner.busy }
            assertNull(owner.error)
            val reply=owner.messages.last()
            assertEquals("assistant",reply.role);assertEquals(listOf("Maps"),reply.tools)
            assertEquals("A device fix must require an explicit map tap before tile loading", AssistantPlaceLookup.DEVICE_LOCATION_ATTACHMENT, reply.attachments.single().name)
            val point=AssistantPlaceLookup.places(reply.attachments.single()).single()
            assertEquals(42.361234,point.latitude!!,0.0);assertEquals(-71.061234,point.longitude!!,0.0)
            assertTrue(shadowOf(manager).getLocationUpdateListeners("network").isEmpty())
            assertNull(owner.onlineConsentPending);assertTrue(ChatRoutingSettings.localOnly(app))
        } finally { owner.close() }
    }
    @Test fun decliningCurrentLocationLeavesTheTurnWithoutReadingGpsOrCallingAnAi() = runMainTest {
        val owner=chat(ChatProvider.LUMO)
        try {
            assertTrue(owner.send("Where am I?"));waitUntil { owner.locationConsentPending }
            owner.approveLocationOnce(false);waitUntil { !owner.busy }
            assertTrue(owner.error.orEmpty().contains("not approved"))
            assertFalse(owner.messages.any { it.role=="assistant" })
            assertTrue(shadowOf(manager).getLocationUpdateListeners("network").isEmpty())
        } finally { owner.close() }
    }
    @Test fun stoppingLocationTurnRejectsALateFixAndReleasesGpsListener() = runMainTest {
        val owner=chat(ChatProvider.LOCAL)
        try {
            assertTrue(owner.send("Show my current location"));waitUntil { owner.locationConsentPending }
            owner.approveLocationOnce(true)
            waitUntil { shadowOf(manager).getLocationUpdateListeners("network").isNotEmpty() }
            owner.stop();waitUntil { shadowOf(manager).getLocationUpdateListeners("network").isEmpty() }
            shadowOf(manager).simulateLocation(Location("network").apply { latitude=42.0;longitude=-71.0 })
            assertFalse(owner.messages.any { it.role=="assistant" });assertFalse(owner.busy)
        } finally { owner.close() }
    }
}

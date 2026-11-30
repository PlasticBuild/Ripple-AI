package com.plasticbuild.ripple.maps

import android.Manifest
import android.app.KeyguardManager
import kotlinx.coroutines.*
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import com.plasticbuild.ripple.ChatRoutingSettings
import java.io.IOException

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], manifest = Config.NONE)
class AssistantCurrentLocationTest {
    private val app get() = RuntimeEnvironment.getApplication()
    @Before fun reset() { app.getSharedPreferences("circle_custom",0).edit().clear().commit() }
    @Test fun onlyDirectPositiveLocationActionsAreRecognized() {
        listOf("Where am I?", "Where is my current location?", "What is my current location?", "Can you show me my current location?",
            "Use the GPS tool to show my location", "Show me where I am").forEach { assertTrue(it,AssistantCurrentLocation.requested(it)) }
        listOf("Don't show my current location", "If I ask where am I, explain it", "\"Where am I?\"",
            "Where am I in this photo?", "Explain GPS location", "Where is the nearest Dunkin?",
            "Show this text: where am I", "Show the location", "Example: what is my location?").forEach { assertFalse(it,AssistantCurrentLocation.requested(it)) }
    }
    @Test fun localOnlyPermitsOneApprovedFixAndNoOnlineRequest() = runBlocking {
        ChatRoutingSettings.setLocalOnly(app,true); var approvals=0; var fixes=0
        val point=AssistantCurrentLocation.fix(app,authorize={ approvals++; assertTrue(it.contains("stays on your phone")); true },
            locate={ fixes++; 42.361234 to -71.061234 })
        assertEquals(1,approvals); assertEquals(1,fixes); assertEquals(42.361234,point.latitude!!,0.0)
        assertEquals(listOf(point),AssistantPlaceLookup.places(AssistantPlaceLookup.attachment(listOf(point))))
        assertTrue(ChatRoutingSettings.localOnly(app))
    }
    @Test fun refusalDoesNotReadAFixAndInvalidFixCannotCreateACard() = runBlocking {
        var fixes=0
        assertTrue(runCatching { AssistantCurrentLocation.fix(app,{ false },locate={ fixes++; 1.0 to 2.0 }) }.exceptionOrNull() is IOException)
        assertEquals(0,fixes)
        assertTrue(runCatching { AssistantCurrentLocation.fix(app,{ true },locate={ Double.NaN to 2.0 }) }.exceptionOrNull() is IOException)
    }
    @Test fun cancellationReleasesThePendingRequest() = runBlocking {
        val started=CompletableDeferred<Unit>(); var released=false
        val task=async(start=CoroutineStart.UNDISPATCHED) { AssistantCurrentLocation.fix(app,{ true },locate={
            try { started.complete(Unit); awaitCancellation() } finally { released=true }
        }) }
        started.await(); task.cancelAndJoin(); assertTrue(released); assertTrue(task.isCancelled)
    }
    @Test fun lockedDeviceDoesNotAskForConsentOrReadLocation() = runBlocking {
        val keyguard=shadowOf(app.getSystemService(KeyguardManager::class.java))
        keyguard.setIsDeviceLocked(true)
        try {
            assertTrue(runCatching { AssistantCurrentLocation.fix(app,
                { error("No prompt while locked") },locate={ error("No fix while locked") }) }.exceptionOrNull() is IOException)
        } finally { keyguard.setIsDeviceLocked(false) }
    }
    @Test fun appConsentDoesNotReplaceAndroidLocationPermission() = runBlocking {
        shadowOf(app).denyPermissions(Manifest.permission.ACCESS_COARSE_LOCATION,Manifest.permission.ACCESS_FINE_LOCATION)
        assertTrue(runCatching { AssistantCurrentLocation.fix(app,{ true }) }.exceptionOrNull() is IOException)
    }
}

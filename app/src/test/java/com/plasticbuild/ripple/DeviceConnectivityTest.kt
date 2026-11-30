package com.plasticbuild.ripple

import android.provider.Settings
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], manifest = Config.NONE)
class DeviceConnectivityTest {
    @Test fun directLocalOfflineQuestionsNeedNoModel() {
        val app = RuntimeEnvironment.getApplication()
        val local = ProviderRecord("local", "Local AI", ProviderKind.LOCAL)
        listOf("Can you work when my phone is in airplane mode?", "Do you work offline?",
            "Will local AI work in airplane mode?", "How does Ripple work without internet?",
            "Are you able to respond offline?").forEach { question ->
            val reply = LocalAssistantCapabilities.capabilityReply(app, local,
                listOf(LumoMessage("user", question)), false)
            assertTrue(question, reply.orEmpty().contains("installed Local AI model works"))
        }
    }

    @Test fun quotedOfflineReferencesAndOtherTasksAreNotIntercepted() {
        val app = RuntimeEnvironment.getApplication()
        val local = ProviderRecord("local", "Local AI", ProviderKind.LOCAL)
        listOf("Can you translate 'Can local AI work offline?'",
            "Can you explain why the sentence \"AI works offline\" is ungrammatical?",
            "Does the claim 'local AI works offline' follow from this argument?",
            "Can you work offline? Translate that question into Turkish.",
            "How would an offline AI assistant affect internet access?").forEach { question ->
            assertNull(question, LocalAssistantCapabilities.capabilityReply(app, local,
                listOf(LumoMessage("user", question)), false))
        }
    }
    @Test fun airplaneWithWifiDoesNotClaimInternetIsImpossible() {
        val reply = LocalAssistantCapabilities.offlineReply(ConnectivitySnapshot(true, true, true, true))
        assertTrue(reply.contains("Local AI model works"))
        assertTrue(reply.contains("Wi-Fi can stay enabled"))
        assertFalse(reply.contains("no internet-capable connection"))
    }

    @Test fun disconnectedAndUnknownStatesAreDistinctAndDoNotPromiseOnlineTools() {
        val offline = LocalAssistantCapabilities.offlineReply(ConnectivitySnapshot(true, false, false, false))
        assertTrue(offline.contains("no internet-capable connection"))
        assertTrue(offline.contains("usual approval"))
        val unknown = LocalAssistantCapabilities.offlineReply(ConnectivitySnapshot(null, null, null, null))
        assertTrue(unknown.contains("couldn't verify"))
        assertFalse(unknown.contains("no internet-capable connection"))
        assertTrue(ConnectivitySnapshot(false, true, true, false).promptStatus().contains("internet-capable, unverified"))
        assertFalse(ConnectivitySnapshot(false, true, true, false).promptStatus().contains("Android-validated"))
    }

    @Test fun requestTimeReadObservesCurrentAirplaneSettingWithoutChangingIt() {
        val app = RuntimeEnvironment.getApplication()
        Settings.Global.putInt(app.contentResolver, Settings.Global.AIRPLANE_MODE_ON, 1)
        assertEquals(true, DeviceConnectivity.read(app).airplane)
        Settings.Global.putInt(app.contentResolver, Settings.Global.AIRPLANE_MODE_ON, 0)
        assertEquals(false, DeviceConnectivity.read(app).airplane)
        assertEquals(0, Settings.Global.getInt(app.contentResolver, Settings.Global.AIRPLANE_MODE_ON))
    }
}

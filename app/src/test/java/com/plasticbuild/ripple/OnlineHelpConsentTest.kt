package com.plasticbuild.ripple

import kotlinx.coroutines.*
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import java.io.IOException

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], manifest = Config.NONE)
class OnlineHelpConsentTest {
    private val app get() = RuntimeEnvironment.getApplication()
    @Before fun reset() { app.getSharedPreferences("circle_custom", 0).edit().clear().commit() }

    @Test fun enabledLegacyHelperWithoutUiFailsClosed() = runBlocking {
        AssistantHelpSettings.setOnlineEnabled(app, true)
        val failure = runCatching { OnlineHelpConsent.requireApproval(app, ChatProvider.LUMO, null) }.exceptionOrNull()
        assertTrue(failure is IOException)
        assertTrue(failure!!.message!!.contains("Nothing was sent"))
    }
    @Test fun declinedConsentNeverReachesTransport() = runBlocking {
        var sent = false
        val failure = runCatching {
            OnlineHelpConsent.requireApproval(app, ChatProvider.LUMO) { false }
            sent = true
        }.exceptionOrNull()
        assertTrue(failure is IOException); assertFalse(sent)
    }
    @Test fun approvalNamesActualDestinationAndDoesNotPersist() = runBlocking {
        var approvals = 0
        repeat(2) {
            OnlineHelpConsent.requireApproval(app, ChatProvider.LUMO) { helper ->
                assertEquals(ChatProvider.LUMO, helper); approvals++; true
            }
        }
        assertEquals(2, approvals); assertTrue(AssistantHelpSettings.askBeforeOnline(app))
    }
    @Test fun automaticConsentOptOutStillObeysLocalOnly() = runBlocking {
        AssistantHelpSettings.setAskBeforeOnline(app, false)
        OnlineHelpConsent.requireApproval(app, ChatProvider.LUMO, null)
        ChatRoutingSettings.setLocalOnly(app, true)
        assertTrue(runCatching { OnlineHelpConsent.requireApproval(app, ChatProvider.LUMO) { fail("Must not ask"); true } }.exceptionOrNull() is IOException)
    }
    @Test fun switchingToLocalOnlyDuringApprovalPreventsSending() = runBlocking {
        var sent = false
        assertTrue(runCatching {
            OnlineHelpConsent.requireApproval(app, ChatProvider.LUMO) { ChatRoutingSettings.setLocalOnly(app, true); true }
            sent = true
        }.exceptionOrNull() is IOException)
        assertFalse(sent)
    }
    @Test fun cancellationWhileAskingNeverContinues() = runBlocking {
        val entered = CompletableDeferred<Unit>(); val pending = CompletableDeferred<Boolean>()
        var sent = false
        val turn = launch {
            OnlineHelpConsent.requireApproval(app, ChatProvider.LUMO) { entered.complete(Unit); pending.await() }
            sent = true
        }
        entered.await(); turn.cancelAndJoin(); pending.complete(true)
        assertFalse(sent)
    }
}

package com.plasticbuild.ripple

import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import org.robolectric.annotation.LooperMode

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
@LooperMode(LooperMode.Mode.PAUSED)
class AssistantRecoveryOwnerTest {
    private val app = RuntimeEnvironment.getApplication()
    @Before fun reset() { app.getSharedPreferences("circle_custom", 0).edit().clear().commit() }

    @Test fun explicitOwnersAreUniqueAndLeaveNoAmbientCapability() = runBlocking<Unit> {
        var first = 0L
        AssistantRecoveryOwner.run(app, { true }) {
            val owner = requireNotNull(currentCoroutineContext()[AssistantRecoveryOwner])
            first = owner.turnId
            assertTrue(owner.current().ownerCurrent)
        }
        assertNull(currentCoroutineContext()[AssistantRecoveryOwner])
        AssistantRecoveryOwner.run(app, { true }) {
            assertTrue(requireNotNull(currentCoroutineContext()[AssistantRecoveryOwner]).turnId > first)
        }
    }

    @Test fun policyTightenThenRelaxStillInvalidatesTheOldSnapshot() = runBlocking<Unit> {
        AssistantRecoveryOwner.run(app, { true }) {
            val owner = requireNotNull(currentCoroutineContext()[AssistantRecoveryOwner])
            val before = owner.current()
            ChatRoutingSettings.setLocalOnly(app, true)
            android.os.Looper.getMainLooper().let { org.robolectric.Shadows.shadowOf(it).idle() }
            ChatRoutingSettings.setLocalOnly(app, false)
            android.os.Looper.getMainLooper().let { org.robolectric.Shadows.shadowOf(it).idle() }
            assertNotEquals(before.policyFingerprint, owner.current().policyFingerprint)
        }
    }

    @Test fun supersededOwnerAndLocalOnlyCannotBeEligible() = runBlocking<Unit> {
        AssistantHelpSettings.setOnlineEnabled(app, true)
        AssistantRecoveryOwner.run(app, { false }) {
            assertFalse(requireNotNull(currentCoroutineContext()[AssistantRecoveryOwner]).current().eligible)
        }
        ChatRoutingSettings.setLocalOnly(app, true)
        AssistantRecoveryOwner.run(app, { true }) {
            assertFalse(requireNotNull(currentCoroutineContext()[AssistantRecoveryOwner]).current().eligible)
        }
    }

    @Test fun explicitAlwaysAllowDoesNotRevokeButAskingAgainDoes() = runBlocking<Unit> {
        AssistantRecoveryOwner.run(app, { true }) {
            val owner = requireNotNull(currentCoroutineContext()[AssistantRecoveryOwner])
            val before = owner.current().policyFingerprint
            AssistantHelpSettings.setAskBeforeOnline(app, false)
            org.robolectric.Shadows.shadowOf(android.os.Looper.getMainLooper()).idle()
            assertEquals(before, owner.current().policyFingerprint)
            AssistantHelpSettings.setAskBeforeOnline(app, true)
            org.robolectric.Shadows.shadowOf(android.os.Looper.getMainLooper()).idle()
            assertNotEquals(before, owner.current().policyFingerprint)
        }
    }

    @Test fun effectiveLumoModelChangeInvalidatesBeforePreferenceListenerRuns() = runBlocking<Unit> {
        AssistantRecoveryOwner.run(app, { true }) {
            val owner = requireNotNull(currentCoroutineContext()[AssistantRecoveryOwner])
            val before = owner.current().policyFingerprint
            val after = withContext(Dispatchers.Default) {
                LumoModelSettings.set(app, LumoModel.MAX)
                owner.current().policyFingerprint
            }
            assertNotEquals(before, after)
        }
    }

    @Test fun realGateResumeAndModelMigrationDoNotRevokeTheRecoverySnapshot() = runBlocking<Unit> {
        val settings = app.getSharedPreferences("circle_custom", 0)
        var paused = false
        val gate = LocalAiRequestGate { value ->
            paused = value
            settings.edit().putBoolean("local_ai_stopped", value).apply()
        }
        AssistantRecoveryOwner.run(app, { true }) {
            val owner = requireNotNull(currentCoroutineContext()[AssistantRecoveryOwner])
            val before = owner.current().policyFingerprint
            gate.operation(explicitUser = true) {
                assertFalse(paused)
                // This is the production first-use migration, not a copied write.
                LocalModelManager.selectedProfile(app)
                org.robolectric.Shadows.shadowOf(android.os.Looper.getMainLooper()).idle()
                assertEquals(before, owner.current().policyFingerprint)
            }
        }
        assertTrue(settings.contains("local_ai_stopped"))
        assertTrue(settings.contains("local_ai_model_profile"))
    }

    @Test fun resumedRealGateAdmitsBudgetAndKeepsOneNormallyApprovedHelperInItsTicket() = runBlocking<Unit> {
        val settings = app.getSharedPreferences("circle_custom", 0)
        AssistantHelpSettings.setOnlineEnabled(app, true)
        var paused = false; var approvals = 0; var helpers = 0; var resumes = 0
        val gate = LocalAiRequestGate { value ->
            paused = value
            if (!value) resumes++
            settings.edit().putBoolean("local_ai_stopped", value).apply()
        }
        gate.stop()
        assertTrue(paused)
        AssistantRecoveryOwner.run(app, { true }) {
            val owner = requireNotNull(currentCoroutineContext()[AssistantRecoveryOwner])
            val result = gate.operation(explicitUser = true) {
                AssistantPrimaryRecovery.complete(ChatProvider.LOCAL, owner, true,
                    listOf(LumoMessage("user", "What is an apple?")), { paused }, { false },
                    AssistantHelpRecoveryBackend { request, recheck ->
                        gate.continueOperation {
                            OnlineHelpConsent.requireApproval(app, request.provider) { approvals++; true }
                            recheck(); helpers++; "An apple is a fruit."
                        }
                    }, {}, primary = { budget ->
                        assertNotNull("Resume must precede recovery admission", budget)
                        assertEquals(owner.turnId, budget!!.acceptedTurnId)
                        // Inherited local work must not write pause state again.
                        gate.operation(explicitUser = true) {
                            org.robolectric.Shadows.shadowOf(android.os.Looper.getMainLooper()).idle()
                            throw LocalInferenceFailure.fromWorker(RustInferenceWorkerFailure(11, 9,
                                RustInferenceFailureKind.DEADLINE, RustInferenceWorkerProtocol.TIMEOUT,
                                RustInferenceRetirementProof.TERMINAL), 9, owner.turnId)
                        }
                    })
            }
            assertEquals("An apple is a fruit.", result)
        }
        assertEquals(1, resumes); assertEquals(1, approvals); assertEquals(1, helpers)
        assertTrue(AssistantHelpSettings.askBeforeOnline(app))
    }

    @Test fun stopDuringRealGateOwnedRecoveryCancelsHelperAndCannotPublishOrResumeOldTurn() = runBlocking<Unit> {
        val settings = app.getSharedPreferences("circle_custom", 0)
        AssistantHelpSettings.setOnlineEnabled(app, true)
        var paused = false; var published = 0; var helperCancelled = false
        val gate = LocalAiRequestGate { value ->
            paused = value
            settings.edit().putBoolean("local_ai_stopped", value).apply()
        }
        val helperEntered = kotlinx.coroutines.CompletableDeferred<Unit>()
        val turn = async {
            AssistantRecoveryOwner.run(app, { true }) {
                val owner = requireNotNull(currentCoroutineContext()[AssistantRecoveryOwner])
                gate.operation(explicitUser = true) {
                    AssistantPrimaryRecovery.complete(ChatProvider.LOCAL, owner, true,
                        listOf(LumoMessage("user", "What is an apple?")), { paused }, { false },
                        AssistantHelpRecoveryBackend { _, recheck ->
                            gate.continueOperation {
                                recheck(); helperEntered.complete(Unit)
                                try { kotlinx.coroutines.awaitCancellation() }
                                finally { helperCancelled = true }
                            }
                        }, { published++ }, primary = {
                            org.robolectric.Shadows.shadowOf(android.os.Looper.getMainLooper()).idle()
                            throw LocalInferenceFailure.fromWorker(RustInferenceWorkerFailure(11, 9,
                                RustInferenceFailureKind.DEADLINE, RustInferenceWorkerProtocol.TIMEOUT,
                                RustInferenceRetirementProof.TERMINAL), 9, owner.turnId)
                        })
                }
            }
        }
        kotlinx.coroutines.withTimeout(5_000) { helperEntered.await() }
        gate.stop()
        kotlinx.coroutines.withTimeout(5_000) { turn.join() }
        assertTrue(turn.isCancelled); assertTrue(helperCancelled); assertTrue(paused)
        assertEquals(0, published)
        assertTrue(runCatching { gate.continueOperation { fail("Old helper resumed") } }.exceptionOrNull()
            is kotlinx.coroutines.CancellationException)
    }
}

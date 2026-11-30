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
class AssistantPrimaryRecoveryTest {
    private val app get() = RuntimeEnvironment.getApplication()
    private val history = listOf(LumoMessage("user", "What is an apple?"))
    private fun snapshot() = AssistantHelpRecoverySnapshot(7, "turn7:policy1", ChatProvider.LUMO, true, true, true)
    private fun failure(turn: Long? = 7, proof: RustInferenceRetirementProof? = RustInferenceRetirementProof.TERMINAL,
        kind: RustInferenceFailureKind = RustInferenceFailureKind.DEADLINE,
        code: Int? = RustInferenceWorkerProtocol.TIMEOUT) = LocalInferenceFailure.fromWorker(
        RustInferenceWorkerFailure(11, 9, kind, code, proof), 9, turn)
    @Before fun reset() { app.getSharedPreferences("circle_custom", 0).edit().clear().commit() }

    @Test fun ownedDeadlineIsReachableAndReplacesPartialWithOneNormallyApprovedHelper() = runBlocking<Unit> {
        var calls = 0; var approvals = 0; var primaryCalls = 0
        var shown = "Partial local answer"
        val owner = AssistantRecoveryOwner(7, ::snapshot)
        val result = AssistantPrimaryRecovery.complete(ChatProvider.LOCAL, owner, true, history, { false }, { false },
            AssistantHelpRecoveryBackend { request, recheck ->
                assertEquals(AssistantHelpPhase.HELPER, request.phase)
                assertEquals(ChatProvider.LUMO, request.provider)
                assertNull(currentCoroutineContext()[LocalInferenceBudget])
                OnlineHelpConsent.requireApproval(app, request.provider) { approvals++; true }
                recheck(); calls++
                "An apple is a fruit."
            }, { shown = it }, primary = { budget ->
                primaryCalls++
                assertEquals(7L, budget!!.acceptedTurnId)
                assertEquals(1L, budget.workerTimeoutMs)
                val expired = runCatching { awaitInferenceOwnDeadline(1) { awaitCancellation() } }.exceptionOrNull()
                assertTrue(expired is InferenceOwnDeadline)
                currentCoroutineContext().ensureActive()
                // Only the matching authenticated terminal establishes retirement.
                throw failure()
            }, localBudgetMs = 1)
        assertEquals("An apple is a fruit.", result); assertEquals(result, shown)
        assertEquals(1, primaryCalls); assertEquals(1, calls); assertEquals(1, approvals)
        assertTrue(AssistantHelpSettings.askBeforeOnline(app))
    }

    @Test fun typedFailureWithoutJoinOrMatchingTurnAndCancelledTerminalsNeverRecover() = runBlocking<Unit> {
        val failures = listOf(failure(proof = null), failure(turn = 6), failure(turn = null),
            failure(kind = RustInferenceFailureKind.CANCELLED, code = RustInferenceWorkerProtocol.CANCELLED),
            failure(kind = RustInferenceFailureKind.DEADLINE, code = RustInferenceWorkerProtocol.CANCELLED),
            failure(kind = RustInferenceFailureKind.INVALID_RESPONSE))
        for (expected in failures) {
            val actual = runCatching {
                AssistantPrimaryRecovery.complete(ChatProvider.LOCAL, AssistantRecoveryOwner(7, ::snapshot), true,
                    history, { false }, { false }, AssistantHelpRecoveryBackend { _, _ -> error("Unproven send") },
                    { fail("Unproven publication") }, primary = { throw expected })
            }.exceptionOrNull()
            assertSame(expected, actual)
        }
    }

    @Test fun actualBinderDeathCanRecoverButOnlyOnceWithoutLocalFinal() = runBlocking<Unit> {
        var helperCalls = 0; var primaryCalls = 0
        val result = AssistantPrimaryRecovery.complete(ChatProvider.LOCAL, AssistantRecoveryOwner(7, ::snapshot), true,
            history, { false }, { false }, AssistantHelpRecoveryBackend { _, recheck ->
                recheck(); helperCalls++; "A fruit."
            }, {}, primary = {
                primaryCalls++
                throw failure(proof = RustInferenceRetirementProof.BINDER_DEATH,
                    kind = RustInferenceFailureKind.INFERENCE_FAILURE, code = null)
            })
        assertEquals("A fruit.", result); assertEquals(1, helperCalls); assertEquals(1, primaryCalls)
    }

    @Test fun stopAndCancellationDoNotStartRecovery() = runBlocking<Unit> {
        var stopped = false
        val expected = failure()
        assertSame(expected, runCatching {
            AssistantPrimaryRecovery.complete(ChatProvider.LOCAL, AssistantRecoveryOwner(7, ::snapshot), true,
                history, { stopped }, { false }, AssistantHelpRecoveryBackend { _, _ -> error("Stopped send") }, {},
                primary = { stopped = true; throw expected })
        }.exceptionOrNull())
        val entered = CompletableDeferred<Unit>(); var calls = 0
        val turn = async {
            AssistantPrimaryRecovery.complete(ChatProvider.LOCAL, AssistantRecoveryOwner(7, ::snapshot), true,
                history, { false }, { false }, AssistantHelpRecoveryBackend { _, _ -> calls++; "Forbidden" }, {},
                primary = { entered.complete(Unit); awaitCancellation() })
        }
        entered.await(); turn.cancelAndJoin(); assertTrue(turn.isCancelled); assertEquals(0, calls)
    }

    @Test fun changedPolicyDuringLocalWorkAndPriorHelperAttemptBlockNewHelper() = runBlocking<Unit> {
        for (alreadyUsed in listOf(false, true)) {
            var current = snapshot()
            val expected = failure()
            assertSame(expected, runCatching {
                AssistantPrimaryRecovery.complete(ChatProvider.LOCAL, AssistantRecoveryOwner(7) { current }, true,
                    history, { false }, { alreadyUsed }, AssistantHelpRecoveryBackend { _, _ -> error("Changed send") }, {},
                    primary = {
                        if (!alreadyUsed) current = current.copy(policyFingerprint = "turn7:policy2")
                        throw expected
                    })
            }.exceptionOrNull())
        }
    }

    @Test fun consentSuspensionRechecksOwnerBeforeAnyOutboundSend() = runBlocking<Unit> {
        var current = snapshot(); var sends = 0
        val actual = runCatching {
            AssistantPrimaryRecovery.complete(ChatProvider.LOCAL, AssistantRecoveryOwner(7) { current }, true,
                history, { false }, { false }, AssistantHelpRecoveryBackend { request, recheck ->
                    OnlineHelpConsent.requireApproval(app, request.provider) {
                        yield(); current = current.copy(policyFingerprint = "turn7:changed-model"); true
                    }
                    recheck(); sends++; "Forbidden"
                }, { fail("Revoked publication") }, primary = { throw failure() })
        }.exceptionOrNull()
        assertTrue(actual is CancellationException); assertEquals(0, sends)
    }

    @Test fun localOnlyAndGhostRetainTheRealConsentBoundary() = runBlocking<Unit> {
        ChatRoutingSettings.setLocalOnly(app, true)
        var sends = 0; var approvals = 0
        assertTrue(runCatching {
            AssistantPrimaryRecovery.complete(ChatProvider.LOCAL, AssistantRecoveryOwner(7, ::snapshot), true,
                history, { false }, { false }, AssistantHelpRecoveryBackend { request, recheck ->
                    OnlineHelpConsent.requireApproval(app, request.provider) { approvals++; true }
                    recheck(); sends++; "Forbidden"
                }, {}, primary = { throw failure() })
        }.exceptionOrNull() is IOException)
        assertEquals(0, approvals); assertEquals(0, sends)
        ChatRoutingSettings.setLocalOnly(app, false); AssistantHelpSettings.setAskBeforeOnline(app, false)
        GhostOnlinePolicy.run(true, { error("No independent search in recovery") }) {
            AssistantPrimaryRecovery.complete(ChatProvider.LOCAL, AssistantRecoveryOwner(7, ::snapshot), true,
                history, { false }, { false }, AssistantHelpRecoveryBackend { request, recheck ->
                    OnlineHelpConsent.requireApproval(app, request.provider) { approvals++; true }
                    recheck(); sends++; "A fruit."
                }, {}, primary = { throw failure() })
        }
        assertEquals(1, approvals); assertEquals(1, sends)
    }

    @Test fun absentOwnerImportedOrOnlinePrimaryKeepDefaultLocalBudget() = runBlocking<Unit> {
        val owner = AssistantRecoveryOwner(7, ::snapshot)
        val cases = listOf(Triple(ChatProvider.LOCAL, null, true),
            Triple(ChatProvider.fromKey("imported_model"), owner, true), Triple(ChatProvider.LUMO, owner, true))
        for ((provider, candidate, allowed) in cases) {
            assertEquals("Normal", AssistantPrimaryRecovery.complete(provider, candidate, allowed, history,
                { false }, { false }, AssistantHelpRecoveryBackend { _, _ -> error("Unexpected helper") }, {},
                primary = { budget -> assertNull(budget); "Normal" }))
        }
    }

    @Test fun budgetPhaseFilterExcludesFinalHelpersAndImportedModels() {
        for (phase in AssistantHelpPhase.entries) {
            assertEquals(phase == AssistantHelpPhase.ANSWER || phase == AssistantHelpPhase.DECISION,
                AssistantPrimaryRecovery.budgetedPhase(ChatProvider.LOCAL, phase))
            assertFalse(AssistantPrimaryRecovery.budgetedPhase(ChatProvider.LUMO, phase))
            assertFalse(AssistantPrimaryRecovery.budgetedPhase(ChatProvider.fromKey("imported_model"), phase))
        }
    }

    @Test fun optionalTransportRecheckIsScopedAndObservesRevocationAfterSuspension() = runBlocking<Unit> {
        assertNull(currentCoroutineContext()[AssistantRecoveryTransportCheck])
        var allowed = true; var checks = 0
        withContext(AssistantRecoveryTransportCheck { checks++; if (!allowed) throw CancellationException("Revoked") }) {
            checkAssistantRecoveryTransport()
            yield(); allowed = false
            assertTrue(runCatching { checkAssistantRecoveryTransport() }.exceptionOrNull() is CancellationException)
        }
        assertEquals(2, checks); assertNull(currentCoroutineContext()[AssistantRecoveryTransportCheck])
        checkAssistantRecoveryTransport()
    }

    @Test fun helperOffAndIneligibleOnlinePolicyStillBoundNormalLocalWorkWithoutSending() = runBlocking<Unit> {
        for (onlinePermitted in listOf(false, true)) {
            val current = snapshot().copy(onlinePermitted = onlinePermitted)
            var sent = false
            val expected = failure()
            val actual = runCatching {
                AssistantPrimaryRecovery.complete(ChatProvider.LOCAL, AssistantRecoveryOwner(7) { current }, false,
                    history, { false }, { false }, AssistantHelpRecoveryBackend { _, _ -> sent = true; "Forbidden" }, {},
                    primary = { budget ->
                        assertEquals(7L, requireNotNull(budget).acceptedTurnId)
                        assertEquals(120_000L, budget.workerTimeoutMs)
                        throw expected
                    })
            }.exceptionOrNull()
            assertSame(expected, actual); assertFalse(sent)
        }
    }

    @Test fun staleStoppedAndThinkingOwnersKeepTheirExistingWorkerLimit() = runBlocking<Unit> {
        for ((current, stopped, thinking) in listOf(
            Triple(snapshot().copy(ownerCurrent = false), false, false),
            Triple(snapshot(), true, false), Triple(snapshot(), false, true))) {
            assertEquals("Normal", AssistantPrimaryRecovery.complete(ChatProvider.LOCAL,
                AssistantRecoveryOwner(7) { current }, false, history, { stopped }, { false },
                AssistantHelpRecoveryBackend { _, _ -> error("Forbidden send") }, {},
                primary = { budget -> assertNull(budget); "Normal" }, boundedLocalReply = !thinking))
        }
    }

    @Test fun freshEligibleRecoveryKeepsTheThirtySecondDeadline() = runBlocking<Unit> {
        assertEquals("Normal", AssistantPrimaryRecovery.complete(ChatProvider.LOCAL,
            AssistantRecoveryOwner(7, ::snapshot), true, history, { false }, { false },
            AssistantHelpRecoveryBackend { _, _ -> error("No failed local request") }, {}, primary = { budget ->
                assertEquals(7L, requireNotNull(budget).acceptedTurnId)
                assertEquals(30_000L, budget.workerTimeoutMs)
                "Normal"
            }))
    }

    @Test fun realLocalOnlyOwnerGetsTwoMinutesWithoutChangingAnExplicitModel() = runBlocking<Unit> {
        val settings = app.getSharedPreferences("circle_custom", 0)
        settings.edit().putString("local_ai_model_profile", "qwen35_2b_q4")
            .putBoolean("local_ai_automatic_model", false).commit()
        ChatRoutingSettings.setLocalOnly(app, true)
        AssistantHelpSettings.setOnlineEnabled(app, true)
        val before = LocalModelManager.selectionKey(app)
        assertEquals("qwen35_2b_q4", before)
        AssistantRecoveryOwner.run(app, { true }) {
            val owner = requireNotNull(currentCoroutineContext()[AssistantRecoveryOwner])
            assertFalse(owner.current().eligible)
            assertEquals("Local result", AssistantPrimaryRecovery.complete(ChatProvider.LOCAL,
                owner, true, history, { false }, { false },
                AssistantHelpRecoveryBackend { _, _ -> error("Local-only helper send") }, {}, primary = { budget ->
                    assertEquals(owner.turnId, requireNotNull(budget).acceptedTurnId)
                    assertEquals(120_000L, budget.workerTimeoutMs)
                    assertEquals(before, LocalModelManager.selectionKey(app))
                    "Local result"
                }))
        }
        assertEquals(before, LocalModelManager.selectionKey(app))
        assertFalse(LocalModelManager.automatic(app))
    }

    @Test fun preparationAndTaskingShareOneImmutableAdmissionDeadline() = runBlocking<Unit> {
        for (initiallyPermitted in listOf(false, true)) {
            var current = snapshot().copy(onlinePermitted = initiallyPermitted)
            val expected = failure()
            val actual = runCatching {
                AssistantPrimaryRecovery.complete(ChatProvider.LOCAL, AssistantRecoveryOwner(7) { current },
                    true, history, { false }, { false },
                    AssistantHelpRecoveryBackend { _, _ -> error("Changed owner must not recover") }, {},
                    primary = { budget ->
                        val captured = requireNotNull(budget)
                        assertEquals(if (initiallyPermitted) 30_000L else 120_000L, captured.workerTimeoutMs)
                        current = current.copy(onlinePermitted = !initiallyPermitted,
                            policyFingerprint = "turn7:changed-during-preparation")
                        withContext(captured) {
                            yield()
                            assertSame(captured, currentCoroutineContext()[LocalInferenceBudget])
                            // A later phase cannot restart an already-spent admission clock.
                            assertEquals(1L, captured.remainingWorkerMs(Long.MAX_VALUE))
                            assertEquals(if (initiallyPermitted) 30_000L else 120_000L,
                                requireNotNull(currentCoroutineContext()[LocalInferenceBudget]).workerTimeoutMs)
                        }
                        throw expected
                    })
            }.exceptionOrNull()
            assertSame(expected, actual)
        }
    }

    @Test fun alreadyUsedHelperLeavesTwoMinutesAndCannotBeSentAgain() = runBlocking<Unit> {
        val expected = failure()
        assertSame(expected, runCatching {
            AssistantPrimaryRecovery.complete(ChatProvider.LOCAL, AssistantRecoveryOwner(7, ::snapshot),
                true, history, { false }, { true },
                AssistantHelpRecoveryBackend { _, _ -> error("Second helper send") }, {}, primary = { budget ->
                    assertEquals(120_000L, requireNotNull(budget).workerTimeoutMs)
                    throw expected
                })
        }.exceptionOrNull())
    }

    @Test fun thinkingKeepsTheExistingWorkerLimitForEitherRecoveryPolicy() = runBlocking<Unit> {
        for (eligible in listOf(false, true)) {
            val owner = AssistantRecoveryOwner(7) { snapshot().copy(onlinePermitted = eligible) }
            assertEquals("Thinking result", AssistantPrimaryRecovery.complete(ChatProvider.LOCAL, owner,
                true, history, { false }, { false },
                AssistantHelpRecoveryBackend { _, _ -> error("Successful Thinking must not recover") }, {},
                primary = { budget -> assertNull(budget); "Thinking result" }, boundedLocalReply = false))
        }
    }

    @Test fun helperEnabledButKnownOfflineGetsTwoMinutesAndNoRecovery() = runBlocking<Unit> {
        var online = false; var reachabilityChecks = 0
        val expected = failure()
        assertSame(expected, runCatching {
            AssistantPrimaryRecovery.complete(ChatProvider.LOCAL, AssistantRecoveryOwner(7, ::snapshot),
                true, history, { false }, { false },
                AssistantHelpRecoveryBackend { _, _ -> error("Offline admission cannot send later") }, {},
                primary = { budget ->
                    assertEquals(120_000L, requireNotNull(budget).workerTimeoutMs)
                    online = true
                    yield()
                    assertEquals(120_000L, budget.workerTimeoutMs)
                    throw expected
                }, recoveryReachable = { helper ->
                    assertEquals(ChatProvider.LUMO, helper)
                    reachabilityChecks++
                    online
                })
        }.exceptionOrNull())
        assertEquals("Reachability is captured once, before preparation", 1, reachabilityChecks)
    }

    @Test fun publicHelpersRespectKnownOfflineWhileLanAndUnknownKeepExistingSemantics() {
        val offline = ConnectivitySnapshot(true, false, false, false)
        for (kind in listOf(ProviderKind.LUMO, ProviderKind.BRAVE_WEBSITE,
            ProviderKind.OPENAI, ProviderKind.OPENAI_COMPATIBLE)) {
            assertFalse(AssistantPrimaryRecovery.canReachRecovery(offline, kind))
            assertTrue(AssistantPrimaryRecovery.canReachRecovery(offline.copy(internet = true), kind))
            assertTrue(AssistantPrimaryRecovery.canReachRecovery(offline.copy(internet = null), kind))
        }
        assertTrue("A configured LAN/VPN server retains its existing transport semantics",
            AssistantPrimaryRecovery.canReachRecovery(offline, ProviderKind.LM_STUDIO))
    }

    @Test fun imageOnlyAndInvalidVisibleQuestionsKeepTwoMinutesAndOriginalTypedFailure() = runBlocking<Unit> {
        val image = LumoAttachment("Selected area", text = "HIDDEN_OCR_REFERENCE")
        val cases = listOf(emptyList(), history + LumoMessage("assistant", "Later answer"),
            listOf(LumoMessage("user", "HIDDEN_RAW_REQUEST", listOf(image), displayText = null)),
            listOf(LumoMessage("user", "HIDDEN_RAW_REQUEST", displayText = " \n\t")),
            listOf(LumoMessage("user", "HIDDEN_RAW_REQUEST", displayText = "Bad\u0000question")),
            listOf(LumoMessage("user", "HIDDEN_RAW_REQUEST", displayText = "x".repeat(8_001))))
        for (source in cases) for (helper in listOf(ChatProvider.LUMO, ChatProvider.BRAVE)) {
            val expected = failure()
            var reachabilityChecks = 0
            val actual = runCatching {
                AssistantPrimaryRecovery.complete(ChatProvider.LOCAL,
                    AssistantRecoveryOwner(7) { snapshot().copy(helper = helper) }, true, source, { false }, { false },
                    AssistantHelpRecoveryBackend { _, _ -> error("Invalid visible question sent") }, { fail("Invalid publication") },
                    primary = { budget ->
                        assertEquals(120_000L, requireNotNull(budget).workerTimeoutMs)
                        throw expected
                    }, recoveryReachable = { reachabilityChecks++; true })
            }.exceptionOrNull()
            assertSame(expected, actual); assertEquals(0, reachabilityChecks)
        }
    }

    @Test fun unsupportedWebsitePayloadDoesNotAdmitShortRecoveryBudget() = runBlocking<Unit> {
        val cases = listOf(listOf(LumoMessage("user", "Earlier file", listOf(LumoAttachment("Private", text = "secret")))) + history,
            listOf(LumoMessage("user", "x".repeat(BraveWebsiteContract.MAX_QUERY))))
        for (source in cases) {
            val expected = failure()
            assertSame(expected, runCatching {
                AssistantPrimaryRecovery.complete(ChatProvider.LOCAL,
                    AssistantRecoveryOwner(7) { snapshot().copy(helper = ChatProvider.BRAVE) }, true, source,
                    { false }, { false }, AssistantHelpRecoveryBackend { _, _ -> error("Unsupported website send") }, {},
                    primary = { budget ->
                        assertEquals(120_000L, requireNotNull(budget).workerTimeoutMs)
                        throw expected
                    })
            }.exceptionOrNull())
        }
    }

    @Test fun missingQuestionCannotBecomeEligibleAfterLocalAdmission() = runBlocking<Unit> {
        val source = mutableListOf(LumoMessage("user", "HIDDEN_RAW_REQUEST", displayText = null))
        val expected = failure()
        assertSame(expected, runCatching {
            AssistantPrimaryRecovery.complete(ChatProvider.LOCAL, AssistantRecoveryOwner(7, ::snapshot), true,
                source, { false }, { false }, AssistantHelpRecoveryBackend { _, _ -> error("Late input send") }, {},
                primary = { budget ->
                    assertEquals(120_000L, requireNotNull(budget).workerTimeoutMs)
                    source[0] = LumoMessage("user", "Later visible question")
                    throw expected
                })
        }.exceptionOrNull())
    }

    @Test fun lostVisibleInputAfterAdmissionPreservesOriginalTypedFailure() = runBlocking<Unit> {
        val source = history.toMutableList()
        val expected = failure()
        assertSame(expected, runCatching {
            AssistantPrimaryRecovery.complete(ChatProvider.LOCAL, AssistantRecoveryOwner(7, ::snapshot), true,
                source, { false }, { false }, AssistantHelpRecoveryBackend { _, _ -> error("Lost input send") }, {},
                primary = { budget ->
                    assertEquals(30_000L, requireNotNull(budget).workerTimeoutMs)
                    source[0] = source[0].copy(text = "HIDDEN_RAW_REQUEST", displayText = null)
                    throw expected
                })
        }.exceptionOrNull())
    }

    @Test fun declinedHelperPreservesTypedLocalFailureAndFixedSecondaryNotice() = runBlocking<Unit> {
        for (ghost in listOf(false, true)) {
            var approvals = 0; var backendCalls = 0; var sends = 0; var publications = 0
            val expected = failure()
            AssistantHelpSettings.setAskBeforeOnline(app, !ghost)
            val actual = GhostOnlinePolicy.run(ghost, { error("No independent lookup") }) {
                runCatching {
                    AssistantPrimaryRecovery.complete(ChatProvider.LOCAL, AssistantRecoveryOwner(7, ::snapshot),
                        true, history, { false }, { false }, AssistantHelpRecoveryBackend { request, recheck ->
                            backendCalls++
                            OnlineHelpConsent.requireApproval(app, request.provider) { approvals++; false }
                            recheck(); sends++; "Forbidden"
                        }, { publications++ }, primary = { throw expected })
                }.exceptionOrNull()
            }
            assertTrue(actual is LocalInferenceFailure)
            val retained = actual as LocalInferenceFailure
            assertSame(expected, retained.cause)
            assertEquals(expected.acceptedTurnId, retained.acceptedTurnId)
            assertEquals(expected.runtimeRequestId, retained.runtimeRequestId)
            assertEquals(expected.wireRequestId, retained.wireRequestId)
            assertEquals(expected.kind, retained.kind)
            assertEquals(expected.terminalCode, retained.terminalCode)
            assertEquals(expected.retirementProof, retained.retirementProof)
            assertEquals(expected.hasJoinedRecoverableFailure, retained.hasJoinedRecoverableFailure)
            assertTrue(retained.onlineHelpNotApproved)
            assertEquals("Local inference ended (DEADLINE). Online help was not approved. Nothing was sent.", retained.message)
            assertEquals(1, backendCalls); assertEquals(1, approvals)
            assertEquals(0, sends); assertEquals(0, publications)
        }
    }

    @Test fun cancelledHelperConsentRemainsCancellationWithoutLocalErrorReplacement() = runBlocking<Unit> {
        var backendCalls = 0; var sends = 0
        val actual = runCatching {
            AssistantPrimaryRecovery.complete(ChatProvider.LOCAL, AssistantRecoveryOwner(7, ::snapshot),
                true, history, { false }, { false }, AssistantHelpRecoveryBackend { request, recheck ->
                    backendCalls++
                    OnlineHelpConsent.requireApproval(app, request.provider) {
                        throw CancellationException("Explicit owner cancellation")
                    }
                    recheck(); sends++; "Forbidden"
                }, { fail("Cancelled publication") }, primary = { throw failure() })
        }.exceptionOrNull()
        assertTrue(actual is CancellationException)
        assertEquals("Explicit owner cancellation", actual!!.message)
        assertEquals(1, backendCalls); assertEquals(0, sends)
    }

    @Test fun ownerOrStopRevocationDuringDeclineWinsOverPreservedError() = runBlocking<Unit> {
        for (stop in listOf(false, true)) {
            var current = snapshot(); var stopped = false; var backendCalls = 0; var sends = 0
            val actual = runCatching {
                AssistantPrimaryRecovery.complete(ChatProvider.LOCAL, AssistantRecoveryOwner(7) { current },
                    true, history, { stopped }, { false }, AssistantHelpRecoveryBackend { request, recheck ->
                        backendCalls++
                        OnlineHelpConsent.requireApproval(app, request.provider) {
                            if (stop) stopped = true
                            else current = current.copy(policyFingerprint = "revoked-during-consent")
                            false
                        }
                        recheck(); sends++; "Forbidden"
                    }, { fail("Revoked publication") }, primary = { throw failure() })
            }.exceptionOrNull()
            assertTrue(actual is CancellationException)
            assertFalse(actual is LocalInferenceFailure)
            assertEquals(1, backendCalls); assertEquals(0, sends)
        }
    }

    @Test fun ordinaryHelperTransportFailureIsNotMisclassifiedAsDeclinedConsent() = runBlocking<Unit> {
        var backendCalls = 0
        val transport = IOException("Closed test transport failure")
        val actual = runCatching {
            AssistantPrimaryRecovery.complete(ChatProvider.LOCAL, AssistantRecoveryOwner(7, ::snapshot),
                true, history, { false }, { false }, AssistantHelpRecoveryBackend { _, recheck ->
                    recheck(); backendCalls++; throw transport
                }, { fail("Failed helper publication") }, primary = { throw failure() })
        }.exceptionOrNull()
        assertTrue(actual === transport || actual?.cause === transport)
        assertFalse(actual is LocalInferenceFailure)
        assertEquals(1, backendCalls)
    }



    @Test fun thinkingJoinedDeadlineAndNativeFailureRecoverWithoutAShortWorkerBudget() = runBlocking<Unit> {
        AssistantHelpSettings.setAskBeforeOnline(app, false)
        for ((kind, code, proof) in listOf(
            Triple(RustInferenceFailureKind.DEADLINE, RustInferenceWorkerProtocol.TIMEOUT, RustInferenceRetirementProof.TERMINAL),
            Triple(RustInferenceFailureKind.INFERENCE_FAILURE, null, RustInferenceRetirementProof.BINDER_DEATH))) {
            val owner = AssistantRecoveryOwner(7, ::snapshot)
            var helpers = 0; var primaryCalls = 0; var shown = "Incomplete local text"
            val result = withContext(owner) {
                AssistantPrimaryRecovery.complete(ChatProvider.LOCAL, owner, true, history, { false }, { false },
                    AssistantHelpRecoveryBackend { request, recheck ->
                        assertNull(currentCoroutineContext()[LocalInferenceTurn])
                        assertNull(currentCoroutineContext()[LocalInferenceBudget])
                        OnlineHelpConsent.requireApproval(app, request.provider) { error("Saved Ask off must not ask") }
                        recheck(); helpers++; "An apple is a fruit."
                    }, { shown = it }, boundedLocalReply = false, primary = { budget ->
                        primaryCalls++; assertNull(budget)
                        AssistantPrimaryRecovery.localPhase(ChatProvider.LOCAL, ChatProvider.LOCAL,
                            AssistantHelpPhase.ANSWER, budget) {
                            assertNull(currentCoroutineContext()[LocalInferenceBudget])
                            assertEquals(600_000L, RustInferenceWorkerProtocol.MAX_TIMEOUT_MS)
                            val failure = LocalInferenceFailure.fromCurrentWorker(
                                RustInferenceWorkerFailure(11, 9, kind, code, proof), 9)
                            assertEquals(7L, failure.acceptedTurnId)
                            assertTrue(failure.hasJoinedRecoverableFailure)
                            throw failure
                        }
                    })
            }
            assertEquals("An apple is a fruit.", result); assertEquals(result, shown)
            assertEquals(1, primaryCalls); assertEquals(1, helpers)
            assertNull(currentCoroutineContext()[LocalInferenceTurn])
        }
    }

    @Test fun correlationUsesOnlyCurrentBuiltinLocalAnswerAndDecisionPhases() = runBlocking<Unit> {
        val imported = ChatProvider.fromKey("imported_model")
        for (primary in listOf(ChatProvider.LOCAL, ChatProvider.LUMO, imported))
            for (invocation in listOf(ChatProvider.LOCAL, ChatProvider.LUMO, imported))
                for (phase in AssistantHelpPhase.entries) {
                    val expected = primary == ChatProvider.LOCAL && invocation == ChatProvider.LOCAL &&
                        phase in setOf(AssistantHelpPhase.ANSWER, AssistantHelpPhase.DECISION)
                    withContext(AssistantRecoveryOwner(7, ::snapshot)) {
                        AssistantPrimaryRecovery.localPhase(primary, invocation, phase, null) {
                            assertNull(currentCoroutineContext()[LocalInferenceBudget])
                            val actual = LocalInferenceFailure.fromCurrentWorker(RustInferenceWorkerFailure.terminal(
                                11, 9, RustInferenceWorkerProtocol.TIMEOUT, false), 9)
                            assertEquals(if (expected) 7L else null, actual.acceptedTurnId)
                            assertEquals(expected, actual.hasJoinedRecoverableFailure)
                        }
                        assertNull(currentCoroutineContext()[LocalInferenceTurn])
                    }
                }
        for (current in listOf(snapshot().copy(ownerCurrent = false), snapshot().copy(requestId = 8))) {
            withContext(AssistantRecoveryOwner(7) { current }) {
                AssistantPrimaryRecovery.localPhase(ChatProvider.LOCAL, ChatProvider.LOCAL, AssistantHelpPhase.ANSWER, null) {
                    assertNull(currentCoroutineContext()[LocalInferenceTurn])
                }
            }
        }
    }

    @Test fun thinkingCorrelationDoesNotAdmitDisabledLocalOnlyOrInvalidVisibleQuestionHelp() = runBlocking<Unit> {
        val cases = listOf(Triple(snapshot(), false, history),
            Triple(snapshot().copy(onlinePermitted = false), true, history),
            Triple(snapshot(), true, listOf(LumoMessage("user", "HIDDEN_OCR", displayText = null))))
        for ((current, allowed, source) in cases) {
            val owner = AssistantRecoveryOwner(7) { current }
            var expected: LocalInferenceFailure? = null
            val actual = withContext(owner) { runCatching {
                AssistantPrimaryRecovery.complete(ChatProvider.LOCAL, owner, allowed, source, { false }, { false },
                    AssistantHelpRecoveryBackend { _, _ -> error("Ineligible send") }, { fail("Ineligible publication") },
                    boundedLocalReply = false, primary = { budget ->
                        assertNull(budget)
                        AssistantPrimaryRecovery.localPhase(ChatProvider.LOCAL, ChatProvider.LOCAL, AssistantHelpPhase.ANSWER, budget) {
                            expected = LocalInferenceFailure.fromCurrentWorker(RustInferenceWorkerFailure.terminal(
                                11, 9, RustInferenceWorkerProtocol.TIMEOUT, false), 9)
                            throw requireNotNull(expected)
                        }
                    })
            }.exceptionOrNull() }
            assertSame(expected, actual)
        }
    }

    @Test fun thinkingCorrelationPreservesStopAndUnjoinedCancellationRefusal() = runBlocking<Unit> {
        for (stop in listOf(false, true)) for (proof in listOf(null, RustInferenceRetirementProof.TERMINAL)) {
            val owner = AssistantRecoveryOwner(7, ::snapshot)
            var stopped = false; var expected: LocalInferenceFailure? = null
            val actual = withContext(owner) { runCatching {
                AssistantPrimaryRecovery.complete(ChatProvider.LOCAL, owner, true, history, { stopped }, { false },
                    AssistantHelpRecoveryBackend { _, _ -> error("Stopped or unjoined send") }, {},
                    boundedLocalReply = false, primary = { budget ->
                        assertNull(budget)
                        AssistantPrimaryRecovery.localPhase(ChatProvider.LOCAL, ChatProvider.LOCAL, AssistantHelpPhase.ANSWER, budget) {
                            expected = LocalInferenceFailure.fromCurrentWorker(RustInferenceWorkerFailure(11, 9,
                                if (stop) RustInferenceFailureKind.DEADLINE else RustInferenceFailureKind.CANCELLED,
                                if (stop) RustInferenceWorkerProtocol.TIMEOUT else RustInferenceWorkerProtocol.CANCELLED, proof), 9)
                            stopped = stop
                            throw requireNotNull(expected)
                        }
                    })
            }.exceptionOrNull() }
            assertSame(expected, actual)
        }
    }

    @Test fun thinkingGhostStillRequiresFreshApprovalDespiteSavedAskOff() = runBlocking<Unit> {
        AssistantHelpSettings.setAskBeforeOnline(app, false)
        val owner = AssistantRecoveryOwner(7, ::snapshot)
        var approvals = 0; var sends = 0; var expected: LocalInferenceFailure? = null
        val actual = withContext(owner) { GhostOnlinePolicy.run(true, { error("No separate lookup") }) { runCatching {
            AssistantPrimaryRecovery.complete(ChatProvider.LOCAL, owner, true, history, { false }, { false },
                AssistantHelpRecoveryBackend { request, recheck ->
                    OnlineHelpConsent.requireApproval(app, request.provider) { approvals++; false }
                    recheck(); sends++; "Forbidden"
                }, {}, boundedLocalReply = false, primary = { budget ->
                    assertNull(budget)
                    AssistantPrimaryRecovery.localPhase(ChatProvider.LOCAL, ChatProvider.LOCAL, AssistantHelpPhase.ANSWER, budget) {
                        expected = LocalInferenceFailure.fromCurrentWorker(RustInferenceWorkerFailure.terminal(
                            11, 9, RustInferenceWorkerProtocol.TIMEOUT, false), 9)
                        throw requireNotNull(expected)
                    }
                })
        }.exceptionOrNull() } }
        assertTrue(actual is LocalInferenceFailure)
        assertSame(expected, actual!!.cause)
        assertTrue((actual as LocalInferenceFailure).onlineHelpNotApproved)
        assertEquals(1, approvals); assertEquals(0, sends)
    }
    private fun experimentalAnswerFailure() = RustInferenceWorkerFailure(11, 9,
        RustInferenceFailureKind.INFERENCE_FAILURE, null, RustInferenceRetirementProof.BINDER_DEATH)

    @Test fun experimentalAnswerFailureRecoversOnceWithNormalConsentOnlyAfterBothDeathsAndGateRetire() = runBlocking<Unit> {
        val barrier = LocalExperimentRecovery()
        val raw = experimentalAnswerFailure()
        var sends = 0; var approvals = 0
        val result = AssistantPrimaryRecovery.complete(ChatProvider.LOCAL, AssistantRecoveryOwner(7, ::snapshot), true,
            history, { false }, barrier::blocksRecovery, AssistantHelpRecoveryBackend { request, recheck ->
                OnlineHelpConsent.requireApproval(app, request.provider) { approvals++; true }
                recheck(); sends++; "An apple is a fruit."
            }, {}, primary = {
                val gate = LocalAiRequestGate()
                gate.operation(explicitUser = true) {
                    val admission = requireNotNull(gate.reserveExperiment())
                    barrier.started()
                    var cpuDead = false; var npuDead = false
                    val tasker = object : LocalExperimentTasker {
                        override suspend fun classify() = AutomaticTaskDecision(AutomaticTaskTier.SIMPLE, AutomaticAppContext.NONE)
                        override fun cancel() = Unit
                        override suspend fun closeAndProveDead() { cpuDead = true }
                    }
                    val answer = object : LocalExperimentAnswer {
                        override suspend fun prepare() = Unit
                        override suspend fun answer(): String {
                            assertTrue(cpuDead)
                            barrier.recordAnswerFailure(raw)
                            throw raw
                        }
                        override fun cancel() = Unit
                        override suspend fun closeAndProveDead() { npuDead = true }
                    }
                    try {
                        LocalExperimentSession.run(tasker, answer, {}, {}, {
                            assertTrue(cpuDead && npuDead)
                            admission.confirmRetired()
                            barrier.dualRetired()
                        })
                    } catch (failure: RustInferenceWorkerFailure) {
                        withContext(LocalInferenceTurn(7)) { throw barrier.correlate(failure, 9) }
                    }
                }
            })
        assertEquals("An apple is a fruit.", result); assertEquals(1, sends); assertEquals(1, approvals)
        assertTrue(AssistantHelpSettings.askBeforeOnline(app))
    }

    @Test fun experimentalUnknownCpuOrNpuRetirementBlocksEvenOtherwiseJoinedTypedFailure() = runBlocking<Unit> {
        for (unknown in listOf("cpu", "npu")) {
            val barrier = LocalExperimentRecovery(); var sends = 0
            val expected = failure(proof = RustInferenceRetirementProof.BINDER_DEATH,
                kind = RustInferenceFailureKind.INFERENCE_FAILURE, code = null)
            val actual = runCatching {
                AssistantPrimaryRecovery.complete(ChatProvider.LOCAL, AssistantRecoveryOwner(7, ::snapshot), true,
                    history, { false }, barrier::blocksRecovery, AssistantHelpRecoveryBackend { _, _ ->
                        sends++; error("Unknown $unknown retirement must prevent helper")
                    }, {}, primary = { barrier.started(); throw expected })
            }.exceptionOrNull()
            assertSame(expected, actual); assertEquals(0, sends); assertTrue(barrier.blocksRecovery())
        }
    }

    @Test fun experimentalUnretiredAnswerAndTaskerOrPrepareFailuresNeverAcquireAnswerCorrelation() = runBlocking<Unit> {
        val answer = experimentalAnswerFailure()
        val barrier = LocalExperimentRecovery(); barrier.started(); barrier.recordAnswerFailure(answer)
        withContext(LocalInferenceTurn(7)) { assertSame(answer, barrier.correlate(answer, 9)) }
        barrier.dualRetired()
        val taskerOrPrepare = experimentalAnswerFailure()
        withContext(LocalInferenceTurn(7)) {
            assertSame(taskerOrPrepare, barrier.correlate(taskerOrPrepare, 9))
            assertSame(answer, barrier.correlate(answer, 8))
            val correlated = barrier.correlate(answer, 9) as LocalInferenceFailure
            assertEquals(7L, correlated.acceptedTurnId); assertEquals(9L, correlated.runtimeRequestId)
            assertEquals(11L, correlated.wireRequestId); assertEquals(answer.kind, correlated.kind)
            assertEquals(answer.terminalCode, correlated.terminalCode); assertEquals(answer.retirementProof, correlated.retirementProof)
        }
    }

    @Test fun experimentOffKeepsOrdinaryRecoveryAndPriorHelperStillPreventsAnotherSend() = runBlocking<Unit> {
        for (alreadyUsed in listOf(false, true)) {
            val barrier = LocalExperimentRecovery(); var sends = 0; var approvals = 0
            val expected = failure()
            val result = runCatching {
                AssistantPrimaryRecovery.complete(ChatProvider.LOCAL, AssistantRecoveryOwner(7, ::snapshot), true,
                    history, { false }, { alreadyUsed || barrier.blocksRecovery() },
                    AssistantHelpRecoveryBackend { request, recheck ->
                        OnlineHelpConsent.requireApproval(app, request.provider) { approvals++; true }
                        recheck(); sends++; "An apple is a fruit."
                    }, {}, primary = { throw expected })
            }
            assertFalse(barrier.blocksRecovery())
            if (alreadyUsed) { assertSame(expected, result.exceptionOrNull()); assertEquals(0, sends); assertEquals(0, approvals) }
            else { assertEquals("An apple is a fruit.", result.getOrThrow()); assertEquals(1, sends); assertEquals(1, approvals) }
        }
    }

    @Test fun dualRetiredExperimentDoesNotBypassConsentLocalOnlyOrStop() = runBlocking<Unit> {
        for (mode in listOf("decline", "local-only", "stop")) {
            var stopped = false; var sends = 0; var approvals = 0
            ChatRoutingSettings.setLocalOnly(app, mode == "local-only")
            val barrier = LocalExperimentRecovery(); val raw = experimentalAnswerFailure()
            val actual = runCatching {
                AssistantPrimaryRecovery.complete(ChatProvider.LOCAL, AssistantRecoveryOwner(7, ::snapshot), true,
                    history, { stopped }, barrier::blocksRecovery, AssistantHelpRecoveryBackend { request, recheck ->
                        OnlineHelpConsent.requireApproval(app, request.provider) { approvals++; false }
                        recheck(); sends++; "Forbidden"
                    }, {}, primary = {
                        barrier.started(); barrier.recordAnswerFailure(raw); barrier.dualRetired()
                        stopped = mode == "stop"
                        withContext(LocalInferenceTurn(7)) { throw barrier.correlate(raw, 9) }
                    })
            }.exceptionOrNull()
            assertTrue(actual is IOException); assertEquals(0, sends)
            assertEquals(if (mode == "decline") 1 else 0, approvals)
        }
    }

    @Test fun experimentalCorrelationPreservesCancelledTerminalAndCoroutineCancellation() = runBlocking<Unit> {
        val barrier = LocalExperimentRecovery(); barrier.started()
        val cancelled = RustInferenceWorkerFailure(11, 9, RustInferenceFailureKind.CANCELLED,
            RustInferenceWorkerProtocol.CANCELLED, RustInferenceRetirementProof.BINDER_DEATH)
        barrier.recordAnswerFailure(cancelled); barrier.dualRetired()
        withContext(LocalInferenceTurn(7)) {
            val correlated = barrier.correlate(cancelled, 9) as LocalInferenceFailure
            assertFalse(correlated.hasJoinedRecoverableFailure)
            assertEquals(cancelled.kind, correlated.kind); assertEquals(cancelled.terminalCode, correlated.terminalCode)
        }
        var returned = false
        val job = launch {
            currentCoroutineContext().cancel()
            barrier.correlate(cancelled, 9)
            returned = true
        }
        job.join(); assertTrue(job.isCancelled); assertFalse(returned)
    }

}

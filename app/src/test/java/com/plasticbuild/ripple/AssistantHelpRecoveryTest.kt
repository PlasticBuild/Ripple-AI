package com.plasticbuild.ripple

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.async
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.IOException

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], manifest = Config.NONE)
class AssistantHelpRecoveryTest {
    private val history = listOf(LumoMessage("user", "Explain a triangle"))
    private val joinedDeadline = AssistantLocalFailureEvidence(AssistantLocalFailureKind.DEADLINE, 42, true)
    private fun state(helper: ChatProvider = ChatProvider.LUMO) = AssistantHelpRecoverySnapshot(
        requestId = 42, policyFingerprint = "owner42:policy1", helper = helper,
        onlineEnabled = true, onlinePermitted = true, ownerCurrent = true)

    @Test fun oneJoinedLocalFailureReturnsAttributedHelperAnswerWithoutLocalRetry() = runBlocking {
        val recovery = AssistantHelpRecovery()
        var calls = 0
        val shown = mutableListOf<String>()
        val result = recovery.recover(joinedDeadline, history, { state() }, AssistantHelpRecoveryBackend { request, recheck ->
            recheck(); calls++
            assertEquals(AssistantHelpPhase.HELPER, request.phase)
            assertEquals(ChatProvider.LUMO, request.provider)
            assertFalse(request.personalize); assertFalse(request.visualSearch)
            assertEquals(history.single().displayText, request.history.single().displayText)
            "A triangle has three sides."
        }) { shown += it }
        assertEquals(AssistantHelpRecoveryAnswer(ChatProvider.LUMO, shown.single()), result)
        assertNull(recovery.recover(joinedDeadline, history, { state() }, AssistantHelpRecoveryBackend { _, _ ->
            calls++; error("A second helper attempt is forbidden")
        }) { fail("Second publication") })
        assertEquals(1, calls)
    }

    @Test fun cancellationStopPrivacyLossAndUnknownRetirementNeverContactHelper() = runBlocking {
        val disallowed = AssistantLocalFailureKind.entries.filter { it !in setOf(AssistantLocalFailureKind.DEADLINE, AssistantLocalFailureKind.INFERENCE_FAILURE) }
            .map { AssistantLocalFailureEvidence(it, 42, true) } +
            listOf(AssistantLocalFailureEvidence(AssistantLocalFailureKind.DEADLINE, 42, false),
                AssistantLocalFailureEvidence(AssistantLocalFailureKind.INFERENCE_FAILURE, 42, false))
        disallowed.forEach { failure ->
            assertNull(AssistantHelpRecovery().recover(failure, history, { state() }, AssistantHelpRecoveryBackend { _, _ ->
                error("Ineligible failure contacted helper")
            }) { fail("Ineligible publication") })
        }
    }

    @Test fun disabledLocalOnlyStaleOwnerAndLocalHelperAreIneligible() = runBlocking {
        val initial = state()
        listOf(initial.copy(onlineEnabled = false), initial.copy(onlinePermitted = false),
            initial.copy(ownerCurrent = false), initial.copy(requestId = 0), initial.copy(helper = ChatProvider.LOCAL)).forEach { snapshot ->
            assertNull(AssistantHelpRecovery().recover(joinedDeadline, history, { snapshot }, AssistantHelpRecoveryBackend { _, _ ->
                error("Ineligible policy contacted helper")
            }) { fail("Ineligible publication") })
        }
    }

    @Test fun policyChangeDuringApprovalIsCheckedBeforeTransport() = runBlocking {
        var current = state()
        var sends = 0
        val failure = runCatching {
            AssistantHelpRecovery().recover(joinedDeadline, history, { current }, AssistantHelpRecoveryBackend { _, recheck ->
                // Models an actual consent/credential suspension returning with a changed setting.
                current = current.copy(policyFingerprint = "owner42:policy2")
                recheck(); sends++; "Must not be sent"
            }) { fail("Revoked request publication") }
        }.exceptionOrNull()
        assertTrue(failure is CancellationException)
        assertEquals(0, sends)
    }

    @Test fun ownerChangeAfterHelperPreventsLatePublication() = runBlocking {
        var current = state()
        val failure = runCatching {
            AssistantHelpRecovery().recover(joinedDeadline, history, { current }, AssistantHelpRecoveryBackend { _, _ ->
                current = current.copy(requestId = 43)
                "Late answer"
            }) { fail("Old owner answer publication") }
        }.exceptionOrNull()
        assertTrue(failure is CancellationException)
    }

    @Test fun cancelledFreshLeaseCannotStartOrContinueRecovery() = runBlocking {
        val entered = CompletableDeferred<Unit>()
        val hold = CompletableDeferred<Unit>()
        val operation = async {
            AssistantHelpRecovery().recover(joinedDeadline, history, { state() }, AssistantHelpRecoveryBackend { _, recheck ->
                recheck(); entered.complete(Unit); hold.await(); recheck(); "Cancelled answer"
            }) { fail("Cancelled answer publication") }
        }
        entered.await(); operation.cancelAndJoin()
        assertTrue(operation.isCancelled)
    }

    @Test fun failedOrRecursiveHelperConsumesTheOnlyAttempt() = runBlocking {
        for (recursive in listOf(false, true)) {
            val recovery = AssistantHelpRecovery()
            var calls = 0
            val backend = AssistantHelpRecoveryBackend { _, _ ->
                calls++
                if (!recursive) throw IOException("Synthetic helper unavailable")
                "{\"ripple_help\":{\"target\":\"online\",\"task\":\"Try again\"}}"
            }
            assertTrue(runCatching { recovery.recover(joinedDeadline, history, { state() }, backend) { fail("Invalid answer") } }
                .exceptionOrNull() is IOException)
            assertNull(recovery.recover(joinedDeadline, history, { state() }, backend) { fail("Second attempt") })
            assertEquals(1, calls)
        }
    }

    @Test fun braveRecoverySharesNewestTextOnlyAndRejectsAttachmentHistory() = runBlocking {
        val source = listOf(LumoMessage("user", "Earlier private text"), LumoMessage("assistant", "Earlier answer")) + history
        val response = AssistantHelpRecovery().recover(joinedDeadline, source, { state(ChatProvider.BRAVE) },
            AssistantHelpRecoveryBackend { request, recheck ->
                recheck()
                assertEquals(1, request.history.size)
                assertTrue(request.history.single().attachments.isEmpty())
                assertFalse(request.history.single().text.contains("Earlier private text"))
                "Three sides."
            }) { }
        assertEquals(ChatProvider.BRAVE, response!!.provider)
        val attached = listOf(LumoMessage("user", "Earlier file", listOf(LumoAttachment("Private", text = "secret")))) + history
        assertNull(AssistantHelpRecovery().recover(joinedDeadline, attached, { state(ChatProvider.BRAVE) },
            AssistantHelpRecoveryBackend { _, _ -> error("Unsupported attachment reached helper") }) { fail("Invalid output") })
    }

    @Test fun joinedFailureForAnotherAcceptedTurnCannotContactHelper() = runBlocking {
        assertNull(AssistantHelpRecovery().recover(joinedDeadline.copy(requestId = 41), history, { state() },
            AssistantHelpRecoveryBackend { _, _ -> error("A prior turn's failure contacted the helper") }) {
            fail("A prior turn's recovery answer was published")
        })
    }

    @Test fun invalidLatestVisibleQuestionDeclinesWithoutReadingHiddenTextOrEarlierTurns() = runBlocking {
        val image = LumoAttachment("Selected area", text = "HIDDEN_OCR_REFERENCE")
        val cases = listOf(emptyList(), history + LumoMessage("assistant", "Later answer"),
            listOf(LumoMessage("user", "HIDDEN_RAW_SYSTEM_REQUEST", listOf(image), displayText = null)),
            listOf(LumoMessage("user", "HIDDEN_RAW_SYSTEM_REQUEST", displayText = " \n\t")),
            listOf(LumoMessage("user", "HIDDEN_RAW_SYSTEM_REQUEST", displayText = "Bad\u0000question")),
            listOf(LumoMessage("user", "HIDDEN_RAW_SYSTEM_REQUEST", displayText = "x".repeat(8_001))))
        for (source in cases) for (helper in listOf(ChatProvider.LUMO, ChatProvider.BRAVE)) {
            assertNull(AssistantHelpRecovery().recover(joinedDeadline, source, { state(helper) },
                AssistantHelpRecoveryBackend { _, _ -> error("Invalid input sent to helper") }) { fail("Invalid publication") })
        }
    }

    @Test fun websiteOversizeDeclinesWhileVisibleQuestionKeepsCurrentMediaForNormalHelper() = runBlocking {
        assertNull(AssistantHelpRecovery().recover(joinedDeadline,
            listOf(LumoMessage("user", "x".repeat(BraveWebsiteContract.MAX_QUERY))), { state(ChatProvider.BRAVE) },
            AssistantHelpRecoveryBackend { _, _ -> error("Oversized website payload sent") }) { fail("Invalid publication") })
        val image = LumoAttachment("Selected area", text = "PRIVATE_MEDIA_REFERENCE")
        val source = listOf(LumoMessage("user", "Earlier private question"),
            LumoMessage("user", "HIDDEN_RAW_SYSTEM_REQUEST", listOf(image), displayText = "What shape is visible?"))
        val result = AssistantHelpRecovery().recover(joinedDeadline, source, { state() },
            AssistantHelpRecoveryBackend { request, recheck ->
                recheck()
                assertEquals("What shape is visible?", request.history.single().text)
                assertSame(image, request.history.single().attachments.single())
                assertFalse(request.history.single().text.contains("HIDDEN_RAW"))
                "A triangle."
            }) { }
        assertEquals("A triangle.", result!!.text)
    }
}

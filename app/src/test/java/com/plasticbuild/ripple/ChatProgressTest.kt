package com.plasticbuild.ripple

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
class ChatProgressTest {
    @Test fun explicitOnlineHandoffNamesTheActualConnectionWithoutALocalRewrite() = runBlocking {
        val helper = ProviderRecord("custom_gemini", "Gemini", ProviderKind.GEMINI)
        val states = mutableListOf<String?>()
        val output = mutableListOf<String>()
        val calls = mutableListOf<AssistantHelpInvocation>()
        val original = listOf(LumoMessage("user", "Ask online: Explain this topic"))
        val result = AssistantDelegation.complete(ChatProvider.LOCAL, original, "Ordinary assistant", false, true,
            false, true, helper.provider, AssistantHelpBackend { request, _ ->
                calls += request
                assertEquals(helper.provider, request.provider)
                assertEquals(AssistantHelpPhase.HELPER, request.phase)
                assertEquals("Explain this topic", request.history.single().text)
                ChatProgress.online(helper, { states += it }) { "A helpful answer" }
            }) { output += it }
        assertEquals("A helpful answer", result)
        assertEquals(listOf("Checking online through Gemini…", null), states)
        assertEquals(listOf(AssistantHelpPhase.HELPER), calls.map { it.phase })
        assertEquals(listOf("A helpful answer"), output)
        assertEquals(1, original.size)
        assertEquals("Ask online: Explain this topic", original.single().text)
        assertTrue(states.filterNotNull().none { it.contains("ripple_help") || it.contains("private helper answer") })
    }

    @Test fun localFinalAnswerNamesPreparingAndClearsTheStatus() = runBlocking {
        val states = mutableListOf<String?>()
        val result = ChatProgress.local(true, { states += it }) { "A helpful final answer" }
        assertEquals("A helpful final answer", result)
        assertEquals(listOf("Preparing your answer…", null), states)
    }

    @Test fun builtinAndCustomNamesAreNeverHardcodedToLumo() = runBlocking {
        val names = listOf("Lumo" to ProviderKind.LUMO, "ChatGPT" to ProviderKind.OPENAI,
            "Claude" to ProviderKind.CLAUDE, "My research assistant" to ProviderKind.OPENAI_COMPATIBLE)
        names.forEach { (name, kind) ->
            val states = mutableListOf<String?>()
            ChatProgress.online(ProviderRecord("profile", name, kind), { states += it }) {
                assertEquals("Checking online through $name…", states.single())
                "Answer"
            }
            assertNull(states.last())
        }
    }

    @Test fun failedTransportClearsTheStatus() = runBlocking {
        val states = mutableListOf<String?>()
        val failure = runCatching { ChatProgress.online(ProviderRecord("lumo", "Lumo", ProviderKind.LUMO), { states += it }) {
            throw IOException("No connection")
        } }.exceptionOrNull()
        assertTrue(failure is IOException)
        assertEquals(listOf("Checking online through Lumo…", null), states)
    }

    @Test fun cancellationClearsStatusAndDoesNotInventAThinkingSummary() = runBlocking {
        val states = mutableListOf<String?>()
        val entered = CompletableDeferred<Unit>()
        val waiting = CompletableDeferred<Unit>()
        val request = async {
            ChatProgress.online(ProviderRecord("lumo", "Lumo", ProviderKind.LUMO), { states += it }) {
                entered.complete(Unit); waiting.await()
            }
        }
        entered.await(); request.cancelAndJoin()
        assertEquals(listOf("Checking online through Lumo…", null), states)
    }

    @Test fun latePreviousTurnCannotRestoreOrClearANewTurnStatus() {
        val progress = ConversationProgress()
        progress.start(1); progress.update(1, "Checking online through Lumo…")
        progress.clear()
        progress.update(1, "Late old message")
        assertNull(progress.message)
        assertTrue(progress.activity.isEmpty())
        progress.start(2); progress.update(2, "Preparing your answer…")
        progress.update(1, "Old provider"); progress.finish(1)
        assertEquals("Preparing your answer…", progress.message)
        assertEquals(listOf("Preparing your answer…"), progress.activity)
        progress.finish(2)
        assertNull(progress.message)
        progress.update(2, "Late completion")
        assertNull(progress.message)
        assertTrue(progress.activity.isEmpty())
    }

    @Test fun newConversationStateStartsEmptyAndStatusIsNotAMessage() {
        val old = ConversationProgress()
        old.start(9); old.update(9, "Checking online through Claude…")
        old.clear()
        val replacement = ConversationProgress()
        assertNull(old.message)
        assertNull(replacement.message)
        assertTrue(old.activity.isEmpty())
        assertTrue(replacement.activity.isEmpty())
    }

    @Test fun ongoingTurnRetainsStagesAcrossSubtitleClearAndDeduplicatesAdjacentStages() {
        val progress = ConversationProgress()
        progress.start(1)
        progress.update(1, "Thinking locally…")
        val firstSnapshot = progress.activity
        progress.update(1, null)
        assertNull(progress.message)
        progress.update(1, "  Thinking locally…  ")
        progress.update(1, "   ")
        assertEquals(listOf("Thinking locally…"), progress.activity)
        progress.update(1, "Preparing your answer…")
        progress.update(1, "Thinking locally…")
        assertEquals(listOf("Thinking locally…", "Preparing your answer…", "Thinking locally…"), progress.activity)
        assertEquals(listOf("Thinking locally…"), firstSnapshot)
    }

    @Test fun stageHistoryBoundsEntriesAndTextThenNewTurnStartsEmpty() {
        val progress = ConversationProgress()
        progress.start(1)
        repeat(15) { progress.update(1, "Stage $it: " + "x".repeat(250)) }
        assertEquals(12, progress.activity.size)
        assertTrue(progress.activity.all { it.length == 180 })
        assertTrue(progress.activity.first().startsWith("Stage 3: "))
        assertTrue(progress.activity.last().startsWith("Stage 14: "))
        progress.start(2)
        assertNull(progress.message)
        assertTrue(progress.activity.isEmpty())
        progress.update(1, "Late previous stage")
        progress.finish(1)
        assertTrue(progress.activity.isEmpty())
        progress.update(2, "Preparing your answer…")
        progress.clear()
        progress.update(2, "Late stopped stage")
        assertNull(progress.message)
        assertTrue(progress.activity.isEmpty())
    }
}

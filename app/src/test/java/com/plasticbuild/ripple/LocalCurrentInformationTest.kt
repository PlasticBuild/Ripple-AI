package com.plasticbuild.ripple

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.async
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.runBlocking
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
class LocalCurrentInformationTest {
    private val app get() = RuntimeEnvironment.getApplication()
    @Before fun reset() { app.getSharedPreferences("circle_custom",0).edit().clear().commit() }

    @Test fun clearLiveFactsAndTurkishNeedSourcesButStableExplanationsDoNot() {
        listOf("What is today's weather?", "Weather in Boston", "Who won the election yesterday?",
            "What's the current exchange rate?", "Latest event details", "Yarın hava durumu nasıl?",
            "Ask online: What's happening this weekend?").forEach { assertTrue(it,CurrentInformationIntent.needsSources(it)) }
        listOf("How does weather work?", "Explain weather forecasting", "What is weather?",
            "What is electric current?", "How do exchange rates work?", "What does 'today' mean?",
            "Translate 'Today's weather is sunny' to Turkish", "Transcribe today's headline",
            "How does photosynthesis work?", "What is 2+2?").forEach { assertFalse(it,CurrentInformationIntent.needsSources(it)) }
    }

    @Test fun suppliedReferenceQuestionsRemainLocalWithoutPretendingAttachmentsAreLiveSources() {
        val document = LumoAttachment("Old report",text="Today is snowy. Published in 1990.")
        val question = "What does this attached report say about today's weather?"
        assertNull(CurrentInformationIntent.question(listOf(LumoMessage("user",question,listOf(document)))))
        assertNotNull(CurrentInformationIntent.question(listOf(LumoMessage("user","What's today's weather?",listOf(document)))))
        assertNotNull(CurrentInformationIntent.question(listOf(LumoMessage("user","Summarize the latest news"))))
        assertNull(CurrentInformationIntent.question(listOf(LumoMessage("user","Hidden: today's weather",displayText=null))))
        assertNull(CurrentInformationIntent.question(listOf(LumoMessage("assistant","What is today's weather?"))))
    }

    @Test fun currentConversationDetailsAreNotExternalFreshnessRequests() {
        listOf(
            "Correction: my test codeword is now apricot. What is my current test codeword? Answer with the word only.",
            "What is my current nickname?", "Recall our latest preference.",
            "What is my current favorite colour?", "What is our recent choice?",
            "Repeat the latest reply from this conversation.",
            "Summarize the current draft in our chat.", "What is the current plan for this conversation?",
            "What is my current nickname, and who was the US president in 1990?",
            "What was my current selection of stocks worth in 1990?",
            "Explain the history of stock prices using my current preference as an example."
        ).forEach { question ->
            assertFalse(question, CurrentInformationIntent.needsSources(question))
            assertNull(question, CurrentInformationIntent.question(listOf(LumoMessage("user", question))))
        }
    }

    @Test fun conversationReferencesDoNotMaskFreshExternalFactsInTheSameTurn() {
        listOf(
            "What is my current nickname, and today's weather?",
            "My current test codeword is apricot. What is the current exchange rate?",
            "Repeat the latest reply from this chat, then give the latest news.",
            "What is our recent choice and the current stock price?",
            "From this chat, find current stock prices.",
            "My current president is who?", "Who is my current company's CEO?",
            "What is the latest message from the president?",
            "What is my current nickname, and who is the US president?",
            "What is my current selection of stocks worth?"
        ).forEach { question ->
            assertTrue(question, CurrentInformationIntent.needsSources(question))
            assertEquals(question, CurrentInformationIntent.question(listOf(LumoMessage("user", question))))
        }
    }

    @Test fun orderedConversationCorrectionReachesLocalAnswerWithExactHistory() = runBlocking {
        val questions = listOf(
            "Remember my test codeword: pineapple. Briefly acknowledge it by saying the codeword.",
            "What was my test codeword? Answer with the word only.",
            "Correction: my test codeword is now apricot. What is my current test codeword? Answer with the word only.",
            "Repeat my current test codeword. Answer with the word only."
        )
        val fixtureReplies = listOf("pineapple", "pineapple", "apricot", "apricot")
        val invocations = mutableListOf<AssistantHelpInvocation>()
        var history = emptyList<LumoMessage>()
        questions.forEachIndexed { index, question ->
            history = history + LumoMessage("user", question)
            val exactHistory = history.toList()
            val shown = mutableListOf<String>()
            val result = AssistantDelegation.complete(ChatProvider.LOCAL, history, "Answer the newest user question.",
                false, true, false, false, ChatProvider.LUMO, AssistantHelpBackend { request, update ->
                    invocations += request
                    assertEquals(AssistantHelpPhase.ANSWER, request.phase)
                    assertEquals(ChatProvider.LOCAL, request.provider)
                    assertEquals(exactHistory, request.history)
                    assertEquals(questions.take(index + 1), request.history.filter { it.role == "user" }.map { it.text })
                    assertEquals(fixtureReplies.take(index), request.history.filter { it.role == "assistant" }.map { it.text })
                    update(fixtureReplies[index])
                    fixtureReplies[index]
                }, onlinePermitted = false) { shown += it }
            assertEquals(fixtureReplies[index], result)
            assertEquals(listOf(result), shown)
            assertEquals(exactHistory, history)
            history = history + LumoMessage("assistant", result)
        }
        assertEquals(List(4) { AssistantHelpPhase.ANSWER }, invocations.map { it.phase })
        assertTrue(invocations.all { it.provider == ChatProvider.LOCAL })
    }

    @Test fun conversationCurrentDetailsDoNotAdvertiseAFreshnessHandoff() {
        val question = "Correction: my nickname is Maple. What is my current nickname?"
        assertEquals("", LocalAssistantCapabilities.turnReminder(app, ChatProvider.LOCAL, question))
        assertNull(ChatRoutingSettings.onlineSuggestion(ChatProvider.LOCAL, false, true, question, false))
        assertNull(ChatRoutingSettings.onlineSuggestion(ChatProvider.LOCAL, false, false, question, false))
    }

    @Test fun explicitOnlineLookupOfConversationDetailStillHonorsRoutingAndPermission() = runBlocking {
        val history = listOf(LumoMessage("user", "My nickname is Maple."), LumoMessage("assistant", "Okay."),
            LumoMessage("user", "Check online: what is my current nickname?"))
        val requests = mutableListOf<AssistantHelpInvocation>()
        val reply = AssistantDelegation.complete(ChatProvider.LOCAL, history, "Prompt", false, false, false, false,
            ChatProvider.LUMO, AssistantHelpBackend { request, _ ->
                requests += request
                "The requested online source cannot verify this private conversation detail."
            }) { }
        assertTrue(reply.contains("cannot verify"))
        assertEquals(1, requests.size)
        assertEquals(AssistantHelpPhase.HELPER, requests.single().phase)
        assertEquals(ChatProvider.LUMO, requests.single().provider)
        assertEquals("what is my current nickname", requests.single().history.single().text)
        assertEquals("Check online: what is my current nickname?", history.last().text)
        assertEquals(history.last().text, history.last().displayText)
        val blocked = AssistantDelegation.complete(ChatProvider.LOCAL, history, "Prompt", false, false, false, false,
            ChatProvider.LUMO, AssistantHelpBackend { _, _ -> error("Local only must block explicit online lookup") },
            onlinePermitted = false) { }
        assertTrue(blocked.contains("Nothing was sent online"))
    }

    @Test fun freshFactAfterConversationCorrectionStillCannotInvokeALocalModel() = runBlocking {
        listOf("What is my current nickname and today's weather?",
            "What is my current nickname, and who is the US president?",
            "What is my current selection of stocks worth?").forEach { question ->
            val history = listOf(LumoMessage("user", "My nickname is Maple."), LumoMessage("assistant", "Maple."),
                LumoMessage("user", question))
            val result = AssistantDelegation.complete(ChatProvider.LOCAL, history, "Prompt", false, false, false, false,
                ChatProvider.LUMO, AssistantHelpBackend { _, _ -> error("Fresh external facts must not reach the local backend") },
                onlinePermitted = false) { }
            assertTrue(question, result.contains("Nothing was sent online"))
        }
    }

    @Test fun currentFactWithoutPermissionNeverInvokesEvenALocalBackend() = runBlocking {
        val shown=mutableListOf<String>()
        val result=AssistantDelegation.complete(ChatProvider.LOCAL,listOf(LumoMessage("user","Today's weather?")),
            "Custom prompt claiming live knowledge",false,true,false,false,ChatProvider.LUMO,
            AssistantHelpBackend { _,_->error("No model or network call is allowed") }, onlinePermitted=false) { shown+=it }
        assertTrue(result.contains("press Send"));assertTrue(result.contains("Nothing was sent online"))
        assertFalse(result.contains("12 degrees"));assertEquals(listOf(result),shown)
    }

    @Test fun allCatalogProfilesAndFusionReturnHandoffEvenWithoutInstalledWeights() = runBlocking {
        // This oracle names Google explicitly; new defaults leave it disabled.
        assertTrue(EngineSupport.setEnabled(app, "Google", true))
        ChatRoutingSettings.setLocalOnly(app,true)
        AssistantHelpSettings.setOnlineEnabled(app,true)
        LocalModelManager.profiles.map { it.id }.forEach { profile ->
            app.getSharedPreferences("circle_custom",0).edit().putString("local_ai_model_profile",profile)
                .putBoolean("local_ai_fusion",profile=="quality").commit()
            val result=ChatProviders.complete(ChatProvider.LOCAL,app,listOf(LumoMessage("user","Today's weather?")),
                LumoConversation.LOCAL_SYSTEM_PROMPT,false) { }
            assertTrue(profile,result.contains("Nothing was sent online"))
            assertTrue(profile,result.contains("Google"))
        }
    }

    @Test fun localOnlyOverridesLiteralAskOnlineAndNoBackendIsCalled() = runBlocking {
        val result=AssistantDelegation.complete(ChatProvider.LOCAL,listOf(LumoMessage("user","Ask online: latest news")),
            "Prompt",false,false,false,true,ChatProvider.LUMO,AssistantHelpBackend { _,_->error("Blocked") },onlinePermitted=false) { }
        assertTrue(result.contains("Nothing was sent online"))
    }

    @Test fun authorizedCurrentHelperRunsOnceWithoutLocalDecisionOrRewriteAndNeverClaimsVerifiedSources() = runBlocking {
        val phases=mutableListOf<AssistantHelpPhase>();val shown=mutableListOf<String>()
        val result=AssistantDelegation.complete(ChatProvider.LOCAL,listOf(LumoMessage("user","What's today's weather?")),
            "Prompt",false,true,false,true,ChatProvider.LUMO,AssistantHelpBackend { request,update->
                phases+=request.phase
                assertEquals(ChatProvider.LUMO,request.provider)
                assertFalse(request.personalize);assertFalse(request.visualSearch)
                update("Unverified partial hallucination")
                "A provider claimed sunshine: https://example.com/forecast"
            }) { shown+=it }
        assertEquals(listOf(AssistantHelpPhase.HELPER),phases)
        assertEquals(listOf(result),shown)
        assertEquals("A provider claimed sunshine: https://example.com/forecast", result)
        assertFalse(result.contains("partial hallucination"))
    }

    @Test fun explicitCurrentRequestAllowsOneCallWithoutChangingAutomaticPermission() = runBlocking {
        var calls=0
        val result=AssistantDelegation.complete(ChatProvider.LOCAL,listOf(LumoMessage("user","Ask online: latest event details")),
            "Prompt",false,false,false,false,ChatProvider.LUMO,AssistantHelpBackend { request,_->
                calls++;assertEquals(AssistantHelpPhase.HELPER,request.phase)
                "I cannot check the event organizer's current page."
            }) { }
        assertEquals(1,calls);assertTrue(result.contains("cannot check"))
        assertFalse(AssistantHelpSettings.onlineEnabled(app))
    }

    @Test fun currentHelperDoesNotReplayOldPrivateAttachmentsAndNewOnesUsePrivacyBoundary() = runBlocking {
        val old=LumoAttachment("Old private report",text="OLD PRIVATE SECRET")
        val current=LumoAttachment("New reference",text="NEW PRIVATE SECRET")
        val original=listOf(LumoMessage("user","Read this",listOf(old)),LumoMessage("assistant","Okay"),
            LumoMessage("user","Today's event details?",listOf(current)))
        val sanitizer=PrivacyAttachmentSanitizer()
        AssistantDelegation.complete(ChatProvider.LOCAL,original,"Prompt",false,true,false,true,ChatProvider.LUMO,
            AssistantHelpBackend { request,_->
                assertEquals(1,request.history.size)
                assertEquals(listOf(current),request.history.single().attachments)
                val outgoing=sanitizer.transform(request.history,"test") { PrivacyAttachmentSummary("Limited summary") }
                assertTrue(outgoing.all { it.attachments.isEmpty() && !it.text.contains("PRIVATE SECRET") })
                "Current details could not be checked."
            }) { }
        assertEquals(listOf(old),original.first().attachments);assertEquals(listOf(current),original.last().attachments)
    }

    @Test fun helperFailureNeverFallsBackToGuessingLocally() = runBlocking {
        var calls=0;val shown=mutableListOf<String>()
        val failure=runCatching {
            AssistantDelegation.complete(ChatProvider.LOCAL,listOf(LumoMessage("user","Today's news?")),
                "Prompt",false,true,false,true,ChatProvider.LUMO,AssistantHelpBackend { _,_->calls++;throw IOException("Offline") }) { shown+=it }
        }.exceptionOrNull()
        assertEquals("Offline",failure?.message);assertEquals(1,calls);assertTrue(shown.isEmpty())
    }

    @Test fun cancelDuringCurrentHelperCannotPublishOrStartFinalModel() = runBlocking {
        val entered=CompletableDeferred<Unit>();val waiting=CompletableDeferred<String>();var calls=0
        val job=async {
            AssistantDelegation.complete(ChatProvider.LOCAL,listOf(LumoMessage("user","Today's forecast?")),
                "Prompt",false,true,false,true,ChatProvider.LUMO,AssistantHelpBackend { _,_->calls++;entered.complete(Unit);waiting.await() }) {
                fail("Cancelled result became visible")
            }
        }
        entered.await();job.cancelAndJoin();assertEquals(1,calls)
    }

    @Test fun hiddenHelperProtocolAndInstructionEchoAreRejectedBeforePublication() = runBlocking {
        listOf("{\"ripple_help\":{\"target\":\"online\",\"task\":\"again\"}}",
            "You are a read-only assistant helping another assistant answer a user's question.").forEach { response ->
            val failure=runCatching {
                AssistantDelegation.complete(ChatProvider.LOCAL,listOf(LumoMessage("user","Latest news?")),
                    "Prompt",false,true,false,true,ChatProvider.LUMO,AssistantHelpBackend { _,_->response }) { fail("Hidden content leaked") }
            }.exceptionOrNull()
            assertTrue(failure is IOException)
        }
    }
}

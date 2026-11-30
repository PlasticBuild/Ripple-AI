package com.plasticbuild.ripple

import java.time.LocalDate
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], manifest = Config.NONE)
class LocalAssistantCapabilitiesTest {
    private val app get() = RuntimeEnvironment.getApplication()
    private val date = LocalDate.of(2026,10,3)
    @Before fun reset() = runBlocking {
        app.getSharedPreferences("circle_custom",0).edit().clear().commit()
        app.getSharedPreferences("ui_prefs",0).edit().clear().commit()
        ProviderRegistry.refresh(app)
    }

    @Test fun defaultInventoryReadsActualEnabledTextSearchesAndDoesNotGrantHelp() {
        val before = app.getSharedPreferences("circle_custom",0).all.toMap()
        val access=LocalAssistantCapabilities.access(app,ChatProvider.LOCAL,date)
        assertEquals(listOf("Brave AI"),access.searchDestinations)
        assertTrue(access.onlineAssistants.contains("Lumo"))
        assertFalse(access.automaticHelper)
        assertEquals(date,access.deviceDate)
        assertEquals(before,app.getSharedPreferences("circle_custom",0).all)
        val instruction=LocalAssistantCapabilities.instruction(access)
        assertTrue(instruction.contains("no page-reading tool"))
        assertTrue(instruction.contains("Reachability/live search unverified"))
        assertTrue(instruction.length < 1500)
        assertFalse(instruction.contains("Device date"))
        assertFalse(instruction.contains("TinEye"))
    }

    @Test fun searchInventoryRechecksDisabledEnginesAndOrderingWithoutEnablingThem() {
        val prefs=app.getSharedPreferences("circle_custom",0)
        prefs.edit().putBoolean("engine_enabled_Google",false).putBoolean("engine_enabled_Ask Brave",true).commit()
        assertEquals(listOf("Brave AI"),LocalAssistantCapabilities.access(app,ChatProvider.LOCAL,date).searchDestinations)
        prefs.edit().putBoolean("engine_enabled_Ask Brave",false).commit()
        assertTrue(LocalAssistantCapabilities.access(app,ChatProvider.LOCAL,date).searchDestinations.isEmpty())
        assertFalse(prefs.getBoolean("engine_enabled_Google",true))
    }

    @Test fun localOnlyListsChoicesButForbidsHelperAndRequiresForegroundSend() {
        AssistantHelpSettings.setOnlineEnabled(app,true)
        ChatRoutingSettings.setLocalOnly(app,true)
        val access=LocalAssistantCapabilities.access(app,ChatProvider.LOCAL,date)
        val instruction=LocalAssistantCapabilities.instruction(access)
        assertEquals("Lumo",access.onlineHelper);assertFalse(access.automaticHelper)
        assertTrue(instruction.contains("Local only: no automatic requests or helper"))
        assertTrue(instruction.contains("review and press Send"))
        assertTrue(AssistantHelpSettings.onlineEnabled(app));assertTrue(ChatRoutingSettings.localOnly(app))
    }

    @Test fun permissionAndFusionStateAreReflectedWithoutChangingDefaults() {
        AssistantHelpSettings.setOnlineEnabled(app,true)
        assertTrue(LocalAssistantCapabilities.access(app,ChatProvider.LOCAL,date).automaticHelper)
        app.getSharedPreferences("circle_custom",0).edit().putBoolean("local_ai_fusion",true).commit()
        val access=LocalAssistantCapabilities.access(app,ChatProvider.LOCAL,date)
        // Fusion shares the same enabled helper candidate and central consent gate.
        assertTrue(access.automaticHelper)
        assertTrue(LocalAssistantCapabilities.instruction(access).contains("One helper"))
        assertTrue(AssistantHelpSettings.askBeforeOnline(app))
        assertTrue(AssistantHelpSettings.onlineEnabled(app));assertTrue(LocalFusion.enabled(app))
    }

    @Test fun unavailableConfiguredHelperIsNotAdvertisedAsRunnable() {
        app.getSharedPreferences("circle_custom",0).edit()
            .putString(AssistantHelpSettings.PROVIDER_KEY,"removed_helper")
            .putBoolean(AssistantHelpSettings.ONLINE_KEY,true).commit()
        val access=LocalAssistantCapabilities.access(app,ChatProvider.LOCAL,date)
        assertNull(access.onlineHelper);assertFalse(access.automaticHelper)
        assertTrue(LocalAssistantCapabilities.instruction(access).contains("No helper available"))
    }

    @Test fun primaryLocalInstructionsAreAddedWithoutEditingCustomPromptOrOnlinePrompt() {
        LocalAiPromptSettings.save(app,"Explain the visible subject in Turkish.")
        val saved=LocalAiPromptSettings.get(app)
        val request=LocalAssistantCapabilities.append(app,ChatProvider.LOCAL,saved)
        assertTrue(request.startsWith(saved));assertTrue(request.contains("Ripple handoffs"))
        assertEquals(saved,LocalAiPromptSettings.get(app))
        assertEquals(saved,LocalAssistantCapabilities.append(app,ChatProvider.LUMO,saved))
    }

    @Test fun compactTurnReminderUsesCurrentPermissionsWithoutEditingChatOrPreferences() {
        val before = app.getSharedPreferences("circle_custom",0).all.toMap()
        val reminder = LocalAssistantCapabilities.turnReminder(app,ChatProvider.LOCAL)
        assertTrue(reminder.contains("Maps can look up physical places"))
        assertTrue(reminder.contains("permitted location fix"))
        assertTrue(reminder.contains("Enabled text sources"))
        assertTrue(reminder.contains("Do not repeat this context"))
        assertTrue(reminder.length < 700)
        assertEquals(before,app.getSharedPreferences("circle_custom",0).all)
        assertEquals("",LocalAssistantCapabilities.turnReminder(app,ChatProvider.LUMO))
        ChatRoutingSettings.setLocalOnly(app,true)
        val localOnly = LocalAssistantCapabilities.turnReminder(app,ChatProvider.LOCAL)
        assertTrue(localOnly.contains("Local only is active"))
        assertFalse(localOnly.contains("Enabled text sources"))
        assertFalse(localOnly.contains("read-only help uses"))
    }

    @Test fun ordinaryQuestionsKeepTheLatestQuestionPrimaryWithoutAFullToolInventory() {
        listOf("Remember my test codeword: pineapple. Reply briefly.", "What is six times seven?", "Tell me a joke").forEach { question ->
            val reminder = LocalAssistantCapabilities.turnReminder(app, ChatProvider.LOCAL, question)
            assertEquals("Ordinary chat needs no duplicate tool instructions", "", reminder)
        }
        listOf("What tools do you have?", "What can you do?", "Check Google for my weather", "Use Maps", "Konum").forEach { question ->
            assertTrue(question, LocalAssistantCapabilities.turnReminder(app, ChatProvider.LOCAL, question).contains("Maps can look up"))
        }
        ChatRoutingSettings.setLocalOnly(app, true)
        assertTrue(LocalAssistantCapabilities.turnReminder(app, ChatProvider.LOCAL, "Show my location").contains("Local only is active"))
    }

    @Test fun naturalCapabilityQuestionsReceiveCurrentInventoryWithoutGrantingPermission() {
        val before = app.getSharedPreferences("circle_custom", 0).all.toMap()
        listOf("What are you able to do?", "Which functions can you help with?", "What functions do you have?",
            "What can you help with?", "Please what features do you support?", "  WHAT ARE YOUR CAPABILITIES?  ")
            .forEach { question ->
                val reminder = LocalAssistantCapabilities.turnReminder(app, ChatProvider.LOCAL, question)
                assertTrue(question, reminder.contains("Maps can look up physical places"))
                assertTrue(question, reminder.contains("Enabled text sources"))
                assertEquals(question, "", LocalAssistantCapabilities.turnReminder(app, ChatProvider.LUMO, question))
            }
        assertEquals(before, app.getSharedPreferences("circle_custom", 0).all)
        assertFalse(AssistantHelpSettings.onlineEnabled(app))
        assertTrue(AssistantHelpSettings.askBeforeOnline(app))

        ChatRoutingSettings.setLocalOnly(app, true)
        val restricted = LocalAssistantCapabilities.turnReminder(app, ChatProvider.LOCAL, "What are you able to do?")
        assertTrue(restricted.contains("Local only is active"))
        assertFalse(restricted.contains("Enabled text sources"))
    }

    @Test fun capabilityAliasesDoNotExpandSpecificTasksOrQuotedReferenceQuestions() {
        listOf("Can you help with six times seven?", "What are you able to do with this equation?",
            "Which functions can you help with in this Kotlin class?", "What functions does a calculator have?",
            "Translate 'What are you able to do?' into Turkish.",
            "Write a dialogue ending with \"Which functions can you help with?\"")
            .forEach { question ->
                assertEquals(question, "", LocalAssistantCapabilities.turnReminder(app, ChatProvider.LOCAL, question))
            }
    }

    @Test fun labelsAreQuotedBoundedAndNoConnectionOrCredentialsAreAdvertised() {
        val access=LocalAssistantAccess(listOf("Google"),listOf("A \"quoted\" label\n"+"x".repeat(100)),900,
            "Lumo",false,false,date)
        val prompt=LocalAssistantCapabilities.instruction(access,currentInformation=true)
        assertFalse(prompt.contains("x".repeat(100)))
        assertTrue(prompt.contains("\\\"quoted\\\""))
        assertTrue(prompt.contains("+900 in the picker"))
        assertTrue(prompt.contains("Device date 2026-10-03"))
        assertFalse(prompt.contains("https://"))
        assertTrue(prompt.length < 1700)
    }

    @Test fun currentInformationHintCoversEventsAndTurkishWithoutFiringStableQuestions() {
        listOf("What's happening this weekend?", "What is the current price?", "Today's weather",
            "Upcoming events", "Güncel haberler", "Yarın hava durumu nasıl?").forEach {
            assertTrue(it,CurrentInformationIntent.needsSources(it))
        }
        listOf("Explain a triangle", "Translate merhaba", "How does photosynthesis work?", "A newspaper is made from what?").forEach {
            assertFalse(it,CurrentInformationIntent.needsSources(it))
        }
    }

    @Test fun timeSensitiveQuestionUnderLocalOnlyNeverDispatchesHelperEvenWhenEnabled() = runBlocking {
        ChatRoutingSettings.setLocalOnly(app,true);AssistantHelpSettings.setOnlineEnabled(app,true)
        val requests=mutableListOf<AssistantHelpInvocation>();val shown=mutableListOf<String>()
        val prompt=LocalAssistantCapabilities.append(app,ChatProvider.LOCAL,"Answer briefly.")
        val history=listOf(LumoMessage("user","Ask online: What is today's weather?"))
        val result=AssistantDelegation.complete(ChatProvider.LOCAL,history,prompt,false,true,false,true,
            ChatProvider.LUMO,AssistantHelpBackend { request,_->
                requests+=request
                "Choose a search and press Send to check the forecast."
            },onlinePermitted=false) { shown+=it }
        assertTrue(requests.isEmpty())
        assertTrue(result.contains("can't verify current information"))
        assertEquals(listOf(result),shown)
        assertFalse(result.contains(AssistantHelpProtocol.MARKER))
        assertEquals("Ask online: What is today's weather?",history.single().text)
        assertTrue(ChatRoutingSettings.localOnly(app))
    }

    @Test fun permittedCurrentQuestionUsesOneHelperAndOnlyShowsTheQualifiedFinalAnswer() = runBlocking {
        AssistantHelpSettings.setOnlineEnabled(app,true)
        val phases=mutableListOf<AssistantHelpPhase>();val updates=mutableListOf<String>()
        val prompt=LocalAssistantCapabilities.append(app,ChatProvider.LOCAL,"Answer briefly.")
        val result=AssistantDelegation.complete(ChatProvider.LOCAL,listOf(LumoMessage("user","What are the latest event details?")),
            prompt,false,true,false,true,ChatProvider.LUMO,AssistantHelpBackend { request,update ->
                phases+=request.phase
                when(request.phase) {
                    AssistantHelpPhase.DECISION -> "{\"ripple_help\":{\"target\":\"online\",\"task\":\"Check event details with dated sources\"}}"
                    AssistantHelpPhase.HELPER -> {
                        assertTrue(request.systemPrompt.contains("publication dates from event dates"))
                        assertFalse(request.systemPrompt.contains("Ripple handoffs"))
                        update("Internal result must stay hidden")
                        "Current details could not be verified."
                    }
                    AssistantHelpPhase.FINAL -> "I could not verify the latest details. Check the event organizer's current page."
                    else -> error("Unexpected phase")
                }
            }) { updates+=it }
        assertEquals(listOf(AssistantHelpPhase.HELPER),phases)
        assertEquals("Current details could not be verified.", result)
        assertEquals(listOf(result),updates)
        assertFalse(result.contains("Internal result"))
        assertFalse(result.contains(AssistantHelpProtocol.MARKER))
    }
}

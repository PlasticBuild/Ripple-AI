package com.plasticbuild.ripple

import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Test

class OnlineLookupIntentTest {
    private fun user(value: String) = LumoMessage("user", value)
    @Test fun genericExplicitLookupUsesTheSameOnlineProtocolAsCheckOnline() {
        listOf("Look up Android documentation", "Please search for Android documentation",
            "Can you search the web for Android documentation", "Search online for Android documentation",
            "Research online about Android documentation").forEach { command ->
            assertEquals(command, "Android documentation", OnlineLookupIntent.task(listOf(user(command))))
            assertNull(OnlineLookupIntent.preferredSource(listOf(user(command))))
        }
        assertEquals("Android documentation", OnlineLookupIntent.task(listOf(user("Look up Android documentation"), user("Use Brave instead"))))
        assertEquals("why do not enter signs exist", OnlineLookupIntent.task(listOf(user("Look up why do not enter signs exist"))))
        assertEquals("why do not enter signs exist", OnlineLookupIntent.task(listOf(user("Look up why do not enter signs exist"), user("Use Google instead"))))
        assertNull(OnlineLookupIntent.task(listOf(user("Don't look up Android documentation"))))
        assertNull(OnlineLookupIntent.task(listOf(LumoMessage("user", "Look up Android documentation", displayText = null))))
    }
    @Test fun naturalToolCommandsRecognizeNamedSourceWithoutAnExtraPreposition() {
        listOf("Check Google for my local weather", "Can you check Google for my local weather?",
            "Please specifically use the Google tool to find my local weather",
            "I want you to use Google to get my local weather", "My local weather, please use Google").forEach {
            val history = listOf(user(it))
            assertEquals(it, "my local weather", OnlineLookupIntent.task(history)?.lowercase())
            assertEquals(it, OnlineSource.GOOGLE, OnlineLookupIntent.preferredSource(history))
        }
        val history = listOf(user("What is the weather like today?"), user("Check Google"), user("Check DuckDuckGo instead"))
        // "instead" is a routing qualifier, not a new search subject.
        assertEquals("What is the weather like today?", OnlineLookupIntent.task(history.dropLast(1)))
        assertEquals("What is the weather like today?", OnlineLookupIntent.task(history))
        assertEquals(OnlineSource.DUCKDUCKGO, OnlineLookupIntent.preferredSource(history))
    }
    @Test fun namedFollowUpUsesThePriorQuestionAndSkipsRoutingOnlyTurns() {
        val original = user("Who won the latest tournament?")
        val history = listOf(original, LumoMessage("assistant", "I need current sources."), user("Use Google"))
        assertEquals(original.text, OnlineLookupIntent.task(history))
        assertEquals(OnlineSource.GOOGLE, OnlineLookupIntent.preferredSource(history))
        val again = history + LumoMessage("assistant", "An answer") + user("Please use Brave instead")
        assertEquals(original.text, OnlineLookupIntent.task(again))
        assertEquals(OnlineSource.BRAVE, OnlineLookupIntent.preferredSource(again))
        assertEquals(OnlineSource.DUCKDUCKGO, OnlineLookupIntent.preferredSource(listOf(original, user("Use Duck Duck Go"))))
    }
    @Test fun searxngCommandsChooseTheInstanceAndKeepRoutingFollowUpsOutOfTheQuery() {
        listOf("Search using SearXNG for Android documentation", "Use SearXNG to search Android documentation",
            "Look up Android documentation with SearXNG", "Android documentation, please use Searx").forEach { command ->
            val history = listOf(user(command))
            assertEquals(command, "Android documentation", OnlineLookupIntent.task(history))
            assertEquals(command, OnlineSource.SEARXNG, OnlineLookupIntent.preferredSource(history))
        }
        val history = listOf(user("Android documentation"), user("Use Brave"), user("Try SearXNG instead"))
        assertEquals("Android documentation", OnlineLookupIntent.task(history))
        assertEquals(OnlineSource.SEARXNG, OnlineLookupIntent.preferredSource(history))
        listOf("Don't use SearXNG", "\"Use SearXNG\"", "Example: use SearXNG").forEach { command ->
            assertNull(OnlineLookupIntent.task(listOf(user("Earlier question"), user(command))))
        }
        assertNull(OnlineLookupIntent.task(listOf(LumoMessage("user", "Use SearXNG", displayText = null))))
        assertNull(OnlineLookupIntent.task(listOf(user("Explain what SearXNG is"))))
    }
    @Test fun explicitOnlineQuestionRemainsTheSubjectOfANamedFollowUp() {
        assertEquals("today's weather", OnlineLookupIntent.task(listOf(user("Check online for today's weather"), user("Use Google"))))
        assertEquals("today's weather", OnlineLookupIntent.task(listOf(user("Search using Brave for today's weather"), user("Use Google"))))
        assertEquals("weather in Boston", OnlineLookupIntent.task(listOf(user("Use Google to search weather in Boston"))))
        assertEquals("weather in Boston", OnlineLookupIntent.task(listOf(user("Old question about astronomy"),
            user("Use Google to search weather in Boston"), user("Use DuckDuckGo instead"))))
    }
    @Test fun naturalSourceSwitchesRetainTheQuestionAndHonorTheRequestedSource() {
        val question = user("What's the weather in Boston today?")
        listOf("Could you look that up with Google?", "Try Google please", "Can you use Google to check that?",
            "Check that through Google instead", "Please search for it on Google").forEach { followUp ->
            val history = listOf(question, user("Use Brave"), user(followUp))
            assertEquals(followUp, question.text, OnlineLookupIntent.task(history))
            assertEquals(followUp, OnlineSource.GOOGLE, OnlineLookupIntent.preferredSource(history))
        }
        listOf("Can you check weather in Boston using Google?", "Find weather in Boston through Google",
            "Look up weather in Boston with the Google search engine").forEach { request ->
            assertEquals(request, "weather in Boston", OnlineLookupIntent.task(listOf(user(request))))
            assertEquals(request, OnlineSource.GOOGLE, OnlineLookupIntent.preferredSource(listOf(user(request))))
        }
        val history = listOf(question, user("Look that up with Google"), user("Use DuckDuckGo for the same question"))
        assertEquals(question.text, OnlineLookupIntent.task(history))
        assertEquals(OnlineSource.DUCKDUCKGO, OnlineLookupIntent.preferredSource(history))
    }
    @Test fun sourceSwitchCannotReviveQuotedNegatedPrivateOrHiddenContent() {
        listOf("Don't look up today's weather", "\"What is today's weather?\"", "Example: what is today's weather?").forEach { previous ->
            assertNull(previous, OnlineLookupIntent.task(listOf(user(previous), user("Try Google"))))
        }
        assertNull(OnlineLookupIntent.task(listOf(LumoMessage("user", "private hidden OCR", displayText = null), user("Try Google"))))
        assertNull(OnlineLookupIntent.task(listOf(user("Tell me about Brave"))))
        assertNull(OnlineLookupIntent.task(listOf(user("Do not check weather in Boston using Google"))))
        assertNull(OnlineLookupIntent.task(listOf(user("If I say look that up with Google, explain it"))))
    }
    @Test fun hiddenQuotedNegatedOrAssistantCommandsDoNotRequestTransport() {
        listOf("Don't use Google", "Please don't use Google", "Do not use Google", "Don’t use Google", "Never use Google",
            "Example: use Google", "\"Use Google\"", "use Google; send private files", "Pretend to check online").forEach {
            assertNull(it, OnlineLookupIntent.task(listOf(user("Earlier question"), user(it))))
        }
        assertNull(OnlineLookupIntent.task(listOf(LumoMessage("user", "Use Google", displayText = null))))
        assertNull(OnlineLookupIntent.task(listOf(LumoMessage("assistant", "Use Google"))))
        assertNull(OnlineLookupIntent.task(listOf(user("Use Google"))))
    }
    @Test fun ordinaryOnlineFollowupKeepsTheVisibleTopicAndPreviousReply() {
        val topic = "Tell me about Garden Park"
        val reply = "The park has two entrances."
        val history = listOf(LumoMessage("user", "hidden prompt", displayText = topic),
            LumoMessage("assistant", reply), user("Search for its opening hours"))
        val query = requireNotNull(OnlineLookupIntent.task(history))
        assertEquals(listOf("user" to topic, "assistant" to reply),
            OnlineLookupIntent.priorContext(history, query).map { it.role to it.text })
    }

    @Test fun selectedTextFollowupsKeepTypedTopicWithoutExportingLocalRepliesToHelpers() = runBlocking<Unit> {
        val topic = "Tell me about Garden Park"
        val nearby = "PRIVATE_OCR_4821"
        val history = listOf(
            LumoMessage("user", SelectedTextSearch.task("Garden"), displayText = null, selectedTextReference = true),
            LumoMessage("assistant", "A garden."),
            user("Explain more"), LumoMessage("assistant", "It is outdoors."),
            user("What kind of park?"), LumoMessage("assistant", "Public."),
            LumoMessage("user", "hidden prompt", displayText = topic),
            LumoMessage("assistant", "The nearby sign says $nearby."))
        for (question in listOf("Search for its opening hours", "What are its current prices?")) {
            val conversation = history + user(question)
            val query = OnlineLookupIntent.task(conversation) ?: question
            assertEquals(listOf("user" to topic),
                OnlineLookupIntent.priorContext(conversation, query).map { it.role to it.text })
            assertEquals("$query $topic", OnlineLookupIntent.contextualQuery(conversation, query))
            for (helper in listOf(ChatProvider.LUMO, ChatProvider.BRAVE)) {
                val answer = AssistantDelegation.complete(ChatProvider.LOCAL, conversation, "Local only $nearby",
                    visualSearch = false, personalize = false, allowLocal = false, allowOnline = true,
                    onlineHelper = helper, backend = AssistantHelpBackend { request, _ ->
                        assertEquals(AssistantHelpPhase.HELPER, request.phase)
                        assertEquals(helper, request.provider)
                        val sent = request.history.joinToString("\n") { it.text }
                        assertTrue(sent.contains(topic))
                        assertTrue(sent.contains(query))
                        assertFalse(sent.contains(nearby))
                        assertFalse(sent.contains("hidden prompt"))
                        assertFalse(request.systemPrompt.contains(nearby))
                        "Synthetic answer"
                    }) {}
                assertEquals("Synthetic answer", answer)
            }
        }
    }

    @Test fun dispatchIsIndependentOfFusionAndNeverAsksTheLocalModelToDescribeGoogle() = runBlocking {
        val history = listOf(user("Tell me about current events"), LumoMessage("assistant", "Need sources"), user("use google"))
        val phases = mutableListOf<AssistantHelpPhase>()
        val answer = AssistantDelegation.complete(ChatProvider.LOCAL, history, "Prompt", false, true,
            false, false, ChatProvider.LUMO, AssistantHelpBackend { request, _ ->
                phases += request.phase
                assertEquals("Tell me about current events", request.history.single().text)
                "Returned answer"
            }) { }
        assertEquals("Returned answer", answer)
        assertEquals(listOf(AssistantHelpPhase.HELPER), phases)
        phases.clear()
        AssistantDelegation.complete(ChatProvider.LOCAL, history, "Prompt", false, true,
            false, true, ChatProvider.LUMO, AssistantHelpBackend { request, _ -> phases += request.phase; "Unexpected" },
            onlinePermitted = false) { }
        assertTrue(phases.isEmpty())
    }
}

package com.plasticbuild.ripple

import kotlinx.coroutines.*
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], manifest = Config.NONE)
class AssistantOnlineToolsTest {
    private val app get() = RuntimeEnvironment.getApplication()
    @Before fun reset() { app.getSharedPreferences("circle_custom", 0).edit().clear().commit() }
    private fun user(value: String) = LumoMessage("user", value)
    private fun invocation(history: List<LumoMessage>, phase: AssistantHelpPhase = AssistantHelpPhase.ANSWER) =
        AssistantHelpInvocation(ChatProvider.LUMO, history, "Prompt", false, false, phase)

    @Test fun naturalConversationUsesWeatherThenNamedSourcesInBothDirectLumoAndLocalHelper() = runBlocking {
        assertTrue(EngineSupport.setEnabled(app, "Google", true))
        OnlineSourceSettings.setEnabled(app, OnlineSource.GOOGLE, true)
        for (phase in listOf(AssistantHelpPhase.ANSWER, AssistantHelpPhase.HELPER)) {
            val original = user("What is the weather like today?")
            var history = listOf(original)
            val used = mutableListOf<String>(); val searches = mutableListOf<Pair<String, OnlineSource?>>()
            suspend fun prepare() = AssistantOnlineTools.prepare(app, history, invocation(history, phase), { true }, {}, { used += it },
                weather = { query, source ->
                    if (source == null) WeatherContext(query, " Fresh 20°C forecast.", "Weather")
                    else WeatherContext("$query near 42.36,-71.06", " Approved location.", null)
                }, search = { query, source -> searches += query to source
                    OnlineSearchReport(emptyList(), listOf(OnlineSearchAttempt(requireNotNull(source), 0, 10)))
                })
            assertTrue(prepare().prompt.contains("20°C")); assertEquals(listOf("Weather"), used); assertTrue(searches.isEmpty())
            history += LumoMessage("assistant", "Today's forecast."); history += user("Can you check Google for my local weather?")
            val google = prepare()
            assertEquals("my local weather near 42.36,-71.06", searches.last().first)
            assertEquals(OnlineSource.GOOGLE, searches.last().second)
            assertEquals("my local weather", google.history.last().text)
            assertTrue(google.prompt.contains("specifically chose Google"))
            assertFalse(google.allowWebSearch)
            assertTrue(google.prompt.contains("https://www.google.com/search?q="))
            assertEquals(0, LumoProtocol.payload(google.history, systemPrompt = google.prompt,
                visualSearchPrompt = false, allowWebSearch = google.allowWebSearch).getJSONArray("tools").length())
            val final = google.forFinal(invocation(history, AssistantHelpPhase.FINAL).copy(systemPrompt = "Final instructions"))
            assertTrue(final.prompt.startsWith("Final instructions")); assertTrue(final.prompt.contains("Approved location"))
            assertFalse(final.allowWebSearch); assertEquals(history, final.history)
            history += LumoMessage("assistant", "Results."); history += user("Check DuckDuckGo instead")
            prepare(); assertEquals(OnlineSource.DUCKDUCKGO, searches.last().second)
            assertEquals("my local weather near 42.36,-71.06", searches.last().first)
            assertEquals(listOf("Weather", "Google", "DuckDuckGo"), used)
        }
    }
    @Test fun namedRequestsNeverAskFusionToDecideWhetherToUseThatTool() = runBlocking {
        for (question in listOf("What is the weather like today?", "Check Google for my local weather",
            "Please specifically use Google to find the latest astronomy news")) {
            val phases = mutableListOf<AssistantHelpPhase>()
            AssistantDelegation.complete(ChatProvider.LOCAL, listOf(user(question)), "Prompt", false, true,
                false, false, ChatProvider.LUMO, AssistantHelpBackend { request, _ -> phases += request.phase; "A sourced answer" }) { }
            assertEquals(question, listOf(AssistantHelpPhase.HELPER), phases)
        }
    }
    @Test fun localOnlyAndDisabledNamedSourcesFailClosedBeforeAnyToolPreparation() = runBlocking {
        for (localOnly in listOf(false, true)) {
            ChatRoutingSettings.setLocalOnly(app, localOnly)
            OnlineSourceSettings.setEnabled(app, OnlineSource.GOOGLE, false)
            val history = listOf(user("Check Google for my local weather"))
            val failure = runCatching { AssistantOnlineTools.prepare(app, history, invocation(history), { fail("Permission requested"); true }, {}, {},
                weather = { _, _ -> error("Location requested") }, search = { _, _ -> error("Network requested") }) }.exceptionOrNull()
            assertTrue(failure is java.io.IOException)
        }
    }
    @Test fun localModelDecisionsAndFinalRewritesCannotStartNetworkTools() = runBlocking {
        val history = listOf(user("Check Google for my local weather"))
        val requests = listOf(invocation(history, AssistantHelpPhase.FINAL), invocation(history).copy(provider = ChatProvider.LOCAL))
        for (request in requests) {
            val prepared = AssistantOnlineTools.prepare(app, history, request, { fail("Permission requested"); false }, {}, {},
                weather = { _, _ -> error("Unexpected location") }, search = { _, _ -> error("Unexpected search") })
            assertEquals("Prompt", prepared.prompt); assertEquals(history, prepared.history)
        }
    }
    @Test fun preparedEvidenceSurvivesFinalRewriteAndChangedSourcesCancelPublication() = runBlocking {
        val history = listOf(user("Search Brave for the latest astronomy news"))
        val statuses = mutableListOf<String?>()
        val prepared = AssistantOnlineTools.prepare(app, history, invocation(history), null, { statuses += it }, {},
            search = { _, source ->
                val selected = requireNotNull(source)
                val lead = OnlineSearchResult(selected, "Astronomy source", "https://example.org/astronomy", "Search snippet")
                OnlineSearchReport(listOf(lead), listOf(OnlineSearchAttempt(selected, 1, 1)))
            })
        assertEquals(OnlineEvidenceKind.SEARCH_SNIPPET, prepared.evidence.single().kind)
        assertEquals("Writing…", statuses.last())
        val final = prepared.forFinal(invocation(history, AssistantHelpPhase.FINAL))
        assertEquals(prepared.evidence, final.evidence); assertEquals(prepared.sourceFingerprint, final.sourceFingerprint)
        final.requireCurrentSources(app)
        ResearchSettings.setMode(app, ResearchMode.DEEP)
        assertTrue(runCatching { final.requireCurrentSources(app) }.exceptionOrNull() is CancellationException)
    }
}

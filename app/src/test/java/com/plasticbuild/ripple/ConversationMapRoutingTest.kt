package com.plasticbuild.ripple

import android.content.Context
import android.content.ContextWrapper
import android.content.SharedPreferences
import android.os.Looper
import java.io.File
import java.util.UUID
import kotlinx.coroutines.*
import org.junit.After
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import com.plasticbuild.ripple.maps.AssistantPlaceLookup
import com.plasticbuild.ripple.maps.MapPlace

/** Production conversation routing/consent with synthetic places; no model, GPS or network. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], manifest = Config.NONE)
class ConversationMapRoutingTest {
    @Test fun firstTurnWeatherNearbySourceAndModelMapsStayForegroundOnlyWithBackgroundRepliesEnabled() = runMainTest {
        BackgroundResponseSettings.setEnabled(isolated, true)
        listOf(ChatProvider.LUMO to "What is the weather like today?",
            ChatProvider.LUMO to "Use Google to find nearest Dunkin",
            ChatProvider.LOCAL to "Which cafes would you suggest in Paris?").forEach { (provider, question) ->
            val entered = CompletableDeferred<Unit>()
            val owner = chat(provider, ChatCompletionBackend { _, _, _, _, _ ->
                entered.complete(Unit)
                awaitCancellation()
            }) { _, _ -> error("This test stops the foreground request before place lookup") }
            assertTrue(owner.send(question))
            waitUntil { entered.isCompleted }
            val foreground = LumoConversation::class.java.getDeclaredField("foregroundToolTurn").apply { isAccessible = true }
            assertTrue(question, foreground.getBoolean(owner))
            assertFalse("No background lease for $question", BackgroundResponseWork.hasWork())
            owner.pauseForegroundTools()
            waitUntil { !owner.busy }
            assertTrue(question, owner.retryNotice.orEmpty().contains("paused after leaving Ripple"))
            assertEquals(1, owner.messages.count { it.role == "user" })
            assertEquals(0, owner.messages.count { it.role == "assistant" })
            owner.close()
        }
    }

    @Test fun explicitBusinessCorrectionReusesThePreviousMapsAreaWithoutCallingAModel() = runMainTest {
        val queries = mutableListOf<String>()
        val owner = chat(ChatProvider.LUMO, ChatCompletionBackend { _, _, _, _, _ ->
            error("An explicit Maps correction must retain app-owned tool context")
        }) { _, query ->
            queries += query
            listOf(MapPlace(42.36, -71.06, "Synthetic place for $query"))
        }
        assertTrue(owner.send("Find Dunkin in Boston"))
        waitUntil { !owner.busy }
        assertNull(owner.error)
        assertTrue(owner.send("Oh I meant Dunkin Donuts"))
        waitUntil { !owner.busy }
        assertNull(owner.error)
        assertEquals(listOf("Dunkin in Boston", "Dunkin Donuts in Boston"), queries)
        assertEquals(listOf("Maps"), owner.messages.last().tools)
        assertEquals(2, owner.messages.count { it.role == "user" })
    }

    private val app get() = RuntimeEnvironment.getApplication()
    private val DAY_AT_HOME = "Help me plan a relaxed day at home with four activities. Put them in a sensible order, explain why each one comes where it does, and keep the total under eight hours."
    private val prefix = "map-routing-${UUID.randomUUID()}-"
    private val names = mutableSetOf<String>()
    private lateinit var directory: File
    private lateinit var isolated: Context
    private val owners = mutableListOf<LumoConversation>()

    @Before fun prepare() {
        directory = File(app.cacheDir, prefix).apply { mkdirs() }
        isolated = object : ContextWrapper(app) {
            override fun getApplicationContext(): Context = this
            override fun getNoBackupFilesDir(): File = directory
            override fun getSharedPreferences(name: String, mode: Int): SharedPreferences {
                names += name
                return app.getSharedPreferences(prefix + name, mode)
            }
        }
        // This connection supplies only its routing identity. No API key is read
        // because Maps is performed by the app, rather than a remote completion.
        // Foreground routing fixture; the dedicated background test enables it explicitly.
        ForegroundReplyFixture.pin(isolated)
        File(directory, "ai-providers.json").writeText("""
            {"version":1,"providers":[{"id":"custom_map_test","title":"Synthetic Gemini","kind":"GEMINI","model":"synthetic","endpoint":"https://generativelanguage.googleapis.com/v1beta","vision":true}]}
        """.trimIndent())
    }

    @After fun cleanup() {
        owners.forEach(LumoConversation::close)
        names.forEach { app.deleteSharedPreferences(prefix + it) }
        directory.deleteRecursively()
    }

    private fun runMainTest(block: suspend CoroutineScope.() -> Unit) = runBlocking {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
        val pending = scope.async(start = CoroutineStart.UNDISPATCHED) { block() }
        try {
            withTimeout(15_000) {
                while (!pending.isCompleted) {
                    shadowOf(Looper.getMainLooper()).idleFor(java.time.Duration.ofMillis(10))
                    delay(5)
                }
            }
            pending.await()
        } finally { scope.cancel() }
    }

    private suspend fun waitUntil(condition: () -> Boolean) {
        withTimeout(5_000) { while (!condition()) delay(1) }
    }

    private fun chat(provider: ChatProvider, completion: ChatCompletionBackend,
                     lookup: suspend (Context, String) -> List<MapPlace>): LumoConversation =
        LumoConversation(isolated, null, null, homeChat = true, provider = provider,
            completion = completion, placeLookup = lookup).also(owners::add)

    @Test fun naturalNearestQuestionUsesAppMapsForLumoAndConfiguredOnlineProvider() = runMainTest {
        listOf(ChatProvider.LUMO, ChatProvider.fromKey("custom_map_test")).forEach { provider ->
            var requested: String? = null
            var completions = 0
            val owner = chat(provider, ChatCompletionBackend { _, _, _, _, _ ->
                completions++; error("Known places must not ask an online model to guess GPS")
            }) { _, query ->
                requested = query
                listOf(MapPlace(42.36, -71.06, "Synthetic Dunkin"))
            }
            assertTrue(owner.send("Can you tell me where the nearest Dunkin donuts is?"))
            waitUntil { owner.locationConsentPending }
            assertNull(requested); assertEquals(0, completions)
            owner.approveLocationOnce(true)
            waitUntil { !owner.busy }
            assertNull(owner.error)
            assertEquals("Dunkin donuts near me", requested)
            assertEquals(0, completions)
            val reply = owner.messages.last()
            assertEquals(listOf("Maps"), reply.tools)
            assertEquals("Synthetic Dunkin", AssistantPlaceLookup.places(reply.attachments.single()).single().label)
            owner.close()
        }
    }

    @Test fun decliningOnlineChatLocationDoesNotSendAPlaceLookupOrCompletion() = runMainTest {
        var lookups = 0
        val owner = chat(ChatProvider.LUMO, ChatCompletionBackend { _, _, _, _, _ ->
            error("Declined place request must not fall back to an online model")
        }) { _, _ -> lookups++; emptyList() }
        assertTrue(owner.send("Where is the nearest pharmacy?"))
        waitUntil { owner.locationConsentPending }
        owner.approveLocationOnce(false)
        waitUntil { !owner.busy }
        assertEquals(0, lookups)
        assertTrue(owner.error.orEmpty().contains("Location was not approved"))
        assertEquals(1, owner.messages.size)
    }

    @Test fun localOnlyBlocksMapsEvenWhenAnOnlinePrimaryTurnWasManuallyApproved() = runMainTest {
        ChatRoutingSettings.setLocalOnly(isolated, true)
        var lookups = 0
        val owner = chat(ChatProvider.LUMO, ChatCompletionBackend { _, _, _, _, _ ->
            error("Local-only Maps must fail before a model request")
        }) { _, _ -> lookups++; emptyList() }
        assertTrue(owner.send("Where is the nearest Dunkin?", explicitOnline = true))
        waitUntil { !owner.busy }
        assertEquals(0, lookups)
        assertFalse(owner.locationConsentPending)
        assertTrue(owner.error.orEmpty().contains("Local only"))
    }

    @Test fun explicitSearchEngineRequestTakesPriorityOverMapsForLocalAndOnlineChat() = runMainTest {
        listOf(ChatProvider.LOCAL, ChatProvider.LUMO).forEach { provider ->
            var completions = 0
            val owner = chat(provider, ChatCompletionBackend { _, history, _, _, _ ->
                completions++
                assertEquals("Use Google to find Dunkin nearby", history.last().displayText)
                "Synthetic named-source response"
            }) { _, _ -> error("Named-source request must remain in its source path") }
            assertTrue(owner.send("Use Google to find Dunkin nearby"))
            waitUntil { !owner.busy }
            assertNull(owner.error); assertEquals(1, completions)
            assertFalse(owner.locationConsentPending)
            assertEquals("Synthetic named-source response", owner.messages.last().text)
            owner.close()
        }
    }

    @Test fun onlinePlaceQuestionWithNamedCityDoesNotRequestDeviceLocation() = runMainTest {
        var requested: String? = null
        val owner = chat(ChatProvider.LUMO, ChatCompletionBackend { _, _, _, _, _ ->
            error("A named-city place request needs the app map tool")
        }) { _, query -> requested = query; listOf(MapPlace(42.36, -71.06, "Synthetic Boston cafe")) }
        assertTrue(owner.send("Find coffee shops in Boston"))
        waitUntil { !owner.busy }
        assertNull(owner.error); assertEquals("coffee shops in Boston", requested)
        assertFalse(owner.locationConsentPending)
        assertEquals(listOf("Maps"), owner.messages.last().tools)
    }

    @Test fun attachmentsDoNotTurnTheirTextIntoMapActions() = runMainTest {
        var completions = 0
        val owner = chat(ChatProvider.LUMO, ChatCompletionBackend { _, history, _, _, _ ->
            completions++; assertEquals(1, history.last().attachments.size)
            "Synthetic attachment answer"
        }) { _, _ -> error("Attached reference must not trigger map dispatch") }
        assertTrue(owner.stageAttachment { LumoAttachment("Synthetic document", text = "Find Dunkin nearby") })
        assertTrue(owner.send("Find Dunkin nearby"))
        waitUntil { !owner.busy }
        assertNull(owner.error); assertEquals(1, completions)
        assertFalse(owner.locationConsentPending)
    }

    @Test fun localPlanningProseWithABareWhereIsAnOrdinaryAnswerWithoutAMapsClassifier() = runMainTest {
        // Keep the multi-step text on the ordinary answer path rather than the task-plan splitter.
        assertTrue(isolated.getSharedPreferences("circle_custom", 0).edit().putBoolean(MultiRequestPlanPreferences.KEY, false).commit())
        val prompts = mutableListOf<String>()
        val owner = chat(ChatProvider.LOCAL, ChatCompletionBackend { _, _, prompt, _, _ ->
            prompts += prompt; "Synthetic ordinary plan."
        }) { _, _ -> error("Ordinary prose must never run a place lookup") }
        assertTrue(owner.send(DAY_AT_HOME))
        waitUntil { !owner.busy }
        assertNull(owner.error); assertFalse(owner.locationConsentPending)
        assertEquals("Synthetic ordinary plan.", owner.messages.last().text)
        assertTrue(owner.messages.last().tools.isEmpty())
        assertEquals(1, prompts.size)
        assertFalse("No private Maps instruction for ordinary prose", AssistantPlaceLookup.MARKER in prompts.single())
    }

    @Test fun looseEligibleQuestionWithInventedOrNonPlaceClassifierOutputNeverLooksUpOrAsksLocation() = runMainTest {
        val question = "Explain the place value of the digit 7 in 4725."
        assertTrue(AssistantPlaceLookup.eligible(question)); assertNull(AssistantPlaceLookup.query(question))
        listOf("{\"ripple_map_search\":{\"query\":\"digit museum\"}}", "{\"ripple_map_search\":{\"query\":\"place value\"}}",
            "{\"ripple_map_search\":").forEach { output ->
            var lookups = 0
            val owner = chat(ChatProvider.LOCAL, ChatCompletionBackend { _, _, _, _, _ -> output }) { _, _ -> lookups++; emptyList() }
            assertTrue(owner.send(question))
            waitUntil { !owner.busy }
            assertNull("Invalid private classifier output is not a user error: $output", owner.error)
            assertEquals(output, 0, lookups); assertFalse(owner.locationConsentPending)
            assertTrue(owner.messages.last().tools.isEmpty())
            owner.close()
        }
    }

    @Test fun privateModelPlaceDecisionDoesNotOwnTheAppMapReplyEvenWhenNoMatchesAreFound() = runMainTest {
        val question = "Which cafes would you suggest in Paris?"
        assertTrue(AssistantPlaceLookup.eligible(question)); assertNull(AssistantPlaceLookup.query(question))
        listOf(listOf(MapPlace(48.86, 2.35, "Synthetic Paris cafe")), emptyList()).forEach { found ->
            var completions = 0
            var lookedUp: String? = null
            val owner = chat(ChatProvider.LOCAL, ChatCompletionBackend { _, _, _, _, _ ->
                completions++
                "{\"ripple_map_search\":{\"query\":\"cafes in Paris\"}}"
            }) { _, query -> lookedUp = query; found }
            assertTrue(owner.send(question)); waitUntil { !owner.busy }
            assertNull(owner.error); assertEquals(1, completions); assertEquals("cafes in Paris", lookedUp)
            val reply = owner.messages.last()
            assertEquals(listOf("Maps"), reply.tools)
            assertEquals(ReplySource.RIPPLE, reply.replySource)
            assertEquals(found.isNotEmpty(), reply.attachments.isNotEmpty())
            assertTrue(if (found.isEmpty()) reply.text.startsWith("No matching places") else reply.text.startsWith("Place results"))
            owner.close()
        }
    }

    @Test fun nonPlaceClassifierFallbackRetainsItsGeneratedSource() = runMainTest {
        val question = "Explain the place value of the digit 7 in 4725."
        val owner = chat(ChatProvider.LOCAL, ChatCompletionBackend { _, _, _, _, _ ->
            "Synthetic explanation of place value."
        }) { _, _ -> error("A non-place explanation cannot call Maps") }
        assertTrue(owner.send(question)); waitUntil { !owner.busy }
        assertNull(owner.error)
        val reply = owner.messages.last()
        assertEquals("Synthetic explanation of place value.", reply.text)
        assertTrue(reply.tools.isEmpty()); assertTrue(reply.attachments.isEmpty())
        assertEquals(ReplySource.provider(ChatProvider.LOCAL), reply.replySource)
    }

    @Test fun removedOnlineProviderCannotUseMapsWhileItsChatIsRestored() = runMainTest {
        var lookups = 0
        val owner = chat(ChatProvider.fromKey("custom_map_test"), ChatCompletionBackend { _, _, _, _, _ ->
            error("Removed provider must not run a completion")
        }) { _, _ -> lookups++; emptyList() }
        assertTrue(File(directory, "ai-providers.json").delete())
        assertTrue(owner.send("Where is the nearest Dunkin?"))
        waitUntil { !owner.busy }
        assertEquals(0, lookups); assertFalse(owner.locationConsentPending)
        assertTrue(owner.error.orEmpty().contains("connection was removed"))
    }
}

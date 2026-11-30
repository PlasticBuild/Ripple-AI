package com.plasticbuild.ripple

import kotlinx.coroutines.runBlocking
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import java.util.UUID

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], shadows = [HostAtomicFile::class])
class LocalScenarioIsolationTest {
    private val app get() = RuntimeEnvironment.getApplication()
    @Before fun reset() = runBlocking {
        app.getSharedPreferences("circle_custom", 0).edit().clear().commit()
        UserMemoryStore.setEnabled(app, true)
        UserMemoryStore.setAutoLearn(app, true)
        UserMemoryStore.save(app, "")
    }

    @Test fun disabledDefaultsDoNotWritePreferences() {
        val prefs = app.getSharedPreferences("circle_custom", 0)
        val before = prefs.all.toMap()
        assertFalse(LocalScenarioSettings.enabled(app)); assertFalse(LocalScenarioSettings.thorough(app))
        assertEquals(before, prefs.all)
    }

    @Test fun hypotheticalFirstPersonInputAndReportsNeverBecomePersonalMemory() = runBlocking<Unit> {
        val question = LumoMessage("user", "Explore scenario: I live beside a new railway. What might change?")
        val report = LumoMessage("assistant", "I prefer living near trains.", tools = listOf(LocalScenarioTool.MARKER))
        val chat = StoredLumoChat(UUID.randomUUID().toString(), "Synthetic scenario", 1, 2,
            listOf(question, report), provider = ChatProvider.LOCAL.key)
        var completions = 0
        assertEquals(0, UserMemoryStore.learn(app, chat) { _, _ -> completions++; error("Scenario must not be a memory candidate") })
        assertEquals(0, completions)
        assertEquals("", UserMemoryStore.document.value)
    }

    @Test fun summaryExcludesScenarioFactsButRetainsTheirOriginalMarkedTurns() {
        val question = LumoMessage("user", "Explore scenario: What if SYNTHETIC_SCENARIO_MARKER changes?")
        val report = LumoMessage("assistant", "SYNTHETIC_SCENARIO_MARKER is hypothetical.", tools = listOf(LocalScenarioTool.MARKER))
        val history = listOf(question, report) + (0 until 22).map { index ->
            LumoMessage(if (index % 2 == 0) "user" else "assistant",
                "Ordinary turn $index contains a completed request and an unresolved decision. ".repeat(5))
        }
        val candidate = requireNotNull(ChatContextSummary.candidate(history))
        assertFalse(candidate.source.contains("SYNTHETIC_SCENARIO_MARKER"))
        val cache = JSONObject().put("version", 2).put("count", candidate.count)
            .put("fingerprint", candidate.fingerprint).put("summary", "Ordinary completed turns and unresolved decisions.")
        val compact = ChatContextSummary.apply(history, cache)
        assertTrue(compact.size < history.size)
        assertSame(question, compact[1]); assertSame(report, compact[2])
        assertFalse(compact[0].text.contains("SYNTHETIC_SCENARIO_MARKER"))
        assertSame(history, ChatContextSummary.apply(history, JSONObject(cache.toString()).put("version", 1)))
        val unmarked = report.copy(tools = emptyList())
        assertNotEquals(ChatContextSummary.fingerprint(listOf(report)), ChatContextSummary.fingerprint(listOf(unmarked)))
    }
}

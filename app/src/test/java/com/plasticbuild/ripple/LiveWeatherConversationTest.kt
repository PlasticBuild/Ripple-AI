package com.plasticbuild.ripple

import kotlinx.coroutines.runBlocking
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

/** Opt-in network test: no personal data, memory, model downloads or real device GPS. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], manifest = Config.NONE)
class LiveWeatherConversationTest {
    @Test fun naturalWeatherConversationWithRealOnlineTransport() = runBlocking {
        if (System.getProperty("ripple.live.services") != "true") return@runBlocking
        val app = RuntimeEnvironment.getApplication()
        app.getSharedPreferences("circle_custom", 0).edit().clear().commit()
        val evidence = JSONArray()
        val history = mutableListOf<LumoMessage>()
        // Synthetic public Boston coordinates. This is not the user's location.
        val questions = listOf("What is the weather like today?", "Can you check Google for my local weather?", "Check DuckDuckGo instead")
        try {
            for ((index, question) in questions.withIndex()) {
                history += LumoMessage("user", question)
                val tools = mutableListOf<String>(); val progress = mutableListOf<String?>(); val phases = mutableListOf<String>()
                val backend = AssistantHelpBackend { invocation, _ ->
                    phases += invocation.phase.name
                    val prepared = AssistantOnlineTools.prepare(app, history, invocation, { true }, { progress += it }, { tools += it },
                        weather = { query, source -> WeatherAssist.prepare(app, query, source, { true }, { progress += it }, locate = { 42.361234 to -71.061234 }) })
                    LumoTransport.request(LumoProtocol.payload(prepared.history, systemPrompt = prepared.prompt, visualSearchPrompt = false,
                        allowWebSearch = prepared.allowWebSearch))
                }
                val answer = if (index == 0) {
                    // The direct-Lumo route used by the main and voice assistant chats.
                    backend.complete(AssistantHelpInvocation(ChatProvider.LUMO, history.toList(), LumoConversation.HOME_SYSTEM_PROMPT,
                        false, false, AssistantHelpPhase.ANSWER)) { }
                } else AssistantDelegation.complete(ChatProvider.LOCAL, history.toList(), "Prompt", false, false,
                    false, false, ChatProvider.LUMO, backend) { }
                evidence.put(JSONObject().put("question", question).put("answer", answer).put("tools", JSONArray(tools))
                    .put("progress", JSONArray(progress)).put("phases", JSONArray(phases)))
                if (index == 0) {
                    assertTrue(tools.contains("Weather")); assertTrue(answer.any(Char::isDigit))
                    assertFalse(Regex("(?:no|don't have|do not have|cannot access|can't access).{0,35}(?:gps|your (?:current )?location)", RegexOption.IGNORE_CASE).containsMatchIn(answer))
                } else {
                    assertTrue(tools.contains(if (index == 1) "Google" else "DuckDuckGo"))
                    assertEquals(listOf("HELPER"), phases)
                }
                history += LumoMessage("assistant", answer)
            }
        } catch (failure: Throwable) {
            evidence.put(JSONObject().put("failure", failure.message ?: failure.javaClass.simpleName)); throw failure
        } finally {
            System.getProperty("ripple.live.evidence")?.let { java.io.File(it).writeText(evidence.toString(2)) }
        }
    }
}

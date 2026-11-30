package com.plasticbuild.ripple

import java.io.IOException
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], manifest = Config.NONE)
class LmStudioProtocolTest {
    private fun record(vision: Boolean = false) = ProviderRecord("custom_server", "My server", ProviderKind.LM_STUDIO,
        "models/exact-name", "https://lan.example.test/v1", vision)
    @Test fun nativeChatUsesExactServerModelAndVisibleHistoryWithoutApiFunctions() {
        val history = listOf(LumoMessage("user", "Synthetic prior question"), LumoMessage("assistant", "Synthetic answer"),
            LumoMessage("user", "Continue that answer"))
        val request = OnlineProviderProtocol.request(record(), history, "Approved Ripple instructions")
        assertEquals("https://lan.example.test/v1/chat/completions", request.url)
        val json = JSONObject(request.bytes.toString(Charsets.UTF_8))
        assertEquals("models/exact-name", json.getString("model"))
        assertTrue(json.getBoolean("stream"))
        assertFalse(json.has("tools")); assertFalse(json.has("tool_choice"))
        assertFalse(json.has("previous_response_id"))
        val messages = json.getJSONArray("messages")
        assertEquals(4, messages.length())
        assertEquals("system", messages.getJSONObject(0).getString("role"))
        assertEquals("assistant", messages.getJSONObject(2).getString("role"))
        assertTrue(messages.getJSONObject(3).toString().contains("Continue that answer"))
    }
    @Test fun photosAreRefusedUnlessExactServerModelWasExplicitlyVerified() {
        val history = listOf(LumoMessage("user", "Read this synthetic photo",
            listOf(LumoAttachment("photo", listOf(LumoImage(PhotoPrivacyFixtures.JPEG))))))
        assertTrue(runCatching { OnlineProviderProtocol.request(record(), history, "") }.exceptionOrNull() is IOException)
        val json = JSONObject(OnlineProviderProtocol.request(record(true), history, "").bytes.toString(Charsets.UTF_8))
        val parts = json.getJSONArray("messages").getJSONObject(1).getJSONArray("content")
        assertEquals(2, parts.length())
        assertEquals("image_url", parts.getJSONObject(1).getString("type"))
        assertEquals("data:image/jpeg;base64,${PhotoPrivacyFixtures.JPEG}",
            parts.getJSONObject(1).getJSONObject("image_url").getString("url"))
    }
    @Test fun sseStreamsOnlyAnswerContentAndRequiresTerminalDone() {
        val stream = OnlineProviderStream(ProviderKind.LM_STUDIO)
        stream.accept("""{"choices":[{"delta":{"reasoning_content":"private reasoning"},"finish_reason":null}]}""")
        stream.accept("""{"choices":[{"delta":{"content":"Visible "},"finish_reason":null}]}""")
        stream.accept("""{"choices":[{"delta":{"content":"answer"},"finish_reason":"stop"}]}""")
        assertEquals("Visible answer", stream.text)
        assertTrue(runCatching { stream.result() }.exceptionOrNull() is IOException)
        stream.accept("[DONE]")
        assertEquals("Visible answer", stream.result())
    }
    @Test fun apiFunctionsAreRefusedAndOutputLimitsKeepTheirCompletionReason() {
        listOf("""{"tool_calls":[{"function":{"name":"unknown","arguments":"{}"}}]}""",
            """{"function_call":{"name":"unknown","arguments":"{}"}}""",
            """{"tool_calls":{"unexpected":"shape"}}""").forEach { delta ->
            val failure = runCatching { OnlineProviderStream(ProviderKind.LM_STUDIO).accept(
                """{"choices":[{"delta":$delta,"finish_reason":null}]}""") }.exceptionOrNull()
            assertTrue(failure is IOException)
            assertTrue(failure!!.message!!.contains("Nothing was executed"))
        }
        val stream = OnlineProviderStream(ProviderKind.LM_STUDIO)
        stream.accept("""{"choices":[{"delta":{"content":"Partial"},"finish_reason":"length"}]}""")
        assertEquals("Partial", stream.text)
        assertEquals(AssistantCompletionReason.OUTPUT_LIMIT, stream.reason)
        assertFalse(stream.done)
        assertTrue(runCatching { stream.result() }.exceptionOrNull() is IOException)
        stream.accept("[DONE]")
        assertTrue(stream.done)
        assertEquals("Partial", stream.result())
        assertEquals(AssistantCompletionReason.OUTPUT_LIMIT, stream.reason)
    }
}

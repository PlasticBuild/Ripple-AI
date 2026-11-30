package com.plasticbuild.ripple

import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.IOException

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], manifest = Config.NONE)
class OnlineProviderProtocolTest {
    private val messages = listOf(
        LumoMessage("user", "Read Türkçe", listOf(LumoAttachment("photo", listOf(LumoImage(PhotoPrivacyFixtures.JPEG))))),
        LumoMessage("assistant", "Earlier answer"), LumoMessage("user", "Explain"),
    )
    private fun record(kind: ProviderKind, vision: Boolean = true) = ProviderRecord("custom_test", "My API", kind, "chosen-model", if (kind == ProviderKind.OPENAI_COMPATIBLE) "https://example.test/v1" else "", vision)
    private fun payload(kind: ProviderKind) = JSONObject(OnlineProviderProtocol.request(record(kind), messages, "Instructions").bytes.toString(Charsets.UTF_8))
    @Test fun everyOnlineAdapterUsesPreferredVariantWhileRetainingOrdinaryModel() {
        listOf(ProviderKind.OPENAI, ProviderKind.GEMINI, ProviderKind.CLAUDE, ProviderKind.GROK, ProviderKind.OPENAI_COMPATIBLE).forEach { kind ->
            val selected = record(kind).copy(preferredModel = "preferred-model")
            val request = OnlineProviderProtocol.request(selected, messages, "Instructions")
            if (kind == ProviderKind.GEMINI) assertTrue(request.url.contains("/models/preferred-model:"))
            else assertEquals("preferred-model", JSONObject(request.bytes.toString(Charsets.UTF_8)).getString("model"))
            assertEquals("chosen-model", selected.model)
        }
    }

    @Test fun responsesKeepsRolesOriginalImageAndDoesNotCreateServerConversation() {
        val request = OnlineProviderProtocol.request(record(ProviderKind.OPENAI), messages, "Instructions")
        val json = JSONObject(request.bytes.toString(Charsets.UTF_8))
        assertEquals("https://api.openai.com/v1/responses", request.url)
        assertFalse(json.getBoolean("store")); assertTrue(json.getBoolean("stream"))
        assertFalse(json.has("previous_response_id")); assertFalse(json.has("max_output_tokens"))
        assertEquals("Instructions", json.getString("instructions"))
        val input = json.getJSONArray("input")
        assertEquals(3, input.length()); assertEquals("assistant", input.getJSONObject(1).getString("role"))
        assertEquals("data:image/jpeg;base64,${PhotoPrivacyFixtures.JPEG}", input.getJSONObject(0).getJSONArray("content").getJSONObject(1).getString("image_url"))
    }
    @Test fun geminiUsesModelRoleAndInlinePhotoWithoutKeyInURL() {
        val request = OnlineProviderProtocol.request(record(ProviderKind.GEMINI), messages, "Instructions")
        assertFalse(request.url.contains("key=")); assertTrue(request.url.endsWith(":streamGenerateContent?alt=sse"))
        val contents = payload(ProviderKind.GEMINI).getJSONArray("contents")
        assertEquals("model", contents.getJSONObject(1).getString("role"))
        assertEquals(PhotoPrivacyFixtures.JPEG, contents.getJSONObject(0).getJSONArray("parts").getJSONObject(1).getJSONObject("inlineData").getString("data"))
    }
    @Test fun claudeSeparatesSystemAndEmbedsJPEG() {
        val json = payload(ProviderKind.CLAUDE)
        assertEquals("Instructions", json.getString("system"))
        assertEquals(4096, json.getInt("max_tokens"))
        assertEquals("image/jpeg", json.getJSONArray("messages").getJSONObject(0).getJSONArray("content").getJSONObject(1).getJSONObject("source").getString("media_type"))
    }
    @Test fun compatibleAdapterDoesNotSendLumoToolsOrModel() {
        val json = payload(ProviderKind.OPENAI_COMPATIBLE)
        assertEquals("chosen-model", json.getString("model")); assertFalse(json.has("tools"))
    }
    @Test fun grokUsesOfficialApiWithSelectedModelAndPhotoWithoutLumoTools() {
        val request = OnlineProviderProtocol.request(record(ProviderKind.GROK), messages, "Instructions")
        assertEquals("https://api.x.ai/v1/chat/completions", request.url)
        val json = JSONObject(request.bytes.toString(Charsets.UTF_8))
        assertEquals("chosen-model", json.getString("model"))
        assertTrue(json.getBoolean("stream")); assertFalse(json.has("tools"))
        val turns = json.getJSONArray("messages")
        assertEquals("system", turns.getJSONObject(0).getString("role"))
        assertEquals("Instructions", turns.getJSONObject(0).getString("content"))
        assertEquals("assistant", turns.getJSONObject(2).getString("role"))
        assertEquals("data:image/jpeg;base64,${PhotoPrivacyFixtures.JPEG}",
            turns.getJSONObject(1).getJSONArray("content").getJSONObject(1).getJSONObject("image_url").getString("url"))
        assertTrue(runCatching { OnlineProviderProtocol.request(record(ProviderKind.GROK, false), messages, "") }.exceptionOrNull() is IOException)
    }
    @Test fun malformedPhotoIsRejectedBeforeAnApiRequestCanBeCreated() {
        val invalid = listOf(LumoMessage("user", "Read", listOf(LumoAttachment("photo", listOf(LumoImage("/9j/2Q=="))))))
        listOf(ProviderKind.OPENAI, ProviderKind.GEMINI, ProviderKind.CLAUDE, ProviderKind.GROK, ProviderKind.OPENAI_COMPATIBLE).forEach { kind ->
            assertTrue(kind.toString(), runCatching { OnlineProviderProtocol.request(record(kind), invalid, "") }.exceptionOrNull() is IOException)
        }
    }
    @Test fun everyApiAdapterStripsLegacyPhotoCommentsWithoutChangingSavedAttachment() {
        val raw = android.util.Base64.decode(PhotoPrivacyFixtures.JPEG, android.util.Base64.DEFAULT)
        val comment = "Private GPS capture metadata".toByteArray()
        val length = comment.size + 2
        val tagged = raw.copyOfRange(0, 2) +
            byteArrayOf(0xff.toByte(), 0xfe.toByte(), (length shr 8).toByte(), length.toByte()) +
            comment + raw.copyOfRange(2, raw.size)
        val encoded = android.util.Base64.encodeToString(tagged, android.util.Base64.NO_WRAP)
        val attachment = LumoImage(encoded)
        val history = listOf(LumoMessage("user", "Read", listOf(LumoAttachment("photo", listOf(attachment)))))
        listOf(ProviderKind.OPENAI, ProviderKind.GEMINI, ProviderKind.CLAUDE, ProviderKind.GROK, ProviderKind.OPENAI_COMPATIBLE).forEach { kind ->
            val json = JSONObject(OnlineProviderProtocol.request(record(kind), history, "").bytes.toString(Charsets.UTF_8))
            val outgoing = when (kind) {
                ProviderKind.OPENAI -> json.getJSONArray("input").getJSONObject(0).getJSONArray("content").getJSONObject(1).getString("image_url").substringAfter("base64,")
                ProviderKind.GEMINI -> json.getJSONArray("contents").getJSONObject(0).getJSONArray("parts").getJSONObject(1).getJSONObject("inlineData").getString("data")
                ProviderKind.CLAUDE -> json.getJSONArray("messages").getJSONObject(0).getJSONArray("content").getJSONObject(1).getJSONObject("source").getString("data")
                else -> json.getJSONArray("messages").getJSONObject(1).getJSONArray("content").getJSONObject(1).getJSONObject("image_url").getString("url").substringAfter("base64,")
            }
            assertEquals(kind.toString(), PhotoPrivacyFixtures.JPEG, outgoing)
        }
        assertEquals(encoded, attachment.jpeg)
    }
    @Test fun textOnlyConnectionRejectsPhotoBeforeNetwork() {
        assertTrue(runCatching { OnlineProviderProtocol.request(record(ProviderKind.OPENAI, false), messages, "") }.exceptionOrNull() is IOException)
    }
    @Test fun responsesRequiresCompletedEventAndRejectsLateFailure() {
        val stream = OnlineProviderStream(ProviderKind.OPENAI)
        stream.accept("""{"type":"response.output_text.delta","delta":"Hello"}""")
        stream.accept("[DONE]")
        assertTrue(runCatching { stream.result() }.exceptionOrNull() is IOException)
        assertTrue(runCatching { stream.accept("""{"type":"response.failed"}""") }.exceptionOrNull() is IOException)
        val finished = OnlineProviderStream(ProviderKind.OPENAI)
        finished.accept("""{"type":"response.output_text.delta","delta":"Hello"}"""); finished.accept("""{"type":"response.completed"}""")
        assertEquals("Hello", finished.result())
    }
    @Test fun responsesShowsProviderRefusalInsteadOfReplacingItWithEmptyReplyError() {
        val stream = OnlineProviderStream(ProviderKind.OPENAI)
        stream.accept("""{"type":"response.refusal.delta","delta":"I cannot "}""")
        stream.accept("""{"type":"response.refusal.delta","delta":"help with that request."}""")
        assertEquals("I cannot help with that request.", stream.text)
        stream.accept("""{"type":"response.refusal.done","refusal":"I cannot help with that request."}""")
        assertFalse(stream.done)
        stream.accept("""{"type":"response.completed"}""")
        assertEquals("I cannot help with that request.", stream.result())
        assertEquals(AssistantCompletionReason.COMPLETED, stream.reason)
    }
    @Test fun geminiHidesReasoningAndReportsTypedTruncationWithoutCallingItComplete() {
        val stream = OnlineProviderStream(ProviderKind.GEMINI)
        stream.accept("""{"candidates":[{"content":{"parts":[{"text":"private reasoning","thought":true},{"text":"Answer"}]},"finishReason":"STOP"}]}""")
        assertEquals("Answer", stream.result())
        val capped = OnlineProviderStream(ProviderKind.GEMINI)
        capped.accept("""{"candidates":[{"content":{"parts":[{"text":"Partial"}]},"finishReason":"MAX_TOKENS"}]}""")
        assertEquals("Partial", capped.result())
        assertEquals(AssistantCompletionReason.OUTPUT_LIMIT, capped.reason)
    }
    @Test fun claudeIgnoresThinkingAndRequiresMessageStop() {
        val stream = OnlineProviderStream(ProviderKind.CLAUDE)
        stream.accept("""{"type":"content_block_delta","delta":{"type":"thinking_delta","thinking":"Hidden"}}""")
        stream.accept("""{"type":"content_block_delta","delta":{"type":"text_delta","text":"Answer"}}""")
        assertTrue(runCatching { stream.result() }.exceptionOrNull() is IOException)
        stream.accept("""{"type":"message_stop"}"""); assertEquals("Answer", stream.result())
    }
    @Test fun credentialsAndRedirectQueriesAreRejectedInEndpoints() {
        listOf("http://example.test/v1", "https://key@example.test/v1", "https://example.test/v1?key=secret", "https://example.test/v1#x").forEach {
            assertTrue(runCatching { ProviderRegistry.endpoint(ProviderKind.OPENAI_COMPATIBLE, it) }.isFailure)
        }
        assertTrue(runCatching { ProviderRegistry.endpoint(ProviderKind.OPENAI, "https://other.test/v1") }.isFailure)
        assertEquals("https://api.x.ai/v1", ProviderRegistry.endpoint(ProviderKind.GROK, ""))
        assertEquals("https://api.x.ai/v1", ProviderRegistry.endpoint(ProviderKind.GROK, "https://api.x.ai/v1/"))
        listOf("https://grok.com", "https://api.x.ai.evil.test/v1", "https://api.x.ai/v1?key=secret").forEach {
            assertTrue(runCatching { ProviderRegistry.endpoint(ProviderKind.GROK, it) }.isFailure)
        }
    }
    @Test fun grokStreamsVisibleTextAndWaitsForCompletionWithoutExposingReasoning() {
        val stream = OnlineProviderStream(ProviderKind.GROK)
        stream.accept("""{"choices":[{"delta":{"reasoning_content":"Hidden thoughts"},"finish_reason":null}]}""")
        stream.accept("""{"choices":[{"delta":{"content":"Hello "},"finish_reason":null}]}""")
        stream.accept("""{"choices":[{"delta":{"content":"Türkçe"},"finish_reason":"stop"}]}""")
        assertFalse(stream.done)
        assertTrue(runCatching { stream.result() }.exceptionOrNull() is IOException)
        stream.accept("[DONE]")
        assertEquals("Hello Türkçe", stream.result())
        val truncated = OnlineProviderStream(ProviderKind.GROK)
        truncated.accept("""{"choices":[{"delta":{"content":"Partial"},"finish_reason":"length"}]}""")
        assertFalse(truncated.done)
        assertTrue(runCatching { truncated.result() }.exceptionOrNull() is IOException)
        truncated.accept("[DONE]")
        assertEquals("Partial", truncated.result())
        assertEquals(AssistantCompletionReason.OUTPUT_LIMIT, truncated.reason)
        assertTrue(runCatching { OnlineProviderStream(ProviderKind.GROK).accept("""{"error":{"message":"Denied"}}""") }.exceptionOrNull() is IOException)
    }
    @Test fun claudePreservesInitialTextAndAllowsNullInterimStopReason() {
        val stream = OnlineProviderStream(ProviderKind.CLAUDE)
        stream.accept("""{"type":"content_block_start","content_block":{"type":"text","text":"First "}}""")
        stream.accept("""{"type":"message_delta","delta":{"stop_reason":null}}""")
        stream.accept("""{"type":"content_block_delta","delta":{"type":"text_delta","text":"answer"}}""")
        stream.accept("""{"type":"message_stop"}""")
        assertEquals("First answer", stream.result())
    }
    @Test fun geminiNullInterimFinishReasonDoesNotDropAnswer() {
        val stream = OnlineProviderStream(ProviderKind.GEMINI)
        stream.accept("""{"candidates":[{"content":{"parts":[{"text":"Answer"}]},"finishReason":null}]}""")
        assertFalse(stream.done)
        stream.accept("""{"candidates":[{"finishReason":"STOP"}]}""")
        assertEquals("Answer", stream.result())
    }
    @Test fun responsesLimitIsTypedOnlyForTheExactMaxOutputReason() {
        val stream = OnlineProviderStream(ProviderKind.OPENAI)
        stream.accept("""{"type":"response.output_text.delta","delta":"Partial"}""")
        stream.accept("""{"type":"response.incomplete","response":{"incomplete_details":{"reason":"max_output_tokens"}}}""")
        assertEquals("Partial", stream.result()); assertEquals(AssistantCompletionReason.OUTPUT_LIMIT, stream.reason)
        for (reason in listOf("content_filter", "timeout", "unknown")) {
            val rejected = OnlineProviderStream(ProviderKind.OPENAI)
            assertTrue(runCatching { rejected.accept("""{"type":"response.incomplete","response":{"incomplete_details":{"reason":"$reason"}}}""") }.exceptionOrNull() is IOException)
        }
    }
    @Test fun claudeLimitStillRequiresItsActualTerminalEnvelopeAndDoneAloneIsUnknown() {
        val stream = OnlineProviderStream(ProviderKind.CLAUDE)
        stream.accept("""{"type":"content_block_delta","delta":{"type":"text_delta","text":"Partial"}}""")
        stream.accept("""{"type":"message_delta","delta":{"stop_reason":"max_tokens"}}""")
        assertTrue(runCatching { stream.result() }.exceptionOrNull() is IOException)
        stream.accept("""{"type":"message_stop"}""")
        assertEquals("Partial", stream.result()); assertEquals(AssistantCompletionReason.OUTPUT_LIMIT, stream.reason)
        val unknown = OnlineProviderStream(ProviderKind.OPENAI_COMPATIBLE)
        unknown.accept("""{"choices":[{"delta":{"content":"Answer"}}]}"""); unknown.accept("[DONE]")
        assertEquals("Answer", unknown.result()); assertEquals(AssistantCompletionReason.UNKNOWN, unknown.reason)
    }
}

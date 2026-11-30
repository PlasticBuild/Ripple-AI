package com.plasticbuild.ripple

import com.google.gson.stream.JsonReader
import com.google.gson.stream.JsonWriter
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.StringReader
import java.io.StringWriter

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], manifest = Config.NONE)
class ReplySourceTest {
    @Test fun snapshotsKeepOriginalNamesAndDoNotGuessLegacyModels() {
        val source = ReplySource("local", "Local AI", "qwen-4b-q4.gguf", "Qwen3.5-4B")
        val message = LumoMessage("assistant", "Original answer", replySource = source)
        val moved = message.copy(text = "Original answer")
        assertEquals("Local AI · Qwen3.5-4B", moved.replySource?.label)
        assertEquals("Lumo Max", ReplySource.lumo(LumoModel.MAX).label)
        assertEquals("Assistant", LumoMessage("assistant", "Legacy answer").replySource?.label ?: ReplySource.UNKNOWN_LABEL)
        assertEquals("Brave AI", ReplySource.BRAVE.label)
    }
    @Test fun hiddenHelperCannotRenamePrimaryButDirectAndRecoveredAnswersAdoptIt() {
        val published = mutableListOf<ReplySource>()
        val primary = ReplySource("local", "Local AI", "qwen.gguf", "Qwen")
        val selection = ReplySourceSelection(published::add)
        selection.capture(AssistantHelpPhase.ANSWER, primary)
        selection.capture(AssistantHelpPhase.HELPER, ReplySource.BRAVE)
        assertEquals(listOf(primary), published)
        selection.adoptDirectHelper()
        assertEquals(listOf(primary, ReplySource.BRAVE), published)
        val direct = mutableListOf<ReplySource>()
        ReplySourceSelection(direct::add).apply {
            capture(AssistantHelpPhase.HELPER, ReplySource.BRAVE); adoptDirectHelper()
        }
        assertEquals(listOf(ReplySource.BRAVE), direct)
    }
    @Test fun finalAnswerOwnsItsCapturedModelInsteadOfTheDecisionOrHelper() {
        val published = mutableListOf<ReplySource>()
        val selection = ReplySourceSelection(published::add)
        selection.capture(AssistantHelpPhase.DECISION, ReplySource.lumo(LumoModel.LITE))
        selection.capture(AssistantHelpPhase.HELPER, ReplySource.BRAVE)
        selection.capture(AssistantHelpPhase.FINAL, ReplySource.lumo(LumoModel.MAX))
        assertEquals(ReplySource.lumo(LumoModel.MAX), published.last())
        assertFalse(published.contains(ReplySource.BRAVE))
    }
    @Test fun localSourceUsesTheAdmittedWeightsAndImportedSourceDoesNotInventAnArchitecture() {
        val local = LocalModelExecution(LocalModelExecutionPhase.ANSWER, "Qwen3.5-4B", "Qwen3.5-4B-Q4_K_M.gguf", "a".repeat(40))
        val source = ReplySource.local(ChatProvider.LOCAL, "Local AI", local)
        assertEquals(local.variant, source.modelId)
        assertEquals(local.name, source.modelTitle)
        val imported = LocalModelExecution(LocalModelExecutionPhase.ANSWER, "Imported model", "My selected GGUF", "b".repeat(64))
        assertEquals("My selected GGUF", ReplySource.local(ChatProvider.LOCAL, "My local profile", imported).modelTitle)
    }
    @Test fun codecPreservesEvidenceAndIgnoresUnknownFields() {
        val original = ReplySource("custom_123", "My server", "org/model-v1", "org/model-v1")
        val output = StringWriter()
        JsonWriter(output).apply { setSerializeNulls(true); ReplySourceCodec.write(this, original); close() }
        val withUnknown = output.toString().dropLast(1) + ",\"future\":{\"route\":\"online\"}}"
        assertEquals(original, ReplySourceCodec.read(JsonReader(StringReader(withUnknown))))
        assertTrue(original.valid())
    }
    @Test fun invalidOrMissingEvidenceStaysGeneric() {
        for (value in listOf("null", "[]", "{}", "{\"providerId\":\"../path\",\"providerTitle\":\"Name\"}",
                "{\"providerId\":\"lumo\",\"providerTitle\":\"Name\",\"modelTitle\":\"Missing ID\"}"))
            assertNull(ReplySourceCodec.read(JsonReader(StringReader(value))))
        assertFalse(ReplySource("lumo", "Bad\nName").valid())
        assertFalse(ReplySource("lumo", "Lumo", "x".repeat(161), "Long").valid())
    }
    @Test fun transportPayloadContainsNoAttributionFields() {
        val secretLabel = "DISPLAY_ONLY_MODEL_LABEL"
        val message = LumoMessage("assistant", "Visible text", replySource = ReplySource("local", "Local AI", "model-id", secretLabel))
        val payload = LumoProtocol.payload(listOf(message), visualSearchPrompt = false).toString()
        assertTrue(payload.contains("Visible text"))
        assertFalse(payload.contains(secretLabel)); assertFalse(payload.contains("replySource"))
        assertFalse(payload.contains("providerTitle")); assertFalse(payload.contains("model-id"))
    }
}

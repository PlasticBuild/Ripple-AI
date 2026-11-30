package com.plasticbuild.ripple

import android.content.Context
import android.content.ContextWrapper
import android.content.SharedPreferences
import kotlinx.coroutines.runBlocking
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import com.plasticbuild.ripple.maps.AssistantPlaceLookup
import java.util.UUID

/** Payload/native-input checks only: no location fix, model inference or network request. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], manifest = Config.NONE)
class DeviceLocationModelContextTest {
    private val base get() = RuntimeEnvironment.getApplication()
    private val prefix = "device-location-context-${UUID.randomUUID()}-"
    private val names = mutableSetOf<String>()
    private val context = object : ContextWrapper(base) {
        override fun getApplicationContext(): Context = this
        override fun getSharedPreferences(name: String, mode: Int): SharedPreferences {
            names += name
            return base.getSharedPreferences(prefix + name, mode)
        }
    }
    private val latitude = "42.1234567"
    private val longitude = "-71.7654321"
    private val coordinates = """[{"latitude":$latitude,"longitude":$longitude,"label":"PRIVATE_GPS_CARD"}]"""
    private val history get() = listOf(
        LumoMessage("user", "Show my current location", id = "location-question"),
        LumoMessage("assistant", "Your current location is shown below.",
            listOf(LumoAttachment(AssistantPlaceLookup.DEVICE_LOCATION_ATTACHMENT, text = coordinates)),
            id = "location-card", tools = listOf("Maps")),
        LumoMessage("user", "Now explain a rainbow.", id = "ordinary-followup"),
    )

    @After fun removeOnlyOwnedPreferences() { names.forEach { base.deleteSharedPreferences(prefix + it) } }

    private fun assertPrivateCoordinatesAbsent(text: String) {
        assertFalse(text, text.contains(latitude))
        assertFalse(text, text.contains(longitude))
        assertFalse(text, text.contains("PRIVATE_GPS_CARD"))
    }

    private fun wires(messages: List<LumoMessage>, system: String = "A neutral assistant"): List<String> =
        listOf(LumoProtocol.payload(messages, systemPrompt = system, visualSearchPrompt = false).toString()) +
            listOf(ProviderKind.OPENAI, ProviderKind.GEMINI, ProviderKind.CLAUDE,
                ProviderKind.GROK, ProviderKind.OPENAI_COMPATIBLE).map { kind ->
                val record = ProviderRecord("custom_test", "Synthetic API", kind, "test-model",
                    if (kind == ProviderKind.OPENAI_COMPATIBLE) "https://example.test/v1" else "")
                OnlineProviderProtocol.request(record, messages, system).bytes.toString(Charsets.UTF_8)
            }

    private fun assertOriginalCardUnchanged(original: List<LumoMessage>) {
        assertEquals(coordinates, original[1].attachments.single().text)
        assertEquals(AssistantPlaceLookup.DEVICE_LOCATION_ATTACHMENT, original[1].attachments.single().name)
        assertEquals(listOf("Maps"), original[1].tools)
        assertEquals("Your current location is shown below.", original[1].displayText)
        assertEquals("ordinary-followup", original.last().id)
    }

    @Test fun everyOnlineWireSerializerExcludesHistoricalDeviceCoordinatesWithoutEditingTheCard() {
        val original = history
        wires(original).forEach { wire ->
            assertPrivateCoordinatesAbsent(wire)
            assertTrue(wire.contains("Now explain a rainbow."))
        }
        assertOriginalCardUnchanged(original)
    }

    @Test fun nativeModelInputCannotParaphraseDeviceCoordinatesIntoALaterReply(): Unit = runBlocking {
        val original = history
        val native = LocalChatInput.messages(original, "A neutral assistant")
        assertEquals(original.map { it.role }, native.map { it.role })
        native.forEach { assertPrivateCoordinatesAbsent(it.text) }
        assertEquals(original[1].text, native[1].text)
        assertOriginalCardUnchanged(original)
    }

    @Test fun privacyEnabledAndDisabledBothExcludeTheCardBeforeAnyLocalSummary(): Unit = runBlocking {
        val original = history
        for (enabled in listOf(false, true)) {
            PrivacyProcessingSettings.setEnabled(context, enabled)
            // With privacy on, a missing local model would fail if this GPS JSON
            // reached attachment summarization. The card must be removed first.
            val safe = PrivacyProcessing.prepare(context, original, "A neutral assistant")
            assertEquals(original.map { it.id }, safe.history.map { it.id })
            assertTrue(safe.history[1].attachments.isEmpty())
            wires(safe.history, safe.systemPrompt).forEach(::assertPrivateCoordinatesAbsent)
            assertOriginalCardUnchanged(original)
        }
    }

    @Test fun sameNamedUserDocumentAndOrdinaryPlaceResultRemainModelReadable(): Unit = runBlocking {
        val userDocument = LumoAttachment(AssistantPlaceLookup.DEVICE_LOCATION_ATTACHMENT,
            text = "USER_SELECTED_DOCUMENT_CONTENT")
        val publicPlace = LumoAttachment(AssistantPlaceLookup.RESULT_ATTACHMENT,
            text = "PUBLIC_PLACE_RESULTS_CONTENT")
        val original = listOf(LumoMessage("user", "Read my chosen document", listOf(userDocument)),
            LumoMessage("assistant", "Public place results", listOf(publicPlace)), LumoMessage("user", "Continue"))
        val safe = modelInputHistory(original)
        assertEquals(original, safe)
        wires(safe).forEach { wire ->
            assertTrue(wire.contains("USER_SELECTED_DOCUMENT_CONTENT"))
            assertTrue(wire.contains("PUBLIC_PLACE_RESULTS_CONTENT"))
        }
        val native = LocalChatInput.messages(safe, "A neutral assistant")
        assertTrue(native[0].text.contains("USER_SELECTED_DOCUMENT_CONTENT"))
        assertTrue(native[1].text.contains("PUBLIC_PLACE_RESULTS_CONTENT"))
    }

    @Test fun freshSeparatelyApprovedToolPromptIsNotRemovedWithHistoricalGpsCard(): Unit = runBlocking {
        val approvedPrompt = "A neutral assistant. Approved weather reference: approximate area 42.36,-71.05."
        for (enabled in listOf(false, true)) {
            PrivacyProcessingSettings.setEnabled(context, enabled)
            val safe = PrivacyProcessing.prepare(context, history, approvedPrompt)
            wires(safe.history, safe.systemPrompt).forEach { wire ->
                assertPrivateCoordinatesAbsent(wire)
                assertTrue(wire.contains("Approved weather reference: approximate area 42.36,-71.05."))
            }
        }
    }

    @Test fun compactionAndProviderTransferRetainVisibleCardButCannotReplayCoordinates() {
        val original = history.take(2) + List(16) { index ->
            LumoMessage(if (index % 2 == 0) "user" else "assistant",
                "Synthetic ordinary context ${"descriptive sentence ".repeat(18)}", id = "context-$index")
        } + LumoMessage("user", "A new question", id = "final-turn")
        val candidate = requireNotNull(ChatContextSummary.candidate(original))
        assertPrivateCoordinatesAbsent(candidate.source)
        val cached = JSONObject().put("version", 1).put("count", candidate.count)
            .put("fingerprint", candidate.fingerprint).put("summary", "Earlier ordinary conversation.")
        val compacted = ChatContextSummary.apply(original, cached)
        assertTrue(compacted.any { it.id == "location-card" && it.attachments.single().text == coordinates })
        val safe = modelInputHistory(compacted)
        assertTrue(safe.first { it.id == "location-card" }.attachments.isEmpty())
        wires(safe).forEach(::assertPrivateCoordinatesAbsent)
        assertEquals(coordinates, original[1].attachments.single().text)
    }
}

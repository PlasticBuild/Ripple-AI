package com.plasticbuild.ripple

import android.content.Context
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], manifest = Config.NONE)
class PlainLocalPromptTest {
    private val app: Context get() = RuntimeEnvironment.getApplication()
    @Before fun clear() { app.getSharedPreferences("circle_custom", 0).edit().clear().commit(); ForegroundReplyFixture.pin(app) }

    @Test fun ordinaryQuestionDropsUnrelatedInventoryAndKeepsUserPromptLayers() {
        assertTrue(AssistantPromptSettings.save(app, AssistantPromptContext.GENERAL, ChatProvider.LOCAL, "CUSTOM_GENERAL"))
        assertTrue(AssistantPromptSettings.save(app, AssistantPromptContext.CHAT, ChatProvider.LOCAL, "CUSTOM_CHAT"))
        val prompt = AssistantPromptSettings.conversation(app, ChatProvider.LOCAL, true, false,
            latestQuestion = "How do you eat an apple?")
        assertTrue(prompt.startsWith("CUSTOM_GENERAL")); assertTrue(prompt.endsWith("CUSTOM_CHAT"))
        assertFalse(prompt.contains("Object detection"))
        assertFalse(prompt.contains("local document and conversion tools"))
        assertFalse(prompt.contains(AssistantBuildContext.instruction))
    }

    @Test fun photosExplicitToolsAndUnknownLegacyRequestsRetainCapabilityContext() {
        val inventory = AssistantToolInventory.forOrdinaryLocalChat(app)
        assertTrue(inventory.isNotEmpty())
        for ((question, attached) in listOf("What is this?" to true, "detect objects in this photo" to false, "" to false)) {
            val prompt = AssistantPromptSettings.conversation(app, ChatProvider.LOCAL, true, false,
                latestQuestion = question, hasAttachments = attached)
            assertTrue(prompt.contains(inventory))
        }
    }
    @Test fun documentCapabilityAndCurrentInformationRequestsRetainInventory() {
        val inventory = AssistantToolInventory.forOrdinaryLocalChat(app)
        for (question in listOf("Can you convert documents?", "Convert this to Word", "Merge PDFs",
            "Which file formats do you support?", "Is conversion available?", "Run OCR",
            "What can you do?", "What is the latest news?")) {
            val prompt = AssistantPromptSettings.conversation(app, ChatProvider.LOCAL, true, false,
                latestQuestion = question)
            assertTrue(question, prompt.contains(inventory))
        }
        assertEquals("Document relevance must not change the existing turn reminder", "",
            LocalAssistantCapabilities.turnReminder(app, ChatProvider.LOCAL, "Can you convert documents?"))
    }

    @Test fun earlierUserAttachmentRetainsInventoryForPlainFollowUp() {
        val chat = LumoConversation(app, null, null, homeChat = true, provider = ChatProvider.LOCAL)
        try {
            chat.messages += LumoMessage("user", "Explain these notes", listOf(LumoAttachment("Notes.txt", text = "Public synthetic notes")))
            chat.messages += LumoMessage("assistant", "Here is an explanation.")
            chat.messages += LumoMessage("user", "What about the other one?")
            val inventory = AssistantToolInventory.forOrdinaryLocalChat(app)
            assertTrue(chat.systemPrompt().contains(inventory))
            chat.messages.removeAt(0)
            assertFalse(chat.systemPrompt().contains(inventory))
        } finally { chat.close() }
    }
}

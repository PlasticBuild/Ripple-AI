package com.plasticbuild.ripple

import org.junit.Assert.*
import org.junit.Test

class ChatPresentationMetadataTest {
    private fun message(role: String, value: String?, id: String = role) = ChatMetadataMessage(id, role, value)

    @Test fun travelQuestionBecomesTopicAndReplyBecomesDistinctSummary() {
        val value = ChatMetadataGenerator.generate(listOf(
            message("user", "Could you help me plan a three-day trip to Istanbul?"),
            message("assistant", "Spend day one in Sultanahmet. Visit the Bosphorus on day two, then explore Kadikoy."),
        ), 0)
        assertEquals("Three-day trip to Istanbul", value.title)
        assertTrue(value.preview.startsWith("Spend day one in Sultanahmet."))
        assertFalse(value.preview.contains("Could you help"))
        assertNotEquals(value.title, value.preview)
    }

    @Test fun formatInstructionIsNotTheTopic() {
        val value = ChatMetadataGenerator.generate(listOf(
            message("user", "Explain a ripple in one short sentence."),
            message("assistant", "A ripple is a small wave that spreads across a surface."),
        ), 0)
        assertEquals("Ripple", value.title)
        assertEquals("A ripple is a small wave that spreads across a surface.", value.preview)
    }

    @Test fun summaryReflectsLatestActualAnswerWhileTitleKeepsTopic() {
        val value = ChatMetadataGenerator.generate(listOf(
            message("user", "Plan a trip to Istanbul.", "u1"),
            message("assistant", "Visit the old city.", "a1"),
            message("user", "What about food?", "u2"),
            message("assistant", "Try lentil soup and fresh simit in Kadikoy.", "a2"),
        ), 0)
        assertEquals("Trip to Istanbul", value.title)
        assertTrue(value.preview.contains("lentil soup"))
        assertFalse(value.preview.contains("Visit the old city"))
    }

    @Test fun invisiblePromptsAndAcknowledgmentsAreNotTopics() {
        val value = ChatMetadataGenerator.generate(listOf(
            message("user", null, "hidden"), message("user", "Hello!", "hello"),
            message("user", "Explain ocean currents.", "question"), message("assistant", "Sure!", "filler"),
        ), 1)
        assertEquals("Ocean currents", value.title)
        assertEquals("Sure!", value.preview) // Acknowledgment is a real response, even though it is not a topic.
    }

    @Test fun imageOnlyAndDraftOnlyDoNotInventSubjects() {
        val image = ChatMetadataGenerator.generate(listOf(message("user", null)), 1)
        assertEquals("Snapshot conversation", image.title)
        assertEquals("Photo attachment", image.preview)
        val empty = ChatMetadataGenerator.generate(emptyList(), 0)
        assertEquals("New conversation", empty.title)
        assertEquals("Unsent draft", empty.preview)
    }

    @Test fun originalTurkishCjkAndRtlWordsSurvive() {
        listOf("İstanbul'da üç günlük gezi", "北京三日旅行", "رحلة إلى إسطنبول").forEach { topic ->
            val value = ChatMetadataGenerator.generate(listOf(message("user", topic), message("assistant", "Yanıt: $topic")), 0)
            assertEquals(topic, value.title)
            assertTrue(value.preview.contains(topic))
            assertFalse(value.title.contains('\uFFFD'))
        }
    }

    @Test fun photoReplyProvidesAnExtractedSubjectWithoutReadingHiddenPrompt() {
        val value = ChatMetadataGenerator.generate(listOf(message("user", null),
            message("assistant", "The image shows a red bicycle beside a canal. There are flowers on its basket.")), 1)
        assertEquals("Red bicycle beside a canal", value.title)
        assertTrue(value.preview.contains("flowers"))
        assertFalse(value.title.contains("image shows"))
    }

    @Test fun shortAssistantRepliesArePreservedAndNeverLabeledUnanswered() {
        listOf("Hello.", "Yes", "No", "Okay", "Thanks!").forEach { reply ->
            val value = ChatMetadataGenerator.generate(listOf(
                message("user", "Say hello."), message("assistant", reply)), 0)
            assertEquals(reply, value.preview)
            assertFalse(value.preview.contains("no response", ignoreCase = true))
        }
    }

    @Test fun largeFormattedInputHasBoundedReadableLabels() {
        val value = ChatMetadataGenerator.generate(listOf(
            message("user", "## Please explain **ocean waves** and " + "their movement ".repeat(2000)),
            message("assistant", "**Ocean waves** transfer energy. " + "More information. ".repeat(2000)),
        ), 0)
        assertTrue(value.title.length <= 64)
        assertTrue(value.preview.length <= 180)
        assertFalse(value.title.contains("**"))
        assertFalse(value.title.contains("##"))
        assertTrue(value.preview.startsWith("Ocean waves transfer energy."))
    }

    @Test fun fingerprintTracksVisibleContentAndNeverReadsHiddenBodyOrImages() {
        val first = listOf(message("user", "Ocean waves"), message("assistant", "Waves move energy."))
        assertEquals(ChatMetadataGenerator.fingerprint(first, 0), ChatMetadataGenerator.fingerprint(first.toList(), 0))
        assertNotEquals(ChatMetadataGenerator.fingerprint(first, 0),
            ChatMetadataGenerator.fingerprint(first.dropLast(1) + message("assistant", "Currents move water."), 0))
        assertNotEquals(ChatMetadataGenerator.fingerprint(first, 0), ChatMetadataGenerator.fingerprint(first, 1))
    }
}

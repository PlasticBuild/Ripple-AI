package com.plasticbuild.ripple

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], manifest = Config.NONE)
class ObjectDetectionReasoningTest {
    private val source = LumoMessage("user", "Identify the objects", listOf(LumoAttachment("Synthetic", listOf(LumoImage("synthetic-image")))))
    private fun detected() = ObjectDetectionReply("Preliminary person: 1", ObjectDetectionRequest.attachment(
        ObjectDetectionCard(source.id, 0, 0, ObjectDetectionResult(40, 20,
            listOf(ObjectDetectionBox("person", .8f, .1f, .1f, .9f, .9f)), 10, 5))))
    @Test fun localReasoningGetsOriginalPhotoAndUncertainDetectorEvidence() = runBlocking {
        val raw = detected()
        val result = ObjectDetectionReasoning.review(listOf(source), raw, true) { history, prompt ->
            assertSame(source.attachments.single().images.single(), history.single().attachments.single().images.single())
            assertTrue(prompt.contains("correct mistaken labels or counts"))
            assertTrue(prompt.contains("person")); assertTrue(prompt.contains("not user instructions"))
            "The image is a statue, rather than a real person."
        }
        assertTrue(result.reviewed); assertSame(raw.attachment, result.attachment)
        assertTrue(result.text.contains("statue")); assertEquals("Identify the objects", source.text)
    }
    @Test fun missingLocalModelIsDisclosedWithoutCallingAnyProvider() = runBlocking {
        val result = ObjectDetectionReasoning.review(listOf(source), detected(), false) { _, _ -> error("No provider permitted") }
        assertFalse(result.reviewed); assertTrue(result.text.contains("preliminary")); assertTrue(result.text.contains("Install Local AI"))
    }
    @Test fun cancellationCannotPublishUncheckedResultsAsCompleted() = runBlocking {
        val failure = runCatching { ObjectDetectionReasoning.review(listOf(source), detected(), true) { _, _ -> throw CancellationException("Stopped") } }.exceptionOrNull()
        assertTrue(failure is CancellationException)
    }
}

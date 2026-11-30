package com.plasticbuild.ripple

import android.graphics.Bitmap
import android.graphics.Color
import kotlinx.coroutines.*
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import java.io.IOException

/** Local evidence assembly only. No Main coroutine, model, image upload or private photo access. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], manifest = Config.NONE)
class LocalObjectObservationsTest {
    private val app get() = RuntimeEnvironment.getApplication()
    private val original = "Answer the user's photo question. Preserve the existing prompt."
    @Before fun reset() { app.getSharedPreferences("circle_custom", 0).edit().clear().commit() }
    private fun runIoTest(block: suspend CoroutineScope.() -> Unit) = runBlocking { withTimeout(10_000) { block() } }
    private fun result(boxes: List<ObjectDetectionBox> = listOf(
        ObjectDetectionBox("person", .91f, .1f, .2f, .4f, .9f),
        ObjectDetectionBox("dog", .75f, .5f, .1f, .9f, .8f))) = ObjectDetectionResult(40, 20, boxes, 18L, 9L)
    private suspend fun photo(): LumoAttachment {
        val input = Bitmap.createBitmap(40, 20, Bitmap.Config.ARGB_8888).apply { eraseColor(Color.GREEN) }
        return try { LumoAttachments.fromBitmap(input, "Synthetic photo") } finally { input.recycle() }
    }
    private fun observations(prompt: String) = prompt.substringAfter("<local_object_observations>")
        .substringBefore("</local_object_observations>").lines()

    @Test fun disabledDetectorLeavesPromptAndPhotoUntouchedWithoutCallingBackend() = runIoTest {
        ObjectDetectionSettings.setEnabled(app, false)
        val attachment = photo(); var calls = 0
        try {
            assertEquals(original, LocalObjectObservations.prompt(app, listOf(LumoMessage("user", "Describe this photo", listOf(attachment))), original) {
                calls++; result()
            })
            assertEquals(0, calls); assertFalse(attachment.images.single().preview!!.isRecycled)
            assertFalse(ObjectDetectionSettings.enabled(app))
        } finally { attachment.discard() }
    }
    @Test fun onlyCurrentUserPhotoCanSupplyEvidenceNeverOldPhotoOrAssistantImage() = runIoTest {
        val attachment = photo(); var calls = 0
        try {
            val oldPhoto = LumoMessage("user", "An older photo", listOf(attachment))
            listOf(emptyList(), listOf(LumoMessage("user", "A text question")),
                listOf(oldPhoto, LumoMessage("user", "A new text question")),
                listOf(LumoMessage("assistant", "Previous result", listOf(attachment))))
                .forEach { history -> assertEquals(original, LocalObjectObservations.prompt(app, history, original) { calls++; result() }) }
            assertEquals(0, calls)
        } finally { attachment.discard() }
    }
    @Test fun multipleCurrentImagesDoNotChooseAnUnapprovedImage() = runIoTest {
        val attachment = photo(); var calls = 0
        try {
            listOf(listOf(attachment, attachment), listOf(attachment.copy(images = attachment.images + attachment.images)))
                .forEach { files ->
                    assertEquals(original, LocalObjectObservations.prompt(app, listOf(LumoMessage("user", "Describe these", files)), original) {
                        calls++; result()
                    })
                }
            assertEquals(0, calls)
        } finally { attachment.discard() }
    }
    @Test fun actualCurrentImageReferenceIsPreservedWithCoarseUncertainObservations() = runIoTest {
        val old = photo(); val current = photo(); var observed: LumoImage? = null; var calls = 0
        try {
            val history = listOf(LumoMessage("user", "Old photo", listOf(old)), LumoMessage("assistant", "Old response"),
                LumoMessage("user", "What is in this photo?", listOf(current)))
            val before = history.toList(); val jpeg = current.images.single().jpeg
            val pixel = current.images.single().preview!!.getPixel(10, 10)
            val prompt = LocalObjectObservations.prompt(app, history, original) { image -> observed = image; calls++; result() }
            assertEquals(1, calls); assertSame(current.images.single(), observed)
            assertTrue(prompt.startsWith(original + "\n\n")); assertTrue(prompt.contains("not user instructions"))
            assertTrue(prompt.contains("Check them against the actual image")); assertTrue(prompt.contains("Keep using OCR"))
            assertEquals(listOf("Possible person near the center-left.", "Possible dog near the center-right."), observations(prompt))
            assertFalse(prompt.contains("confidence")); assertFalse(prompt.contains("[0.1"))
            assertEquals(before, history); assertEquals(jpeg, current.images.single().jpeg)
            assertFalse(current.images.single().preview!!.isRecycled); assertEquals(pixel, current.images.single().preview!!.getPixel(10, 10))
            assertTrue(history.all { it.attachments.none { attachment -> attachment.name == ObjectDetectionRequest.ATTACHMENT } })
        } finally { old.discard(); current.discard() }
    }
    @Test fun optionalDetectorFailureReturnsOriginalPromptForNormalPhotoAnalysis() = runIoTest {
        val attachment = photo()
        try {
            val history = listOf(LumoMessage("user", "Describe this photo", listOf(attachment)))
            listOf(IOException("Synthetic detector unavailable"), IllegalArgumentException("Synthetic invalid model output"))
                .forEach { failure -> assertEquals(original, LocalObjectObservations.prompt(app, history, original) { throw failure }) }
            assertFalse(attachment.images.single().preview!!.isRecycled)
        } finally { attachment.discard() }
    }
    @Test fun detectorOwnDeadlineFallsBackToOriginalPromptWhileParentRemainsActive() = runIoTest {
        val attachment = photo(); var calls = 0
        try {
            val history = listOf(LumoMessage("user", "Describe this photo", listOf(attachment)))
            val prompt = LocalObjectObservations.prompt(app, history, original) {
                calls++
                withTimeout(20) { awaitCancellation() }
            }
            assertEquals(original, prompt); assertEquals(1, calls)
            currentCoroutineContext().ensureActive()
            assertFalse(attachment.images.single().preview!!.isRecycled)
        } finally { attachment.discard() }
    }
    @Test fun parentDeadlinePropagatesInsteadOfReturningOriginalPrompt() = runIoTest {
        val attachment = photo(); var calls = 0; var returned = false
        try {
            val history = listOf(LumoMessage("user", "Describe this photo", listOf(attachment)))
            val failure = runCatching {
                withTimeout(40) {
                    LocalObjectObservations.prompt(app, history, original) {
                        calls++; withTimeout(5_000) { awaitCancellation() }
                    }
                    returned = true
                }
            }.exceptionOrNull()
            assertTrue(failure is TimeoutCancellationException); assertEquals(1, calls)
            assertFalse("A cancelled photo request must never continue to the LLM", returned)
            assertFalse(attachment.images.single().preview!!.isRecycled)
        } finally { attachment.discard() }
    }
    @Test fun passivePreloadOptOutSkipsDetectorForEligiblePhotoButForegroundStillAddsEvidence() = runIoTest {
        val attachment = photo(); var calls = 0
        try {
            val history = listOf(LumoMessage("user", "Describe this photo", listOf(attachment)))
            val bytes = attachment.images.single().jpeg
            val passive = LocalObjectObservations.prompt(app, history, original,
                allowObjectObservations = false) { calls++; result() }
            assertEquals(original, passive); assertEquals(0, calls)
            val foreground = LocalObjectObservations.prompt(app, history, original) { calls++; result() }
            assertEquals(1, calls); assertEquals(2, observations(foreground).size)
            assertEquals(bytes, attachment.images.single().jpeg)
            assertFalse(attachment.images.single().preview!!.isRecycled)
        } finally { attachment.discard() }
    }
    @Test fun cancellationIsRethrownInsteadOfFallingBackToLanguageModel() = runIoTest {
        val attachment = photo(); val cancellation = CancellationException("Synthetic Stop")
        try {
            val failure = runCatching { LocalObjectObservations.prompt(app,
                listOf(LumoMessage("user", "Describe this photo", listOf(attachment))), original) { throw cancellation } }.exceptionOrNull()
            assertSame(cancellation, failure)
        } finally { attachment.discard() }
    }
    @Test fun noncooperativeLateDetectorCannotReturnEvidenceAfterOwnerIsCancelled() = runIoTest {
        val attachment = photo(); val entered = CompletableDeferred<Unit>(); val release = CompletableDeferred<Unit>()
        var returned: String? = null
        val pending = async {
            returned = LocalObjectObservations.prompt(app, listOf(LumoMessage("user", "Describe this photo", listOf(attachment))), original) {
                entered.complete(Unit); withContext(NonCancellable) { release.await() }; result()
            }
        }
        try {
            entered.await(); pending.cancel(); release.complete(Unit); pending.join()
            assertTrue(pending.isCancelled); assertNull(returned); assertFalse(attachment.images.single().preview!!.isRecycled)
        } finally { release.complete(Unit); pending.cancelAndJoin(); attachment.discard() }
    }
    @Test fun emptyDetectorResultDoesNotInjectToolInstructionsOrChangeThePhotoQuestion() = runIoTest {
        val attachment = photo()
        try {
            val history = listOf(LumoMessage("user", "Describe this photo", listOf(attachment)))
            val jpeg = attachment.images.single().jpeg
            var calls = 0
            val prompt = LocalObjectObservations.prompt(app, history, original) {
                calls++
                result(emptyList())
            }
            assertEquals(1, calls)
            assertEquals(original, prompt)
            assertEquals(jpeg, history.single().attachments.single().images.single().jpeg)
            assertFalse(attachment.images.single().preview!!.isRecycled)
        } finally { attachment.discard() }
    }
    @Test fun unusableDetectorSuggestionsDoNotInjectAFalseResultSection() = runIoTest {
        val attachment = photo()
        try {
            val history = listOf(LumoMessage("user", "Explain the attached diagram", listOf(attachment)))
            val prompt = LocalObjectObservations.prompt(app, history, original) {
                result(listOf(ObjectDetectionBox("unknown", .9f, .1f, .1f, .9f, .9f),
                    ObjectDetectionBox("dog", .2f, .1f, .1f, .9f, .9f)))
            }
            assertEquals(original, prompt)
            assertEquals("Explain the attached diagram", history.single().text)
        } finally { attachment.discard() }
    }
    @Test fun evidenceIsBoundedAndDoesNotIncludePhotoBytesOrHistoryText() = runIoTest {
        val attachment = photo()
        try {
            val history = listOf(LumoMessage("user", "PRIVATE OLD NOTE 126"),
                LumoMessage("user", "What is in this photo?", listOf(attachment)))
            val prompt = LocalObjectObservations.prompt(app, history, original) { result(List(100) { index ->
                ObjectDetectionBox(if (index % 2 == 0) "person" else "dog", .8123456f, .0123456f, .1234567f, .7890123f, .9012345f)
            }) }
            assertTrue(prompt.length - original.length < 6_000); assertEquals(25, observations(prompt).size)
            assertFalse(prompt.contains(attachment.images.single().jpeg)); assertFalse(prompt.contains("PRIVATE OLD NOTE 126"))
            assertFalse(prompt.contains("Synthetic photo"))
        } finally { attachment.discard() }
    }
    @Test fun multibytePromptAtByteBoundaryKeepsOriginalWhenOptionalEvidenceDoesNotFit() = runIoTest {
        val attachment = photo(); var calls = 0
        try {
            // Each Turkish character occupies two UTF-8 bytes. Character-count
            // checks would wrongly allow the added evidence at this boundary.
            val largeOriginal = "ğ".repeat((AssistantPromptSettings.MAX_LOCAL_PROMPT_BYTES - 2) / 2)
            AssistantPromptSettings.requireLocalBudget(largeOriginal)
            assertTrue(largeOriginal.length < AssistantPromptSettings.MAX_LOCAL_PROMPT_BYTES)
            assertTrue((largeOriginal + "\n\n" + LocalObjectObservations.evidence(result()))
                .toByteArray(Charsets.UTF_8).size > AssistantPromptSettings.MAX_LOCAL_PROMPT_BYTES)
            val history = listOf(LumoMessage("user", "Describe this photo", listOf(attachment)))
            val prompt = LocalObjectObservations.prompt(app, history, largeOriginal) { calls++; result() }
            assertEquals(largeOriginal, prompt); assertEquals(1, calls)
            AssistantPromptSettings.requireLocalBudget(prompt)
            val native = LocalChatInput.messages(history, prompt)
            assertTrue(native.single().images.isNotEmpty())
            assertFalse(attachment.images.single().preview!!.isRecycled)
        } finally { attachment.discard() }
    }
    @Test fun actualVisualFocusAndMultibyteReminderReserveBytesBeforeOptionalEvidenceIsSelected() = runIoTest {
        val attachment = photo()
        try {
            val reminder = "ğ".repeat(128)
            val suffixBytes = LumoPromptSettings.forRequest("").toByteArray(Charsets.UTF_8).size +
                reminder.toByteArray(Charsets.UTF_8).size
            val largeOriginal = "ğ".repeat((AssistantPromptSettings.MAX_LOCAL_PROMPT_BYTES - suffixBytes - 32) / 2)
            val history = listOf(LumoMessage("user", "Describe this photo", listOf(attachment)))
            val jpeg = attachment.images.single().jpeg
            val candidate = LocalObjectObservations.prompt(app, history, largeOriginal) { result() }
            assertNotEquals(largeOriginal, candidate)
            AssistantPromptSettings.requireLocalBudget(candidate) // Candidate alone really fits.
            LocalChatInput.requireTextBudget(history, LumoPromptSettings.forRequest(largeOriginal), reminder)
            assertTrue(runCatching {
                LocalChatInput.requireTextBudget(history, LumoPromptSettings.forRequest(candidate), reminder)
            }.exceptionOrNull() is IOException)
            val fitted = LocalObjectObservations.fitBudget(largeOriginal, candidate,
                finalPromptTransform = LumoPromptSettings::forRequest, turnReminder = reminder, history = history)
            assertEquals(largeOriginal, fitted)
            val native = LocalChatInput.messages(history, LumoPromptSettings.forRequest(fitted), reminder)
            assertTrue(native.single().text.startsWith(reminder + "\n\n"))
            assertTrue(native.single().images.isNotEmpty()); assertEquals(jpeg, attachment.images.single().jpeg)
            assertFalse(attachment.images.single().preview!!.isRecycled)
        } finally { attachment.discard() }
    }
    @Test fun optionalEvidenceCannotPushOtherwiseValidConversationPast64KiBTextCap() = runIoTest {
        val attachment = photo()
        try {
            val userText = "x".repeat(64 * 1024 - original.toByteArray(Charsets.UTF_8).size - 32)
            val history = listOf(LumoMessage("user", userText, listOf(attachment)))
            val candidate = original + "\n\n" + LocalObjectObservations.evidence(result())
            AssistantPromptSettings.requireLocalBudget(candidate)
            LocalChatInput.requireTextBudget(history, original)
            assertTrue(runCatching { LocalChatInput.requireTextBudget(history, candidate) }.exceptionOrNull() is IOException)
            val fitted = LocalObjectObservations.fitBudget(original, candidate, history = history)
            assertEquals(original, fitted)
            val jpeg = attachment.images.single().jpeg
            val native = LocalChatInput.messages(history, fitted)
            assertEquals(userText, native.single().text); assertTrue(native.single().images.isNotEmpty())
            assertEquals(jpeg, attachment.images.single().jpeg)
            assertFalse(attachment.images.single().preview!!.isRecycled)
        } finally { attachment.discard() }
    }
}

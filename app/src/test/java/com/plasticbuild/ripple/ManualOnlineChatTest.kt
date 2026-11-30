package com.plasticbuild.ripple

import android.graphics.Bitmap
import android.os.Looper
import kotlinx.coroutines.*
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import java.io.IOException

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], manifest = Config.NONE)
class ManualOnlineChatTest {
    private val app get() = RuntimeEnvironment.getApplication()
    @Before fun reset() { app.getSharedPreferences("circle_custom", 0).edit().clear().commit(); ForegroundReplyFixture.pin(app) }
    private fun awaitIdle(conversation: LumoConversation) = runBlocking {
        withTimeout(10_000) { while (conversation.busy) { shadowOf(Looper.getMainLooper()).idle(); delay(10) } }
    }
    @Test fun approvalIsBoundToPrimaryProviderAndNeverPassedToHelper() {
        ChatRoutingSettings.setLocalOnly(app, true)
        val lumo = ProviderRecord("lumo", "Lumo", ProviderKind.LUMO)
        val other = ProviderRecord("custom_other", "Other", ProviderKind.GEMINI)
        val approval = ChatRoutingSettings.ExplicitSend.forProvider(ChatProvider.LUMO)
        ChatRoutingSettings.requireAllowed(app, lumo, approval)
        ChatRoutingSettings.requireAllowed(app, lumo, approval.forPhase(AssistantHelpPhase.FINAL))
        assertTrue(runCatching { ChatRoutingSettings.requireAllowed(app, other, approval) }.exceptionOrNull() is IOException)
        assertTrue(runCatching { ChatRoutingSettings.requireAllowed(app, lumo, approval.forPhase(AssistantHelpPhase.HELPER)) }.exceptionOrNull() is IOException)
        assertTrue(runCatching { ChatRoutingSettings.requireAllowed(app, lumo) }.exceptionOrNull() is IOException)
        assertFalse(ChatRoutingSettings.automaticOnlineHelp(app, ChatProvider.LOCAL))
        assertTrue(ChatRoutingSettings.localOnly(app))
    }
    @Test fun manualTextStartOnlyFillsDraftAndDoesNotSubmit() {
        val conversation = LumoConversation(app, "Selected private words", null, manualOnline = true)
        try {
            conversation.start(); conversation.start()
            assertEquals("Selected private words", conversation.draft)
            assertTrue(conversation.messages.isEmpty()); assertEquals(0, conversation.submitted); assertFalse(conversation.busy)
        } finally { conversation.close() }
    }
    @Test fun manualPhotoStartOnlyStagesOneOwnedPreview() {
        val bitmap = Bitmap.createBitmap(12, 12, Bitmap.Config.ARGB_8888)
        val conversation = LumoConversation(app, null, bitmap, manualOnline = true)
        try {
            conversation.start(); shadowOf(Looper.getMainLooper()).idle(); awaitIdle(conversation); conversation.start()
            assertEquals(1, conversation.stagedAttachments.size)
            assertEquals("Screen selection", conversation.stagedAttachments.single().name)
            assertTrue(conversation.messages.isEmpty()); assertEquals(0, conversation.submitted)
            assertFalse(bitmap.isRecycled)
            assertNotSame(bitmap, conversation.stagedAttachments.single().images.single().preview)
        } finally { conversation.close(); bitmap.recycle() }
    }
    @Test fun removeButtonTargetsOnlyItsUnsentAttachmentEvenAfterListChanges() {
        val conversation = LumoConversation(app, null, null, homeChat = true, provider = ChatProvider.LOCAL)
        val sent = LumoAttachment("Sent", text = "saved content")
        val first = LumoAttachment("First", text = "pending first")
        val second = LumoAttachment("Second", text = "pending second")
        try {
            conversation.restore(listOf(LumoMessage("user", "Sent message", listOf(sent))), "Unchanged draft")
            conversation.stagedAttachments.addAll(listOf(first, second))
            conversation.removeStagedAttachment(first)
            conversation.removeStagedAttachment(first) // A stale click must not remove the next row.
            assertSame(second, conversation.stagedAttachments.single())
            assertSame(sent, conversation.messages.single().attachments.single())
            assertEquals("Unchanged draft", conversation.draft)
            conversation.removeStagedAttachment(second); assertTrue(conversation.stagedAttachments.isEmpty())
            assertEquals(0, conversation.submitted)
        } finally { conversation.close() }
    }
}

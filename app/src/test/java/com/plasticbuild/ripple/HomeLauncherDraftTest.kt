package com.plasticbuild.ripple

import android.os.Looper
import androidx.compose.runtime.snapshots.Snapshot
import kotlinx.coroutines.*
import org.junit.After
import org.junit.Before
import org.junit.Test
import org.junit.Assert.*
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import java.io.IOException

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], manifest = Config.NONE, shadows = [HostAtomicFile::class])
class HomeLauncherDraftTest {
    private val app get() = RuntimeEnvironment.getApplication()
    private var originalSave: (suspend (android.content.Context, StoredLumoChat) -> Unit)? = null
    private fun <T> onMain(action: suspend () -> T): T = runBlocking {
        val result = CoroutineScope(Dispatchers.Main.immediate).async { action() }
        try {
            withTimeout(10_000) {
                while (!result.isCompleted) {
                    // This host test has no composition to publish mutableState writes.
                    Snapshot.sendApplyNotifications()
                    shadowOf(Looper.getMainLooper()).idle()
                    delay(10)
                }
            }
            result.await()
        } finally { result.cancel() }
    }
    @Before fun setup() {
        LumoSupport.clearHome()
        originalSave = LumoSupport.saveChat; LumoSupport.saveChat = { _, _ -> }
        app.getSharedPreferences("circle_custom", 0).edit().clear().commit()
        HomeLauncherActions.consumePendingCamera("cleanup")
    }
    @After fun cleanup() {
        HomeLauncherActions.consumePendingCamera("cleanup")
        LumoSupport.clearHome(); originalSave?.let { LumoSupport.saveChat = it }
    }
    @Test fun freshDraftUsesDefaultProviderAndDoesNotSendOrQueueCaptureItself() {
        val before = onMain { LumoSupport.resetHome(app, ChatProvider.LUMO) }
        LocalAiPreferences.setProvider(app, ChatProvider.LOCAL)
        val target = onMain { HomeLauncherActions.prepareDefaultDraft(app) }
        assertNotEquals(before, target)
        assertEquals(ChatProvider.LOCAL, LumoSupport.currentHomeProvider())
        val conversation = requireNotNull(LumoSupport.conversation(target))
        assertEquals(0, conversation.submitted)
        assertTrue(conversation.messages.isEmpty())
        assertTrue(conversation.stagedAttachments.isEmpty())
        assertNull(HomeLauncherActions.pendingCamera.value)
    }
    @Test fun failedHistorySaveKeepsOriginalRecipientAndDoesNotPrepareCapture() {
        val before = onMain { LumoSupport.resetHome(app, ChatProvider.LOCAL) }
        val original = requireNotNull(LumoSupport.conversation(before))
        onMain { original.messages.add(LumoMessage("user", "Keep this conversation")) }
        LocalAiPreferences.setProvider(app, ChatProvider.LUMO)
        LumoSupport.saveChat = { _, _ -> throw IOException("Storage full") }
        val failure = runCatching { onMain { HomeLauncherActions.prepareDefaultDraft(app) } }.exceptionOrNull()
        assertTrue("Expected retained-chat IOException, got $failure", failure is IOException)
        assertEquals(before, LumoSupport.homeUrl(app))
        assertEquals(ChatProvider.LOCAL, LumoSupport.currentHomeProvider())
        assertSame(original, LumoSupport.conversation(before))
        assertEquals("Keep this conversation", original.messages.single().text)
        assertNull(HomeLauncherActions.pendingCamera.value)
    }
}

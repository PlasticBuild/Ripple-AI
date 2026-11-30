package com.plasticbuild.ripple

import android.app.Activity
import android.content.Context
import android.content.ContextWrapper
import android.content.Intent
import android.content.SharedPreferences
import android.net.Uri
import android.os.Handler
import android.os.Looper
import androidx.activity.ComponentActivity
import androidx.activity.compose.LocalActivityResultRegistryOwner
import androidx.activity.result.ActivityResultRegistry
import androidx.activity.result.ActivityResultRegistryOwner
import androidx.activity.result.contract.ActivityResultContract
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.core.app.ActivityOptionsCompat
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.MutableStateFlow
import org.junit.Assert.*
import org.junit.Assume.assumeTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import java.io.InputStream
import java.io.IOException
import java.util.UUID
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger

/** Real shared composer/result callback/retained stage; only picker and provider bytes are synthetic. */
@RunWith(AndroidJUnit4::class)
class ChatAttachmentReplacementInstrumentedTest {
    @get:Rule val compose = createAndroidComposeRule<ComponentActivity>()
    private lateinit var oldChat: LumoConversation
    private lateinit var newChat: LumoConversation

    @Test fun canceledOldReaderDoesNotDisableReplacementComposerOrAttachToIt() = blockedImport(cancelWithStop = false)

    @Test fun stopCancelsBlockedImportWithoutPrematureIdleOrLosingUnsentDraft() = blockedImport(cancelWithStop = true)

    private fun blockedImport(cancelWithStop: Boolean) {
        assumeTrue("Exclusive-device opt-in: -e attachmentCancellation true",
            InstrumentationRegistry.getArguments().getString("attachmentCancellation") == "true")
        val host = compose.activity
        val prefix = "attachment-replacement-${UUID.randomUUID()}-"
        val names = mutableSetOf<String>()
        val isolated = object : ContextWrapper(host) {
            override fun getApplicationContext(): Context = this
            override fun getSharedPreferences(name: String, mode: Int): SharedPreferences {
                synchronized(names) { names += name }
                return host.getSharedPreferences(prefix + name, mode)
            }
        }
        val oldUrl = "ripple-test://$prefix/old"
        val newUrl = "ripple-test://$prefix/new"
        val uri = Uri.parse("content://synthetic.invalid/$prefix/file.txt")
        val entered = CountDownLatch(1)
        val escape = CountDownLatch(1)
        val timedOut = AtomicBoolean()
        val closed = AtomicBoolean()
        val closedOnMain = AtomicBoolean()
        val submissions = AtomicInteger()
        val pickerLaunches = AtomicInteger()
        val workScope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
        val shown = mutableStateOf(false)
        val selectedUrl = mutableStateOf(oldUrl)
        val selectedChat = mutableStateOf<LumoConversation?>(null)
        lateinit var retained: RetainedChatAttachments
        val operationsField = ChatAttachmentOperations::class.java.getDeclaredField("operations").apply { isAccessible = true }
        var original: Any? = null
        var installed = false
        val noSubmission = ChatCompletionBackend { _, _, _, _, _ ->
            submissions.incrementAndGet()
            throw IOException("Synthetic regression must never submit")
        }
        val registry = object : ActivityResultRegistry() {
            override fun <I, O> onLaunch(requestCode: Int, contract: ActivityResultContract<I, O>, input: I,
                                        options: ActivityOptionsCompat?) {
                check(contract is ActivityResultContracts.OpenDocument)
                pickerLaunches.incrementAndGet()
                // Deliver a real ActivityResultRegistry result after the launch token is assigned.
                Handler(Looper.getMainLooper()).post {
                    dispatchResult(requestCode, Activity.RESULT_OK, Intent().setData(uri))
                }
            }
        }
        val resultOwner = object : ActivityResultRegistryOwner {
            override val activityResultRegistry: ActivityResultRegistry = registry
        }
        try {
            compose.runOnUiThread {
                check(!ExternalActivityGuard.trackingVisibility && ChatAttachmentOperations.state.value.isEmpty()) {
                    "Incomplete diagnostic: an attachment or external activity is already owned"
                }
                oldChat = LumoConversation(isolated, null, null, homeChat = true, provider = ChatProvider.LOCAL, completion = noSubmission)
                newChat = LumoConversation(isolated, null, null, homeChat = true, provider = ChatProvider.LOCAL, completion = noSubmission)
                retained = RetainedChatAttachments(workScope,
                    resolveTarget = { _, target, _ -> check(target == oldUrl); oldChat },
                    prepare = { _, received, camera ->
                        check(received == uri && !camera)
                        // Non-cooperative provider-shaped IO, entered only from stageAttachment's IO dispatcher.
                        object : InputStream() {
                            override fun read(): Int {
                                check(Looper.myLooper() != Looper.getMainLooper())
                                entered.countDown()
                                if (!escape.await(30, TimeUnit.SECONDS)) {
                                    timedOut.set(true)
                                    throw IOException("Independent blocked-reader escape timed out")
                                }
                                return -1
                            }
                            override fun close() {
                                closedOnMain.set(Looper.myLooper() == Looper.getMainLooper())
                                closed.set(true)
                            }
                        }.use { it.read() }
                        LumoAttachment("Synthetic blocked file", text = "Must never reach either recipient")
                    },
                    cleanupCamera = { _, _ -> error("This test never creates a camera file") },
                    finishTarget = { _, _ -> },
                    providers = MutableStateFlow(listOf(ProviderRecord("local", "Local AI", ProviderKind.LOCAL))))
                original = operationsField.get(null)
                operationsField.set(null, retained)
                installed = true
                selectedChat.value = oldChat
                shown.value = true
            }
            compose.setContent {
                CompositionLocalProvider(LocalContext provides isolated, LocalActivityResultRegistryOwner provides resultOwner) {
                    MaterialTheme { Surface(Modifier.fillMaxSize()) {
                        if (shown.value) LumoChatContent(selectedUrl.value, Modifier.fillMaxSize(), null,
                            conversationOverride = requireNotNull(selectedChat.value))
                    } }
                }
            }
            compose.onNodeWithContentDescription("Attach a photo, file or screen selection").performClick()
            compose.onNodeWithText("File").performClick()
            compose.waitUntil(5_000) { entered.count == 0L }
            assertEquals(1, pickerLaunches.get())
            assertFalse(closed.get())
            compose.onNodeWithContentDescription("Attach a photo, file or screen selection").assertIsNotEnabled()
            compose.onNodeWithTag("chat-queue-stop").assertIsDisplayed().assertIsEnabled()
            val keptDraft = "Keep this unsent replacement draft"
            compose.runOnIdle {
                assertTrue(oldChat.preparing)
                assertEquals(true, retained.state.value[oldUrl]?.busy)
                if (cancelWithStop) oldChat.draft = keptDraft
                else {
                    oldChat.close() // Actual retained manager receives cancellation through the normal close path.
                    selectedUrl.value = newUrl
                    selectedChat.value = newChat
                    newChat.draft = keptDraft
                }
            }
            if (cancelWithStop) {
                compose.onNodeWithTag("chat-queue-stop").assertIsEnabled().performTouchInput { click() }
                compose.runOnIdle {
                    assertFalse(oldChat.busy); assertFalse(oldChat.preparing)
                    assertTrue("Stop must not close the recipient", oldChat.canExportFiles())
                }
            }
            compose.waitForIdle()
            assertEquals("Cancellation must not pretend the blocked IO has returned", true, retained.state.value[oldUrl]?.busy)
            assertFalse(closed.get())
            assertFalse(timedOut.get())
            if (cancelWithStop) {
                compose.onNodeWithContentDescription("Send message").assertIsNotEnabled()
                compose.onNodeWithContentDescription("Attach a photo, file or screen selection").assertIsNotEnabled()
            } else {
                compose.onNodeWithContentDescription("Send message").assertIsEnabled()
                compose.onNodeWithContentDescription("Attach a photo, file or screen selection").assertIsEnabled()
            }
            compose.onNode(hasSetTextAction()).assertTextEquals(keptDraft)
            assertEquals(0, submissions.get()) // Never click Send; this regression verifies availability only.
            escape.countDown()
            compose.waitUntil(5_000) { retained.state.value[oldUrl] == null }
            compose.runOnIdle {
                assertTrue(oldChat.stagedAttachments.isEmpty())
                assertTrue(newChat.stagedAttachments.isEmpty())
                assertEquals(0, oldChat.submitted)
                assertEquals(0, newChat.submitted)
                assertEquals(keptDraft, if (cancelWithStop) oldChat.draft else newChat.draft)
            }
            compose.onNodeWithContentDescription("Send message").assertIsEnabled()
            compose.onNodeWithContentDescription("Attach a photo, file or screen selection").assertIsEnabled()
            compose.onNode(hasSetTextAction()).assertTextEquals(keptDraft)
            assertTrue(closed.get())
            assertFalse(closedOnMain.get())
            assertFalse(timedOut.get())
            assertEquals(0, submissions.get())
        } finally {
            // A failing assertion cannot strand a reader: escape is independent of coroutine cancellation.
            escape.countDown()
            try {
                if (installed) {
                    compose.runOnUiThread { shown.value = false; retained.cancelAll() }
                    compose.waitUntil(5_000) { retained.state.value.values.none { it.busy } }
                }
            } finally {
                try {
                    compose.runOnUiThread {
                        if (::oldChat.isInitialized) oldChat.close()
                        if (::newChat.isInitialized) newChat.close()
                        workScope.cancel()
                    }
                } finally {
                    // Restore the original manager even if UI cleanup/drain assertions fail.
                    if (installed) InstrumentationRegistry.getInstrumentation().runOnMainSync { operationsField.set(null, original) }
                    synchronized(names) { names.toList() }.forEach { host.deleteSharedPreferences(prefix + it) }
                }
            }
        }
    }
}

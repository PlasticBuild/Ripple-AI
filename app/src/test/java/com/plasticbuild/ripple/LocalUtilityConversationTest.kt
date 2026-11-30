package com.plasticbuild.ripple

import android.graphics.BitmapFactory
import android.os.Looper
import java.time.Duration
import kotlinx.coroutines.*
import org.junit.After
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import org.robolectric.annotation.LooperMode

/** Real Send/publication routes with a backend that rejects accidental model or network work. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], manifest = Config.NONE, shadows = [HostAtomicFile::class])
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@LooperMode(LooperMode.Mode.PAUSED)
class LocalUtilityConversationTest {
    private val app get() = RuntimeEnvironment.getApplication()
    private val conversations = mutableListOf<LumoConversation>()
    private var providerCalls = 0

    private fun onMain(block: suspend CoroutineScope.() -> Unit) = runBlocking {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
        val task = scope.async(start = CoroutineStart.UNDISPATCHED) { block() }
        try {
            withTimeout(25_000) {
                while (!task.isCompleted) { shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(10)); delay(5) }
            }
            task.await()
        } finally { scope.cancel(); shadowOf(Looper.getMainLooper()).idle() }
    }

    @Before fun setup() = onMain {
        app.getSharedPreferences("circle_custom", 0).edit().clear().putBoolean("assistant_help_enabled", false).commit()
        ForegroundReplyFixture.pin(app)
        WorkspaceStore.commitSelection(app, WorkspaceSelection(false, WorkspaceId.DEFAULT))
        WorkspaceStore.refresh(app)
        ChatHistoryStore.deleteAll(app)
        LocalUtilitySettings.setEnabled(app, true)
        ChatRoutingSettings.setLocalOnly(app, true)
        providerCalls = 0
    }
    @After fun cleanup() = onMain {
        conversations.forEach { owner ->
            owner.messages.flatMap { it.attachments }.forEach(LumoAttachment::discard)
            owner.close()
        }
        LocalUtilitySettings.setEnabled(app, false)
        ChatHistoryStore.deleteAll(app)
    }

    private fun conversation(provider: ChatProvider = ChatProvider.LUMO, selection: String? = null,
        reference: Boolean = false, allowProvider: Boolean = false): LumoConversation =
        LumoConversation(app, selection, null, homeChat = true, provider = provider,
            workspaceId = WorkspaceId.DEFAULT, selectedTextSearch = reference,
            completion = ChatCompletionBackend { _, _, _, _, _ ->
                providerCalls++
                check(allowProvider) { "An explicit local utility must not invoke a provider" }
                "Reference explanation fixture."
            }).also { conversations += it }
    private suspend fun finished(owner: LumoConversation) = withTimeout(10_000) { while (owner.busy) delay(1) }
    private fun binary(name: String = "original.bin", bytes: ByteArray = byteArrayOf(1, 2, 3, 4)) =
        LumoAttachment(name, document = LumoDocument.fromBytes(bytes, "application/octet-stream"))
    private fun assertLocalOnly(owner: LumoConversation) {
        assertEquals(0, providerCalls)
        assertNull(owner.onlineConsentPending)
        assertNull(owner.mediaConsentToken)
        assertTrue(ChatRoutingSettings.localOnly(app))
    }
    private fun assertToolCompleted(owner: LumoConversation, name: String) {
        assertNull(owner.error)
        assertEquals(RequestPhase.COMPLETED, owner.messages.last { it.role == "user" }.request!!.phase)
        assertEquals(listOf(ToolPhase.STARTED, ToolPhase.SUCCEEDED),
            owner.messages.last { it.role == "user" }.request!!.events.filter { it.name == name }.map { it.phase })
        assertEquals(listOf(name), owner.messages.last().tools)
    }

    @Test fun explicitTextUtilityBypassesOnlineProviderAndLocalOnlyWithoutConsent() = onMain {
        val owner = conversation()
        assertTrue(owner.send("Sort lines naturally: file10\nfile2\nfile1")); finished(owner)
        assertLocalOnly(owner)
        assertToolCompleted(owner, AssistantLocalUtilities.NAME)
        assertTrue(owner.messages.last().text.endsWith("file1\nfile2\nfile10"))
        assertTrue(owner.messages.last().attachments.isEmpty())
        assertTrue(owner.stagedAttachments.isEmpty())
    }

    @Test fun disabledUtilityReturnsGuidanceWithoutModelOrChangingPreference() = onMain {
        LocalUtilitySettings.setEnabled(app, false)
        val owner = conversation()
        assertTrue(owner.send("Base64 encode: hello")); finished(owner)
        assertLocalOnly(owner); assertNull(owner.error)
        assertFalse(LocalUtilitySettings.enabled(app))
        assertEquals(2, owner.messages.size)
        assertTrue(owner.messages.last().text.contains("AI tools"))
        assertTrue(owner.messages.last().tools.isEmpty())
        assertTrue(owner.messages.last().attachments.isEmpty())
    }

    @Test fun malformedLocalInputFailsWithoutProviderFallbackOrOutputPublication() = onMain {
        val owner = conversation()
        assertTrue(owner.send("Base64 decode: %%%invalid")); finished(owner)
        assertLocalOnly(owner)
        assertNotNull(owner.error)
        assertTrue(owner.messages.none { it.role == "assistant" })
        assertTrue(owner.messages.flatMap { it.attachments }.isEmpty())
        assertTrue(owner.messages.single().request!!.events.any { it.name == AssistantLocalUtilities.NAME && it.phase == ToolPhase.FAILED })
    }

    @Test fun generatedImageDoesNotConsumeAnEarlierAttachmentOrUseItsBytes() = onMain {
        val bytes = byteArrayOf(11, 22, 33, 44)
        val earlier = binary(bytes = bytes)
        val owner = conversation()
        owner.restore(listOf(LumoMessage("user", "Keep this file", attachments = listOf(earlier)),
            LumoMessage("assistant", "Earlier response.")), "")
        assertTrue(owner.send("Create a linear gradient image 3x1 from #000000 to #ffffff")); finished(owner)
        assertLocalOnly(owner); assertToolCompleted(owner, AssistantImageUtilities.NAME)
        assertSame(earlier, owner.messages.first().attachments.single())
        assertArrayEquals(bytes, earlier.document!!.bytes)
        val generated = owner.messages.last().attachments.single()
        assertEquals("image/png", generated.document!!.mime)
        assertNotEquals(earlier.document.id, generated.document.id)
        val png = generated.document.bytes
        val bitmap = BitmapFactory.decodeByteArray(png, 0, png.size)
        try { assertEquals(3, bitmap.width); assertEquals(1, bitmap.height) } finally { bitmap.recycle() }
    }

    @Test fun randomBinaryFileIgnoresEarlierAttachmentAndReturnsAnOriginalDocument() = onMain {
        val earlier = binary(bytes = byteArrayOf(7, 8, 9))
        val owner = conversation()
        owner.restore(listOf(LumoMessage("user", "Earlier attachment", attachments = listOf(earlier)),
            LumoMessage("assistant", "Earlier response.")), "")
        assertTrue(owner.send("Generate a random binary file 64 bytes")); finished(owner)
        assertLocalOnly(owner); assertToolCompleted(owner, AssistantFileUtilities.NAME)
        val output = owner.messages.last().attachments.single()
        assertEquals("application/octet-stream", output.document!!.mime)
        assertEquals(64, output.document.size)
        assertTrue(output.images.isEmpty())
        assertNotEquals(earlier.document!!.id, output.document.id)
        assertArrayEquals(byteArrayOf(7, 8, 9), earlier.document.bytes)
    }

    @Test fun splitFilesPreserveOriginalBytesPublishOrderedPartsAndDoNotReplayOnRestore() = onMain {
        val bytes = ByteArray(11) { (it * 19).toByte() }
        val original = binary(bytes = bytes)
        val owner = conversation()
        assertTrue(owner.stageAttachment { original })
        assertTrue(owner.send("Split this binary file into 3 parts")); finished(owner)
        assertLocalOnly(owner); assertToolCompleted(owner, AssistantFileUtilities.NAME)
        assertArrayEquals(bytes, original.document!!.bytes)
        assertSame(original, owner.messages.first().attachments.single())
        assertTrue(owner.stagedAttachments.isEmpty())
        val parts = owner.messages.last().attachments
        assertEquals(3, parts.size)
        assertEquals(listOf(4, 4, 3), parts.map { it.document!!.size })
        assertArrayEquals(bytes, parts.flatMap { it.document!!.bytes.toList() }.toByteArray())
        assertEquals(3, parts.map { it.document!!.id }.distinct().size)
        val restored = conversation()
        restored.restore(owner.messages.toList(), "Unsent follow-up")
        restored.start(); delay(20)
        assertFalse(restored.busy); assertLocalOnly(restored)
        assertEquals(owner.messages.toList(), restored.messages.toList())
        assertEquals("Unsent follow-up", restored.draft)
    }

    @Test fun selectedTextReferencesKeepProviderRouteAndCannotGenerateOrTransformFiles() = onMain {
        for (selected in listOf("Base64 encode: hello", "Generate a random binary file 64 bytes")) {
            val owner = conversation(provider = ChatProvider.LOCAL, selection = selected, reference = true, allowProvider = true)
            assertTrue(owner.send(selected)); finished(owner)
            assertNull(owner.error)
            assertTrue(owner.messages.first().selectedTextReference)
            assertEquals("Reference explanation fixture.", owner.messages.last().text)
            assertTrue(owner.messages.last().attachments.isEmpty())
            assertTrue(owner.messages.last().tools.none { it in setOf(AssistantLocalUtilities.NAME, AssistantImageUtilities.NAME, AssistantFileUtilities.NAME) })
        }
        assertEquals(2, providerCalls)
    }

    @Test fun stopBeforeFileWorkerReturnsPreventsLateOutputPublication() = onMain {
        val owner = conversation()
        assertTrue(owner.send("Generate a random binary file 1 MiB"))
        // Main retains ownership until Stop invalidates the generation. Worker completion
        // must pass through the paused main dispatcher before it can publish a file.
        owner.stop()
        delay(100)
        assertLocalOnly(owner)
        assertFalse(owner.busy)
        assertTrue(owner.messages.none { it.role == "assistant" })
        assertTrue(owner.messages.flatMap { it.attachments }.isEmpty())
    }
}

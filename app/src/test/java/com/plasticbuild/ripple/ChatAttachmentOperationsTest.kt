package com.plasticbuild.ripple

import android.net.Uri
import android.os.Looper
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.collect
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import java.io.IOException

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], manifest = Config.NONE)
class ChatAttachmentOperationsTest {
    private val app get() = RuntimeEnvironment.getApplication()
    private val uri = Uri.parse("content://test/camera.jpg")
    private val target = "https://lumo.proton.me/guest#home-test"
    private fun waitUntil(check: () -> Boolean) = runBlocking {
        withTimeout(10_000) {
            while (!check()) { shadowOf(Looper.getMainLooper()).idle(); delay(10) }
        }
    }
    private fun conversation() = LumoConversation(app, null, null, homeChat = true, provider = ChatProvider.LOCAL)
    private val providers get() = MutableStateFlow(listOf(ProviderRecord("local", "Local AI", ProviderKind.LOCAL)))

    @Test fun cameraPreparationSurvivesUiCollectorRecreationAndNeverSends() {
        val owner = conversation(); val ready = CompletableDeferred<Unit>(); var cleanup = 0; var finished = 0
        val workScope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
        val operations = RetainedChatAttachments(workScope, { _, _, _ -> owner },
            { _, _, camera -> assertTrue(camera); ready.await(); LumoAttachment("Photo", text = "Prepared once") },
            { _, _ -> cleanup++ }, { _, _ -> finished++ }, providers)
        var observer: Job? = null
        try {
            observer = CoroutineScope(Dispatchers.Main.immediate).launch { operations.state.collect { } }
            operations.start(app, target, true, uri, true)
            waitUntil { owner.preparing }
            observer.cancel() // Old Activity/Compose scope is destroyed by rotation.
            observer = CoroutineScope(Dispatchers.Main.immediate).launch { operations.state.collect { } }
            assertEquals(true, operations.state.value[target]?.busy)
            ready.complete(Unit)
            waitUntil { cleanup == 1 }
            assertEquals("Photo", owner.stagedAttachments.single().name)
            assertTrue(owner.messages.isEmpty()); assertEquals(0, owner.submitted)
            assertFalse(owner.busy); assertNull(operations.state.value[target]); assertEquals(1, finished)
        } finally { observer?.cancel(); operations.cancelAll(); workScope.cancel(); owner.close() }
    }
    @Test fun closingRecipientCancelsDecodeAndCleansPhotoWithoutAnotherTarget() {
        val owner = conversation(); var cleanup = 0; var cancelled = false; val entered = CompletableDeferred<Unit>()
        val operations = RetainedChatAttachments(resolveTarget = { _, _, _ -> owner },
            prepare = { _, _, _ -> entered.complete(Unit); try { awaitCancellation() } finally { cancelled = true } },
            cleanupCamera = { _, _ -> cleanup++ }, finishTarget = { _, _ -> }, providers = providers)
        try {
            operations.start(app, target, true, uri, true); waitUntil { entered.isCompleted }
            operations.cancelConversation(owner); owner.close()
            waitUntil { cleanup == 1 }
            assertTrue(cancelled); assertTrue(owner.stagedAttachments.isEmpty()); assertNull(operations.state.value[target])
        } finally { operations.cancelAll(); owner.close() }
    }
    @Test fun providerRemovalCancelsPendingFileAndDoesNotStageOrSendIt() {
        val owner = conversation(); var cancelled = false; var finished = 0; val available = providers; val entered = CompletableDeferred<Unit>()
        val operations = RetainedChatAttachments(resolveTarget = { _, _, _ -> owner },
            prepare = { _, _, _ -> entered.complete(Unit); try { awaitCancellation() } finally { cancelled = true } },
            cleanupCamera = { _, _ -> error("Picked files must not be deleted") }, finishTarget = { _, _ -> finished++ }, providers = available)
        try {
            operations.start(app, target, true, uri, false); waitUntil { entered.isCompleted }
            available.value = emptyList()
            waitUntil { finished == 1 }
            assertTrue(cancelled); assertFalse(owner.busy); assertTrue(owner.stagedAttachments.isEmpty())
            assertTrue(operations.state.value[target]!!.error!!.contains("removed")); assertEquals(0, owner.submitted)
        } finally { operations.cancelAll(); owner.close() }
    }
    @Test fun changedRecipientFailsBeforeReadingAndStillCleansCameraFile() {
        var read = false; var cleanup = 0
        val operations = RetainedChatAttachments(resolveTarget = { _, _, _ -> throw IOException("Conversation changed") },
            prepare = { _, _, _ -> read = true; error("Must not read") },
            cleanupCamera = { _, _ -> cleanup++ }, finishTarget = { _, _ -> }, providers = providers)
        try {
            operations.start(app, target, true, uri, true); waitUntil { cleanup == 1 }
            assertFalse(read); assertEquals("Conversation changed", operations.state.value[target]!!.error)
        } finally { operations.cancelAll() }
    }
    @Test fun cancelTargetBeforeRecipientResolutionDoesNotCancelAnotherPendingTarget() {
        val owner = conversation(); val entered = CompletableDeferred<Unit>(); val otherEntered = CompletableDeferred<Unit>()
        val releaseOther = CompletableDeferred<Unit>(); var cancelled = false; var reads = 0
        val cleaned = mutableListOf<Uri>(); val finished = mutableListOf<String>()
        val otherUri = Uri.parse("content://test/other-camera.jpg")
        val workScope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
        val operations = RetainedChatAttachments(workScope,
            resolveTarget = { _, requested, _ ->
                if (requested == target) {
                    entered.complete(Unit)
                    try { awaitCancellation() } finally { cancelled = true }
                } else { otherEntered.complete(Unit); releaseOther.await(); owner }
            }, prepare = { _, _, _ -> reads++; LumoAttachment("Other photo") },
            cleanupCamera = { _, photo -> cleaned += photo }, finishTarget = { _, requested -> finished += requested }, providers = providers)
        try {
            operations.start(app, target, true, uri, true)
            operations.start(app, "other", true, otherUri, true)
            waitUntil { entered.isCompleted && otherEntered.isCompleted }
            assertFalse(owner.busy); assertEquals(true, operations.state.value[target]?.busy)
            operations.cancelTarget(target)
            waitUntil { cleaned.size == 1 }
            assertTrue(cancelled); assertEquals(listOf(uri), cleaned); assertEquals(listOf(target), finished)
            assertEquals(0, reads); assertNull(operations.state.value[target])
            assertEquals(true, operations.state.value["other"]?.busy)
            releaseOther.complete(Unit)
            waitUntil { cleaned.size == 2 }
            assertEquals(1, reads); assertEquals("Other photo", owner.stagedAttachments.single().name)
            assertEquals(0, owner.submitted); assertTrue(owner.messages.isEmpty())
        } finally { operations.cancelAll(); workScope.cancel(); owner.close() }
    }
    @Test fun duplicateResultDoesNotDeletePhotoWhileItIsBeingRead() {
        val owner = conversation(); val ready = CompletableDeferred<Unit>(); var cleanup = 0; var reads = 0
        val operations = RetainedChatAttachments(resolveTarget = { _, _, _ -> owner },
            prepare = { _, _, _ -> reads++; ready.await(); LumoAttachment("Photo") },
            cleanupCamera = { _, _ -> cleanup++ }, finishTarget = { _, _ -> }, providers = providers)
        try {
            operations.start(app, target, true, uri, true); waitUntil { owner.preparing }
            operations.start(app, target, true, uri, true)
            assertEquals(0, cleanup); ready.complete(Unit); waitUntil { cleanup == 1 }
            assertEquals(1, reads); assertEquals(1, owner.stagedAttachments.size)
        } finally { operations.cancelAll(); owner.close() }
    }
}

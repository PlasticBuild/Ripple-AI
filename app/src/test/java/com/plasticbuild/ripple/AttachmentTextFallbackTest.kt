package com.plasticbuild.ripple

import android.graphics.Bitmap
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import java.io.IOException

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class AttachmentTextFallbackTest {
    @Test fun scannedPagesBecomeOriginalLanguageTextWithoutMutatingVisibleHistory() = runBlocking {
        val bitmap = Bitmap.createBitmap(300, 200, Bitmap.Config.ARGB_8888)
        val attachment = LumoAttachments.fromBitmap(bitmap)
        bitmap.recycle()
        val original = listOf(LumoMessage("user", "Read the attached page", listOf(attachment)))
        var released: Bitmap? = null
        val converted = AttachmentTextFallback.prepare(RuntimeEnvironment.getApplication(), original) {
            released = it; "sakalı test etmek"
        }
        assertTrue(released!!.isRecycled)
        assertEquals(original.single().text, converted.single().text)
        assertTrue(converted.single().attachments.single().images.isEmpty())
        assertTrue(converted.single().attachments.single().text!!.contains("sakalı test etmek"))
        assertEquals(1, original.single().attachments.single().images.size)
        attachment.discard()
    }
    @Test fun unreadablePhotoFailsExplicitlyInsteadOfSendingItToTextOnlyConnection() = runBlocking {
        val bitmap = Bitmap.createBitmap(100, 100, Bitmap.Config.ARGB_8888)
        val attachment = LumoAttachments.fromBitmap(bitmap); bitmap.recycle()
        try {
            val failure = runCatching { AttachmentTextFallback.prepare(RuntimeEnvironment.getApplication(),
                listOf(LumoMessage("user", "What is this?", listOf(attachment)))) { "" } }.exceptionOrNull()
            assertTrue(failure is IOException)
            assertTrue(failure!!.message!!.contains("provider that supports images"))
        } finally { attachment.discard() }
    }
}

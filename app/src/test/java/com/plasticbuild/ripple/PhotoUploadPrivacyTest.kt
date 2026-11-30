package com.plasticbuild.ripple

import android.graphics.BitmapFactory
import android.util.Base64
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.IOException

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], manifest = Config.NONE)
class PhotoUploadPrivacyTest {
    @Test fun allJpegApplicationFieldsAndCommentsAreRemovedWithoutChangingCompressedPixels() {
        val source = PhotoPrivacyFixtures.bytes()
        var tagged = source
        for (marker in 224..239) tagged = tagged.copyOfRange(0, 2) + PhotoPrivacyFixtures.segment(marker,
            "EXIF GPS XMP ICC IPTC camera serial thumbnail PRIVATE".toByteArray()) + tagged.copyOfRange(2, tagged.size)
        tagged = tagged.copyOfRange(0, 2) + PhotoPrivacyFixtures.segment(254, "PRIVATE COMMENT".toByteArray()) + tagged.copyOfRange(2, tagged.size)
        val before = tagged.copyOf()
        assertArrayEquals(source, PhotoUploadPrivacy.scrubJpeg(tagged))
        assertArrayEquals(before, tagged)
    }
    @Test fun commentAndJfifOnlyPhotosDoNotNeedAnotherLossyReencode() {
        val comment = PhotoPrivacyFixtures.privateComment()
        assertArrayEquals(PhotoPrivacyFixtures.bytes(), PhotoUploadPrivacy.sanitizeEncoded(comment))
        assertEquals(PhotoPrivacyFixtures.JPEG, PhotoUploadPrivacy.outgoingJpeg(Base64.encodeToString(comment, Base64.NO_WRAP)))
        assertEquals(PhotoPrivacyFixtures.JPEG, PhotoUploadPrivacy.outgoingJpeg(PhotoPrivacyFixtures.JPEG))
        val image = BitmapFactory.decodeByteArray(comment, 0, comment.size)
        assertEquals(3, image.width); assertEquals(2, image.height); image.recycle()
    }
    @Test fun trailingPrivatePayloadNeverLeavesTheContainer() {
        assertArrayEquals(PhotoPrivacyFixtures.bytes(), PhotoUploadPrivacy.scrubJpeg(PhotoPrivacyFixtures.bytes() + "PRIVATE GPS".toByteArray()))
    }
    @Test fun damagedContainersAndInvalidBase64NeverFallBackToOriginalBytes() {
        val clean = PhotoPrivacyFixtures.bytes()
        listOf(byteArrayOf(), byteArrayOf(255.toByte(), 216.toByte(), 255.toByte(), 217.toByte()), clean.copyOf(clean.size - 1),
            byteArrayOf(255.toByte(), 216.toByte(), 255.toByte(), 225.toByte(), 127, 127)).forEach { invalid ->
            assertTrue(runCatching { PhotoUploadPrivacy.scrubJpeg(invalid) }.exceptionOrNull() is IOException)
        }
        assertTrue(runCatching { PhotoUploadPrivacy.outgoingJpeg("not-a-photo!") }.exceptionOrNull() is IOException)
    }
    @Test fun everyLumoHistoricalAndInitialPhotoIsGuardedButVisibleHistoryStaysIntact() {
        val raw = Base64.encodeToString(PhotoPrivacyFixtures.privateComment(), Base64.NO_WRAP)
        val history = listOf(LumoMessage("user", "Identify", listOf(LumoAttachment("GPS-PRIVATE.jpg", listOf(LumoImage(raw)))), id = "original"),
            LumoMessage("assistant", "Answer"), LumoMessage("user", "More", listOf(LumoAttachment("PRIVATE.jpg", listOf(LumoImage(raw))))))
        val wire = LumoProtocol.payload(history).toString()
        assertFalse(wire.contains(raw)); assertFalse(wire.contains("GPS-PRIVATE.jpg"))
        assertEquals(raw, history.first().attachments.single().images.single().jpeg)
        val initial = LumoProtocol.payload(listOf(LumoMessage("user", "Identify")), raw)
        assertEquals("data:image/jpeg;base64,${PhotoPrivacyFixtures.JPEG}", initial.getJSONArray("messages").getJSONObject(1).getJSONArray("content").getJSONObject(1).getJSONObject("image_url").getString("url"))
    }
    @Test fun aMalformedReplayBlocksEveryLumoPathBeforeSending() {
        assertTrue(runCatching { LumoProtocol.payload(listOf(LumoMessage("user", "Identify")), "bad") }.isFailure)
        assertTrue(runCatching { OnlineScreenProtocol.payload(emptyList(), "bad", "auto", "en") }.isFailure)
    }
    @Test fun opaqueReservedJpegMarkersAreRejectedBeforeTheyCanLeave() {
        for (marker in listOf(200) + (240..253)) {
            val original = PhotoPrivacyFixtures.bytes()
            val tagged = original.copyOfRange(0, 2) + PhotoPrivacyFixtures.segment(marker,
                "PRIVATE vendor GPS".toByteArray()) + original.copyOfRange(2, original.size)
            assertTrue(runCatching { PhotoUploadPrivacy.scrubJpeg(tagged) }.exceptionOrNull() is IOException)
        }
    }
    @Test fun selectedStreamsCannotSpinForeverWithoutMakingProgress() = kotlinx.coroutines.runBlocking {
        var reads = 0
        val stalled = object : java.io.InputStream() {
            override fun read() = 0
            override fun read(bytes: ByteArray, offset: Int, length: Int): Int { reads++; return 0 }
        }
        assertTrue(runCatching { PhotoUploadPrivacy.readBounded(stalled, byteArrayOf()) }.exceptionOrNull() is IOException)
        assertEquals(8, reads)
    }
    @Test fun cancelledPickerStopsBeforeReadingTheNextChunk() = kotlinx.coroutines.runBlocking {
        val isolatedJob = kotlinx.coroutines.Job()
        var reads = 0
        val cancelled = object : java.io.InputStream() {
            override fun read() = -1
            override fun read(bytes: ByteArray, offset: Int, length: Int): Int {
                reads++; bytes[offset] = 1; isolatedJob.cancel(); return 1
            }
        }
        val failure = runCatching {
            kotlinx.coroutines.withContext(isolatedJob) { PhotoUploadPrivacy.readBounded(cancelled, byteArrayOf()) }
        }.exceptionOrNull()
        assertTrue(failure is kotlinx.coroutines.CancellationException)
        assertEquals(1, reads)
    }

}

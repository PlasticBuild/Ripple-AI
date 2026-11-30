package com.plasticbuild.ripple

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Color
import android.util.Base64
import androidx.core.content.FileProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File
import java.util.UUID

@RunWith(AndroidJUnit4::class)
class PhotoUploadPrivacyInstrumentedTest {
    private val instrumentation get() = InstrumentationRegistry.getInstrumentation()
    private val context get() = instrumentation.targetContext
    private fun fixture() = instrumentation.context.assets.open("photo-privacy/orientation6.jpg").use { it.readBytes() }

    @Test fun legacyPhotoOrientationAndColorsAreBakedBeforeRemovingGpsCameraAndDate() {
        val original = fixture()
        assertTrue(original.toString(Charsets.ISO_8859_1).contains("PRIVATE_CAMERA"))
        val outgoing = Base64.decode(PhotoUploadPrivacy.outgoingJpeg(Base64.encodeToString(original, Base64.NO_WRAP)), Base64.NO_WRAP)
        assertFalse(outgoing.toString(Charsets.ISO_8859_1).contains("PRIVATE_"))
        assertArrayEquals(outgoing, PhotoUploadPrivacy.scrubJpeg(outgoing))
        val image = BitmapFactory.decodeByteArray(outgoing, 0, outgoing.size)
        assertEquals(30, image.width); assertEquals(50, image.height)
        assertTrue(Color.red(image.getPixel(15, 8)) > Color.blue(image.getPixel(15, 8)))
        assertTrue(Color.blue(image.getPixel(15, 42)) > Color.red(image.getPixel(15, 42)))
        image.recycle()
        assertArrayEquals(fixture(), original)
    }
    @Test fun browserPickerReturnsAnonymousCopiesAndLeavesDocumentsAndOriginalPhotosUntouched() = runBlocking {
        val folder = File(context.cacheDir, "privacy-test-${UUID.randomUUID()}").apply { mkdirs() }
        val photo = File(folder, "PRIVATE_DATE_LOCATION.jpg").apply { writeBytes(fixture()) }
        val doc = File(folder, "notes.txt").apply { writeText("Document contents stay unchanged") }
        val original = photo.readBytes()
        val photoUri = FileProvider.getUriForFile(context, context.packageName + ".fileprovider", photo)
        val docUri = FileProvider.getUriForFile(context, context.packageName + ".fileprovider", doc)
        val prepared = PhotoUploadPrivacy.preparePicker(context, arrayOf(photoUri, docUri))!!
        try {
            assertNotEquals(photoUri, prepared.uris[0]); assertEquals(docUri, prepared.uris[1])
            assertFalse(prepared.uris[0].toString().contains("PRIVATE"))
            val clean = context.contentResolver.openInputStream(prepared.uris[0])!!.use { it.readBytes() }
            assertArrayEquals(clean, PhotoUploadPrivacy.scrubJpeg(clean))
            assertFalse(clean.toString(Charsets.ISO_8859_1).contains("PRIVATE_CAMERA"))
            assertArrayEquals(original, photo.readBytes())
        } finally { prepared.close(); photo.delete(); doc.delete(); folder.delete() }
        assertTrue(runCatching { context.contentResolver.openInputStream(prepared.uris[0])!!.use { it.read() } }.isFailure)
    }
    @Test fun pngExportKeepsAlphaAndPixelsWithoutAncillaryMetadata() {
        val source = Bitmap.createBitmap(8, 6, Bitmap.Config.ARGB_8888)
        try {
            source.eraseColor(Color.TRANSPARENT); source.setPixel(3, 2, Color.CYAN)
            val bytes = PhotoUploadPrivacy.encode(source, Bitmap.CompressFormat.PNG, 100)
            assertArrayEquals(bytes, PhotoUploadPrivacy.scrubPng(bytes))
            val restored = BitmapFactory.decodeByteArray(bytes, 0, bytes.size)
            assertEquals(0, Color.alpha(restored.getPixel(0, 0))); assertEquals(Color.CYAN, restored.getPixel(3, 2))
            restored.recycle(); assertFalse(source.isRecycled)
        } finally { source.recycle() }
    }
    @Test fun damagedChosenPhotoNeverReturnsItsOriginalUri() = runBlocking {
        val file = File(context.cacheDir, "damaged-photo-${UUID.randomUUID()}.jpg").apply { writeText("PRIVATE NOT AN IMAGE") }
        try {
            val uri = FileProvider.getUriForFile(context, context.packageName + ".fileprovider", file)
            assertTrue(runCatching { PhotoUploadPrivacy.preparePicker(context, arrayOf(uri)) }.isFailure)
            assertEquals("PRIVATE NOT AN IMAGE", file.readText())
        } finally { file.delete() }
    }
}

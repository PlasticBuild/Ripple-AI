package com.plasticbuild.ripple

import android.content.ContentProvider
import android.content.ContentValues
import android.content.pm.ProviderInfo
import android.database.Cursor
import android.database.MatrixCursor
import android.net.Uri
import android.os.ParcelFileDescriptor
import android.provider.OpenableColumns
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowContentResolver
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.IOException
import java.util.UUID
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream

/** Synthetic user-picked content; no document provider or personal files are contacted. */
internal class DocumentTestProvider : ContentProvider() {
    data class Entry(val file: File, val name: String, val mime: String)
    val entries = mutableMapOf<String, Entry>()
    override fun onCreate() = true
    override fun getType(uri: Uri) = entries[uri.toString()]?.mime
    override fun query(uri: Uri, projection: Array<out String>?, selection: String?, selectionArgs: Array<out String>?, sortOrder: String?): Cursor {
        val entry = requireNotNull(entries[uri.toString()])
        return MatrixCursor(arrayOf(OpenableColumns.DISPLAY_NAME, OpenableColumns.SIZE)).apply { addRow(arrayOf<Any>(entry.name, entry.file.length())) }
    }
    override fun openFile(uri: Uri, mode: String): ParcelFileDescriptor {
        val file = requireNotNull(entries[uri.toString()]).file
        return ParcelFileDescriptor.open(file, if (mode.contains('w')) ParcelFileDescriptor.MODE_WRITE_ONLY or ParcelFileDescriptor.MODE_CREATE or ParcelFileDescriptor.MODE_TRUNCATE else ParcelFileDescriptor.MODE_READ_ONLY)
    }
    override fun insert(uri: Uri, values: ContentValues?): Uri? = null
    override fun delete(uri: Uri, selection: String?, selectionArgs: Array<out String>?) = 0
    override fun update(uri: Uri, values: ContentValues?, selection: String?, selectionArgs: Array<out String>?) = 0
}

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], manifest = Config.NONE)
class LumoDocumentImportTest {
    private val app get() = RuntimeEnvironment.getApplication()
    private lateinit var provider: DocumentTestProvider
    private val files = mutableListOf<File>()
    @Before fun setup() {
        provider = DocumentTestProvider().apply { attachInfo(app, ProviderInfo().apply { authority = "synthetic.documents" }) }
        ShadowContentResolver.registerProviderInternal("synthetic.documents", provider)
    }
    @After fun cleanup() { files.forEach(File::delete) }
    private fun source(name: String, mime: String, bytes: ByteArray): Uri {
        val file = File(app.cacheDir, "synthetic-${UUID.randomUUID()}").apply { writeBytes(bytes) }.also { files += it }
        val uri = Uri.parse("content://synthetic.documents/${UUID.randomUUID()}")
        provider.entries[uri.toString()] = DocumentTestProvider.Entry(file, name, mime)
        return uri
    }
    private fun docx(text: String) = ByteArrayOutputStream().use { bytes ->
        ZipOutputStream(bytes).use { zip ->
            zip.putNextEntry(ZipEntry("word/document.xml"))
            zip.write("<w:document xmlns:w=\"http://schemas.openxmlformats.org/wordprocessingml/2006/main\"><w:body><w:p><w:r><w:t>$text</w:t></w:r></w:p></w:body></w:document>".toByteArray())
            zip.closeEntry()
        }; bytes.toByteArray()
    }

    @Test fun mediaOriginalsRemainOpaqueAndAvailableWithoutBeingModelText() = runBlocking {
        val bytes = "SYNTHETIC_MEDIA_BYTES".toByteArray()
        for ((name, mime) in listOf("Audio.mp3" to "audio/mpeg", "Video.mp4" to "video/mp4", "Image.dpx" to "application/x-ripple-image")) {
            val attachment = LumoAttachments.read(app, source(name, "application/octet-stream", bytes))
            assertEquals(mime, attachment.document!!.mime); assertArrayEquals(bytes, attachment.document!!.bytes)
            assertNull(attachment.text); assertTrue(attachment.images.isEmpty()); assertNull(attachment.pdf)
        }
    }

    @Test fun docxRetainsExactOriginalAlongsideExistingReadableText() = runBlocking {
        val bytes = docx("Readable document marker")
        val attachment = LumoAttachments.read(app, source("Document.docx", "application/octet-stream", bytes))
        assertEquals("Readable document marker", attachment.text)
        assertArrayEquals(bytes, attachment.document!!.bytes); assertNull(attachment.pdf)
    }

    @Test fun imageOnlyDocxRemainsAvailableToConversionTools() = runBlocking {
        val bytes = docx("")
        val attachment = LumoAttachments.read(app, source("Scanned.docx", "application/octet-stream", bytes))
        assertNull(attachment.text); assertArrayEquals(bytes, attachment.document!!.bytes)
    }

    @Test fun oversizedPromptTextDoesNotDiscardItsBoundedDocumentOriginal() = runBlocking {
        val bytes = "X".repeat(LumoAttachments.MAX_TEXT_CHARS + 1).toByteArray()
        val attachment = LumoAttachments.read(app, source("Long.txt", "text/plain", bytes))
        assertNull(attachment.text); assertArrayEquals(bytes, attachment.document!!.bytes)
    }

    @Test fun opaqueOfficeSvgAndEbookImportsDoNotExposeBinaryAsPromptText() = runBlocking {
        for ((name, mime) in listOf("Table.xlsx" to "application/vnd.openxmlformats-officedocument.spreadsheetml.sheet",
            "Drawing.svg" to "image/svg+xml", "Book.epub" to "application/epub+zip")) {
            val bytes = "ORIGINAL_$name".toByteArray()
            val attachment = LumoAttachments.read(app, source(name, "application/octet-stream", bytes))
            assertEquals(mime, attachment.document!!.mime); assertArrayEquals(bytes, attachment.document.bytes)
            assertNull(attachment.text); assertTrue(attachment.images.isEmpty()); assertNull(attachment.pdf)
            assertFalse(chatMessageText(LumoMessage("user", "Convert this", listOf(attachment))).contains("ORIGINAL_$name"))
        }
    }

    @Test fun normalTextKeepsPromptTextAndOriginalEncodingSeparately() = runBlocking {
        val bytes = "\uFEFFOriginal Unicode text".toByteArray(Charsets.UTF_16LE)
        val attachment = LumoAttachments.read(app, source("Notes.txt", "text/plain", bytes))
        assertEquals("Original Unicode text", attachment.text); assertArrayEquals(bytes, attachment.document!!.bytes)
    }

    @Test fun opaqueBinaryImportsRemainDataWhileUnsupportedMimeAndNonContentUriAreRejected() = runBlocking {
        val bytes = "OPAQUE_ONLY_MARKER".toByteArray() + byteArrayOf(0, -1, 127)
        val expected = bytes.copyOf()
        val attachment = LumoAttachments.read(app, source("Unknown.bin", "application/octet-stream", bytes))
        assertEquals("application/octet-stream", attachment.document!!.mime)
        assertArrayEquals(expected, attachment.document!!.bytes)
        bytes.fill(0); attachment.document!!.bytes.fill(0)
        assertArrayEquals(expected, attachment.document!!.bytes)
        assertNull(attachment.text); assertNull(attachment.pdf); assertTrue(attachment.images.isEmpty())
        val prompt = chatMessageText(LumoMessage("user", "Split this binary file", listOf(attachment)))
        assertFalse(prompt.contains("OPAQUE_ONLY_MARKER"))
        assertFalse(prompt.contains(java.util.Base64.getEncoder().encodeToString(expected)))
        for (mime in listOf("application/x-executable", "application/octet-stream\nX-Header: true")) {
            try { LumoAttachments.read(app, source("Unknown.exe", mime, expected)); fail("Unsupported declared MIME accepted") } catch (_: IOException) { }
        }
        try { LumoAttachments.read(app, Uri.parse("file:///private/secret.docx")); fail("Non-picker path accepted") } catch (_: IOException) { }
    }

    @Test fun declaredOversizedOriginalIsRejectedBeforeItCanBeRetained() = runBlocking {
        val uri = source("Large.zip", "application/zip", ByteArray(LumoAttachments.MAX_FILE_BYTES + 1))
        try { LumoAttachments.read(app, uri); fail("Oversized file accepted") } catch (_: IOException) { }
    }

    @Test fun explicitSaveUsesCapturedReceiptAndContentDestinationOnly() {
        val original = LumoDocument.fromBytes("CAPTURED_OLD_DOCUMENT".toByteArray(), "application/zip")
        val receipt = LocalDocumentSave(original, "Original.zip")
        val newer = LumoDocument.fromBytes("NEW_DOCUMENT".toByteArray(), "application/zip")
        val destination = source("Saved.zip", "application/zip", byteArrayOf())
        LocalDocumentFiles.save(app, receipt.document, destination)
        assertArrayEquals(original.bytes, provider.entries[destination.toString()]!!.file.readBytes())
        assertFalse(newer.bytes.contentEquals(provider.entries[destination.toString()]!!.file.readBytes()))
        assertThrows(IOException::class.java) { LocalDocumentFiles.save(app, original, Uri.parse("file:///private/out.zip")) }
    }
}

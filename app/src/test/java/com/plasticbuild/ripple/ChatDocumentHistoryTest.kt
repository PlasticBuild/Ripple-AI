package com.plasticbuild.ripple

import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import java.io.File
import java.io.IOException
import java.util.UUID

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], shadows = [HostAtomicFile::class])
class ChatDocumentHistoryTest {
    private val app get() = RuntimeEnvironment.getApplication()
    @Before fun reset() = runBlocking {
        app.getSharedPreferences("circle_custom", 0).edit().clear().commit()
        WorkspaceStore.refresh(app)
        ChatHistoryStore.deleteAll(app)
    }
    @After fun clean() = runBlocking { ChatHistoryStore.deleteAll(app) }
    private fun attachment(bytes: ByteArray = "PRIVATE_ORIGINAL_ZIP".toByteArray(), mime: String = "application/zip") =
        LumoAttachment("Result.zip", document = LumoDocument.fromBytes(bytes, mime))
    private fun record(vararg attachments: LumoAttachment): StoredLumoChat {
        val now = System.currentTimeMillis()
        return StoredLumoChat(UUID.randomUUID().toString(), "Document conversion", now, now,
            listOf(LumoMessage("assistant", "Converted locally.", attachments.toList())))
    }
    private fun folder(record: StoredLumoChat) = File(app.noBackupFilesDir, "lumo-chats/${record.id}")

    @Test fun originalBytesRoundTripFromVerifiedHashedFileWithoutInlineBinary() = runBlocking {
        val original = attachment()
        val record = record(original)
        ChatHistoryStore.save(app, record)
        val directory = folder(record)
        val files = directory.listFiles().orEmpty().filter { it.extension == "document" }
        assertEquals(listOf("${original.document!!.id}.document"), files.map { it.name })
        assertArrayEquals(original.document.bytes, files.single().readBytes())
        val manifest = File(directory, "chat.json").readText()
        assertTrue(manifest.contains("application/zip")); assertFalse(manifest.contains("PRIVATE_ORIGINAL_ZIP"))
        assertFalse(manifest.contains(app.cacheDir.path))
        val restored = ChatHistoryStore.load(app, record.id)!!.messages.single().attachments.single()
        assertEquals(original, restored); assertNull(restored.pdf)
    }

    @Test fun sameLengthCorruptionCannotBeRestored() = runBlocking {
        val original = attachment(); val record = record(original)
        ChatHistoryStore.save(app, record)
        File(folder(record), "${original.document!!.id}.document").writeBytes(ByteArray(original.document.size) { 1 })
        try { ChatHistoryStore.load(app, record.id); fail("Corrupted original must be rejected") } catch (_: IOException) { }
    }

    @Test fun laterTurnReusesDocumentAndRemovingAttachmentReclaimsOwnedFile() = runBlocking {
        val original = attachment(); val record = record(original)
        ChatHistoryStore.save(app, record)
        val file = File(folder(record), "${original.document!!.id}.document")
        val modified = System.currentTimeMillis() - 100_000L; assertTrue(file.setLastModified(modified))
        ChatHistoryStore.save(app, record.copy(updatedAt = record.updatedAt + 1,
            messages = record.messages + LumoMessage("user", "Thanks")))
        assertEquals(modified, file.lastModified())
        ChatHistoryStore.save(app, record.copy(updatedAt = record.updatedAt + 2,
            messages = listOf(LumoMessage("user", "Keep this chat without the file"))))
        assertFalse(file.exists())
    }

    @Test fun residentBudgetCountsAllOpaqueFilesBeforeWriting() = runBlocking {
        val large = attachment(ByteArray(LumoAttachments.MAX_FILE_BYTES))
        val record = record(large, large, attachment(byteArrayOf(1)))
        try { ChatHistoryStore.save(app, record); fail("Over-budget document batch must fail") } catch (_: IOException) { }
        assertFalse(folder(record).exists())
    }

    @Test fun ghostDocumentsNeverReachHistoryAndNoLearningDocumentsRemainUsable() = runBlocking {
        val ghost = record(attachment()).copy(ghost = true)
        ChatHistoryStore.save(app, ghost); assertFalse(folder(ghost).exists())
        val ordinary = record(attachment()).copy(noLearning = true)
        ChatHistoryStore.save(app, ordinary)
        val restored = ChatHistoryStore.load(app, ordinary.id)!!
        assertTrue(restored.noLearning); assertEquals(ordinary.messages, restored.messages)
    }

    @Test fun invalidMimeAndTraversalReferencesAreRejected() = runBlocking {
        val original = attachment(); val record = record(original)
        ChatHistoryStore.save(app, record)
        val manifest = File(folder(record), "chat.json")
        val valid = manifest.readText()
        for (invalid in listOf(valid.replace("application/zip", "application/x-executable"),
            valid.replace("${original.document!!.id}.document", "../outside.document"))) {
            manifest.writeText(invalid)
            try { ChatHistoryStore.load(app, record.id); fail("Invalid document metadata must be rejected") } catch (_: IOException) { }
        }
    }

    @Test fun emptyTextOutputAndLegacyPdfRemainDifferentAttachmentTypes() = runBlocking {
        val empty = attachment(byteArrayOf(), "text/plain")
        val pdf = LumoAttachment("Original.pdf", pdf = LumoPdf.fromBytes("%PDF-1.4\nOriginal PDF bytes".toByteArray()))
        val record = record(empty, pdf)
        ChatHistoryStore.save(app, record)
        val restored = ChatHistoryStore.load(app, record.id)!!.messages.single().attachments
        assertEquals(0, restored[0].document!!.size); assertNull(restored[0].pdf)
        assertNotNull(restored[1].pdf); assertNull(restored[1].document)
    }
}

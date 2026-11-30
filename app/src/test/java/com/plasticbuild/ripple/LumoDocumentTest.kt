package com.plasticbuild.ripple

import org.junit.Assert.*
import org.junit.Test

class LumoDocumentTest {
    @Test fun bytesAreImmutableAndIdentityIncludesContentAndMime() {
        val source = "ORIGINAL_OFFICE_BYTES".toByteArray()
        val document = LumoDocument.fromBytes(source, "application/zip")
        val id = document.id
        source.fill(0); document.bytes.fill(0)
        assertEquals("ORIGINAL_OFFICE_BYTES", String(document.bytes))
        assertEquals(id, document.id)
        assertEquals(document, LumoDocument.fromBytes(document.bytes, "application/zip"))
        assertNotEquals(document, LumoDocument.fromBytes(document.bytes, "text/plain"))
        assertTrue(document.id.matches(Regex("[a-f0-9]{64}")))
    }

    @Test fun recognizedAndOpaqueDataMimeTypesExcludePdfExecutableMimeAndHeaders() {
        assertEquals("application/zip", LumoDocument.canonicalMime("Application/X-Zip-Compressed; charset=utf-8"))
        assertEquals("image/jpeg", LumoDocument.canonicalMime("image/jpg"))
        assertEquals("application/octet-stream", LumoDocument.canonicalMime("application/octet-stream"))
        val opaque = byteArrayOf(0, -1, 127)
        val retained = LumoDocument.fromBytes(opaque, "application/octet-stream")
        opaque.fill(0)
        assertArrayEquals(byteArrayOf(0, -1, 127), retained.bytes)
        retained.bytes.fill(0)
        assertArrayEquals(byteArrayOf(0, -1, 127), retained.bytes)
        for (mime in listOf("application/pdf", "application/x-executable", "text/plain\nX-Header: true")) {
            assertNull(LumoDocument.canonicalMime(mime))
            assertThrows(IllegalArgumentException::class.java) { LumoDocument.fromBytes(byteArrayOf(1), mime) }
        }
    }

    @Test fun pickerTypesAndExtensionFallbackCoverBundledSourceFormats() {
        val examples = mapOf(
            "Book.DOCX" to "application/vnd.openxmlformats-officedocument.wordprocessingml.document",
            "Table.xlsx" to "application/vnd.openxmlformats-officedocument.spreadsheetml.sheet",
            "Slides.odp" to "application/vnd.oasis.opendocument.presentation",
            "Book.epub" to "application/epub+zip", "Art.svg" to "image/svg+xml", "Message.eml" to "message/rfc822",
            "Result.zip" to "application/zip", "Certificate.p12" to "application/x-pkcs12",
        )
        examples.forEach { (name, mime) ->
            assertEquals(mime, LumoDocument.mimeForImport("application/octet-stream", name))
            assertTrue(mime in LumoDocument.fileTypes)
        }
        assertEquals("application/octet-stream", LumoDocument.mimeForImport("", "unknown.bin"))
        assertEquals("application/octet-stream", LumoDocument.mimeForImport("", "chunk.part"))
        assertTrue("application/octet-stream" in LumoDocument.fileTypes)
    }

    @Test fun perFileLimitAppliesToOpaqueOriginalsAndEmptyTextCanBeReturned() {
        assertEquals(0, LumoDocument.fromBytes(byteArrayOf(), "text/plain").size)
        assertEquals(LumoAttachments.MAX_FILE_BYTES, LumoDocument.fromBytes(ByteArray(LumoAttachments.MAX_FILE_BYTES), "application/zip").size)
        assertThrows(IllegalArgumentException::class.java) {
            LumoDocument.fromBytes(ByteArray(LumoAttachments.MAX_FILE_BYTES + 1), "application/zip")
        }
    }

    @Test fun attachmentBudgetIncludesOriginalBytesWithoutDuplicatingPdf() {
        val document = LumoDocument.fromBytes(byteArrayOf(1, 2, 3, 4), "application/zip")
        assertEquals(8, LumoAttachment("Result.zip", text = "ok", document = document).bytes)
        assertThrows(IllegalArgumentException::class.java) {
            LumoAttachment("Bad.pdf", pdf = LumoPdf.fromBytes("%PDF-1.4\nOriginal".toByteArray()), document = document)
        }
    }

    @Test fun rawOriginalsNeverBecomeModelPromptText() {
        val original = "SENSITIVE_RAW_BINARY_MARKER".toByteArray()
        val attachment = LumoAttachment("Result.docx", document = LumoDocument.fromBytes(original,
            "application/vnd.openxmlformats-officedocument.wordprocessingml.document"))
        val prompt = chatMessageText(LumoMessage("user", "Convert my document", listOf(attachment)))
        assertFalse(prompt.contains("SENSITIVE_RAW_BINARY_MARKER"))
        assertFalse(prompt.contains(java.util.Base64.getEncoder().encodeToString(original)))
    }

    @Test fun conversionFormatsAndOpaqueFilesRetainBytesWithoutClaimingDecoderSupport() {
        val formats = mapOf("sound.mp3" to "audio/mpeg", "sound.qoa" to "audio/x-qoa", "clip.mp4" to "video/mp4",
            "clip.webm" to "video/webm", "clip.rmvb" to "application/vnd.rn-realmedia-vbr", "image.dpx" to "application/x-ripple-image",
            "document.rst" to "text/x-rst", "document.docbook" to "application/docbook+xml")
        formats.forEach { (name, mime) ->
            assertEquals(mime, LumoDocument.mimeForImport("application/octet-stream", name))
            assertTrue(mime in LumoDocument.fileTypes)
            // MIME is routing metadata. Actual decoder must reject malformed input without uploading it.
            val opaque = LumoDocument.fromBytes("malformed original".toByteArray(), mime)
            assertEquals("malformed original", String(opaque.bytes))
        }
        // An opaque picker file is data; this does not identify, decode or execute its contents.
        assertEquals("application/octet-stream", LumoDocument.mimeForImport("application/octet-stream", "program.exe"))
        assertEquals("application/octet-stream", LumoDocument.canonicalMime("application/octet-stream"))
        assertNull(LumoDocument.mimeForImport("application/x-executable", "program.exe"))
        assertNull(LumoDocument.canonicalMime("application/pdf"))
    }
}

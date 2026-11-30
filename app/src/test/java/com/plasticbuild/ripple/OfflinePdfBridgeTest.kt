package com.plasticbuild.ripple

import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.security.MessageDigest
import java.util.Base64
import java.util.UUID

class OfflinePdfBridgeTest {
    @get:Rule val temporary = TemporaryFolder()
    private fun id() = UUID.randomUUID().toString()
    private fun encoded(bytes: ByteArray) = Base64.getEncoder().encodeToString(bytes)
    private fun rejected(block: () -> Unit) {
        try { block(); fail("Expected this unsafe or stale transfer to be rejected") }
        catch (_: IllegalArgumentException) { }
        catch (_: IllegalStateException) { }
        catch (_: java.io.IOException) { }
    }

    @Test fun realChunksCommitExactBytesAndImmutableMetadataUntilExplicitDiscard() {
        val folder = temporary.newFolder()
        OfflinePdfBridge(folder).use { bridge ->
            val raw = ByteArray(OfflinePdfBridge.CHUNK_BYTES + 17) { (it * 13).toByte() }
            val first = id()
            bridge.begin(bridge.nonce, first, "pages.zip", "application/zip", raw.size.toLong())
            bridge.chunk(bridge.nonce, first, 0, encoded(raw.copyOfRange(0, OfflinePdfBridge.CHUNK_BYTES)))
            bridge.chunk(bridge.nonce, first, 1, encoded(raw.copyOfRange(OfflinePdfBridge.CHUNK_BYTES, raw.size)))
            val artifact = bridge.complete(bridge.nonce, first)
            assertEquals("pages.zip", artifact.name)
            assertEquals("application/zip", artifact.mime)
            assertArrayEquals(raw, artifact.file.readBytes())
            assertEquals(MessageDigest.getInstance("SHA-256").digest(raw).joinToString("") { "%02x".format(it.toInt() and 255) }, artifact.sha256)
            val second = id()
            bridge.begin(bridge.nonce, second, "a later result.csv", "text/csv", 1)
            bridge.chunk(bridge.nonce, second, 0, encoded(byteArrayOf(42)))
            bridge.complete(bridge.nonce, second)
            assertSame(artifact, bridge.artifact(bridge.nonce, first))
            assertArrayEquals(raw, artifact.file.readBytes())
            bridge.discard(bridge.nonce, second)
            assertTrue(artifact.file.isFile)
        }
        assertTrue(folder.listFiles().orEmpty().isEmpty())
    }

    @Test fun staleOwnersAndOutOfOrderChunksCannotChangeTheActiveFile() {
        OfflinePdfBridge(temporary.newFolder()).use { bridge ->
            val transfer = id()
            bridge.begin(bridge.nonce, transfer, "result.pdf", "application/pdf", 3)
            rejected { bridge.chunk(id(), transfer, 0, encoded(byteArrayOf(9))) }
            rejected { bridge.chunk(bridge.nonce, id(), 0, encoded(byteArrayOf(9))) }
            rejected { bridge.chunk(bridge.nonce, transfer, 1, encoded(byteArrayOf(9))) }
            rejected { bridge.complete(bridge.nonce, transfer) }
            bridge.chunk(bridge.nonce, transfer, 0, encoded(byteArrayOf(1, 2, 3)))
            rejected { bridge.chunk(bridge.nonce, transfer, 0, encoded(byteArrayOf(4))) }
            assertArrayEquals(byteArrayOf(1, 2, 3), bridge.complete(bridge.nonce, transfer).file.readBytes())
        }
    }

    @Test fun oversizeMalformedAndIncompleteTransfersNeverBecomeReadyArtifacts() {
        val folder = temporary.newFolder()
        OfflinePdfBridge(folder).use { bridge ->
            rejected { bridge.begin(bridge.nonce, id(), "huge.pdf", "application/pdf", OfflinePdfBridge.MAX_OUTPUT_BYTES + 1) }
            assertTrue(folder.listFiles().orEmpty().isEmpty())
            val transfer = id()
            bridge.begin(bridge.nonce, transfer, "bounded.pdf", "application/pdf", 4)
            rejected { bridge.chunk(bridge.nonce, transfer, 0, "not base64!") }
            rejected { bridge.chunk(bridge.nonce, transfer, 0, "A".repeat(OfflinePdfBridge.MAX_ENCODED_CHUNK + 1)) }
            rejected { bridge.chunk(bridge.nonce, transfer, 0, encoded(byteArrayOf(1, 2, 3, 4, 5))) }
            bridge.chunk(bridge.nonce, transfer, 0, encoded(byteArrayOf(1, 2)))
            rejected { bridge.complete(bridge.nonce, transfer) }
            assertFalse(folder.listFiles().orEmpty().any { it.extension == "ready" })
            bridge.discard(bridge.nonce, transfer)
            assertTrue(folder.listFiles().orEmpty().isEmpty())
        }
    }

    @Test fun closingDiscardsPreparedAndIncompleteBytesAndRejectsLateCallbacks() {
        val folder = temporary.newFolder()
        val bridge = OfflinePdfBridge(folder)
        val complete = id()
        bridge.begin(bridge.nonce, complete, "ready.txt", "text/plain", 1)
        bridge.chunk(bridge.nonce, complete, 0, encoded(byteArrayOf(65)))
        bridge.complete(bridge.nonce, complete)
        val pending = id()
        bridge.begin(bridge.nonce, pending, "pending.txt", "text/plain", 3)
        bridge.chunk(bridge.nonce, pending, 0, encoded(byteArrayOf(66)))
        bridge.close()
        rejected { bridge.chunk(bridge.nonce, pending, 1, encoded(byteArrayOf(67))) }
        rejected { bridge.artifact(bridge.nonce, complete) }
        rejected { bridge.begin(bridge.nonce, id(), "late.txt", "text/plain", 0) }
        assertTrue(folder.listFiles().orEmpty().isEmpty())
        bridge.close()
    }

    @Test fun zeroLengthOutputsCannotEvadeTheWorkspaceFileCountBound() {
        OfflinePdfBridge(temporary.newFolder()).use { bridge ->
            repeat(OfflinePdfBridge.MAX_OUTPUT_FILES) {
                val transfer = id()
                bridge.begin(bridge.nonce, transfer, "empty-$it.csv", "text/csv", 0)
                bridge.complete(bridge.nonce, transfer)
            }
            rejected { bridge.begin(bridge.nonce, id(), "one more.csv", "text/csv", 0) }
        }
    }

    @Test fun filenamesAndMimeCannotEscapeThePrivateExportNamespace() {
        OfflinePdfBridge(temporary.newFolder()).use { bridge ->
            val transfer = id()
            bridge.begin(bridge.nonce, transfer, "../../private\\name\u0000.csv", "text/csv\r\nInjected: yes", 0)
            val artifact = bridge.complete(bridge.nonce, transfer)
            assertFalse(artifact.name.contains('/'))
            assertFalse(artifact.name.contains('\\'))
            assertFalse(artifact.name.any(Char::isISOControl))
            assertEquals("application/octet-stream", artifact.mime)
            assertEquals(transfer + ".ready", artifact.file.name)
        }
    }
}

package com.plasticbuild.ripple

import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.ByteArrayInputStream
import java.io.IOException
import java.io.InputStream
import java.util.UUID
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean

class OfflinePdfInputsTest {
    @get:Rule val temporary = TemporaryFolder()
    private fun rejected(block: () -> Unit) {
        try { block(); fail("Expected a stale or oversized selection to fail") }
        catch (_: IllegalArgumentException) { }
        catch (_: IllegalStateException) { }
        catch (_: IOException) { }
    }
    private fun source(name: String, bytes: ByteArray, declared: Long? = bytes.size.toLong()) =
        OfflinePdfInputs.Source(name, "application/octet-stream", declared) { ByteArrayInputStream(bytes) }

    @Test fun copiesOriginalBytesAndKeepsEarlierBatchWhenALaterBatchFails() {
        val directory = temporary.newFolder()
        OfflinePdfInputs(directory, "owner", 16, 32, 4).use { inputs ->
            val original = byteArrayOf(0, 1, 127, -1)
            val first = inputs.copy("owner", listOf(source("original.bin", original))) { true }.single()
            assertArrayEquals(original, first.file.readBytes())
            assertEquals(4L, first.size)
            val broken = OfflinePdfInputs.Source("broken", "application/octet-stream") { throw IOException("provider failed") }
            rejected { inputs.copy("owner", listOf(source("temporary", byteArrayOf(5)), broken)) { true } }
            assertSame(first, inputs.input("owner", first.id))
            assertEquals(listOf(first.file), directory.listFiles().orEmpty().toList())
        }
        assertTrue(directory.listFiles().orEmpty().isEmpty())
    }

    @Test fun unknownOrIncorrectProviderSizesCannotBypassActualByteAndCountBounds() {
        val directory = temporary.newFolder()
        OfflinePdfInputs(directory, "owner", 16, 24, 2).use { inputs ->
            rejected { inputs.copy("owner", listOf(source("too large", ByteArray(17), null))) { true } }
            rejected { inputs.copy("owner", listOf(source("misreported", ByteArray(17), 1))) { true } }
            rejected { inputs.copy("owner", listOf(source("a", ByteArray(13)), source("b", ByteArray(13)))) { true } }
            rejected { inputs.copy("owner", List(3) { source("many-$it", byteArrayOf()) }) { true } }
            assertTrue(directory.listFiles().orEmpty().isEmpty())
            inputs.copy("owner", listOf(source("a", ByteArray(12)), source("b", ByteArray(12)))) { true }
            rejected { inputs.copy("owner", listOf(source("later", byteArrayOf()))) { true } }
            assertEquals(2, directory.listFiles().orEmpty().size)
        }
    }

    @Test fun replacingPickerDuringCopyDeletesItsBytesAndPreservesTheReplacement() {
        val directory = temporary.newFolder()
        val picker = OfflinePdfPickerState("owner")
        val old = picker.input()
        assertTrue(picker.claim(old))
        var replacement: OfflinePdfPickerState.Request? = null
        val delayed = OfflinePdfInputs.Source("old.bin", "application/octet-stream") {
            object : ByteArrayInputStream(byteArrayOf(1, 2, 3)) {
                override fun read(buffer: ByteArray, offset: Int, length: Int): Int {
                    val result = super.read(buffer, offset, length)
                    replacement = picker.input()
                    return result
                }
            }
        }
        OfflinePdfInputs(directory, "owner", 16, 32, 4).use { inputs ->
            rejected { inputs.copy("owner", listOf(delayed)) { picker.isCurrent(old) } }
            assertTrue(directory.listFiles().orEmpty().isEmpty())
            val current = checkNotNull(replacement)
            assertTrue(picker.claim(current))
            val result = inputs.copy("owner", listOf(source("new.bin", byteArrayOf(9)))) { picker.isCurrent(current) }.single()
            assertArrayEquals(byteArrayOf(9), result.file.readBytes())
        }
    }

    @Test fun closeWhileProviderIsReadingRejectsTheResultAndCleansTheOwnedFile() {
        val directory = temporary.newFolder()
        val inputs = OfflinePdfInputs(directory, "owner", 16, 32, 4)
        val closingSource = OfflinePdfInputs.Source("late.bin", "application/octet-stream") {
            object : InputStream() {
                override fun read(): Int { inputs.close(); return 1 }
                override fun read(buffer: ByteArray, offset: Int, length: Int): Int {
                    inputs.close(); buffer[offset] = 1; return 1
                }
            }
        }
        rejected { inputs.copy("owner", listOf(closingSource)) { true } }
        assertTrue(directory.listFiles().orEmpty().isEmpty())
        rejected { inputs.copy("owner", listOf(source("late", byteArrayOf()))) { true } }
    }

    @Test fun closeClosesAnActiveProviderStreamAndInterruptsItsBlockedRead() {
        val directory = temporary.newFolder()
        val inputs = OfflinePdfInputs(directory, "owner", 16, 32, 4)
        val reading = CountDownLatch(1)
        val released = CountDownLatch(1)
        val streamClosed = AtomicBoolean()
        val executor = Executors.newSingleThreadExecutor()
        try {
            val pending = executor.submit<Boolean> {
                try {
                    inputs.copy("owner", listOf(OfflinePdfInputs.Source("blocked", "application/octet-stream") {
                        object : InputStream() {
                            override fun read(): Int { reading.countDown(); check(released.await(2, TimeUnit.SECONDS)); throw IOException("closed") }
                            override fun close() { streamClosed.set(true); released.countDown() }
                        }
                    })) { true }
                    false
                } catch (_: IOException) { true }
            }
            assertTrue(reading.await(2, TimeUnit.SECONDS))
            inputs.close()
            assertTrue(streamClosed.get())
            assertTrue(pending.get(2, TimeUnit.SECONDS))
            assertTrue(directory.listFiles().orEmpty().isEmpty())
        } finally { inputs.close(); released.countDown(); executor.shutdownNow() }
    }

    @Test fun aProviderReturningAfterCloseCannotCreateAnOutputFile() {
        val directory = temporary.newFolder()
        val inputs = OfflinePdfInputs(directory, "owner", 16, 32, 4)
        val streamClosed = AtomicBoolean()
        val late = OfflinePdfInputs.Source("late", "application/octet-stream") {
            inputs.close()
            object : ByteArrayInputStream(byteArrayOf(1)) {
                override fun close() { streamClosed.set(true); super.close() }
            }
        }
        rejected { inputs.copy("owner", listOf(late)) { true } }
        assertTrue(streamClosed.get())
        assertTrue(directory.listFiles().orEmpty().isEmpty())
    }

    @Test fun pickerClaimsAreSingleUseAndAnExportKeepsTheCapturedArtifact() {
        OfflinePdfBridge(temporary.newFolder()).use { bridge ->
            val firstId = UUID.randomUUID().toString()
            bridge.begin(bridge.nonce, firstId, "first.csv", "text/csv", 0)
            val first = bridge.complete(bridge.nonce, firstId)
            val picker = OfflinePdfPickerState(bridge.nonce)
            val save = picker.output(first)
            val secondId = UUID.randomUUID().toString()
            bridge.begin(bridge.nonce, secondId, "second.zip", "application/zip", 0)
            bridge.complete(bridge.nonce, secondId)
            assertTrue(picker.claim(save))
            assertFalse(picker.claim(save))
            assertSame(first, save.output)
            assertEquals("first.csv", save.output?.name)
            val replacement = picker.input()
            assertFalse(picker.isCurrent(save))
            assertFalse(picker.claim(save))
            assertTrue(picker.isCurrent(replacement))
            picker.close()
            assertFalse(picker.claim(replacement))
            rejected { picker.input() }
        }
    }
}

package com.plasticbuild.ripple.data

import android.graphics.Bitmap
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.ByteArrayInputStream
import java.io.File
import java.io.IOException

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class SnapshotMetadataReadFailureTest {
    @get:Rule val temporary = TemporaryFolder()
    private val now = 1_800_000_000_000L
    private val day = 86_400_000L

    @Test fun unreadablePinnedMetadataPreservesEveryFileAndRecoversWhenReadable() {
        val directory = temporary.newFolder()
        val snapshot = capture(directory, now - 365 * day, pinned = true)
        val before = contents(directory)
        val failure = IOException("Synthetic transient metadata read failure")
        var unreadable = true
        val store = SnapshotDiskStore(directory, openMetadata = { file ->
            if (unreadable) throw failure else file.inputStream()
        })

        val observed = runCatching { store.cleanup(now) }.exceptionOrNull()
        // Check preservation first: the baseline blanket catch erases these real files.
        assertUnchanged(before, directory)
        assertSame(failure, observed)

        unreadable = false
        store.cleanup(now)
        assertEquals(listOf(snapshot), store.list(now))
        assertEquals(snapshot, store.find(snapshot.id, now))
        assertArrayEquals(analysis(snapshot), store.readAnalysis(snapshot))
        assertUnchanged(before, directory)
    }

    @Test fun failureDuringMetadataReadClosesStreamAndPreservesRecentUnpinnedCapture() {
        val directory = temporary.newFolder()
        val snapshot = capture(directory, now - 2 * day)
        val before = contents(directory)
        val failure = IOException("Synthetic interrupted metadata stream")
        var unreadable = true
        var closed = false
        val store = SnapshotDiskStore(directory, openMetadata = { file ->
            if (!unreadable) file.inputStream() else object : ByteArrayInputStream(file.readBytes()) {
                private var delivered = false
                override fun read(buffer: ByteArray, offset: Int, length: Int): Int {
                    if (delivered) throw failure
                    delivered = true
                    return super.read(buffer, offset, minOf(8, length))
                }
                override fun close() { closed = true; super.close() }
            }
        })

        val observed = runCatching { store.cleanup(now) }.exceptionOrNull()
        assertUnchanged(before, directory)
        assertSame(failure, observed)
        assertTrue("The opened stream must close on read failure", closed)
        unreadable = false
        store.cleanup(now)
        assertEquals(snapshot, store.find(snapshot.id, now))
        assertUnchanged(before, directory)
    }

    @Test fun permissionFailureDoesNotBecomeMalformedOrUnpinnedMetadata() {
        val directory = temporary.newFolder()
        val snapshot = capture(directory, now - 365 * day, pinned = true)
        val before = contents(directory)
        val failure = SecurityException("Synthetic temporary access denial")
        var unreadable = true
        val store = SnapshotDiskStore(directory, openMetadata = { file ->
            if (unreadable) throw failure else file.inputStream()
        })
        val observed = runCatching { store.cleanup(now) }.exceptionOrNull()
        assertUnchanged(before, directory)
        assertSame(failure, observed)
        unreadable = false
        store.cleanup(now)
        assertTrue(store.find(snapshot.id, now)!!.pinned)
        assertUnchanged(before, directory)
    }

    @Test fun metadataReadersPropagateIoRatherThanPretendingMissingOrOverwritingCapture() {
        val directory = temporary.newFolder()
        val snapshot = capture(directory, now - 2 * day, pinned = true)
        val before = contents(directory)
        val failure = IOException("Synthetic unavailable metadata")
        val store = SnapshotDiskStore(directory, openMetadata = { throw failure })
        val actions: List<() -> Any?> = listOf(
            { store.list(now) },
            { store.find(snapshot.id, now) },
            { store.writeAnalysis(snapshot, analysis(snapshot)) },
            { store.importSnapshot(snapshot,
                { throw AssertionError("Do not start image import before reading existing metadata") },
                { throw AssertionError("Do not start thumbnail import before reading existing metadata") }) }
        )
        actions.forEach { action ->
            assertSame(failure, runCatching { action() }.exceptionOrNull())
            assertUnchanged(before, directory)
        }
    }

    @Test fun readableMalformedMetadataAndActualOrphansStillCleanWithoutTouchingPinnedCapture() {
        val directory = temporary.newFolder()
        val keep = capture(directory, now - 365 * day, pinned = true)
        val keepFiles = contents(directory)
        val orphan = capture(directory, now - 2 * day)
        assertTrue(File(directory, "${orphan.id}.meta").delete())
        val malformed = File(directory, "invalid.meta").apply { writeText("version=1\nid=../outside") }
        val store = SnapshotDiskStore(directory)
        store.cleanup(now)
        assertFalse(malformed.exists())
        assertFalse(store.imageFile(orphan.id).exists())
        assertFalse(store.imageFile(orphan.id, true).exists())
        assertFalse(directory.listFiles()!!.any { SnapshotAnalysisCache.snapshotId(it.name) == orphan.id })
        assertEquals(listOf(keep), store.list(now))
        assertUnchanged(keepFiles, directory)
    }

    private fun capture(directory: File, capturedAt: Long, pinned: Boolean = false): Snapshot {
        val store = SnapshotDiskStore(directory)
        val bitmap = Bitmap.createBitmap(60, 100, Bitmap.Config.ARGB_8888)
        val snapshot = try { requireNotNull(store.save(bitmap, capturedAt)) } finally { bitmap.recycle() }
        if (pinned) store.setPinned(snapshot.id, true)
        val current = snapshot.copy(pinned = pinned)
        store.writeAnalysis(current, analysis(current))
        directory.listFiles()!!.filter { it.name.startsWith(snapshot.id) }.forEach {
            assertTrue("Files must be older than the orphan grace", it.setLastModified(capturedAt))
        }
        return current
    }

    private fun analysis(snapshot: Snapshot) = JSONObject()
        .put("version", 1).put("snapshotId", snapshot.id).put("capturedAt", snapshot.capturedAt)
        .put("width", snapshot.width).put("height", snapshot.height).put("completedAt", now)
        .put("description", "Synthetic retained snapshot").toString().toByteArray(Charsets.UTF_8)

    private fun contents(directory: File): Map<String, ByteArray> = directory.listFiles()!!
        .filter { it.isFile }.associate { it.name to it.readBytes() }

    private fun assertUnchanged(expected: Map<String, ByteArray>, directory: File) {
        val actual = contents(directory)
        assertEquals("Snapshot files must survive metadata read failure", expected.keys, actual.keys)
        expected.forEach { (name, bytes) -> assertArrayEquals(name, bytes, actual.getValue(name)) }
    }
}

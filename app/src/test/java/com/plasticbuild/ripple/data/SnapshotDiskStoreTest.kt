package com.plasticbuild.ripple.data

import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.util.Properties

class SnapshotDiskStoreTest {
    @get:Rule val temporary = TemporaryFolder()
    private val now = 1_800_000_000_000L

    @Test fun historyIsNewestFirstAndExcludesExpiredAndIncompleteCaptures() {
        val folder = temporary.newFolder()
        val store = SnapshotDiskStore(folder)
        val older = fake(folder, now - 1000L, 'a')
        val newest = fake(folder, now, 'b')
        fake(folder, now - SnapshotDiskStore.RETENTION_MS, 'c')
        val incomplete = fake(folder, now - 500L, 'd')
        store.imageFile(incomplete.id, true).delete()
        assertEquals(listOf(newest, older), store.list(now))
        assertEquals(newest, store.find(newest.id, now))
    }

    @Test fun cleanupDeletesAtThirtyDaysButPreservesNewerHistory() {
        val folder = temporary.newFolder()
        val store = SnapshotDiskStore(folder)
        val expired = fake(folder, now - SnapshotDiskStore.RETENTION_MS, 'a')
        val recent = fake(folder, now - SnapshotDiskStore.RETENTION_MS + 1L, 'b')
        store.cleanup(now)
        assertFalse(store.imageFile(expired.id).exists())
        assertFalse(store.imageFile(expired.id, true).exists())
        assertFalse(File(folder, "${expired.id}.meta").exists())
        assertTrue(store.imageFile(recent.id).exists())
        assertEquals(listOf(recent), store.list(now))
    }

    @Test fun customRetentionUsesCaptureTimeAndUnlimitedSurvivesCleanup() {
        val folder = temporary.newFolder()
        val old = fake(folder, now - 45L * 86400000L, 'a')
        val recent = fake(folder, now - 5L * 86400000L, 'b')
        val forever = SnapshotDiskStore(folder, retentionDays = 0)
        forever.cleanup(now + 365L * 86400000L)
        assertEquals(listOf(recent, old), forever.list(now))
        assertEquals(old, forever.find(old.id, now))
        val custom = SnapshotDiskStore(folder, retentionDays = 10)
        custom.cleanup(now)
        assertEquals(listOf(recent), custom.list(now))
        assertFalse(custom.imageFile(old.id).exists())
        assertNull(custom.find(old.id, now))
    }

    @Test fun pendingCapturesNeverAppearAndOldCrashRemnantsAreRemoved() {
        val folder = temporary.newFolder()
        val store = SnapshotDiskStore(folder)
        val committed = fake(folder, now - 1000L, 'a')
        val stale = File(folder, "orphan.jpg.pending").apply {
            writeText("partial image")
            setLastModified(now - 2L * 60L * 60L * 1000L)
        }
        val recent = File(folder, "current.jpg.pending").apply {
            writeText("partial image")
            setLastModified(now)
        }
        assertEquals(listOf(committed), store.list(now))
        store.cleanup(now)
        assertFalse(stale.exists())
        assertTrue(recent.exists())
        assertEquals(listOf(committed), store.list(now))
    }

    @Test fun cleanupRecoversOrphanedImagesWithoutDeletingUnknownDirectories() {
        val folder = temporary.newFolder()
        val store = SnapshotDiskStore(folder)
        val orphan = fake(folder, now - 1000L, 'a')
        File(folder, "${orphan.id}.meta").delete()
        store.imageFile(orphan.id).setLastModified(now - 7200000L)
        store.imageFile(orphan.id, true).setLastModified(now - 7200000L)
        val unexpectedDirectory = File(folder, "unexpected").apply { mkdirs() }
        File(unexpectedDirectory, "keep.txt").writeText("not a snapshot")
        store.cleanup(now)
        assertFalse(store.imageFile(orphan.id).exists())
        assertFalse(store.imageFile(orphan.id, true).exists())
        assertTrue(File(unexpectedDirectory, "keep.txt").exists())
    }

    @Test fun malformedMetadataAndTraversalIdentifiersCannotExposeOtherFiles() {
        val folder = temporary.newFolder()
        val store = SnapshotDiskStore(folder)
        File(folder, "invalid.meta").writeText("id=../../outside\nversion=1")
        File(folder, "oversized.meta").writeText("x".repeat(5000))
        assertTrue(store.list(now).isEmpty())
        assertNull(store.find("../../outside", now))
        assertThrows(IllegalArgumentException::class.java) { store.imageFile("../secret") }
        assertThrows(IllegalArgumentException::class.java) { store.delete("../secret") }
        store.cleanup(now)
        assertFalse(File(folder, "invalid.meta").exists())
        assertFalse(File(folder, "oversized.meta").exists())
    }

    @Test fun metadataMustAgreeWithItsFilenameAndTimestamp() {
        val folder = temporary.newFolder()
        val store = SnapshotDiskStore(folder)
        val snapshot = fake(folder, now - 1000L, 'a')
        val meta = File(folder, "${snapshot.id}.meta")
        val properties = Properties().apply { meta.inputStream().use(::load) }
        properties.setProperty("capturedAt", now.toString())
        meta.outputStream().use { properties.store(it, null) }
        assertTrue(store.list(now).isEmpty())
        assertNull(store.find(snapshot.id, now))
    }

    @Test fun deleteRemovesOnlyTheRequestedSnapshot() {
        val folder = temporary.newFolder()
        val store = SnapshotDiskStore(folder)
        val first = fake(folder, now - 1000L, 'a')
        val second = fake(folder, now, 'b')
        store.delete(first.id)
        assertEquals(listOf(second), store.list(now))
        assertFalse(store.imageFile(first.id).exists())
        assertFalse(store.imageFile(first.id, true).exists())
        assertFalse(File(folder, "${first.id}.meta").exists())
        store.delete(first.id) // Deleting an already removed item is harmless.
    }

    @Test fun clearHistoryRemovesImagesAndMetadataButNeverRecurses() {
        val folder = temporary.newFolder()
        val store = SnapshotDiskStore(folder)
        fake(folder, now, 'a')
        File(folder, "partial.pending").writeText("partial")
        val directory = File(folder, "unknown").apply { mkdirs() }
        File(directory, "leave-alone.txt").writeText("preserve")
        store.deleteAll()
        assertTrue(store.list(now).isEmpty())
        assertEquals(listOf("unknown"), folder.listFiles()!!.map { it.name })
        assertTrue(File(directory, "leave-alone.txt").exists())
    }

    private fun fake(folder: File, time: Long, suffix: Char): Snapshot {
        val snapshot = Snapshot("${time}_${suffix.toString().repeat(32)}", time, 1080, 2400, 10L)
        File(folder, "${snapshot.id}.jpg").writeBytes(ByteArray(8))
        File(folder, "${snapshot.id}.thumb.jpg").writeBytes(ByteArray(2))
        val values = Properties().apply {
            setProperty("version", "1")
            setProperty("id", snapshot.id)
            setProperty("capturedAt", time.toString())
            setProperty("width", "1080")
            setProperty("height", "2400")
            setProperty("sizeBytes", "10")
        }
        File(folder, "${snapshot.id}.meta").outputStream().use { values.store(it, null) }
        return snapshot
    }
}

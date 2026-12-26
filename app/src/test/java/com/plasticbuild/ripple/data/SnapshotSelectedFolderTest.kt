package com.plasticbuild.ripple.data

import android.graphics.Bitmap
import kotlinx.coroutines.runBlocking
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class SnapshotSelectedFolderTest {
    @get:Rule val temporary = TemporaryFolder()
    private val now get() = System.currentTimeMillis()
    private fun bitmap() = Bitmap.createBitmap(120, 200, Bitmap.Config.ARGB_8888)

    private class Documents(override val identity: String = "memory:gallery") : SnapshotDocuments {
        val bytes = linkedMapOf<String, ByteArray>()
        val created = mutableListOf<String>()
        var corrupt = false
        var corruptAnalysis = false
        var unavailable = false
        private fun check() { if (unavailable) throw SnapshotLocationException("Folder permission revoked") }
        var listCalls = 0
        override fun list(): List<SnapshotDocument> { check(); listCalls++; return bytes.map { SnapshotDocument(it.key, it.key, it.value.size.toLong(), System.currentTimeMillis(), false) } }
        override fun create(name: String, mime: String): SnapshotDocument {
            check(); if (name.endsWith(".jpg")) assertTrue(".nomedia must predate every JPEG", bytes.containsKey(".nomedia"))
            if (bytes.containsKey(name)) throw IOException("duplicate")
            bytes[name] = byteArrayOf(); created += name
            return SnapshotDocument(name, name, 0, System.currentTimeMillis(), false)
        }
        override fun read(file: SnapshotDocument): InputStream { check(); return ByteArrayInputStream(bytes[file.key] ?: throw IOException("missing")) }
        override fun write(file: SnapshotDocument): OutputStream {
            check()
            return object : ByteArrayOutputStream() { override fun close() {
                super.close(); val value = toByteArray()
                if (corrupt && file.name.endsWith(".jpg") && value.isNotEmpty()) value[0] = (value[0].toInt() xor 1).toByte()
                if (corruptAnalysis && file.name.contains(".analysis.") && value.isNotEmpty()) value[0] = (value[0].toInt() xor 1).toByte()
                bytes[file.key] = value
            } }
        }
        override fun delete(file: SnapshotDocument) { check(); bytes.remove(file.key) }
    }

    private fun analysis(snapshot: Snapshot, time: Long = now, text: String = "Türkçe") = JSONObject()
        .put("version", 1).put("snapshotId", snapshot.id).put("capturedAt", snapshot.capturedAt)
        .put("width", snapshot.width).put("height", snapshot.height).put("completedAt", time)
        .put("text", text).toString().toByteArray(Charsets.UTF_8)

    @Test fun progressUsesOneFolderListingAndRechecksStateBeforeReading() = runBlocking {
        val docs = Documents()
        val selected = SafSnapshotBackend(docs, temporary.newFolder())
        val image = bitmap()
        try {
            val items = List(8) { requireNotNull(selected.save(image, now)) }
            val contents = items.map { analysis(it) }
            items.forEachIndexed { i, snapshot -> selected.writeAnalysis(snapshot, contents[i]) }
            docs.listCalls = 0
            val rows = SnapshotStore.readAnalysisBatch(selected, items, now)
            assertEquals(1, docs.listCalls)
            contents.forEachIndexed { i, bytes -> assertArrayEquals(bytes, rows[i]) }
            selected.writeLibraryState(items[0].copy(deletedAt = now, libraryRevision = 1))
            selected.setPinned(items[1].id, true)
            val pinned = requireNotNull(selected.find(items[1].id, now))
            val after = SnapshotStore.readAnalysisBatch(selected,
                listOf(items[0], items[1], items[2].copy(width = 99), items[3]), now)
            assertNull(after[0])
            assertNull(after[1])
            assertNull(after[2])
            assertArrayEquals(contents[3], after[3])
            val expired = SnapshotStore.readAnalysisBatch(selected, listOf(items[3], pinned), now + 365L * 86_400_000)
            assertNull(expired[0])
            assertArrayEquals(contents[1], expired[1])
            docs.unavailable = true
            assertThrows(SnapshotLocationException::class.java) {
                runBlocking { SnapshotStore.readAnalysisBatch(selected, items, now) }
            }
            Unit
        } finally { image.recycle() }
    }

    @Test fun pinMovesToSelectedFolderAndBackAndPreventsExpiry() {
        val original = SnapshotDiskStore(temporary.newFolder()); val image = bitmap()
        try {
            val snapshot = requireNotNull(original.save(image, now)); original.setPinned(snapshot.id, true)
            val pinned = requireNotNull(original.find(snapshot.id, now)); assertTrue(pinned.pinned)
            val documents = Documents(); val selected = SafSnapshotBackend(documents, temporary.newFolder())
            copySnapshotHistory(original, selected, listOf(pinned))
            val later = now + 365L * 86_400_000
            selected.cleanup(later); assertEquals(pinned, selected.find(pinned.id, later))
            val destination = SnapshotDiskStore(temporary.newFolder())
            copySnapshotHistory(selected, destination, listOf(pinned))
            destination.cleanup(later); assertEquals(pinned, destination.find(pinned.id, later))
            selected.setPinned(pinned.id, false); selected.cleanup(later)
            assertNull(selected.find(pinned.id, later)); assertFalse(documents.bytes.keys.any(SnapshotMetadata::ownedFile))
        } finally { image.recycle() }
    }

    @Test fun sharedStorePinChangesDoNotRewriteOriginalFilesOrTouchUnknownSiblings() {
        val documents = Documents(); val selected = SafSnapshotBackend(documents, temporary.newFolder()); val image = bitmap()
        try {
            val snapshot = requireNotNull(selected.save(image, now))
            val before = documents.bytes.mapValues { it.value.copyOf() }
            documents.bytes["user-note.txt"] = "keep".toByteArray()
            selected.setPinned(snapshot.id, true)
            assertTrue(selected.find(snapshot.id, now)!!.pinned)
            before.forEach { (name, content) -> assertArrayEquals(content, documents.bytes[name]) }
            selected.delete(snapshot.id)
            assertArrayEquals("keep".toByteArray(), documents.bytes["user-note.txt"])
            assertFalse(documents.bytes.containsKey("${snapshot.id}.pin"))
        } finally { image.recycle() }
    }

    @Test fun analysisMovesToHiddenFolderAndBackWithThePhoto() {
        val source = SnapshotDiskStore(temporary.newFolder()); val image = bitmap()
        try {
            val snapshot = requireNotNull(source.save(image, now)); val cache = analysis(snapshot)
            source.writeAnalysis(snapshot, cache)
            val documents = Documents(); val selected = SafSnapshotBackend(documents, temporary.newFolder())
            copySnapshotHistory(source, selected, listOf(snapshot))
            assertArrayEquals(cache, selected.readAnalysis(snapshot))
            val destination = SnapshotDiskStore(temporary.newFolder())
            copySnapshotHistory(selected, destination, listOf(snapshot))
            assertArrayEquals(cache, destination.readAnalysis(snapshot))
            selected.delete(snapshot.id)
            assertFalse(documents.bytes.keys.any { SnapshotAnalysisCache.snapshotId(it) == snapshot.id })
            assertArrayEquals(cache, source.readAnalysis(snapshot))
        } finally { image.recycle() }
    }

    @Test fun failedHiddenFolderAnalysisUpdatePreservesPreviousResult() {
        val documents = Documents(); val store = SafSnapshotBackend(documents, temporary.newFolder()); val image = bitmap()
        try {
            val snapshot = requireNotNull(store.save(image, now)); val old = analysis(snapshot)
            store.writeAnalysis(snapshot, old); documents.corruptAnalysis = true
            assertThrows(IOException::class.java) { store.writeAnalysis(snapshot, analysis(snapshot, now + 10, "New")) }
            assertArrayEquals(old, store.readAnalysis(snapshot))
            assertEquals(snapshot, store.find(snapshot.id, now))
            assertEquals(1, documents.bytes.keys.count { SnapshotAnalysisCache.snapshotId(it) == snapshot.id })
        } finally { image.recycle() }
    }

    @Test fun savesActualHiddenFolderDataAndClearsOnlyTemporaryEncodingCopy() {
        val documents = Documents()
        val stage = temporary.newFolder()
        val folder = SafSnapshotBackend(documents, stage)
        val source = bitmap()
        try {
            val snapshot = requireNotNull(folder.save(source, now))
            assertEquals(listOf(snapshot), folder.list(now))
            assertTrue(documents.bytes.containsKey(".nomedia"))
            assertTrue(documents.bytes.containsKey("${snapshot.id}.jpg"))
            assertFalse(source.isRecycled)
            assertTrue(stage.listFiles()!!.isEmpty())
        } finally { source.recycle() }
    }

    @Test fun movingPreservesOriginalPixelsMetadataAndTimestampBeforeSourceDeletion() {
        val source = SnapshotDiskStore(temporary.newFolder())
        val bitmap = bitmap()
        try {
            val saved = requireNotNull(source.save(bitmap, now - 1000L))
            val target = SafSnapshotBackend(Documents(), temporary.newFolder())
            copySnapshotHistory(source, target, listOf(saved))
            assertEquals(saved, target.find(saved.id, now))
            assertArrayEquals(source.openImage(saved.id).use { it.readBytes() }, target.openImage(saved.id).use { it.readBytes() })
            assertEquals(listOf(saved), source.list(now))
        } finally { bitmap.recycle() }
    }

    @Test fun corruptCopyFailsWithoutLosingTheOriginalOrExposingPartialCapture() {
        val source = SnapshotDiskStore(temporary.newFolder())
        val bitmap = bitmap()
        try {
            val saved = requireNotNull(source.save(bitmap, now))
            val documents = Documents()
            val target = SafSnapshotBackend(documents, temporary.newFolder())
            documents.corrupt = true
            assertThrows(IOException::class.java) { copySnapshotHistory(source, target, listOf(saved)) }
            assertEquals(listOf(saved), source.list(now))
            assertTrue(target.list(now).isEmpty())
            assertFalse(documents.bytes.keys.any(SnapshotMetadata::ownedFile))
            documents.corrupt = false
            copySnapshotHistory(source, target, listOf(saved))
            assertEquals(listOf(saved), target.list(now))
        } finally { bitmap.recycle() }
    }

    @Test fun aliasOfSameFolderIsNotCopiedOrDeleted() {
        val documents = Documents()
        val first = SafSnapshotBackend(documents, temporary.newFolder())
        val second = SafSnapshotBackend(documents, temporary.newFolder())
        val bitmap = bitmap()
        try {
            val saved = requireNotNull(first.save(bitmap, now))
            val before = documents.created.size
            copySnapshotHistory(first, second, listOf(saved))
            assertEquals(before, documents.created.size)
            assertEquals(listOf(saved), first.list(now))
        } finally { bitmap.recycle() }
    }

    @Test fun copiedSnapshotExpiresByOriginalCaptureTimeAndDeletionPreservesUnknownFiles() {
        val documents = Documents()
        val target = SafSnapshotBackend(documents, temporary.newFolder())
        val source = SnapshotDiskStore(temporary.newFolder())
        val bitmap = bitmap()
        try {
            val saved = requireNotNull(source.save(bitmap, now - SnapshotDiskStore.RETENTION_MS - 1))
            target.importSnapshot(saved, { source.openImage(saved.id) }, { source.openImage(saved.id, true) })
            documents.bytes["user-notes.txt"] = "keep".toByteArray()
            target.cleanup(now)
            assertTrue(target.list(now).isEmpty())
            target.deleteAll()
            assertEquals("keep", documents.bytes["user-notes.txt"]!!.toString(Charsets.UTF_8))
            assertTrue(documents.bytes.containsKey(".nomedia"))
        } finally { bitmap.recycle() }
    }

    @Test fun revokedPermissionFailsRatherThanPretendingTheFolderIsEmpty() {
        val documents = Documents()
        val target = SafSnapshotBackend(documents, temporary.newFolder())
        documents.unavailable = true
        assertThrows(SnapshotLocationException::class.java) { target.list(now) }
        assertThrows(SnapshotLocationException::class.java) { target.deleteAll() }
    }

    @Test fun hiddenFolderHonorsCustomAndIndefiniteRetention() {
        val documents = Documents()
        val stage = temporary.newFolder()
        val folder = SafSnapshotBackend(documents, stage, retentionDays = 0)
        val bitmap = bitmap()
        try {
            val capturedAt = now - 45L * 86400000L
            val saved = requireNotNull(folder.save(bitmap, capturedAt))
            folder.cleanup(now + 365L * 86400000L)
            assertEquals(saved, folder.find(saved.id, now))
            assertEquals(listOf(saved), folder.list(now))
            val longer = SafSnapshotBackend(documents, stage, retentionDays = 60)
            longer.cleanup(now)
            assertEquals(listOf(saved), longer.list(now))
            SafSnapshotBackend(documents, stage, retentionDays = 14).cleanup(now)
            assertTrue(folder.list(now).isEmpty())
            assertFalse(documents.bytes.containsKey("${saved.id}.jpg"))
        } finally { bitmap.recycle() }
    }

    @Test fun unrelatedExistingHiddenFolderIsNotClaimedOrModified() {
        val documents = Documents().apply { bytes["personal.jpg"] = byteArrayOf(1, 2, 3) }
        assertThrows(SnapshotLocationException::class.java) { SafSnapshotBackend(documents, temporary.newFolder()) }
        assertEquals(listOf("personal.jpg"), documents.bytes.keys.toList())
        assertTrue(documents.created.isEmpty())
    }

    @Test fun interruptedMoveBackRollsBackOnlyJournaledNewDestinationEntries() {
        val app = RuntimeEnvironment.getApplication()
        val privateFolder = SnapshotDiskStore(File(app.noBackupFilesDir, "snapshots"))
        val bitmap = bitmap()
        try {
            val created = requireNotNull(privateFolder.save(bitmap, now))
            val previous = requireNotNull(privateFolder.save(bitmap, now))
            val prefs = app.getSharedPreferences("snapshot_location", 0)
            prefs.edit().putString("location", "content://unavailable/tree/source").putString("identity", "source")
                .putString("move_phase", "copying").putString("move_to", "private")
                .putString("move_to_id", privateFolder.identity).putStringSet("move_created", setOf(created.id)).commit()
            assertNull(SnapshotLocations.recover(app))
            assertEquals(listOf(previous), privateFolder.list(now))
            assertFalse(SnapshotLocations.pending(app))
            assertTrue(SnapshotLocations.external(app))
        } finally { bitmap.recycle() }
    }

    @Test fun cleanupJournalCannotDeleteTheActiveFolderThroughAnAlias() {
        val app = RuntimeEnvironment.getApplication()
        val source = SnapshotDiskStore(File(app.noBackupFilesDir, "snapshots"))
        val bitmap = bitmap()
        try {
            val saved = requireNotNull(source.save(bitmap, now))
            app.getSharedPreferences("snapshot_location", 0).edit().putString("location", "private")
                .putString("identity", source.identity).putString("move_phase", "cleanup")
                .putString("move_from", "private").putString("move_from_id", source.identity).putStringSet("move_ids", setOf(saved.id)).commit()
            assertNotNull(SnapshotLocations.recover(app))
            assertEquals(listOf(saved), source.list(now))
            assertTrue(SnapshotLocations.pending(app))
        } finally { bitmap.recycle() }
    }

    @Test fun inaccessibleOldFolderKeepsCleanupJournalAndSelectedLocation() {
        val app = RuntimeEnvironment.getApplication()
        app.getSharedPreferences("snapshot_location", 0).edit().putString("location", "private")
            .putString("move_phase", "cleanup").putString("move_from", "content://com.android.externalstorage.documents/tree/missing")
            .putString("move_from_id", "missing").putStringSet("move_ids", emptySet()).commit()
        assertNotNull(SnapshotLocations.recover(app))
        assertTrue(SnapshotLocations.pending(app))
        assertFalse(SnapshotLocations.external(app))
    }

    @Test fun disconnectedFolderDoesNotPreventExpiredPrivateShareCacheCleanup() = runBlocking {
        val app = RuntimeEnvironment.getApplication()
        val cache = File(app.cacheDir, "snapshot-share").apply { mkdirs() }
        val expired = File(cache, "old.jpg").apply { writeBytes(byteArrayOf(1)); setLastModified(now - 2L * 24L * 60L * 60L * 1000L) }
        val current = File(cache, "current.jpg").apply { writeBytes(byteArrayOf(2)) }
        val staging = File(app.cacheDir, "snapshot-encoding").apply { mkdirs() }
        File(staging, "interrupted.pending").writeText("temporary")
        app.getSharedPreferences("snapshot_location", 0).edit().putString("location", "content://com.android.externalstorage.documents/tree/missing").commit()
        try { SnapshotStore.cleanup(app); fail("Disconnected storage must remain an explicit failure") } catch (_: SnapshotLocationException) { }
        assertFalse(expired.exists())
        assertTrue(current.exists())
        assertTrue(staging.listFiles()!!.isEmpty())
    }
}

package com.plasticbuild.ripple.data

import android.graphics.Bitmap
import com.plasticbuild.ripple.SnapshotAnalysis
import com.plasticbuild.ripple.SnapshotAnalysisBlock
import com.plasticbuild.ripple.SnapshotProgressReader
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
import java.io.File
import java.io.IOException

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class SnapshotAnalysisCacheTest {
    @get:Rule val temporary = TemporaryFolder()
    private val now get() = System.currentTimeMillis()
    private fun capture(store: SnapshotDiskStore): Snapshot {
        val bitmap = Bitmap.createBitmap(100, 160, Bitmap.Config.ARGB_8888)
        return try { requireNotNull(store.save(bitmap, now)) } finally { bitmap.recycle() }
    }
    private fun json(snapshot: Snapshot, time: Long = now, text: String = "Türkçe 中文") = JSONObject()
        .put("version", 1).put("snapshotId", snapshot.id).put("capturedAt", snapshot.capturedAt)
        .put("width", snapshot.width).put("height", snapshot.height).put("completedAt", time)
        .put("text", text).toString().toByteArray(Charsets.UTF_8)

    @Test fun statusParsingDiscardsContentsAndSkipsMalformedRows() {
        val reader = SnapshotProgressReader()
        assertNull(reader.progressStatus("{}".toByteArray()))
        val status = SnapshotAnalysis("photo", 1, 100, 100, 2, ocrStatus = "complete")
        val original = status.copy(description = "private photo", notes = listOf("private note"),
            blocks = listOf(SnapshotAnalysisBlock("private text", 0, 0, 10, 20, "private translation", "en")))
        assertEquals(status, reader.progressStatus(original.json().toByteArray()))
    }

    @Test fun localProgressBatchesRejectExpiredTrashedAndTamperedRows() = runBlocking {
        val directory = temporary.newFolder()
        val store = SnapshotDiskStore(directory)
        val items = List(3) { capture(store) }
        val contents = items.map { json(it) }
        items.forEachIndexed { i, snapshot -> store.writeAnalysis(snapshot, contents[i]) }
        store.writeLibraryState(items[0].copy(deletedAt = now, libraryRevision = 1))
        File(directory, SnapshotAnalysisCache.name(items[1].id, contents[1])).writeBytes(json(items[1], text = "edited"))
        val rows = SnapshotStore.readAnalysisBatch(store, items, now)
        assertNull(rows[0])
        assertNull(rows[1])
        assertArrayEquals(contents[2], rows[2])
        assertNull(SnapshotStore.readAnalysisBatch(store, items, now + 365L * 86_400_000)[2])
        assertThrows(IllegalArgumentException::class.java) {
            runBlocking { SnapshotStore.readAnalysisBatch(store, List(9) { items[2] }, now) }
        }
        Unit
    }

    @Test fun newerResultReplacesOnlyAnalysisAndRejectsStaleCompletion() {
        val directory = temporary.newFolder(); val store = SnapshotDiskStore(directory); val snapshot = capture(store)
        val image = store.openImage(snapshot.id).use { it.readBytes() }
        val first = json(snapshot, now); val second = json(snapshot, now + 10, "English translation")
        store.writeAnalysis(snapshot, first); store.writeAnalysis(snapshot, second); store.writeAnalysis(snapshot, first)
        assertArrayEquals(second, store.readAnalysis(snapshot))
        assertArrayEquals(image, store.openImage(snapshot.id).use { it.readBytes() })
        assertEquals(1, directory.listFiles()!!.count { SnapshotAnalysisCache.snapshotId(it.name) == snapshot.id })
    }

    @Test fun malformedOrMismatchedCacheCannotReplaceGoodResult() {
        val directory = temporary.newFolder(); val store = SnapshotDiskStore(directory); val snapshot = capture(store)
        val good = json(snapshot); store.writeAnalysis(snapshot, good)
        val wrong = JSONObject(good.toString(Charsets.UTF_8)).put("width", 9).toString().toByteArray()
        assertThrows(IOException::class.java) { store.writeAnalysis(snapshot, wrong) }
        assertThrows(IOException::class.java) { store.writeAnalysis(snapshot, ByteArray(SnapshotAnalysisCache.MAX_BYTES + 1)) }
        val truncated = json(snapshot, now + 10).copyOf(20)
        File(directory, SnapshotAnalysisCache.name(snapshot.id, truncated)).writeBytes(truncated)
        assertArrayEquals(good, store.readAnalysis(snapshot))
    }

    @Test fun fullGalleryKeepsPreviousCacheAndOriginal() {
        val directory = temporary.newFolder(); val store = SnapshotDiskStore(directory); val snapshot = capture(store)
        val good = json(snapshot); store.writeAnalysis(snapshot, good)
        val used = directory.listFiles()!!.sumOf { it.length() }
        val limited = SnapshotDiskStore(directory, maxBytes = used)
        assertThrows(GalleryFullException::class.java) { limited.writeAnalysis(snapshot, json(snapshot, now + 10, "New")) }
        assertArrayEquals(good, limited.readAnalysis(snapshot)); assertEquals(snapshot, limited.find(snapshot.id, now))
    }

    @Test fun deletingOrExpiringPhotoAlsoRemovesItsAnalysis() {
        val directory = temporary.newFolder(); val store = SnapshotDiskStore(directory); val first = capture(store)
        store.writeAnalysis(first, json(first)); store.delete(first.id)
        assertNull(store.readAnalysis(first)); assertThrows(IOException::class.java) { store.writeAnalysis(first, json(first)) }
        val second = capture(store); store.writeAnalysis(second, json(second))
        store.cleanup(now + SnapshotDiskStore.RETENTION_MS + 10)
        assertTrue(directory.listFiles()!!.isEmpty())
    }

    @Test fun publicSaveCannotRecreateDeletedSnapshot() = runBlocking {
        val context = RuntimeEnvironment.getApplication()
        context.getSharedPreferences("snapshot_location", 0).edit().clear().commit()
        val store = SnapshotDiskStore(File(context.noBackupFilesDir, "snapshots")); store.deleteAll()
        val snapshot = capture(store)
        SnapshotStore.saveAnalysis(context, snapshot.id, json(snapshot).toString(Charsets.UTF_8))
        assertNotNull(SnapshotStore.loadAnalysis(context, snapshot.id))
        SnapshotStore.delete(context, snapshot.id).join()
        try { SnapshotStore.saveAnalysis(context, snapshot.id, json(snapshot).toString(Charsets.UTF_8)); fail("Deleted capture was restored") }
        catch (_: IOException) { }
        assertNull(SnapshotStore.loadAnalysis(context, snapshot.id))
    }
}

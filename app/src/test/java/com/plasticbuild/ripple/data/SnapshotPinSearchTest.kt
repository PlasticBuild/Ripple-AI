package com.plasticbuild.ripple.data

import android.graphics.Bitmap
import kotlinx.coroutines.runBlocking
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import java.io.File

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class SnapshotPinSearchTest {
    @get:Rule val temporary = TemporaryFolder()
    private val app get() = RuntimeEnvironment.getApplication()
    private val now get() = System.currentTimeMillis()
    @Before fun reset() {
        app.getSharedPreferences("circle_custom", 0).edit().clear().commit()
        app.getSharedPreferences("snapshot_location", 0).edit().clear().commit()
        SnapshotDiskStore(File(app.noBackupFilesDir, "snapshots")).deleteAll()
    }
    private fun save(store: SnapshotDiskStore, captured: Long = now): Snapshot {
        val bitmap = Bitmap.createBitmap(60, 100, Bitmap.Config.ARGB_8888)
        return try { requireNotNull(store.save(bitmap, captured)) } finally { bitmap.recycle() }
    }
    private fun analysis(snapshot: Snapshot, text: String, translated: String? = null, description: String? = null) = JSONObject()
        .put("version", 1).put("snapshotId", snapshot.id).put("capturedAt", snapshot.capturedAt)
        .put("width", snapshot.width).put("height", snapshot.height).put("completedAt", now)
        .put("description", description ?: JSONObject.NULL).put("blocks", JSONArray().put(JSONObject()
            .put("text", text).put("translatedText", translated ?: JSONObject.NULL).put("sourceLanguage", "tr")))
        .toString().toByteArray(Charsets.UTF_8)

    @Test fun legacyCaptureDefaultsUnpinnedAndPinSurvivesStoreRecreation() {
        val folder = temporary.newFolder(); val store = SnapshotDiskStore(folder); val snapshot = save(store)
        assertFalse(store.find(snapshot.id, now)!!.pinned)
        val metadataBefore = File(folder, "${snapshot.id}.meta").readBytes()
        store.setPinned(snapshot.id, true)
        assertTrue(SnapshotDiskStore(folder).find(snapshot.id, now)!!.pinned)
        assertArrayEquals("Pinning must not rewrite capture metadata", metadataBefore, File(folder, "${snapshot.id}.meta").readBytes())
        store.setPinned(snapshot.id, false)
        assertFalse(store.find(snapshot.id, now)!!.pinned)
    }

    @Test fun pinnedPhotoAndAnalysisNeverExpireButUnpinReappliesRetention() {
        val folder = temporary.newFolder(); val store = SnapshotDiskStore(folder); val snapshot = save(store)
        store.writeAnalysis(snapshot, analysis(snapshot, "remember me")); store.setPinned(snapshot.id, true)
        val later = now + 365L * 86_400_000
        store.cleanup(later)
        assertTrue(store.find(snapshot.id, later)!!.pinned)
        assertNotNull(store.readAnalysis(snapshot))
        store.setPinned(snapshot.id, false); store.cleanup(later)
        assertNull(store.find(snapshot.id, later)); assertTrue(folder.listFiles()!!.isEmpty())
    }

    @Test fun pinnedCapturesSortFirstAndExplicitDeleteRemovesTheirMarker() {
        val folder = temporary.newFolder(); val store = SnapshotDiskStore(folder)
        val older = save(store, now - 1000); val newer = save(store)
        store.setPinned(older.id, true)
        assertEquals(listOf(older.id, newer.id), store.list(now).map { it.id })
        store.delete(older.id)
        assertEquals(listOf(newer), store.list(now)); assertFalse(File(folder, "${older.id}.pin").exists())
    }

    @Test fun clearingUnpinnedKeepsPinnedPhotoAndCache() = runBlocking {
        val store = SnapshotDiskStore(File(app.noBackupFilesDir, "snapshots"))
        val keep = save(store, now - 1000); val remove = save(store)
        store.writeAnalysis(keep, analysis(keep, "keep")); store.setPinned(keep.id, true)
        SnapshotStore.clearUnpinned(app).join()
        assertEquals(listOf(keep.id), SnapshotStore.entries.value.map { it.id })
        assertTrue(SnapshotStore.entries.value.single().pinned)
        assertNotNull(SnapshotStore.loadAnalysis(app, keep.id)); assertNull(store.find(remove.id, now))
    }

    @Test fun searchesOriginalTranslationDescriptionAndLanguageWithoutDecodingPhotos() = runBlocking {
        val store = SnapshotDiskStore(File(app.noBackupFilesDir, "snapshots"))
        val a = save(store, now - 1000); val b = save(store)
        store.writeAnalysis(a, analysis(a, "Sakalı test etmek 中文", "Testing the beard", "A woodland hiking trail"))
        store.writeAnalysis(b, analysis(b, "A different captured screen", "A translation", "A mountain"))
        store.setPinned(a.id, true)
        assertEquals(listOf(a.id), SnapshotStore.search(app, "sakalı 中文").map { it.id })
        assertEquals(listOf(a.id), SnapshotStore.search(app, "TESTING beard").map { it.id })
        assertEquals(listOf(a.id), SnapshotStore.search(app, "hiking trail").map { it.id })
        assertEquals(listOf(a.id, b.id), SnapshotStore.search(app, "Turkish").map { it.id })
        assertTrue(SnapshotStore.search(app, "beard mountain").isEmpty())
    }

    @Test fun missingAnalysisIsSkippedAndNullFieldsAreNotSearchTerms() = runBlocking {
        val store = SnapshotDiskStore(File(app.noBackupFilesDir, "snapshots"))
        val a = save(store); val missing = save(store, now - 1000)
        store.writeAnalysis(a, analysis(a, "hello"))
        assertTrue(SnapshotStore.search(app, "null").isEmpty())
        assertEquals(listOf(a.id), SnapshotStore.search(app, "hello").map { it.id })
        assertEquals(setOf(a.id, missing.id), SnapshotStore.search(app, "  ").map { it.id }.toSet())
    }
}

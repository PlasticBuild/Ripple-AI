package com.plasticbuild.ripple.data

import android.graphics.Bitmap
import kotlinx.coroutines.runBlocking
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import java.io.File

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class SnapshotBulkActionsTest {
    private val app get() = RuntimeEnvironment.getApplication()
    private val folder get() = File(app.noBackupFilesDir, "snapshots")
    private val store get() = SnapshotDiskStore(folder)
    private val now get() = System.currentTimeMillis()
    @Before fun reset() {
        app.getSharedPreferences("circle_custom", 0).edit().clear().commit()
        app.getSharedPreferences("snapshot_location", 0).edit().clear().commit()
        store.deleteAll()
    }
    private fun save(offset: Long = 0L): Snapshot {
        val bitmap = Bitmap.createBitmap(40, 60, Bitmap.Config.ARGB_8888)
        return try { requireNotNull(store.save(bitmap, now + offset)) } finally { bitmap.recycle() }
    }
    private fun analysis(snapshot: Snapshot) = JSONObject().put("version", 1).put("snapshotId", snapshot.id)
        .put("capturedAt", snapshot.capturedAt).put("width", snapshot.width).put("height", snapshot.height)
        .put("completedAt", now).put("description", "Synthetic test")
        .put("blocks", JSONArray()).toString().toByteArray(Charsets.UTF_8)

    @Test fun defaultBulkDeleteProtectsPinnedAndUnselectedPhotos() = runBlocking {
        val keepPinned = save(-2000); val remove = save(-1000); val unselected = save()
        store.writeAnalysis(keepPinned, analysis(keepPinned)); store.setPinned(keepPinned.id, true)
        store.writeAnalysis(remove, analysis(remove))
        SnapshotStore.deleteSelected(app, listOf(keepPinned.id, remove.id)).join()
        assertEquals(setOf(keepPinned.id, unselected.id), SnapshotStore.entries.value.map { it.id }.toSet())
        assertTrue(store.find(keepPinned.id, now)!!.pinned)
        assertNotNull(store.readAnalysis(keepPinned))
        assertNull(store.find(remove.id, now))
        assertNotNull(store.readAnalysis(remove))
        assertEquals(listOf(remove.id), store.listDeleted(now).map { it.id })
    }

    @Test fun explicitlyConfirmedSelectedPinsCanBeDeletedWithTheirAnalysisAndShareCopies() = runBlocking {
        val selected = save(-1000); val untouched = save()
        store.writeAnalysis(selected, analysis(selected)); store.setPinned(selected.id, true)
        val shared = File(app.cacheDir, "snapshot-share").apply { mkdirs() }
        File(shared, "${selected.id}.jpg").writeText("Synthetic share copy")
        SnapshotStore.deleteSelected(app, listOf(selected.id), includePinned = true).join()
        assertEquals(listOf(untouched.id), SnapshotStore.entries.value.map { it.id })
        assertTrue(store.hasFiles(selected.id))
        assertEquals(selected.id, store.listDeleted(now).single().id)
        assertFalse(File(shared, "${selected.id}.jpg").exists())
    }

    @Test fun duplicateOrStaleSelectionsNeverDeleteOtherCaptures() = runBlocking {
        val selected = save(-1000); val untouched = save()
        SnapshotStore.deleteSelected(app, listOf(selected.id, selected.id, "../unrelated", "missing")).join()
        assertEquals(listOf(untouched.id), SnapshotStore.entries.value.map { it.id })
        SnapshotStore.deleteSelected(app, emptyList()).join()
        assertEquals(listOf(untouched.id), SnapshotStore.entries.value.map { it.id })
    }

    @Test fun bulkPinAndUnpinApplyRetentionOnlyToExplicitTargets() = runBlocking {
        val old = save(-40L * 86_400_000L); val current = save()
        store.setPinned(old.id, true)
        SnapshotStore.setPinnedBatch(app, listOf(old.id, current.id), true).join()
        assertEquals(setOf(old.id, current.id), SnapshotStore.entries.value.map { it.id }.toSet())
        assertTrue(SnapshotStore.entries.value.all { it.pinned })
        SnapshotStore.setPinnedBatch(app, listOf(old.id), false).join()
        assertNull(store.find(old.id, now))
        assertTrue(store.find(current.id, now)!!.pinned)
    }

    @Test fun staleBulkPinSelectionDoesNotPartiallyChangeExistingPins() = runBlocking {
        val valid = save()
        SnapshotStore.setPinnedBatch(app, listOf(valid.id, "missing"), true).join()
        assertFalse(store.find(valid.id, now)!!.pinned)
        assertNotNull(SnapshotStore.status.value)
    }

    @Test fun clearUnpinnedNeverDeletesPinsEvenWhenSelectionContainsThem() = runBlocking {
        val keep = save(-1000); val remove = save()
        store.setPinned(keep.id, true)
        SnapshotStore.clearUnpinned(app).join()
        assertEquals(listOf(keep.id), SnapshotStore.entries.value.map { it.id })
        assertTrue(store.hasFiles(keep.id)); assertTrue(store.hasFiles(remove.id))
        assertEquals(remove.id, store.listDeleted(now).single().id)
    }
}

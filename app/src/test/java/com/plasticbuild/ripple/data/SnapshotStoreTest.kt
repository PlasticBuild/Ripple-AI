package com.plasticbuild.ripple.data

import android.app.job.JobScheduler
import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import androidx.core.content.FileProvider
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.*
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import org.robolectric.annotation.Implementation
import org.robolectric.annotation.Implements
import org.robolectric.shadows.ShadowLog
import org.robolectric.util.ReflectionHelpers
import java.io.File
import com.plasticbuild.ripple.PhotoUploadPrivacy

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], shadows = [SnapshotStoreTest.HostPathStrategy::class])
class SnapshotStoreTest {
    // FileProvider 1.17 checks root + '/' literally. Robolectric runs java.io.File on
    // the Windows host, so normalize separators for that one containment check only.
    // The real provider still parses the manifest, constructs the URI, and rejects
    // paths outside its declared roots. Android/emulator uses its unmodified code.
    @Implements(className = "androidx.core.content.FileProvider\$SimplePathStrategy", isInAndroidSdk = false)
    class HostPathStrategy {
        @Implementation
        fun belongsToRoot(filePath: String, rootPath: String): Boolean =
            filePath.replace('\\', '/').startsWith(rootPath.replace('\\', '/').trimEnd('/') + "/")
    }
    @get:Rule val temporary = TemporaryFolder()
    private val context: Context get() = RuntimeEnvironment.getApplication()

    @Before fun reset() = runBlocking {
        // Android's app data directory is stable; Robolectric gives each test a new
        // one. AndroidX's static root cache otherwise still points at the last test.
        val roots = ReflectionHelpers.getStaticField<MutableMap<String, Any>>(FileProvider::class.java, "sCache")
        synchronized(roots) { roots.clear() }
        SnapshotStore.setEnabled(context, true)
        context.getSharedPreferences("circle_custom", 0).edit().remove("snapshot_retention_days").commit()
        SnapshotStore.deleteAll(context).join()
    }

    @After fun clear() = runBlocking { SnapshotStore.deleteAll(context).join() }

    @Test fun savingKeepsNativeDimensionsAndNeverRecyclesBorrowedBitmap() {
        val folder = temporary.newFolder()
        val bitmap = Bitmap.createBitmap(600, 1200, Bitmap.Config.ARGB_8888)
        val store = SnapshotDiskStore(folder)
        val snapshot = requireNotNull(store.save(bitmap, System.currentTimeMillis()))
        assertEquals(600, snapshot.width)
        assertEquals(1200, snapshot.height)
        assertTrue(snapshot.sizeBytes > 0)
        assertTrue(store.imageFile(snapshot.id).length() > 0)
        assertTrue(store.imageFile(snapshot.id, true).length() > 0)
        assertFalse(bitmap.isRecycled)
        assertEquals(listOf(snapshot), store.list(System.currentTimeMillis()))
        assertFalse(folder.listFiles()!!.any { it.name.endsWith(".pending") })
        bitmap.recycle()
    }

    @Test fun aSmallCaptureThumbnailNeverRecyclesTheSharedSource() {
        val bitmap = Bitmap.createBitmap(40, 80, Bitmap.Config.ARGB_8888)
        val store = SnapshotDiskStore(temporary.newFolder())
        assertNotNull(store.save(bitmap, System.currentTimeMillis()))
        assertFalse(bitmap.isRecycled)
        bitmap.recycle()
    }

    @Test fun storageLimitFailsWithoutEvictingRecentCapturesOrLeavingPartialFiles() {
        val folder = temporary.newFolder()
        val bitmap = Bitmap.createBitmap(100, 200, Bitmap.Config.ARGB_8888)
        val normal = SnapshotDiskStore(folder)
        val existing = requireNotNull(normal.save(bitmap, System.currentTimeMillis()))
        val before = folder.listFiles()!!.sumOf { it.length() }
        // There is room to begin, but not to commit the next encoded image.
        val limited = SnapshotDiskStore(folder, before + 1L)
        assertThrows(GalleryFullException::class.java) { limited.save(bitmap, System.currentTimeMillis() + 1L) }
        assertEquals(listOf(existing), limited.list(System.currentTimeMillis()))
        assertEquals(before, folder.listFiles()!!.sumOf { it.length() })
        assertFalse(bitmap.isRecycled)
        bitmap.recycle()
    }

    @Test fun revokedSaveRollsBackEncodedFiles() {
        val folder = temporary.newFolder()
        val bitmap = Bitmap.createBitmap(100, 200, Bitmap.Config.ARGB_8888)
        var calls = 0
        val result = SnapshotDiskStore(folder).save(bitmap, System.currentTimeMillis()) { ++calls == 1 }
        assertNull(result)
        assertTrue(folder.listFiles()!!.isEmpty())
        assertFalse(bitmap.isRecycled)
        bitmap.recycle()
    }

    @Test fun historyIsPrivateExcludedFromBackupAndOnlyRecordedOncePerCapture() = runBlocking {
        val bitmap = Bitmap.createBitmap(100, 200, Bitmap.Config.ARGB_8888)
        SnapshotStore.record(context, bitmap)?.join()
        assertNull(SnapshotStore.record(context, bitmap))
        SnapshotStore.refresh(context).join()
        assertEquals(1, SnapshotStore.entries.value.size)
        val id = SnapshotStore.entries.value.single().id
        assertTrue(File(context.noBackupFilesDir, "snapshots/$id.jpg").isFile)
        assertFalse(File(context.filesDir, "snapshots/$id.jpg").exists())
        assertNotNull(SnapshotStore.loadThumbnail(context, id))
        assertNotNull(SnapshotStore.loadImage(context, id, 512))
        assertFalse(bitmap.isRecycled)
        bitmap.recycle()
    }

    @Test fun optOutPreventsCaptureSavingAndSurvivesPreferenceReload() = runBlocking {
        SnapshotStore.setEnabled(context, false)
        assertFalse(SnapshotStore.enabled(context))
        val bitmap = Bitmap.createBitmap(100, 200, Bitmap.Config.ARGB_8888)
        assertNull(SnapshotStore.record(context, bitmap))
        SnapshotStore.refresh(context).join()
        assertTrue(SnapshotStore.entries.value.isEmpty())
        assertFalse(bitmap.isRecycled)
        bitmap.recycle()
    }

    @Test fun retentionDefaultsToThirtyAndPersistsCustomOrIndefinite() = runBlocking {
        assertEquals(30, SnapshotStore.retentionDays(context))
        SnapshotStore.setRetentionDays(context, 90).join()
        assertEquals(90, SnapshotStore.retentionDays(context))
        SnapshotStore.setRetentionDays(context, 0).join()
        assertEquals(0, SnapshotStore.retentionDays(context))
        assertThrows(IllegalArgumentException::class.java) { SnapshotStore.setRetentionDays(context, -1) }
        Unit
    }

    @Test fun clearDoesNotAllowAlreadyQueuedCapturesToReappear() = runBlocking {
        val bitmap = Bitmap.createBitmap(600, 1200, Bitmap.Config.ARGB_8888)
        val capture = SnapshotStore.record(context, bitmap)
        val clear = SnapshotStore.deleteAll(context)
        capture?.join()
        clear.join()
        SnapshotStore.refresh(context).join()
        assertTrue(SnapshotStore.entries.value.isEmpty())
        assertFalse(bitmap.isRecycled)
        bitmap.recycle()
    }

    @Test fun resumedLibraryRefreshRestoresOneMaintenanceJobBeforeItFinishes() = runBlocking {
        val scheduler = context.getSystemService(JobScheduler::class.java)
        scheduler.cancel(SnapshotCleanupJob.JOB_ID)
        repeat(2) {
            SnapshotStore.refresh(context).join()
            assertEquals(1, scheduler.allPendingJobs.count { it.id == SnapshotCleanupJob.JOB_ID })
        }
    }

    @Test fun cleanupUsesOneDailyNoNetworkJob() {
        val scheduler = context.getSystemService(JobScheduler::class.java)
        SnapshotCleanupJob.ensure(context)
        SnapshotCleanupJob.ensure(context)
        val jobs = scheduler.allPendingJobs.filter { it.id == SnapshotCleanupJob.JOB_ID }
        assertEquals(1, jobs.size)
        assertEquals(24L * 60L * 60L * 1000L, jobs.single().intervalMillis)
        assertNull(jobs.single().requiredNetwork)
        assertTrue(jobs.single().isRequireBatteryNotLow)
    }

    @Test fun explicitShareStripsMetadataPreservesOriginalAndRemovesExpiredShareCopies() = runBlocking {
        val bitmap = Bitmap.createBitmap(600, 1200, Bitmap.Config.ARGB_8888)
        SnapshotStore.record(context, bitmap)?.join()
        val snapshot = SnapshotStore.entries.value.single()
        val original = File(context.noBackupFilesDir, "snapshots/${snapshot.id}.jpg")
        val encoded = original.readBytes()
        // Simulate a legacy/imported image: JPEG comments must never leave the app.
        val metadata = "Private camera GPS 40.1 -73.2 captured 2026-10-05".toByteArray()
        val length = metadata.size + 2
        val tagged = encoded.copyOfRange(0, 2) +
            byteArrayOf(0xff.toByte(), 0xfe.toByte(), (length shr 8).toByte(), length.toByte()) +
            metadata + encoded.copyOfRange(2, encoded.size)
        original.writeBytes(tagged)
        val shared = File(context.cacheDir, "snapshot-share").apply { mkdirs() }
        val timestampedExport = File(shared, "${snapshot.id}.jpg").apply { writeText("Legacy export") }
        val old = File(shared, "old.jpg").apply {
            writeText("old export")
            setLastModified(System.currentTimeMillis() - 25L * 60L * 60L * 1000L)
        }
        val uri = SnapshotStore.exportForShare(context, snapshot.id)
        assertNotNull(ShadowLog.getLogsForTag("CircleSnapshots").joinToString("\n") {
            "${it.msg}: ${it.throwable?.stackTraceToString().orEmpty()}"
        }, uri)
        assertEquals("content", uri!!.scheme)
        assertEquals("${context.packageName}.fileprovider", uri.authority)
        val sharedName = "image-${snapshot.id.substringAfter('_')}.jpg"
        val exported = File(shared, sharedName).readBytes()
        assertArrayEquals(PhotoUploadPrivacy.sanitizeEncoded(tagged), exported)
        assertFalse(exported.toString(Charsets.ISO_8859_1).contains("Private camera GPS"))
        assertFalse(uri.toString().contains(snapshot.capturedAt.toString()))
        // Android uses '/', while the host FileProvider encodes a Windows '\\'
        // inside its final URI segment. Check the same exact external basename.
        assertEquals(sharedName, uri.lastPathSegment?.substringAfterLast(File.separatorChar))
        assertArrayEquals(tagged, original.readBytes())
        requireNotNull(BitmapFactory.decodeByteArray(exported, 0, exported.size)).also { decoded ->
            assertEquals(600, decoded.width); assertEquals(1200, decoded.height)
            decoded.recycle()
        }
        assertFalse(old.exists())
        assertFalse(timestampedExport.exists())
        assertNull(SnapshotStore.exportForShare(context, "../secret"))
        SnapshotStore.delete(context, snapshot.id).join()
        assertNull(SnapshotStore.exportForShare(context, snapshot.id))
        assertFalse(File(shared, sharedName).exists())
        bitmap.recycle()
    }

    @Test fun unreadableSharedPhotoFailsWithoutReturningOriginalOrChangingSavedBytes() = runBlocking {
        val bitmap = Bitmap.createBitmap(20, 40, Bitmap.Config.ARGB_8888)
        SnapshotStore.record(context, bitmap)?.join()
        val snapshot = SnapshotStore.entries.value.single()
        val original = File(context.noBackupFilesDir, "snapshots/${snapshot.id}.jpg")
        val invalid = "Private GPS data in an unreadable photo".toByteArray()
        original.writeBytes(invalid)
        assertNull(SnapshotStore.exportForShare(context, snapshot.id))
        assertArrayEquals(invalid, original.readBytes())
        val cache = File(context.cacheDir, "snapshot-share")
        assertFalse(File(cache, "image-${snapshot.id.substringAfter('_')}.jpg").exists())
        assertFalse(cache.listFiles().orEmpty().any { it.name.endsWith(".pending") })
        bitmap.recycle()
    }

    @Test fun maintenanceRemovesSharedCopiesWithoutWaitingForAnotherShare() = runBlocking {
        val bitmap = Bitmap.createBitmap(100, 200, Bitmap.Config.ARGB_8888)
        SnapshotStore.record(context, bitmap)?.join()
        val snapshot = SnapshotStore.entries.value.single()
        assertNotNull(SnapshotStore.exportForShare(context, snapshot.id))
        val shared = File(context.cacheDir, "snapshot-share/image-${snapshot.id.substringAfter('_')}.jpg")
        assertTrue(shared.setLastModified(System.currentTimeMillis() - 25L * 60L * 60L * 1000L))
        SnapshotStore.refresh(context).join()
        assertFalse(shared.exists())
        assertTrue(File(context.noBackupFilesDir, "snapshots/${snapshot.id}.jpg").exists())
        assertEquals(listOf(snapshot), SnapshotStore.entries.value)
        bitmap.recycle()
    }
}

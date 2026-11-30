package com.plasticbuild.ripple

import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.io.IOException
import java.nio.file.Path
import java.util.concurrent.CancellationException

class AppStorageInventoryTest {
    @get:Rule val temporary = TemporaryFolder()
    private fun file(root: File, path: String, bytes: Int): File = File(root, path).apply {
        parentFile!!.mkdirs(); writeBytes(ByteArray(bytes))
    }

    @Test fun allWorkspaceHistoriesIncludeTheirPhotosAndDocumentsWithoutReadingContents() {
        val root = temporary.newFolder()
        file(root, "no_backup/lumo-chats/first/chat.json", 3)
        file(root, "no_backup/workspaces/second/lumo-chats/id/photo.jpg", 7)
        file(root, "no_backup/workspaces/third/lumo-chats/id/result.docx", 11)
        val scan = AppStorageInventory.scan(listOf(AppStorageRoot(root)))
        assertEquals(21L, scan.bytes[AppStorageCategory.CHATS]); assertFalse(scan.partial)
    }

    @Test fun installedToolsModelsSnapshotsAndCachesHaveDistinctSizes() {
        val root = temporary.newFolder()
        file(root, "no_backup/local-vision/fast/model.gguf", 2)
        file(root, "no_backup/imported-local-models/id/model.gguf", 3)
        file(root, "no_backup/offline-speech/model.bin", 5)
        file(root, "files/circle_ocr_v25/tessdata/eng.traineddata", 7)
        file(root, "no_backup/snapshots/id.jpg", 11)
        file(root, "app_webview/Profile/Cookies", 13)
        file(root, "shared_prefs/circle_custom.xml", 17)
        file(root, "no_backup/workspaces/id/user-memory.json", 19)
        file(root, "cache/pdf-edit.pdf", 23)
        file(root, "code_cache/jit", 29)
        val apk = file(temporary.newFolder(), "base.apk", 31)
        val scan = AppStorageInventory.scan(listOf(AppStorageRoot(root), AppStorageRoot(apk, AppStorageCategory.INSTALL)))
        assertEquals(17L, scan.bytes[AppStorageCategory.MODELS])
        assertEquals(11L, scan.bytes[AppStorageCategory.SNAPSHOTS])
        assertEquals(13L, scan.bytes[AppStorageCategory.BROWSER])
        assertEquals(36L, scan.bytes[AppStorageCategory.SETTINGS])
        assertEquals(52L, scan.bytes[AppStorageCategory.CACHE])
        assertEquals(31L, scan.bytes[AppStorageCategory.INSTALL])
    }

    @Test fun duplicateAndOverlappingRootsNeverCountAFileTwice() {
        val root = temporary.newFolder(); val child = file(root, "cache/item", 37).parentFile!!
        val scan = AppStorageInventory.scan(listOf(AppStorageRoot(root), AppStorageRoot(root), AppStorageRoot(child)))
        assertEquals(37L, scan.bytes.values.sum())
    }

    private class FakeFiles(val root: Path) : AppStorageFileAccess {
        val metadata = mutableMapOf(root to AppStorageFileInfo(directory = true, regular = false))
        var listings = mutableMapOf<Path, List<Path>>()
        val opened = mutableListOf<Path>()
        override fun info(path: Path) = metadata[path]
        override fun children(path: Path, limit: Int, checkActive: () -> Unit): List<Path> {
            checkActive(); opened.add(path); return listings[path].orEmpty().take(limit + 1)
        }
    }

    @Test fun symbolicDirectoriesAndOutOfRootChildrenAreNeverTraversed() {
        val root = temporary.newFolder().toPath(); val fake = FakeFiles(root)
        val link = root.resolve("linked-private-data"); val outside = root.parent.resolve("outside")
        fake.metadata[link] = AppStorageFileInfo(directory = true, regular = false, symbolic = true)
        fake.metadata[outside] = AppStorageFileInfo(directory = false, regular = true, bytes = 100)
        fake.listings[root] = listOf(link, outside)
        val scan = AppStorageInventory.scan(listOf(AppStorageRoot(root.toFile())), fake)
        assertEquals(0L, scan.bytes.values.sum()); assertTrue(scan.partial)
        assertEquals(listOf(root), fake.opened)
    }

    @Test fun distinctPathsToTheSameFileIdentityCountOnce() {
        val root = temporary.newFolder().toPath(); val fake = FakeFiles(root)
        val first = root.resolve("first"); val second = root.resolve("second")
        fake.listings[root] = listOf(first, second)
        fake.metadata[first] = AppStorageFileInfo(false, true, bytes = 41, identity = "same-device-and-inode")
        fake.metadata[second] = fake.metadata.getValue(first)
        val scan = AppStorageInventory.scan(listOf(AppStorageRoot(root.toFile())), fake)
        assertEquals(41L, scan.bytes.values.sum())
    }

    @Test fun unreadableLocationsProducePartialStatusInsteadOfAnInventedZeroTotal() {
        val root = temporary.newFolder()
        val access = object : AppStorageFileAccess {
            override fun info(path: Path) = AppStorageFileInfo(true, false)
            override fun children(path: Path, limit: Int, checkActive: () -> Unit): List<Path> = throw IOException("unavailable")
        }
        assertTrue(AppStorageInventory.scan(listOf(AppStorageRoot(root)), access).partial)
        assertFalse(AppStorageInventory.scan(listOf(AppStorageRoot(File(root, "never-created")))).partial)
    }

    @Test fun boundedScanAndCancellationDoNotPublishAnUnqualifiedCompleteResult() {
        val root = temporary.newFolder(); file(root, "one", 1); file(root, "two", 2)
        assertTrue(AppStorageInventory.scan(listOf(AppStorageRoot(root)), maxEntries = 1).partial)
        assertThrows(CancellationException::class.java) {
            AppStorageInventory.scan(listOf(AppStorageRoot(root)), checkActive = { throw CancellationException() })
        }
    }

    @Test fun wideSiblingDirectoriesShareOneQueueBudgetAndEnumerationChecksCancellation() {
        val root = temporary.newFolder().toPath()
        val requestedLimits = mutableListOf<Int>()
        var enumerated = 0
        val access = object : AppStorageFileAccess {
            override fun info(path: Path) = AppStorageFileInfo(true, false)
            override fun children(path: Path, limit: Int, checkActive: () -> Unit): List<Path> {
                requestedLimits += limit
                return buildList { repeat(limit + 1) { index ->
                    checkActive(); enumerated++; add(path.resolve("child-$index"))
                } }
            }
        }
        val scan = AppStorageInventory.scan(listOf(AppStorageRoot(root.toFile())), access, maxEntries = 100)
        assertTrue(scan.partial)
        assertEquals(99, requestedLimits.first())
        // Root queues 99 siblings; every sibling gets zero additional queue capacity.
        assertTrue(requestedLimits.drop(1).all { it == 0 })
        assertTrue(enumerated <= 199)
        var checks = 0
        assertThrows(CancellationException::class.java) {
            AppStorageInventory.scan(listOf(AppStorageRoot(root.toFile())), access, checkActive = {
                if (++checks >= 3) throw CancellationException()
            })
        }
        assertEquals(3, checks)
    }

    @Test fun androidTotalIncludesCacheOnceAndUsesOtherForUnmeasuredOverhead() {
        val scan = AppStorageScan(mapOf(AppStorageCategory.INSTALL to 100L, AppStorageCategory.CHATS to 30L,
            AppStorageCategory.CACHE to 20L, AppStorageCategory.OTHER to 10L), false)
        val result = AppStorageInventory.reconcile(scan, AppStorageSystemSize(120, 80))
        assertTrue(result.androidTotal); assertEquals(200L, result.totalBytes)
        assertEquals(20L, result.slices.single { it.category == AppStorageCategory.CACHE }.bytes)
        assertEquals(30L, result.slices.single { it.category == AppStorageCategory.OTHER }.bytes)
    }

    @Test fun unavailableOrStaleAndroidTotalsFallBackToExplicitMeasuredFileSizes() {
        val scan = AppStorageScan(mapOf(AppStorageCategory.INSTALL to 100L, AppStorageCategory.CHATS to 30L), false)
        for (system in listOf(null, AppStorageSystemSize(90, 10))) {
            val result = AppStorageInventory.reconcile(scan, system)
            assertFalse(result.androidTotal); assertEquals(130L, result.totalBytes)
            assertTrue(result.notes.isNotEmpty())
        }
    }

    @Test fun aPartialScanCanUseAndroidTotalWithoutHidingItsMeasurementLimit() {
        val result = AppStorageInventory.reconcile(AppStorageScan(mapOf(AppStorageCategory.MODELS to 5L), true),
            AppStorageSystemSize(100, 20), listOf("Selected snapshot folder is outside app storage."))
        assertTrue(result.androidTotal); assertTrue(result.partial); assertEquals(120L, result.totalBytes)
        assertEquals(15L, result.slices.single { it.category == AppStorageCategory.OTHER }.bytes)
        assertTrue(result.notes.any { it.contains("limit") }); assertTrue(result.notes.any { it.contains("snapshot") })
    }
}

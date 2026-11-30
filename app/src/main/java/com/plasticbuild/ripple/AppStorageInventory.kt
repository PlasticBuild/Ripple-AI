package com.plasticbuild.ripple

import android.app.usage.StorageStatsManager
import android.content.Context
import android.os.storage.StorageManager
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import java.io.File
import java.io.IOException
import java.nio.file.Files
import java.nio.file.LinkOption.NOFOLLOW_LINKS
import java.nio.file.NoSuchFileException
import java.nio.file.Path
import java.nio.file.attribute.BasicFileAttributes
import java.util.ArrayDeque

internal enum class AppStorageCategory(val title: String) {
    INSTALL("App and bundled tools"), CHATS("Chat history and attachments"),
    MODELS("AI, speech and language models"), SNAPSHOTS("Snapshots"), BROWSER("Browser data"),
    SETTINGS("Memory and settings"), CACHE("Temporary and cached files"), OTHER("Other app data")
}

internal data class AppStorageSlice(val category: AppStorageCategory, val bytes: Long)
internal data class AppStorageSnapshot(
    val slices: List<AppStorageSlice>, val androidTotal: Boolean, val partial: Boolean,
    val notes: List<String>
) {
    val totalBytes: Long get() = slices.fold(0L) { total, slice -> storageAdd(total, slice.bytes) }
}

internal data class AppStorageRoot(val file: File, val category: AppStorageCategory? = null)
internal data class AppStorageScan(val bytes: Map<AppStorageCategory, Long>, val partial: Boolean)
internal data class AppStorageSystemSize(val appBytes: Long, val dataBytes: Long)
internal data class AppStorageFileInfo(val directory: Boolean, val regular: Boolean,
    val symbolic: Boolean = false, val bytes: Long = 0, val identity: Any? = null)

/** Metadata only. File contents, chat text, document names and credentials are never returned. */
internal interface AppStorageFileAccess {
    fun info(path: Path): AppStorageFileInfo?
    /** At most limit + 1 paths; the extra entry signals truncation. */
    fun children(path: Path, limit: Int, checkActive: () -> Unit): List<Path>
}

private class StorageScanDeadline : RuntimeException()

private object StorageDiskAccess : AppStorageFileAccess {
    override fun info(path: Path): AppStorageFileInfo? = try {
        val info = Files.readAttributes(path, BasicFileAttributes::class.java, NOFOLLOW_LINKS)
        AppStorageFileInfo(info.isDirectory, info.isRegularFile, info.isSymbolicLink,
            info.size().coerceAtLeast(0), info.fileKey())
    } catch (_: NoSuchFileException) { null }

    override fun children(path: Path, limit: Int, checkActive: () -> Unit): List<Path> = Files.newDirectoryStream(path).use { entries ->
        // DirectoryStream avoids listFiles silently converting inaccessible folders to empty ones.
        buildList { for (entry in entries) { checkActive(); add(entry); if (size > limit) break } }
    }
}

internal fun storageAdd(left: Long, right: Long): Long =
    if (Long.MAX_VALUE - left < right) Long.MAX_VALUE else left + right

internal object AppStorageInventory {
    /** No-follow, iterative and bounded; aliases/hard links and overlapping roots count once. */
    internal fun scan(roots: List<AppStorageRoot>, access: AppStorageFileAccess = StorageDiskAccess,
        maxEntries: Int = 100_000, maxMillis: Long = 15_000,
        checkActive: () -> Unit = {}): AppStorageScan {
        require(maxEntries > 0 && maxMillis >= 0)
        data class Pending(val path: Path, val root: Path, val category: AppStorageCategory?, val depth: Int)
        val pending = ArrayDeque<Pending>()
        roots.take(maxEntries).asReversed().forEach { root ->
            val path = root.file.toPath().toAbsolutePath().normalize()
            pending.addLast(Pending(path, path, root.category, 0))
        }
        val paths = HashSet<Path>()
        val identities = HashSet<Any>()
        val sizes = AppStorageCategory.entries.associateWith { 0L }.toMutableMap()
        var partial = roots.size > maxEntries
        var entries = 0
        val started = System.nanoTime()
        while (pending.isNotEmpty()) {
            checkActive()
            if (entries++ >= maxEntries || (System.nanoTime() - started) / 1_000_000 > maxMillis) {
                partial = true; break
            }
            val item = pending.removeLast()
            val path = item.path.toAbsolutePath().normalize()
            if (!path.startsWith(item.root) || !paths.add(path)) continue
            val info = try { access.info(path) } catch (_: IOException) { partial = true; continue }
                catch (_: SecurityException) { partial = true; continue }
            if (info == null) continue // A removed or never-created optional folder uses no bytes.
            if (info.symbolic) { partial = true; continue }
            if (info.identity != null && !identities.add(info.identity)) continue
            if (info.directory) {
                if (item.depth >= 64) { partial = true; continue }
                // Budget queued paths as well as processed entries: a wide tree cannot
                // enqueue maxEntries children again for every sibling directory.
                val remaining = (maxEntries - entries - pending.size).coerceAtLeast(0)
                val children = try { access.children(path, remaining) {
                    checkActive()
                    if ((System.nanoTime() - started) / 1_000_000 > maxMillis) throw StorageScanDeadline()
                } } catch (_: StorageScanDeadline) { partial = true; break }
                    catch (_: IOException) { partial = true; continue }
                    catch (_: SecurityException) { partial = true; continue }
                if (children.size > remaining) partial = true
                children.take(remaining).forEach {
                    pending.addLast(Pending(it, item.root, item.category, item.depth + 1))
                }
            } else if (info.regular) {
                val category = item.category ?: classify(item.root.relativize(path).map { it.toString() })
                sizes[category] = storageAdd(sizes.getValue(category), info.bytes.coerceAtLeast(0))
            }
        }
        return AppStorageScan(sizes, partial)
    }

    internal fun classify(parts: List<String>): AppStorageCategory {
        if (parts.firstOrNull() in setOf("cache", "code_cache")) return AppStorageCategory.CACHE
        if ("lumo-chats" in parts) return AppStorageCategory.CHATS
        if ("snapshots" in parts) return AppStorageCategory.SNAPSHOTS
        if (parts.any { it in setOf("local-vision", "imported-local-models", "offline-speech", "circle_ocr_v25", "tessdata") ||
                it.startsWith("com.google.mlkit") }) return AppStorageCategory.MODELS
        if (parts.any { it.startsWith("app_webview") }) return AppStorageCategory.BROWSER
        if (parts.any { it == "shared_prefs" || it == "provider-secrets" || it == "source-patterns" } ||
            parts.lastOrNull()?.let { it.startsWith("user-memory.json") || it.startsWith("ai-providers.json") } == true ||
            ("workspaces" in parts && parts.lastOrNull()?.startsWith("catalog.json") == true)) return AppStorageCategory.SETTINGS
        return AppStorageCategory.OTHER
    }

    internal fun reconcile(scan: AppStorageScan, system: AppStorageSystemSize?, notes: List<String> = emptyList()): AppStorageSnapshot {
        val sizes = scan.bytes.toMutableMap()
        val fileData = AppStorageCategory.entries.filter { it != AppStorageCategory.INSTALL }
            .fold(0L) { total, category -> storageAdd(total, sizes[category] ?: 0) }
        val usable = system != null && system.appBytes >= 0 && system.dataBytes >= fileData
        val explanations = notes.toMutableList()
        if (usable) {
            sizes[AppStorageCategory.INSTALL] = system!!.appBytes
            sizes[AppStorageCategory.OTHER] = storageAdd(sizes[AppStorageCategory.OTHER] ?: 0, system.dataBytes - fileData)
            explanations += "Categories use file sizes. Other includes remaining app data and storage overhead."
        } else {
            explanations += if (system == null) "Android's storage total is unavailable. Showing readable files, installed APKs and native libraries."
                else "Android's total has not caught up with these files. Showing measured files and installed code."
        }
        if (scan.partial) explanations += "Some files could not be measured or the scan limit was reached. Their sizes may appear in Other when Android reports a total."
        return AppStorageSnapshot(AppStorageCategory.entries.map { AppStorageSlice(it, sizes[it] ?: 0) }, usable, scan.partial, explanations)
    }

    suspend fun measure(caller: Context): AppStorageSnapshot = withContext(Dispatchers.IO) {
        val context = WorkspaceStore.base(caller).applicationContext
        val coroutine = currentCoroutineContext()
        val notes = mutableListOf<String>()
        val roots = mutableListOf<AppStorageRoot>()
        // Canonicalize only trusted platform roots; descendants themselves are never followed.
        fun add(file: File?, category: AppStorageCategory? = null) {
            if (file == null) { notes += "An app storage location is unavailable."; return }
            try { roots += AppStorageRoot(file.canonicalFile, category) }
            catch (_: IOException) { notes += "An app storage location could not be read." }
        }
        add(context.dataDir)
        val protected = context.createDeviceProtectedStorageContext()
        add(protected.dataDir)
        context.getExternalFilesDirs(null).forEach { add(it) }
        context.externalCacheDirs.forEach { add(it, AppStorageCategory.CACHE) }
        @Suppress("DEPRECATION") val media = context.externalMediaDirs
        media.forEach { add(it) }
        add(File(context.applicationInfo.sourceDir), AppStorageCategory.INSTALL)
        context.applicationInfo.splitSourceDirs.orEmpty().forEach { add(File(it), AppStorageCategory.INSTALL) }
        context.applicationInfo.nativeLibraryDir?.let { add(File(it), AppStorageCategory.INSTALL) }
        context.obbDirs.forEach { add(it, AppStorageCategory.INSTALL) }
        val scan = scan(roots, checkActive = { coroutine.ensureActive() })
        coroutine.ensureActive()
        // Own-UID queries need no Usage Access grant. Cache is already included in dataBytes.
        // https://developer.android.com/reference/android/app/usage/StorageStatsManager#queryStatsForUid(java.util.UUID,int)
        val system = try {
            val manager = context.getSystemService(StorageStatsManager::class.java) ?: throw IOException("Storage statistics unavailable")
            val storage = context.getSystemService(StorageManager::class.java) ?: throw IOException("Storage volumes unavailable")
            val volumes = roots.filter { Files.exists(it.file.toPath(), NOFOLLOW_LINKS) }
                .map { storage.getUuidForPath(it.file) }.toSet()
            if (volumes.isEmpty()) throw IOException("No readable app volume")
            var appBytes = 0L; var dataBytes = 0L
            for (volume in volumes) {
                coroutine.ensureActive()
                val stats = manager.queryStatsForUid(volume, context.applicationInfo.uid)
                appBytes = storageAdd(appBytes, stats.appBytes.coerceAtLeast(0))
                dataBytes = storageAdd(dataBytes, stats.dataBytes.coerceAtLeast(0))
            }
            AppStorageSystemSize(appBytes, dataBytes)
        } catch (_: IOException) { null } catch (_: SecurityException) { null }
            catch (_: IllegalArgumentException) { null }
        if (context.getSharedPreferences("snapshot_location", Context.MODE_PRIVATE).getString("location", "private") != "private")
            notes += "Snapshots in your selected device folder are outside app storage and are not included."
        notes += "Saved exports in Downloads or other chosen folders and the private document browser's separate app storage are not included."
        reconcile(scan, system, notes.distinct())
    }
}

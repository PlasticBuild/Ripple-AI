package com.plasticbuild.ripple

import android.content.Context
import android.graphics.BitmapFactory
import android.net.Uri
import com.plasticbuild.ripple.data.*
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.io.IOException
import java.util.UUID

/** Explicit local document operations only. No network, model loading or automatic restore. */
internal object RippleBackup {
    private val lock = Mutex()
    private fun check(ok: Boolean, message: String = "This Ripple backup is incomplete or invalid.") {
        if (!ok) throw IOException(message)
    }
    private suspend fun <T> staging(context: Context, action: suspend (File) -> T): T = withContext(Dispatchers.IO) {
        lock.withLock {
            val folder = File(context.cacheDir, "backup-${UUID.randomUUID()}")
            check(folder.mkdirs(), "Could not create backup staging storage.")
            try { action(folder) } finally { folder.deleteRecursively() }
        }
    }
    internal fun records(json: JSONObject): List<WorkspaceRecord> {
        val rows = json.getJSONArray("workspaces"); check(rows.length() in 1..21)
        return (0 until rows.length()).map { index ->
            val row = rows.getJSONObject(index)
            WorkspaceRecord(WorkspaceId(row.getString("id")), row.getString("name"), row.getLong("createdAt"))
                .also { check(it.createdAt >= 0); if (it.id != WorkspaceId.DEFAULT) WorkspaceStore.validateName(it.name) }
        }.also { check(it.map { row -> row.id }.distinct().size == it.size && it.any { row -> row.id == WorkspaceId.DEFAULT }) }
    }
    internal fun recordsJson(rows: List<WorkspaceRecord>) = JSONArray().apply {
        rows.forEach { put(JSONObject().put("id", it.id.value).put("name", it.name).put("createdAt", it.createdAt)) }
    }
    suspend fun export(context: Context, uri: Uri, kind: String): String = staging(context) { stage ->
        val data = File(stage, "data").apply { mkdirs() }
        if (kind == "history") exportHistory(context, data) else {
            check(kind == "settings"); PortableSettings.export(context, data)
        }
        val archive = File(stage, "backup.zip")
        BackupArchive.pack(data, archive, kind)
        // The picker creates a new document. Final output is written only after the private archive is complete.
        val output = context.contentResolver.openOutputStream(uri, "wt") ?: throw IOException("Could not open the chosen backup file.")
        output.use { target -> archive.inputStream().use { BackupArchive.copy(it, target, BackupArchive.MAX_BYTES) } }
        "${if (kind == "history") "Chat and snapshot history" else "Settings"} backup exported. Keep this file private."
    }
    suspend fun import(context: Context, uri: Uri, kind: String): String = staging(context) { stage ->
        val archive = File(stage, "backup.zip")
        val input = context.contentResolver.openInputStream(uri) ?: throw IOException("Could not read the selected backup.")
        input.use { source -> archive.outputStream().use { BackupArchive.copy(source, it, BackupArchive.MAX_BYTES) } }
        val data = File(stage, "data"); BackupArchive.unpack(archive, data, kind)
        if (kind == "history") importHistory(context, data) else {
            check(kind == "settings"); PortableSettings.restore(context, data)
            "Portable settings imported. Reopen Ripple to apply all changes. Sign-ins, Android permissions and folder grants stay on this device."
        }
    }
    internal suspend fun exportHistory(context: Context, data: File) {
        val rows = WorkspaceStore.backupRecords(context)
        val metadata = JSONObject().put("workspaces", recordsJson(rows))
        File(data, "metadata").mkdirs()
        File(data, "metadata/history.json").writeText(metadata.toString())
        rows.forEach { row ->
            val captured = WorkspaceStore.bound(context, row.id)
            ChatHistoryStore.withBackupRoot(captured) { root ->
                root.listFiles().orEmpty().filter { it.isDirectory && !it.name.startsWith(".") && !ChatRecoveryMetadata.marked(it) }.forEach { folder ->
                    ChatHistoryStore.validateBackupFolder(folder)
                    val destination = File(data, "chats/${row.id.value}/${folder.name}")
                    check(destination.mkdirs())
                    ChatHistoryStore.backupFiles(folder).forEach { file ->
                        file.copyTo(File(destination, file.name))
                    }
                    ChatHistoryStore.validateBackupFolder(destination)
                }
            }
        }
        val snapshots = File(data, "snapshots").apply { mkdirs() }
        val target = SnapshotDiskStore(snapshots, retentionDays = 0)
        SnapshotStore.withBackupStorage(context) { source ->
            copySnapshotHistory(source, target, source.list(System.currentTimeMillis()))
        }
    }
    internal suspend fun importHistory(context: Context, data: File): String {
        check(data.walkTopDown().filter { it.isFile }.all { file ->
            val path = file.relativeTo(data).invariantSeparatorsPath
            path == "metadata/history.json" || path.startsWith("chats/") || path.startsWith("snapshots/")
        })
        val historyMetadata = File(data, "metadata/history.json")
        check(historyMetadata.isFile && historyMetadata.length() <= 1024 * 1024)
        val rows = records(JSONObject(historyMetadata.readText()))
        val chatRoots = File(data, "chats").listFiles().orEmpty()
        check(chatRoots.all { it.isDirectory && it.name in rows.map { row -> row.id.value } })
        chatRoots.forEach { workspace ->
            var size = 0L
            workspace.listFiles().orEmpty().forEach { folder ->
                check(folder.isDirectory); ChatHistoryStore.validateBackupFolder(folder)
                size += folder.walkTopDown().filter { it.isFile }.sumOf { it.length() }
            }
            check(size <= ChatHistoryStore.MAX_STORAGE_BYTES, "The chat backup exceeds the storage limit for a workspace.")
        }
        val snapshotFolder = File(data, "snapshots")
        check(snapshotFolder.listFiles().orEmpty().all { it.isFile && SnapshotMetadata.ownedFile(it.name) && !it.name.endsWith(".pending") })
        val source = SnapshotDiskStore(snapshotFolder, retentionDays = 0)
        val snapshots = source.list(0)
        check(snapshotFolder.listFiles().orEmpty().filter { it.name.endsWith(".meta") }.size == snapshots.size)
        val expectedFiles = snapshots.flatMap { snapshot ->
            listOf("${snapshot.id}.meta", "${snapshot.id}.jpg", "${snapshot.id}.thumb.jpg") +
                (if (snapshot.pinned) listOf("${snapshot.id}.pin") else emptyList()) +
                snapshotFolder.listFiles().orEmpty().filter { SnapshotAnalysisCache.snapshotId(it.name) == snapshot.id || SnapshotLibraryState.snapshotId(it.name) == snapshot.id }.map { it.name }
        }.toSet()
        check(snapshotFolder.listFiles().orEmpty().map { it.name }.toSet() == expectedFiles)
        snapshots.forEach { snapshot ->
            snapshotFolder.listFiles().orEmpty().filter { SnapshotLibraryState.snapshotId(it.name) == snapshot.id }.forEach { file ->
                check(file.length() <= SnapshotLibraryState.MAX_BYTES)
                SnapshotLibraryState.decode(snapshot.captureRecord(), file.name, file.readBytes())
            }
            var bytes = 0L
            for (thumbnail in listOf(false, true)) {
                val file = source.imageFile(snapshot.id, thumbnail)
                bytes += file.length()
                val dimensions = BitmapFactory.Options().apply { inJustDecodeBounds = true }
                file.inputStream().use { BitmapFactory.decodeStream(it, null, dimensions) }
                check(dimensions.outWidth > 0 && dimensions.outHeight > 0)
                if (!thumbnail) check(dimensions.outWidth == snapshot.width && dimensions.outHeight == snapshot.height)
            }
            check(bytes == snapshot.sizeBytes)
            snapshotFolder.listFiles().orEmpty().filter { SnapshotAnalysisCache.snapshotId(it.name) == snapshot.id }.forEach { file ->
                check(file.length() <= 2L * 1024 * 1024)
                check(SnapshotAnalysisCache.verified(snapshot, file.name, file.readBytes()) != null)
            }
        }
        // Validate every namespace/collision before the first commit. Existing records are never overwritten.
        WorkspaceStore.restoreBackupRecords(context, rows, dryRun = true)
        val existingRows = WorkspaceStore.backupRecords(context).map { it.id }.toSet()
        for (row in rows.filter { it.id in existingRows }) preflightChats(WorkspaceStore.bound(context, row.id), File(data, "chats/${row.id.value}"))
        SnapshotStore.withBackupStorage(context) { target ->
            snapshots.filter { target.hasFiles(it.id) }.forEach { snapshot -> verifySnapshotDuplicate(source, target, snapshot) }
        }
        WorkspaceStore.restoreBackupRecords(context, rows)
        var chatsAdded = 0; var snapshotsAdded = 0
        try {
            for (row in rows) {
                val captured = WorkspaceStore.bound(context, row.id)
                val incoming = File(data, "chats/${row.id.value}")
                ChatHistoryStore.withBackupRoot(captured) { root ->
                    validateChatDestination(root, incoming)
                    incoming.listFiles().orEmpty().forEach { folder ->
                        val target = File(root, folder.name)
                        if (!target.exists()) {
                            check(root.isDirectory || root.mkdirs())
                            // New chats are excluded from learning until the owner explicitly allows it.
                            ChatLearningPolicy.initializeExcluded(captured, folder.name)
                            check(folder.renameTo(target), "Could not restore a chat. Previously restored items are kept; retry safely.")
                            ChatHistoryStore.acceptRestoredChat(captured, folder.name)
                            chatsAdded++
                        }
                    }
                }
                ChatHistoryStore.refreshAfterBackup(captured)
            }
            SnapshotStore.withBackupStorage(context) { target ->
                snapshots.forEach { snapshot ->
                    if (target.hasFiles(snapshot.id)) verifySnapshotDuplicate(source, target, snapshot)
                    else if (target.importSnapshot(snapshot, { source.openImage(snapshot.id) }, { source.openImage(snapshot.id, true) })) {
                        snapshotsAdded++
                        source.readAnalysis(snapshot)?.let { target.writeAnalysis(snapshot, it) }
                    }
                }
            }
        } catch (failure: Exception) {
            throw IOException("Import stopped after restoring $chatsAdded chats and $snapshotsAdded snapshots. Existing history was kept. Retry to continue; identical items are skipped.", failure)
        } finally { SnapshotStore.refreshAfterBackup(context) }
        return "Imported $chatsAdded chats and $snapshotsAdded snapshots. Existing items were kept. Imported chats are excluded from learning."
    }
    private suspend fun preflightChats(context: Context, incoming: File) =
        ChatHistoryStore.withBackupRoot(context) { validateChatDestination(it, incoming) }
    private fun validateChatDestination(root: File, incoming: File) {
        val newBytes = incoming.listFiles().orEmpty().sumOf { folder ->
            val target = File(root, folder.name)
            if (target.exists()) {
                check(target.isDirectory && ChatHistoryStore.backupEquivalent(folder, target), "A chat ID conflicts with existing history. Nothing was replaced.")
                0L
            } else folder.walkTopDown().filter { it.isFile }.sumOf { it.length() }
        }
        check(root.walkTopDown().filter { it.isFile }.sumOf { it.length() } + newBytes <= ChatHistoryStore.MAX_STORAGE_BYTES,
            "There is not enough chat storage to restore this backup. Existing chats are kept.")
    }
    private fun verifySnapshotDuplicate(source: SnapshotBackend, target: SnapshotBackend, snapshot: Snapshot) {
        val existing = target.find(snapshot.id, 0)
        check(existing?.copy(pinned = snapshot.pinned) == snapshot, "A snapshot ID conflicts with existing history. Nothing was replaced.")
        for (thumbnail in listOf(false, true)) check(
            source.openImage(snapshot.id, thumbnail).use { copySnapshotBytes(it, null) } ==
                target.openImage(snapshot.id, thumbnail).use { copySnapshotBytes(it, null) }, "A snapshot ID conflicts with existing history.")
    }
}

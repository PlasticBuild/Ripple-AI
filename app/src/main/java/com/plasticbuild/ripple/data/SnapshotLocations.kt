package com.plasticbuild.ripple.data

import android.content.Context
import android.content.Intent
import android.net.Uri
import android.provider.DocumentsContract
import java.io.File
import java.io.IOException

/** Durable move journal: keep the old store until verified copies and the new location commit. */
internal object SnapshotLocations {
    private const val PRIVATE = "private"
    private const val LOCATION = "location"
    private const val IDENTITY = "identity"
    private const val PHASE = "move_phase"
    private const val FROM = "move_from"
    private const val TO = "move_to"
    private const val FROM_ID = "move_from_id"
    private const val TO_ID = "move_to_id"
    private const val IDS = "move_ids"
    private const val CREATED = "move_created"
    private fun prefs(context: Context) = context.getSharedPreferences("snapshot_location", Context.MODE_PRIVATE)
    private fun key(context: Context) = prefs(context).getString(LOCATION, PRIVATE) ?: PRIVATE
    fun external(context: Context) = key(context) != PRIVATE
    fun pending(context: Context) = prefs(context).contains(PHASE)
    fun warning(context: Context): String? = if (pending(context)) "A previous snapshot move still needs cleanup. Your originals are kept. Reconnect the selected storage and tap Retry storage cleanup." else null
    fun label(context: Context): String {
        val key = key(context)
        if (key == PRIVATE) return "Private app storage"
        return runCatching { DocumentsContract.getTreeDocumentId(Uri.parse(key)).replace(':', '/') + "/.cts-snapshots" }
            .getOrDefault("Selected hidden folder")
    }
    fun current(context: Context): SnapshotBackend = backend(context, key(context))
    private fun backend(context: Context, key: String, create: Boolean = false): SnapshotBackend = if (key == PRIVATE)
        SnapshotDiskStore(File(context.noBackupFilesDir, "snapshots"), retentionDays = SnapshotStore.retentionDays(context), trashDays = RecentlyDeletedSettings.days(context))
    else SafSnapshotBackend(LocalSnapshotDocuments.open(context, Uri.parse(key), create), File(context.cacheDir, "snapshot-encoding"), retentionDays = SnapshotStore.retentionDays(context), trashDays = RecentlyDeletedSettings.days(context))

    /** Returns a visible warning when the old store cannot yet be cleaned. Never silently forget it. */
    fun recover(context: Context): String? {
        val p = prefs(context)
        val phase = p.getString(PHASE, null) ?: return null
        try {
            // A failed SharedPreferences commit still changes its in-memory map.
            // Persist that complete map successfully before any destructive cleanup.
            if (!p.edit().putLong("recovery_checkpoint", System.nanoTime()).commit())
                throw IOException("Could not save snapshot recovery state.")
            val storeKey = p.getString(if (phase == "copying") TO else FROM, null) ?: throw IOException("Invalid snapshot move journal")
            val store = backend(context, storeKey)
            val targetIdentity = p.getString(if (phase == "copying") TO_ID else FROM_ID, null)
            if (store.identity != targetIdentity) throw IOException("The previous snapshot folder has changed.")
            // Never delete the active store through an alias tree grant.
            if (store.identity == p.getString(IDENTITY, null)) throw IOException("Storage cleanup needs review because both folders identify the same location.")
            p.getStringSet(if (phase == "copying") CREATED else IDS, emptySet())!!.forEach(store::delete)
            clearJournal(context)
            releaseUnused(context, storeKey)
            return null
        } catch (_: Exception) { return warning(context) }
    }

    fun move(context: Context, tree: Uri?): String? {
        val p = prefs(context)
        val next = tree?.toString() ?: PRIVATE
        if (tree != null) {
            if (tree.authority != "com.android.externalstorage.documents" || tree.scheme != "content" || !DocumentsContract.isTreeUri(tree))
                throw SnapshotLocationException("Choose local device storage or an SD-card folder. Cloud folders are not supported.")
            try { context.contentResolver.takePersistableUriPermission(tree, Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_GRANT_WRITE_URI_PERMISSION) }
            catch (failure: Exception) { throw LocalSnapshotDocuments.unavailable(failure) }
        }
        val destination = backend(context, next, create = true)
        // A new grant to the same actual folder can restore access after permission loss.
        val restore = p.edit()
        if (destination.identity == p.getString(IDENTITY, null)) restore.putString(LOCATION, next)
        if (destination.identity == p.getString(FROM_ID, null)) restore.putString(FROM, next)
        if (destination.identity == p.getString(TO_ID, null)) restore.putString(TO, next)
        if (!restore.commit()) throw IOException("Could not save the folder permission.")
        val unresolved = recover(context)
        if (pending(context)) throw SnapshotLocationException(unresolved ?: "Finish the previous snapshot move first.")
        val previous = key(context)
        val source = backend(context, previous)
        if (source.identity == destination.identity) {
            if (!p.edit().putString(LOCATION, next).putString(IDENTITY, destination.identity).commit()) throw IOException("Could not save the snapshot location.")
            releaseUnused(context, previous)
            return null
        }
        val now = System.currentTimeMillis()
        source.cleanup(now); destination.cleanup(now)
        val snapshots = source.list(now) + source.listDeleted(now)
        val ids = snapshots.map { it.id }.toSet()
        val created = snapshots.filterNot { destination.hasFiles(it.id) }.map { it.id }.toSet()
        // Write the rollback plan before copying even the first image. Source remains authoritative.
        if (!p.edit().putString(PHASE, "copying").putString(FROM, previous).putString(TO, next)
                .putString(FROM_ID, source.identity).putString(TO_ID, destination.identity)
                .putStringSet(IDS, ids).putStringSet(CREATED, created).putString(IDENTITY, source.identity).commit())
            throw IOException("Could not start moving snapshots safely.")
        var mayRollback = true
        try {
            copySnapshotHistory(source, destination, snapshots)
            // Location and source-cleanup journal change atomically in one preference commit.
            mayRollback = false
            if (!p.edit().putString(LOCATION, next).putString(IDENTITY, destination.identity).putString(PHASE, "cleanup").commit()) {
                mayRollback = p.edit().putString(LOCATION, previous).putString(IDENTITY, source.identity).putString(PHASE, "copying").commit()
                throw IOException("Could not finish changing snapshot storage.")
            }
        } catch (failure: Exception) {
            if (mayRollback) recover(context)
            throw IOException("Snapshots were not moved. Originals remain in the previous location. ${failure.message ?: "Try again."}", failure)
        }
        return recover(context)
    }

    private fun clearJournal(context: Context) {
        val edit = prefs(context).edit()
        listOf(PHASE, FROM, TO, FROM_ID, TO_ID, IDS, CREATED).forEach(edit::remove)
        if (!edit.commit()) throw IOException("Could not finish snapshot cleanup.")
    }
    private fun releaseUnused(context: Context, uri: String) {
        if (uri == PRIVATE || uri == key(context)) return
        runCatching { context.contentResolver.releasePersistableUriPermission(Uri.parse(uri), Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_GRANT_WRITE_URI_PERMISSION) }
    }
}

package com.plasticbuild.ripple.data

import android.content.Context
import android.graphics.Bitmap
import android.net.Uri
import android.provider.DocumentsContract
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream

internal data class SnapshotDocument(val key: String, val name: String, val bytes: Long, val modified: Long, val directory: Boolean)
internal interface SnapshotDocuments {
    val identity: String
    fun list(): List<SnapshotDocument>
    fun create(name: String, mime: String): SnapshotDocument
    fun read(file: SnapshotDocument): InputStream
    fun write(file: SnapshotDocument): OutputStream
    fun delete(file: SnapshotDocument)
}

/** Only the platform's local shared-storage provider is accepted; cloud document providers are excluded. */
internal class LocalSnapshotDocuments private constructor(private val context: Context, private val tree: Uri, private val root: Uri) : SnapshotDocuments {
    override val identity: String = "${root.authority}:${DocumentsContract.getDocumentId(root)}"
    private val resolver = context.contentResolver
    companion object {
        const val HIDDEN_FOLDER = ".cts-snapshots"
        fun open(context: Context, tree: Uri, create: Boolean): LocalSnapshotDocuments {
            if (tree.scheme != "content" || tree.authority != "com.android.externalstorage.documents" || !DocumentsContract.isTreeUri(tree))
                throw SnapshotLocationException("Choose a folder in this device's storage or SD card. Cloud folders are not supported.")
            if (context.contentResolver.persistedUriPermissions.none { it.uri == tree && it.isReadPermission && it.isWritePermission })
                throw unavailable()
            try {
                val selected = DocumentsContract.buildDocumentUriUsingTree(tree, DocumentsContract.getTreeDocumentId(tree))
                val parent = LocalSnapshotDocuments(context, tree, selected)
                val name = context.contentResolver.query(selected, arrayOf(DocumentsContract.Document.COLUMN_DISPLAY_NAME), null, null, null)?.use {
                    if (!it.moveToFirst()) throw unavailable(); it.getString(0)
                } ?: throw unavailable()
                if (name == HIDDEN_FOLDER) return parent
                val children = parent.list().filter { it.name == HIDDEN_FOLDER }
                if (children.size > 1 || children.any { !it.directory }) throw SnapshotLocationException("The selected folder contains a conflicting .cts-snapshots entry. Choose another folder.")
                val child = children.singleOrNull() ?: if (create) parent.create(HIDDEN_FOLDER, DocumentsContract.Document.MIME_TYPE_DIR) else throw unavailable()
                return LocalSnapshotDocuments(context, tree, Uri.parse(child.key))
            } catch (failure: SnapshotLocationException) { throw failure }
            catch (failure: Exception) { throw unavailable(failure) }
        }
        fun unavailable(cause: Throwable? = null) = SnapshotLocationException("The snapshot folder is unavailable. Reconnect its storage and choose the same folder in Settings. Saving is paused; your existing snapshots are kept there.", cause)
    }
    override fun list(): List<SnapshotDocument> = try {
        val childUri = DocumentsContract.buildChildDocumentsUriUsingTree(tree, DocumentsContract.getDocumentId(root))
        val columns = arrayOf(DocumentsContract.Document.COLUMN_DOCUMENT_ID, DocumentsContract.Document.COLUMN_DISPLAY_NAME,
            DocumentsContract.Document.COLUMN_SIZE, DocumentsContract.Document.COLUMN_LAST_MODIFIED, DocumentsContract.Document.COLUMN_MIME_TYPE)
        resolver.query(childUri, columns, null, null, null)?.use { cursor -> buildList {
            while (cursor.moveToNext()) {
                val directory = cursor.getString(4) == DocumentsContract.Document.MIME_TYPE_DIR
                if (!directory && cursor.isNull(2)) throw IOException("The folder did not report file sizes.")
                add(SnapshotDocument(DocumentsContract.buildDocumentUriUsingTree(tree, cursor.getString(0)).toString(), cursor.getString(1),
                    if (directory) 0L else cursor.getLong(2), if (cursor.isNull(3)) 0L else cursor.getLong(3), directory))
            }
        } } ?: throw unavailable()
    } catch (failure: Exception) { throw unavailable(failure) }
    override fun create(name: String, mime: String): SnapshotDocument = try {
        val uri = DocumentsContract.createDocument(resolver, root, mime, name) ?: throw unavailable()
        val created = list().firstOrNull { DocumentsContract.getDocumentId(Uri.parse(it.key)) == DocumentsContract.getDocumentId(uri) } ?: throw unavailable()
        if (created.name != name) {
            DocumentsContract.deleteDocument(resolver, uri)
            throw SnapshotLocationException("The folder changed a required hidden filename. Choose another local folder.")
        }
        created
    } catch (failure: SnapshotLocationException) { throw failure }
    catch (failure: Exception) { throw unavailable(failure) }
    override fun read(file: SnapshotDocument): InputStream = try { resolver.openInputStream(Uri.parse(file.key)) ?: throw unavailable() }
        catch (failure: Exception) { throw unavailable(failure) }
    override fun write(file: SnapshotDocument): OutputStream = try { resolver.openOutputStream(Uri.parse(file.key), "wt") ?: throw unavailable() }
        catch (failure: Exception) { throw unavailable(failure) }
    override fun delete(file: SnapshotDocument) {
        try { if (!DocumentsContract.deleteDocument(resolver, Uri.parse(file.key))) throw unavailable() }
        catch (failure: Exception) { throw unavailable(failure) }
    }
}

/** Actual gallery storage in a user-selected hidden folder, not a second exported copy. */
internal class SafSnapshotBackend(private val documents: SnapshotDocuments, private val staging: File,
                                  private val maxBytes: Long = SnapshotStore.MAX_STORAGE_BYTES,
                                  private val retentionDays: Int = SnapshotStore.RETENTION_DAYS,
                                  private val trashDays: Int = RecentlyDeletedSettings.DEFAULT_DAYS) : SnapshotBackend {
    override val identity: String get() = documents.identity
    private val ownerName = ".cts-gallery-v1"
    private val owner = "CircleToSearch snapshot store v1".toByteArray()
    init {
        require(retentionDays in 0..SnapshotStore.MAX_RETENTION_DAYS)
        val files = documents.list()
        val existing = files.singleOrNull { it.name == ownerName }
        if (existing == null) {
            if (files.any { it.name != ".nomedia" }) throw SnapshotLocationException("An existing .cts-snapshots folder is not owned by this app. Choose a different parent folder.")
            val marker = documents.create(ownerName, "application/octet-stream")
            documents.write(marker).use { it.write(owner); it.syncSnapshotOutput() }
            if (!documents.read(marker).use { it.readBytesLimited(128) }.contentEquals(owner)) throw IOException("Could not verify the hidden gallery folder.")
        } else if (!documents.read(existing).use { it.readBytesLimited(128) }.contentEquals(owner)) {
            throw SnapshotLocationException("The selected hidden folder is not a supported snapshot store.")
        }
        // Must exist before any JPEG. Never use MediaStore for these private-to-the-user captures.
        if (files.none { it.name == ".nomedia" && !it.directory }) {
            val hidden = documents.create(".nomedia", "application/octet-stream")
            documents.write(hidden).use { it.syncSnapshotOutput() }
        }
    }
    private fun indexed(): Map<String, SnapshotDocument> {
        val all = documents.list()
        if (all.groupBy { it.name }.any { it.value.size > 1 }) throw IOException("The snapshot folder contains duplicate filenames.")
        return all.associateBy { it.name }
    }
    private fun metadata(file: SnapshotDocument, files: Map<String, SnapshotDocument>): Snapshot? {
        if (file.directory || file.bytes > 4096L) return null
        return SnapshotMetadata.decode(file.name, documents.read(file).use { it.readBytesLimited(4096) })
            ?.let { record ->
                val states = files.values.filter { SnapshotLibraryState.snapshotId(it.name) == record.id && !it.name.endsWith(".pending") }
                    .map { it.name to documents.read(it).use { stream -> stream.readBytesLimited(SnapshotLibraryState.MAX_BYTES) } }
                SnapshotLibraryState.current(record.copy(pinned = files["${record.id}.pin"]?.directory == false), states)
            }
    }
    private fun isCurrent(snapshot: Snapshot, now: Long) = SnapshotLibraryState.retained(snapshot, now, retentionDays, trashDays)
    override fun listDeleted(now: Long): List<Snapshot> {
        val files = indexed()
        return files.values.filter { it.name.endsWith(".meta") && SnapshotMetadata.ownedFile(it.name) }
            .mapNotNull { metadata(it, files) }.filter { it.deletedAt != null && isCurrent(it, now) && files["${it.id}.jpg"] != null && files["${it.id}.thumb.jpg"] != null }
            .sortedByDescending { it.deletedAt }
    }
    override fun writeLibraryState(snapshot: Snapshot) {
        val files = indexed()
        if (files["${snapshot.id}.meta"] == null) throw IOException("This snapshot was deleted.")
        val bytes = SnapshotLibraryState.encode(snapshot)
        val name = SnapshotLibraryState.name(snapshot, bytes)
        val target = files[name] ?: documents.create(name, "application/octet-stream")
        var committed = false
        try {
            if (files[name] == null) documents.write(target).use { it.write(bytes); it.syncSnapshotOutput() }
            SnapshotLibraryState.decode(snapshot.captureRecord(), name, documents.read(target).use { it.readBytesLimited(SnapshotLibraryState.MAX_BYTES) })
            committed = true
        } finally { if (!committed && files[name] == null) runCatching { documents.delete(target) } }
        files.values.filter { it.name != name && SnapshotLibraryState.snapshotId(it.name) == snapshot.id }.forEach(documents::delete)
    }

    override fun list(now: Long): List<Snapshot> {
        val files = indexed()
        return files.values.filter { it.name.endsWith(".meta") && SnapshotMetadata.ownedFile(it.name) }
            .mapNotNull { metadata(it, files) }.filter { it.deletedAt == null && isCurrent(it, now) && files["${it.id}.jpg"]?.directory == false && files["${it.id}.thumb.jpg"]?.directory == false }
            .sortedWith(compareByDescending<Snapshot> { it.pinned }.thenByDescending { it.capturedAt })
    }
    override fun find(id: String, now: Long): Snapshot? {
        if (!SnapshotMetadata.idPattern.matches(id)) return null
        val files = indexed()
        return files["$id.meta"]?.let { metadata(it, files) }?.takeIf { it.deletedAt == null && isCurrent(it, now) }
    }
    override fun hasFiles(id: String): Boolean {
        require(SnapshotMetadata.idPattern.matches(id))
        val files = indexed()
        return listOf("$id.meta", "$id.jpg", "$id.thumb.jpg", "$id.pin").any { it in files } || files.keys.any { SnapshotAnalysisCache.snapshotId(it) == id || SnapshotLibraryState.snapshotId(it) == id }
    }
    override fun openImage(id: String, thumbnail: Boolean): InputStream {
        require(SnapshotMetadata.idPattern.matches(id))
        val name = if (thumbnail) "$id.thumb.jpg" else "$id.jpg"
        return documents.read(indexed()[name] ?: throw IOException("This snapshot is no longer in the selected folder."))
    }
    override fun readAnalysis(snapshot: Snapshot): ByteArray? = readAnalysis(snapshot, indexed().values)
    override fun analysisReader(activeAt: Long?): (Snapshot) -> ByteArray? {
        val files = indexed()
        val byId = files.values.filter { SnapshotAnalysisCache.snapshotId(it.name) != null }
            .groupBy { SnapshotAnalysisCache.snapshotId(it.name) }
        return read@{ snapshot ->
            val id = snapshot.id
            val candidates = byId[id] ?: return@read null
            if (activeAt != null && (snapshot.deletedAt != null || !isCurrent(snapshot, activeAt) ||
                    files["$id.meta"]?.let { metadata(it, files) } != snapshot)) return@read null
            readAnalysis(snapshot, candidates)
        }
    }
    private fun readAnalysis(snapshot: Snapshot, files: Collection<SnapshotDocument>): ByteArray? = files.asSequence()
        .filter { !it.directory && it.bytes <= SnapshotAnalysisCache.MAX_BYTES && !it.name.endsWith(".pending") && SnapshotAnalysisCache.snapshotId(it.name) == snapshot.id }
        .mapNotNull { file ->
            try {
                val bytes = documents.read(file).use(SnapshotAnalysisCache::read)
                SnapshotAnalysisCache.verified(snapshot, file.name, bytes)?.let { it to bytes }
            } catch (failure: SnapshotLocationException) { throw failure }
            catch (_: IOException) { null }
        }.maxByOrNull { it.first }?.second

    override fun writeAnalysis(snapshot: Snapshot, bytes: ByteArray) {
        val metadataFiles = indexed()
        if (metadataFiles["${snapshot.id}.meta"]?.let { metadata(it, metadataFiles) } != snapshot) throw IOException("This snapshot was deleted or changed.")
        val completedAt = SnapshotAnalysisCache.validate(snapshot, bytes)
        val previous = readAnalysis(snapshot)
        if (previous != null && SnapshotAnalysisCache.validate(snapshot, previous) > completedAt) return
        val files = indexed()
        val name = SnapshotAnalysisCache.name(snapshot.id, bytes)
        val existing = files[name]
        if (existing != null) {
            if (!documents.read(existing).use(SnapshotAnalysisCache::read).contentEquals(bytes)) throw IOException("Conflicting snapshot analysis file.")
        } else {
            if (files.values.sumOf { it.bytes } + bytes.size > maxBytes) throw GalleryFullException()
            val target = documents.create(name, "application/octet-stream")
            var committed = false
            try {
                documents.write(target).use { it.write(bytes); it.syncSnapshotOutput() }
                if (!documents.read(target).use(SnapshotAnalysisCache::read).contentEquals(bytes)) throw IOException("Snapshot analysis verification failed.")
                committed = true
            } finally { if (!committed) runCatching { documents.delete(target) } }
        }
        files.values.filter { it.name != name && SnapshotAnalysisCache.snapshotId(it.name) == snapshot.id }.forEach(documents::delete)
    }
    override fun setPinned(id: String, pinned: Boolean) {
        require(SnapshotMetadata.idPattern.matches(id))
        val files = indexed()
        if (files["$id.meta"]?.directory != false) throw IOException("This snapshot was deleted.")
        val marker = files["$id.pin"]
        if (marker?.directory == true) throw IOException("The snapshot pin conflicts with a folder.")
        if (pinned && marker == null) {
            val created = documents.create("$id.pin", "application/octet-stream")
            var committed = false
            try { documents.write(created).use { it.syncSnapshotOutput() }; committed = true }
            finally { if (!committed) runCatching { documents.delete(created) } }
        } else if (!pinned && marker != null) documents.delete(marker)
    }
    override fun save(bitmap: Bitmap, capturedAt: Long, stillAccepted: () -> Boolean): Snapshot? {
        val stage = SnapshotDiskStore(staging)
        stage.deleteAll()
        try {
            val snapshot = stage.save(bitmap, capturedAt, stillAccepted) ?: return null
            if (!stillAccepted()) return null
            importSnapshot(snapshot, { stage.openImage(snapshot.id) }, { stage.openImage(snapshot.id, true) })
            if (!stillAccepted()) { delete(snapshot.id); return null }
            return snapshot
        } finally { stage.deleteAll() }
    }
    override fun importSnapshot(snapshot: Snapshot, original: () -> InputStream, thumbnail: () -> InputStream): Boolean {
        require(SnapshotMetadata.idPattern.matches(snapshot.id))
        val files = indexed()
        val old = files["${snapshot.id}.meta"]?.let { metadata(it, files) }
        if (old != null) {
            if (old.captureRecord().copy(pinned = snapshot.pinned) != snapshot.captureRecord() || original().use { copySnapshotBytes(it, null) } != openImage(snapshot.id).use { copySnapshotBytes(it, null) } ||
                thumbnail().use { copySnapshotBytes(it, null) } != openImage(snapshot.id, true).use { copySnapshotBytes(it, null) })
                throw IOException("A different snapshot already uses this identifier in the chosen folder.")
            setPinned(snapshot.id, snapshot.pinned)
            if (snapshot.libraryRevision > 0) writeLibraryState(snapshot)
            return false
        }
        val names = listOf("${snapshot.id}.jpg", "${snapshot.id}.thumb.jpg", "${snapshot.id}.meta")
        if (names.any { it in files } || "${snapshot.id}.pin" in files) throw IOException("The chosen folder has an incomplete copy. Finish its previous move in Settings.")
        if (files.values.sumOf { it.bytes } + snapshot.sizeBytes + 4096L > maxBytes) throw GalleryFullException()
        val created = mutableListOf<SnapshotDocument>()
        var committed = false
        try {
            fun copy(name: String, source: () -> InputStream): SnapshotDigest {
                val target = documents.create(name, "image/jpeg").also { created += it }
                val digest = source().use { input -> documents.write(target).use { output -> copySnapshotBytes(input, output).also { output.syncSnapshotOutput() } } }
                if (digest != documents.read(target).use { copySnapshotBytes(it, null) }) throw IOException("The copied snapshot failed verification.")
                return digest
            }
            val a = copy(names[0], original); val b = copy(names[1], thumbnail)
            if (a.bytes + b.bytes != snapshot.sizeBytes) throw IOException("The snapshot changed size while moving.")
            val meta = documents.create(names[2], "application/octet-stream").also { created += it }
            documents.write(meta).use { it.write(SnapshotMetadata.encode(snapshot)); it.syncSnapshotOutput() }
            if (SnapshotMetadata.decode(meta.name, documents.read(meta).use { it.readBytesLimited(4096) }) != snapshot.captureRecord().copy(pinned = false)) throw IOException("The copied snapshot metadata failed verification.")
            if (snapshot.pinned) {
                val marker = documents.create("${snapshot.id}.pin", "application/octet-stream").also { created += it }
                documents.write(marker).use { it.syncSnapshotOutput() }
            }
            if (snapshot.libraryRevision > 0) writeLibraryState(snapshot)
            committed = true
            return true
        } finally { if (!committed) created.asReversed().forEach { runCatching { documents.delete(it) } } }
    }
    override fun delete(id: String) {
        require(SnapshotMetadata.idPattern.matches(id))
        val files = indexed()
        listOf("$id.meta", "$id.jpg", "$id.thumb.jpg", "$id.pin").forEach { files[it]?.let(documents::delete) }
        files.values.filter { SnapshotAnalysisCache.snapshotId(it.name) == id || SnapshotLibraryState.snapshotId(it.name) == id }.forEach(documents::delete)
    }
    override fun deleteAll() { documents.list().filter { !it.directory && SnapshotMetadata.ownedFile(it.name) }.forEach(documents::delete) }
    override fun cleanup(now: Long) {
        val files = indexed()
        val valid = HashSet<String>()
        files.values.filter { it.name.endsWith(".meta") && SnapshotMetadata.ownedFile(it.name) }.forEach { file ->
            val snapshot = metadata(file, files)
            if (snapshot != null && isCurrent(snapshot, now) && files["${snapshot.id}.jpg"] != null && files["${snapshot.id}.thumb.jpg"] != null) valid += snapshot.id
            else if (snapshot != null) delete(snapshot.id) else documents.delete(file)
        }
        documents.list().filter { !it.directory && SnapshotMetadata.ownedFile(it.name) && it.modified in 1..(now - 60L * 60L * 1000L) }.forEach { file ->
            val id = SnapshotLibraryState.snapshotId(file.name) ?: SnapshotAnalysisCache.snapshotId(file.name) ?: file.name.removeSuffix(".pending").removeSuffix(".thumb.jpg").removeSuffix(".jpg").removeSuffix(".meta").removeSuffix(".pin")
            if (id !in valid) documents.delete(file)
        }
    }
}

private fun OutputStream.syncSnapshotOutput() {
    flush()
    // Android's local document provider returns an AutoCloseOutputStream derived
    // from FileOutputStream. Flush it to storage before source copies are removed.
    if (this is FileOutputStream) fd.sync()
}

private fun InputStream.readBytesLimited(limit: Int): ByteArray {
    val bytes = ByteArray(limit + 1)
    var count = 0
    while (count < bytes.size) {
        val read = readSnapshotChunk(bytes, count)
        if (read < 0) break
        count += read
    }
    if (count > limit) throw IOException("Snapshot metadata is too large.")
    return bytes.copyOf(count)
}

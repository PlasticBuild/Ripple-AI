package com.plasticbuild.ripple

import android.content.Context
import android.content.ContextWrapper
import android.content.SharedPreferences
import android.util.AtomicFile
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.io.IOException
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicLong

/** Local content namespaces. Selection commits only after LumoSupport durably retires the old owner. */
object WorkspaceStore {
    const val ENABLED_KEY = "workspaces_enabled"
    private const val SELECTED_KEY = "workspace_selected_id"
    private const val MAX_WORKSPACES = 20
    private val catalogLock = Any()
    private val namespaceLocks = ConcurrentHashMap<String, Mutex>()
    private val revision = AtomicLong()
    private val current = MutableStateFlow(WorkspaceState())
    val state = current.asStateFlow()
    internal val transition = Mutex()

    /** This marker is used only by content stores, never supplied to runtime/lifecycle APIs. */
    private class BoundContext(base: Context, val owner: WorkspaceId) : ContextWrapper(base) {
        override fun getApplicationContext(): Context = this
    }

    fun base(context: Context): Context = if (context is BoundContext) context.baseContext else context.applicationContext ?: context
    private fun global(context: Context) = base(context).getSharedPreferences("circle_custom", Context.MODE_PRIVATE)
    fun enabled(context: Context): Boolean = global(context).getBoolean(ENABLED_KEY, false)
    fun id(context: Context): WorkspaceId = if (context is BoundContext) context.owner else {
        if (!enabled(context)) WorkspaceId.DEFAULT else {
            val selected = try { WorkspaceId(global(context).getString(SELECTED_KEY, "default") ?: "default") }
            catch (_: IllegalArgumentException) { throw IOException("The selected workspace is unavailable. Choose Default in Workspaces.") }
            requireAvailable(context, selected)
            selected
        }
    }
    fun bound(context: Context, owner: WorkspaceId = id(context)): Context {
        requireAvailable(context, owner)
        return if (context is BoundContext && context.owner == owner) context else BoundContext(base(context), owner)
    }

    /** Only workspace content policy/recovery preferences use this file; credentials remain global. */
    fun preferences(context: Context): SharedPreferences {
        val owner = id(context)
        requireAvailable(context, owner)
        return base(context).getSharedPreferences(if (owner == WorkspaceId.DEFAULT) "circle_custom" else "workspace_${owner.value}", Context.MODE_PRIVATE)
    }
    /** Serialize durable policy/pointer writes with the catalog tombstone; late callbacks cannot recreate settings. */
    internal fun editPreferences(context: Context, change: (SharedPreferences.Editor) -> Unit): Boolean = synchronized(catalogLock) {
        val edit = preferences(context).edit()
        change(edit)
        if (!edit.commit()) throw IOException("Workspace settings couldn't be saved. Try again.")
        true
    }
    fun directory(context: Context): File {
        val owner = id(context)
        requireAvailable(context, owner)
        if (owner == WorkspaceId.DEFAULT) return base(context).noBackupFilesDir
        return namedDirectory(context, owner)
    }
    fun chatRoot(context: Context) = File(directory(context), "lumo-chats")
    fun memoryFile(context: Context) = File(directory(context), "user-memory.json")
    internal fun backupRecords(context: Context): List<WorkspaceRecord> = synchronized(catalogLock) {
        listOf(WorkspaceRecord(WorkspaceId.DEFAULT, "Default", 0)) + readCatalog(context).filterNot { it.deleting }
    }
    /** Restore missing namespaces only. Existing names, selection and workspace enablement are kept. */
    internal fun restoreBackupRecords(context: Context, records: List<WorkspaceRecord>, dryRun: Boolean = false) = synchronized(catalogLock) {
        require(records.map { it.id }.distinct().size == records.size)
        val before = readCatalog(context)
        require(records.none { row -> before.any { it.id == row.id && it.deleting } }) { "A backup workspace is being deleted. Try again later." }
        val additions = mutableListOf<WorkspaceRecord>()
        records.filter { it.id != WorkspaceId.DEFAULT && before.none { old -> old.id == it.id } }.forEach { row ->
            var name = validateName(row.name)
            var suffix = 1
            while ((before + additions).any { it.name.equals(name, true) }) {
                name = row.name.take(28) + " (restored ${suffix++})"
            }
            additions += row.copy(name = name, deleting = false)
        }
        require(before.size + additions.size <= MAX_WORKSPACES) { "Not enough workspace slots to restore this backup." }
        if (!dryRun && additions.isNotEmpty()) { writeCatalog(context, before + additions); publish(context) }
    }
    fun historyRoots(context: Context): List<File> = synchronized(catalogLock) {
        listOf(File(base(context).noBackupFilesDir, "lumo-chats")) + readCatalog(context).map { File(namedDirectory(context, it.id), "lumo-chats") }
    }
    fun isSelected(context: Context): Boolean = runCatching { id(context) == id(base(context)) }.getOrDefault(false)
    internal fun publishIfSelected(context: Context, action: () -> Unit) = synchronized(catalogLock) {
        val owner = id(context)
        if (isSelected(context) && current.value.active == owner) action()
    }
    fun requireAvailable(context: Context, owner: WorkspaceId = id(context)) {
        if (owner == WorkspaceId.DEFAULT) return
        synchronized(catalogLock) {
            if (readCatalog(context).none { it.id == owner && !it.deleting })
                throw IOException("This workspace is no longer available. Choose another workspace.")
        }
    }

    /** Capture before suspension and serialize disk access against deletion of this namespace. */
    internal suspend fun <T> withAccess(context: Context, action: suspend (Context) -> T): T {
        val owner = id(context)
        val captured = BoundContext(base(context), owner)
        val namespace = base(context).noBackupFilesDir.absolutePath + ":" + owner.value
        val mutex = namespaceLocks.getOrPut(namespace) { Mutex() }
        return mutex.withLock {
            requireAvailable(captured, owner)
            action(captured)
        }
    }

    suspend fun refresh(context: Context) = withContext(Dispatchers.IO) {
        try { publish(context) }
        catch (failure: Exception) {
            current.value = current.value.copy(error = failure.message ?: "Workspaces couldn't be read.")
        }
    }

    suspend fun create(context: Context, name: String): WorkspaceId = withContext(Dispatchers.IO) {
        synchronized(catalogLock) {
            val label = validateName(name)
            val entries = readCatalog(context)
            if (entries.size >= MAX_WORKSPACES) throw IOException("Keep up to $MAX_WORKSPACES workspaces. Delete an unused workspace first.")
            if (entries.any { it.name.equals(label, true) }) throw IOException("Choose a different workspace name.")
            val owner = WorkspaceId(UUID.randomUUID().toString())
            writeCatalog(context, entries + WorkspaceRecord(owner, label, System.currentTimeMillis()))
            publish(context)
            owner
        }
    }

    suspend fun rename(context: Context, owner: WorkspaceId, name: String) = withContext(Dispatchers.IO) {
        require(owner != WorkspaceId.DEFAULT) { "Default cannot be renamed." }
        synchronized(catalogLock) {
            val label = validateName(name)
            val entries = readCatalog(context)
            if (entries.none { it.id == owner && !it.deleting }) throw IOException("This workspace is unavailable.")
            if (entries.any { it.id != owner && it.name.equals(label, true) }) throw IOException("Choose a different workspace name.")
            writeCatalog(context, entries.map { if (it.id == owner) it.copy(name = label) else it })
            publish(context)
        }
    }

    /** Root/session coordinator calls only after the old session has been durably saved. */
    internal suspend fun commitSelection(context: Context, selection: WorkspaceSelection) = withContext(Dispatchers.IO) {
        synchronized(catalogLock) {
            requireAvailable(context, selection.id)
            val preferences = global(context)
            val beforeEnabled = preferences.all[ENABLED_KEY]
            val beforeSelected = preferences.all[SELECTED_KEY]
            if (!preferences.edit().putBoolean(ENABLED_KEY, selection.enabled).putString(SELECTED_KEY, selection.id.value).commit()) {
                // SharedPreferences updates memory before reporting disk failure. Restore that view too.
                val rollback = preferences.edit()
                if (beforeEnabled is Boolean) rollback.putBoolean(ENABLED_KEY, beforeEnabled) else rollback.remove(ENABLED_KEY)
                if (beforeSelected is String) rollback.putString(SELECTED_KEY, beforeSelected) else rollback.remove(SELECTED_KEY)
                rollback.commit()
                throw IOException("The workspace selection couldn't be saved. Your current chat is kept.")
            }
            revision.incrementAndGet()
            // Session/UI retirement precedes publishing the new selected owner.
        }
    }

    /** The coordinator first switches active deletion targets to Default. Never delete the legacy root. */
    internal suspend fun delete(context: Context, owner: WorkspaceId) = withContext(Dispatchers.IO) {
        require(owner != WorkspaceId.DEFAULT) { "Default cannot be deleted." }
        val app = base(context)
        namespaceLocks.getOrPut(app.noBackupFilesDir.absolutePath + ":" + owner.value) { Mutex() }.withLock {
            synchronized(catalogLock) {
                if (id(app) == owner) throw IOException("Switch to another workspace before deleting this one.")
                val entries = readCatalog(app)
                if (entries.none { it.id == owner }) return@withLock
                writeCatalog(app, entries.map { if (it.id == owner) it.copy(deleting = true) else it })
                val target = namedDirectory(app, owner)
                // Preflight every member before removing anything. No symlink or label-derived traversal.
                val files = if (target.exists()) target.walkBottomUp().toList() else emptyList()
                if (files.any { it.canonicalFile != it.absoluteFile || !it.absoluteFile.toPath().startsWith(target.toPath()) })
                    throw IOException("Workspace storage has an unexpected link. Existing files are kept.")
                for (file in files) if (file.exists() && !file.delete()) throw IOException("Workspace cleanup is incomplete. Retry Delete.")
                // An empty newly created workspace may never have written a preferences file.
                if (!app.getSharedPreferences("workspace_${owner.value}", Context.MODE_PRIVATE).edit().clear().commit() ||
                    !app.deleteSharedPreferences("workspace_${owner.value}")) throw IOException("Workspace settings couldn't be removed. Retry Delete.")
                if (global(app).getString(SELECTED_KEY, "default") == owner.value &&
                    !global(app).edit().putString(SELECTED_KEY, "default").commit()) throw IOException("Workspace selection cleanup couldn't be saved.")
                writeCatalog(app, readCatalog(app).filterNot { it.id == owner })
                revision.incrementAndGet()
                publish(app)
            }
        }
    }

    private fun namedDirectory(context: Context, owner: WorkspaceId): File {
        require(owner != WorkspaceId.DEFAULT)
        val base = base(context).noBackupFilesDir.canonicalFile
        val target = File(File(base, "workspaces"), owner.value).absoluteFile
        if (target.canonicalFile != target || !target.toPath().startsWith(File(base, "workspaces").toPath()))
            throw IOException("Invalid workspace storage location.")
        return target
    }
    private fun catalogFile(context: Context) = File(base(context).noBackupFilesDir, "workspaces/catalog.json")
    private fun readCatalog(context: Context): List<WorkspaceRecord> {
        val file = catalogFile(context)
        if (!file.exists() && !File(file.path + ".bak").exists()) return emptyList()
        val bytes = AtomicFile(file).openRead().use { input ->
            val output = java.io.ByteArrayOutputStream()
            val buffer = ByteArray(4096)
            while (true) { val count = input.read(buffer); if (count < 0) break
                if (output.size() + count > 65536) throw IOException("Workspace catalog is too large.")
                output.write(buffer, 0, count)
            }
            output.toByteArray()
        }
        val json = JSONObject(bytes.toString(Charsets.UTF_8))
        require(json.getInt("version") == 1) { "Unsupported workspace catalog." }
        val rows = json.getJSONArray("workspaces")
        require(rows.length() <= MAX_WORKSPACES)
        return (0 until rows.length()).map { i ->
            val row = rows.getJSONObject(i)
            WorkspaceRecord(WorkspaceId(row.getString("id")), validateName(row.getString("name")), row.getLong("createdAt"), row.optBoolean("deleting", false))
                .also { require(it.id != WorkspaceId.DEFAULT) }
        }.also {
            require(it.map { row -> row.id }.distinct().size == it.size)
            require(it.map { row -> row.name.lowercase(java.util.Locale.ROOT) }.distinct().size == it.size)
        }
    }
    private fun writeCatalog(context: Context, rows: List<WorkspaceRecord>) {
        val file = catalogFile(context)
        if (!file.parentFile.isDirectory && !file.parentFile.mkdirs()) throw IOException("Workspace storage couldn't be created.")
        val json = JSONObject().put("version", 1).put("workspaces", JSONArray().apply {
            rows.forEach { put(JSONObject().put("id", it.id.value).put("name", it.name).put("createdAt", it.createdAt).put("deleting", it.deleting)) }
        })
        val atomic = AtomicFile(file)
        val output = atomic.startWrite()
        try { output.write(json.toString().toByteArray(Charsets.UTF_8)); atomic.finishWrite(output) }
        catch (failure: Throwable) { atomic.failWrite(output); throw failure }
    }
    private fun publish(context: Context) = synchronized(catalogLock) {
        val app = base(context)
        val enabled = enabled(app)
        val selected = try { WorkspaceId(global(app).getString(SELECTED_KEY, "default") ?: "default") }
        catch (_: IllegalArgumentException) { throw IOException("Invalid workspace selection. Choose Default.") }
        // Off with no catalog is a read-only legacy path and creates no files.
        val records = synchronized(catalogLock) { readCatalog(app) }
        val unavailable = enabled && selected != WorkspaceId.DEFAULT && records.none { it.id == selected && !it.deleting }
        current.value = WorkspaceState(enabled, selected,
            listOf(WorkspaceRecord(WorkspaceId.DEFAULT, "Default", 0)) + records,
            revision.get(), if (unavailable) "The selected workspace is unavailable. Choose Default." else null)
    }
    internal fun validateName(name: String): String = name.trim().also {
        require(it.length in 1..40 && it.none { character -> character.isISOControl() }) { "Use a name of 1–40 characters without line breaks." }
        require(!it.equals("Default", true)) { "Choose a name other than Default." }
    }
}

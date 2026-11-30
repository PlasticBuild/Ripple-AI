/* Original project: AKS-Labs. PlasticBuild additions, GPL-3.0-or-later. */
package com.plasticbuild.ripple

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.util.AtomicFile
import android.util.Base64
import com.plasticbuild.ripple.data.RecentlyDeletedSettings
import com.plasticbuild.ripple.data.SnapshotCleanupJob
import com.google.gson.stream.JsonReader
import com.google.gson.stream.JsonWriter
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.delay
import java.io.File
import java.io.IOException
import java.io.OutputStream
import java.io.OutputStreamWriter
import java.util.UUID
import java.util.concurrent.atomic.AtomicLong

data class ChatSummary(
    val id: String, val title: String, val createdAt: Long, val updatedAt: Long,
    val preview: String, val imageCount: Int, val messageCount: Int = 0, val provider: String = "lumo", val origin: String = ChatOrigin.APP,
    val pinned: Boolean = false, val workspaceId: WorkspaceId = WorkspaceId.DEFAULT, val noLearning: Boolean = false,
) { val hasImages: Boolean get() = imageCount > 0 }

data class DeletedChat(val chat: ChatSummary, val deletedAt: Long)

/** Completed removals are exposed so live sessions can retire them even after a partial failure. */
internal class ChatHistoryDeletionException(val removedIds: Set<String>, cause: IOException) :
    IOException(cause.message ?: "Some conversations couldn't be deleted. Try again.", cause)

internal data class StoredLumoChat(
    val id: String, val title: String, val createdAt: Long, val updatedAt: Long,
    val messages: List<LumoMessage>, val draft: String = "", val provider: String = "lumo", val origin: String = ChatOrigin.APP,
    val workspaceId: WorkspaceId = WorkspaceId.DEFAULT, val noLearning: Boolean = false,
    val ghost: Boolean = false, val mergedFrom: List<String> = emptyList(),
    val draftAttachments: List<LumoAttachment> = emptyList(),
)

/** Local chat history only. Loading or saving never starts a model or network request. */
object ChatHistoryStore {
    private const val RETENTION_KEY = "lumo_history_days"
    private const val SAVING_KEY = "chat_history_saving"
    internal const val MAX_STORAGE_BYTES = 512L * 1024L * 1024L
    private const val MAX_MANIFEST_BYTES = 24L * 1024L * 1024L
    private const val RESIDENT_ATTACHMENT_BYTES = 24L * 1024L * 1024L
    private const val MAX_IMAGE_BYTES = 3 * 1024 * 1024
    private const val MAX_TOOLS = 8
    private const val MAX_TOOL_NAME = 80
    private val chatId = Regex("[a-f0-9]{8}-[a-f0-9]{4}-[a-f0-9]{4}-[a-f0-9]{4}-[a-f0-9]{12}")
    private val imageId = Regex("[a-f0-9]{64}\\.jpg")
    private val pdfId = Regex("[a-f0-9]{64}\\.pdf")
    private val documentId = Regex("[a-f0-9]{64}\\.document")
    private val lock = Mutex()
    private val organizationLock = Mutex()
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val deletedByWorkspace = java.util.concurrent.ConcurrentHashMap<String, MutableSet<String>>()
    private fun workspaceKey(context: Context) = WorkspaceStore.base(context).noBackupFilesDir.absolutePath + ":" + WorkspaceStore.id(context).value
    private fun deleted(context: Context) = deletedByWorkspace.getOrPut(workspaceKey(context)) { java.util.concurrent.ConcurrentHashMap.newKeySet<String>() }
    internal fun browserOwnerAvailable(context: Context, id: String) = id !in deleted(context)
    private val globalGeneration = AtomicLong()
    private val generations = java.util.concurrent.ConcurrentHashMap<String, AtomicLong>()
    private fun generation(context: Context) = generations.getOrPut(workspaceKey(context)) { AtomicLong() }
    private val mutableChats = MutableStateFlow<List<ChatSummary>>(emptyList())
    private val mutableDeletedChats = MutableStateFlow<List<DeletedChat>>(emptyList())
    private val mutableUndoIds = MutableStateFlow<List<String>>(emptyList())
    val recentlyDeleted = mutableDeletedChats.asStateFlow()
    val undoableDeleted = mutableUndoIds.asStateFlow()
    private val mutableStatus = MutableStateFlow<String?>(null)
    private val mutableOrganization = MutableStateFlow(ChatOrganizationProgress())
    private fun setStatus(context: Context, value: String?) { WorkspaceStore.publishIfSelected(context) { mutableStatus.value = value } }
    private val organizationByWorkspace = java.util.concurrent.ConcurrentHashMap<String, ChatOrganizationProgress>()
    private fun organizationValue(context: Context) = organizationByWorkspace[workspaceKey(context)] ?: ChatOrganizationProgress()
    private fun setOrganization(context: Context, value: ChatOrganizationProgress) { organizationByWorkspace[workspaceKey(context)] = value; WorkspaceStore.publishIfSelected(context) { mutableOrganization.value = value } }
    val chats = mutableChats.asStateFlow()
    val status = mutableStatus.asStateFlow()
    val organization = mutableOrganization.asStateFlow()

    internal fun clearVisibleState() { mutableDeletedChats.value = emptyList(); mutableUndoIds.value = emptyList(); mutableChats.value = emptyList(); mutableStatus.value = null; mutableOrganization.value = ChatOrganizationProgress() }

    @JvmStatic fun retentionDays(context: Context): Int =
        RetentionChoices.normalize(WorkspaceStore.preferences(context).getInt(RETENTION_KEY, 30))

    fun savingEnabled(context: Context) = WorkspaceStore.preferences(context).getBoolean(SAVING_KEY, true)
    fun setSavingEnabled(context: Context, enabled: Boolean) {
        if (!enabled) invalidatePendingSaves(context)
        WorkspaceStore.editPreferences(context) { it.putBoolean(SAVING_KEY, enabled) }
    }
    internal fun invalidatePendingSaves() { globalGeneration.incrementAndGet() }
    internal fun invalidatePendingSaves(context: Context) { generation(context).incrementAndGet() }

    @JvmStatic fun setRetentionDays(context: Context, days: Int): Job {
        require(RetentionChoices.validDays(days)) { "Choose 1–90 days or forever" }
        val app = WorkspaceStore.bound(context)
        WorkspaceStore.editPreferences(app) { it.putInt(RETENTION_KEY, days) }
        return scope.launch { runCatching { refresh(app) }.onFailure { setStatus(app, it.message) } }
    }

    suspend fun refresh(context: Context) = WorkspaceStore.withAccess(context) { context -> withContext(Dispatchers.IO) {
        val app = context.applicationContext
        SnapshotCleanupJob.ensure(WorkspaceStore.base(app))
        ChatHistoryOptimizer.ensure(WorkspaceStore.base(app))
        lock.withLock {
            cleanup(app)
            upgradeMetadata(app)
            publish(app)
        }
    }
    }

    /** The caller snapshots completed messages; streaming text is not repeatedly written to disk. */
    internal suspend fun save(context: Context, chat: StoredLumoChat) {
        if (chat.ghost) return
        val captured = WorkspaceStore.bound(context, chat.workspaceId)
        val acceptedGeneration = generation(captured).get()
        val acceptedGlobalGeneration = globalGeneration.get()
        return WorkspaceStore.withAccess(captured) { context ->
        if (!ProviderPolicy.historyEnabled(context, chat.provider)) return@withAccess
        validate(chat)
        // Do not hold UI bitmaps while a save waits for storage. Strings are immutable.
        val snapshot = chat.copy(messages = chat.messages.map { message -> message.copy(
            attachments = message.attachments.map { attachment -> attachment.copy(
                images = attachment.images.map { image -> image.copy(preview = null) }) }) },
            draftAttachments = chat.draftAttachments.map { attachment -> attachment.copy(
                images = attachment.images.map { it.copy(preview = null) }) })
        val app = context.applicationContext
        withContext(Dispatchers.IO) {
            SnapshotCleanupJob.ensure(WorkspaceStore.base(app))
            ChatHistoryOptimizer.ensure(WorkspaceStore.base(app))
            lock.withLock {
                if ((acceptedGeneration != generation(context).get() || acceptedGlobalGeneration != globalGeneration.get()) || snapshot.id in deleted(context) || ChatRecoveryMetadata.marked(folder(app, snapshot.id)) || File(trashRoot(app), snapshot.id).exists() || !ProviderPolicy.historyEnabled(app, snapshot.provider)) return@withLock
                cleanup(app, keepId = snapshot.id)
                val folder = folder(app, snapshot.id)
                val existing = summary(ChatManifest.selected(folder))
                if (existing == null && snapshot.noLearning) ChatLearningPolicy.initializeExcluded(app, snapshot.id)
                val oldMetadata = existing?.let { ChatMetadataCache.read(folder, it) }
                // A slower earlier request must not overwrite a newer saved conversation.
                if (existing != null && existing.updatedAt > snapshot.updatedAt) return@withLock
                if (snapshot.messages.isEmpty() && snapshot.draft.isBlank() && snapshot.draftAttachments.isEmpty()) {
                    if (folder.exists()) removeFolder(app, folder, clearBrowser = false)
                    publish(app)
                    return@withLock
                }
                if (!folder.isDirectory && !folder.mkdirs()) throw IOException("Could not create local chat history.")
                val created = mutableListOf<File>()
                var committed = false
                try {
                    suspend fun persistAttachments(attachments: List<LumoAttachment>): List<SavedAttachment> = attachments.map { attachment ->
                        currentCoroutineContext().ensureActive()
                        SavedAttachment(attachment.name, attachment.text, attachment.images.map { image ->
                            currentCoroutineContext().ensureActive()
                            val name = hash(image.jpeg) + ".jpg"
                            val target = File(folder, name)
                            val expected = decodedLength(image.jpeg)
                            if (expected !in 1..MAX_IMAGE_BYTES) throw IOException("This chat contains an image that is too large.")
                            if (!target.isFile || target.length() != expected.toLong()) {
                                if (storageUsedBytes(app) + expected > MAX_STORAGE_BYTES) throw full()
                                val bytes = try { Base64.decode(image.jpeg, Base64.DEFAULT) }
                                catch (_: IllegalArgumentException) { throw IOException("This chat contains an unreadable image.") }
                                if (bytes.size != expected) throw IOException("This chat contains an unreadable image.")
                                val imageFile = AtomicFile(target)
                                val out = imageFile.startWrite()
                                try { out.write(bytes); imageFile.finishWrite(out) }
                                catch (failure: Throwable) { imageFile.failWrite(out); throw failure }
                                created += target
                            }
                            SavedImage(name, expected)
                        },attachment.pdf?.let { pdf -> savePdf(app,folder,pdf,created) },
                            attachment.document?.let { document -> saveDocument(app,folder,document,created) })
                    }
                    val persisted = snapshot.messages.map { message ->
                        currentCoroutineContext().ensureActive()
                        SavedMessage(message.id, message.role, message.text, message.displayText,
                            persistAttachments(message.attachments), message.tools, message.request, message.selectedTextReference, message.taskPlan, message.taskPlanTaskId, message.responseRegeneration, message.replySource, message.queuedParts, message.createdAt)
                    }
                    val persistedDraft = persistAttachments(snapshot.draftAttachments)
                    val header = header(snapshot)
                    val manifest = ChatManifest.selected(folder)
                    val allowed = minOf(MAX_MANIFEST_BYTES,
                        MAX_STORAGE_BYTES - storageUsedBytes(app) + manifest.length())
                    if (allowed <= 0L) throw full()
                    val atomic = AtomicFile(manifest)
                    val out = atomic.startWrite()
                    var encoded: OutputStream? = null
                    try {
                        val stream = ChatManifest.encoded(manifest, LimitedOutput(out, allowed))
                        encoded = stream
                        val writer = JsonWriter(OutputStreamWriter(LimitedOutput(stream, MAX_MANIFEST_BYTES), Charsets.UTF_8))
                        writer.setSerializeNulls(true)
                        writeManifest(writer, snapshot, header, persisted, persistedDraft)
                        writer.flush()
                        ChatManifest.finish(stream)
                        currentCoroutineContext().ensureActive()
                        if (snapshot.id in deleted(context) || (acceptedGeneration != generation(context).get() || acceptedGlobalGeneration != globalGeneration.get()) || !ProviderPolicy.historyEnabled(app, snapshot.provider)) {
                            atomic.failWrite(out)
                            return@withLock
                        }
                        atomic.finishWrite(out)
                    } catch (failure: Throwable) { atomic.failWrite(out); throw failure }
                    finally { encoded?.let(ChatManifest::dispose) }
                    committed = true
                    if (manifest.name.endsWith(".gz")) AtomicFile(File(folder, "chat.json")).delete()
                    updateMetadata(app, folder, header, snapshot.messages.map { message ->
                        ChatMetadataMessage(message.id, message.role, message.displayText,
                            message.attachments.count { it.text != null && it.images.isEmpty() })
                    }, oldMetadata)
                    val retained = (persisted.flatMap { it.attachments } + persistedDraft).flatMap { item -> item.images.map { it.name }+listOfNotNull(item.pdf?.name,item.document?.name) }.toSet()
                    folder.listFiles()?.filter { (imageId.matches(it.name) || pdfId.matches(it.name) || documentId.matches(it.name)) && it.name !in retained }?.forEach { it.delete() }
                    setStatus(context, null)
                    publish(app)
                } catch (failure: IOException) {
                    setStatus(context, failure.message)
                    throw failure
                } catch (_: OutOfMemoryError) {
                    val failure = IOException("Not enough memory to save this chat. Existing history is unchanged.")
                    setStatus(context, failure.message)
                    throw failure
                } finally {
                    if (!committed) created.forEach { it.delete() }
                }
            }
        }
    
        Unit
        }
    }

    internal suspend fun load(context: Context, id: String): StoredLumoChat? {
        return WorkspaceStore.withAccess(context) { context ->
        var completed: StoredLumoChat? = null
        try {
            return@withAccess withContext(Dispatchers.IO) { loadOnIo(context, id).also { completed = it } }
        } catch (failure: Throwable) {
            // withContext can discard a fully decoded result when its caller is
            // cancelled during the return@withAccess dispatch. No UI owns those previews.
            completed?.let { it.messages.flatMap { message -> message.attachments } + it.draftAttachments }?.forEach { attachment ->
                attachment.images.forEach { image -> image.preview?.let { if (!it.isRecycled) it.recycle() } }
            }
            if (failure is OutOfMemoryError)
                throw IOException("Not enough memory to open this chat. Close the current screen search and try again.")
            throw failure
        }
    
        }
    }

    private suspend fun loadOnIo(context: Context, id: String, previewsEnabled: Boolean = true): StoredLumoChat? {
        checkId(id)
        val app = context.applicationContext
        return lock.withLock {
            cleanup(app)
            publish(app)
            val folder = folder(app, id)
            val manifest = ChatManifest.selected(folder)
            if (!manifest.isFile && !File(manifest.path + ".bak").isFile) return@withLock null
            if (manifestSize(manifest) > MAX_MANIFEST_BYTES) throw IOException("This saved chat is too large to open.")
            val saved = readManifest(manifest)
            if (saved.header.id != id) throw IOException("This saved chat could not be verified.")
            val presentation = ChatMetadataCache.read(folder, saved.header) ?: updateMetadata(app, folder,
                saved.header, metadataMessages(saved))
            val presentedHeader = ChatMetadataCache.apply(saved.header, presentation)
            publish(app)
            val allAttachments = saved.messages.flatMap { it.attachments } + saved.draftAttachments
            var memory = allAttachments.sumOf { attachment ->
                (attachment.text?.length?.toLong() ?: 0L) * 2L + attachment.images.sumOf { ((it.bytes + 2L) / 3L * 4L) * 2L }+(attachment.pdf?.bytes ?: 0)+(attachment.document?.bytes ?: 0)
            }
            if (memory > RESIDENT_ATTACHMENT_BYTES) throw IOException("This saved chat has too many attachments to open.")
            var imagesRemaining = allAttachments.sumOf { it.images.size }
            val previews = mutableListOf<Bitmap>()
            // Repeated sidecars share only immutable originals within this one locked load.
            // Bitmaps keep their existing independent viewer/discard lifetime and budget.
            val encodedImages = HashMap<SavedImage, String>()
            val pdfs = HashMap<SavedPdf, LumoPdf>()
            val documents = HashMap<SavedDocument, LumoDocument>()
            val owner = currentCoroutineContext()
            val checkCurrent = { owner.ensureActive() }
            try {
                suspend fun loadAttachment(attachment: SavedAttachment): LumoAttachment = LumoAttachment(
                    attachment.name, attachment.images.map { ref ->
                        currentCoroutineContext().ensureActive()
                        if (!imageId.matches(ref.name) || ref.bytes !in 1..MAX_IMAGE_BYTES) throw IOException("A saved chat image could not be verified.")
                        val file = File(folder, ref.name)
                        if (!file.isFile || file.length() != ref.bytes.toLong()) throw IOException("A saved chat image is missing. Your other chats are unchanged.")
                        var bytes: ByteArray? = null
                        val encoded = encodedImages[ref] ?: run {
                            val original = file.inputStream().use { ChatStorageStreams.readExact(it, ref.bytes, checkCurrent) }
                            bytes = original
                            Base64.encodeToString(original, Base64.NO_WRAP).also { value ->
                                if (ChatStorageStreams.encodedImageDigest(value, checkCurrent) + ".jpg" != ref.name)
                                    throw IOException("A saved chat image could not be verified.")
                                encodedImages[ref] = value
                            }
                        }
                        val preview = if (previewsEnabled) decodePreview(bytes ?: file.inputStream().use {
                            ChatStorageStreams.readExact(it, ref.bytes, checkCurrent)
                        }, (RESIDENT_ATTACHMENT_BYTES - memory) / maxOf(1, imagesRemaining)) else null
                        imagesRemaining--
                        if (preview != null) { previews += preview; memory += preview.allocationByteCount.toLong() }
                        LumoImage(encoded, preview)
                    }, attachment.text,attachment.pdf?.let { reference ->
                        pdfs.getOrPut(reference) { loadPdf(folder, reference, checkCurrent) }
                    },attachment.document?.let { reference ->
                        documents.getOrPut(reference) { loadDocument(folder, reference, checkCurrent) }
                    })
                val messages = saved.messages.map { message -> LumoMessage(
                    message.role, message.text, message.attachments.map { loadAttachment(it) }, message.displayText, message.id, message.tools, message.request, message.selectedTextReference, message.taskPlan, message.taskPlanTaskId, message.responseRegeneration, message.replySource, message.queuedParts, message.createdAt)
                }
                val draftAttachments = saved.draftAttachments.map { loadAttachment(it) }
                StoredLumoChat(id, presentedHeader.title, saved.header.createdAt, saved.header.updatedAt, messages, saved.draft, saved.header.provider, saved.header.origin, workspaceId = WorkspaceStore.id(app),
                    noLearning = ChatLearningPolicy.excluded(app, id), mergedFrom = saved.mergedFrom, draftAttachments = draftAttachments)
            } catch (_: OutOfMemoryError) {
                previews.forEach { it.recycle() }
                throw IOException("Not enough memory to open this chat. Close the current screen search and try again.")
            } catch (failure: Throwable) { previews.forEach { it.recycle() }; throw failure }
        }
    }

    internal suspend fun listForMaintenance(context: Context): List<ChatSummary> = WorkspaceStore.withAccess(context) { captured ->
        withContext(Dispatchers.IO) { lock.withLock {
            root(captured).listFiles().orEmpty().filter { it.isDirectory && chatId.matches(it.name) }
                .mapNotNull { directory -> summary(ChatManifest.selected(directory))?.takeIf { it.id == directory.name }
                    ?.copy(workspaceId = WorkspaceStore.id(captured), noLearning = ChatLearningPolicy.excluded(captured, directory.name)) }
        } }
    }

    internal suspend fun loadForMaintenance(context: Context, id: String): StoredLumoChat? = WorkspaceStore.withAccess(context) { context ->
        withContext(Dispatchers.IO) { loadOnIo(context, id, previewsEnabled = false) }
    }

    /** Search only the visible transcript; never materialize private attachment bytes or hidden prompts. */
    internal suspend fun readForSearch(context: Context, id: String): ChatSearch.Transcript? = WorkspaceStore.withAccess(context) { captured ->
        withContext(Dispatchers.IO) { lock.withLock {
            checkId(id)
            if (id in deleted(captured)) return@withLock null
            val folder = folder(captured, id)
            val manifest = ChatManifest.selected(folder)
            if (!ChatManifest.exists(manifest)) return@withLock null
            if (manifestSize(manifest) > MAX_MANIFEST_BYTES) throw IOException("This saved chat is too large to search.")
            try {
                JsonReader(ChatManifest.open(manifest).reader(Charsets.UTF_8).buffered()).use { reader ->
                    reader.beginObject()
                    val header = readHeader(reader)
                    if (header.id != id) throw IOException("This saved chat could not be verified.")
                    val pinned = ChatPinMetadata.pinned(folder)
                    val days = ProviderPolicy.historyRetentionDays(captured, header.provider)
                    if (!pinned && days > 0 && ChatRecoveryMetadata.activityTime(folder, header.updatedAt) <= System.currentTimeMillis() - days * 86_400_000L)
                        return@use null
                    val messages = mutableListOf<ChatSearch.TextMessage>()
                    var foundMessages = false
                    while (reader.hasNext()) {
                        currentCoroutineContext().ensureActive()
                        if (reader.nextName() != "messages") { reader.skipValue(); continue }
                        if (foundMessages) throw IOException("Duplicate saved messages.")
                        foundMessages = true
                        reader.beginArray()
                        while (reader.hasNext()) {
                            currentCoroutineContext().ensureActive()
                            if (messages.size >= 80) throw IOException("Too many saved messages.")
                            reader.beginObject()
                            var messageId = ""; var role = ""; var display: String? = null
                            while (reader.hasNext()) when (reader.nextName()) {
                                "id" -> messageId = reader.nextString()
                                "role" -> role = reader.nextString()
                                "displayText" -> display = reader.optionalString()
                                else -> reader.skipValue()
                            }
                            reader.endObject()
                            if (messageId.isBlank() || messageId.length > 100 || role !in setOf("user", "assistant") ||
                                (display?.length ?: 0) > 256000) throw IOException("Invalid saved message.")
                            messages += ChatSearch.TextMessage(messageId, messages.size, role, display.orEmpty())
                        }
                        reader.endArray()
                    }
                    reader.endObject()
                    if (!foundMessages || messages.size != header.messageCount || messages.map { it.id }.toSet().size != messages.size ||
                        reader.peek() != com.google.gson.stream.JsonToken.END_DOCUMENT) throw IOException("The saved chat is incomplete.")
                    val summary = ChatMetadataCache.apply(header, ChatMetadataCache.read(folder, header)).copy(
                        pinned = pinned, workspaceId = WorkspaceStore.id(captured), noLearning = ChatLearningPolicy.excluded(captured, id))
                    ChatSearch.Transcript(summary, messages)
                }
            } catch (cancelled: kotlinx.coroutines.CancellationException) { throw cancelled }
            catch (failure: IOException) { throw failure }
            catch (_: OutOfMemoryError) { throw IOException("Not enough memory to search this chat.") }
            catch (_: Exception) { throw IOException("This saved chat could not be searched.") }
        } }
    }

    internal suspend fun compress(context: Context, id: String): Long = WorkspaceStore.withAccess(context) { context -> withContext(Dispatchers.IO) {
        checkId(id)
        lock.withLock {
            if (id in deleted(context)) 0L else ChatManifest.compress(folder(context.applicationContext, id))
        }
    }
    }

    /** A finite, cancelable page-owned pass. It never loads photos or calls any AI. */
    suspend fun organizeVisible(context: Context) = WorkspaceStore.withAccess(context) { context -> withContext(Dispatchers.IO) {
        organizationLock.withLock {
            val app = context.applicationContext
            var failures = 0
            try {
                val candidates = lock.withLock {
                    val missing = ArrayList<String>()
                    var total = 0
                    for (directory in root(app).listFiles().orEmpty()) {
                        currentCoroutineContext().ensureActive()
                        if (!directory.isDirectory || !chatId.matches(directory.name)) continue
                        val header = summary(ChatManifest.selected(directory))?.takeIf { it.id == directory.name } ?: continue
                        total++
                        if (ChatMetadataCache.read(directory, header) == null) missing += header.id
                    }
                    setOrganization(context, ChatOrganizationProgress(total - missing.size, total, missing.isNotEmpty()))
                    missing
                }
                var cursor = 0
                while (cursor < candidates.size) {
                    currentCoroutineContext().ensureActive()
                    lock.withLock {
                        val started = System.nanoTime()
                        var count = 0
                        while (cursor < candidates.size && count < 3 && (count == 0 || System.nanoTime() - started < 150_000_000L)) {
                            currentCoroutineContext().ensureActive()
                            val id = candidates[cursor++]
                            count++
                            val directory = folder(app, id)
                            val header = summary(ChatManifest.selected(directory))?.takeIf { it.id == id }
                            if (header == null || id in deleted(context)) {
                                setOrganization(context, organizationValue(context).copy(total = (organizationValue(context).total - 1).coerceAtLeast(0)))
                                continue
                            }
                            if (ChatMetadataCache.read(directory, header) == null) {
                                try {
                                    val saved = readManifest(ChatManifest.selected(directory))
                                    if (saved.header.id == id) updateMetadata(app, directory, saved.header, metadataMessages(saved))
                                } catch (_: IOException) { /* A bad record does not starve the remaining pass. */ }
                            }
                            val state = organizationValue(context)
                            if (ChatMetadataCache.read(directory, header) != null)
                                setOrganization(context, state.copy(completed = state.completed + 1))
                            else { failures++; setOrganization(context, state.copy(failed = failures)) }
                        }
                        publish(app)
                    }
                    // Yield between bounded batches. Cancellation when the page hides stops the pass.
                    if (cursor < candidates.size) delay(32)
                }
                if (failures > 0) setStatus(context, "Some chat titles couldn't be organized. Your original conversations are unchanged; free storage and retry.")
            } finally {
                setOrganization(context, organizationValue(context).copy(running = false))
            }
        }
    }
    }

    internal suspend fun readContextSummary(context: Context, id: String): String? = WorkspaceStore.withAccess(context) { context -> withContext(Dispatchers.IO) {
        checkId(id)
        lock.withLock {
            val file = File(folder(context.applicationContext, id), "context-summary.json")
            if (id in deleted(context) || !ChatManifest.exists(file) || manifestSize(file) > 12_000L) null
            else AtomicFile(file).openRead().use { input ->
                ChatManifest.bounded(input, 12_000L).reader(Charsets.UTF_8).readText()
            }
        }
    }
    }

    internal suspend fun writeContextSummary(context: Context, id: String, value: String) = WorkspaceStore.withAccess(context) { context -> withContext(Dispatchers.IO) {
        checkId(id)
        val bytes = value.toByteArray(Charsets.UTF_8)
        require(bytes.size <= 12_000)
        lock.withLock {
            val app = context.applicationContext
            val folder = folder(app, id)
            if (id in deleted(context) || !ChatManifest.exists(ChatManifest.selected(folder))) return@withLock
            val file = File(folder, "context-summary.json")
            if (storageUsedBytes(app) - file.length() + bytes.size > MAX_STORAGE_BYTES) return@withLock
            val atomic = AtomicFile(file)
            val output = atomic.startWrite()
            try { output.write(bytes); currentCoroutineContext().ensureActive(); atomic.finishWrite(output) }
            catch (failure: Throwable) { atomic.failWrite(output); throw failure }
        }
    }
    }

    suspend fun delete(context: Context, id: String) {
        deleteSelected(WorkspaceStore.bound(context), listOf(id), includePinned = true)
    }

    internal suspend fun setNoLearning(context: Context, id: String, excluded: Boolean) {
        val captured = WorkspaceStore.bound(context)
        checkId(id)
        if (id in deleted(captured)) throw IOException("This chat is no longer available.")
        // Revoke an in-flight learner before queuing behind its content-store lock.
        // The policy gate still makes a commit already in progress atomic with this change.
        ChatLearningPolicy.setExcluded(captured, id, excluded)
        WorkspaceStore.withAccess(captured) { owner ->
            withContext(Dispatchers.IO) { lock.withLock { publish(owner) } }
        }
    }

    /** Pins do not rewrite messages, reset the last-edit date, or load attachment images. */
    suspend fun setPinnedBatch(context: Context, ids: Collection<String>, pinned: Boolean): Set<String> = WorkspaceStore.withAccess(context) { context -> withContext(Dispatchers.IO) {
        val selected = ids.toSet().onEach(::checkId)
        val app = context.applicationContext
        lock.withLock {
            val changed = linkedSetOf<String>()
            var available = if (pinned) MAX_STORAGE_BYTES - storageUsedBytes(app) else 0L
            try {
                for (id in selected) {
                    currentCoroutineContext().ensureActive()
                    if (id in deleted(context)) continue
                    val directory = folder(app, id)
                    val header = summary(ChatManifest.selected(directory))?.takeIf { it.id == id } ?: continue
                    if (ChatPinMetadata.pinned(directory) == pinned) continue
                    if (pinned && available < id.length) throw full()
                    ChatPinMetadata.setPinned(directory, pinned)
                    if (pinned) available -= id.length
                    changed += header.id
                }
                setStatus(context, null)
                changed
            } catch (failure: IOException) { setStatus(context, failure.message); throw failure }
            finally { publish(app) }
        }
    }
    }

    /** Recheck pins under the storage lock; a stale UI selection never overrides a new pin. */
    suspend fun deleteSelected(context: Context, ids: Collection<String>, includePinned: Boolean = false): Set<String> = WorkspaceStore.withAccess(context) { context -> withContext(Dispatchers.IO) {
        val selected = ids.toSet().onEach(::checkId)
        val app = context.applicationContext
        lock.withLock { removeSelected(app, selected, includePinned) }
    }
    }

    suspend fun clearUnpinned(context: Context): Set<String> = WorkspaceStore.withAccess(context) { context -> withContext(Dispatchers.IO) {
        val app = context.applicationContext
        lock.withLock {
            val ids = root(app).listFiles()?.filter { it.isDirectory && chatId.matches(it.name) }
                ?.map { it.name }.orEmpty().toSet()
            removeSelected(app, ids, includePinned = false)
        }
    }
    }

    /** Caller holds the store lock; tombstones prevent queued saves from recreating removed chats. */
    private fun removeSelected(app: Context, ids: Set<String>, includePinned: Boolean): Set<String> {
        val removed = linkedSetOf<String>()
        WorkspaceStore.publishIfSelected(app) { mutableUndoIds.value = emptyList() }
        try {
            for (id in ids) {
                val directory = folder(app, id)
                if (!includePinned && ChatPinMetadata.pinned(directory)) continue
                deleted(app) += id
                try {
                    if (directory.exists() && RecentlyDeletedSettings.days(WorkspaceStore.base(app)) > 0) {
                        val trash = trashRoot(app)
                        if (!trash.isDirectory && !trash.mkdirs()) throw IOException("Could not create Recently deleted.")
                        val destination = File(trash, id)
                        if (destination.exists()) throw IOException("This chat already has a recovery copy.")
                        ChatRecoveryMetadata.write(directory, ChatRecoveryMetadata.DELETED, System.currentTimeMillis().toString())
                        if (!directory.renameTo(destination)) {
                            AtomicFile(File(directory, ChatRecoveryMetadata.DELETED)).delete()
                            throw IOException("Could not move this chat to Recently deleted.")
                        }
                        WorkspaceStore.publishIfSelected(app) { mutableUndoIds.value = mutableUndoIds.value + id }
                        runCatching { BrowserPrivacy.deleteChatProfile(ChatBrowserIdentity.key(WorkspaceStore.id(app), id), WorkspaceStore.base(app)) }
                        LocalTaskPlanSession.removeChatClaims(app, id)
                    } else removeFolder(app, directory)
                }
                catch (failure: IOException) { deleted(app).remove(id); throw failure }
                removed += id
            }
            setStatus(app, null)
            return removed
        } catch (failure: IOException) {
            setStatus(app, failure.message)
            throw ChatHistoryDeletionException(removed, failure)
        } finally { publish(app) }
    }

    suspend fun deleteAll(context: Context) {
        return WorkspaceStore.withAccess(context) { context ->
        generation(context).incrementAndGet()
        val app = context.applicationContext
        withContext(Dispatchers.IO) {
            lock.withLock {
                root(app).listFiles()?.filter { chatId.matches(it.name) && it.isDirectory }?.forEach {
                    deleted(context) += it.name
                    removeFolder(app, it)
                }
                trashRoot(app).listFiles()?.filter { it.isDirectory && chatId.matches(it.name) }?.forEach { removeFolder(app, it) }
                WorkspaceStore.publishIfSelected(app) { mutableUndoIds.value = emptyList() }
                LocalTaskPlanSession.removeChatClaims(app, null)
                setStatus(context, null)
                publish(app)
            }
        }
    
        Unit
        }
    }

    /** Backups hold the same namespace/store locks as normal writes, without expiring history. */
    internal suspend fun <T> withBackupRoot(context: Context, action: (File) -> T): T =
        WorkspaceStore.withAccess(context) { captured -> withContext(Dispatchers.IO) {
            lock.withLock { action(root(captured)) }
        } }

    internal fun validateBackupFolder(directory: File) {
        checkId(directory.name)
        val files = directory.listFiles() ?: throw IOException("Unreadable chat backup.")
        val trustedRoot = directory.canonicalFile
        if (files.any { !it.isFile || it.canonicalFile != File(trustedRoot, it.name).absoluteFile || !backupFileName(it.name) })
            throw IOException("Unexpected file in chat backup.")
        ChatRecoveryMetadata.time(directory, ChatRecoveryMetadata.RESTORED)
        val manifest = ChatManifest.selected(directory)
        if (!manifest.isFile || manifestSize(manifest) > MAX_MANIFEST_BYTES) throw IOException("Missing or oversized saved chat.")
        val saved = readManifest(manifest)
        if (saved.header.id != directory.name) throw IOException("Chat backup identity mismatch.")
        (saved.messages.flatMap { it.attachments } + saved.draftAttachments).forEach { attachment ->
            attachment.images.forEach { ref ->
                val file = File(directory, ref.name)
                if (!imageId.matches(ref.name) || ref.bytes !in 1..MAX_IMAGE_BYTES || file.length() != ref.bytes.toLong() ||
                    file.inputStream().use { ChatStorageStreams.savedImageDigest(it, ref.bytes) } + ".jpg" != ref.name)
                    throw IOException("A chat attachment is missing or damaged.")
            }
            attachment.pdf?.let { verifySavedPdf(directory, it) }
            attachment.document?.let { verifySavedDocument(directory, it) }
        }
    }
    internal fun backupFileName(name: String) = name in setOf("chat.json", "chat.json.gz", "presentation.json", "context-summary.json", "pinned", "restored-at") ||
        imageId.matches(name) || pdfId.matches(name) || documentId.matches(name)

    internal fun backupEquivalent(left: File, right: File): Boolean {
        validateBackupFolder(left); validateBackupFolder(right)
        return readManifest(ChatManifest.selected(left)) == readManifest(ChatManifest.selected(right))
    }
    internal fun backupFiles(directory: File): List<File> {
        val manifest = ChatManifest.selected(directory)
        val chat = readManifest(manifest)
        val references = (chat.messages.flatMap { it.attachments } + chat.draftAttachments).flatMap { attachment ->
            attachment.images.map { it.name } + listOfNotNull(attachment.pdf?.name, attachment.document?.name)
        }.toSet()
        val names = references + setOf(manifest.name, "presentation.json", "context-summary.json", "pinned", "restored-at")
        return directory.listFiles().orEmpty().filter { it.name in names }
    }
    internal fun acceptRestoredChat(context: Context, id: String) {
        checkId(id)
        generation(context).incrementAndGet() // Old delayed callbacks cannot overwrite restored content.
        deleted(context).remove(id)
    }

    internal suspend fun refreshAfterBackup(context: Context) = WorkspaceStore.withAccess(context) { captured ->
        withContext(Dispatchers.IO) { lock.withLock { publish(captured) } }
    }

    private fun trashRoot(context: Context) = File(root(context), ".recently-deleted")

    /** Clone to a new owner, keeping the deleted ID tombstoned against all late callbacks. */
    suspend fun restoreDeleted(context: Context, ids: Collection<String>): List<String> = WorkspaceStore.withAccess(context) { context -> withContext(Dispatchers.IO) {
        val requested = ids.distinct().onEach(::checkId)
        lock.withLock {
            val restored = mutableListOf<String>()
            cleanupTrash(context)
            try {
                for (id in requested) {
                    currentCoroutineContext().ensureActive()
                    val source = File(trashRoot(context), id)
                    if (!source.isDirectory) continue
                    val saved = readManifest(ChatManifest.selected(source))
                    if (saved.header.id != id) throw IOException("This recovery copy has an invalid identity.")
                    val wasPinned = ChatPinMetadata.pinned(source)
                    (saved.messages.flatMap { it.attachments } + saved.draftAttachments).forEach { attachment ->
                        attachment.images.forEach { ref ->
                            val file = File(source, ref.name)
                            if (!imageId.matches(ref.name) || ref.bytes !in 1..MAX_IMAGE_BYTES || file.length() != ref.bytes.toLong() ||
                                file.inputStream().use { ChatStorageStreams.savedImageDigest(it, ref.bytes) } + ".jpg" != ref.name)
                                throw IOException("A recovered image is missing or damaged. Your original is kept.")
                        }
                        attachment.pdf?.let { verifySavedPdf(source, it) }
                        attachment.document?.let { verifySavedDocument(source, it) }
                    }
                    val targetId = ChatRecoveryMetadata.read(source, ChatRecoveryMetadata.TARGET)?.also(::checkId)
                        ?: UUID.randomUUID().toString().also { ChatRecoveryMetadata.write(source, ChatRecoveryMetadata.TARGET, it) }
                    val destination = folder(context, targetId)
                    if (!destination.exists()) {
                        val staging = File(root(context), ".restoring-$targetId")
                        if (staging.exists()) removeFolder(context, staging, clearBrowser = false)
                        if (!staging.mkdirs()) throw IOException("Could not prepare the restored chat.")
                        var committed = false
                        try {
                            val files = backupFiles(source)
                            if (storageUsedBytes(context) + files.sumOf { it.length() } + manifestSize(ChatManifest.selected(source)) > MAX_STORAGE_BYTES) throw full()
                            for (file in files.filterNot { it.name in setOf("chat.json", "chat.json.gz", "presentation.json", "restored-at") }) {
                                currentCoroutineContext().ensureActive()
                                val target = File(staging, file.name)
                                file.inputStream().use { input -> java.io.FileOutputStream(target).use { output -> input.copyTo(output, 65536); output.fd.sync() } }
                                if (target.length() != file.length() || !java.security.MessageDigest.isEqual(file.inputStream().use(::fileDigest), target.inputStream().use(::fileDigest))) throw IOException("A restored attachment failed verification.")
                            }
                            val header = saved.header.copy(id = targetId)
                            val model = StoredLumoChat(targetId, header.title, header.createdAt, header.updatedAt, emptyList(), saved.draft,
                                header.provider, header.origin, WorkspaceStore.id(context), mergedFrom = saved.mergedFrom)
                            val manifest = AtomicFile(File(staging, "chat.json")); val output = manifest.startWrite()
                            try {
                                val writer = JsonWriter(OutputStreamWriter(output, Charsets.UTF_8)).apply { setSerializeNulls(true) }
                                writeManifest(writer, model, header, saved.messages, saved.draftAttachments); writer.flush(); manifest.finishWrite(output)
                            } catch (failure: Throwable) { manifest.failWrite(output); throw failure }
                            ChatMetadataCache.read(source, saved.header)?.let { ChatMetadataCache.write(staging, ChatMetadataCache.encoded(header, it)) }
                            if (wasPinned) ChatPinMetadata.setPinned(staging, true)
                            ChatRecoveryMetadata.write(staging, ChatRecoveryMetadata.RESTORED, System.currentTimeMillis().toString())
                            ChatLearningPolicy.setExcluded(context, targetId, ChatLearningPolicy.excluded(context, id))
                            if (!staging.renameTo(destination)) throw IOException("Could not finish restoring this chat.")
                            committed = true
                        } finally { if (!committed && staging.exists()) removeFolder(context, staging, clearBrowser = false) }
                    } else if (summary(ChatManifest.selected(destination))?.id != targetId) throw IOException("A different chat occupies the restore destination.")
                    // Destination is durable before the old recovery copy is removed. Retrying reuses targetId.
                    removeFolder(context, source, clearBrowser = false)
                    restored += targetId
                }
                restored
            } finally { publish(context) }
        }
    } }

    suspend fun deletePermanently(context: Context, ids: Collection<String>) = WorkspaceStore.withAccess(context) { context -> withContext(Dispatchers.IO) {
        val requested = ids.distinct().onEach(::checkId)
        lock.withLock {
            try { requested.forEach { id ->
                val target = File(trashRoot(context), id)
                if (target.isDirectory) removeFolder(context, target, clearBrowser = false)
            } } finally { publish(context) }
        }
    } }

    private fun fileDigest(input: java.io.InputStream): ByteArray {
        val digest = java.security.MessageDigest.getInstance("SHA-256"); val buffer = ByteArray(65536)
        while (true) { val count = input.read(buffer); if (count < 0) break; digest.update(buffer, 0, count) }
        return digest.digest()
    }

    /** Maintenance visits inactive workspaces too; it never opens messages, images or a provider. */
    internal suspend fun cleanupRecentlyDeleted(context: Context) {
        for (row in WorkspaceStore.backupRecords(WorkspaceStore.base(context))) {
            WorkspaceStore.withAccess(WorkspaceStore.bound(context, row.id)) { captured ->
                withContext(Dispatchers.IO) { lock.withLock { cleanupTrash(captured); publish(captured) } }
            }
        }
    }

    private fun cleanupTrash(context: Context) {
        val trash = trashRoot(context)
        // Finish an interrupted marker-before-rename transaction before exposing history again.
        root(context).listFiles()?.filter { it.isDirectory && chatId.matches(it.name) && ChatRecoveryMetadata.marked(it) }?.forEach { pending ->
            if (!trash.isDirectory && !trash.mkdirs()) throw IOException("Could not recover Recently deleted.")
            val target = File(trash, pending.name)
            if (target.exists() || !pending.renameTo(target)) throw IOException("A deleted chat still needs recovery. Originals are preserved.")
            deleted(context) += pending.name
        }
        val days = RecentlyDeletedSettings.days(WorkspaceStore.base(context)); val now = System.currentTimeMillis()
        root(context).listFiles()?.filter { it.isDirectory && it.name.startsWith(".restoring-") && chatId.matches(it.name.removePrefix(".restoring-")) && it.lastModified() < now - 86_400_000L }
            ?.forEach { removeFolder(context, it, clearBrowser = false) }
        trash.listFiles()?.filter { it.isDirectory && chatId.matches(it.name) }?.forEach { folder ->
            val deletedAt = ChatRecoveryMetadata.time(folder, ChatRecoveryMetadata.DELETED) ?: throw IOException("A recovery date is missing; originals are preserved.")
            deleted(context) += folder.name
            if (days == 0 || deletedAt <= now - days * 86_400_000L) removeFolder(context, folder, clearBrowser = false)
        }
    }

    private fun root(context: Context) = WorkspaceStore.chatRoot(context)
    private fun folder(context: Context, id: String): File { checkId(id); return File(root(context), id) }
    private fun checkId(id: String) { if (!chatId.matches(id)) throw IOException("Invalid local chat identifier.") }
    private fun full() = IOException("Local chats have reached the 512 MB limit. Empty Recently deleted or permanently delete recovery copies to save more; existing chats have been kept.")
    private fun decodedLength(value: String): Int = value.length / 4 * 3 - value.takeLast(2).count { it == '=' }
    private fun hash(value: String): String = ChatStorageStreams.encodedImageDigest(value)

    private fun header(chat: StoredLumoChat): ChatSummary {
        val visible = chat.messages.asReversed().firstNotNullOfOrNull { it.displayText?.takeIf(String::isNotBlank) }
        val images = chat.messages.sumOf { it.attachments.sumOf { it.images.size } } + chat.draftAttachments.sumOf { it.images.size }
        val title = chat.title.trim().take(160).ifBlank {
            chat.messages.firstNotNullOfOrNull { it.takeIf { message -> message.role == "user" }?.displayText?.takeIf(String::isNotBlank) }
                ?.take(80) ?: if (images > 0) "Snapshot conversation" else "Lumo conversation"
        }
        return ChatSummary(chat.id, title, chat.createdAt, chat.updatedAt,
            (visible ?: chat.draft.ifBlank { if (images > 0) "Photo attachment" else "" }).replace('\n', ' ').take(240),
            images, chat.messages.size, chat.provider, chat.origin)
    }

    private fun validate(chat: StoredLumoChat) {
        checkId(chat.id)
        if (chat.mergedFrom.size > 20 || chat.mergedFrom.any { !chatId.matches(it) }) throw IOException("Invalid merged chat provenance.")
        if (chat.createdAt <= 0 || chat.updatedAt <= 0 || chat.messages.size > 80 || chat.draft.length > 16000 || !ProviderRegistry.validId(chat.provider) || !ChatOrigin.valid(chat.origin))
            throw IOException("This chat cannot be saved in its current format.")
        if (chat.messages.map { it.id }.toSet().size != chat.messages.size)
            throw IOException("This chat contains duplicate messages.")
        if (chat.draftAttachments.size > 6) throw IOException("Too many pending chat attachments.")
        var attachmentMemory = 0L
        for (message in chat.messages) {
            if (message.role !in setOf("user", "assistant") || message.text.length > 256000 ||
                (message.displayText?.length ?: 0) > 256000 || message.id.isBlank() || message.id.length > 100 || message.attachments.size > 12)
                throw IOException("This chat contains an unsupported message.")
            if (!validTools(message.tools)) throw IOException("This chat contains unsupported tool labels.")
            if (message.request?.valid() == false) throw IOException("This chat contains invalid request status.")
            if (message.replySource?.valid() == false || message.role != "assistant" && message.replySource != null)
                throw IOException("This chat contains invalid reply attribution.")
        }
        for (attachment in chat.messages.flatMap { it.attachments } + chat.draftAttachments) {
            if (attachment.name.length > 200 || (attachment.text?.length ?: 0) > 64000 || attachment.images.size > 6)
                throw IOException("This chat contains an unsupported attachment.")
            attachmentMemory += (attachment.text?.length?.toLong() ?: 0L) * 2L
            attachmentMemory += attachment.images.sumOf { it.jpeg.length.toLong() * 2L }
            attachmentMemory += attachment.pdf?.size ?: 0
            attachmentMemory += attachment.document?.size ?: 0
        }
        if (chat.messages.sumOf { it.attachments.sumOf { it.images.size } } + chat.draftAttachments.sumOf { it.images.size } > 5760)
            throw IOException("This chat contains too many saved images.")
        if (attachmentMemory > RESIDENT_ATTACHMENT_BYTES) throw IOException("This chat has too many attachments to save.")
    }

    /** Rebuild presentation only from the retained edit version, within the normal chat preview budget. */
    internal fun restoreEditPreviews(history: List<LumoMessage>): List<LumoMessage> {
        var memory = history.sumOf { message -> message.attachments.sumOf { attachment ->
            (attachment.text?.length?.toLong() ?: 0L) * 2L +
                attachment.images.sumOf { it.jpeg.length.toLong() * 2L } + (attachment.pdf?.size ?: 0) + (attachment.document?.size ?: 0)
        } }
        if (memory > RESIDENT_ATTACHMENT_BYTES) throw IOException("This previous version has too many attachments to display.")
        var remaining = history.sumOf { it.attachments.sumOf { file -> file.images.size } }
        val previews = mutableListOf<Bitmap>()
        try {
            return history.map { message -> message.copy(attachments = message.attachments.map { attachment ->
                attachment.copy(images = attachment.images.map { image ->
                    if (image.jpeg.length.toLong() > ((MAX_IMAGE_BYTES + 2L) / 3L) * 4L)
                        throw IOException("A retained image is too large to display.")
                    val bytes = try { Base64.decode(image.jpeg, Base64.DEFAULT) }
                        catch (_: IllegalArgumentException) { throw IOException("A retained image cannot be decoded.") }
                    if (bytes.size !in 1..MAX_IMAGE_BYTES) throw IOException("A retained image is too large to display.")
                    val preview = decodePreview(bytes, (RESIDENT_ATTACHMENT_BYTES - memory) / maxOf(1, remaining))
                    remaining--
                    if (preview != null) { previews += preview; memory += preview.allocationByteCount.toLong() }
                    image.copy(preview = preview)
                })
            }) }
        } catch (_: OutOfMemoryError) {
            previews.forEach { it.recycle() }
            throw IOException("Not enough memory to display this previous version. Close another screen and try again.")
        } catch (failure: Throwable) { previews.forEach { it.recycle() }; throw failure }
    }

    private fun decodePreview(bytes: ByteArray, budget: Long): Bitmap? {
        if (budget < 4096L) return null
        val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeByteArray(bytes, 0, bytes.size, bounds)
        if (bounds.outWidth <= 0 || bounds.outHeight <= 0) throw IOException("A saved image cannot be decoded.")
        val options = BitmapFactory.Options().apply { inSampleSize = 1 }
        while (maxOf(bounds.outWidth, bounds.outHeight) / options.inSampleSize > 640 ||
            ((bounds.outWidth.toLong() + options.inSampleSize - 1) / options.inSampleSize) *
            ((bounds.outHeight.toLong() + options.inSampleSize - 1) / options.inSampleSize) * 4L > budget) {
            options.inSampleSize *= 2
        }
        return BitmapFactory.decodeByteArray(bytes, 0, bytes.size, options)
            ?: throw IOException("A saved image cannot be decoded.")
    }

    private fun cleanup(context: Context, keepId: String? = null) {
        cleanupTrash(context)
        val now = System.currentTimeMillis()
        val days = retentionDays(context)
        val cutoff = if (days == 0) Long.MIN_VALUE else now - days * 24L * 60L * 60L * 1000L
        root(context).listFiles()?.filter { it.isDirectory && chatId.matches(it.name) }?.forEach { folder ->
            if (folder.name == keepId) return@forEach
            if (ChatPinMetadata.pinned(folder)) return@forEach
            val manifest = ChatManifest.selected(folder)
            val header = summary(manifest)
            val providerDays = header?.let { ProviderPolicy.historyRetentionDays(context, it.provider) } ?: days
            val providerCutoff = if (providerDays == 0) Long.MIN_VALUE else now - providerDays * 86_400_000L
            if (header != null && ChatRecoveryMetadata.activityTime(folder, header.updatedAt) <= providerCutoff) removeFolder(context, folder)
            else if (header == null) {
                val backup = File(manifest.path + ".bak")
                val latestChange = maxOf(folder.lastModified(), manifest.lastModified(), backup.lastModified())
                // An unreadable manifest must not retain private photos beyond the chosen period.
                val orphan = !manifest.exists() && !backup.exists()
                if (latestChange <= cutoff || (orphan && latestChange < now - 24L * 60L * 60L * 1000L)) removeFolder(context, folder)
            }
        }
    }

    private fun publish(context: Context) = WorkspaceStore.publishIfSelected(context) {
        mutableDeletedChats.value = trashRoot(context).listFiles()?.filter { it.isDirectory && chatId.matches(it.name) }?.mapNotNull { folder ->
            val header = summary(ChatManifest.selected(folder))?.takeIf { it.id == folder.name } ?: return@mapNotNull null
            val deletedAt = ChatRecoveryMetadata.time(folder, ChatRecoveryMetadata.DELETED) ?: return@mapNotNull null
            DeletedChat(ChatMetadataCache.apply(header, ChatMetadataCache.read(folder, header)).copy(pinned = ChatPinMetadata.pinned(folder), workspaceId = WorkspaceStore.id(context)), deletedAt)
        }?.sortedByDescending { it.deletedAt }.orEmpty()
        mutableUndoIds.value = mutableUndoIds.value.filter { id -> mutableDeletedChats.value.any { it.chat.id == id } }

        mutableChats.value = root(context).listFiles()?.filter { it.isDirectory && chatId.matches(it.name) && !ChatRecoveryMetadata.marked(it) }
            ?.mapNotNull { folder -> summary(ChatManifest.selected(folder))?.takeIf { it.id == folder.name }
                ?.let { ChatMetadataCache.apply(it, ChatMetadataCache.read(folder, it)).copy(pinned = ChatPinMetadata.pinned(folder), workspaceId = WorkspaceStore.id(context), noLearning = ChatLearningPolicy.excluded(context, it.id)) } }
            ?.sortedWith(compareByDescending<ChatSummary> { it.pinned }.thenByDescending { it.updatedAt }) ?: emptyList()
    }

    private fun metadataMessages(saved: SavedChat) = saved.messages.map { message ->
        ChatMetadataMessage(message.id, message.role, message.displayText,
            message.attachments.count { it.text != null && it.images.isEmpty() })
    }

    /** Caller holds the store lock on IO. Metadata failures cannot discard a durable conversation. */
    private fun updateMetadata(context: Context, folder: File, header: ChatSummary,
        messages: List<ChatMetadataMessage>, previous: ChatPresentationMetadata? = null): ChatPresentationMetadata? {
        if (header.id in deleted(context) || !ChatManifest.exists(ChatManifest.selected(folder))) return null
        return try {
            val fingerprint = ChatMetadataGenerator.fingerprint(messages, header.imageCount)
            val metadata = previous?.takeIf { it.fingerprint == fingerprint }
                ?: ChatMetadataGenerator.generate(messages, header.imageCount, fingerprint)
            val encoded = ChatMetadataCache.encoded(header, metadata)
            val existing = File(folder, ChatMetadataCache.FILE_NAME)
            if (storageUsedBytes(context) - existing.length() + encoded.size <= MAX_STORAGE_BYTES)
                ChatMetadataCache.write(folder, encoded)
            metadata
        } catch (_: IOException) { null }
        catch (_: IllegalArgumentException) { null }
    }

    /** Upgrade a few old plain/gzip manifests per refresh without loading any photo bytes/bitmaps. */
    private suspend fun upgradeMetadata(context: Context) {
        val started = System.nanoTime()
        var inspected = 0
        val prefs = WorkspaceStore.preferences(context)
        val candidates = root(context).listFiles()?.filter { it.isDirectory && chatId.matches(it.name) }
            ?.sortedBy { it.name }.orEmpty()
        val cursor = prefs.getString("chat_metadata_cursor", null)
        val split = candidates.indexOfFirst { it.name == cursor } + 1
        var lastInspected: String? = null
        for (folder in candidates.drop(split) + candidates.take(split)) {
            currentCoroutineContext().ensureActive()
            if (inspected >= 3 || System.nanoTime() - started > 150_000_000L) break
            lastInspected = folder.name
            val header = summary(ChatManifest.selected(folder))?.takeIf { it.id == folder.name } ?: continue
            if (ChatMetadataCache.read(folder, header) != null) continue
            inspected++
            try {
                val saved = readManifest(ChatManifest.selected(folder))
                if (saved.header.id == folder.name) updateMetadata(context, folder, saved.header, metadataMessages(saved))
            } catch (_: IOException) { /* Keep the old header; opening reports any underlying record error. */ }
        }
        // Corrupt records must not consume the first batch forever and starve older chats.
        lastInspected?.let { prefs.edit().putString("chat_metadata_cursor", it).apply() }
    }

    private fun summary(file: File): ChatSummary? = try {
        if ((!file.isFile && !File(file.path + ".bak").isFile) || manifestSize(file) > MAX_MANIFEST_BYTES) null
        else JsonReader(ChatManifest.open(file).reader(Charsets.UTF_8).buffered()).use { reader ->
            reader.beginObject()
            readHeader(reader)
        }
    } catch (_: Exception) { null }

    private fun manifestSize(file: File): Long {
        val backup = File(file.path + ".bak")
        return if (backup.isFile) backup.length() else file.length()
    }

    private fun storageUsedBytes(context: Context): Long = WorkspaceStore.historyRoots(context).sumOf(::usedBytes)
    private fun usedBytes(directory: File): Long = directory.listFiles()?.sumOf { file ->
        if (file.isFile) file.length() else if (file.isDirectory && (chatId.matches(file.name) || file.name == ".recently-deleted" || file.name.startsWith(".restoring-")))
            if (file.name == ".recently-deleted") usedBytes(file) else file.listFiles()?.sumOf { if (it.isFile) it.length() else 0L } ?: 0L else 0L
    } ?: 0L

    private fun removeFolder(context: Context, folder: File, clearBrowser: Boolean = true) {
        var failed = false
        folder.listFiles()?.forEach { if (it.isFile && !it.delete()) failed = true }
        if (folder.exists() && !folder.delete()) failed = true
        if (failed) throw IOException("A local chat could not be deleted. Try again.")
        // Clearing a live unsent draft is not deleting its still-open chat owner.
        if (clearBrowser) BrowserPrivacy.deleteChatProfile(ChatBrowserIdentity.key(WorkspaceStore.id(context), folder.name), WorkspaceStore.base(context))
        LocalTaskPlanSession.removeChatClaims(context, folder.name)
    }

    private data class SavedImage(val name: String, val bytes: Int)
    private fun savePdf(app:Context,folder:File,pdf:LumoPdf,created:MutableList<File>):SavedPdf {
        val name="${pdf.id}.pdf";val target=File(folder,name)
        if(!target.isFile || target.length()!=pdf.size.toLong()) {
            if(storageUsedBytes(app)+pdf.size>MAX_STORAGE_BYTES)throw full()
            val atomic=AtomicFile(target);val out=atomic.startWrite()
            try { out.write(pdf.bytes);atomic.finishWrite(out) }catch(failure:Throwable) { atomic.failWrite(out);throw failure }
            created+=target
        }
        return SavedPdf(name,pdf.size)
    }
    private fun loadPdf(folder:File,reference:SavedPdf,checkCurrent:()->Unit={}):LumoPdf {
        if(!pdfId.matches(reference.name)||reference.bytes !in 8..LumoAttachments.MAX_FILE_BYTES)throw IOException("A saved PDF could not be verified.")
        val file=File(folder,reference.name)
        if(!file.isFile || file.length()!=reference.bytes.toLong())throw IOException("A saved PDF is missing. Your other chats are unchanged.")
        val pdf=try { file.inputStream().use { LumoPdf.fromStream(it, reference.bytes, checkCurrent) } }catch(failure:IllegalArgumentException) { throw IOException("A saved PDF could not be verified.",failure) }
        if("${pdf.id}.pdf"!=reference.name)throw IOException("A saved PDF could not be verified.")
        return pdf
    }
    private data class SavedPdf(val name: String,val bytes: Int)
    private fun saveDocument(app: Context, folder: File, document: LumoDocument, created: MutableList<File>): SavedDocument {
        val reference = SavedDocument("${document.id}.document", document.size, document.mime)
        val target = File(folder, reference.name)
        val verified = target.isFile && target.length() == document.size.toLong() &&
            try { verifySavedDocument(folder, reference); true } catch (_: IOException) { false }
        if (!verified) {
            if (storageUsedBytes(app) + document.size > MAX_STORAGE_BYTES) throw full()
            val atomic = AtomicFile(target); val out = atomic.startWrite()
            try { out.write(document.bytes); atomic.finishWrite(out) }
            catch (failure: Throwable) { atomic.failWrite(out); throw failure }
            created += target
        }
        return reference
    }
    private fun loadDocument(folder: File, reference: SavedDocument, checkCurrent: () -> Unit = {}): LumoDocument {
        if (!documentId.matches(reference.name) || reference.bytes !in 0..LumoAttachments.MAX_FILE_BYTES ||
            LumoDocument.canonicalMime(reference.mime) != reference.mime) throw IOException("A saved document could not be verified.")
        val file = File(folder, reference.name)
        if (!file.isFile || file.length() != reference.bytes.toLong()) throw IOException("A saved document is missing. Your other chats are unchanged.")
        val document = file.inputStream().use { LumoDocument.fromStream(it, reference.bytes, reference.mime, checkCurrent) }
        if (document.size != reference.bytes) throw IOException("A saved document could not be verified.")
        if ("${document.id}.document" != reference.name) throw IOException("A saved document could not be verified.")
        return document
    }
    /** Verify originals for backup/reuse without constructing a hydrated attachment object. */
    private fun verifySavedPdf(folder: File, reference: SavedPdf) {
        if (!pdfId.matches(reference.name) || reference.bytes !in 8..LumoAttachments.MAX_FILE_BYTES)
            throw IOException("A saved PDF could not be verified.")
        val file = File(folder, reference.name)
        if (!file.isFile || file.length() != reference.bytes.toLong() ||
            file.inputStream().use { ChatStorageStreams.rawDigest(it, reference.bytes, pdf = true) } + ".pdf" != reference.name)
            throw IOException("A saved PDF could not be verified.")
    }
    private fun verifySavedDocument(folder: File, reference: SavedDocument) {
        if (!documentId.matches(reference.name) || reference.bytes !in 0..LumoAttachments.MAX_FILE_BYTES ||
            LumoDocument.canonicalMime(reference.mime) != reference.mime)
            throw IOException("A saved document could not be verified.")
        val file = File(folder, reference.name)
        if (!file.isFile || file.length() != reference.bytes.toLong() ||
            file.inputStream().use { ChatStorageStreams.rawDigest(it, reference.bytes) } + ".document" != reference.name)
            throw IOException("A saved document could not be verified.")
    }
    private data class SavedDocument(val name: String, val bytes: Int, val mime: String)
    private data class SavedAttachment(val name: String, val text: String?, val images: List<SavedImage>,val pdf:SavedPdf?=null,val document:SavedDocument?=null)
    private fun validTaskClockBinding(kind: LocalTaskKind, encoded: String): Boolean {
        val binding = AssistantPhoneActions.decodeClockBinding(encoded) ?: return false
        return when (val result = binding.result) {
            is AssistantPhoneActionResult.Clarify -> kind != LocalTaskKind.EXISTING_CHAT
            is AssistantPhoneActionResult.Ready -> when (result.action) {
                is AssistantPhoneAction.Alarm -> kind == LocalTaskKind.CLOCK_ALARM
                is AssistantPhoneAction.Timer -> kind == LocalTaskKind.CLOCK_TIMER
                AssistantPhoneAction.Alarms -> kind == LocalTaskKind.CLOCK_LIST
                else -> false
            }
        }
    }
    private data class SavedMessage(val id: String, val role: String, val text: String, val displayText: String?,
        val attachments: List<SavedAttachment>, val tools: List<String> = emptyList(), val request: ChatRequestState? = null, val selectedTextReference: Boolean = false, val taskPlan: LocalTaskPlan? = null, val taskPlanTaskId: String? = null, val responseRegeneration: Boolean = false, val replySource: ReplySource? = null, val queuedParts: List<QueuedChatMessage> = emptyList(), val createdAt: Long = 0L)
    private data class SavedChat(val header: ChatSummary, val draft: String, val messages: List<SavedMessage>, val mergedFrom: List<String> = emptyList(), val draftAttachments: List<SavedAttachment> = emptyList())

    private fun writeManifest(writer: JsonWriter, chat: StoredLumoChat, header: ChatSummary, messages: List<SavedMessage>,
        draftAttachments: List<SavedAttachment> = emptyList()) {
        writer.beginObject().name("version").value(1).name("id").value(header.id).name("title").value(header.title)
            .name("createdAt").value(header.createdAt).name("updatedAt").value(header.updatedAt)
            .name("preview").value(header.preview).name("imageCount").value(header.imageCount)
            .name("provider").value(header.provider).name("origin").value(header.origin).name("messageCount").value(header.messageCount).name("draft").value(chat.draft)
            .name("mergedFrom").beginArray()
        chat.mergedFrom.forEach { writer.value(it) }
        writer.endArray().name("messages").beginArray()
        messages.forEach { message ->
            writer.beginObject().name("id").value(message.id).name("role").value(message.role)
                .name("text").value(message.text).name("displayText").value(message.displayText)
            ChatMessageTime.write(writer, message.createdAt)
            if (message.selectedTextReference) writer.name("selectedTextReference").value(true)
            if (message.taskPlan != null) { writer.name("taskPlan"); LocalTaskPlanCodec.write(writer, message.taskPlan, ::validTaskClockBinding) }
            if (message.taskPlanTaskId != null) writer.name("taskPlanTaskId").value(message.taskPlanTaskId)
            if (message.attachments.isEmpty() && message.queuedParts.isNotEmpty() && ChatQueue.valid(LumoMessage(message.role, message.text,
                    displayText = message.displayText, id = message.id, selectedTextReference = message.selectedTextReference,
                    taskPlan = message.taskPlan, taskPlanTaskId = message.taskPlanTaskId, queuedParts = message.queuedParts))) {
                writer.name("queuedParts"); ChatQueue.write(writer, message.queuedParts)
            }
            if (message.responseRegeneration) writer.name("responseRegeneration").value(true)
            if (message.replySource != null) { writer.name("replySource"); ReplySourceCodec.write(writer, message.replySource) }
            writer.name("tools").beginArray()
            message.tools.forEach { writer.value(it) }
            writer.endArray().name("request")
            ChatRequestCodec.write(writer, message.request)
            writer.name("attachments"); writeSavedAttachments(writer, message.attachments)
            writer.endObject()
        }
        writer.endArray()
        if (draftAttachments.isNotEmpty()) { writer.name("draftAttachments"); writeSavedAttachments(writer, draftAttachments) }
        writer.endObject()
    }

    private fun writeSavedAttachments(writer: JsonWriter, attachments: List<SavedAttachment>) {
        writer.beginArray()
        attachments.forEach { attachment ->
            writer.beginObject().name("name").value(attachment.name).name("text").value(attachment.text)
                .name("images").beginArray()
            attachment.images.forEach { image -> writer.beginObject().name("name").value(image.name).name("bytes").value(image.bytes).endObject() }
            writer.endArray().name("pdf")
            attachment.pdf?.let { writer.beginObject().name("name").value(it.name).name("bytes").value(it.bytes).endObject() } ?: writer.nullValue()
            writer.name("document")
            attachment.document?.let { writer.beginObject().name("name").value(it.name).name("bytes").value(it.bytes).name("mime").value(it.mime).endObject() } ?: writer.nullValue()
            writer.endObject()
        }
        writer.endArray()
    }

    /** Header is first in the manifest, so list views never decode message text or photos. */
    private fun readHeader(reader: JsonReader): ChatSummary {
        fun named(name: String) { if (reader.nextName() != name) throw IOException("Invalid local chat record.") }
        named("version"); if (reader.nextInt() != 1) throw IOException("Unsupported local chat record.")
        named("id"); val id = reader.nextString(); checkId(id)
        named("title"); val title = reader.nextString()
        named("createdAt"); val created = reader.nextLong()
        named("updatedAt"); val updated = reader.nextLong()
        named("preview"); val preview = reader.nextString()
        named("imageCount"); val images = reader.nextInt()
        var next = reader.nextName()
        val provider = if (next == "provider") reader.nextString().also { next = reader.nextName() } else "lumo"
        val origin = if (next == "origin") reader.nextString().also { next = reader.nextName() } else ChatOrigin.LEGACY
        if (next != "messageCount") throw IOException("Invalid saved chat header.")
        val messages = reader.nextInt()
        if (title.length > 160 || preview.length > 240 || created <= 0 || updated <= 0 || images !in 0..5760 || messages !in 0..80)
            throw IOException("Invalid local chat summary.")
        if (!ProviderRegistry.validId(provider) || !ChatOrigin.valid(origin))
            throw IOException("Invalid saved chat provider.")
        return ChatSummary(id, title, created, updated, preview, images, messages, provider, origin)
    }

    private fun JsonReader.optionalString(): String? = if (peek() == com.google.gson.stream.JsonToken.NULL) { nextNull(); null } else nextString()
    private fun readManifest(file: File): SavedChat = try {
        JsonReader(ChatManifest.open(file).reader(Charsets.UTF_8).buffered()).use { reader ->
            reader.beginObject()
            val header = readHeader(reader)
            if (reader.nextName() != "draft") throw IOException("Invalid saved draft.")
            val draft = reader.nextString(); if (draft.length > 16000) throw IOException("Invalid saved draft.")
            var nextName = reader.nextName()
            val mergedFrom = mutableListOf<String>()
            if (nextName == "mergedFrom") {
                reader.beginArray()
                while (reader.hasNext()) {
                    if (mergedFrom.size >= 20) throw IOException("Invalid merged chat provenance.")
                    mergedFrom += reader.nextString().also(::checkId)
                }
                reader.endArray(); nextName = reader.nextName()
            }
            if (nextName != "messages") throw IOException("Invalid saved messages.")
            reader.beginArray()
            val messages = mutableListOf<SavedMessage>()
            while (reader.hasNext()) {
                if (messages.size >= 80) throw IOException("Too many saved messages.")
                reader.beginObject()
                val values = mutableMapOf<String, String?>()
                val attachments = mutableListOf<SavedAttachment>()
                val tools = mutableListOf<String>()
                var request: ChatRequestState? = null
                var selectedTextReference = false
                var taskPlan: LocalTaskPlan? = null
                var taskPlanTaskId: String? = null
                var responseRegeneration = false
                var queuedParts: List<QueuedChatMessage> = emptyList()
                var replySource: ReplySource? = null
                var createdAt = 0L
                while (reader.hasNext()) {
                    when (val name = reader.nextName()) {
                        "id", "role", "text", "displayText" -> values[name] = reader.optionalString()
                        "createdAt" -> createdAt = ChatMessageTime.read(reader)
                        "selectedTextReference" -> selectedTextReference = reader.nextBoolean()
                        "taskPlan" -> taskPlan = LocalTaskPlanCodec.read(reader, ::validTaskClockBinding)
                        "queuedParts" -> queuedParts = ChatQueue.read(reader)
                        "responseRegeneration" -> responseRegeneration = reader.nextBoolean()
                        "replySource" -> replySource = ReplySourceCodec.read(reader)
                        "taskPlanTaskId" -> taskPlanTaskId = reader.nextString().takeIf { runCatching { UUID.fromString(it).toString() == it }.getOrDefault(false) }
                        "request" -> request = ChatRequestCodec.read(reader)
                        "tools" -> {
                            reader.beginArray()
                            while (reader.hasNext()) {
                                if (tools.size >= MAX_TOOLS || reader.peek() != com.google.gson.stream.JsonToken.STRING)
                                    throw IOException("Invalid saved tool labels.")
                                tools += reader.nextString()
                            }
                            reader.endArray()
                        }
                        "attachments" -> attachments += readSavedAttachments(reader, 12 - attachments.size)
                        else -> reader.skipValue()
                    }
                }
                reader.endObject()
                val id = values["id"] ?: throw IOException("Missing saved message.")
                val role = values["role"] ?: ""
                val text = values["text"] ?: ""
                val display = values["displayText"]
                if (id.isBlank() || id.length > 100 || role !in setOf("user", "assistant") || text.length > 256000 || (display?.length ?: 0) > 256000)
                    throw IOException("Invalid saved message.")
                if (!validTools(tools)) throw IOException("Invalid saved tool labels.")
                messages += SavedMessage(id, role, text, display, attachments, tools, request, selectedTextReference, taskPlan?.takeIf { it.requestMessageId == id && it.chatId == header.id && role == "user" }, taskPlanTaskId, responseRegeneration, replySource.takeIf { role == "assistant" },
                    queuedParts.takeIf { attachments.isEmpty() && ChatQueue.valid(LumoMessage(role, text, displayText = display,
                        id = id, selectedTextReference = selectedTextReference, taskPlan = taskPlan, taskPlanTaskId = taskPlanTaskId, queuedParts = it, createdAt = createdAt)) }.orEmpty(), createdAt)
            }
            reader.endArray()
            val draftAttachments = if (reader.hasNext()) {
                if (reader.nextName() != "draftAttachments") throw IOException("Invalid saved pending attachments.")
                readSavedAttachments(reader, 6)
            } else emptyList()
            reader.endObject()
            if (reader.peek() != com.google.gson.stream.JsonToken.END_DOCUMENT) throw IOException("Invalid trailing saved chat data.")
            if (messages.map { it.id }.toSet().size != messages.size || messages.size != header.messageCount || messages.sumOf { it.attachments.sumOf { it.images.size } } + draftAttachments.sumOf { it.images.size } != header.imageCount)
                throw IOException("The saved chat is incomplete.")
            SavedChat(header, draft, messages, mergedFrom, draftAttachments)
        }
    } catch (failure: IOException) { throw failure }
    catch (_: OutOfMemoryError) { throw IOException("Not enough memory to open this chat. Close the current screen search and try again.") }
    catch (_: Exception) { throw IOException("The saved chat could not be read.") }

    private fun readSavedAttachments(reader: JsonReader, maximum: Int): List<SavedAttachment> {
        val attachments = mutableListOf<SavedAttachment>()
        reader.beginArray()
        while (reader.hasNext()) {
            if (attachments.size >= maximum) throw IOException("Too many saved attachments.")
            reader.beginObject()
            var attachmentName = "Attachment"; var text: String? = null;var pdf:SavedPdf?=null;var document:SavedDocument?=null
            val images = mutableListOf<SavedImage>()
            while (reader.hasNext()) when (reader.nextName()) {
                "name" -> attachmentName = reader.nextString()
                "text" -> text = reader.optionalString()
                "pdf" -> {
                    if(reader.peek()==com.google.gson.stream.JsonToken.NULL)reader.nextNull()
                    else {
                        reader.beginObject();var name="";var bytes=0
                        while(reader.hasNext())when(reader.nextName()) { "name"->name=reader.nextString();"bytes"->bytes=reader.nextInt();else->reader.skipValue() }
                        reader.endObject()
                        if(!pdfId.matches(name)||bytes !in 8..LumoAttachments.MAX_FILE_BYTES)throw IOException("Invalid saved PDF.")
                        pdf=SavedPdf(name,bytes)
                    }
                }
                "document" -> {
                    if(reader.peek()==com.google.gson.stream.JsonToken.NULL)reader.nextNull()
                    else {
                        reader.beginObject();var name="";var bytes=-1;var mime=""
                        while(reader.hasNext())when(reader.nextName()) {
                            "name"->name=reader.nextString();"bytes"->bytes=reader.nextInt();"mime"->mime=reader.nextString();else->reader.skipValue()
                        }
                        reader.endObject()
                        if(!documentId.matches(name)||bytes !in 0..LumoAttachments.MAX_FILE_BYTES||LumoDocument.canonicalMime(mime)!=mime)
                            throw IOException("Invalid saved document.")
                        document=SavedDocument(name,bytes,mime)
                    }
                }
                "images" -> {
                    reader.beginArray()
                    while (reader.hasNext()) {
                        if (images.size >= 6) throw IOException("Too many saved images.")
                        reader.beginObject(); var path = ""; var bytes = 0
                        while (reader.hasNext()) when (reader.nextName()) {
                            "name" -> path = reader.nextString()
                            "bytes" -> bytes = reader.nextInt()
                            else -> reader.skipValue()
                        }
                        reader.endObject()
                        if (!imageId.matches(path) || bytes !in 1..MAX_IMAGE_BYTES) throw IOException("Invalid saved image.")
                        images += SavedImage(path, bytes)
                    }
                    reader.endArray()
                }
                else -> reader.skipValue()
            }
            reader.endObject()
            if (attachmentName.length > 200 || (text?.length ?: 0) > 64000) throw IOException("Invalid saved attachment.")
            if (pdf != null && document != null) throw IOException("Invalid duplicate PDF original.")
            attachments += SavedAttachment(attachmentName, text, images,pdf,document)
        }
        reader.endArray()
        return attachments
    }

    private fun validTools(tools: List<String>): Boolean = tools.size <= MAX_TOOLS &&
        tools.all { it.length in 1..MAX_TOOL_NAME && it.isNotBlank() && it == it.trim() && it.none(Char::isISOControl) } &&
        tools.map { it.lowercase(java.util.Locale.ROOT) }.distinct().size == tools.size

    private class LimitedOutput(private val target: OutputStream, private val maximum: Long) : OutputStream() {
        private var count = 0L
        override fun write(value: Int) { check(1); target.write(value); count++ }
        override fun write(bytes: ByteArray, offset: Int, length: Int) { check(length); target.write(bytes, offset, length); count += length }
        override fun flush() = target.flush()
        private fun check(length: Int) { if (count + length > maximum) throw full() }
    }
}

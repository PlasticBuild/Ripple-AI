package com.plasticbuild.ripple

import android.content.Context
import com.plasticbuild.ripple.data.Snapshot
import com.plasticbuild.ripple.data.SnapshotStore
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import kotlinx.coroutines.yield

/** Counts durable results, never elapsed time or estimated model tokens. */
data class ChatOrganizationProgress(val completed: Int = 0, val total: Int = 0,
    val running: Boolean = false, val failed: Int = 0) {
    val visible: Boolean get() = running && completed < total
    val fraction: Float get() = if (total == 0) 0f else completed.toFloat() / total
}

internal data class SnapshotQueueProgress(val processed: Int = 0, val total: Int = 0,
    val pending: Int = 0, val retrying: Int = 0) {
    val fraction: Float get() = if (total == 0) 0f else processed.toFloat() / total
}

internal object SnapshotQueuePolicy {
    fun failed(cache: SnapshotAnalysis?): Boolean = cache != null &&
        (cache.ocrStatus == "failed" || cache.translationStatus == "failed" || cache.descriptionStatus == "failed")

    suspend fun pending(snapshot: Snapshot, cache: SnapshotAnalysis?, models: SnapshotAnalysisEngine.BatchModels): Boolean {
        // Failures stay visible during the automatic retry delay. Interrupted and
        // new entries are already pending, so none of these require a model scan.
        if (cache == null || failed(cache) || cache.ocrStatus == "pending" ||
            cache.translationStatus == "pending" || cache.descriptionStatus == "pending") return true
        // Check finished and unavailable stages exactly as the background job does.
        return models.needsWork(snapshot, cache)
    }
}

/** Page-owned compact status cache: no images or recognized/private text remain resident. */
internal class SnapshotProgressReader {
    private data class Entry(val snapshot: Snapshot, val cache: SnapshotAnalysis?)
    private val entries = linkedMapOf<String, Entry>()
    private var modelsKey: String? = null

    suspend fun refresh(context: Context, snapshots: List<Snapshot>, changedId: String?,
        recheck: Boolean = false): SnapshotQueueProgress = withContext(Dispatchers.IO) {
        count(snapshots, changedId, recheck,
            load = { batch -> SnapshotStore.loadAnalysisBatch(context, batch).map { bytes ->
                currentCoroutineContext().ensureActive()
                bytes?.let(::progressStatus)
            } },
            isCurrent = { LocalModelManager.isCurrentResult(context, it) },
            installed = { LocalModelManager.hasUsableInstalledModel(context) },
            available = { SnapshotAnalysisEngine.availableModels(context) })
    }

    internal fun progressStatus(bytes: ByteArray): SnapshotAnalysis? = try {
        SnapshotAnalysis.parse(bytes.toString(Charsets.UTF_8))
            .copy(blocks = emptyList(), description = null, notes = emptyList())
    } catch (cancelled: CancellationException) { throw cancelled }
    catch (_: Exception) { null } // A corrupt entry is pending; keep its neighbors usable.

    internal suspend fun count(snapshots: List<Snapshot>, changedId: String?, recheck: Boolean,
        load: suspend (List<Snapshot>) -> List<SnapshotAnalysis?>, isCurrent: (String?) -> Boolean,
        installed: () -> Boolean, available: suspend () -> String?): SnapshotQueueProgress {
        if (recheck || snapshots.isEmpty()) {
            entries.clear()
            modelsKey = null
        }
        if (snapshots.isEmpty()) return SnapshotQueueProgress()
        entries.keys.retainAll(snapshots.mapTo(HashSet()) { it.id })
        val job = currentCoroutineContext()
        val dirty = snapshots.asSequence().filter {
            job.ensureActive()
            it.id == changedId || entries[it.id]?.snapshot != it
        }
        for (batch in dirty.chunked(SnapshotStore.ANALYSIS_BATCH)) {
            val statuses = load(batch)
            job.ensureActive()
            check(statuses.size == batch.size)
            batch.forEachIndexed { i, snapshot ->
                entries[snapshot.id] = Entry(snapshot, statuses[i]?.takeIf { it.matches(snapshot) })
            }
            yield()
        }
        val models = SnapshotAnalysisEngine.BatchModels(isCurrent, installed) {
            modelsKey ?: available()?.also { modelsKey = it }
        }
        var pending = 0
        var retrying = 0
        for (entry in entries.values) {
            currentCoroutineContext().ensureActive()
            if (SnapshotQueuePolicy.pending(entry.snapshot, entry.cache, models)) {
                pending++
                if (SnapshotQueuePolicy.failed(entry.cache)) retrying++
            }
        }
        return SnapshotQueueProgress(snapshots.size - pending, snapshots.size, pending, retrying)
    }
}

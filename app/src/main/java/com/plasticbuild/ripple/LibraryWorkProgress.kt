package com.plasticbuild.ripple

import android.content.Context
import com.plasticbuild.ripple.data.Snapshot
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
    fun pending(cache: SnapshotAnalysis?, currentModel: Boolean, hasModel: Boolean, modelsKey: String?): Boolean {
        if (cache == null) return true
        if (cache.complete && currentModel) return false
        if (cache.ocrStatus == "complete" && cache.translationStatus == "complete" &&
            cache.descriptionStatus == "unavailable" && !hasModel) return false
        val stages = listOf(cache.ocrStatus, cache.translationStatus, cache.descriptionStatus)
        // Failed stages are unfinished even during the automatic six-hour retry delay.
        return "pending" in stages || "failed" in stages ||
            (modelsKey != null && modelsKey != cache.availableModelsKey)
    }
}

/** Page-owned compact status cache: no images or recognized/private text remain resident. */
internal class SnapshotProgressReader {
    private data class Entry(val snapshot: Snapshot, val cache: SnapshotAnalysis?)
    private val entries = linkedMapOf<String, Entry>()
    private var modelsKey: String? = null

    suspend fun refresh(context: Context, snapshots: List<Snapshot>, changedId: String?,
        recheck: Boolean = false): SnapshotQueueProgress = withContext(Dispatchers.IO) {
        if (recheck) entries.clear()
        entries.keys.retainAll(snapshots.mapTo(HashSet()) { it.id })
        for ((index, snapshot) in snapshots.withIndex()) {
            currentCoroutineContext().ensureActive()
            val old = entries[snapshot.id]
            if (old?.snapshot != snapshot || snapshot.id == changedId) {
                val cache = SnapshotAnalysisEngine.load(context, snapshot.id)?.takeIf { it.matches(snapshot) }
                    ?.copy(blocks = emptyList(), description = null, notes = emptyList())
                entries[snapshot.id] = Entry(snapshot, cache)
            }
            if (index % 8 == 0) yield()
        }
        val hasModel = LocalModelManager.hasUsableInstalledModel(context)
        val currentRevisions = entries.values.mapNotNull { it.cache?.modelRevision }.distinct()
            .associateWith { LocalModelManager.isCurrentResult(context, it) }
        // New/unfinished photos already need work; complete current results do not.
        // Query installed packs only when an optional unavailable stage might now be eligible.
        val needsAvailability = entries.values.any { entry -> entry.cache?.let { cache ->
            !cache.complete && listOf(cache.ocrStatus, cache.translationStatus, cache.descriptionStatus).contains("unavailable") &&
                !(cache.ocrStatus == "complete" && cache.translationStatus == "complete" && cache.descriptionStatus == "unavailable" && !hasModel)
        } == true }
        if (needsAvailability && (recheck || modelsKey == null)) modelsKey = SnapshotAnalysisEngine.availableModels(context)
        var pending = 0
        var retrying = 0
        for (entry in entries.values) {
            val cache = entry.cache
            if (SnapshotQueuePolicy.pending(cache,
                cache != null && currentRevisions[cache.modelRevision] == true, hasModel, modelsKey)) {
                pending++
                if (cache != null && listOf(cache.ocrStatus, cache.translationStatus, cache.descriptionStatus).contains("failed")) retrying++
            }
        }
        SnapshotQueueProgress(snapshots.size - pending, snapshots.size, pending, retrying)
    }
}

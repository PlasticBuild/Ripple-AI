package com.plasticbuild.ripple

import android.content.Context
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive

/** Warm-aware choice first; only a measured positive RAM shortfall may retire a strictly idle joined worker, then re-measure once. */
internal object LocalFusionAdmission {
    data class Outcome(val choice: LocalFusionChoice?, val rejection: LocalModelAdmissionRejection?)

    /**
     * Quants of one architecture share a wire profile, so the wire id alone cannot name the routed
     * catalog pack (LFM3 VL 2B Q4 and Q8 both run as LFM3_VL_2B). Resolve the routed pack by the
     * exact installed files; no path-exact match means the request is not a routed fusion pack.
     */
    internal fun routedCandidate(context: Context, wire: RustInferenceWorkerProfile,
        files: LocalModelFiles): LocalModelProfile? =
        LocalModelCatalog.fusionCandidates.singleOrNull { candidate ->
            runCatching { RustInferenceWorkerProfile.forCatalogId(candidate.id) }.getOrNull() == wire &&
                LocalModelManager.installedModel(context, candidate.id) == files
        }

    /** Named photo-capable packs may reuse only an authenticated text-chat worker.
     * Other tasks, text-only packs and their admission policies stay on their original paths. */
    fun manualChatEligible(profile: LocalModelProfile, task: LocalModelTask?): Boolean =
        task == LocalModelTask.CHAT && profile.minimumMemoryMiB != null &&
            LocalModelCatalog.fusionCandidates.any { it === profile }

    suspend fun chooseManualChat(profile: LocalModelProfile, resources: LocalDeviceResources,
        verifiedResidentProfileId: String?, releaseIdle: (suspend () -> Boolean)?,
        readResources: () -> LocalDeviceResources): Outcome {
        require(manualChatEligible(profile, LocalModelTask.CHAT))
        // Singleton is deliberate: failure/recovery cannot silently substitute another installed model.
        return choose(setOf(profile.id), LocalModelTask.CHAT, resources, verifiedResidentProfileId,
            profile.id, false, LocalTextRequestNeed.EVERYDAY, releaseIdle, readResources)
    }

    suspend fun chooseManualPhoto(profile: LocalModelProfile, resources: LocalDeviceResources,
        releaseIdle: (suspend () -> Boolean)?, readResources: () -> LocalDeviceResources): Outcome {
        require(LocalModelCatalog.fusionCandidates.any { it === profile })
        return choose(setOf(profile.id), LocalModelTask.VISION, resources, null,
            profile.id, false, LocalTextRequestNeed.EVERYDAY, releaseIdle, readResources)
    }

    /** Reclaim a retired cache only for a different target, or a measured shortfall for the same photo pack. */
    fun reclaimPhotoCache(sameFiles: Boolean, admitted: Boolean, availableBytes: Long?): Boolean =
        !sameFiles || (!admitted && availableBytes?.let { it > 0L } == true)

    /** Final native boundary derives the task from the actual payload, not only its caller's hint. */
    fun photoDispatch(profile: LocalModelProfile, hintedTask: LocalModelTask?, hasImages: Boolean,
        resources: LocalDeviceResources, authenticatedSameWorker: Boolean): Outcome {
        require(LocalModelCatalog.fusionCandidates.any { it === profile })
        val actualTask = if (hintedTask == LocalModelTask.CHAT && !hasImages) LocalModelTask.CHAT else LocalModelTask.VISION
        val resident = profile.id.takeIf { authenticatedSameWorker && actualTask == LocalModelTask.CHAT }
        val choice = LocalFusionPolicy.choose(setOf(profile.id), actualTask, resources,
            verifiedResidentProfileId = resident)
        return Outcome(choice, if (choice == null) LocalFusionPolicy.rejection(setOf(profile.id), resources, actualTask, resident) else null)
    }

    private fun knownPositive(resources: LocalDeviceResources) = resources.availableBytes?.let { it > 0L } == true

    suspend fun choose(installed: Set<String>, task: LocalModelTask, resources: LocalDeviceResources,
        verifiedResidentProfileId: String?, preferredProfileId: String?, preferSmallForText: Boolean,
        textNeed: LocalTextRequestNeed, releaseIdle: (suspend () -> Boolean)?,
        readResources: () -> LocalDeviceResources, preferResponsiveVision: Boolean = false,
        bonsaiPrimary: Boolean = false, performanceOrderedIds: List<String> = emptyList(),
        excludedProfileIds: Set<String> = emptySet(), bonsaiNpuAvailable: Boolean = false): Outcome {
        val admitted = installed - excludedProfileIds
        LocalFusionPolicy.choose(admitted, task, resources, preferredProfileId, preferSmallForText, textNeed,
            verifiedResidentProfileId, preferResponsiveVision, bonsaiPrimary, performanceOrderedIds, excludedProfileIds,
            bonsaiNpuAvailable)
            ?.let { return Outcome(it, null) }
        val first = LocalFusionPolicy.rejection(admitted, resources, task, verifiedResidentProfileId)
        // rejection() reports 0/negative as INSUFFICIENT_MEMORY; that is not a measured shortfall.
        if (releaseIdle == null || !knownPositive(resources) ||
            first.reason != LocalModelAdmissionRejection.Reason.INSUFFICIENT_MEMORY) return Outcome(null, first)
        currentCoroutineContext().ensureActive()
        // An unconfirmed close throws; it is never treated as reclaimed memory.
        if (!releaseIdle()) return Outcome(null, first)
        currentCoroutineContext().ensureActive()
        val measured = readResources()
        currentCoroutineContext().ensureActive()
        // Non-positive is unknown and must not reach choose()'s smallest-pack compatibility route.
        val after = if (knownPositive(measured)) measured else measured.copy(availableBytes = null)
        val retry = if (after.availableBytes == null) null else LocalFusionPolicy.choose(admitted, task, after,
            preferredProfileId, preferSmallForText, textNeed, verifiedResidentProfileId = null,
            preferResponsiveVision = preferResponsiveVision, bonsaiPrimary = bonsaiPrimary,
            performanceOrderedIds = performanceOrderedIds, excludedProfileIds = excludedProfileIds,
            bonsaiNpuAvailable = bonsaiNpuAvailable)
        return if (retry != null) Outcome(retry, null)
            else Outcome(null, LocalFusionPolicy.rejection(installed, after, task, null).copy(afterIdleRelease = true))
    }
}

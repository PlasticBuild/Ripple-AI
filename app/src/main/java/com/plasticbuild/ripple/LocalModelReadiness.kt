package com.plasticbuild.ripple

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext

/** Presentation state only. Model use/download still validates the actual files. */
internal data class LocalModelReadinessKey(
    val installationRevision: Long,
    val selectedProfileId: String,
    val importedIds: Set<String>,
    val importedCatalogIds: Set<String>,
    val resumeRevision: Int,
)

internal data class LocalModelReadiness(
    val installedProfiles: Set<String> = emptySet(),
    val installedImports: Set<String> = emptySet(),
) {
    fun usable(selectedProfileId: String, fusion: Boolean, showOptional: Boolean = true): Boolean =
        if (fusion) LocalModelCatalog.fusionReady(installedProfiles, showOptional)
        else if (selectedProfileId == "automatic") LocalModelCatalog.profiles.any {
            it.automaticEligible && (showOptional || LocalModelCatalog.defaultModel(it)) && it.id in installedProfiles
        } else selectedProfileId in installedProfiles

    /** Any built-in pack file set is installed (including retired or device-restricted packs). */
    fun anyInstalled(): Boolean = LocalModelCatalog.profiles.any { it.id in installedProfiles }

    /** Build 60 item 17: Local AI can be the default for new chats when an installed built-in pack can really be
     * used. Retired text packs count only while they are the saved manual choice (they are no longer offered);
     * the SM8750 NPU pack counts only on a supported phone and as the saved manual choice. Nothing is reselected. */
    fun viableChoiceExists(manualProfileId: String?, npuSupported: Boolean): Boolean =
        LocalModelCatalog.profiles.any { profile -> profile.id in installedProfiles && when {
            profile.developerOnly -> npuSupported && profile.id == manualProfileId
            LocalModelCatalog.retiredFromChoices(profile) -> profile.id == manualProfileId
            else -> true
        } }

    /** Fusion-capable packs still missing for a two-pack Fusion setup (smallest first; never a download by itself). */
    fun fusionShortfall(showOptional: Boolean = true): Int = (LocalModelCatalog.MIN_FUSION_MODELS -
        LocalModelCatalog.fusionCandidates.count { (showOptional || LocalModelCatalog.defaultModel(it)) &&
            it.id in installedProfiles }).coerceAtLeast(0)
}

/** No byte-progress key: one disk inspection per installation/selection/resume change. */
internal class LocalModelReadinessCache(
    private val inspect: suspend (LocalModelReadinessKey) -> LocalModelReadiness,
) {
    private val mutex = Mutex()
    private var cached: Pair<LocalModelReadinessKey, LocalModelReadiness>? = null

    suspend fun read(key: LocalModelReadinessKey): LocalModelReadiness = withContext(Dispatchers.IO) {
        mutex.withLock {
            currentCoroutineContext().ensureActive()
            cached?.takeIf { it.first == key }?.second ?: inspect(key).also {
                // A disposed or superseded screen cannot publish a late inspection.
                currentCoroutineContext().ensureActive()
                cached = key to it
            }
        }
    }
}

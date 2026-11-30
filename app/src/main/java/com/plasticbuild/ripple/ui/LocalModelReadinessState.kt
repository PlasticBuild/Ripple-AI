package com.plasticbuild.ripple.ui

import androidx.compose.runtime.*
import androidx.compose.ui.platform.LocalContext
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import com.plasticbuild.ripple.*

/** Presentation inspection seam. Model use still revalidates actual files in LocalModelManager. */
internal val LocalModelReadinessInspection = staticCompositionLocalOf<
    (suspend (android.content.Context, LocalModelReadinessKey) -> LocalModelReadiness)?
> { null }

/** No chat data. The existing keyed inspector invalidates this value on install/import/resume. */
internal data class CaptureModelReadinessPresentation(
    val selectedProfileId: String, val fusion: Boolean, val readiness: LocalModelReadiness?,
) {
    fun matches(selected: String, fusionEnabled: Boolean) = selected == selectedProfileId && fusionEnabled == fusion
}
internal val LocalCaptureModelReadiness = staticCompositionLocalOf<CaptureModelReadinessPresentation?> { null }

@Composable
internal fun rememberCaptureModelReadinessPresentation(): CaptureModelReadinessPresentation {
    val context = LocalContext.current
    val status by LocalModelManager.status.collectAsStateWithLifecycle()
    val selectionRevision by LocalModelManager.selectionRevision.collectAsStateWithLifecycle()
    val fusionRevision by LocalFusion.revision.collectAsStateWithLifecycle()
    val lifecycle = LocalLifecycleOwner.current.lifecycle
    var resume by remember(lifecycle) { mutableIntStateOf(0) }
    DisposableEffect(lifecycle) {
        val observer = LifecycleEventObserver { _, event -> if (event == Lifecycle.Event.ON_RESUME) resume++ }
        lifecycle.addObserver(observer)
        onDispose { lifecycle.removeObserver(observer) }
    }
    val selection = remember(status.profileId, selectionRevision, fusionRevision, resume) { LocalModelManager.selectionKey(context) }
    val fusion = remember(fusionRevision) { LocalFusion.enabled(context) }
    return CaptureModelReadinessPresentation(selection, fusion, rememberLocalModelReadiness(selection))
}

/** Recomposition and transfer progress never read model marker files. */
@Composable
internal fun rememberLocalModelReadiness(
    selectedProfileId: String = "",
    importedIds: Set<String> = emptySet(),
): LocalModelReadiness? {
    val context = LocalContext.current.applicationContext
    val lifecycle = LocalLifecycleOwner.current.lifecycle
    val installations by LocalModelManager.installationRevision.collectAsStateWithLifecycle()
    val importedCatalog by ImportedLocalModels.models.collectAsStateWithLifecycle()
    var resume by remember(lifecycle) { mutableIntStateOf(0) }
    DisposableEffect(lifecycle) {
        val observer = LifecycleEventObserver { _, event -> if (event == Lifecycle.Event.ON_RESUME) resume++ }
        lifecycle.addObserver(observer)
        onDispose { lifecycle.removeObserver(observer) }
    }
    val inspection = LocalModelReadinessInspection.current
    val cache = remember(context, inspection) { LocalModelReadinessCache { key ->
        if (inspection != null) return@LocalModelReadinessCache inspection(context, key)
        val builtIns = LocalModelManager.profiles.filter { profile ->
            currentCoroutineContext().ensureActive()
            LocalModelManager.installedModel(context, profile.id) != null
        }.map { it.id }.toSet()
        val imports = key.importedIds.filter { id ->
            currentCoroutineContext().ensureActive()
            ImportedLocalModels.files(context, id) != null
        }.toSet()
        LocalModelReadiness(builtIns, imports)
    } }
    val key = LocalModelReadinessKey(installations, selectedProfileId, importedIds,
        importedCatalog.map { it.id }.toSet(), resume)
    val snapshot by produceState<Pair<LocalModelReadinessKey, LocalModelReadiness>?>(null, cache, key) {
        value = key to cache.read(key)
    }
    // Do not briefly display a deleted pack while the replacement inspection is running.
    return snapshot?.takeIf { it.first == key }?.second
}

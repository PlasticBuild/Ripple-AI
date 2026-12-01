package com.plasticbuild.ripple

import android.content.Context

/** Explicit model-preparation entry point. Merely obtaining it starts no work. */
internal object DirectOrcaModelPreparation {
    private var value: DirectOrcaPreparation? = null
    @Synchronized fun get(context: Context): DirectOrcaPreparation {
        val app = context.applicationContext
        // Cache deletion must remain available when Direct is disabled; obtaining
        // this metadata-only adapter never binds or loads any native library.
        return value ?: DirectOrcaPreparation(DirectOrcaStorage(app, installedOriginal = {
            runCatching { captureOriginal(app) }.getOrNull()
        }), DirectOrcaConverterClient.Factory(app),
            approvedPins = { DirectOrcaProtocol.PINS.takeIf { DirectHexagonAvailability.available() } }).also { value = it }
    }
    fun captureOriginal(context: Context): DirectOrcaPreparation.Original {
        val profile = LocalModelCatalog.requireProfile(DirectOrcaPreparation.PROFILE)
        val files = checkNotNull(LocalModelManager.installedModel(context.applicationContext, profile.id))
        check(!profile.supportsImages && files.projectorPath.isEmpty())
        return DirectOrcaPreparation.Original(files.modelPath, "${profile.id}:${profile.revision}")
    }
    @Synchronized fun cancel() { value?.cancel() }
}

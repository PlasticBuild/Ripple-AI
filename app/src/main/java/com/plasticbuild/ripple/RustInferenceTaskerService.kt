package com.plasticbuild.ripple

import android.content.ComponentName
import android.content.Context
import java.io.File

/** Fixed nonexported second endpoint, used only by the explicit foreground experiment. */
class RustInferenceTaskerService : RustInferenceWorkerService()

internal enum class RustInferenceWorkerEndpoint(val wire: String, val suffix: String) {
    ANSWER("answer", ":inference"), EXPERIMENT_TASKER("experiment_tasker", ":overlap_tasker"),
    VULKAN_CAPABILITY("vulkan_capability", ":inference_vulkan_capability");
    fun component(context: Context) = ComponentName(context, when (this) {
        ANSWER -> RustInferenceWorkerService::class.java
        EXPERIMENT_TASKER -> RustInferenceTaskerService::class.java
        VULKAN_CAPABILITY -> RustInferenceVulkanCapabilityService::class.java
    })
    companion object {
        fun forService(type: Class<*>) = when (type) {
            RustInferenceWorkerService::class.java -> ANSWER
            RustInferenceTaskerService::class.java -> EXPERIMENT_TASKER
            RustInferenceVulkanCapabilityService::class.java -> VULKAN_CAPABILITY
            else -> null // Unknown subclasses cannot load native code or arm a kill watchdog.
        }
    }
}

internal object RustInferenceExperimentTasker {
    private val TASKER_PROFILES = setOf(RustInferenceWorkerProfile.BALANCED, RustInferenceWorkerProfile.MINICPM5)
    private fun taskerProfileId(profile: RustInferenceWorkerProfile) = when (profile) {
        RustInferenceWorkerProfile.BALANCED -> LocalModelCatalog.smallestProfile.id
        RustInferenceWorkerProfile.MINICPM5 -> "text_minicpm5_2b_q4"
        else -> throw IllegalArgumentException("The experimental tasker admits only the smallest or MiniCPM5 pack.")
    }
    fun validateShape(request: RustInferenceWorkerRequest, timeoutMs: Long) {
        require(timeoutMs in 1..LocalTaskRouter.DEADLINE_MILLIS && request.profile in TASKER_PROFILES &&
            request.backend == RustInferenceWorkerBackend.CPU && request.cache == RustInferenceWorkerCache.DENSE &&
            request.system == LocalTaskRouter.SYSTEM && request.maxOutputTokens == LocalTaskRouter.OUTPUT_TOKENS &&
            !request.enableThinking && request.sampler == RustInferenceWorkerSampler() &&
            request.outputMode == RustInferenceWorkerOutputMode.TASK_ROUTE)
        require(request.messages.size == 1)
        val input = request.messages.single()
        require(input.role == RustInferenceWorkerRole.USER && input.images.isEmpty() && input.text.isNotBlank() &&
            input.text.toByteArray(Charsets.UTF_8).size <= LocalHeterogeneousPolicy.MAX_QUESTION_BYTES)
    }
    fun validate(context: Context, request: RustInferenceWorkerRequest, timeoutMs: Long, current: () -> Unit) {
        validateShape(request, timeoutMs)
        check(LocalHeterogeneousPreferences.enabled(context) && LocalModelManager.automatic(context) &&
            !LocalFusion.enabled(context) && LocalAutomaticTaskingPreferences.enabled(context) &&
            AutomaticTaskingAiPreferences.selection(context) == AutomaticTaskingAi.LocalFast)
        val files = requireNotNull(LocalModelManager.installedModel(context, taskerProfileId(request.profile)))
        require(File(request.model).canonicalFile == File(files.modelPath).canonicalFile &&
            File(request.projector).canonicalFile == File(files.projectorPath).canonicalFile)
        current()
        // Already on the Service's serial execution thread. This resolves only bounded,
        // pinned metadata; the same request watchdog remains armed through it.
        val assets = kotlinx.coroutines.runBlocking {
            RustInferenceModelAssets.resolve(context, files.modelPath, files.projectorPath)
        }
        current()
        require(assets.profile == request.profile &&
            File(request.originalAssets).canonicalFile == File(assets.originalAssets).canonicalFile)
    }
}

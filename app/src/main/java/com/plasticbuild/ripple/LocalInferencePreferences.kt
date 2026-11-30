package com.plasticbuild.ripple

import android.content.Context
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow

/**
 * GenieX NPU is not runtime-qualified. GENIEX_ENABLED is false for ordinary debug/QA and always for release;
 * only an explicit `-PrippleGenieX=true` debug build exposes it. When disabled, its native bridge is not
 * packaged, saved GenieX choices stay stored, and its runtime guard remains authoritative.
 * The retired LiteRT provider is never an effective fallback.
 */
internal object GenieXAvailability {
    val enabled: Boolean get() = BuildConfig.GENIEX_ENABLED
    /** GENIEX is an unavailable legacy choice when disabled, not an implicit switch to another runtime. */
    fun provider(saved: LocalNpuProvider, genieX: Boolean = enabled) =
        if (genieX && saved != LocalNpuProvider.LITERT_LM) saved else LocalNpuProvider.GENIEX
}

/** One immutable choice is captured for each request. Changes apply next turn. */
internal object LocalInferencePreferences {
    private const val BACKEND="rust_inference_backend"
    private const val SHOW_VULKAN="show_vulkan_compute"
    private const val SHOW_NPU="show_npu_compute"
    private const val NPU_PROVIDER="npu_provider"
    private const val SELECTED_PROFILE="local_ai_model_profile"
    private const val AUTOMATIC_MODEL="local_ai_automatic_model"
    private val changes=MutableStateFlow(0L)
    val revision=changes.asStateFlow()

    /** Exact one-time retirement. Unknown/future values and unrelated model preferences are untouched. */
    @Synchronized fun migrateRemovedLiteRt(context:Context):Boolean {
        val prefs=context.getSharedPreferences("circle_custom",0)
        val saved=prefs.all
        val removedSelection=saved[SELECTED_PROFILE] == LiteRtNpuPolicy.PROFILE_ID
        val removedProvider=saved[NPU_PROVIDER] == LocalNpuProvider.LITERT_LM.name
        if(!removedSelection && !removedProvider)return false
        val edit=prefs.edit()
        if(removedSelection)edit.remove(SELECTED_PROFILE).putBoolean(AUTOMATIC_MODEL,true)
        if(removedProvider)edit.remove(NPU_PROVIDER)
        if(saved[BACKEND] == RustInferenceWorkerBackend.QUALCOMM_NPU.name)
            edit.putString(BACKEND,RustInferenceWorkerBackend.AUTOMATIC.name)
        edit.apply()
        changes.value+=1
        return true
    }
    fun backend(context:Context):RustInferenceWorkerBackend {
        migrateRemovedLiteRt(context)
        return read(context,BACKEND,RustInferenceWorkerBackend.AUTOMATIC,RustInferenceWorkerBackend.entries.toTypedArray())
    }
    fun showVulkan(context:Context) = try { context.getSharedPreferences("circle_custom",0).getBoolean(SHOW_VULKAN,false) }
        catch (_:ClassCastException) { false }
    fun setShowVulkan(context:Context,value:Boolean) {
        if(showVulkan(context)==value)return
        context.getSharedPreferences("circle_custom",0).edit().putBoolean(SHOW_VULKAN,value).apply()
        changes.value+=1
    }
    fun showNpu(context:Context) = try { context.getSharedPreferences("circle_custom",0).getBoolean(SHOW_NPU,false) }
        catch (_:ClassCastException) { false }
    fun setShowNpu(context:Context,value:Boolean) {
        if(showNpu(context)==value)return
        context.getSharedPreferences("circle_custom",0).edit().putBoolean(SHOW_NPU,value).apply()
        changes.value+=1
    }
    /** Developer-only Qualcomm NPU provider. Captured once per request in the main process; the worker never reads it. */
    fun npuProvider(context:Context):LocalNpuProvider = if (backend(context) == RustInferenceWorkerBackend.LLAMA_CPP_HEXAGON)
        LocalNpuProvider.DIRECT_HEXAGON else GenieXAvailability.provider(savedNpuProvider(context))
    /** Historical GenieX/default and unknown values stay stored; only exact retired LiteRT is migrated. */
    fun savedNpuProvider(context:Context):LocalNpuProvider {
        migrateRemovedLiteRt(context)
        return read(context,NPU_PROVIDER,LocalNpuProvider.GENIEX,LocalNpuProvider.entries.toTypedArray())
    }
    fun setNpuProvider(context:Context,value:LocalNpuProvider) {
        if(value==LocalNpuProvider.LITERT_LM || value==LocalNpuProvider.DIRECT_HEXAGON ||
            (value==LocalNpuProvider.GENIEX && !GenieXAvailability.enabled)) return
        if(savedNpuProvider(context)!=value) save(context,NPU_PROVIDER,value.name)
    }
    fun visibleBackends(context:Context, profile:RustInferenceWorkerProfile = RustInferenceWorkerProfile.BALANCED):List<RustInferenceWorkerBackend> =
        RustInferenceWorkerBackend.entries.filter { choice ->
            if (choice == RustInferenceWorkerBackend.CPU && !profile.supportsRustCpu) false
            else if (choice == RustInferenceWorkerBackend.VULKAN && !profile.supportsVulkan) false
            else if (choice==RustInferenceWorkerBackend.LLAMA_CPP_HEXAGON) DirectHexagonAvailability.visible(backend(context)==choice)
            else choice==RustInferenceWorkerBackend.AUTOMATIC || choice==backend(context) ||
                if(choice==RustInferenceWorkerBackend.QUALCOMM_NPU) showNpu(context) else showVulkan(context)
        }
    /** Standard cache only. Ignore legacy saved choices without rewriting any preference. */
    @Suppress("UNUSED_PARAMETER")
    fun cache(context:Context):RustInferenceWorkerCache = RustInferenceWorkerCache.DENSE
    private fun <T:Enum<T>> read(context:Context,key:String,fallback:T,choices:Array<T>):T {
        val saved=try { context.getSharedPreferences("circle_custom",0).getString(key,null) }
            catch (_:ClassCastException) { null }
        return choices.firstOrNull { it.name==saved } ?: fallback
    }
    fun setBackend(context:Context,value:RustInferenceWorkerBackend) {
        if(value==RustInferenceWorkerBackend.LLAMA_CPP_HEXAGON) DirectHexagonPolicy.requireEnabled()
        if(backend(context)!=value) save(context,BACKEND,value.name)
    }
    private fun save(context:Context,key:String,value:String) {
        context.getSharedPreferences("circle_custom",0).edit().putString(key,value).apply()
        changes.value+=1
    }
}

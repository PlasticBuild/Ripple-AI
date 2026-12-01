package com.plasticbuild.ripple

/** Parent selection is separate from worker authentication. No response chooses its own backend. */
internal object LocusRoutePolicy {
    enum class Preference { CPU_ORIGINAL, QUALIFIED_NPU }
    data class Device(val sdk:Int,val socModel:String,val abis:Set<String>) {
        fun eligible()=sdk>=31 && socModel=="SM8750" && "arm64-v8a" in abis
    }
    data class InstalledCandidate(val catalogId:String,val originalModel:LocusCompiledPlan.Model,
        val preparationPlanId:String,val compiledPlanId:String,val fullyInstalledHint:Boolean) {
        init {listOf(catalogId,preparationPlanId,compiledPlanId).forEach(LocusCompiledPlan::hash)
            require(catalogId==compiledPlanId)}
    }
    sealed interface Selection {
        data class CpuOriginal(val reason:String):Selection
        data class Npu(val entry:InstalledCandidate):Selection
        data class Unavailable(val reason:String):Selection
    }
    /** Call only with entries resolved from code-owned catalog definitions, not discovered JSON.
     * Installed hints never authorize native execution: child must acquire and verify both leases. */
    fun select(preference:Preference,device:Device,model:LocusCompiledPlan.Model,
        originalCpuInstalled:Boolean,candidates:List<InstalledCandidate>):Selection {
        fun cpu(reason:String):Selection=if(originalCpuInstalled)Selection.CpuOriginal(reason) else Selection.Unavailable(reason)
        if(preference==Preference.CPU_ORIGINAL)return cpu("Original CPU model selected")
        if(!device.eligible())return cpu("No qualified LOCUS NPU route for this device")
        val usable=candidates.filter {it.originalModel==model && it.fullyInstalledHint}
        if(usable.size!=1)return cpu(if(usable.isEmpty())"Qualified NPU files are not installed" else "Ambiguous NPU installation")
        return Selection.Npu(usable.single())
    }
    /** Rechecked in the worker before nativeCreate/open; no result metadata can alter selection. */
    fun requireSameInstallation(selected:InstalledCandidate,actualPreparation:LocusPreparationPlan,
        actualCompiled:LocusCompiledPlan) {
        require(actualPreparation.identity==selected.preparationPlanId && actualCompiled.identity==selected.compiledPlanId)
        require(actualPreparation.originalModel==selected.originalModel && actualCompiled.model==selected.originalModel)
        require(actualCompiled.capacityIdentity!=null && actualCompiled.capacityProofs!=null)
    }
}

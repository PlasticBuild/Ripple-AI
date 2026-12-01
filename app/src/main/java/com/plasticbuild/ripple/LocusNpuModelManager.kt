package com.plasticbuild.ripple

import android.content.Context
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import java.io.File
import java.io.InputStream

/** Explicit optional route. No URL, background download, automatic selection or catalog discovery. */
internal object LocusNpuModelManager {
    private const val PREFS="locus-execution"
    private const val KEY="qualified-npu-catalog"
    fun preferredCatalog(context:Context):String?=context.getSharedPreferences(PREFS,Context.MODE_PRIVATE).getString(KEY,null)
    fun chooseCpu(context:Context) {context.getSharedPreferences(PREFS,Context.MODE_PRIVATE).edit().remove(KEY).apply()}
    fun chooseInstalledNpu(context:Context,id:String) {
        val entry=LocusNpuCatalog.requireEntry(id)
        require(LocusRouteAndroid.device().eligible() && installedHint(context,entry)) {"Qualified NPU files are not installed on an eligible device"}
        context.getSharedPreferences(PREFS,Context.MODE_PRIVATE).edit().putString(KEY,entry.id).apply()
    }
    /** These bounded hints are not authentication. The child verifies both shared leases anew. */
    private fun installedHint(context:Context,entry:LocusNpuCatalog.Entry):Boolean {
        val root=context.noBackupFilesDir.canonicalFile
        fun marker(store:String,id:String):Boolean {
            val path=File(root,"$store/$id/plan.bin")
            return path.absoluteFile==path.canonicalFile && path.isFile
        }
        return marker("locus-preparation-v1",entry.preparation.identity) && marker("locus-compiled-v1",entry.id)
    }
    fun installedChoices(context:Context):List<LocusNpuCatalog.Entry> =
        if(!LocusRouteAndroid.device().eligible())emptyList() else LocusNpuCatalog.entries().filter {installedHint(context,it)}
    suspend fun select(context:Context):LocusRoutePolicy.Selection = withContext(Dispatchers.IO) {
        val requested=preferredCatalog(context)
        val cpu=LocusModelManager.installed(context)
        if(requested==null)return@withContext if(cpu)LocusRoutePolicy.Selection.CpuOriginal("Original CPU model selected")
            else LocusRoutePolicy.Selection.Unavailable("Local vision files are not installed")
        // A preference cannot introduce a catalog; stale identities fall back before request creation.
        val entry=runCatching {LocusNpuCatalog.requireEntry(requested)}.getOrNull()
        if(entry==null)return@withContext if(cpu)LocusRoutePolicy.Selection.CpuOriginal("Qualified NPU catalog is unavailable")
            else LocusRoutePolicy.Selection.Unavailable("Qualified NPU catalog is unavailable")
        val candidate=LocusRoutePolicy.InstalledCandidate(entry.id,entry.plan.model,entry.preparation.identity,entry.id,installedHint(context,entry))
        LocusRoutePolicy.select(LocusRoutePolicy.Preference.QUALIFIED_NPU,LocusRouteAndroid.device(),entry.plan.model,cpu,listOf(candidate))
    }
    /** Caller supplies authenticated streams from a separately approved provider. Installs stream
     * once to private pending dirs then rename; no archive/copy-on-extract and no resume claimed.
     * A partial pair stays unselected; retry must explicitly remove its exact owned pending files. */
    suspend fun installFrom(context:Context,id:String,preparationOwner:LocusCompiledInstall,compiledOwner:LocusCompiledInstall,
        preparationSource:(LocusPreparationPlan.FilePin)->InputStream,compiledSource:(LocusCompiledPlan.FilePin)->InputStream)=withContext(Dispatchers.IO) {
        val entry=LocusNpuCatalog.requireEntry(id);require(LocusRouteAndroid.device().eligible())
        val coroutine=currentCoroutineContext();val cancel=LocusStoreCancellation {coroutine.ensureActive();preparationOwner.check();compiledOwner.check()}
        val required=Math.addExact(entry.preparation.totalBytes,entry.plan.totalBytes)+entry.preparation.planBytes().size+entry.plan.planBytes().size+128L*1024*1024
        require(context.noBackupFilesDir.canonicalFile.usableSpace>=required) {"Insufficient private storage for the complete NPU installation"}
        LocusPreparationAndroidStore.create(context,entry.preparation).install(preparationOwner,cancel,preparationSource)
        LocusCompiledAndroidStore.create(context,entry.plan).install(compiledOwner,cancel,compiledSource)
        // Installation does not change the user's selected backend.
    }
    suspend fun remove(context:Context,id:String)=withContext(Dispatchers.IO) {
        val entry=LocusNpuCatalog.requireEntry(id);val coroutine=currentCoroutineContext()
        val cancel=LocusStoreCancellation {coroutine.ensureActive()}
        if(preferredCatalog(context)==id)chooseCpu(context)
        // Both stores require their exclusive cross-process locks; a running worker blocks removal.
        LocusCompiledAndroidStore.create(context,entry.plan).remove(cancel)
        LocusPreparationAndroidStore.create(context,entry.preparation).remove(cancel)
    }
}

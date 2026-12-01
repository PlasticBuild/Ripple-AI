package com.plasticbuild.ripple

import java.io.ByteArrayOutputStream
import java.io.DataOutputStream
import java.util.Collections

/** Code-owned derived installation. These six model hashes denote ORIGINAL provenance. */
internal class LocusPreparationPlan(val originalModel:LocusCompiledPlan.Model,
    val bundleManifestSha256:String,val learnedFileSha256:String,files:List<FilePin>,val reviewSha256:String) {
    enum class Role { MANIFEST, LEARNED, ORIGINAL_PROVENANCE, METADATA }
    data class FilePin(val path:String,val bytes:Long,val sha256:String,val role:Role) {
        init {LocusCompiledPlan.path(path);hash(sha256);require(bytes in 1..MAX_BYTES)
            if(role==Role.MANIFEST || role==Role.ORIGINAL_PROVENANCE)require(bytes<=1024*1024)}
    }
    val files:List<FilePin> = Collections.unmodifiableList(ArrayList(files).sortedBy {it.path})
    val totalBytes:Long
    private val encoded:ByteArray
    val identity:String
    val fullOriginalFilesVerifiedOnThisOpen:Boolean get()=false
    fun planBytes()=encoded.copyOf()
    init {
        listOf(bundleManifestSha256,learnedFileSha256,reviewSha256).forEach(::hash)
        val metadata=setOf("base/chat_template.json","base/config.json","base/generation_config.json",
            "base/preprocessor_config.json","base/tokenizer.json","base/tokenizer_config.json",
            "base/video_preprocessor_config.json","base/vocab.json","locus/locus_config.json")
        val expected=metadata+setOf("manifest.json","learned.safetensors","original-manifest.json","original-selection.json")
        require(this.files.size==13 && this.files.map {it.path}.toSet()==expected.map {"bundle/$it"}.toSet())
        fun file(name:String)=this.files.single {it.path=="bundle/$name"}
        require(file("manifest.json").role==Role.MANIFEST && file("manifest.json").sha256==bundleManifestSha256)
        require(file("learned.safetensors").role==Role.LEARNED && file("learned.safetensors").sha256==learnedFileSha256)
        for(name in metadata)require(file(name).role==Role.METADATA)
        require(file("original-manifest.json").role==Role.ORIGINAL_PROVENANCE && file("original-manifest.json").sha256==originalModel.manifest)
        require(file("original-selection.json").role==Role.ORIGINAL_PROVENANCE && file("original-selection.json").sha256==originalModel.selection)
        require(file("base/tokenizer.json").sha256==originalModel.tokenizer && file("base/preprocessor_config.json").sha256==originalModel.processor)
        totalBytes=this.files.fold(0L) {n,p->Math.addExact(n,p.bytes)};require(totalBytes<=MAX_BYTES)
        val sink=ByteArrayOutputStream()
        DataOutputStream(sink).use {o->
            o.writeUTF("RippleLocusExactPreparationPlan-v1")
            listOf(originalModel.manifest,originalModel.base,originalModel.locus,originalModel.selection,originalModel.tokenizer,originalModel.processor,
                bundleManifestSha256,learnedFileSha256,reviewSha256).forEach(o::writeUTF)
            o.writeLong(MAX_BYTES);o.writeInt(this.files.size)
            this.files.forEach {o.writeUTF(it.path);o.writeLong(it.bytes);o.writeUTF(it.sha256);o.writeUTF(it.role.name)}
        }
        encoded=sink.toByteArray();require(encoded.size<=64*1024);identity=sha(encoded)
    }
    companion object {
        const val MAX_BYTES=640L*1024*1024
        fun path(value:String)=LocusCompiledPlan.path(value)
        fun hash(value:String)=LocusCompiledPlan.hash(value)
        fun sha(bytes:ByteArray)=LocusCompiledPlan.sha(bytes)
    }
}

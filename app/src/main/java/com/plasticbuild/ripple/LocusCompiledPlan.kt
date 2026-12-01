package com.plasticbuild.ripple

import java.io.ByteArrayOutputStream
import java.io.DataOutputStream
import java.security.MessageDigest
import java.util.Collections

/** Code-owned reviewed pins. There is deliberately no URL, enabled default, or JSON-to-trust parser. */
internal class LocusCompiledPlan private constructor(
    val model: Model, val runtime: Runtime, private val policy: Policy,
    val compiledManifest: FilePin, contexts: List<Context>, runtimeFiles: List<FilePin>,
    val reviewSha256: String,
) {
    /** Preserves the old exact-shape API and its v1 byte encoding. */
    constructor(model: Model, runtime: Runtime, shape: Shape, cache: Cache?,
        compiledManifest: FilePin, contexts: List<Context>, runtimeFiles: List<FilePin>, reviewSha256: String):
        this(model,runtime,Policy.Exact(shape,cache),compiledManifest,contexts,runtimeFiles,reviewSha256)
    private sealed interface Policy {
        data class Exact(val shape:Shape,val cache:Cache?):Policy
        data class Capacity(val identity:CapacityIdentity,val proofs:CapacityProofs):Policy
    }
    val shape:Shape get()=(policy as? Policy.Exact)?.shape
        ?: error("Capacity artifact has no fixed request Shape")
    val cache:Cache? get()=when(val p=policy) {is Policy.Exact->p.cache;is Policy.Capacity->p.identity.cache}
    val capacityIdentity:CapacityIdentity? get()=(policy as? Policy.Capacity)?.identity
    val capacityProofs:CapacityProofs? get()=(policy as? Policy.Capacity)?.proofs
    data class Model(val manifest: String, val base: String, val locus: String,
        val selection: String, val tokenizer: String, val processor: String) {
        init { listOf(manifest,base,locus,selection,tokenizer,processor).forEach(::hash) }
    }
    data class Runtime(val manifest: FilePin, val abi: String, val socModel: Int, val htpArch: Int,
        val ort: String, val qnn: String, val qairt: String) {
        init {
            require(manifest.role == Role.RUNTIME_MANIFEST)
            require(abi == "arm64-v8a" && socModel == 69 && htpArch == 79)
            require(ort == "1.29.0" && qnn == "2.7.0" && qairt == "2.51.0")
        }
    }
    /** Exact prepared natural geometry; this is not a padded or universal request bucket. */
    data class Shape(val gridHeight: Int, val gridWidth: Int, val patches: Int, val sequence: Int,
        val images: Int, val imageStart: Int, val boxIndex: Int) {
        init {
            require(gridHeight in 2..4096 && gridWidth in 2..4096 && gridHeight%2==0 && gridWidth%2==0)
            require(gridHeight.toLong()*gridWidth == patches.toLong() && patches in 4..4096 && images==patches/4)
            require(sequence in 1..2048 && imageStart>0 && imageStart.toLong()+images<boxIndex && boxIndex+1==sequence)
        }
    }
    data class Cache(val queryRows: Int, val capacity: Int, val exportRecipeSha256: String) {
        init { require(queryRows in listOf(16,32,64,128) && capacity in 1..2048); hash(exportRecipeSha256) }
    }
    /** Mirrors Rust CapacityPackIdentity. No capture, grid, S, span or BOX is part of it. */
    data class CapacityIdentity(val manifestSha256:String,val model:Model,val socModel:Int,val htpArch:Int,
        val runtimeManifestSha256:String,val visionCapacity:Int,val cache:Cache,
        val visionQualificationSha256:String,val textQualificationSha256:String,val boxRowQualificationSha256:String) {
        init {
            listOf(manifestSha256,runtimeManifestSha256,visionQualificationSha256,
                textQualificationSha256,boxRowQualificationSha256).forEach(::hash)
            require(socModel==69 && htpArch==79 && visionCapacity==1600)
            require(cache.queryRows in listOf(32,64,128) && cache.capacity==2048)
        }
        val exportRecipeSha256:String get()=cache.exportRecipeSha256
    }
    data class TrainedModel(val manifest:String,val base:String,val locus:String,val selection:String) {
        init {listOf(manifest,base,locus,selection).forEach(::hash)}
        fun matches(model:Model)=this==TrainedModel(model.manifest,model.base,model.locus,model.selection)
    }
    data class ContextPin(val stage:String,val onnxSha256:String,val binarySha256:String,val compilerReceiptSha256:String) {
        init {require(stage in neuralStages);listOf(onnxSha256,binarySha256,compilerReceiptSha256).forEach(::hash)}
        fun matches(context:Context)=stage==context.stage && onnxSha256==context.onnx.sha256 &&
            binarySha256==context.binary.sha256 && compilerReceiptSha256==context.compilerReceipt.sha256
    }
    enum class ProofKind(val fileName:String) { VISION("vision.json"), TEXT("text.json"), BOX_ROW("box-row.json") }
    /** Code-owned review bindings, NOT a parser or a claim that a hash alone qualifies execution.
     * Rust reads the same leased JSON bytes and enforces its complete evidence schema before use. */
    class CapacityProof(val kind:ProofKind,val file:FilePin,val model:TrainedModel,contexts:List<ContextPin>,
        val textCache:Cache?=null) {
        val contexts:List<ContextPin> = Collections.unmodifiableList(ArrayList(contexts))
        init {
            require(file.role==Role.CAPACITY_QUALIFICATION && file.path=="qualification/${kind.fileName}")
            val expected=when(kind) {
                ProofKind.VISION->neuralStages.take(29)
                ProofKind.TEXT->(0..27).map {"text.block.$it"}
                ProofKind.BOX_ROW->listOf("text.final_norm")
            }
            require(this.contexts.map {it.stage}==expected)
            if(kind==ProofKind.TEXT) require(textCache!=null && textCache.queryRows in listOf(32,64,128) && textCache.capacity==2048)
            else require(textCache==null)
        }
    }
    class CapacityProofs(val vision:CapacityProof,val text:CapacityProof,val boxRow:CapacityProof) {
        init {require(vision.kind==ProofKind.VISION && text.kind==ProofKind.TEXT && boxRow.kind==ProofKind.BOX_ROW)}
        fun all()=listOf(vision,text,boxRow)
    }
    enum class Role { COMPILED_MANIFEST, RUNTIME_MANIFEST, RUNTIME_LIBRARY, CONTEXT_ONNX, CONTEXT_BINARY, COMPILER_RECEIPT, COMPILER_TRACE, CAPACITY_QUALIFICATION }
    data class FilePin(val path: String, val bytes: Long, val sha256: String, val role: Role) {
        init {
            LocusCompiledPlan.path(path); LocusCompiledPlan.hash(sha256)
            require(bytes in 1..(1024L*1024*1024))
            if (role==Role.COMPILED_MANIFEST || role==Role.RUNTIME_MANIFEST || role==Role.COMPILER_RECEIPT)
                require(bytes<=4L*1024*1024)
            if(role==Role.CAPACITY_QUALIFICATION) require(bytes<=1024L*1024)
        }
    }
    data class Context(val stage: String, val onnx: FilePin, val binary: FilePin,
        val compilerReceipt: FilePin, val trace: FilePin? = null) {
        init {
            require(stage in neuralStages)
            require(onnx.role==Role.CONTEXT_ONNX && binary.role==Role.CONTEXT_BINARY && compilerReceipt.role==Role.COMPILER_RECEIPT)
            require(trace==null || trace.role==Role.COMPILER_TRACE)
            val prefix="contexts/$stage/"
            require(listOfNotNull(onnx,binary,compilerReceipt,trace).all { it.path.startsWith(prefix) && it.path.removePrefix(prefix).indexOf('/')<0 })
        }
        fun files()=listOfNotNull(onnx,binary,compilerReceipt,trace)
    }
    val contexts: List<Context> = Collections.unmodifiableList(ArrayList(contexts))
    val runtimeFiles: List<FilePin> = Collections.unmodifiableList(ArrayList(runtimeFiles))
    val files: List<FilePin>
    val totalBytes: Long
    private val encoded: ByteArray
    val identity: String
    fun planBytes(): ByteArray = encoded.copyOf()
    /** Geometry preflight only. It never turns host evidence into physical/precision acceptance. */
    fun admits(actualModel:Model,actual:Shape):Boolean {
        if(actualModel!=model)return false
        return when(val p=policy) {
            is Policy.Exact->actual==p.shape
            is Policy.Capacity->actual.patches<=p.identity.visionCapacity && actual.sequence<=p.identity.cache.capacity &&
                (actual.sequence+p.identity.cache.queryRows-1)/p.identity.cache.queryRows<=65
        }
    }
    init {
        hash(reviewSha256)
        require(compiledManifest.role==Role.COMPILED_MANIFEST && compiledManifest.path=="compiled-manifest.json")
        require(runtime.manifest.path=="runtime/runtime.json")
        require(this.contexts.size==59 && this.contexts.map { it.stage }.toSet()==neuralStages.toSet())
        require(this.runtimeFiles.size in 1..32 && this.runtimeFiles.all { it.role==Role.RUNTIME_LIBRARY && it.path.startsWith("runtime/") && it.path.count { c->c=='/' }==1 })
        when(val p=policy) {
            is Policy.Exact->p.cache?.let {require(p.shape.sequence<=it.capacity && (p.shape.sequence+it.queryRows-1)/it.queryRows<=65)}
            is Policy.Capacity->{
                val id=p.identity
                require(id.model==model && id.manifestSha256==compiledManifest.sha256 && id.runtimeManifestSha256==runtime.manifest.sha256)
                require(id.socModel==runtime.socModel && id.htpArch==runtime.htpArch)
                require(p.proofs.vision.file.sha256==id.visionQualificationSha256 && p.proofs.text.file.sha256==id.textQualificationSha256 &&
                    p.proofs.boxRow.file.sha256==id.boxRowQualificationSha256 && p.proofs.text.textCache==id.cache)
                p.proofs.all().forEach {proof->
                    require(proof.model.matches(model))
                    proof.contexts.forEach {pin->require(pin.matches(this.contexts.single {it.stage==pin.stage}))}
                }
            }
        }
        val proofFiles=capacityProofs?.all()?.map {it.file}.orEmpty()
        files=Collections.unmodifiableList((listOf(compiledManifest,runtime.manifest)+this.runtimeFiles+this.contexts.flatMap { it.files() }+proofFiles).sortedBy { it.path })
        require(files.size<=272 && files.map { it.path }.distinct().size==files.size)
        require(files.none { it.path=="plan.bin" || it.path.split('/').dropLast(1).any { part->part=="plan.bin" } })
        totalBytes=files.fold(0L) { sum,p->Math.addExact(sum,p.bytes) }
        require(totalBytes<=12L*1024*1024*1024)
        // Exact canonical typed-plan bytes bind all relationships, not just a folder name or marker.
        val sink=ByteArrayOutputStream()
        DataOutputStream(sink).use { out ->
            fun s(value:String)=out.writeUTF(value)
            s(if(policy is Policy.Exact) "RippleLocusCompiledPlan-v1" else "RippleLocusCompiledCapacityPlan-v1")
            listOf(model.manifest,model.base,model.locus,model.selection,model.tokenizer,model.processor,
                runtime.abi,runtime.ort,runtime.qnn,runtime.qairt,reviewSha256).forEach(::s)
            out.writeInt(runtime.socModel);out.writeInt(runtime.htpArch)
            when(val p=policy) {
                is Policy.Exact->{
                    listOf(p.shape.gridHeight,p.shape.gridWidth,p.shape.patches,p.shape.sequence,p.shape.images,p.shape.imageStart,p.shape.boxIndex).forEach(out::writeInt)
                    out.writeBoolean(p.cache!=null);p.cache?.let {out.writeInt(it.queryRows);out.writeInt(it.capacity);s(it.exportRecipeSha256)}
                }
                is Policy.Capacity->{
                    val id=p.identity
                    s(id.manifestSha256);s(id.runtimeManifestSha256);out.writeInt(id.visionCapacity)
                    out.writeInt(id.cache.queryRows);out.writeInt(id.cache.capacity);s(id.exportRecipeSha256)
                    s(id.visionQualificationSha256);s(id.textQualificationSha256);s(id.boxRowQualificationSha256)
                    // Versioned topology: original grid -> tail pad, cached text -> true BOX -> row norm -> head reshape.
                    s("vision-policy1-tail-only-c2048-bounded128_mul-wide-softmax-box-row-f32-v1")
                    p.proofs.all().forEach {proof->
                        s(proof.kind.name);s(proof.file.path)
                        listOf(proof.model.manifest,proof.model.base,proof.model.locus,proof.model.selection).forEach(::s)
                        out.writeInt(proof.contexts.size)
                        proof.contexts.forEach {s(it.stage);s(it.onnxSha256);s(it.binarySha256);s(it.compilerReceiptSha256)}
                    }
                }
            }
            out.writeInt(files.size);files.forEach { s(it.path);out.writeLong(it.bytes);s(it.sha256);s(it.role.name) }
            neuralStages.forEach { id -> val c=this.contexts.single { it.stage==id };s(id);s(c.onnx.path);s(c.binary.path);s(c.compilerReceipt.path);s(c.trace?.path.orEmpty()) }
        }
        encoded=sink.toByteArray();require(encoded.size<=256*1024);identity=sha(encoded)
    }
    companion object {
        fun capacity(identity:CapacityIdentity,runtime:Runtime,compiledManifest:FilePin,contexts:List<Context>,
            runtimeFiles:List<FilePin>,proofs:CapacityProofs,reviewSha256:String)=
            LocusCompiledPlan(identity.model,runtime,Policy.Capacity(identity,proofs),compiledManifest,contexts,runtimeFiles,reviewSha256)
        val neuralStages: List<String> = buildList {
            add("vision.patch");for(i in 0..23)add("vision.block.$i")
            for(i in 0..2)add("vision.deepstack.$i")
            add("vision.merger");for(i in 0..27)add("text.block.$i")
            add("text.final_norm");add("box.head")
        }
        fun hash(value:String) { require(value.matches(Regex("[a-f0-9]{64}")) && value.any { it!='0' }) }
        fun path(value:String) {
            require(value.length in 1..180 && value.split('/').size in 1..4)
            require(value.split('/').all { it.matches(Regex("[A-Za-z0-9_.-]+")) && it!="." && it!=".." && !it.startsWith('.') })
        }
        fun sha(bytes:ByteArray):String=MessageDigest.getInstance("SHA-256").digest(bytes).joinToString("") { "%02x".format(it.toInt() and 255) }
    }
}

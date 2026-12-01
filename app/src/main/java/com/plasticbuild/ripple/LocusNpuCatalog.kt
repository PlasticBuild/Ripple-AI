package com.plasticbuild.ripple

import android.content.Context
import android.os.Process
import android.system.Os
import android.system.OsConstants
import java.io.File
import java.nio.file.FileVisitResult
import java.nio.file.Files
import java.nio.file.SimpleFileVisitor
import java.nio.file.attribute.BasicFileAttributes
import java.security.MessageDigest
import java.util.UUID

/** Code-owned reviewed definitions only. No file discovery, download, JSON promotion or default NPU route. */
internal object LocusNpuCatalog {
    data class NativePin(val name:String,val bytes:Long,val sha256:String) {
        init {require(name.matches(Regex("lib[A-Za-z0-9_]+\\.so")) && bytes in 1..(256L*1024*1024));LocusCompiledPlan.hash(sha256)}
    }
    class Entry internal constructor(val plan:LocusCompiledPlan,val preparation:LocusPreparationPlan,nativePins:List<NativePin>) {
        val nativePins:List<NativePin> = java.util.Collections.unmodifiableList(ArrayList(nativePins))
        init {
            require(plan.capacityIdentity!=null && plan.capacityProofs!=null)
            require(preparation.originalModel==plan.model)
            require(this.nativePins.size in 2..4 && this.nativePins.map {it.name}.distinct().size==this.nativePins.size)
            require(this.nativePins.map {it.name}.containsAll(listOf("libripple_locus_android.so","libripple_qnn_stage.so")))
        }
        val id:String get()=plan.identity
        val expectation:LocusExecutionExpectation get()=LocusExecutionExpectation.QnnHtp(setOf(plan.compiledManifest.sha256),LocusPreparationExpectation(preparation))
        fun verifyNativeLibraries(context:Context,checkCancelled:()->Unit) {
            val root=File(context.applicationInfo.nativeLibraryDir).canonicalFile
            for(pin in nativePins) {
                checkCancelled();val file=File(root,pin.name);require(file.canonicalFile==file.absoluteFile && file.isFile && file.length()==pin.bytes)
                val digest=MessageDigest.getInstance("SHA-256");var count=0L;val block=ByteArray(256*1024)
                file.inputStream().use {stream->while(true){checkCancelled();val n=stream.read(block);if(n<0)break;count+=n;require(count<=pin.bytes);digest.update(block,0,n)}}
                require(count==pin.bytes && digest.digest().joinToString("") {"%02x".format(it.toInt() and 255)}==pin.sha256)
            }
        }
    }
    // Future generated entries must match native npu_catalog::lookup byte pins and actual qualification receipts.
    // The current C2048/geometry work has not produced an enabled production catalog.
    private val reviewedEntries:List<Entry> = LocusPublicCatalogCandidate.entries()
    fun requireEntry(id:String):Entry {
        require(id.matches(Regex("[a-f0-9]{64}"))) {"Invalid compiled catalog identity"}
        return reviewedEntries.singleOrNull {it.id==id} ?: error("No qualified compiled catalog is enabled")
    }
    fun available():Boolean=reviewedEntries.isNotEmpty()
    fun entries():List<Entry> = reviewedEntries.toList()

    /** The JNI GlobalRef keeps this owner reachable; only worker finally closes after nativeClose. */
    class LeaseOwner(val preparation:LocusPreparationStore.Lease,val compiled:LocusCompiledStore.Lease)

    fun freshEvidence(context:Context,requestId:Long,generation:Long,checkCancelled:()->Unit):LocusNpuEvidenceStore.Lease =
        LocusNpuEvidenceAndroidStore.create(context,checkCancelled).begin(requestId,generation)
    /** Native profiles only; no result.json AtomicFile in this tree. NOFOLLOW attributes avoid stat races. */
    fun checkEvidence(root:File) {
        var bytes=0L;var files=0
        Files.walkFileTree(root.toPath(),emptySet(),3,object:SimpleFileVisitor<java.nio.file.Path>() {
            override fun preVisitDirectory(path:java.nio.file.Path,attrs:BasicFileAttributes):FileVisitResult {
                require(attrs.isDirectory && !attrs.isSymbolicLink);return FileVisitResult.CONTINUE
            }
            override fun visitFile(path:java.nio.file.Path,attrs:BasicFileAttributes):FileVisitResult {
                require(attrs.isRegularFile && !attrs.isSymbolicLink)
                bytes=Math.addExact(bytes,attrs.size());files++
                require(bytes<=64L*1024*1024 && files<=2048) {"NPU evidence limit exceeded"}
                return FileVisitResult.CONTINUE
            }
        })
    }
}

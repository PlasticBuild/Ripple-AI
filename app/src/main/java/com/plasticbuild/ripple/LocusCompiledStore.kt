package com.plasticbuild.ripple

import java.io.Closeable
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.io.InputStream
import java.io.RandomAccessFile
import java.nio.channels.FileLock
import java.nio.file.Files
import java.nio.file.LinkOption.NOFOLLOW_LINKS
import java.nio.file.StandardCopyOption.ATOMIC_MOVE
import java.security.MessageDigest
import java.util.concurrent.atomic.AtomicBoolean

internal fun interface LocusStoreCancellation { fun check() }
internal data class LocusPrivateStat(val directory:Boolean,val regular:Boolean,val symbolic:Boolean,
    val uid:Int,val gid:Int,val mode:Int,val device:Long,val inode:Long,val bytes:Long)
/** Android uses lstat/fstat/chmod. Host tests supply metadata only; real file/lock/SHA operations remain. */
internal interface LocusPrivateFiles {
    val uid:Int
    fun stat(file:File):LocusPrivateStat
    fun stat(file:RandomAccessFile,expectedPath:File):LocusPrivateStat
    fun mode(file:File,mode:Int)
    fun syncDirectory(file:File)
}

/** Cancellation and publication have one linearization point. No rollback after a committed rename. */
internal class LocusCompiledInstall {
    private var cancelled=false
    private var committed=false
    private var used=false
    @Synchronized fun claim() {kotlin.check(!used) {"Use a new install owner"};used=true;check()}
    @Synchronized fun check() { if(cancelled)throw java.util.concurrent.CancellationException("Pack install cancelled") }
    @Synchronized fun cancel() { if(!committed)cancelled=true }
    @Synchronized fun commit(action:()->Unit) { check();action();committed=true }
}

/**
 * Blocking IO candidate. Production factory accepts Context only, not an arbitrary filesystem root.
 * Registry follows LocusOriginalBundleStore: one OS lock descriptor per process/path. The lock inode
 * is outside every version directory and is never renamed/deleted. All writers honor this lock.
 */
internal class LocusCompiledStore internal constructor(private val root:File,
    private val plan:LocusCompiledPlan,private val privateFiles:LocusPrivateFiles) {
    private val committed get()=child(root,plan.identity)
    private val pending get()=child(root,"pending-${plan.identity}")
    private val lockFile get()=child(root,"lock-${plan.identity}")
    private class Held(val file:RandomAccessFile,val lock:FileLock,var readers:Int)
    companion object {
        private val locks=mutableMapOf<String,Held>()
        private const val FILE_MODE=256 //0400
        private const val DIRECTORY_MODE=320 //0500
        private const val WRITE_DIRECTORY_MODE=448 //0700
        private const val LOCK_MODE=384 //0600
        private const val RESERVE=64L*1024*1024
    }
    init { require(root.isAbsolute && root.canonicalFile==root && privateFiles.uid>=10000) }

    private fun child(parent:File,name:String):File {
        require(name.isNotEmpty() && name!="." && name!=".." && !name.contains('/') && !name.contains('\\'))
        return File(parent,name).also { if(it.canonicalFile!=it.absoluteFile)throw IOException("Redirected private pack path") }
    }
    private fun entry(dir:File,relative:String):File {
        LocusCompiledPlan.path(relative)
        var next=dir;relative.split('/').forEach { next=child(next,it) };return next
    }
    private fun checked(file:File,directory:Boolean,allowed:Set<Int>):LocusPrivateStat {
        if(file.canonicalFile!=file.absoluteFile)throw IOException("Noncanonical private pack path")
        val s=privateFiles.stat(file)
        if(s.symbolic || s.uid!=privateFiles.uid || s.directory!=directory || (!directory && !s.regular) ||
            s.mode.and(4095) !in allowed)throw IOException("Private pack ownership/type/mode changed")
        return s
    }
    private fun mkdir(file:File) {
        if(!Files.exists(file.toPath(),NOFOLLOW_LINKS)) {
            if(!file.mkdir())throw IOException("Cannot create private pack directory")
            privateFiles.mode(file,WRITE_DIRECTORY_MODE)
        }
        checked(file,true,setOf(WRITE_DIRECTORY_MODE))
    }
    private fun prepareRoot() {
        // Factory has validated the Context-derived parent; never create arbitrary ancestors.
        mkdir(root)
    }
    private fun lock(shared:Boolean):Closeable {
        prepareRoot();val path=lockFile;val key=path.path
        synchronized(locks) {
            val held=locks[key]
            if(held!=null) {
                if(!shared || held.readers==0)throw IOException("Compiled pack is in use")
                held.readers++
            } else {
                if(Files.exists(path.toPath(),NOFOLLOW_LINKS))checked(path,false,setOf(LOCK_MODE))
                val file=RandomAccessFile(path,"rw")
                try {
                    privateFiles.mode(path,LOCK_MODE)
                    val named=checked(path,false,setOf(LOCK_MODE));val opened=privateFiles.stat(file,path)
                    if(named.device!=opened.device || named.inode!=opened.inode)throw IOException("Lock inode changed")
                    val heldLock=try { file.channel.tryLock(0,Long.MAX_VALUE,shared) } catch(e:Exception) { throw IOException("Compiled pack is in use",e) }
                        ?:throw IOException("Compiled pack is in use")
                    locks[key]=Held(file,heldLock,if(shared)1 else 0)
                } catch(e:Throwable) { file.close();throw e }
            }
        }
        val released=AtomicBoolean(false)
        return Closeable {
            if(released.compareAndSet(false,true)) synchronized(locks) {
                val held=checkNotNull(locks[key])
                if(held.readers==0 || --held.readers==0) {
                    locks.remove(key)
                    try {held.lock.release()} finally {held.file.close()}
                }
            }
        }
    }
    private fun expectedFiles()=plan.files.associateBy { it.path }
    private fun directories():Set<String> = buildSet {
        plan.files.forEach { p -> val parts=p.path.split('/');for(i in 1 until parts.size)add(parts.take(i).joinToString("/")) }
    }
    /** Bounded fixed inventory. Unknown entries and symlinks fail before any deletion or JNI descriptor. */
    private fun inventory(dir:File,complete:Boolean):List<File> {
        if(!Files.exists(dir.toPath(),NOFOLLOW_LINKS)) { if(complete)throw IOException("Compiled pack is absent");return emptyList() }
        val allowed=expectedFiles().keys+"plan.bin";val dirs=directories();val seen=mutableSetOf<String>();val entries=mutableListOf<File>()
        val directoryModes=if(complete && dir==committed)setOf(DIRECTORY_MODE) else setOf(DIRECTORY_MODE,WRITE_DIRECTORY_MODE)
        checked(dir,true,directoryModes)
        fun walk(folder:File,prefix:String,depth:Int) {
            if(depth>4)throw IOException("Pack depth exceeded")
            Files.newDirectoryStream(folder.toPath()).use { stream -> for(path in stream) {
                val file=child(folder,path.fileName.toString());val rel=prefix+file.name
                if(!seen.add(rel) || seen.size>allowed.size+dirs.size)throw IOException("Unbounded pack inventory")
                if(rel in dirs) {checked(file,true,directoryModes);walk(file,"$rel/",depth+1)}
                else if(rel in allowed)checked(file,false,if(!complete && dir==pending)setOf(FILE_MODE,LOCK_MODE) else setOf(FILE_MODE))
                else throw IOException("Unknown pack entry: $rel")
                entries+=file
            }}
        }
        walk(dir,"",0)
        if(complete && seen!=allowed+dirs)throw IOException("Incomplete compiled pack")
        return entries
    }
    private fun verify(dir:File,cancel:LocusStoreCancellation,retain:Boolean):List<RandomAccessFile> {
        inventory(dir,true);val opened=mutableListOf<RandomAccessFile>();val buffer=ByteArray(256*1024)
        try {
            val marker=plan.planBytes()
            val all=plan.files+LocusCompiledPlan.FilePin("plan.bin",marker.size.toLong(),LocusCompiledPlan.sha(marker),LocusCompiledPlan.Role.COMPILED_MANIFEST)
            for(pin in all) {
                cancel.check();val file=entry(dir,pin.path);val named=checked(file,false,setOf(FILE_MODE))
                val handle=RandomAccessFile(file,"r");opened+=handle
                val start=privateFiles.stat(handle,file)
                if(start.device!=named.device || start.inode!=named.inode || start.bytes!=pin.bytes || start.uid!=privateFiles.uid || start.mode.and(4095)!=FILE_MODE)
                    throw IOException("Opened pack file differs from private pinned path")
                val digest=MessageDigest.getInstance("SHA-256");var count=0L
                while(true) { cancel.check();val n=handle.read(buffer);if(n<0)break;count+=n
                    if(count>pin.bytes)throw IOException("Pack grew during verification");digest.update(buffer,0,n) }
                val end=privateFiles.stat(handle,file);val current=checked(file,false,setOf(FILE_MODE))
                if(count!=pin.bytes || digest.digest().joinToString("") {"%02x".format(it.toInt() and 255)}!=pin.sha256 || end!=start || current!=named)
                    throw IOException("Compiled pack integrity changed")
                handle.seek(0)
            }
            cancel.check();if(!retain) {opened.asReversed().forEach {it.close()};opened.clear()};return opened
        } catch(e:Throwable) {opened.asReversed().forEach {runCatching {it.close()}};throw e}
    }
    class AuthenticatedDescriptor internal constructor(authority:Any,private val folder:File,
        private val pins:LocusCompiledPlan,private val checkLive:()->Unit) {
        init {check(authority===LeaseAuthority) {"Descriptor requires a verified live lease"}}
        val directory:File get() {checkLive();return folder}
        val plan:LocusCompiledPlan get() {checkLive();return pins}
        /** A request Shape is separate from the immutable capacity identity. Rust must still read
         * all three pinned capacity qualifications before constructing its executable pack. */
        fun forRequest(model:LocusCompiledPlan.Model,shape:LocusCompiledPlan.Shape):RequestDescriptor {
            checkLive();require(pins.admits(model,shape)) {"Request model/geometry outside compiled policy"}
            return RequestDescriptor(this,model,shape)
        }
    }
    class RequestDescriptor internal constructor(private val source:AuthenticatedDescriptor,
        private val requestModel:LocusCompiledPlan.Model,private val requestShape:LocusCompiledPlan.Shape) {
        private fun checked():AuthenticatedDescriptor {
            require(source.plan.admits(requestModel,requestShape));return source
        }
        val directory:File get()=checked().directory
        val plan:LocusCompiledPlan get()=checked().plan
        val model:LocusCompiledPlan.Model get() {checked();return requestModel}
        val shape:LocusCompiledPlan.Shape get() {checked();return requestShape}
    }
    class Lease internal constructor(private val directory:File,private val plan:LocusCompiledPlan,
        private val handles:List<RandomAccessFile>,private val release:Closeable,authority:Any):Closeable {
        init {check(authority===LeaseAuthority)}
        private val closed=AtomicBoolean(false)
        @Synchronized fun descriptor():AuthenticatedDescriptor {
            check(!closed.get()) {"Compiled pack lease is closed"}
            return AuthenticatedDescriptor(LeaseAuthority,directory,plan) {check(!closed.get()) {"Compiled pack lease is closed"}}
        }
        /** Caller must wait for native close/join or proven worker death. Cancellation alone is insufficient. */
        @Synchronized override fun close() {
            if(closed.compareAndSet(false,true)) {
                var failure:Throwable?=null
                handles.asReversed().forEach {try {it.close()}catch(e:Throwable){if(failure==null)failure=e else failure!!.addSuppressed(e)}}
                try {release.close()}catch(e:Throwable){if(failure==null)failure=e else failure!!.addSuppressed(e)}
                failure?.let {throw it}
            }
        }
    }
    fun acquireLease(cancel:LocusStoreCancellation):Lease {
        cancel.check();val held=lock(true)
        try {val files=verify(committed,cancel,true);return Lease(committed,plan,files,held,LeaseAuthority)}
        catch(e:Throwable) {held.close();throw e}
    }
    /** The provider supplies exact pinned bytes only. No URL or resumable identity repair exists here. */
    fun install(owner:LocusCompiledInstall,cancel:LocusStoreCancellation,open:(LocusCompiledPlan.FilePin)->InputStream) {
        owner.claim();val check=LocusStoreCancellation {cancel.check();owner.check()};check.check()
        lock(false).use {
            if(Files.exists(committed.toPath(),NOFOLLOW_LINKS)) {verify(committed,check,false);return}
            if(Files.exists(pending.toPath(),NOFOLLOW_LINKS))throw IOException("Remove the owned incomplete installation before retrying")
            if(root.usableSpace<plan.totalBytes+plan.planBytes().size+RESERVE)throw IOException("Insufficient private storage")
            mkdir(pending);directories().sortedBy {it.count {c->c=='/'}}.forEach {mkdir(entry(pending,it))}
            fun copy(pin:LocusCompiledPlan.FilePin,input:InputStream) {
                input.use { source ->
                    val target=entry(pending,pin.path)
                    if(!target.createNewFile())throw IOException("Pack target already exists")
                    privateFiles.mode(target,LOCK_MODE)
                    val buffer=ByteArray(256*1024);var count=0L;val hash=MessageDigest.getInstance("SHA-256")
                    FileOutputStream(target,false).use { output ->
                    while(true) {check.check();val n=source.read(buffer);if(n<0)break;count+=n
                        if(count>pin.bytes)throw IOException("Source exceeds pinned bytes");output.write(buffer,0,n);hash.update(buffer,0,n)}
                    output.fd.sync()
                    }
                    if(count!=pin.bytes || hash.digest().joinToString("") {"%02x".format(it.toInt() and 255)}!=pin.sha256)
                        throw IOException("Source bytes differ from reviewed plan")
                    privateFiles.mode(target,FILE_MODE)
                }
            }
            for(pin in plan.files) {check.check();copy(pin,open(pin))}
            val marker=plan.planBytes();copy(LocusCompiledPlan.FilePin("plan.bin",marker.size.toLong(),LocusCompiledPlan.sha(marker),LocusCompiledPlan.Role.COMPILED_MANIFEST),marker.inputStream())
            verify(pending,check,false)
            directories().sortedByDescending {it.count {c->c=='/'}}.forEach {privateFiles.syncDirectory(entry(pending,it));privateFiles.mode(entry(pending,it),DIRECTORY_MODE)}
            privateFiles.syncDirectory(pending);privateFiles.mode(pending,DIRECTORY_MODE)
            owner.commit {check.check();if(Files.exists(committed.toPath(),NOFOLLOW_LINKS))throw IOException("Identity already installed")
                Files.move(pending.toPath(),committed.toPath(),ATOMIC_MOVE);privateFiles.syncDirectory(root)}
        }
    }
    /** Exact enumerated removal only; unknown/symlinked entries remain untouched for explicit recovery. */
    fun remove(cancel:LocusStoreCancellation) {
        cancel.check();lock(false).use {
            val trees=listOf(committed,pending).map {it to inventory(it,false)} // validate both before mutation
            for((dir,entries)in trees) {
                if(!Files.exists(dir.toPath(),NOFOLLOW_LINKS))continue
                cancel.check();privateFiles.mode(dir,WRITE_DIRECTORY_MODE)
                entries.filter {privateFiles.stat(it).directory}.sortedBy {it.path.length}.forEach {privateFiles.mode(it,WRITE_DIRECTORY_MODE)}
                for(file in entries.sortedByDescending {it.path.length}) {cancel.check();Files.delete(file.toPath())}
                Files.delete(dir.toPath());privateFiles.syncDirectory(root)
            }
        }
    }
}

private object LeaseAuthority

package com.plasticbuild.ripple

import java.io.Closeable
import java.io.File
import java.io.IOException
import java.nio.ByteBuffer
import java.nio.channels.FileChannel
import java.nio.channels.FileLock
import java.nio.file.Files
import java.nio.file.LinkOption.NOFOLLOW_LINKS
import java.nio.file.StandardCopyOption.ATOMIC_MOVE
import java.nio.file.StandardCopyOption.REPLACE_EXISTING
import java.util.UUID
import java.util.concurrent.atomic.AtomicBoolean

internal data class LocusNpuEvidenceStat(val directory:Boolean,val regular:Boolean,val symbolic:Boolean,
    val uid:Int,val mode:Int,val device:Long,val inode:Long,val bytes:Long,val links:Long)
internal interface LocusNpuEvidenceHandle:Closeable {
    val channel:FileChannel
    fun stat():LocusNpuEvidenceStat
}
/** Production opens descriptors with O_NOFOLLOW; tests supply metadata but use real file/lock/delete IO. */
internal interface LocusNpuEvidenceFiles {
    val uid:Int
    fun stat(file:File):LocusNpuEvidenceStat
    fun open(file:File,write:Boolean,createNew:Boolean=false):LocusNpuEvidenceHandle
    fun directoryMode(file:File)
    fun syncDirectory(file:File)
}

/** Only diagnostic profiles. Immutable model stores and capture/history directories are never inputs. */
internal class LocusNpuEvidenceStore internal constructor(private val evidence:File,private val control:File,
    private val files:LocusNpuEvidenceFiles,private val checkCancelled:()->Unit={}) {
    companion object {
        const val MAX_BYTES=64L*1024*1024
        const val MAX_FILES=2048
        const val KEEP_TERMINAL=2
        private const val MAX_RECORDS=3
        private const val MAX_LEDGER_BYTES=4096
        private const val PRIVATE_DIR=448 //0700
        private const val PRIVATE_FILE=384 //0600
        private val REQUEST=Regex("[1-9][0-9]{0,18}-[1-9][0-9]{0,18}-[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}")
        private val STAGE=Regex("stage-([1-9][0-9]{0,2})")
        private val ORT=Regex("ort_[A-Za-z0-9_.-]{1,160}\\.json")
    }
    internal data class Row(val sequence:Long,val status:Char,val name:String,val device:Long,val inode:Long)
    internal data class State(val next:Long,val rows:List<Row>)
    private data class Node(val file:File,val stat:LocusNpuEvidenceStat)
    private data class Tree(val root:Node,val files:List<Node>,val directories:List<Node>)
    private fun requireSafe(ok:Boolean,message:String) {if(!ok)throw IOException(message)}
    init {
        require(files.uid>=10000 && evidence.isAbsolute && control.isAbsolute)
        require(evidence.name=="locus-npu-evidence" && control.name=="locus-npu-evidence-control" && evidence.parentFile==control.parentFile)
        require(evidence.canonicalFile==evidence && control.canonicalFile==control)
    }
    private fun child(parent:File,name:String):File {
        requireSafe(name.isNotEmpty() && name!="." && name!=".." && '/' !in name && '\\' !in name,"Unsafe diagnostic child")
        return File(parent,name).also {requireSafe(it.absoluteFile==it.canonicalFile,"Redirected diagnostic path")}
    }
    private fun exists(file:File)=Files.exists(file.toPath(),NOFOLLOW_LINKS)
    private fun checked(file:File,directory:Boolean,device:Long?=null):LocusNpuEvidenceStat {
        requireSafe(file.absoluteFile==file.canonicalFile,"Redirected diagnostic entry")
        val s=files.stat(file)
        requireSafe(!s.symbolic && s.uid==files.uid && s.directory==directory && (directory || s.regular) &&
            s.mode.and(4095)==(if(directory)PRIVATE_DIR else PRIVATE_FILE),"Diagnostic ownership/type/mode differs")
        requireSafe(s.inode>0 && (device==null || s.device==device) && (if(directory)s.links>=1 else s.links==1L),"Diagnostic device/inode/link count differs")
        return s
    }
    private fun same(node:Node):LocusNpuEvidenceStat {
        val s=checked(node.file,node.stat.directory,node.stat.device)
        requireSafe(s.inode==node.stat.inode && (s.directory || s.bytes==node.stat.bytes),"Diagnostic entry changed before removal")
        return s
    }
    private fun mkdir(file:File) {
        if(!exists(file)) {requireSafe(file.mkdir(),"Cannot create diagnostic root");files.directoryMode(file)}
        checked(file,true)
    }
    private fun entries(directory:File):List<File> {
        checked(directory,true)
        return Files.newDirectoryStream(directory.toPath()).use {stream->
            val result=ArrayList<File>()
            for(path in stream) {
                checkCancelled();requireSafe(result.size<MAX_FILES+180,"Diagnostic inventory exceeded bound")
                result.add(child(directory,path.fileName.toString()))
            };result
        }
    }
    private fun controlInventory() {
        requireSafe(entries(control).all {it.name in setOf("lock-v1","state-v1")},"Unexpected diagnostic control entry; preserved")
    }
    private fun descriptor(file:File,handle:LocusNpuEvidenceHandle):LocusNpuEvidenceStat {
        val named=checked(file,false);val opened=handle.stat()
        requireSafe(named==opened,"Opened diagnostic descriptor differs from path");return named
    }
    internal class Gate(val file:File,val handle:LocusNpuEvidenceHandle,val lock:FileLock):Closeable {
        override fun close() {try{lock.release()}finally{handle.close()}}
    }
    private fun gate():Gate {
        checkCancelled();mkdir(evidence);mkdir(control)
        requireSafe(checked(evidence,true).device==checked(control,true).device,"Diagnostic roots differ in device")
        controlInventory();val path=child(control,"lock-v1")
        if(exists(path))checked(path,false)
        val h=try{files.open(path,true,!exists(path))}catch(error:Exception){
            if(!exists(path))throw error;checked(path,false);files.open(path,true)
        }
        try {
            descriptor(path,h)
            val lock=try{h.channel.tryLock()}catch(error:Exception){throw IOException("Diagnostic request is still active",error)}
                ?:throw IOException("Diagnostic request is still active")
            return Gate(path,h,lock).also {descriptor(path,h);controlInventory()}
        }catch(error:Throwable){h.close();throw error}
    }
    private fun guard(gate:Gate) {
        checkCancelled();requireSafe(gate.lock.isValid,"Diagnostic request lock lost");descriptor(gate.file,gate.handle)
        checked(evidence,true);checked(control,true);controlInventory()
    }
    private fun readState():State {
        val path=child(control,"state-v1");if(!exists(path))return State(1,emptyList())
        files.open(path,false).use {h->
            val s=descriptor(path,h);requireSafe(s.bytes in 1..MAX_LEDGER_BYTES,"Diagnostic ledger size differs")
            val buffer=ByteBuffer.allocate(s.bytes.toInt());while(buffer.hasRemaining())requireSafe(h.channel.read(buffer)>0,"Diagnostic ledger truncated")
            requireSafe(h.channel.read(ByteBuffer.allocate(1))==-1,"Diagnostic ledger grew");descriptor(path,h)
            val lines=buffer.array().toString(Charsets.UTF_8).split('\n')
            requireSafe(lines.size in 3..(MAX_RECORDS+3) && lines.last()=="" && lines[0]=="RippleLocusLogs-v1","Unknown diagnostic ledger; preserved")
            val next=lines[1].toLongOrNull()?:throw IOException("Invalid diagnostic ordinal")
            requireSafe(next>0,"Invalid diagnostic ordinal")
            val rows=lines.drop(2).dropLast(1).map {line->
                val p=line.split('|');requireSafe(p.size==5,"Invalid diagnostic ledger row")
                val seq=p[0].toLongOrNull()?:throw IOException("Invalid diagnostic ordinal")
                val device=p[3].toLongOrNull()?:throw IOException("Invalid diagnostic device")
                val inode=p[4].toLongOrNull()?:throw IOException("Invalid diagnostic inode")
                requireSafe(p[1].length==1 && p[1][0] in "PATD" && REQUEST.matches(p[2]) && seq in 1 until next &&
                    (if(p[1]=="P")device==0L && inode==0L else inode>0),"Invalid diagnostic ledger ownership")
                Row(seq,p[1][0],p[2],device,inode)
            }
            requireSafe(rows.size<=MAX_RECORDS && rows.map{it.name}.distinct().size==rows.size &&
                rows.map{it.sequence}.distinct().size==rows.size && rows.count{it.status in "PA"}<=1,"Unbounded/duplicate diagnostic ledger")
            return State(next,rows)
        }
    }
    private fun writeState(gate:Gate,state:State) {
        guard(gate);requireSafe(state.rows.size<=MAX_RECORDS,"Diagnostic ledger bound")
        val data=buildString {append("RippleLocusLogs-v1\n");append(state.next);append('\n')
            state.rows.sortedBy{it.sequence}.forEach {append("${it.sequence}|${it.status}|${it.name}|${it.device}|${it.inode}\n")}}.toByteArray(Charsets.UTF_8)
        requireSafe(data.size<=MAX_LEDGER_BYTES,"Diagnostic ledger byte bound")
        val pending=child(control,"state-v1.next");requireSafe(!exists(pending),"Unexpected pending diagnostic ledger; preserved")
        files.open(pending,true,true).use {h->descriptor(pending,h);val buffer=ByteBuffer.wrap(data)
            while(buffer.hasRemaining())requireSafe(h.channel.write(buffer)>0,"Diagnostic ledger write failed");h.channel.force(true);descriptor(pending,h)}
        // No other protocol writer can run while this lock is held. A valid
        // pending file left by a crash is deliberately preserved/fail-closed.
        val path=child(control,"state-v1");if(exists(path))checked(path,false)
        Files.move(pending.toPath(),path.toPath(),ATOMIC_MOVE,REPLACE_EXISTING);files.syncDirectory(control);guard(gate)
    }
    private fun tree(row:Row):Tree {
        val dir=child(evidence,row.name);val root=checked(dir,true)
        requireSafe(root.device==row.device && root.inode==row.inode,"Tracked diagnostic directory was replaced")
        val regular=ArrayList<Node>();val directories=ArrayList<Node>();var bytes=0L
        fun add(file:File) {val s=checked(file,false,root.device);bytes=Math.addExact(bytes,s.bytes)
            requireSafe(s.bytes>=0 && bytes<=MAX_BYTES && regular.size<MAX_FILES,"Per-request diagnostic bound exceeded")
            regular.add(Node(file,s))}
        for(file in entries(dir)) {
            if(file.name=="bridge-terminal-timing.json") {add(file);continue}
            val match=STAGE.matchEntire(file.name);requireSafe(match!=null && match.groupValues[1].toInt() in 1..177,"Unexpected diagnostic directory; preserved")
            directories.add(Node(file,checked(file,true,root.device)))
            for(profile in entries(file)) {
                requireSafe(profile.name in setOf("qnn.csv","qnn_qnn.log","bridge-timing.json") || ORT.matches(profile.name),"Unexpected diagnostic file; preserved")
                add(profile)
            }
        }
        return Tree(Node(dir,root),regular,directories)
    }
    private fun validate(state:State):Map<String,Tree> {
        val dirs=entries(evidence);requireSafe(dirs.size<=MAX_RECORDS,"Unexpected diagnostic directory count; preserved")
        requireSafe(dirs.all {REQUEST.matches(it.name) && state.rows.any {row->row.name==it.name}},"Untracked diagnostic data; preserved")
        val trees=HashMap<String,Tree>()
        for(row in state.rows) {
            val exists=exists(child(evidence,row.name))
            if(row.status=='P')requireSafe(!exists,"Uncommitted diagnostic directory; preserved")
            else if(row.status=='D' && !exists)continue
            else {requireSafe(exists,"Tracked terminal diagnostic directory missing");trees[row.name]=tree(row)}
        }
        return trees
    }
    private fun prune(gate:Gate,initial:State):State {
        var state=initial;validate(state) // Complete validation precedes ANY removal.
        val pending=state.rows.filter {it.status=='D'}+state.rows.filter {it.status=='T'}.sortedByDescending{it.sequence}.drop(KEEP_TERMINAL)
        for(row in pending) {
            guard(gate);validate(state)
            state=state.copy(rows=state.rows.map {if(it.name==row.name)it.copy(status='D') else it});writeState(gate,state)
            if(exists(child(evidence,row.name))) {
                val snapshot=tree(row)
                for(node in snapshot.files) {guard(gate);same(snapshot.root);same(node);Files.delete(node.file.toPath())}
                for(node in snapshot.directories) {guard(gate);same(snapshot.root);same(node);Files.delete(node.file.toPath())}
                guard(gate);same(snapshot.root);Files.delete(snapshot.root.file.toPath());files.syncDirectory(evidence)
            }
            state=state.copy(rows=state.rows.filter {it.name!=row.name});writeState(gate,state)
        }
        return state
    }
    fun begin(requestId:Long,generation:Long):Lease {
        require(requestId>0 && generation>0);val gate=gate()
        try {
            guard(gate);var state=readState();validate(state)
            // Exclusive acquisition proves every previous protocol writer has
            // released its lease, including OS release on worker process death.
            state=state.copy(rows=state.rows.filter {it.status!='P'}.map {if(it.status=='A')it.copy(status='T') else it})
            writeState(gate,state);state=prune(gate,state)
            requireSafe(state.rows.size<=KEEP_TERMINAL && state.next<Long.MAX_VALUE,"Diagnostic ordinal exhausted")
            val name="$requestId-$generation-${UUID.randomUUID()}";val dir=child(evidence,name)
            requireSafe(!exists(dir),"Fresh diagnostic directory collision")
            val pending=Row(state.next,'P',name,0,0);state=State(state.next+1,state.rows+pending);writeState(gate,state)
            requireSafe(dir.mkdir(),"Cannot create fresh diagnostic directory");files.directoryMode(dir)
            val admitted=checked(dir,true,checked(evidence,true).device);val active=pending.copy(status='A',device=admitted.device,inode=admitted.inode)
            state=state.copy(rows=state.rows.map {if(it.name==name)active else it});writeState(gate,state)
            requireSafe(entries(dir).isEmpty(),"Native evidence directory must start empty")
            return Lease(dir,this,gate,active)
        }catch(error:Throwable){gate.close();throw error}
    }
    class Lease internal constructor(val directory:File,private val owner:LocusNpuEvidenceStore,private val gate:Gate,private val row:Row) {
        private val finished=AtomicBoolean()
        /** Call only AFTER nativeClose and every mapped capture/model lease has closed. */
        fun finishAfterResourcesClosed() {
            check(finished.compareAndSet(false,true)) {"Diagnostic request closed twice"}
            try {
                owner.guard(gate);val state=owner.readState();owner.validate(state)
                owner.requireSafe(state.rows.singleOrNull{it.name==row.name}==row,"Diagnostic active owner changed")
                val terminal=state.copy(rows=state.rows.map {if(it.name==row.name)it.copy(status='T') else it})
                owner.writeState(gate,terminal);owner.prune(gate,terminal)
            }finally{gate.close()}
        }
    }
}

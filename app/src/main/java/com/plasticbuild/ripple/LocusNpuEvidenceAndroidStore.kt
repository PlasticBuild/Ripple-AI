package com.plasticbuild.ripple

import android.content.Context
import android.os.Process
import android.system.Os
import android.system.OsConstants
import android.system.StructStat
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.io.IOException
import java.nio.channels.FileChannel

/** Context-only roots. No caller-selected model/cache/history directories. */
internal object LocusNpuEvidenceAndroidStore {
    fun create(context:Context,checkCancelled:()->Unit):LocusNpuEvidenceStore {
        val app=context.applicationContext;val files=AndroidFiles()
        val roots=LocusContextRoots.resolve(app.dataDir,app.noBackupFilesDir,files.uid,Os.getgid()) {file->
            val s=Os.lstat(file.absolutePath)
            LocusPrivateStat(OsConstants.S_ISDIR(s.st_mode),OsConstants.S_ISREG(s.st_mode),OsConstants.S_ISLNK(s.st_mode),
                s.st_uid,s.st_gid,s.st_mode,s.st_dev,s.st_ino,s.st_size)
        }
        return LocusNpuEvidenceStore(File(roots.noBackup,"locus-npu-evidence"),File(roots.noBackup,"locus-npu-evidence-control"),files,checkCancelled)
    }
    private class AndroidFiles:LocusNpuEvidenceFiles {
        override val uid=Process.myUid()
        private fun convert(s:StructStat)=LocusNpuEvidenceStat(OsConstants.S_ISDIR(s.st_mode),OsConstants.S_ISREG(s.st_mode),
            OsConstants.S_ISLNK(s.st_mode),s.st_uid,s.st_mode,s.st_dev,s.st_ino,s.st_size,s.st_nlink)
        override fun stat(file:File)=convert(Os.lstat(file.absolutePath))
        override fun open(file:File,write:Boolean,createNew:Boolean):LocusNpuEvidenceHandle {
            require(file.canonicalFile==file.absoluteFile) {"Redirected diagnostic descriptor"}
            var flags=(if(write)OsConstants.O_RDWR else OsConstants.O_RDONLY) or OsConstants.O_NOFOLLOW or OsConstants.O_CLOEXEC
            if(createNew) {require(write);flags=flags or OsConstants.O_CREAT or OsConstants.O_EXCL}
            val fd=Os.open(file.absolutePath,flags,384)
            try {
                val s=convert(Os.fstat(fd))
                require(!s.symbolic && s.regular && s.uid==uid && s.mode.and(4095)==384 && s.links==1L) {"Private diagnostic file required"}
                val input=if(write)null else FileInputStream(fd)
                val output=if(write)FileOutputStream(fd) else null
                return object:LocusNpuEvidenceHandle {
                    override val channel:FileChannel=output?.channel ?: checkNotNull(input).channel
                    override fun stat()=convert(Os.fstat(fd))
                    override fun close() {if(output!=null)output.close() else checkNotNull(input).close()}
                }
            }catch(error:Throwable){Os.close(fd);throw error}
        }
        private fun directory(file:File,action:(java.io.FileDescriptor)->Unit) {
            require(file.canonicalFile==file.absoluteFile) {"Redirected diagnostic directory"}
            val named=stat(file);require(named.directory && !named.symbolic && named.uid==uid)
            val fd=Os.open(file.absolutePath,OsConstants.O_RDONLY or OsConstants.O_NOFOLLOW or OsConstants.O_CLOEXEC,0)
            try {
                val opened=convert(Os.fstat(fd))
                require(opened.directory && !opened.symbolic && opened.uid==uid && opened.device==named.device && opened.inode==named.inode)
                action(fd)
            }finally{Os.close(fd)}
        }
        override fun directoryMode(file:File)=directory(file) {Os.fchmod(it,448)}
        override fun syncDirectory(file:File)=directory(file) {fd->
            require(Os.fstat(fd).st_mode.and(4095)==448);Os.fsync(fd)
        }
    }
}

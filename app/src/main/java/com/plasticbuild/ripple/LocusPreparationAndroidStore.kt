package com.plasticbuild.ripple

import android.content.Context
import android.os.Process
import android.system.Os
import android.system.OsConstants
import android.system.StructStat
import java.io.File
import java.io.RandomAccessFile

/** Uses the application's actual canonical roots, including legitimate Android /data/data aliases. */
internal object LocusPreparationAndroidStore {
    fun create(context:Context,plan:LocusPreparationPlan):LocusPreparationStore {
        val app=context.applicationContext
        val files=AndroidPrivateFiles()
        val roots=LocusContextRoots.resolve(app.dataDir,app.noBackupFilesDir,files.uid,Os.getgid(),files::stat)
        val root=File(roots.noBackup,"locus-preparation-v1")
        require(root.canonicalFile==root.absoluteFile) {"Compiled root redirected"}
        return LocusPreparationStore(root,plan,files)
    }
    private class AndroidPrivateFiles:LocusPrivateFiles {
        override val uid=Process.myUid()
        private fun convert(s:StructStat)=LocusPrivateStat(OsConstants.S_ISDIR(s.st_mode),OsConstants.S_ISREG(s.st_mode),
            OsConstants.S_ISLNK(s.st_mode),s.st_uid,s.st_gid,s.st_mode,s.st_dev,s.st_ino,s.st_size)
        override fun stat(file:File)=convert(Os.lstat(file.absolutePath))
        override fun stat(file:RandomAccessFile,expectedPath:File)=convert(Os.fstat(file.fd))
        override fun mode(file:File,mode:Int)=Os.chmod(file.absolutePath,mode)
        override fun syncDirectory(file:File) {
            require(file.canonicalFile==file.absoluteFile) {"Private sync directory redirected"}
            val expected=stat(file)
            require(expected.directory && !expected.symbolic && expected.uid==uid &&
                expected.mode.and(4095) in setOf(448,320)) {"Private sync directory required"}
            // O_DIRECTORY is hidden from the public Android SDK. Open without following
            // the final path and immediately authenticate the descriptor before fsync.
            val fd=Os.open(file.absolutePath,OsConstants.O_RDONLY or OsConstants.O_NOFOLLOW,0)
            try {
                val opened=convert(Os.fstat(fd))
                require(opened.directory && !opened.symbolic && opened.uid==uid &&
                    opened.mode.and(4095)==expected.mode.and(4095) &&
                    opened.device==expected.device && opened.inode==expected.inode) {
                    "Opened sync directory differs from private path"
                }
                Os.fsync(fd)
            }finally{Os.close(fd)}
        }
    }
}

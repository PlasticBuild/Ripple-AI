package com.plasticbuild.ripple

import java.io.File

/** Only Context-owned ancestors use this policy. Our generated directories retain exact private modes. */
internal object LocusContextRoots {
    data class Roots(val data:File,val noBackup:File)
    fun resolve(data:File,noBackup:File,uid:Int,primaryGid:Int,stat:(File)->LocusPrivateStat):Roots {
        require(uid>=10000 && primaryGid>=0 && data.isAbsolute && noBackup.isAbsolute)
        val actualData=data.canonicalFile;val actualNoBackup=noBackup.canonicalFile
        require(actualNoBackup!=actualData && actualNoBackup.toPath().startsWith(actualData.toPath())) {
            "Context noBackup root escaped app data"
        }
        for((named,canonical) in listOf(data to actualData,noBackup to actualNoBackup)) {
            val before=stat(named);val resolved=stat(canonical)
            require(before==resolved) {"Context ancestor changed during canonical validation"}
            require(before.directory && !before.symbolic && before.uid==uid) {"Owned Context directory required"}
            val mode=before.mode.and(4095)
            require(mode.and(3584)==0 && mode.and(320)==320 && mode.and(2)==0) {
                "Unsafe Context ancestor permissions"
            }
            // AOSP ContextImpl creates no_backup with0771. Its sole writable-group exception
            // is the real current process primary GID, queried by Os.getgid(), never guessed.
            require(mode.and(16)==0 || (mode==505 && before.gid==primaryGid)) {
                "Context ancestor has a foreign or unsupported writable group"
            }
        }
        return Roots(actualData,actualNoBackup)
    }
}

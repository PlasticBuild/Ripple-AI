package com.plasticbuild.ripple

import android.util.AtomicFile
import org.robolectric.annotation.Implementation
import org.robolectric.annotation.Implements
import java.io.File
import java.nio.file.Files
import java.nio.file.StandardCopyOption

/** Match Android's POSIX rename replacement semantics on the Windows test host. */
@Implements(AtomicFile::class)
class HostAtomicFile {
    companion object {
        @JvmStatic @Implementation
        fun rename(source: File, target: File) {
            Files.move(source.toPath(), target.toPath(), StandardCopyOption.REPLACE_EXISTING)
        }
    }
}

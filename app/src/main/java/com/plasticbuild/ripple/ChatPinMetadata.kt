package com.plasticbuild.ripple

import android.util.AtomicFile
import java.io.File
import java.io.IOException

/** A pin belongs to the saved chat, independently of its changing/compressed manifest. */
internal object ChatPinMetadata {
    private const val FILE_NAME = "pinned"

    // A backup also protects a pin if the process stopped during its atomic replacement.
    // Keeping an unreadable marker is safer than silently expiring a pinned conversation.
    fun pinned(folder: File): Boolean {
        val file = File(folder, FILE_NAME)
        return file.isFile || File(file.path + ".bak").isFile
    }

    fun setPinned(folder: File, value: Boolean) {
        val file = File(folder, FILE_NAME)
        val atomic = AtomicFile(file)
        if (!value) {
            atomic.delete()
            if (pinned(folder)) throw IOException("This conversation couldn't be unpinned. Try again.")
            return
        }
        if (pinned(folder)) return
        val out = atomic.startWrite()
        try {
            out.write(folder.name.toByteArray(Charsets.UTF_8))
            atomic.finishWrite(out)
        } catch (failure: Throwable) { atomic.failWrite(out); throw failure }
    }
}

package com.plasticbuild.ripple

import android.app.Application
import android.content.Context
import androidx.annotation.Keep
import java.security.MessageDigest
import java.util.zip.ZipFile

/** Loading is explicit and legal ONLY inside the dedicated private model-preparation process. */
@Keep
internal object OrcaQ5Native {
    private var loaded = false
    @Synchronized fun load(context: Context, current: () -> Unit) {
        check(Application.getProcessName() == context.packageName + ":modelprep")
        check(DirectHexagonAvailability.available())
        if (loaded) return
        val name = "lib/arm64-v8a/libripple_gguf_expand.so"
        ZipFile(context.applicationInfo.sourceDir).use { apk ->
            check(apk.entries().asSequence().count { it.name == name } == 1)
            val entry = checkNotNull(apk.getEntry(name)); check(entry.size == 1_339_648L)
            val digest = MessageDigest.getInstance("SHA-256"); var bytes = 0L
            apk.getInputStream(entry).use { input ->
                val buffer = ByteArray(64 * 1024)
                while (true) {
                    current(); val n = input.read(buffer); if (n < 0) break
                    bytes += n; check(bytes <= entry.size); digest.update(buffer, 0, n)
                }
                buffer.fill(0)
            }
            check(bytes == entry.size && digest.digest().joinToString("") { "%02x".format(it.toInt() and 255) } ==
                "5276be1dec1324a899c1c14725bf0ea872a1897100e00185c00c93310da9164c")
        }
        current(); System.loadLibrary("ripple_gguf_expand"); loaded = true
    }
    external fun convert(id: Long, sourceFd: Int, targetFd: Int, sourceBytes: Long, targetBytes: Long, timeoutMs: Long): ByteArray
    external fun cancel(id: Long): Boolean
}

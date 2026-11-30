package com.plasticbuild.ripple

import android.content.Context
import android.util.AtomicFile
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import java.io.File
import java.io.InputStream
import java.security.MessageDigest

/** Pinned public derived metadata, copied locally only when Rocket is loaded. */
internal object RocketTokenizerAssets {
    const val ASSET = "rust-inference/optional-text/rocket/tokenizer.json"
    const val SHA256 = "89b3acb9dad55b2b647ad874bf09caa30ce15639cb7f9326f49788100bff66cb"
    const val BYTES = 1_363_063L
    private val lock = Any()

    suspend fun prepare(context: Context): File {
        val root = context.applicationContext.noBackupFilesDir.canonicalFile
        val directory = File(root, "rust-inference/optional-text/rocket/$SHA256")
        return prepare(directory) { context.applicationContext.assets.open(ASSET) }
    }

    internal suspend fun prepare(directory: File, openAsset: () -> InputStream): File {
        val owner = currentCoroutineContext()
        owner.ensureActive()
        return synchronized(lock) {
            owner.ensureActive()
            require(directory.isAbsolute && directory.canonicalFile == directory.absoluteFile) {
                "Rocket metadata must use its canonical app-owned directory."
            }
            check(directory.isDirectory || directory.mkdirs()) { "Could not prepare Rocket metadata." }
            check(directory.canonicalFile == directory.absoluteFile)
            val file = File(directory, "tokenizer.json")
            for (name in listOf("tokenizer.json", "tokenizer.json.new", "tokenizer.json.bak")) {
                val owned = File(directory, name)
                require(owned.canonicalFile == owned.absoluteFile && (!owned.exists() || owned.isFile)) {
                    "Rocket metadata must use regular owned files."
                }
            }
            fun valid(): Boolean {
                if (!file.isFile || file.length() != BYTES) return false
                val digest = MessageDigest.getInstance("SHA-256")
                var total = 0L
                file.inputStream().use { input ->
                    val buffer = ByteArray(32 * 1024)
                    while (true) {
                        owner.ensureActive()
                        val count = input.read(buffer)
                        if (count < 0) break
                        total += count
                        if (total > BYTES) return false
                        digest.update(buffer, 0, count)
                    }
                }
                return total == BYTES && hex(digest.digest()) == SHA256
            }
            if (!valid()) {
                val atomic = AtomicFile(file)
                val output = atomic.startWrite()
                try {
                    val digest = MessageDigest.getInstance("SHA-256")
                    var total = 0L
                    openAsset().use { input ->
                        val buffer = ByteArray(32 * 1024)
                        while (true) {
                            owner.ensureActive()
                            val count = input.read(buffer)
                            if (count < 0) break
                            total += count
                            check(total <= BYTES) { "Rocket metadata exceeded its pinned size." }
                            digest.update(buffer, 0, count)
                            output.write(buffer, 0, count)
                        }
                    }
                    owner.ensureActive()
                    check(total == BYTES && hex(digest.digest()) == SHA256) {
                        "Rocket metadata failed verification. Reinstall this build."
                    }
                    atomic.finishWrite(output)
                } catch (failure: Throwable) {
                    atomic.failWrite(output)
                    throw failure
                }
            }
            owner.ensureActive()
            directory
        }
    }

    private fun hex(bytes: ByteArray) = bytes.joinToString("") { "%02x".format(it.toInt() and 255) }
}

package com.plasticbuild.ripple

import android.content.Context
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import java.io.File
import java.io.InputStream
import java.security.MessageDigest
import java.util.UUID

/** Small public metadata only. Reading settings never creates files or starts a download. */
internal object PinnedTextModelMetadata {
    internal data class Entry(val name: String, val bytes: Long, val sha256: String)
    internal data class Bundle(val id: String, val weightSha256: String, val sha256: String, val files: List<Entry>)
    private val lock = Any()
    internal val bundles = listOf(
        Bundle("text_gemma4_e2b_q4", "923c4c86177d2ee173a7f5b4fa3d0ac65f5962ab15e6d6a5bc250aec4fd7bf7e", "ba655dee641e30f10c4c5d4b8f716a367f1fdf226e2ce291ecf7e183f9dcfd3a", listOf(
            Entry("LICENSE-APACHE.txt", 11357L, "c71d239df91726fc519c6eb72d318ec65820627232b2f796219e87dcf35d0ab4"),
            Entry("MODEL-README.md", 27955L, "3e0608a6be80e3eb040a5aa6c76707809503deb85be6360184a118fb6156526c"),
            Entry("chat_template.jinja", 18569L, "0a2c8073c878ab1da004bee933a998606537bbb62016310352c7285c3f01c5b5"),
            Entry("config.json", 4954L, "1b28f3d2c3100f6c594754b81107428bd7b822a7f48272ca681dae9d2ec38330"),
            Entry("provenance.json", 1201L, "7249744f90d0a918cd1bfe7356c46a2dc6baaf0b7afd32fd2e23f87976de5507"),
            Entry("tokenizer-binding.json", 1061L, "0eafc53cba9319310ab37a56fd151577535357d964c42054d28471e54b772124"),
        )),
        Bundle("text_gemma4_e4b_q5", "1c57b87a06a7c0fd1b9fa8f5d5e505b720c15099648e0dcdc78acd857f72a7cc", "b024b702d814786cc15bc383460fa1e6f15e1e69a89c6aaeee7adf4ee915e6db", listOf(
            Entry("LICENSE-APACHE.txt", 11357L, "c71d239df91726fc519c6eb72d318ec65820627232b2f796219e87dcf35d0ab4"),
            Entry("MODEL-README.md", 27956L, "b21e4f69614ccd77baa2f3797d05311040dee07b989cb9f0d25111aa4b605b2c"),
            Entry("chat_template.jinja", 18569L, "0a2c8073c878ab1da004bee933a998606537bbb62016310352c7285c3f01c5b5"),
            Entry("config.json", 5145L, "33b10c02df3c2e8536cf323d29d53262aaa2f4d11dbe19bc729373fbe90295d4"),
            Entry("provenance.json", 1201L, "24c1243ea6c8058b2823582e8cbb05beec8e52ef7766dffd14d27a941c246905"),
            Entry("tokenizer-binding.json", 1061L, "dd530467d5eeb6c4d8ee39009c7ad77c09dddda9f700d390a96489ce0400ee96"),
        )),
        Bundle("text_minicpm3_4b_q4", "64913247e927414ecf47fd3e9ea8e3f0c9acae293f583dfa7e24b8872e20fa4c", "2e30f860ad892c796d476bb43b9a3764e65a725223d1d5c6af505d8b0a27f0dc", listOf(
            Entry("CODE-LICENSE.txt", 11335L, "202d02b14796563546e1a1d1e761410fa9e399bf7e1b85d8b43c972658341202"),
            Entry("MODEL-LICENSE.md", 5655L, "8603ca877636626b927fbed6fef315f854f6fc78588c1ad282d57bd465fd37df"),
            Entry("MODEL-README.md", 8675L, "d7faca2192643f3adbf0268f7e0a29725890965c47ade5cf8c4a6e41901f6d08"),
            Entry("chat_template.jinja", 196L, "153280e3ff55d19da1398bdb3914ee2a51b80429bfaedde11d7d216c39db80f3"),
            Entry("config.json", 1929L, "cf1d08cb7c1815c676e685bd6ce94eb8b85a57d53871e6e159ee8c650717d98a"),
            Entry("provenance.json", 1741L, "db937f89aebd483050d546356e72b444b1cb395ac8e027ca7d74a7c58ccb68b0"),
            Entry("tokenizer-binding.json", 1015L, "c66171e95ff1558a0a74c4714edca1cd6a8ff1127b75955d66f86d47fa411742"),
        )),
    )
    fun supports(profileId: String) = bundles.any { it.id == profileId }

    suspend fun prepare(context: Context, profileId: String): File {
        val app = context.applicationContext
        val bundle = bundles.single { it.id == profileId }
        val root = app.noBackupFilesDir.canonicalFile
        val directory = File(root, "rust-inference/optional-text-pinned/${bundle.id}/${bundle.sha256}")
        return prepare(directory, bundle) { name ->
            app.assets.open("rust-inference/optional-text-pinned/${bundle.id}/$name")
        }
    }

    /** Same-parent directory publication prevents observing a partially prepared bundle. */
    internal suspend fun prepare(directory: File, bundle: Bundle, openAsset: (String) -> InputStream): File {
        val owner = currentCoroutineContext()
        owner.ensureActive()
        return synchronized(lock) {
            owner.ensureActive()
            require(bundle.id.matches(Regex("[a-z0-9_]+")) && bundle.files.size in 1..12)
            require(bundle.files.map { it.name }.toSet().size == bundle.files.size)
            require(bundle.weightSha256.matches(Regex("[a-f0-9]{64}")))
            require(bundle.files.all { it.name.matches(Regex("[A-Za-z0-9_.-]+")) && it.bytes in 1L..128L * 1024 &&
                it.sha256.matches(Regex("[a-f0-9]{64}")) })
            val manifest = (listOf(bundle.id, bundle.weightSha256) + bundle.files.map {
                "${it.name}:${it.bytes}:${it.sha256}"
            }).joinToString("\n", postfix = "\n")
            require(sha(manifest.toByteArray(Charsets.UTF_8)) == bundle.sha256)
            require(directory.isAbsolute && directory.canonicalFile == directory.absoluteFile) {
                "Text metadata must remain in its canonical app-owned directory."
            }
            fun verify(target: File) {
                check(target.isDirectory && target.canonicalFile == target.absoluteFile)
                check(target.list()?.toSet() == bundle.files.map { it.name }.toSet()) {
                    "Text metadata inventory does not match this build."
                }
                bundle.files.forEach { entry ->
                    owner.ensureActive()
                    val file = File(target, entry.name)
                    check(file.canonicalFile == file.absoluteFile && file.isFile && file.length() == entry.bytes)
                    val digest = MessageDigest.getInstance("SHA-256")
                    var total = 0L
                    file.inputStream().use { input ->
                        val buffer = ByteArray(8192)
                        while (true) {
                            owner.ensureActive()
                            val count = input.read(buffer)
                            if (count < 0) break
                            total += count
                            check(total <= entry.bytes)
                            digest.update(buffer, 0, count)
                        }
                    }
                    check(total == entry.bytes && hex(digest.digest()) == entry.sha256) {
                        "Text metadata failed verification. Reinstall this build."
                    }
                }
            }
            if (directory.exists()) {
                verify(directory) // A corrupt published bundle is refused, never silently replaced.
                owner.ensureActive()
                return@synchronized directory
            }
            val parent = requireNotNull(directory.parentFile)
            check(parent.isDirectory || parent.mkdirs())
            check(parent.canonicalFile == parent.absoluteFile)
            val temporary = File(parent, ".pending-${UUID.randomUUID()}")
            check(temporary.mkdir() && temporary.canonicalFile == temporary.absoluteFile)
            try {
                bundle.files.forEach { entry ->
                    owner.ensureActive()
                    val outputFile = File(temporary, entry.name)
                    val digest = MessageDigest.getInstance("SHA-256")
                    var total = 0L
                    outputFile.outputStream().use { output ->
                        openAsset(entry.name).use { input ->
                            val buffer = ByteArray(8192)
                            while (true) {
                                owner.ensureActive()
                                val count = input.read(buffer)
                                if (count < 0) break
                                total += count
                                check(total <= entry.bytes) { "Text metadata exceeded its pinned size." }
                                digest.update(buffer, 0, count)
                                output.write(buffer, 0, count)
                            }
                        }
                        owner.ensureActive()
                        check(total == entry.bytes && hex(digest.digest()) == entry.sha256) {
                            "Text metadata failed verification. Reinstall this build."
                        }
                        output.fd.sync()
                    }
                }
                verify(temporary)
                owner.ensureActive()
                check(!directory.exists() && temporary.renameTo(directory)) { "Could not publish text metadata." }
                verify(directory)
                owner.ensureActive()
                directory
            } finally {
                // Only files this call could create; no recursive or foreign-path deletion.
                if (temporary.isDirectory && temporary.canonicalFile == temporary.absoluteFile) {
                    bundle.files.forEach { entry ->
                        val file = File(temporary, entry.name)
                        if (file.isFile && file.canonicalFile == file.absoluteFile) file.delete()
                    }
                    if (temporary.list()?.isEmpty() == true) temporary.delete()
                }
            }
        }
    }

    private fun sha(bytes: ByteArray) = hex(MessageDigest.getInstance("SHA-256").digest(bytes))
    private fun hex(bytes: ByteArray) = bytes.joinToString("") { "%02x".format(it.toInt() and 255) }
}

package com.plasticbuild.ripple

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import java.io.ByteArrayInputStream
import java.io.File
import java.io.IOException
import java.io.InputStream
import java.net.HttpURLConnection
import java.net.URL
import java.security.MessageDigest

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], shadows = [HostAtomicFile::class])
class LocalModelManagerTest {
    @get:Rule val temporary = TemporaryFolder()
    private val model = "A tiny model used only for storage tests".toByteArray()
    private val projector = "A tiny visual projector".toByteArray()
    private fun spec(name: String, bytes: ByteArray) = LocalModelFile(name, bytes.size.toLong(),
        MessageDigest.getInstance("SHA-256").digest(bytes).joinToString("") { "%02x".format(it) }, "https://example.invalid/$name")

    private class Reply(url: URL, private val data: ByteArray, private val code: Int = 200,
                        private val headers: Map<String, String> = emptyMap(), private val body: InputStream? = null) : HttpURLConnection(url) {
        var disconnected = false
        override fun connect() { }
        override fun disconnect() { disconnected = true }
        override fun usingProxy() = false
        override fun getResponseCode() = code
        override fun getContentLengthLong() = data.size.toLong()
        override fun getHeaderField(name: String?) = headers[name]
        override fun getInputStream(): InputStream = body ?: ByteArrayInputStream(data)
    }

    @Test fun verifiesBothFilesBeforePublishingInstallationAndNeverRedownloadsReadyData() = runBlocking {
        val dir = temporary.newFolder()
        val specs = listOf(spec("model.gguf", model), spec("projector.gguf", projector))
        val requests = mutableListOf<Reply>()
        val states = mutableListOf<LocalModelPhase>()
        val store = LocalModelStorage(dir, specs, "pinned", 0L) { url ->
            Reply(url, if (url.path.endsWith("model.gguf")) model else projector).also { requests += it }
        }
        assertFalse(store.installed())
        store.install { state, _ -> states += state }
        assertTrue(store.installed())
        assertArrayEquals(model, File(dir, "model.gguf").readBytes())
        assertArrayEquals(projector, File(dir, "projector.gguf").readBytes())
        assertEquals(model.size + projector.size.toLong(), store.downloaded())
        assertTrue(states.contains(LocalModelPhase.DOWNLOADING))
        assertTrue(states.contains(LocalModelPhase.VERIFYING))
        assertTrue(requests.all { it.disconnected })
        store.install()
        assertEquals(2, requests.size)
    }

    @Test fun resumesExistingPartialWithAValidatedRange() = runBlocking {
        val dir = temporary.newFolder()
        File(dir, "model.gguf.part").writeBytes(model.copyOfRange(0, 9))
        lateinit var reply: Reply
        val store = LocalModelStorage(dir, listOf(spec("model.gguf", model)), "pinned", 0L) { url ->
            Reply(url, model.copyOfRange(9, model.size), 206,
                mapOf("Content-Range" to "bytes 9-${model.size - 1}/${model.size}")).also { reply = it }
        }
        store.install()
        assertEquals("bytes=9-", reply.getRequestProperty("Range"))
        assertTrue(store.installed())
        assertArrayEquals(model, File(dir, "model.gguf").readBytes())
    }

    @Test fun serverIgnoringRangeReplacesRatherThanAppendingTheFullFile() = runBlocking {
        val dir = temporary.newFolder()
        File(dir, "model.gguf.part").writeBytes(model.copyOfRange(0, 9))
        val store = LocalModelStorage(dir, listOf(spec("model.gguf", model)), "pinned", 0L) { Reply(it, model) }
        store.install()
        assertTrue(store.installed())
        assertArrayEquals(model, File(dir, "model.gguf").readBytes())
    }

    @Test fun wrongRangeLeavesTheExistingPartialIntact() = runBlocking {
        val dir = temporary.newFolder()
        val original = model.copyOfRange(0, 9)
        File(dir, "model.gguf.part").writeBytes(original)
        val store = LocalModelStorage(dir, listOf(spec("model.gguf", model)), "pinned", 0L) {
            Reply(it, model.copyOfRange(9, model.size), 206,
                mapOf("Content-Range" to "bytes 0-${model.size - 1}/${model.size}"))
        }
        try { store.install(); fail("An incorrect resume offset must fail") } catch (_: IOException) { }
        assertFalse(store.installed())
        assertArrayEquals(original, File(dir, "model.gguf.part").readBytes())
    }

    @Test fun checksumFailureNeverPublishesOrKeepsBadPartialData() = runBlocking {
        val dir = temporary.newFolder()
        val bad = model.clone().also { it[0] = (it[0].toInt() xor 1).toByte() }
        val store = LocalModelStorage(dir, listOf(spec("model.gguf", model)), "pinned", 0L) { Reply(it, bad) }
        try { store.install(); fail("Changed content must fail SHA-256 verification") } catch (_: IOException) { }
        assertFalse(store.installed())
        assertFalse(File(dir, "model.gguf").exists())
        assertFalse(File(dir, "model.gguf.part").exists())
    }

    @Test fun failedSecondFileCanResumeWithoutDownloadingVerifiedFirstFileAgain() = runBlocking {
        val dir = temporary.newFolder()
        val specs = listOf(spec("model.gguf", model), spec("projector.gguf", projector))
        val requests = mutableListOf<String>()
        var firstTry = true
        val store = LocalModelStorage(dir, specs, "pinned", 0L) { url ->
            requests += url.path
            if (url.path.endsWith("projector.gguf") && firstTry) Reply(url, byteArrayOf(), 503)
            else Reply(url, if (url.path.endsWith("model.gguf")) model else projector)
        }
        try { store.install(); fail("Failed projector must leave installation unavailable") } catch (_: IOException) { }
        assertFalse(store.installed())
        assertTrue(File(dir, "model.gguf").isFile)
        firstTry = false
        store.install()
        assertTrue(store.installed())
        assertEquals(1, requests.count { it.endsWith("model.gguf") })
    }

    @Test fun cancelledDownloadKeepsPartialBytesWithoutPublishingAndCanResume() = runBlocking {
        val dir = temporary.newFolder()
        val chunked = object : ByteArrayInputStream(model) {
            override fun read(buffer: ByteArray, offset: Int, length: Int): Int = super.read(buffer, offset, minOf(8, length))
        }
        var attempt = 0
        val store = LocalModelStorage(dir, listOf(spec("model.gguf", model)), "pinned", 0L) { url ->
            attempt++
            if (attempt == 1) Reply(url, model, body = chunked)
            else Reply(url, model.copyOfRange(8, model.size), 206,
                mapOf("Content-Range" to "bytes 8-${model.size - 1}/${model.size}"))
        }
        try { store.install { phase, _ -> if (phase == LocalModelPhase.DOWNLOADING) throw CancellationException("test pause") }
            fail("Cancellation must propagate") } catch (_: CancellationException) { }
        assertFalse(store.installed())
        assertEquals(8L, File(dir, "model.gguf.part").length())
        store.install()
        assertTrue(store.installed())
    }

    @Test fun rejectsInsecureRedirectAndChecksSpaceBeforeNetworking() = runBlocking {
        val dir = temporary.newFolder()
        var calls = 0
        val specs = listOf(spec("model.gguf", model))
        val insecure = LocalModelStorage(dir, specs, "pinned", 0L) {
            calls++; Reply(it, byteArrayOf(), 302, mapOf("Location" to "http://example.invalid/model.gguf"))
        }
        try { insecure.install(); fail("HTTPS downgrade must fail") } catch (_: IOException) { }
        assertEquals(1, calls)
        val full = LocalModelStorage(dir, specs, "pinned", Long.MAX_VALUE / 2) { calls++; Reply(it, model) }
        try { full.install(); fail("Insufficient storage must fail") } catch (_: IOException) { }
        assertEquals(1, calls)
    }

    @Test fun deleteOnlyRemovesKnownModelFilesAndOldRevisionIsNotAccepted() = runBlocking {
        val dir = temporary.newFolder()
        val specs = listOf(spec("model.gguf", model))
        val store = LocalModelStorage(dir, specs, "pinned", 0L) { Reply(it, model) }
        store.install()
        assertFalse(LocalModelStorage(dir, specs, "different", 0L).installed())
        File(dir, "unrelated.txt").writeText("keep")
        store.delete()
        assertFalse(store.installed())
        assertFalse(File(dir, "model.gguf").exists())
        assertEquals("keep", File(dir, "unrelated.txt").readText())
    }

    @Test fun providerPreferenceDoesNotSilentlyFallbackWhenModelIsMissing() {
        val app = RuntimeEnvironment.getApplication()
        LocalAiPreferences.setProvider(app, ChatProvider.LUMO)
        assertEquals("lumo", LocalAiPreferences.selectedProvider(app))
        LocalAiPreferences.setSelectedProvider(app, "local")
        assertEquals(ChatProvider.LOCAL, LocalAiPreferences.provider(app))
        assertNull(LocalModelManager.installedModel(app))
        assertEquals("local", LocalAiPreferences.selectedProvider(app))
        LocalAiPreferences.setSelectedProvider(app, "custom_removed")
        assertEquals("custom_removed", LocalAiPreferences.provider(app).key)
        assertNotEquals(ChatProvider.LUMO, LocalAiPreferences.provider(app))
        assertThrows(IllegalArgumentException::class.java) { LocalAiPreferences.setSelectedProvider(app, "../invalid") }
        LocalAiPreferences.setProvider(app, ChatProvider.LUMO)
    }

    @Test fun deletingBeforeFirstInferenceDoesNotRequireLoadingNativeCode() = runBlocking {
        val app = RuntimeEnvironment.getApplication()
        LocalModelManager.delete(app).join()
        assertNull(LocalModelManager.installedModel(app))
        assertEquals(LocalModelPhase.IDLE, LocalModelManager.status.value.phase)
    }

    @Test fun separateProfilesResumeAndDeleteWithoutAffectingOtherInstalledPack() = runBlocking {
        val parent = temporary.newFolder()
        val fastDir = File(parent, "fast").apply { mkdirs() }
        val qualityDir = File(parent, "quality")
        val specs = listOf(spec("model.gguf", model))
        val quality = LocalModelStorage(qualityDir, specs, "quality-revision", 0L) { Reply(it, model) }
        quality.install()
        File(fastDir, "model.gguf.part").writeBytes(model.copyOfRange(0, 9))
        var offset: String? = null
        val fast = LocalModelStorage(fastDir, specs, "fast-revision", 0L) { url ->
            object : HttpURLConnection(url) {
                override fun connect() = Unit
                override fun disconnect() = Unit
                override fun usingProxy() = false
                override fun getResponseCode(): Int { offset = getRequestProperty("Range"); return 206 }
                override fun getContentLengthLong() = (model.size - 9).toLong()
                override fun getHeaderField(name: String?) = if (name == "Content-Range") "bytes 9-${model.size-1}/${model.size}" else null
                override fun getInputStream() = ByteArrayInputStream(model.copyOfRange(9, model.size))
            }
        }
        fast.install()
        assertEquals("bytes=9-", offset)
        assertTrue(quality.installed())
        assertTrue(fast.installed())
        fast.delete()
        assertFalse(fast.installed())
        assertTrue(quality.installed())
        assertArrayEquals(model, File(qualityDir, "model.gguf").readBytes())
    }

    @Test fun discardingIncompletePackRemovesVerifiedFirstFileAndPartialWithoutTouchingOtherFiles() {
        val dir = temporary.newFolder()
        val specs = listOf(spec("model.gguf", model), spec("projector.gguf", projector))
        val storage = LocalModelStorage(dir, specs, "pinned", 0L)
        File(dir, "model.gguf").writeBytes(model)
        File(dir, "projector.gguf.part").writeBytes(projector.copyOf(7))
        File(dir, "installed.txt.new").writeText("interrupted marker")
        val unrelated = File(dir, "keep.txt").apply { writeText("keep") }
        assertFalse(storage.installed())
        assertTrue(storage.downloaded() > 0)
        LocalModelStorageRecovery.requirePartialDiscard(installed = storage.installed(), working = false)
        storage.delete()
        assertFalse(storage.installed())
        assertEquals(0L, storage.downloaded())
        assertEquals(listOf(unrelated.name), dir.list()!!.toList())
        assertEquals("keep", unrelated.readText())
    }
}

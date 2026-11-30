package com.plasticbuild.ripple

import java.io.ByteArrayInputStream
import java.io.File
import java.net.HttpURLConnection
import java.net.URL
import java.security.MessageDigest
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], shadows = [HostAtomicFile::class])
class LocalModelDownloadStorageTest {
    @get:Rule val temporary = TemporaryFolder()
    private class Reply(url: URL, private val bytes: ByteArray, private val code: Int) : HttpURLConnection(url) {
        override fun connect() = Unit
        override fun disconnect() = Unit
        override fun usingProxy() = false
        override fun getResponseCode() = code
        override fun getContentLengthLong() = bytes.size.toLong()
        override fun getInputStream() = ByteArrayInputStream(bytes)
    }
    @Test fun queueResumesRealVerifiedStorageWithoutRedownloadingCompletedFiles() = runBlocking {
        val calls = mutableListOf<String>(); var failProjector = true
        val folders = mutableMapOf<String, File>()
        val targets = listOf("fast", "balanced", "quality").map { id ->
            val data = listOf("$id model".toByteArray(), "$id projector".toByteArray())
            val specs = listOf("model.gguf", "projector.gguf").mapIndexed { index, name ->
                LocalModelFile(name, data[index].size.toLong(),
                    MessageDigest.getInstance("SHA-256").digest(data[index]).joinToString("") { "%02x".format(it) },
                    "https://example.invalid/$id/$name")
            }
            val folder = temporary.newFolder(id).also { folders[id] = it }
            val store = LocalModelStorage(folder, specs, "test-$id", 0L) { url ->
                calls += url.path
                val index = if (url.path.endsWith("projector.gguf")) 1 else 0
                Reply(url, data[index], if (failProjector && id == "balanced" && index == 1) 503 else 200)
            }
            LocalModelDownloadTarget(id, specs.sumOf { it.size }, store::installed, store::downloaded) { progress ->
                store.install(progress = progress)
            }
        }
        val controller = LocalModelDownloadController()
        controller.start(this, LocalModelDownloadPlan()) { LocalModelDownloadRunner.run(targets, it) }.join()
        assertEquals(LocalModelDownloadPhase.ERROR, controller.state.value.phase)
        assertTrue(targets[0].installed()); assertFalse(targets[1].installed()); assertFalse(targets[2].installed())
        assertTrue(File(folders.getValue("balanced"), "model.gguf").isFile)
        failProjector = false
        controller.start(this, LocalModelDownloadPlan()) { LocalModelDownloadRunner.run(targets, it) }.join()
        assertTrue(targets.all { it.installed() })
        assertEquals(1, calls.count { it == "/fast/model.gguf" })
        assertEquals(1, calls.count { it == "/fast/projector.gguf" })
        assertEquals(1, calls.count { it == "/balanced/model.gguf" })
        assertEquals(2, calls.count { it == "/balanced/projector.gguf" })
        assertEquals(LocalModelDownloadPhase.COMPLETE, controller.state.value.phase)
    }

    @Test fun inspectingMissingPacksDoesNotChangeSelectedPackOrStartAQueue() {
        val context = RuntimeEnvironment.getApplication()
        val prefs = context.getSharedPreferences("circle_custom", 0)
        val old = prefs.getString("local_ai_model_profile", null)
        try {
            prefs.edit().putString("local_ai_model_profile", "balanced").commit()
            val before = LocalModelManager.downloadPlan.value
            LocalModelManager.missingProfiles(context)
            assertEquals("balanced", prefs.getString("local_ai_model_profile", null))
            assertEquals(before, LocalModelManager.downloadPlan.value)
        } finally {
            prefs.edit().apply { if (old == null) remove("local_ai_model_profile") else putString("local_ai_model_profile", old) }.commit()
        }
    }
}

package com.plasticbuild.ripple

import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.IOException
import java.security.MessageDigest
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream
import kotlinx.coroutines.Job
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], manifest = Config.NONE)
class DocumentToolPackTest {
    @get:Rule val temporary = TemporaryFolder()
    private fun sha(bytes: ByteArray) = MessageDigest.getInstance("SHA-256").digest(bytes).joinToString("") { "%02x".format(it.toInt() and 255) }
    private fun zip(files: Map<String, ByteArray>): ByteArray = ByteArrayOutputStream().also { output ->
        ZipOutputStream(output).use { archive -> files.toSortedMap().forEach { (path, data) ->
            archive.putNextEntry(ZipEntry(path)); archive.write(data); archive.closeEntry()
        } }
    }.toByteArray()
    private val files get() = mapOf("offline-pdf/index.html" to "private offline tools".toByteArray(),
        "offline-pdf/module.wasm" to byteArrayOf(0, 97, 115, 109))
    private fun manifest(data: ByteArray, entries: Map<String, ByteArray> = files): JSONObject = JSONObject()
        .put("schema", 1).put("zipBytes", data.size).put("zipSha256", sha(data)).put("entries", JSONArray().apply {
            entries.toSortedMap().forEach { (path, bytes) -> put(JSONObject().put("path", path).put("bytes", bytes.size).put("sha256", sha(bytes))) }
        })
    private fun store(root: File, spec: DocumentToolPackSpec, busy: () -> Boolean = { false }, free: Long = Long.MAX_VALUE) =
        DocumentToolPackStore(root, spec, busy, { free })

    @Test fun aVerifiedCompressedPackOpensWithoutExtractingAndRemovalFreesItsBytes() = runBlocking {
        val root = temporary.newFolder()
        val data = zip(files)
        val store = store(root, DocumentToolPackSpec.parse(manifest(data)))
        assertFalse(store.installed())
        store.install({ ByteArrayInputStream(data) })
        assertTrue(store.installed())
        assertEquals(data.size.toLong(), File(root, "pack.zip").length())
        assertEquals("private offline tools", store.open("offline-pdf/index.html").use { it.readBytes().decodeToString() })
        assertEquals(setOf("pack.zip", "pack.lock", "installed.txt"), root.list()!!.toSet())
        assertFalse(File(root, "offline-pdf").exists())
        store.remove()
        assertFalse(store.installed())
        assertEquals(0L, store.storedBytes())
    }

    @Test fun wrongArchiveNeverReplacesAPreviousVerifiedPackOrLeavesAPartial() = runBlocking {
        val root = temporary.newFolder()
        val data = zip(files)
        val store = store(root, DocumentToolPackSpec.parse(manifest(data)))
        store.install({ ByteArrayInputStream(data) })
        val corrupt = data.clone().also { it[it.size / 2] = (it[it.size / 2].toInt() xor 1).toByte() }
        assertThrows(IOException::class.java) { runBlocking { store.install({ ByteArrayInputStream(corrupt) }) } }
        assertTrue(File(root, "pack.zip").readBytes().contentEquals(data))
        assertTrue(store.installed())
        assertFalse(File(root, "import.partial").exists())
    }

    @Test fun exactArchiveInventoryRejectsExtraAndMissingEntriesEvenWithATrustedOuterHash() = runBlocking {
        for (entries in listOf(files + ("offline-pdf/extra.js" to byteArrayOf(1)), files - "offline-pdf/module.wasm")) {
            val data = zip(entries)
            val root = temporary.newFolder()
            val store = store(root, DocumentToolPackSpec.parse(manifest(data, files)))
            assertThrows(IOException::class.java) { runBlocking { store.install({ ByteArrayInputStream(data) }) } }
            assertFalse(store.installed())
            assertEquals(0L, store.storedBytes())
        }
    }

    @Test fun openStreamsAndWholeWorkspaceLeasesBlockRemovalUntilEveryOwnerCloses() = runBlocking {
        val root = temporary.newFolder()
        val data = zip(files)
        val spec = DocumentToolPackSpec.parse(manifest(data))
        val first = store(root, spec)
        val second = store(root, spec)
        first.install({ ByteArrayInputStream(data) })
        val workspace = first.lease()
        val reader = second.open("offline-pdf/module.wasm")
        assertThrows(IOException::class.java) { second.remove() }
        workspace.close(); workspace.close()
        assertThrows(IOException::class.java) { first.remove() }
        assertEquals(0, reader.read())
        reader.close(); reader.close()
        second.remove()
        assertFalse(first.installed())
    }

    @Test fun replacementIsRefusedWhileWorkspaceIsActiveAndPreservesItsBytes() = runBlocking {
        val root = temporary.newFolder()
        val data = zip(files)
        val store = store(root, DocumentToolPackSpec.parse(manifest(data)))
        store.install({ ByteArrayInputStream(data) })
        store.lease().use {
            assertThrows(IOException::class.java) { runBlocking { store.install({ ByteArrayInputStream(data) }) } }
            assertTrue(File(root, "pack.zip").readBytes().contentEquals(data))
        }
    }

    @Test fun activeEngineGuardRejectsMutationWithoutOpeningTheSelectedFile() = runBlocking<Unit> {
        val root = temporary.newFolder()
        val data = zip(files)
        val store = store(root, DocumentToolPackSpec.parse(manifest(data)), busy = { true })
        var opened = false
        assertThrows(IOException::class.java) { runBlocking { store.install({ opened = true; ByteArrayInputStream(data) }) } }
        assertFalse(opened)
        assertThrows(IOException::class.java) { store.remove() }
    }

    @Test fun exactStorageReserveIsCheckedBeforeReadingAndTheBoundaryIsAdmitted() = runBlocking {
        val data = zip(files)
        val spec = DocumentToolPackSpec.parse(manifest(data))
        val required = spec.bytes + DocumentToolPackStore.STORAGE_RESERVE
        var opened = false
        val rejected = store(temporary.newFolder(), spec, free = required - 1)
        assertThrows(IOException::class.java) { runBlocking { rejected.install({ opened = true; ByteArrayInputStream(data) }) } }
        assertFalse(opened)
        val admitted = store(temporary.newFolder(), spec, free = required)
        admitted.install({ ByteArrayInputStream(data) })
        assertTrue(admitted.installed())
    }

    @Test fun cancellationDuringCopyRemovesOnlyThePartialAndKeepsTheOldPack() = runBlocking {
        val root = temporary.newFolder()
        val data = zip(files)
        val store = store(root, DocumentToolPackSpec.parse(manifest(data)))
        store.install({ ByteArrayInputStream(data) })
        val work = launch {
            val request = currentCoroutineContext()[Job]!!
            store.install({ object : ByteArrayInputStream(data) {
                override fun read(buffer: ByteArray, offset: Int, length: Int): Int {
                    val count = super.read(buffer, offset, length)
                    request.cancel()
                    return count
                }
            } })
        }
        work.join()
        assertTrue(work.isCancelled)
        assertTrue(store.installed())
        assertTrue(File(root, "pack.zip").readBytes().contentEquals(data))
        assertFalse(File(root, "import.partial").exists())
    }

    @Test fun prepareInstallsFromTheBundleOnlyWhenNeededAndFailsClosedOnACorruptBundle() = runBlocking {
        val data = zip(files)
        val spec = DocumentToolPackSpec.parse(manifest(data))
        // No bundle: stays uninstalled, nothing read.
        val empty = temporary.newFolder()
        assertFalse(prepareStore(store(empty, spec), null))
        assertFalse(store(empty, spec).installed())
        // Bundle present: installs through the verified pipeline.
        val root = temporary.newFolder()
        var reads = 0
        assertTrue(prepareStore(store(root, spec), { reads++; ByteArrayInputStream(data) }))
        assertTrue(store(root, spec).installed())
        assertEquals(1, reads)
        // Already installed: the bundle is never opened again.
        assertTrue(prepareStore(store(root, spec), { reads++; ByteArrayInputStream(data) }))
        assertEquals(1, reads)
        // Corrupt bundle: fails closed and leaves no partial state.
        val corruptRoot = temporary.newFolder()
        val corrupt = data.clone().also { it[it.size / 2] = (it[it.size / 2].toInt() xor 1).toByte() }
        assertFalse(prepareStore(store(corruptRoot, spec), { ByteArrayInputStream(corrupt) }))
        assertFalse(store(corruptRoot, spec).installed())
        assertEquals(0L, store(corruptRoot, spec).storedBytes())
    }

    @Test fun unsafeUnknownAndThinPathsCannotBeOpenedFromThePack() {
        val data = zip(files)
        val store = store(temporary.newFolder(), DocumentToolPackSpec.parse(manifest(data)))
        for (path in listOf("offline-pdf/../secret", "/offline-pdf/index.html", "offline-pdf/x\\y", "other/index.html",
            "offline-pdf/assistant-pdf-tools.json", "offline-pdf/not-known.html")) {
            assertThrows(IOException::class.java) { store.open(path) }
        }
    }

    @Test fun manifestRejectsTraversalDuplicateUnknownAndOversizedMetadata() {
        val data = zip(files)
        val mutations: List<(JSONObject) -> Unit> = listOf(
            { it.put("schema", 2) }, { it.put("zipBytes", DocumentToolPackSpec.MAX_ZIP_BYTES + 1) },
            { it.put("zipSha256", "bad") }, { it.put("remoteUrl", "https://example.invalid") },
            { it.getJSONArray("entries").getJSONObject(0).put("path", "offline-pdf/../private") },
            { it.getJSONArray("entries").getJSONObject(0).put("bytes", 128L * 1024 * 1024 + 1) },
            { it.getJSONArray("entries").put(it.getJSONArray("entries").getJSONObject(0)) },
            { it.getJSONArray("entries").getJSONObject(0).put("path", "offline-pdf/assistant-pdf-tools.json") },
        )
        for (change in mutations) assertThrows(IllegalArgumentException::class.java) {
            DocumentToolPackSpec.parse(manifest(data).also(change))
        }
    }
}

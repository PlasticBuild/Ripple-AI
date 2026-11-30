package com.plasticbuild.ripple

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.ByteArrayInputStream
import java.io.File
import java.io.IOException

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], manifest = Config.NONE)
class ImportedModelStorageTest {
    @get:Rule val temporary = TemporaryFolder()
    private val model = "synthetic model bytes".toByteArray()
    private val projector = "synthetic projector bytes".toByteArray()
    private fun source(bytes: ByteArray) = LocalImportSource(bytes.size.toLong()) { ByteArrayInputStream(bytes) }
    private fun store(root: File, bytes: Long = Long.MAX_VALUE,
        validation: (File, File, () -> Unit) -> Unit = { _, _, cancel -> cancel() },
        commit: (File, File) -> Boolean = { stage, destination -> stage.renameTo(destination) }) =
        ImportedModelStorage(root, { bytes }, validation, commit)
    private fun packBytes(root: File, id: String) = File(root, id).listFiles()!!.associate {
        it.name to it.readBytes().toList()
    }

    @Test fun bothCopiedFilesAndNativeValidationPrecedeAtomicReadyManifest() = runBlocking {
        val root = temporary.newFolder(); val storage = store(root)
        var probed = false
        val record = storage.importModel("My local model", source(model), source(projector), { _, _, _ -> }) { paths ->
            assertTrue(storage.list().isEmpty())
            assertArrayEquals(model, File(paths.modelPath).readBytes())
            assertArrayEquals(projector, File(paths.projectorPath).readBytes())
            assertFalse(File(File(paths.modelPath).parentFile, "manifest.json").exists())
            probed = true
        }
        assertTrue(probed)
        assertEquals(record, storage.read(record.id))
        assertEquals(ImportedGguf.digest(model), record.modelSha256)
        assertEquals(ImportedGguf.digest(projector), record.projectorSha256)
        assertNotNull(storage.files(record.id))
        assertEquals(listOf(record.id), root.list()!!.toList())
    }
    @Test fun malformedOrNativeRejectedImportCannotReplaceExistingPack() = runBlocking {
        val root = temporary.newFolder(); val storage = store(root)
        val first = storage.importModel("Saved", source(model), source(projector), { _, _, _ -> }) { }
        try { storage.importModel("Bad", source(model), source(projector), { _, _, _ -> }) { throw IOException("native rejected") }; fail() }
        catch (_: IOException) { }
        assertEquals(listOf(first), storage.list())
        assertEquals(listOf(first.id), root.list()!!.toList())
        try { store(root, validation = { _, _, _ -> throw IOException("bad metadata") }).importModel("Bad", source(model), source(projector), { _, _, _ -> }) { fail("Native probe reached malformed data") }; fail() }
        catch (_: IOException) { }
        assertEquals(listOf(first), storage.list())
    }
    @Test fun cancelledProbeRemovesOnlyItsStagingDirectory() = runBlocking {
        val root = temporary.newFolder(); val storage = store(root)
        val sentinel = File(root, "unrelated.txt").apply { writeText("preserve") }
        try { storage.importModel("Cancelled", source(model), source(projector), { _, _, _ -> }) { throw CancellationException("stop") }; fail() }
        catch (_: CancellationException) { }
        assertTrue(storage.list().isEmpty())
        assertEquals(listOf(sentinel.name), root.list()!!.toList())
    }
    @Test fun storageSpaceAndNameAreCheckedBeforeOpeningSourceFiles() = runBlocking {
        val unopened = LocalImportSource(model.size.toLong()) { fail("Source opened before validation"); ByteArrayInputStream(model) }
        try { store(temporary.newFolder(), 0L).importModel("Valid", unopened, unopened, { _, _, _ -> }) { }; fail() }
        catch (expected: IOException) { assertTrue(expected.message.orEmpty().contains("storage")) }
        try { store(temporary.newFolder()).importModel("\n", unopened, unopened, { _, _, _ -> }) { }; fail() }
        catch (expected: IOException) { assertTrue(expected.message.orEmpty().contains("name")) }
    }
    @Test fun changedOrInterruptedSourceNeverBecomesReady() = runBlocking {
        val root = temporary.newFolder(); val storage = store(root)
        val misleading = LocalImportSource(model.size + 1L) { ByteArrayInputStream(model) }
        try { storage.importModel("Changed", misleading, source(projector), { _, _, _ -> }) { fail() }; fail() }
        catch (_: IOException) { }
        assertTrue(root.list()!!.isEmpty())
    }
    @Test fun invalidIdentifiersCannotEscapePrivateStorage() {
        val root = temporary.newFolder(); val storage = store(root)
        assertNull(storage.files("../elsewhere"))
        try { storage.delete("../elsewhere"); fail() } catch (_: IOException) { }
    }
    @Test fun missingFileOrUncommittedManifestDoesNotAdvertiseAReadyModel() = runBlocking {
        val root = temporary.newFolder(); val storage = store(root)
        val record = storage.importModel("Saved", source(model), source(projector), { _, _, _ -> }) { }
        File(root, "${record.id}/projector.gguf").delete()
        assertNull(storage.files(record.id))
        assertTrue(storage.list().isEmpty())
        storage.delete(record.id)
        assertFalse(File(root, record.id).exists())
    }
    @Test fun interruptedCleanupAndExplicitDeletionPreserveUnknownSiblingFiles() = runBlocking {
        val root = temporary.newFolder(); val storage = store(root)
        val record = storage.importModel("Saved", source(model), source(projector), { _, _, _ -> }) { }
        val partial = File(root, ".pending-00000000-0000-0000-0000-000000000000").apply { mkdir() }
        File(partial, "model.gguf").writeBytes(model)
        val unrelated = File(root, "other-folder").apply { mkdir() }
        storage.cleanupInterrupted()
        assertFalse(partial.exists()); assertTrue(unrelated.exists()); assertNotNull(storage.files(record.id))
        storage.delete(record.id)
        assertTrue(unrelated.exists()); assertNull(storage.files(record.id))
    }
    @Test fun transientCommitFailuresRetryOnlyTheValidatedAtomicMoveAndPreservePriorPack() = runBlocking {
        val root = temporary.newFolder()
        val original = store(root).importModel("Saved", source(model), source(projector), { _, _, _ -> }) { }
        val before = packBytes(root, original.id)
        var validations = 0; var probes = 0; var attempts = 0
        val storage = store(root, validation = { _, _, cancel -> validations++; cancel() }, commit = { stage, destination ->
            attempts++
            assertEquals(1, validations); assertEquals(1, probes)
            assertEquals(setOf(original.id), store(root).list().map { it.id }.toSet())
            assertEquals(root.canonicalFile, stage.canonicalFile.parentFile)
            assertEquals(root.canonicalFile, destination.canonicalFile.parentFile)
            assertFalse(destination.exists())
            assertArrayEquals(model, File(stage, "model.gguf").readBytes())
            assertArrayEquals(projector, File(stage, "projector.gguf").readBytes())
            assertTrue(File(stage, "manifest.json").isFile)
            if (attempts < 3) false else stage.renameTo(destination)
        })
        val imported = storage.importModel("Retried", source(model), source(projector), { _, _, _ -> }) { probes++ }
        assertEquals(3, attempts); assertEquals(1, validations); assertEquals(1, probes)
        assertEquals(imported, storage.read(imported.id))
        assertEquals(original, storage.read(original.id)); assertEquals(before, packBytes(root, original.id))
        assertEquals(setOf(original.id, imported.id), root.list()!!.toSet())
    }
    @Test fun cancellingDuringCommitRetryRemovesOnlyThePendingImportAndPreservesPriorPack() = runBlocking {
        val root = temporary.newFolder()
        val original = store(root).importModel("Saved", source(model), source(projector), { _, _, _ -> }) { }
        val before = packBytes(root, original.id)
        val sentinel = File(root, "unrelated.txt").apply { writeText("preserve") }
        var attempts = 0
        val storage = store(root, commit = { _, _ -> attempts++; false })
        // UNDISPATCHED returns only after the first failed move reaches its cancellable delay.
        val job = launch(start = CoroutineStart.UNDISPATCHED) {
            storage.importModel("Cancelled retry", source(model), source(projector), { _, _, _ -> }) { }
            fail("A cancelled retry became ready")
        }
        assertEquals(1, attempts)
        assertTrue(root.list()!!.any { it.startsWith(".pending-") })
        assertEquals(listOf(original), storage.list())
        job.cancelAndJoin()
        assertTrue(job.isCancelled); assertEquals(1, attempts)
        assertEquals(original, storage.read(original.id)); assertEquals(before, packBytes(root, original.id))
        assertEquals("preserve", sentinel.readText())
        assertEquals(setOf(original.id, sentinel.name), root.list()!!.toSet())
    }
    @Test fun destinationConflictStopsRetriesWithoutOverwritingItOrThePriorPack() = runBlocking {
        val root = temporary.newFolder()
        val original = store(root).importModel("Saved", source(model), source(projector), { _, _, _ -> }) { }
        val before = packBytes(root, original.id)
        var attempts = 0
        var conflict: File? = null
        val storage = store(root, commit = { _, destination ->
            attempts++
            assertTrue(destination.mkdir())
            File(destination, "unrelated.txt").writeText("preserve conflicting directory")
            conflict = destination
            false
        })
        try {
            storage.importModel("Conflict", source(model), source(projector), { _, _, _ -> }) { }; fail("Conflicting destination accepted")
        } catch (expected: IOException) { assertTrue(expected.message.orEmpty().contains("commit")) }
        assertEquals(1, attempts)
        val retained = requireNotNull(conflict)
        assertEquals("preserve conflicting directory", File(retained, "unrelated.txt").readText())
        assertEquals(listOf("unrelated.txt"), retained.list()!!.toList())
        assertEquals(listOf(original), storage.list()); assertEquals(before, packBytes(root, original.id))
        assertEquals(setOf(original.id, retained.name), root.list()!!.toSet())
    }
    @Test fun terminalCommitFailureStopsAfterThreeAttemptsAndPreservesPriorPack() = runBlocking {
        val root = temporary.newFolder()
        val original = store(root).importModel("Saved", source(model), source(projector), { _, _, _ -> }) { }
        val before = packBytes(root, original.id)
        val sentinel = File(root, "unrelated.txt").apply { writeText("preserve") }
        var attempts = 0
        val storage = store(root, commit = { stage, destination ->
            attempts++
            assertTrue(stage.isDirectory); assertFalse(destination.exists())
            false
        })
        try {
            storage.importModel("Failed retry", source(model), source(projector), { _, _, _ -> }) { }; fail("Failed move became ready")
        } catch (expected: IOException) { assertTrue(expected.message.orEmpty().contains("commit")) }
        assertEquals(3, attempts)
        assertEquals(listOf(original), storage.list()); assertEquals(before, packBytes(root, original.id))
        assertEquals("preserve", sentinel.readText())
        assertEquals(setOf(original.id, sentinel.name), root.list()!!.toSet())
    }
}

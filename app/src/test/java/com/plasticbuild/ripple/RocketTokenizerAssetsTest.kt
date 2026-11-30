package com.plasticbuild.ripple

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Job
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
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
import java.io.FilterInputStream
import java.io.InputStream
import java.io.SequenceInputStream
import java.security.MessageDigest

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], manifest = Config.NONE, shadows = [HostAtomicFile::class])
class RocketTokenizerAssetsTest {
    @get:Rule val temporary = TemporaryFolder()
    private val app get() = RuntimeEnvironment.getApplication()
    private fun destination() = File(temporary.root.canonicalFile, "owned/rocket/${RocketTokenizerAssets.SHA256}")
    private fun asset(): InputStream = app.assets.open(RocketTokenizerAssets.ASSET)
    private fun copy(directory: File = destination(), open: () -> InputStream = ::asset): File =
        runBlocking { RocketTokenizerAssets.prepare(directory, open) }
    private fun sha(file: File) = MessageDigest.getInstance("SHA-256").digest(file.readBytes())
        .joinToString("") { "%02x".format(it.toInt() and 255) }
    private fun noPartials(directory: File) {
        assertFalse(File(directory, "tokenizer.json.new").exists())
        assertFalse(File(directory, "tokenizer.json.bak").exists())
    }
    private fun rejected(block: () -> Unit) {
        try { block(); fail("Invalid tokenizer metadata was published") }
        catch (_: IllegalArgumentException) { }
        catch (_: IllegalStateException) { }
    }

    @Test fun exactBundledDerivedTokenizerPublishesAndValidReuseDoesNotReopenAsset() {
        val directory = copy()
        val file = File(directory, "tokenizer.json")
        assertEquals(RocketTokenizerAssets.BYTES, file.length())
        assertEquals(RocketTokenizerAssets.SHA256, sha(file))
        assertEquals(directory, copy(directory) { error("Valid metadata unexpectedly recopied") })
        assertEquals(listOf("tokenizer.json"), directory.list()!!.toList())
        noPartials(directory)
    }

    @Test fun sameLengthCorruptionIsRehashedAndAtomicallyRepaired() {
        val directory = copy()
        val file = File(directory, "tokenizer.json")
        val corrupt = file.readBytes().also { it[50] = (it[50].toInt() xor 1).toByte() }
        file.writeBytes(corrupt)
        var opened = 0
        copy(directory) { opened++; asset() }
        assertEquals(1, opened)
        assertEquals(RocketTokenizerAssets.SHA256, sha(file))
        noPartials(directory)
    }

    @Test fun truncatedOversizedAndWrongDigestAssetsNeverPublishPartialMetadata() {
        val full = asset().use { it.readBytes() }
        val wrong = full.copyOf().also { it[50] = (it[50].toInt() xor 1).toByte() }
        val sources: List<() -> InputStream> = listOf(
            { ByteArrayInputStream(full.copyOf(123)) },
            { SequenceInputStream(ByteArrayInputStream(full), ByteArrayInputStream(byteArrayOf(0))) },
            { ByteArrayInputStream(wrong) },
        )
        sources.forEachIndexed { index, source ->
            val directory = File(temporary.root.canonicalFile, "invalid-$index")
            rejected { copy(directory, source) }
            assertFalse(File(directory, "tokenizer.json").exists())
            noPartials(directory)
        }
    }

    @Test fun cancellationDuringCopyRetiresOwnedPartialBeforeReturning() {
        val directory = destination()
        val job = Job()
        val failure = runBlocking {
            runCatching {
                withContext(job) {
                    RocketTokenizerAssets.prepare(directory) {
                        object : FilterInputStream(asset()) {
                            override fun read(bytes: ByteArray, offset: Int, length: Int): Int {
                                val count = super.read(bytes, offset, length)
                                if (count > 0) job.cancel()
                                return count
                            }
                        }
                    }
                }
            }.exceptionOrNull()
        }
        assertTrue(failure is CancellationException)
        assertFalse(File(directory, "tokenizer.json").exists())
        noPartials(directory)
    }

    @Test fun noncanonicalDestinationAndDirectoryAtFilePathAreRefusedBeforeAssetRead() {
        val alias = File(temporary.root.canonicalFile, "not-created/../escape")
        rejected { copy(alias) { throw AssertionError("Refused path opened an asset") } }
        val directory = destination()
        assertTrue(File(directory, "tokenizer.json").mkdirs())
        rejected { copy(directory) { throw AssertionError("Directory opened an asset") } }
        assertTrue(File(directory, "tokenizer.json").isDirectory)
        noPartials(directory)
        for (name in listOf("tokenizer.json.new", "tokenizer.json.bak")) {
            val owned = File(temporary.root.canonicalFile, "sidecar-$name")
            assertTrue(File(owned, name).mkdirs())
            rejected { copy(owned) { throw AssertionError("Invalid sidecar opened an asset") } }
            assertTrue(File(owned, name).isDirectory)
            assertFalse(File(owned, "tokenizer.json").exists())
        }
    }
}

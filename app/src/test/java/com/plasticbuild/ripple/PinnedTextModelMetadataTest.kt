package com.plasticbuild.ripple

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.Job
import kotlinx.coroutines.withContext
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.ByteArrayInputStream
import java.io.File
import java.security.MessageDigest

class PinnedTextModelMetadataTest {
    @get:Rule val temporary = TemporaryFolder()
    private val data = linkedMapOf("config.json" to "{\"model_type\":\"fixture\"}".toByteArray(), "LICENSE.txt" to "public fixture".toByteArray())
    private fun sha(bytes: ByteArray) = MessageDigest.getInstance("SHA-256").digest(bytes).joinToString("") { "%02x".format(it.toInt() and 255) }
    private fun bundle(): PinnedTextModelMetadata.Bundle {
        val entries = data.map { (name, bytes) -> PinnedTextModelMetadata.Entry(name, bytes.size.toLong(), sha(bytes)) }
        val weights = "a".repeat(64)
        val text = (listOf("fixture", weights) + entries.map { "${it.name}:${it.bytes}:${it.sha256}" }).joinToString("\n", postfix = "\n")
        return PinnedTextModelMetadata.Bundle("fixture", weights, sha(text.toByteArray()), entries)
    }
    private fun destination() = File(temporary.newFolder().canonicalFile, "published")

    @Test fun completeBundlePublishesOnceAndVerifiedReuseDoesNotOpenAssets(): Unit = runBlocking {
        val target = destination()
        var opens = 0
        PinnedTextModelMetadata.prepare(target, bundle()) { name ->
            assertFalse(target.exists()) // No partial destination can be observed during copying.
            opens++
            ByteArrayInputStream(data.getValue(name))
        }
        assertEquals(2, opens)
        assertEquals(data.keys, target.list()!!.toSet())
        data.forEach { (name, bytes) -> assertArrayEquals(bytes, File(target, name).readBytes()) }
        PinnedTextModelMetadata.prepare(target, bundle()) { error("Verified reuse must not reopen an asset") }
        assertEquals(setOf("published"), target.parentFile!!.list()!!.toSet())
    }

    @Test fun corruptOrOversizedAssetNeverPublishesAndRemovesOnlyOwnedTemporaryFiles(): Unit = runBlocking {
        for (wrong in listOf(byteArrayOf(0), data.getValue("config.json") + byteArrayOf(0))) {
            val target = destination()
            val foreign = File(target.parentFile, "foreign.txt").apply { writeText("keep") }
            try {
                PinnedTextModelMetadata.prepare(target, bundle()) { name -> ByteArrayInputStream(if (name == "config.json") wrong else data.getValue(name)) }
                fail("Invalid sidecar was published")
            } catch (_: IllegalStateException) { }
            assertFalse(target.exists())
            assertEquals(setOf("foreign.txt"), target.parentFile!!.list()!!.toSet())
            assertEquals("keep", foreign.readText())
        }
    }

    @Test fun ownerCancellationDoesNotExposePartialMetadata(): Unit = runBlocking {
        val target = destination()
        val cancellation = CancellationException("fixture cancellation")
        try {
            PinnedTextModelMetadata.prepare(target, bundle()) { name ->
                if (name == "LICENSE.txt") throw cancellation
                ByteArrayInputStream(data.getValue(name))
            }
            fail("Cancelled preparation completed")
        } catch (actual: CancellationException) { assertSame(cancellation, actual) }
        assertFalse(target.exists())
        assertTrue(target.parentFile!!.list()!!.isEmpty())
    }

    @Test fun tamperedPublishedBundleIsRefusedWithoutRepairOrDeletingEvidence(): Unit = runBlocking {
        val target = destination()
        PinnedTextModelMetadata.prepare(target, bundle()) { ByteArrayInputStream(data.getValue(it)) }
        val changed = File(target, "config.json").apply { writeText("tampered") }
        try {
            PinnedTextModelMetadata.prepare(target, bundle()) { throw AssertionError("No repair allowed") }
            fail("Tampered published metadata was admitted")
        } catch (_: IllegalStateException) { }
        assertEquals("tampered", changed.readText())
        assertEquals(data.keys, target.list()!!.toSet())
    }

    @Test fun cancellationOfTheActualCopyOwnerRemovesItsUnpublishedDirectory(): Unit = runBlocking {
        val target = destination()
        val job = Job()
        var cancelledDuringRead = false
        try {
            withContext(job) {
                PinnedTextModelMetadata.prepare(target, bundle()) { name ->
                    object : ByteArrayInputStream(data.getValue(name)) {
                        override fun read(bytes: ByteArray, offset: Int, length: Int): Int {
                            val count = super.read(bytes, offset, length)
                            if (count > 0) {
                                cancelledDuringRead = true
                                job.cancel(CancellationException("actual copy owner"))
                            }
                            return count
                        }
                    }
                }
            }
            fail("Cancelled owner published a bundle")
        } catch (_: CancellationException) { }
        assertTrue(cancelledDuringRead)
        assertFalse(target.exists())
        assertTrue(target.parentFile!!.list()!!.isEmpty())
    }

    @Test fun exactThreeDescriptorsBindConfigsTemplatesTokenizersAndSeparateModelTerms() {
        assertEquals(setOf("text_gemma4_e2b_q4", "text_gemma4_e4b_q5", "text_minicpm3_4b_q4"), PinnedTextModelMetadata.bundles.map { it.id }.toSet())
        val mini = PinnedTextModelMetadata.bundles.single { it.id == "text_minicpm3_4b_q4" }
        assertEquals("cf1d08cb7c1815c676e685bd6ce94eb8b85a57d53871e6e159ee8c650717d98a", mini.files.single { it.name == "config.json" }.sha256)
        assertTrue(mini.files.any { it.name == "MODEL-LICENSE.md" && it.sha256 == "8603ca877636626b927fbed6fef315f854f6fc78588c1ad282d57bd465fd37df" })
        assertTrue(mini.files.any { it.name == "CODE-LICENSE.txt" })
        PinnedTextModelMetadata.bundles.forEach { descriptor ->
            assertTrue(descriptor.files.any { it.name == "chat_template.jinja" })
            assertTrue(descriptor.files.any { it.name == "tokenizer-binding.json" })
            assertFalse(descriptor.files.any { it.name == "tokenizer.json" }) // Actual embedded GGUF tokenizer is retained.
            assertTrue(descriptor.files.any { it.name == "provenance.json" })
        }
        assertFalse(PinnedTextModelMetadata.supports("text_rocket_3b_q8"))
    }
}

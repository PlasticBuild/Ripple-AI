package com.plasticbuild.ripple

import kotlinx.coroutines.CancellationException
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.ByteArrayOutputStream
import java.io.DataOutputStream
import java.io.File
import java.io.IOException

class ImportedGgufTest {
    @get:Rule val temporary = TemporaryFolder()
    private data class Tensor(val name: String = "a.weight", val dimensions: List<Long> = listOf(8), val type: Int = 0, val offset: Long = 0)
    private fun DataOutputStream.u32(value: Long) = writeInt(Integer.reverseBytes(value.toInt()))
    private fun DataOutputStream.u64(value: Long) = writeLong(java.lang.Long.reverseBytes(value))
    private fun DataOutputStream.text(value: String) { val bytes = value.toByteArray(); u64(bytes.size.toLong()); write(bytes) }
    private fun fixture(
        metadata: List<Pair<String, String>> = listOf("general.architecture" to "qwen35"),
        tensors: List<Tensor> = listOf(Tensor()), dataBytes: Int = 32,
        extra: (DataOutputStream.() -> Unit)? = null,
    ): File {
        val bytes = ByteArrayOutputStream()
        DataOutputStream(bytes).use { out ->
            out.writeBytes("GGUF"); out.u32(3); out.u64(tensors.size.toLong()); out.u64(metadata.size + if (extra == null) 0L else 1L)
            metadata.forEach { (key, value) -> out.text(key); out.u32(8); out.text(value) }
            extra?.invoke(out)
            tensors.forEach { t -> out.text(t.name); out.u32(t.dimensions.size.toLong()); t.dimensions.forEach { out.u64(it) }; out.u32(t.type.toLong()); out.u64(t.offset) }
            while (bytes.size() % 32 != 0) out.writeByte(0)
            out.write(ByteArray(dataBytes))
        }
        return temporary.newFile().apply { writeBytes(bytes.toByteArray()) }
    }
    private fun rejected(file: File, text: String) {
        try { ImportedGguf.inspect(file, 1_000_000); fail("Malformed GGUF accepted") }
        catch (expected: IOException) { assertTrue(expected.message.orEmpty(), expected.message.orEmpty().contains(text, ignoreCase = true)) }
    }

    @Test fun validSmallContainerHasStableTopologyAndBoundedMetadata() {
        val result = ImportedGguf.inspect(fixture(), 1_000_000)
        assertEquals(1, result.tensorCount)
        assertEquals("qwen35", result.metadata["general.architecture"])
        assertEquals(ImportedGguf.digest("a.weight:8\n".toByteArray()), result.topologyHash)
    }
    @Test fun forgedFileSizeAndHeaderCountsFailBeforeAllocation() {
        val file = fixture()
        val data = file.readBytes(); java.nio.ByteBuffer.wrap(data).order(java.nio.ByteOrder.LITTLE_ENDIAN).putLong(16, Long.MAX_VALUE)
        file.writeBytes(data); rejected(file, "count")
    }
    @Test fun duplicateMetadataAndTensorNamesAreRejected() {
        rejected(fixture(metadata = listOf("general.architecture" to "qwen35", "general.architecture" to "llama")), "duplicate")
        rejected(fixture(tensors = listOf(Tensor(), Tensor(offset = 32)), dataBytes = 64), "duplicate")
    }
    @Test fun nestedArraysAndHugeStringsAreRejected() {
        rejected(fixture(extra = { text("extra"); u32(9); u32(9); u64(2) }), "array")
        rejected(fixture(extra = { text("extra"); u32(8); u64(Long.MAX_VALUE) }), "count")
    }
    @Test fun unboundedTensorDimensionsAndUnknownQuantizationAreRejected() {
        rejected(fixture(tensors = listOf(Tensor(dimensions = listOf(1L shl 30, 1L shl 30)))), "dimensions")
        rejected(fixture(tensors = listOf(Tensor(type = 999))), "quantization")
    }
    @Test fun quantizedRowsMustHaveWholeEncodingBlocks() {
        rejected(fixture(tensors = listOf(Tensor(type = 12))), "row")
    }
    @Test fun tensorOffsetsMustBeAlignedAndNonoverlapping() {
        rejected(fixture(tensors = listOf(Tensor(offset = 1)), dataBytes = 64), "offset")
        rejected(fixture(tensors = listOf(Tensor(), Tensor("b.weight")), dataBytes = 64), "overlapping")
    }
    @Test fun tensorDataMustExistInTheSelectedFile() {
        rejected(fixture(dataBytes = 31), "truncated")
    }
    @Test fun invalidUtf8AndNonfiniteNumbersAreRejected() {
        rejected(fixture(extra = { text("extra"); u32(8); u64(2); write(byteArrayOf(0xc0.toByte(), 0xaf.toByte())) }), "UTF-8")
        rejected(fixture(extra = { text("extra"); u32(6); u32(0x7fc00000) }), "finite")
    }
    @Test fun structuralValidityDoesNotImplySupportedModelFamily() {
        val model = ImportedGguf.inspect(fixture(metadata = listOf("general.architecture" to "llama")), 1_000_000)
        val projector = ImportedGguf.inspect(fixture(), 1_000_000)
        try { ImportedGguf.validatePair(model, projector); fail("An unsupported family was accepted") }
        catch (expected: IOException) { assertTrue(expected.message.orEmpty().contains("Qwen3.5-0.8B")) }
    }
    @Test fun parsingCanBeCancelledBeforeNativeCodeIsReached() {
        try { ImportedGguf.inspect(fixture(), 1_000_000) { throw CancellationException("stop") }; fail("Cancellation ignored") }
        catch (_: CancellationException) { }
    }
}

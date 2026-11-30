package com.plasticbuild.ripple

import java.io.ByteArrayOutputStream
import java.io.DataOutputStream
import java.nio.ByteBuffer
import org.junit.Assert.*
import org.junit.Test

class InferenceDiagnosticJournalTest {
    private val environment = DiagnosticEnvironment(134, 36, DiagnosticAbi.ARM64, false)
    @Test fun legacyJournalRestoresAndReencodesWithAbsentNotInventedMetrics() {
        val bytes = ByteArrayOutputStream().also { buffer -> DataOutputStream(buffer).use { out ->
            out.writeInt(0x52445031); out.writeInt(1); out.writeInt(2); out.writeInt(1)
            out.writeInt(1); out.writeInt(1); out.writeLong(100)
            out.writeByte(DiagnosticEvent.INFERENCE_END.ordinal); out.writeByte(DiagnosticOutcome.SUCCESS.ordinal)
            out.writeByte(DiagnosticModel.FAST.ordinal); out.writeByte(DiagnosticBackend.CPU.ordinal); out.writeLong(90)
        } }.toByteArray()
        val journal = DiagnosticJournal().apply { configure(true, false) }
        assertTrue(journal.restore(bytes))
        val row = journal.snapshot().single()
        assertNull(row.inferenceSequence); assertNull(row.promptTokens); assertNull(row.outputTokens)
        assertEquals(DiagnosticLoadedBackend.NONE, row.loadedBackend)
        val next = DiagnosticJournal().apply { configure(true, false) }
        assertTrue(next.restore(journal.encode()))
        assertEquals(journal.snapshot(), next.snapshot())
    }

    @Test fun fullestNumericJournalRoundTripsWithinFixedStorageAndReportBounds() {
        val journal = DiagnosticJournal().apply { configure(true, true); nextSession() }
        repeat(DiagnosticJournal.MAX_EVENTS) { index ->
            assertTrue(journal.append(DiagnosticEvent.INFERENCE_END, DiagnosticJournal.MAX_ELAPSED_MS,
                DiagnosticOutcome.SUCCESS, DiagnosticModel.MAX_QUALITY, DiagnosticBackend.AUTOMATIC,
                DiagnosticJournal.MAX_ELAPSED_MS, DiagnosticPrivacy.PUBLIC, index + 1,
                DiagnosticLoadedBackend.VULKAN, 4096, 1024))
        }
        val bytes = journal.encode()
        assertTrue(bytes.size <= DiagnosticJournal.MAX_STORED_BYTES)
        val restored = DiagnosticJournal().apply { configure(true, false) }
        assertTrue(restored.restore(bytes)); assertEquals(journal.snapshot(), restored.snapshot())
        val report = restored.report(environment)!!
        assertTrue(report.toByteArray().size <= DiagnosticJournal.MAX_REPORT_BYTES)
        assertTrue(report.contains("promptTokens=4096 outputTokens=1024"))
        assertTrue(report.contains("not proof of GPU/NPU operator execution"))
    }

    @Test fun previousNumericJournalRestoresWithAbsentRequestedLimitAndReencodesAsCurrent() {
        val bytes = ByteArrayOutputStream().also { buffer -> DataOutputStream(buffer).use { out ->
            out.writeInt(0x52445032); out.writeInt(1); out.writeInt(2); out.writeInt(1)
            out.writeInt(1); out.writeInt(1); out.writeLong(100)
            out.writeByte(DiagnosticEvent.INFERENCE_DISPATCH.ordinal); out.writeByte(DiagnosticOutcome.NONE.ordinal)
            out.writeByte(DiagnosticModel.FAST.ordinal); out.writeByte(DiagnosticBackend.CPU.ordinal); out.writeLong(5)
            out.writeInt(1); out.writeByte(DiagnosticLoadedBackend.NONE.ordinal); out.writeInt(-1); out.writeInt(-1)
        } }.toByteArray()
        val journal = DiagnosticJournal().apply { configure(true, false) }
        assertTrue(journal.restore(bytes))
        assertNull("An older journal never invents a requested limit", journal.snapshot().single().requestedOutputTokens)
        val reencoded = journal.encode()
        assertEquals(0x52445033, ByteBuffer.wrap(reencoded).int)
        val next = DiagnosticJournal().apply { configure(true, false) }
        assertTrue(next.restore(reencoded)); assertEquals(journal.snapshot(), next.snapshot())
        assertTrue(next.report(environment)!!.contains("requestedOutputTokens=-1"))
    }

    @Test fun requestedOutputLimitIsDispatchOnlyStrictlyBoundedAndRoundTrips() {
        val journal = DiagnosticJournal().apply { configure(true, true) }
        for (limit in listOf(1, 182, 256, DiagnosticJournal.MAX_REQUESTED_OUTPUT_TOKENS)) {
            assertTrue(journal.append(DiagnosticEvent.INFERENCE_DISPATCH, 1, privacy = DiagnosticPrivacy.PUBLIC,
                inferenceSequence = 1, requestedOutputTokens = limit))
        }
        for (invalid in listOf(0, -1, DiagnosticJournal.MAX_REQUESTED_OUTPUT_TOKENS + 1)) {
            assertThrows(IllegalArgumentException::class.java) {
                journal.append(DiagnosticEvent.INFERENCE_DISPATCH, 1, privacy = DiagnosticPrivacy.PUBLIC, requestedOutputTokens = invalid)
            }
        }
        assertThrows(IllegalArgumentException::class.java) {
            journal.append(DiagnosticEvent.INFERENCE_END, 1, DiagnosticOutcome.SUCCESS, privacy = DiagnosticPrivacy.PUBLIC,
                promptTokens = 10, outputTokens = 5, requestedOutputTokens = 182)
        }
        assertFalse("Non-public rows are never recorded", journal.append(DiagnosticEvent.INFERENCE_DISPATCH, 1,
            privacy = DiagnosticPrivacy.PRIVATE, requestedOutputTokens = 182))
        val restored = DiagnosticJournal().apply { configure(true, false) }
        assertTrue(restored.restore(journal.encode())); assertEquals(journal.snapshot(), restored.snapshot())
        assertEquals(listOf(1, 182, 256, 1024), restored.snapshot().map { it.requestedOutputTokens })
        assertTrue(restored.report(environment)!!.contains("event=INFERENCE_DISPATCH ") &&
            restored.report(environment)!!.contains("requestedOutputTokens=182\n"))
    }

    @Test fun alteredRequestedLimitFailsClosedWithoutReplacingExistingRows() {
        val journal = DiagnosticJournal().apply { configure(true, true) }
        journal.append(DiagnosticEvent.INFERENCE_DISPATCH, 3, privacy = DiagnosticPrivacy.PUBLIC, requestedOutputTokens = 182)
        val original = journal.snapshot(); val bytes = journal.encode()
        // Row starts at 16; the requested limit is the final int at offset 57.
        assertEquals(182, ByteBuffer.wrap(bytes).getInt(57))
        val invalid = listOf(bytes.copyOf().apply { ByteBuffer.wrap(this).putInt(57, 0) },
            bytes.copyOf().apply { ByteBuffer.wrap(this).putInt(57, 1025) },
            bytes.copyOf().apply { ByteBuffer.wrap(this).putInt(57, -2) },
            bytes.copyOf().apply { this[32] = DiagnosticEvent.INFERENCE_END.ordinal.toByte() }, // limit on a non-dispatch row
            bytes.copyOf(bytes.size - 4)) // truncated current record
        invalid.forEach { assertFalse(journal.restore(it)); assertEquals(original, journal.snapshot()) }
    }

    @Test fun fullestDispatchJournalWithRequestedLimitsStaysWithinStorage() {
        val journal = DiagnosticJournal().apply { configure(true, true); nextSession() }
        repeat(DiagnosticJournal.MAX_EVENTS) { index ->
            assertTrue(journal.append(DiagnosticEvent.INFERENCE_DISPATCH, DiagnosticJournal.MAX_ELAPSED_MS,
                DiagnosticOutcome.NONE, DiagnosticModel.MAX_QUALITY, DiagnosticBackend.AUTOMATIC,
                DiagnosticJournal.MAX_ELAPSED_MS, DiagnosticPrivacy.PUBLIC, index + 1,
                requestedOutputTokens = DiagnosticJournal.MAX_REQUESTED_OUTPUT_TOKENS))
        }
        val bytes = journal.encode()
        assertTrue(bytes.size <= DiagnosticJournal.MAX_STORED_BYTES)
        val restored = DiagnosticJournal().apply { configure(true, false) }
        assertTrue(restored.restore(bytes)); assertEquals(journal.snapshot(), restored.snapshot())
        assertTrue(restored.report(environment)!!.toByteArray().size <= DiagnosticJournal.MAX_REPORT_BYTES)
    }

    @Test fun alteredNumericMetricsFailClosedWithoutReplacingExistingRows() {
        val journal = DiagnosticJournal().apply { configure(true, true) }
        journal.append(DiagnosticEvent.INFERENCE_END, 3, DiagnosticOutcome.SUCCESS,
            privacy = DiagnosticPrivacy.PUBLIC, inferenceSequence = 1, promptTokens = 100, outputTokens = 5)
        val original = journal.snapshot(); val bytes = journal.encode()
        val invalid = listOf(bytes.copyOf().apply { ByteBuffer.wrap(this).putInt(44, 2) },
            bytes.copyOf().apply { this[48] = 127 },
            bytes.copyOf().apply { ByteBuffer.wrap(this).putInt(49, 4097) },
            bytes.copyOf().apply { ByteBuffer.wrap(this).putInt(53, 1025) },
            bytes.copyOf().apply { ByteBuffer.wrap(this).putInt(53, -1) })
        invalid.forEach { assertFalse(journal.restore(it)); assertEquals(original, journal.snapshot()) }
    }
}

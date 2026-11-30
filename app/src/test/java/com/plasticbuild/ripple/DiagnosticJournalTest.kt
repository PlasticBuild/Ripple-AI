package com.plasticbuild.ripple

import org.junit.Assert.*
import org.junit.Test

class DiagnosticJournalTest {
    private val environment = DiagnosticEnvironment(133, 36, DiagnosticAbi.ARM64, false)
    @Test fun defaultUnknownAndPrivateRequestsNeverRecordOrExport() {
        val journal = DiagnosticJournal()
        assertFalse(journal.enabled)
        assertFalse(journal.append(DiagnosticEvent.APP_START, 0, privacy = DiagnosticPrivacy.PUBLIC))
        assertNull(journal.report(environment))
        journal.configure(true, true)
        assertFalse(journal.append(DiagnosticEvent.INFERENCE_START, 0))
        assertFalse(journal.append(DiagnosticEvent.INFERENCE_START, 0, privacy = DiagnosticPrivacy.PRIVATE))
        assertEquals(0, journal.size)
        assertTrue(journal.append(DiagnosticEvent.APP_START, 1, privacy = DiagnosticPrivacy.PUBLIC))
        journal.setPrivateBlocked(true)
        assertEquals(0, journal.size)
        assertNull(journal.report(environment, "explicit description"))
        assertFalse(journal.append(DiagnosticEvent.APP_START, 2, privacy = DiagnosticPrivacy.PUBLIC))
    }
    @Test fun retentionAndEncodedBytesStayBoundedAndRoundTripWithoutFreeText() {
        val journal = DiagnosticJournal(); journal.configure(true, true); journal.nextSession()
        repeat(1_000) { journal.append(DiagnosticEvent.INFERENCE_END, it.toLong(), DiagnosticOutcome.SUCCESS,
            DiagnosticModel.FAST, DiagnosticBackend.VULKAN, 12, DiagnosticPrivacy.PUBLIC) }
        assertEquals(DiagnosticJournal.MAX_EVENTS, journal.size)
        val bytes = journal.encode()
        assertTrue(bytes.size <= DiagnosticJournal.MAX_STORED_BYTES)
        val restored = DiagnosticJournal(); restored.configure(true, false)
        assertTrue(restored.restore(bytes))
        assertEquals(journal.snapshot(), restored.snapshot())
        assertEquals(745, restored.snapshot().first().sequence)
        assertTrue(restored.report(environment)!!.toByteArray().size <= DiagnosticJournal.MAX_REPORT_BYTES)
    }
    @Test fun strictCodecRejectsUnknownEnumsTruncationTrailingBytesAndOversize() {
        val journal = DiagnosticJournal(); journal.configure(true, true)
        journal.append(DiagnosticEvent.APP_START, 1, privacy = DiagnosticPrivacy.PUBLIC)
        val bytes = journal.encode()
        val invalid = bytes.copyOf(); invalid[32] = 127
        assertFalse(DiagnosticJournal().restore(invalid))
        assertFalse(DiagnosticJournal().restore(bytes.copyOf(bytes.size - 1)))
        assertFalse(DiagnosticJournal().restore(bytes + byteArrayOf(0)))
        assertFalse(DiagnosticJournal().restore(ByteArray(DiagnosticJournal.MAX_STORED_BYTES + 1)))
    }
    @Test fun stopRetainsSnapshotButDisableAndPrivateEntryClearIt() {
        val journal = DiagnosticJournal(); journal.configure(true, true)
        journal.append(DiagnosticEvent.CTS_CREATED, 1, privacy = DiagnosticPrivacy.PUBLIC)
        journal.stop()
        assertFalse(journal.append(DiagnosticEvent.CTS_CONNECTED, 2, privacy = DiagnosticPrivacy.PUBLIC))
        assertEquals(1, journal.size)
        assertNotNull(journal.report(environment))
        journal.configure(false, false)
        assertEquals(0, journal.size); assertNull(journal.report(environment))
    }
    @Test fun issueDescriptionIsOnlyExplicitlyAddedToTheDisplayedExport() {
        val journal = DiagnosticJournal(); journal.configure(true, true)
        journal.append(DiagnosticEvent.APP_START, 1, privacy = DiagnosticPrivacy.PUBLIC)
        val before = journal.encode()
        assertFalse(journal.report(environment)!!.contains("synthetic user note"))
        val report = journal.report(environment, "synthetic user note")!!
        assertTrue(report.contains("User-supplied issue description (explicitly included; not automatic data):\nsynthetic user note"))
        assertArrayEquals(before, journal.encode())
        assertThrows(IllegalArgumentException::class.java) { journal.report(environment, "x".repeat(1_001)) }
        assertThrows(IllegalArgumentException::class.java) { journal.report(environment, "bad\u0000control") }
    }

    @Test fun appendedFinishEventsRoundTripWithoutChangingExistingOrdinalsOrRowSize() {
        assertEquals(9, DiagnosticEvent.INFERENCE_END.ordinal)
        assertEquals(25, DiagnosticEvent.BRAVE_READ_TIMEOUT.ordinal)
        val journal = DiagnosticJournal().apply { configure(true, true) }
        journal.append(DiagnosticEvent.INFERENCE_START, 0, privacy = DiagnosticPrivacy.PUBLIC)
        val terminal = listOf(DiagnosticEvent.INFERENCE_FINISH_COMPLETED,
            DiagnosticEvent.INFERENCE_FINISH_OUTPUT_LIMIT, DiagnosticEvent.INFERENCE_FINISH_UNKNOWN)
        terminal.forEach { assertTrue(journal.append(it, 1, privacy = DiagnosticPrivacy.PUBLIC, inferenceSequence = 1)) }
        val bytes = journal.encode()
        assertEquals(0x52445033, java.io.DataInputStream(java.io.ByteArrayInputStream(bytes)).readInt())
        assertEquals(16 + 45 * 4, bytes.size)
        val restored = DiagnosticJournal().apply { configure(true, false) }
        assertTrue(restored.restore(bytes)); assertEquals(journal.snapshot(), restored.snapshot())
        assertEquals(terminal, restored.snapshot().drop(1).map { it.event })
        val report = restored.report(environment)!!
        terminal.forEach { assertTrue(report.contains("event=${it.name}")) }
        assertTrue(restored.snapshot().drop(1).all { it.inferenceSequence == 1 && it.outputTokens == null })
    }
}

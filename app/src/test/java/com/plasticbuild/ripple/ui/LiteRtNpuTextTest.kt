package com.plasticbuild.ripple.ui

import com.plasticbuild.ripple.LocalModelPhase
import org.junit.Assert.*
import org.junit.Test

/** Build 60 item 1: the NPU download states its compatibility, total size, downloaded bytes and progress. */
class LiteRtNpuTextTest {
    private val format: (Long) -> String = { "${it}B" }

    @Test fun downloadSummaryShowsTotalDownloadedAndPercent() {
        assertEquals("Download size 1000B", LiteRtNpuText.download(0L, 1000L, null, format))
        assertEquals("Downloading 250B of 1000B (25%)", LiteRtNpuText.download(250L, 1000L, LocalModelPhase.DOWNLOADING, format))
        assertEquals("Paused at 500B of 1000B (50%)", LiteRtNpuText.download(500L, 1000L, null, format))
        assertEquals("Verifying 1000B download…", LiteRtNpuText.download(1000L, 1000L, LocalModelPhase.VERIFYING, format))
    }

    @Test fun downloadSummaryClampsImpossibleByteCounts() {
        assertEquals("Downloading 1000B of 1000B (100%)", LiteRtNpuText.download(5000L, 1000L, LocalModelPhase.DOWNLOADING, format))
        assertEquals("Download size 1000B", LiteRtNpuText.download(-1L, 1000L, null, format))
        assertEquals("Downloading 0B of 0B (0%)", LiteRtNpuText.download(10L, 0L, LocalModelPhase.DOWNLOADING, format))
    }

    @Test fun compatibilityNamesTheOnlySupportedChipAndTheRealRestrictions() {
        val supported = LiteRtNpuText.compatibility(true, "SM8750")
        assertTrue(supported.contains("SM8750")); assertTrue(supported.contains("It is supported."))
        val other = LiteRtNpuText.compatibility(false, "SM8650")
        assertTrue(other.contains("chipset SM8650")); assertTrue(other.contains("cannot run this model"))
        assertTrue(LiteRtNpuText.compatibility(false, null).contains("does not report its chipset"))
        listOf(supported, other).forEach { assertTrue(it.contains("Fusion are not available")) }
    }
}

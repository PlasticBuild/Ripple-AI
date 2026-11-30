package com.plasticbuild.ripple

import com.plasticbuild.ripple.data.OverlayConfig
import com.plasticbuild.ripple.data.OverlayConfigCodec
import com.plasticbuild.ripple.data.OverlaySegment
import org.junit.Assert.*
import org.junit.Test

class ActivationGeometryTest {
    private fun bottom() = OverlaySegment(width = 336, height = 158, xOffset = 372, yOffset = 2242,
        ruleReferenceWidth = 1080, ruleReferenceHeight = 2400, heightDp = 60f)

    @Test fun sixtyDpHasOneDensityConversionOnOuterAndInnerDisplays() {
        for ((width, height, density) in listOf(Triple(1080,2400,2.625f), Triple(2160,1920,2.625f),
                Triple(2160,1920,3f), Triple(1440,3120,3.5f))) {
            val value = ActivationGeometry.project(bottom(), width, height, density)
            assertEquals(kotlin.math.round(60f * density).toInt(), value.height)
            assertEquals(height, value.yOffset + value.height)
            assertEquals(width / 2f, value.xOffset + value.width / 2f, 1f)
        }
    }

    @Test fun settingSixtyDpImmediatelyReplacesAnOldDoubleScaledHeightAndKeepsBottom() {
        val stale = bottom().copy(ruleReferenceHeight = 1200, yOffset = 1042, heightDp = 0f)
        assertEquals(263, ActivationGeometry.project(stale,1080,2400,2.625f).height)
        val edited = ActivationGeometry.withHeight(stale,60f,1080,2400,2.625f)
        assertEquals(158, edited.height)
        assertEquals(2400, edited.yOffset + edited.height)
        assertEquals(60f, edited.heightDp, 0f)
        assertEquals(158, ActivationGeometry.project(edited,1080,2400,2.625f).height)
    }

    @Test fun everyDimensionEditRebasesTheWholeCoordinateSystemWithoutMovingOtherValues() {
        val original = bottom()
        val before = ActivationGeometry.project(original,2160,1920,2.625f)
        val edited = ActivationGeometry.rebase(original,2160,1920,2.625f).copy(width = 500)
        val live = ActivationGeometry.project(edited,2160,1920,2.625f)
        assertEquals(before.height,live.height); assertEquals(before.xOffset,live.xOffset)
        assertEquals(before.yOffset,live.yOffset); assertEquals(500,live.width)
        assertEquals(2160,edited.ruleReferenceWidth); assertEquals(1920,edited.ruleReferenceHeight)
        assertEquals(60f,edited.heightDp,0f)
        assertEquals(210,ActivationGeometry.project(edited,2160,1920,3.5f).height)
    }

    @Test fun heightChangesKeepBottomTargetsAnchoredAndMiddleTargetsAtTheirTop() {
        val shorter = ActivationGeometry.withHeight(bottom(),20f,1080,2400,2.625f)
        val taller = ActivationGeometry.withHeight(shorter,120f,1080,2400,2.625f)
        assertEquals(2400,shorter.yOffset + shorter.height)
        assertEquals(2400,taller.yOffset + taller.height)
        val middle = ActivationGeometry.withHeight(bottom().copy(yOffset = 500),20f,1080,2400,2.625f)
        assertEquals(500,middle.yOffset)
    }

    @Test fun anOldSavedHeightMigratesUsingItsDpSettingInsteadOfTheStaleReferenceScale() {
        val raw = """{"segments":[{"width":336,"height":158,"xOffset":372,"yOffset":1042,"ruleReferenceWidth":1080,"ruleReferenceHeight":1200}]}"""
        val value = OverlayConfigCodec.decode(raw,OverlayConfig(segments = listOf(bottom())),legacyDensity = { _,_ -> 2.625f }).segments.single()
        assertEquals(60f,value.heightDp,0f)
        assertEquals(158,value.height); assertEquals(1042,value.yOffset)
        val live = ActivationGeometry.project(value,1080,2400,2.625f)
        assertEquals(158,live.height); assertEquals(2400,live.yOffset + live.height)
    }

    @Test fun oldPanelSpecificHeightsUseTheDensityOfTheirOwnPanel() {
        val raw = """{"segments":[{"height":158,"targetScreen":1},{"height":180,"targetScreen":2}]}"""
        val segments = OverlayConfigCodec.decode(raw,legacyDensity = { panel,_ -> if(panel == 1) 2.625f else 3f }).segments
        assertEquals(60f,segments[0].heightDp,0f)
        assertEquals(60f,segments[1].heightDp,0f)
        assertEquals(210,ActivationGeometry.project(segments[1],2160,1920,3.5f).height)
    }

    @Test fun explicitLegacyGeometryAndInvalidHeightUnitsHaveSafeRoundTrips() {
        val legacy = bottom().copy(heightDp = 0f)
        val decoded = OverlayConfigCodec.decode(OverlayConfigCodec.encode(OverlayConfig(segments = listOf(legacy))))
        assertEquals(legacy,decoded.segments.single())
        val invalid = OverlayConfigCodec.decode("""{"segments":[{"heightDp":"NaN"}]}""")
        assertEquals(0f,invalid.segments.single().heightDp,0f)
        val fixed = bottom()
        assertEquals(fixed,OverlayConfigCodec.decode(OverlayConfigCodec.encode(OverlayConfig(segments = listOf(fixed)))).segments.single())
    }
}

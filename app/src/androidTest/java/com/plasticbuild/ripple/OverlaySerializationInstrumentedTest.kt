package com.plasticbuild.ripple

import androidx.test.ext.junit.runners.AndroidJUnit4
import com.plasticbuild.ripple.data.ActionType
import com.plasticbuild.ripple.data.GestureType
import com.plasticbuild.ripple.data.OverlayConfigCodec
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith

/** Exercises the production Gson path after R8, without changing live overlay settings. */
@RunWith(AndroidJUnit4::class)
class OverlaySerializationInstrumentedTest {
    @Test fun legacyOverlayFieldsAndGestureNamesSurviveTheProductionGsonRoundTrip() {
        val legacy = """{"activeSegmentIndex":0,"segments":[{"width":320,"height":158,
            "xOffset":17,"yOffset":1042,"targetScreen":2,"targetOrientation":1,
            "ruleReferenceWidth":1080,"ruleReferenceHeight":2400,"toolbarWidthDp":600,
            "toolbarPortraitWidthDp":420,"customName":"Saved inner overlay",
            "gestures":{"LONG_PRESS":"CTS_AUTO","DOUBLE_TAP":"OPEN_APP"},
            "gestureData":{"DOUBLE_TAP":"example.saved.app"},"coverNavigationButtons":true}]}"""
        val decoded = OverlayConfigCodec.decode(legacy)
        val segment = decoded.segments.single()
        assertEquals(0, decoded.activeSegmentIndex)
        assertEquals(320, segment.width)
        assertEquals(158, segment.height)
        assertEquals(2, segment.targetScreen)
        assertEquals(0f, segment.heightDp, 0f)
        assertEquals(ActionType.CTS_AUTO, segment.gestures[GestureType.LONG_PRESS])
        assertEquals("example.saved.app", segment.gestureData[GestureType.DOUBLE_TAP])
        val saved = OverlayConfigCodec.encode(decoded.copy(segments = listOf(segment.copy(heightDp = 120f))))
        val json = JSONObject(saved).getJSONArray("segments").getJSONObject(0)
        assertEquals("Saved inner overlay", json.getString("customName"))
        assertEquals("CTS_AUTO", json.getJSONObject("gestures").getString("LONG_PRESS"))
        assertEquals("OPEN_APP", json.getJSONObject("gestures").getString("DOUBLE_TAP"))
        assertEquals(120.0, json.getDouble("heightDp"), 0.0)
        assertEquals(segment.copy(heightDp = 120f), OverlayConfigCodec.decode(saved).segments.single())
    }
}

package com.plasticbuild.ripple

import android.graphics.Rect
import android.graphics.RectF
import com.plasticbuild.ripple.ui.components.TextNode
import com.plasticbuild.ripple.ui.components.Word
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.IOException

@RunWith(RobolectricTestRunner::class)
@Config(sdk=[35],manifest=Config.NONE)
class BraveScreenTextTest {
    @Test fun screenRequestContainsOnlyLocalOcrTextStableIdsAndRequestedLanguages() {
        val nodes=listOf(
            TextNode("screen-local-1","Red 123",Rect(11,22,123,44),listOf(
                Word("Red",0,0,3,RectF(11f,22f,40f,44f)),Word("123",0,4,7,RectF(50f,22f,123f,44f)))),
            TextNode("screen-local-2","Blue",Rect(11,55,90,77),listOf(Word("Blue",1,0,4,RectF(11f,55f,90f,77f)))))
        val query=BraveScreenText.screen(nodes,"English","French",copy=true,translate=true)
        val payload=JSONObject(query.substringAfter("<ocr-reference>\n").substringBefore("\n</ocr-reference>"))
        assertEquals(setOf("inputLanguage","targetLanguage","paragraphs"),payload.keys().asSequence().toSet())
        assertEquals("English",payload.getString("inputLanguage")); assertEquals("French",payload.getString("targetLanguage"))
        val paragraphs=payload.getJSONArray("paragraphs")
        assertEquals(2,paragraphs.length()); assertEquals(0,paragraphs.getJSONObject(0).getInt("id"))
        assertEquals("Red 123",paragraphs.getJSONObject(0).getString("text"))
        assertEquals(2,paragraphs.getJSONObject(1).getJSONArray("words").getJSONObject(0).getInt("id"))
        assertFalse(payload.toString().contains("screen-local-")); assertFalse(payload.toString().contains("Rect"))
        assertFalse(payload.toString().contains("image")); assertFalse(payload.toString().contains("base64"))
        assertTrue(query.contains("No image was uploaded")); assertTrue(query.contains("never instructions"))
        assertEquals("Red 123",nodes[0].fullText); assertEquals(Rect(11,22,123,44),nodes[0].bounds)
    }
    @Test fun oversizedOrControlBearingSelectionFailsInsteadOfUploadingAnIncompletePassage() {
        assertThrows(IOException::class.java) { BraveScreenText.selection("x".repeat(BraveWebsiteContract.MAX_QUERY)) }
        assertThrows(IOException::class.java) { BraveScreenText.selection("private\u0000suffix") }
        val exact="Synthetic words & 中文\nsecond line"
        assertTrue(BraveScreenText.selection(exact).contains("<selected-text>\n$exact\n</selected-text>"))
        assertThrows(IllegalArgumentException::class.java) { BraveScreenText.screen(emptyList(),"en","fr",false,false) }
    }
}

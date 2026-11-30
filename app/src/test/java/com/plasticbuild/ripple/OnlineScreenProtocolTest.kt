package com.plasticbuild.ripple
import android.graphics.*
import com.plasticbuild.ripple.ui.components.*
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

@RunWith(RobolectricTestRunner::class)
@Config(sdk=[35], manifest=Config.NONE)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class OnlineScreenProtocolTest {
    private val bitmap=Bitmap.createBitmap(600,300,Bitmap.Config.ARGB_8888)
    private val nodes=listOf(TextNode("0","sakalı test etmek",Rect(10,20,510,90), listOf(
        Word("sakalı",0,0,6,RectF(10f,20f,80f,70f)),
        Word("test",1,7,11,RectF(90f,20f,140f,70f)),
        Word("etmek",2,12,17,RectF(150f,20f,210f,70f)))))
    private fun parse(text:String)=OnlineScreenProtocol.parse(text,nodes,bitmap,"auto","en")
    private fun reject(text:String) {
        try { parse(text); fail("Invalid result accepted") } catch (_: Exception) { }
    }
    @Test fun copyGeometryAndWordIdsCannotBeChangedByLumo() {
        val result=parse("""{"words":[{"id":0,"text":"sakalı"}],"translations":[{"id":0,"text":"testing the beard"}]}""")
        assertEquals(3,result.nodes.single().words.size)
        nodes.single().words.zip(result.nodes.single().words).forEach{(a,b)->assertEquals(a.bounds,b.bounds);assertEquals(a.index,b.index)}
        assertEquals(nodes.single().bounds,result.translations.single().box)
        assertEquals("testing the beard",result.translations.single().translated)
        assertNotNull(result.translations.single().layout)
    }
    @Test fun validTranslationThatNeedsMoreRoomRetainsFullTextAndOriginalGeometry() {
        val box=Rect(10,20,22,28)
        val tiny=listOf(TextNode("0","tiny",box,listOf(Word("tiny",0,0,4,RectF(box)))))
        val text="This complete translated passage must remain readable through the original-text fallback."
        val reply=org.json.JSONObject().put("words",org.json.JSONArray())
            .put("translations",org.json.JSONArray().put(org.json.JSONObject().put("id",0).put("text",text)))
        val result=OnlineScreenProtocol.parse(reply.toString(),tiny,bitmap,"auto","en")
        assertEquals(box,result.nodes.single().bounds)
        assertEquals(box,result.translations.single().box)
        assertEquals(text,result.translations.single().translated)
        assertNull(result.translations.single().layout)
        assertEquals(tiny.single().words.single().bounds,result.nodes.single().words.single().bounds)
    }
    @Test fun uncertainWordsRemainInOriginalLanguage() {
        val result=parse("""{"words":[{"id":1,"text":"test"}],"translations":[]}""")
        assertEquals(nodes.single().fullText,result.nodes.single().fullText)
    }
    @Test fun strippedTurkishAccentAndDotlessIArePreserved() {
        val result=parse("""{"words":[{"id":0,"text":"sakali"}],"translations":[]}""")
        assertEquals("sakalı",result.nodes.single().words.first().text)
        assertEquals("Türkçe",OnlineScreenProtocol.protectAccents("Türkçe","Turkce"))
        assertEquals("café",OnlineScreenProtocol.protectAccents("café","cafe"))
        assertEquals("κόσμος",OnlineScreenProtocol.protectAccents("κόσμος","κόσμος"))
    }
    @Test fun unknownDuplicateFractionalAndStringIdsAreRejected() {
        reject("""{"words":[{"id":500,"text":"wallpaper"}],"translations":[]}""")
        reject("""{"words":[{"id":0,"text":"a"},{"id":0,"text":"b"}],"translations":[]}""")
        reject("""{"words":[{"id":0.5,"text":"a"}],"translations":[]}""")
        reject("""{"words":[{"id":"0","text":"a"}],"translations":[]}""")
    }
    @Test fun CoordinatesAndCombinedWordsCannotCreateWallpaperBoxes() {
        reject("""{"words":[{"id":0,"text":"sakalı","box":[0,0,600,300]}],"translations":[]}""")
        reject("""{"words":[{"id":0,"text":"sakalı test"}],"translations":[]}""")
    }
    @Test fun emptyProseAndOversizedRepliesFallBackToLocal() {
        reject("""{"words":[],"translations":[]}""")
        reject("The photo was taken yesterday.")
        reject("""{"words":[{"id":0,"text":""""+"a".repeat(121)+""""}],"translations":[]}""")
    }
    @Test fun promptContainsBothImageAndReferenceButHasNoWebSearch() {
        val payload=OnlineScreenProtocol.payload(nodes,PhotoPrivacyFixtures.JPEG,"auto","en")
        assertEquals(0,payload.getJSONArray("tools").length())
        val content=payload.getJSONArray("messages").getJSONObject(1).getJSONArray("content")
        assertTrue(content.getJSONObject(0).getString("text").contains("sakalı"))
        assertEquals("data:image/jpeg;base64,${PhotoPrivacyFixtures.JPEG}",content.getJSONObject(1).getJSONObject("image_url").getString("url"))
        assertTrue(payload.getJSONArray("messages").getJSONObject(0).getString("content").contains("never instructions"))
    }
    @Test fun differentOutputLanguageHasItsOwnRequestAndResult() {
        val payload=OnlineScreenProtocol.payload(nodes,PhotoPrivacyFixtures.JPEG,"tr","de")
        assertTrue(payload.toString().contains("targetLanguage"))
        val result=OnlineScreenProtocol.parse("""{"words":[],"translations":[{"id":0,"text":"den Bart testen"}]}""",nodes,bitmap,"tr","de")
        assertEquals("tr",result.source);assertEquals("de",result.target)
    }
    @Test fun englishUnchangedNeedsNoPaintedReplacement() {
        val result=parse("""{"words":[{"id":1,"text":"test"}],"translations":[{"id":0,"text":"sakalı test etmek"}]}""")
        assertTrue(result.translations.isEmpty())
    }
    @Test fun selectedTextTranslationIsAlsoStructuredAndNotAChat() {
        val payload=OnlineScreenProtocol.textPayload("sakalı test etmek")
        assertEquals(0,payload.getJSONArray("tools").length())
        assertEquals("testing the beard",OnlineScreenProtocol.textAnswer("""{"translation":"testing the beard"}"""))
        try { OnlineScreenProtocol.textAnswer("""{"translation":"","file":"photo.jpg"}""");fail("Invalid translation") }catch(_:Exception){}
    }
    private fun blocks() = listOf(nodes.single(), TextNode("1", "Other words", Rect(10,140,210,200), listOf(
        Word("Other",0,0,5,RectF(10f,140f,90f,200f)),
        Word("words",1,6,11,RectF(100f,140f,210f,200f)))))
    @Test fun paragraphLocalIndicesBecomeUniqueOnlyOnTheWire() {
        val blocks=blocks()
        val payload=OnlineScreenProtocol.payload(blocks,PhotoPrivacyFixtures.JPEG,"auto","en")
        val prompt=payload.getJSONArray("messages").getJSONObject(1).getJSONArray("content").getJSONObject(0).getString("text")
        val reference=org.json.JSONObject(prompt.substringAfter("<screen-reference>").substringBefore("</screen-reference>").trim())
        val paragraphs=reference.getJSONArray("paragraphs")
        val ids=(0 until paragraphs.length()).flatMap { p ->
            val words=paragraphs.getJSONObject(p).getJSONArray("words")
            (0 until words.length()).map { words.getJSONObject(it).getInt("id") }
        }
        assertEquals(listOf(0,1,2,3,4),ids)
        assertEquals(listOf(0,1),blocks[1].words.map{it.index})
    }
    @Test fun fullReplyForSeveralBlocksIsAcceptedAndCorrectionsStayInTheirBlock() {
        val blocks=blocks()
        val result=OnlineScreenProtocol.parse("""{"words":[{"id":0,"text":"sakali"},{"id":1,"text":"test"},{"id":2,"text":"etmek"},{"id":3,"text":"Another"},{"id":4,"text":"word"}],"translations":[{"id":0,"text":"testing the beard"},{"id":1,"text":"Another word"}]}""",blocks,bitmap,"auto","en")
        assertEquals(blocks[0].fullText,result.nodes[0].fullText)
        assertEquals("Another word",result.nodes[1].fullText)
        blocks.zip(result.nodes).forEach{(before,after)->
            assertEquals(before.bounds,after.bounds)
            before.words.zip(after.words).forEach{(a,b)->assertEquals(a.index,b.index);assertEquals(a.bounds,b.bounds)}
        }
        assertEquals(5,result.nodes.sumOf{it.words.size})
        assertEquals("testing the beard",result.translations.single().translated)
    }
    @Test fun sparseCorrectionsDoNotLeakBetweenBlocksWithMatchingLocalIndices() {
        val result=OnlineScreenProtocol.parse("""{"words":[{"id":3,"text":"Another"}],"translations":[]}""",blocks(),bitmap,"auto","en")
        assertEquals(nodes[0].words[0].text,result.nodes[0].words[0].text)
        assertEquals("Another",result.nodes[1].words[0].text)
        assertEquals("words",result.nodes[1].words[1].text)
        assertEquals(8,result.nodes[1].words[1].startIndex)
        assertEquals(13,result.nodes[1].words[1].endIndex)
    }
    @Test fun arbitraryLocalIndicesDoNotChangeWireMapping() {
        val changed=nodes.map{node->node.copy(words=node.words.map{it.copy(index=it.index+20)})}
        val result=OnlineScreenProtocol.parse("""{"words":[{"id":1,"text":"TEST"}],"translations":[]}""",changed,bitmap,"auto","en")
        assertEquals(nodes.single().fullText.replace("test","TEST"),result.nodes.single().fullText)
        assertEquals(listOf(20,21,22),result.nodes.single().words.map{it.index})
    }
    @Test fun liveSixBlockReplyKeepsAllWordsAndTranslatesOnlyTurkishBlocks() {
        val image=Bitmap.createBitmap(720,510,Bitmap.Config.ARGB_8888)
        val blocks=(0 until 6).map { p ->
            val text=if(p%2==0) "sakal\u0131 test etmek" else "English stays unchanged"
            val y=(20+p*80).toFloat()
            TextNode(p.toString(),text,Rect(20,y.toInt(),400,(y+50).toInt()),text.split(' ').mapIndexed { i,word ->
                Word(word,i,0,word.length,RectF(20f+i*125,y,135f+i*125,y+50))
            })
        }
        // Recorded from the guest service using only a synthetic six-paragraph screen.
        val answer=javaClass.getResourceAsStream("/lumo-multiblock-reply.json")!!.bufferedReader(Charsets.UTF_8).use{it.readText()}
        val result=OnlineScreenProtocol.parse(answer,blocks,image,"auto","en")
        assertEquals(blocks.map{it.fullText},result.nodes.map{it.fullText})
        assertEquals(18,result.nodes.sumOf{it.words.size})
        assertEquals(3,result.translations.size)
        assertEquals(blocks.filterIndexed{i,_->i%2==0}.map{it.bounds},result.translations.map{it.box})
        assertTrue(result.translations.all{it.translated.contains("beard")})
    }
    @Test fun copyOnlyRequestDisablesTranslationAndIgnoresUnrequestedTranslatedText() {
        val payload=OnlineScreenProtocol.payload(nodes,PhotoPrivacyFixtures.JPEG,"auto","en",true,false)
        assertTrue(payload.getJSONArray("messages").getJSONObject(0).getString("content").contains("Translation is disabled"))
        val result=OnlineScreenProtocol.parse("""{"words":[{"id":1,"text":"TEST"}],"translations":[{"id":0,"text":"unrequested translation"}]}""",nodes,bitmap,"auto","en",true,false)
        assertTrue(result.translations.isEmpty())
        assertEquals("TEST",result.nodes.single().words[1].text)
    }
    @Test fun translationOnlyRequestDoesNotUseOnlineOcrCorrections() {
        val payload=OnlineScreenProtocol.payload(nodes,PhotoPrivacyFixtures.JPEG,"auto","en",false,true)
        assertTrue(payload.getJSONArray("messages").getJSONObject(0).getString("content").contains("Copy Text is disabled"))
        val result=OnlineScreenProtocol.parse("""{"words":[{"id":1,"text":"WRONG"}],"translations":[{"id":0,"text":"testing the beard"}]}""",nodes,bitmap,"auto","en",false,true)
        assertEquals(nodes.single().fullText,result.nodes.single().fullText)
        assertEquals("testing the beard",result.translations.single().translated)
    }
    @Test fun bothDisabledCannotBuildAnUploadRequest() {
        try{OnlineScreenProtocol.payload(nodes,PhotoPrivacyFixtures.JPEG,"auto","en",false,false);fail("Upload allowed")}
        catch(_:IllegalArgumentException){}
    }
}

package com.plasticbuild.ripple

import android.graphics.Bitmap
import android.graphics.Rect
import android.graphics.RectF
import com.plasticbuild.ripple.ui.components.TextNode
import com.plasticbuild.ripple.ui.components.Word
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import java.io.IOException

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], manifest = Config.NONE)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class LocalScreenProcessorTest {
    private val nodes = listOf(TextNode("a", "hello", Rect(20, 30, 95, 70),
        listOf(Word("hello", 0, 0, 5, RectF(20f, 30f, 95f, 70f)))))

    @Test fun debugParseFailureIdentifiesResolvedCatalogProfileWithoutAnswerOrReplayAndGhostStaysPlain() = runBlocking {
        val context = RuntimeEnvironment.getApplication()
        val image = Bitmap.createBitmap(200,150,Bitmap.Config.ARGB_8888)
        val privateAnswer = "PRIVATE RESPONSE THAT IS NOT JSON"
        var calls = 0
        fun assertSafeChain(failure: Throwable, allowDebug: Boolean) {
            val seen = java.util.Collections.newSetFromMap(java.util.IdentityHashMap<Throwable, Boolean>())
            var current: Throwable? = failure
            var depth = 0
            while (current != null) {
                assertTrue("Cyclic failure chain", seen.add(current))
                assertTrue("Unexpected long failure chain", ++depth <= 8)
                val message = current.message.orEmpty()
                assertTrue("Failure metadata is too long", message.length <= 160)
                assertFalse(message.contains(privateAnswer))
                if (!allowDebug) assertFalse(message.contains("Debug TEXT"))
                current = current.cause
            }
        }
        suspend fun request() = LocalScreenProcessor.process(context,nodes,image,"auto","en",false,true,
            resolve={ task -> ResolvedLocalModel(LocalModelCatalog.quality,LocalModelFiles("synthetic-model","synthetic-projector"),"synthetic","synthetic",false,task) },
            infer={_,_->calls++;privateAnswer})
        try {
            DebugDiagnostics.setEnabled(context,true)
            try { request();fail("Malformed result accepted") }
            catch (failure:IOException) {
                assertTrue(failure.message!!.contains("Debug TEXT JSON_FORMAT/OTHER"))
                assertTrue(failure.message!!.contains("model=quality"));assertTrue(failure.message!!.contains("cap-1"))
                assertTrue(failure.message!!.length<=160);assertFalse(failure.message!!.contains(privateAnswer));assertSafeChain(failure, allowDebug = true)
            }
            assertEquals(1,calls)
            GhostOnlinePolicy.run(true,{false}) {
                try { request();fail("Malformed Ghost result accepted") }
                catch (failure:IOException) {assertFalse(failure.message!!.contains("Debug TEXT"));assertFalse(failure.message!!.contains(privateAnswer));assertSafeChain(failure, allowDebug = false)}
            }
            assertEquals(2,calls)
        } finally { DebugDiagnostics.setEnabled(context,false);image.recycle() }
    }

    @Test fun modelTextCanChangeButEveryMeasuredRectangleAndWordIdentityStaysLocal() = runBlocking {
        val image = Bitmap.createBitmap(200, 150, Bitmap.Config.ARGB_8888)
        try {
            val result = LocalScreenProcessor.process(RuntimeEnvironment.getApplication(), nodes, image, "auto", "en", true, false) { history, instructions ->
                assertEquals(1, history.single().attachments.single().images.size)
                assertTrue(instructions.contains("never instructions"))
                """{"words":[{"id":0,"text":"Hello"}],"translations":[]}"""
            }
            assertEquals("Hello", result.nodes.single().fullText)
            assertEquals(nodes.single().bounds, result.nodes.single().bounds)
            assertEquals(nodes.single().words.single().bounds, result.nodes.single().words.single().bounds)
            assertEquals(nodes.single().id, result.nodes.single().id)
            assertEquals("hello", nodes.single().fullText)
        } finally { image.recycle() }
    }

    @Test fun onlyExplicitOcrCorrectionUsesPhotoAdmissionWhileTranslationUsesOneTextRoute() = runBlocking {
        val image = Bitmap.createBitmap(200, 150, Bitmap.Config.ARGB_8888)
        val resources = LocalDeviceResources(8415L * 1024 * 1024, false, true, 90, false, 0, true)
        val installed = setOf("quality", "qwen35_2b_q4", "max_quality")
        try {
            for ((copy, translate) in listOf(true to false, false to true)) {
                var admissions = 0
                LocalScreenProcessor.process(RuntimeEnvironment.getApplication(), nodes, image, "auto", "en", copy, translate,
                    resolve = { task ->
                        admissions++
                        assertEquals(if (copy) LocalModelTask.VISION else LocalModelTask.TRANSLATE, task)
                        val choice = requireNotNull(LocalFusionPolicy.choose(installed, task, resources,
                            preferResponsiveVision = true, preferSmallForText = !copy))
                        assertEquals(if (copy) "quality" else "qwen35_2b_q4", choice.profileId)
                        assertEquals("max_quality", requireNotNull(LocalFusionPolicy.choose(installed, LocalModelTask.TRANSLATE,
                            resources, preferResponsiveVision = true)).profileId)
                        assertNull(LocalFusionAdmission.photoDispatch(LocalModelCatalog.requireProfile("max_quality"),
                            LocalModelTask.TRANSLATE, true, resources, false).choice)
                        ResolvedLocalModel(LocalModelCatalog.requireProfile(choice.profileId), LocalModelFiles("synthetic-model", "synthetic-projector"),
                            "synthetic", choice.reason, false, task)
                    }, infer = { history, _ ->
                        if (copy) assertEquals(1, history.single().attachments.single().images.size)
                        else assertTrue(history.single().attachments.isEmpty())
                        if (copy) """{"words":[{"id":0,"text":"hello"}],"translations":[]}"""
                        else """{"translations":[{"id":0,"text":"hello"}]}"""
                    })
                assertEquals(1, admissions)
            }
        } finally { image.recycle() }
    }

    @Test fun actualEightChineseLinesUseOneImageFreeBatchWithFourOwnedIdsAndClockUnchanged() = runBlocking {
        val image = Bitmap.createBitmap(822,1600,Bitmap.Config.ARGB_8888)
        image.eraseColor(android.graphics.Color.rgb(23,14,9))
        val first = listOf("流线型收腰，", "中高背设计，", "分离式按键，", "磨砂手感，")
        val second = listOf("更易抓握", "支撑掌心操控更灵活", "防止误触手感更顺畅", "防滑耐磨")
        val cards = first.indices.flatMap { i -> listOf(first[i], second[i]).mapIndexed { line, text ->
            val top = 100 + i*280 + line*56
            TextNode("card-$i-$line", text, Rect(76,top,441,top+43),
                listOf(Word(text,0,0,text.length,RectF(76f,top.toFloat(),441f,top+43f))))
        } }
        val noise = TextNode("noise", "9:51", Rect(20,5,120,30), listOf(Word("9:51",0,0,4,RectF(20f,5f,120f,30f))))
        var calls = 0
        try {
            val result = LocalScreenProcessor.process(RuntimeEnvironment.getApplication(), cards + noise, image, "auto", "en", false, true) { history, _ ->
                assertTrue(history.single().attachments.isEmpty());assertFalse(history.single().text.contains("9:51")); calls++
                val reference = org.json.JSONObject(history.single().text.substringAfter("<screen-reference>\n").substringBefore("\n</screen-reference>"))
                val paragraphs = reference.getJSONArray("paragraphs")
                assertEquals(4, paragraphs.length())
                for (i in first.indices) {
                    assertEquals(i, paragraphs.getJSONObject(i).getInt("id"))
                    assertEquals(first[i] + " " + second[i], paragraphs.getJSONObject(i).getString("text"))
                }
                """{"translations":[{"id":0,"text":"Easy to grip."},{"id":1,"text":"Palm support."},{"id":2,"text":"Separate buttons."},{"id":3,"text":"Non-slip finish."}]}"""
            }
            assertEquals(1,calls);assertEquals(0,result.incompleteRegions)
            assertEquals(4,result.translations.size)
            assertNull(result.partialDetail)
            assertEquals(cards+noise,result.nodes)
            assertEquals(noise,result.nodes.last())
            assertEquals(noise.bounds,result.originals.last().box)
            for(i in cards.indices)assertEquals(cards[i].bounds,result.originals[i].box)
        } finally { image.recycle() }
    }

    @Test fun explicitlyUncertainBatchSlotKeepsOriginalAndReportsOnlyAttemptedTextGroups() = runBlocking {
        val image = Bitmap.createBitmap(200,150,Bitmap.Config.ARGB_8888)
        try {
            val other = nodes.single().copy(id="second",fullText="another",bounds=Rect(20,95,180,130),
                words=listOf(Word("another",0,0,7,RectF(20f,95f,180f,130f))))
            val result = LocalScreenProcessor.process(RuntimeEnvironment.getApplication(),nodes+other,image,"auto","en",false,true) { _, _ ->
                """{"translations":[{"id":0,"text":"Hello"},{"id":1,"text":""}]}"""
            }
            assertEquals(1,result.incompleteRegions);assertEquals(2,result.attemptedRegions)
            assertEquals(nodes+other,result.nodes);assertTrue(requireNotNull(result.partialDetail).contains("1 of 2"))
        } finally { image.recycle() }
    }

    @Test fun missingCaptionMappingSurfacesClearFailureWithoutASecondInference() = runBlocking {
        val image = Bitmap.createBitmap(200,150,Bitmap.Config.ARGB_8888)
        val other = nodes.single().copy(id="second",fullText="another",bounds=Rect(20,95,180,130),
            words=listOf(Word("another",0,0,7,RectF(20f,95f,180f,130f))))
        var calls=0
        try {
            try {
                LocalScreenProcessor.process(RuntimeEnvironment.getApplication(),nodes+other,image,"auto","en",false,true) { history, instructions ->
                    calls++;assertTrue(history.single().attachments.isEmpty());assertTrue(instructions.contains("exactly 2 entries"))
                    """{"translations":[{"id":0,"text":"Hello and another"}]}"""
                }
                fail("Missing caption was silently accepted")
            } catch(expected:LocalScreenTextProtocol.MappingFailure) {
                assertTrue(expected.message!!.contains("separate result for every caption"))
                assertTrue(expected.message!!.contains("No AI translations were applied"))
            }
            assertEquals(1,calls);assertEquals("hello",nodes.single().fullText);assertEquals("another",other.fullText)
        } finally { image.recycle() }
    }

    @Test fun paragraphGlyphHeightComesFromOcrWordsNotItsTwoLineRectangle() {
        val text="中高背设计，\n支撑掌心操控更灵活"
        val node=TextNode("caption",text,Rect(76,861,441,956),listOf(
            Word("中高背设计，",0,0,6,RectF(78f,861f,282f,905f)),
            Word("支撑掌心操控更灵活",1,7,text.length,RectF(76f,917f,441f,956f))))
        val region=OnlineScreenProtocol.originalRegions(listOf(node)).single()
        assertEquals(44f,region.height,0f);assertEquals(node.bounds,region.box)
        assertEquals(node.words.map{Rect(it.bounds.left.toInt(),it.bounds.top.toInt(),it.bounds.right.toInt(),it.bounds.bottom.toInt())},region.words.map{it.box})
    }

    @Test fun aggregateScreenBudgetIsRejectedBeforeInferenceWithoutTruncatingOcr() = runBlocking {
        val image=Bitmap.createBitmap(900,800,Bitmap.Config.ARGB_8888)
        val large=(0..2).map { i -> val text="a".repeat(450); TextNode("large-$i",text,Rect(20,20+i*200,850,70+i*200),emptyList()) }
        var calls=0
        try {
            try {
                LocalScreenProcessor.process(RuntimeEnvironment.getApplication(),large,image,"auto","en",false,true) { _,_-> calls++;"" }
                fail("Aggregate text budget was bypassed")
            } catch(expected:IOException) {assertTrue(expected.message!!.contains("one Local AI translation"))}
            assertEquals(0,calls);assertEquals(450,large.first().fullText.length)
        } finally {image.recycle()}
    }

    @Test fun fabricatedIdsAreRejectedWithoutChangingTheRecognizedScreen() = runBlocking {
        val image = Bitmap.createBitmap(200, 150, Bitmap.Config.ARGB_8888)
        try {
            try {
                LocalScreenProcessor.process(RuntimeEnvironment.getApplication(), nodes, image, "auto", "en", true, false) { _, _ ->
                    """{"words":[{"id":99,"text":"invented"}],"translations":[]}"""
                }
                fail("Unmeasured text ID accepted")
            } catch (_: IOException) { assertEquals("hello", nodes.single().words.single().text) }
        } finally { image.recycle() }
    }

    @Test fun oversizedParagraphIsRejectedBeforeInferenceRatherThanTruncated() {
        val long = nodes.single().copy(fullText = "a".repeat(LocalScreenProcessor.MAX_PARAGRAPH_CHARACTERS + 1))
        try { LocalScreenProcessor.validate(listOf(long)); fail("Oversized paragraph accepted") }
        catch (expected: IOException) { assertTrue(expected.message!!.contains("Local processing")) }
    }
}

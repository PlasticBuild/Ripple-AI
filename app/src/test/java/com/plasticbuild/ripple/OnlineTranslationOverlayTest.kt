package com.plasticbuild.ripple

import android.graphics.*
import android.os.Looper
import com.plasticbuild.ripple.ui.components.*
import org.junit.*
import org.junit.Assert.*
import org.junit.runner.RunWith
import org.robolectric.*
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

@RunWith(RobolectricTestRunner::class)
@Config(sdk=[35], manifest=Config.NONE)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class OnlineTranslationOverlayTest {
    private val app get()=RuntimeEnvironment.getApplication()
    private val image=Bitmap.createBitmap(500,240,Bitmap.Config.ARGB_8888)
    private val source=listOf(TextNode("0","sakalı test etmek",Rect(10,30,410,70),listOf(
        Word("sakalı",0,0,6,RectF(10f,30f,100f,70f)),
        Word("test",1,7,11,RectF(110f,30f,200f,70f)),
        Word("etmek",2,12,17,RectF(210f,30f,410f,70f)))))
    private var processing:ScreenProcessing?=null
    private var session:ScreenTranslator.Session?=null
    @Before fun reset(){app.getSharedPreferences("circle_custom",0).edit().clear().commit()}
    @After fun close(){session?.close();processing?.close();Shadows.shadowOf(Looper.getMainLooper()).idle()}
    private fun open():ScreenTranslator.Session {
        ProcessingSettings.setPreferred(app,ProcessingMode.ONLINE)
        ProcessingSettings.setTranslationPreferred(app,ProcessingMode.ONLINE)
        val p=ScreenProcessing(app,image,{source},{true},{nodes,image,input,output->
            OnlineScreenProtocol.parse("""{"words":[{"id":0,"text":"sakalı"}],"translations":[{"id":0,"text":"testing the beard"}]}""",nodes,image,input,output)
        },{_,_->})
        processing=p;p.start();p.activateFeature(true);Shadows.shadowOf(Looper.getMainLooper()).idle()
        return ScreenTranslator.Session(app,image,Runnable{}).also{
            session=it
            val original=ScreenTranslator.Region(Rect(10,30,410,70),"sakalı test etmek")
            val local=ScreenTranslator.Region(original).apply{translated="local answer"}
            assertTrue(ScreenTranslator.prepareRegion(image,local,ScreenTranslator.RegionScratch()))
            it.localResults=listOf(local);it.localOriginals=listOf(original);it.displayProcessing()
        }
    }
    @Test fun lumoTranslationsUseExistingSelectableScreenOverlay() {
        val s=open()
        assertEquals("testing the beard",s.canvas.regions.single().translated)
        assertFalse(s.canvas.original)
        assertNotNull(s.canvas.regions.single().layout)
        s.canvas.find("beard")
        assertFalse(s.canvas.findMatches.isEmpty())
        assertEquals("sakalı test etmek",s.canvas.findOriginals.single().original)
    }
    @Test fun switchingReturnsCachedLocalResultWithoutStartingAnotherWorker() {
        val s=open();val cached=s.localResults.single()
        processing!!.select(ProcessingMode.LOCAL);Shadows.shadowOf(Looper.getMainLooper()).idle()
        assertSame(cached,s.canvas.regions.single())
        assertNull(s.worker)
        assertEquals("Local  ▾",s.modeButton.text.toString())
        processing!!.selectForFeature(ProcessingMode.ONLINE, true);Shadows.shadowOf(Looper.getMainLooper()).idle()
        assertEquals("testing the beard",s.canvas.regions.single().translated)
    }
    @Test fun unchangedProcessingStatusDoesNotClearASelection() {
        val s=open()
        s.canvas.start=1;s.canvas.end=4
        s.displayProcessing()
        assertEquals(1,s.canvas.start);assertEquals(4,s.canvas.end)
    }
    @Test fun dismissingTranslationDoesNotRecycleTheSourceOrStopCaptureProcessing() {
        val s=open();s.close()
        assertFalse(image.isRecycled)
        assertSame(processing,ScreenProcessing.current())
        assertNotNull(processing!!.result())
    }
    @Test fun completedMultiBlockReplyReplacesPreparingWithCopyAndTranslationResults() {
        val blocks=source+TextNode("1","Other words",Rect(10,130,410,170),listOf(
            Word("Other",0,0,5,RectF(10f,130f,200f,170f)),
            Word("words",1,6,11,RectF(210f,130f,410f,170f))))
        val reply=kotlinx.coroutines.CompletableDeferred<String>()
        ProcessingSettings.setPreferred(app,ProcessingMode.ONLINE)
        val p=ScreenProcessing(app,image,{blocks},{true},{nodes,image,input,output->
            OnlineScreenProtocol.parse(reply.await(),nodes,image,input,output)
        },{_,_->})
        processing=p;p.start();Shadows.shadowOf(Looper.getMainLooper()).idle()
        val s=ScreenTranslator.Session(app,image,Runnable{});session=s
        assertTrue(p.state.value.preparing)
        assertSame(blocks,p.copyNodes(blocks))
        reply.complete("""{"words":[{"id":0,"text":"sakali"},{"id":1,"text":"test"},{"id":2,"text":"etmek"},{"id":3,"text":"Another"},{"id":4,"text":"word"}],"translations":[{"id":0,"text":"testing the beard"},{"id":1,"text":"Another word"}]}""")
        Shadows.shadowOf(Looper.getMainLooper()).idle()
        assertFalse(p.state.value.preparing)
        assertNull(p.state.value.failure)
        assertEquals("Another word",p.copyNodes(blocks)[1].fullText)
        assertEquals(blocks[0].fullText,p.copyNodes(blocks)[0].fullText)
        assertEquals("testing the beard",s.canvas.regions.single().translated)
        assertEquals(android.view.View.GONE,s.status.visibility)
        s.canvas.find("beard");assertFalse(s.canvas.findMatches.isEmpty())
    }
    @Test fun partialReplyKeepsItsValidTranslationAndShowsAnExplicitRetryableNotice() {
        val other=TextNode("1","Other words",Rect(10,130,410,180),listOf(
            Word("Other",0,0,5,RectF(10f,130f,200f,180f)),Word("words",1,6,11,RectF(210f,130f,410f,180f))))
        val blocks=source+other
        var calls=0
        ProcessingSettings.setPreferred(app,ProcessingMode.ONLINE)
        ProcessingSettings.setTranslationPreferred(app,ProcessingMode.ONLINE)
        val p=ScreenProcessing(app,image,{blocks},{true},{nodes,image,input,output->
            calls++
            OnlineScreenProtocol.parse("""{"words":[{"id":0,"text":"sakalı"}],"translations":[{"id":0,"text":"testing the beard"}]}""",nodes,image,input,output)
        },{_,_->})
        processing=p;p.start();p.activateFeature(true);Shadows.shadowOf(Looper.getMainLooper()).idle()
        val s=ScreenTranslator.Session(app,image,Runnable{});session=s;s.displayProcessing()
        assertEquals(1,requireNotNull(p.currentResult()).incompleteRegions)
        assertTrue(requireNotNull(p.state.value.resultDetail).contains("1 of 2"))
        assertEquals(android.view.View.VISIBLE,s.status.visibility)
        assertTrue(s.status.text.toString().contains("Original text was kept"))
        assertEquals(android.view.View.VISIBLE,s.retry.visibility)
        assertEquals("testing the beard",s.canvas.regions.single().translated)
        assertEquals(other.bounds,requireNotNull(p.currentResult()).originals.last().box)
        val before=calls;s.displayProcessing();assertEquals(before,calls)
        p.retry();Shadows.shadowOf(Looper.getMainLooper()).idle()
        assertEquals(before+1,calls)
    }
    @Test fun disablingTranslationImmediatelyUsesPreparedLocalOverlay() {
        val s=open();val local=s.localResults.single()
        ProcessingSettings.setTranslationEnabled(app,false);Shadows.shadowOf(Looper.getMainLooper()).idle()
        assertSame(local,s.canvas.regions.single());assertEquals("Local  ▾",s.modeButton.text.toString())
        assertTrue(s.modeButton.isEnabled);assertNull(s.worker)
        assertTrue(processing!!.state.value.copyOnline)
        ProcessingSettings.setTranslationEnabled(app,true);Shadows.shadowOf(Looper.getMainLooper()).idle()
        assertSame(local,s.canvas.regions.single())
        assertEquals("Local  ▾",s.modeButton.text.toString())
        assertTrue(s.modeButton.isEnabled)
        processing!!.selectForFeature(ProcessingMode.ONLINE,true)
        Shadows.shadowOf(Looper.getMainLooper()).idle()
        assertEquals("testing the beard",s.canvas.regions.single().translated)
    }
    @Test fun disablingCopyDoesNotDisableOnlineTranslation() {
        val s=open()
        ProcessingSettings.setCopyEnabled(app,false);Shadows.shadowOf(Looper.getMainLooper()).idle()
        assertEquals("testing the beard",s.canvas.regions.single().translated)
        assertTrue(s.modeButton.isEnabled);assertFalse(processing!!.state.value.copyOnline)
        assertSame(source,processing!!.copyNodes(source))
    }
}

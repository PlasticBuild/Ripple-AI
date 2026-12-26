package com.plasticbuild.ripple

import android.graphics.Bitmap
import android.graphics.Color
import android.graphics.Rect
import android.text.Layout
import android.text.StaticLayout
import android.text.TextPaint
import android.view.MotionEvent
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk=[35], manifest=Config.NONE)
class ScreenTranslationCaptureZoomTest {
    private fun touch(view: ScreenTranslator.Overlay, action:Int, x:Float,y:Float) {
        val event=MotionEvent.obtain(0,20,action,x,y,0)
        try{assertTrue(view.onTouchEvent(event))}finally{event.recycle()}
    }
    private fun fingers(view:ScreenTranslator.Overlay,action:Int,vararg points:Pair<Int,Pair<Float,Float>>) {
        val properties=points.map{(id,_)->MotionEvent.PointerProperties().apply{this.id=id;toolType=MotionEvent.TOOL_TYPE_FINGER}}.toTypedArray()
        val coords=points.map{(_,p)->MotionEvent.PointerCoords().apply{x=p.first;y=p.second;pressure=1f;size=1f}}.toTypedArray()
        val event=MotionEvent.obtain(0,20,action,points.size,properties,coords,0,0,1f,1f,0,0,android.view.InputDevice.SOURCE_TOUCHSCREEN,0)
        try{assertTrue(view.onTouchEvent(event))}finally{event.recycle()}
    }
    private inline fun fixture(block:(ScreenTranslator.Overlay,ScreenTranslator.Region)->Unit) {
        val bitmap=Bitmap.createBitmap(400,800,Bitmap.Config.ARGB_8888)
        val view=ScreenTranslator.Overlay(RuntimeEnvironment.getApplication(),bitmap)
        val region=ScreenTranslator.Region(Rect(50,100,150,200),"Synthetic source")
        view.regions.add(region);view.layout(0,0,400,800)
        try{block(view,region)}finally{view.effects.close();bitmap.recycle()}
    }
    @Test fun unpaintedRegionNeedsAValidFinalSingleFingerTap()=fixture {view,_->
        var requests=0;view.fullTranslation=java.util.function.Consumer{requests++}
        touch(view,MotionEvent.ACTION_DOWN,100f,150f)
        assertEquals("Nothing should run before a second finger could join",0,requests)
        touch(view,MotionEvent.ACTION_UP,300f,500f)
        assertEquals("Distant UP without MOVE is not a tap",0,requests)
        touch(view,MotionEvent.ACTION_DOWN,100f,150f);touch(view,MotionEvent.ACTION_UP,100f,150f)
        assertEquals(1,requests)
    }
    @Test fun replacedRegionCannotReceiveThePendingTap()=fixture {view,region->
        var requests=0;view.fullTranslation=java.util.function.Consumer{requests++}
        touch(view,MotionEvent.ACTION_DOWN,100f,150f)
        view.regions.clear();view.regions.add(ScreenTranslator.Region(Rect(region.box),"Replacement"))
        touch(view,MotionEvent.ACTION_UP,100f,150f);assertEquals(0,requests)
    }
    @Test fun transformedTapHitsOriginalRegionAndResizeRetiresPendingTap()=fixture {view,region->
        var requests=0;view.fullTranslation=java.util.function.Consumer{assertSame(region,it);requests++}
        view.zoom.gesture(100f,150f,180f,250f,2f)
        val x=view.zoom.viewX(100f);val y=view.zoom.viewY(150f)
        touch(view,MotionEvent.ACTION_DOWN,x,y);touch(view,MotionEvent.ACTION_UP,x,y)
        assertEquals(1,requests)
        touch(view,MotionEvent.ACTION_DOWN,x,y);view.layout(0,0,800,400)
        touch(view,MotionEvent.ACTION_UP,x,y);assertEquals(1,requests)
    }
    @Test fun pinchOnOriginalOrUnpaintedRegionDoesNotLaunchTranslation()=fixture {view,_->
        var requests=0;view.fullTranslation=java.util.function.Consumer{requests++}
        for(original in listOf(false,true)) {
            view.original=original;view.zoom.reset()
            fingers(view,MotionEvent.ACTION_DOWN,0 to (80f to 130f))
            fingers(view,MotionEvent.ACTION_POINTER_DOWN or (1 shl 8),0 to (80f to 130f),1 to (120f to 170f))
            fingers(view,MotionEvent.ACTION_MOVE,0 to (40f to 90f),1 to (160f to 210f))
            fingers(view,MotionEvent.ACTION_POINTER_UP or (1 shl 8),0 to (40f to 90f),1 to (160f to 210f))
            fingers(view,MotionEvent.ACTION_MOVE,0 to (100f to 150f))
            fingers(view,MotionEvent.ACTION_UP,0 to (100f to 150f))
            assertEquals(3f,view.zoom.zoom,.001f);assertEquals(0,requests)
        }
    }
    @Test fun exportIgnoresDisplayZoom()=fixture {view,region->
        val paint=TextPaint().apply{textSize=20f;color=Color.WHITE}
        region.translated="Synthetic translation";region.background=Color.BLUE
        region.layout=StaticLayout.Builder.obtain(region.translated,0,region.translated.length,paint,100)
            .setAlignment(Layout.Alignment.ALIGN_NORMAL).build()
        region.inkHeight=region.layout.height.toFloat()
        val before=view.renderedImage()
        view.zoom.gesture(100f,150f,180f,250f,3f)
        val after=view.renderedImage()
        try {
            assertEquals(400,after.width);assertEquals(800,after.height)
            assertTrue("Export pixels remain image-space, not a zoomed viewport screenshot",before.sameAs(after))
        }finally{before.recycle();after.recycle()}
    }
    private fun selectable(view: ScreenTranslator.Overlay, region: ScreenTranslator.Region) {
        val paint = TextPaint().apply { textSize = 20f }
        region.translated = "Blue square"
        region.layout = StaticLayout.Builder.obtain(region.translated, 0, region.translated.length, paint, 100).build()
        region.inkHeight = region.layout.height.toFloat()
        view.snapshot(); view.start = 0; view.end = 4
        view.toolbarPosition = CaptureToolbarPosition.forCapture(view.image)
        view.copyBubble.set(50f, 600f, 314f, 648f)
    }
    @Test fun translationBubbleSwipePreservesSelectionAndNeverInvokesItsAction() = fixture { view, region ->
        selectable(view, region)
        var searches = 0; view.search = java.util.function.Consumer { searches++ }
        touch(view, MotionEvent.ACTION_DOWN, 180f, 624f)
        touch(view, MotionEvent.ACTION_MOVE, 180f, 400f)
        touch(view, MotionEvent.ACTION_UP, 180f, 400f)
        assertTrue(view.toolbarPosition.atTop); assertEquals(0, view.start); assertEquals(4, view.end)
        assertEquals(0, searches); assertEquals(1f, view.zoom.zoom, .001f)
        view.copyBubble.set(50f, 200f, 314f, 248f)
        touch(view, MotionEvent.ACTION_DOWN, 180f, 224f); touch(view, MotionEvent.ACTION_UP, 180f, 224f)
        assertEquals(1, searches); assertEquals(-1, view.start)
    }
    @Test fun translationBubbleSecondPointerAndHorizontalDragCannotClickOrDock() = fixture { view, region ->
        selectable(view, region)
        var searches = 0; view.search = java.util.function.Consumer { searches++ }
        fingers(view, MotionEvent.ACTION_DOWN, 0 to (180f to 624f))
        fingers(view, MotionEvent.ACTION_POINTER_DOWN or (1 shl 8), 0 to (180f to 624f), 1 to (220f to 624f))
        fingers(view, MotionEvent.ACTION_POINTER_UP or (1 shl 8), 0 to (180f to 624f), 1 to (220f to 624f))
        fingers(view, MotionEvent.ACTION_UP, 0 to (180f to 300f))
        assertFalse(view.toolbarPosition.atTop); assertEquals(0, searches); assertEquals(0, view.start)
        touch(view, MotionEvent.ACTION_DOWN, 150f, 624f); touch(view, MotionEvent.ACTION_UP, 200f, 624f)
        assertEquals(0, searches); assertEquals(0, view.start)
    }


    @Test fun crossingTranslationHandlesNeverSplitsAUserVisibleCharacter() = fixture { view, region ->
        selectable(view,region)
        for (cluster in listOf("\uD83D\uDE80", "e\u0301", "\uD83D\uDC69\u200D\uD83D\uDCBB")) {
            region.translated = "A"+cluster+"Z"
            view.snapshot()
            val left=1
            val right=left+cluster.length
            view.start=left;view.end=right
            view.drag=1
            view.moveSelectionHandle(region.translated.length)
            assertEquals(cluster,view.selectionText.substring(view.start,view.end))
            view.start=left;view.end=right
            view.drag=2
            view.moveSelectionHandle(0)
            assertEquals(cluster,view.selectionText.substring(view.start,view.end))
            view.moveSelectionHandle(region.translated.length)
            assertEquals(cluster+"Z",view.selectionText.substring(view.start,view.end))
        }
    }
}

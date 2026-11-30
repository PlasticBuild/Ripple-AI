package com.plasticbuild.ripple.ui
import android.graphics.Bitmap
import android.graphics.Rect
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.gestures.detectDragGestures
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path

import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.unit.dp
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import com.plasticbuild.ripple.FeedbackHaptics
@Composable
internal fun SelectionCanvas(image:Bitmap,selection:Rect?,accent:Color,onSelected:(Rect)->Unit,enabled:Boolean=true){
 val context=LocalContext.current
 val drawingFeedback=remember(context){FeedbackHaptics.createDrawingFeedback(context)}
 val lifecycle=LocalLifecycleOwner.current.lifecycle
 DisposableEffect(drawingFeedback,lifecycle,image){
  val observer=LifecycleEventObserver{_,event->if(event==Lifecycle.Event.ON_PAUSE||event==Lifecycle.Event.ON_STOP)drawingFeedback.stop()}
  lifecycle.addObserver(observer)
  onDispose{lifecycle.removeObserver(observer);drawingFeedback.stop()}
 }
 val points=remember{mutableStateListOf<Offset>()}
 var viewportSize by remember(image){mutableStateOf(IntSize.Zero)}
 var draft by remember{mutableStateOf<Rect?>(null)}
 var corner by remember{mutableIntStateOf(-1)}
 val currentSelection by rememberUpdatedState(selection)
 val selected by rememberUpdatedState(onSelected)
 val selectionEnabled by rememberUpdatedState(enabled)
 LaunchedEffect(enabled){if(!enabled){drawingFeedback.stop();points.clear();draft=null;corner=-1}}
 val density=LocalDensity.current.density
 val zoom=LocalCaptureZoom.current
 val currentZoom by rememberUpdatedState(zoom)
 val painter=remember(density,zoom){SelectionOutlinePainter(density/zoom)}
 val path=remember(image){Path()}
 Canvas(Modifier.fillMaxSize().onSizeChanged{viewportSize=it}.pointerInput(image,enabled,viewportSize){
  if(!enabled||viewportSize.width<=0||viewportSize.height<=0)return@pointerInput
  val geometry=com.plasticbuild.ripple.CaptureImageGeometry(image.width,image.height,size.width.toFloat(),size.height.toFloat())
  fun bitmapX(x:Float)=geometry.imageX(x)
  fun bitmapY(y:Float)=geometry.imageY(y)
  try{detectDragGestures(onDragStart={start->
   drawingFeedback.stop();points.clear();draft=null;corner=-1
   currentSelection?.let{rect->
    val left=geometry.viewX(rect.left);val right=geometry.viewX(rect.right)
    val top=geometry.viewY(rect.top);val bottom=geometry.viewY(rect.bottom)
    val handles=listOf(Offset(left,top),Offset(right,top),Offset(left,bottom),Offset(right,bottom))
    val nearest=handles.indices.minByOrNull{(handles[it]-start).getDistance()}
    if(nearest!=null&&(handles[nearest]-start).getDistance()<=32.dp.toPx()/currentZoom){corner=nearest;draft=Rect(rect)}
   }
   if(corner<0){points.add(start);drawingFeedback.start()}
  },onDragCancel={drawingFeedback.stop();points.clear();corner=-1;draft=null},onDragEnd={
   drawingFeedback.stop()
   val chosen=if(corner>=0)draft else if(points.size>1){
    val left=bitmapX(points.minOf{it.x}).coerceAtMost(image.width-1)
    val top=bitmapY(points.minOf{it.y}).coerceAtMost(image.height-1)
    Rect(left,top,bitmapX(points.maxOf{it.x}).coerceAtLeast(left+1),bitmapY(points.maxOf{it.y}).coerceAtLeast(top+1))
   }else null
   points.clear();corner=-1;draft=null
   if(selectionEnabled&&chosen!=null&&chosen.width()>1&&chosen.height()>1)selected(chosen)
  }){change,_->
   change.consume()
   if(corner>=0){
    val old=draft?:return@detectDragGestures
    val x=bitmapX(change.position.x);val y=bitmapY(change.position.y)
    val minWidth=minOf(8,image.width);val minHeight=minOf(8,image.height)
    val next=Rect(old)
    if(corner==0||corner==2)next.left=x.coerceAtMost((old.right-minWidth).coerceAtLeast(0)) else next.right=x.coerceAtLeast((old.left+minWidth).coerceAtMost(image.width))
    if(corner==0||corner==1)next.top=y.coerceAtMost((old.bottom-minHeight).coerceAtLeast(0)) else next.bottom=y.coerceAtLeast((old.top+minHeight).coerceAtMost(image.height))
    draft=next
   }else if(points.size<2048)points.add(change.position)
  }}finally{drawingFeedback.stop();points.clear();corner=-1;draft=null}
 }){
  if(size.width<=0f||size.height<=0f)return@Canvas
  // Selection remains clear and steady while the user reads, drags or edits it.
  val strength=1f
  if(points.size>1){
   path.reset();path.moveTo(points.first().x,points.first().y)
   for(i in 1 until points.size)path.lineTo(points[i].x,points[i].y)
   painter.path(this,path,accent,strength)
  }
  (draft?:selection)?.let{rect->
   val geometry=com.plasticbuild.ripple.CaptureImageGeometry(image.width,image.height,size.width,size.height)
   val left=geometry.viewX(rect.left);val right=geometry.viewX(rect.right)
   val top=geometry.viewY(rect.top);val bottom=geometry.viewY(rect.bottom)
   painter.rectangle(this,Offset(left,top),Size(right-left,bottom-top),accent,strength)
   listOf(Offset(left,top),Offset(right,top),Offset(left,bottom),Offset(right,bottom)).forEach{drawCircle(accent,5.dp.toPx()/zoom,it)}
  }
 }
}

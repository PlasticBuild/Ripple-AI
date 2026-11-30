package com.plasticbuild.ripple;

import android.graphics.*;
import android.view.View;
import java.util.*;

/** Word-local shapes; a frame never mixes a replaced OCR list with old selection indices. */
public final class CopyHighlights {
 private CopyHighlights(){}
 private static RectF wordBounds(Object word){
  if(word==null)return null;
  try{
   Object value=word instanceof OcrWord?((OcrWord)word).bounds():null;if(!(value instanceof RectF))return null;
   RectF box=(RectF)value;
   if(!finite(box.left)||!finite(box.top)||!finite(box.right)||!finite(box.bottom)||box.right<=box.left||box.bottom<=box.top)return null;
   return box;
  }catch(IllegalArgumentException e){return null;}
 }
 private static boolean finite(float value){return !Float.isNaN(value)&&!Float.isInfinite(value);}
 public static List<?> snapshot(List<?> words){
  if(words==null)return Collections.emptyList();
  // Copy once. Reject incomplete data rather than changing selection index positions.
  Object[] values=words.toArray();
  for(Object value:values)if(wordBounds(value)==null)return Collections.emptyList();
  return Arrays.asList(values);
 }
 public static Path path(View view,List<?> words){
  Path path=new Path();int[] origin=new int[2];view.getLocationOnScreen(origin);
  float density=view.getResources().getDisplayMetrics().density;
  float radius=4*density;
  for(Object word:words){
   RectF source=wordBounds(word);if(source==null)continue;
   RectF box=new RectF(source);box.offset(-origin[0],-origin[1]);
   float padding=Math.min(2*density,Math.min(box.width(),box.height())*.10f);
   box.inset(-padding,-padding);
   path.addRoundRect(box,radius,radius,Path.Direction.CW);
  }
  return path;
 }
 public static void draw(Canvas canvas,View view,List<?> words,Paint paint){
  // One CLEAR operation for the word contours avoids hundreds of separate layer clears.
  if(!words.isEmpty())canvas.drawPath(path(view,words),paint);
 }
}

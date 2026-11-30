package com.plasticbuild.ripple;

import android.graphics.Bitmap;
import android.graphics.Rect;
import com.google.mlkit.vision.text.Text;
import java.util.*;

/** Conservative Latin-first shortcut shared by Copy Text and screen Translate.
 * Successful English recognition alone does not rule out unread foreign text.
 * Any low-confidence result or unexplained image detail keeps the full scan.
 */
public final class OcrFastPath {
 private OcrFastPath(){}

 public static boolean useLatinOnly(Bitmap image,Text latin){
  if(image==null || image.isRecycled() || latin==null || Thread.currentThread().isInterrupted())return false;
  try{
   int width=image.getWidth(),height=image.getHeight();
   // Keep work bounded without rescaling away small minority-language glyphs.
   if(width<3 || height<3 || width>8192 || height>8192 || (long)width*height>16000000)return false;
   List<Rect> boxes=new ArrayList<>();int letters=0;
   for(Text.TextBlock block:latin.getTextBlocks())for(Text.Line line:block.getLines()){
    if(line.getElements().isEmpty())return false;
    for(Text.Element element:line.getElements()){
     String text=element.getText();Rect box=element.getBoundingBox();
     if(text==null || text.trim().isEmpty() || box==null || box.isEmpty())return false;
     float confidence=element.getConfidence();if(Float.isNaN(confidence))confidence=line.getConfidence();
     if(Float.isNaN(confidence) || confidence<.90f || confidence>1)return false;
     if(box.left<0 || box.top<0 || box.right>width || box.bottom>height)return false;
     int count=0;
     for(int i=0;i<text.length();){
      int cp=text.codePointAt(i);i+=Character.charCount(cp);
      if(Character.isLetter(cp)){
       if(Character.UnicodeScript.of(cp)!=Character.UnicodeScript.LATIN)return false;
       count++;
      }else if(Character.getType(cp)==Character.OTHER_SYMBOL || cp==0xfffd)return false;
     }
     letters+=count;
     // Do not mask a paragraph-sized rectangle as though it were one word.
     if(box.height()>height/4 || box.width()>Math.max(32,text.codePointCount(0,text.length())*box.height()*2L))return false;
     int pad=Math.max(1,Math.min(3,box.height()/12));
     boxes.add(new Rect(Math.max(0,box.left-pad),Math.max(0,box.top-pad),Math.min(width,box.right+pad),Math.min(height,box.bottom+pad)));
     if(boxes.size()>3000)return false;
    }
   }
   if(letters<12 || boxes.size()<2)return false;
   return noUnexplainedEdges(image,width,height,boxes);
  }catch(RuntimeException e){
   // Hardware-only/recycled/unreadable bitmaps cannot establish coverage.
   return false;
  }
 }

 private static boolean noUnexplainedEdges(Bitmap image,int width,int height,List<Rect> boxes){
  // Only two pixel rows and a coverage row are held, even on an unfolded screen.
  List<Rect> starts=new ArrayList<>(boxes),ends=new ArrayList<>(boxes);
  Collections.sort(starts,(a,b)->Integer.compare(a.top,b.top));
  Collections.sort(ends,(a,b)->Integer.compare(a.bottom,b.bottom));
  int[] coverage=new int[width],previous=new int[width],current=new int[width];
  int start=0,end=0,unexplained=0;
  for(int y=0;y<height;y++){
   if(Thread.currentThread().isInterrupted())return false;
   while(start<starts.size() && starts.get(start).top==y){Rect b=starts.get(start++);for(int x=b.left;x<b.right;x++)coverage[x]++;}
   while(end<ends.size() && ends.get(end).bottom==y){Rect b=ends.get(end++);for(int x=b.left;x<b.right;x++)coverage[x]--;}
   image.getPixels(current,0,width,0,y,width,1);
   for(int x=0;x<width;x++)if(coverage[x]==0){
    // Look at RGB, so equal-luminance colored text is not treated as blank.
    if(x>0 && contrast(current[x],current[x-1]) || y>0 && contrast(current[x],previous[x])){
     if(++unexplained>=4)return false;
    }
   }
   int[] swap=previous;previous=current;current=swap;
  }
  return true;
 }

 private static boolean contrast(int a,int b){
  return Math.abs(((a>>16)&255)-((b>>16)&255))>=8 || Math.abs(((a>>8)&255)-((b>>8)&255))>=8 || Math.abs((a&255)-(b&255))>=8;
 }
}

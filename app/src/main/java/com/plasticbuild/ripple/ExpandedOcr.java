package com.plasticbuild.ripple;

import android.content.Context;
import android.graphics.Bitmap;
import android.graphics.Rect;
import java.io.File;
import java.io.IOException;
import com.googlecode.tesseract.android.TessBaseAPI;
import com.googlecode.tesseract.android.ResultIterator;
import java.util.*;
import java.util.concurrent.locks.ReentrantLock;

/** Additional local script readers shared by Copy Text and screen Translate. */
public final class ExpandedOcr {
 private static final ReentrantLock nativeScan=new ReentrantLock();
 private static final Character.UnicodeScript[] SCRIPTS={Character.UnicodeScript.ARABIC,Character.UnicodeScript.CYRILLIC,Character.UnicodeScript.BENGALI,Character.UnicodeScript.GREEK,Character.UnicodeScript.GUJARATI,Character.UnicodeScript.HEBREW,Character.UnicodeScript.GEORGIAN,Character.UnicodeScript.KANNADA,Character.UnicodeScript.TAMIL,Character.UnicodeScript.TELUGU,Character.UnicodeScript.THAI};
 static final class Row {
  final String text;final Rect box;final float confidence;final int block,script;
  final List<CopyOcr.Candidate> words;
  Row(String text,Rect box,float confidence,int block,int script,List<CopyOcr.Candidate> words){this.text=text;this.box=new Rect(box);this.confidence=confidence;this.block=block;this.script=script;this.words=words;}
 }
 private ExpandedOcr(){}

 /** One full-image discovery pass, then only the discovered scripts' text regions. */
 static List<Row> read(Context caller,Bitmap bitmap)throws Exception{
  Context app=caller.getApplicationContext();if(app==null)throw new IOException("No OCR application context");
  File data=OcrModels.install(app);
  nativeScan.lockInterruptibly();
  try{
   OcrModels.interrupted();
   long deadline=android.os.SystemClock.elapsedRealtime()+90000;
   StringBuilder languages=new StringBuilder("eng");
   for(int i=0;i<SCRIPTS.length;i++)languages.append('+').append(OcrModels.NAMES[i]);
   List<Row> discovered;
   try(Reader reader=new Reader(data,languages.toString(),bitmap,11)){
    discovered=reader.recognize(null,deadline);
   }
   List<Row> result=new ArrayList<>(discovered.size());
   Map<Integer,List<Row>> byScript=new LinkedHashMap<>();
   for(Row row:discovered){
    if(row.script<5 || row.confidence<.45f)continue;
    byScript.computeIfAbsent(row.script,k->new ArrayList<>()).add(row);
   }
   for(Map.Entry<Integer,List<Row>> group:byScript.entrySet()){
    OcrModels.interrupted();
    try(Reader reader=new Reader(data,OcrModels.NAMES[group.getKey()-5],bitmap,7)){
     for(Row initial:group.getValue()){
      OcrModels.interrupted();if(android.os.SystemClock.elapsedRealtime()>=deadline)throw new IOException("Additional OCR timed out");
      int padding=Math.max(8,initial.box.height()/3);
      Rect region=new Rect(Math.max(0,initial.box.left-padding),Math.max(0,initial.box.top-padding),Math.min(bitmap.getWidth(),initial.box.right+padding),Math.min(bitmap.getHeight(),initial.box.bottom+padding));
      List<Row> refined=reader.recognize(region,deadline);
      // Discovery is only a proposal: a failed crop reread cannot validate it.
      if(refined.size()!=1)continue;
      Row confirmed=refined.get(0);
      if(confirmed.script!=initial.script || confirmed.confidence<.60f
          || !OcrAcceptance.confirmed(initial.text,confirmed.text,initial.script))continue;
      Row chosen=prefer(confirmed,initial)?confirmed:initial;
      List<CopyOcr.Candidate> words=new ArrayList<>();
      List<CopyOcr.Candidate> assembled=chosen.script==15?mergeThaiMarks(chosen.words,confirmed.confidence):chosen.words;
      for(CopyOcr.Candidate word:assembled){
       if(OcrAcceptance.word(word.text,word.confidence,confirmed.confidence,word.script,chosen.words.size())){
        if(OcrAcceptance.available(confirmed.confidence)){float quality=Math.min(OcrAcceptance.confidence(word.confidence,confirmed.confidence),confirmed.confidence);word=new CopyOcr.Candidate(word.text,word.box,CopyOcr.score(word.text,quality,word.script),word.script,word.confidence);}
        words.add(word);
       }
      }
      if(words.isEmpty())continue;
      Rect box=new Rect(words.get(0).box);for(CopyOcr.Candidate word:words)box.union(word.box);
      result.add(new Row(CopyOcr.lineText(words),box,confirmed.confidence,initial.block,chosen.script,words));
     }
    }
   }
   return result;
  }finally{nativeScan.unlock();}
 }

 private static boolean prefer(Row refined,Row initial){
  if(refined.script!=initial.script || refined.confidence<.45f)return false;
  int oldCount=nativeCount(initial.text,initial.script),newCount=nativeCount(refined.text,initial.script);
  if(newCount<Math.max(1,oldCount*.80f))return false;
  if(refined.box.width()<initial.box.width()*.70f)return false;
  // More complete native-script coverage can correct Latin-looking fragments.
  return newCount>oldCount || refined.confidence>=Math.min(.65f,initial.confidence-.10f);
 }

 static int script(int cp){
  Character.UnicodeScript value=Character.UnicodeScript.of(cp);
  for(int i=0;i<SCRIPTS.length;i++)if(value==SCRIPTS[i])return i+5;
  return -1;
 }
 static int dominant(String text){
  int[] count=new int[SCRIPTS.length];int best=-1,total=0;
  for(int i=0;i<text.length();){int cp=text.codePointAt(i);i+=Character.charCount(cp);if(!Character.isLetter(cp))continue;total++;int script=script(cp);if(script>=5)count[script-5]++;}
  for(int i=0;i<count.length;i++)if(count[i]>0 && (best<0 || count[i]>count[best]))best=i;
  return best>=0 && count[best]>=Math.max(1,total*.20f)?best+5:-1;
 }
 private static int nativeCount(String text,int script){int count=0;for(int i=0;i<text.length();){int cp=text.codePointAt(i);i+=Character.charCount(cp);if(Character.isLetter(cp) && script(cp)==script)count++;}return count;}

 static List<CopyOcr.Candidate> mergeThaiMarks(List<CopyOcr.Candidate> words,float lineConfidence){
  List<CopyOcr.Candidate> result=new ArrayList<>(words.size());
  for(CopyOcr.Candidate mark:words){
   if(mark.script==15&&thaiOnly(mark.text,true)&&!result.isEmpty()){
    CopyOcr.Candidate previous=result.get(result.size()-1);String text=previous.text;int base=-1;
    if(previous.script==15&&thaiOnly(text,false))for(int at=text.length();at>0;){int cp=text.codePointBefore(at);at-=Character.charCount(cp);if(Character.getType(cp)!=Character.NON_SPACING_MARK){base=cp;break;}}
    Rect left=previous.box,right=mark.box;
    if(base>=0x0e01&&base<=0x0e2e&&!left.isEmpty()&&!right.isEmpty()&&right.left>=left.left&&(long)right.left-left.right<=Math.max(3f,Math.max(left.height(),right.height())*.55f)&&right.top<left.bottom&&right.bottom>left.top&&OcrAcceptance.available(previous.confidence)&&OcrAcceptance.available(mark.confidence)&&OcrAcceptance.word(text,previous.confidence,lineConfidence,15,words.size())){
     float confidence=Math.min(previous.confidence,mark.confidence);String merged=text+mark.text;
     if(OcrAcceptance.word(merged,confidence,lineConfidence,15,words.size())){Rect bounds=new Rect(left);bounds.union(right);result.set(result.size()-1,new CopyOcr.Candidate(merged,bounds,CopyOcr.score(merged,confidence,15),15,confidence));continue;}
    }
   }
   result.add(mark);
  }
  return result;
 }
 private static boolean thaiOnly(String text,boolean marks){
  if(text.isEmpty())return false;
  for(int at=0;at<text.length();){int cp=text.codePointAt(at);at+=Character.charCount(cp);if(script(cp)!=15||marks&&Character.getType(cp)!=Character.NON_SPACING_MARK||!marks&&!Character.isLetter(cp)&&Character.getType(cp)!=Character.NON_SPACING_MARK)return false;}
  return true;
 }

 private static final class Reader implements AutoCloseable {
  TessBaseAPI api;
  final Thread owner=Thread.currentThread();
  long deadline=Long.MAX_VALUE;
  Reader(File data,String languages,Bitmap source,int mode)throws Exception{
   api=new TessBaseAPI(progress->{if(owner.isInterrupted() || android.os.SystemClock.elapsedRealtime()>=deadline){TessBaseAPI current=api;if(current!=null)current.stop();}});
   try{
    if(!api.init(data.getAbsolutePath(),languages))throw new IOException("Could not load bundled OCR readers");
    api.setPageSegMode(mode);api.setImage(source);
   }catch(Exception | LinkageError e){close();throw e;}
  }
  List<Row> recognize(Rect region,long deadline)throws Exception{
   this.deadline=deadline;
   if(region!=null)api.setRectangle(region);
   // Public interruptible recognition path: progress checks stop obsolete work.
   api.getHOCRText(0);OcrModels.interrupted();
   if(android.os.SystemClock.elapsedRealtime()>=deadline)throw new IOException("Additional OCR timed out");
   ResultIterator iterator=api.getResultIterator();List<Row> rows=new ArrayList<>();
   if(iterator==null)return rows;
   try{
    iterator.begin();String text=null;Rect box=null;float confidence=0;int block=-1,rowBlock=0;List<CopyOcr.Candidate> words=null;
    do{
     OcrModels.interrupted();
     if(iterator.isAtBeginningOf(TessBaseAPI.PageIteratorLevel.RIL_BLOCK))block++;
     if(words==null || iterator.isAtBeginningOf(TessBaseAPI.PageIteratorLevel.RIL_TEXTLINE)){
      if(words!=null)add(rows,text,box,confidence,rowBlock,words);
      rowBlock=Math.max(0,block);
      Object value=iterator.getUTF8Text(TessBaseAPI.PageIteratorLevel.RIL_TEXTLINE);text=value==null?"":value.toString().trim();
      box=iterator.getBoundingRect(TessBaseAPI.PageIteratorLevel.RIL_TEXTLINE);confidence=iterator.confidence(TessBaseAPI.PageIteratorLevel.RIL_TEXTLINE)/100f;words=new ArrayList<>();
     }
     Object value=iterator.getUTF8Text(TessBaseAPI.PageIteratorLevel.RIL_WORD);String word=value==null?"":value.toString().trim();Rect bounds=iterator.getBoundingRect(TessBaseAPI.PageIteratorLevel.RIL_WORD);
     if(!word.isEmpty() && bounds!=null && !bounds.isEmpty()){
      float quality=iterator.confidence(TessBaseAPI.PageIteratorLevel.RIL_WORD)/100f;int script=dominant(word);if(script<5)script=dominant(text);
      float score=CopyOcr.score(word,quality,script);
      if(script>=5 && score>=0)words.add(new CopyOcr.Candidate(word,bounds,score,script,quality));
     }
    }while(iterator.next(TessBaseAPI.PageIteratorLevel.RIL_WORD));
    if(words!=null)add(rows,text,box,confidence,rowBlock,words);
   }finally{iterator.delete();}
   return rows;
  }
  private static void add(List<Row> rows,String text,Rect box,float confidence,int block,List<CopyOcr.Candidate> words){
   if(box==null || box.isEmpty() || words.isEmpty())return;
   String complete=CopyOcr.lineText(words);
   // Reading-order iterators can expose an incomplete RTL line string while
   // still returning the complete word list. Preserve all those words.
   if(!compact(text).equals(compact(complete)))text=complete;
   int script=dominant(text);if(script<5)return;
   rows.add(new Row(text,box,confidence,Math.max(0,block),script,repairRtlBoxes(words)));
  }
  private static List<CopyOcr.Candidate> repairRtlBoxes(List<CopyOcr.Candidate> words){
   List<CopyOcr.Candidate> result=new ArrayList<>(words.size());
   for(int i=0;i<words.size();i++){
    CopyOcr.Candidate word=words.get(i);Rect bounds=new Rect(word.box);
    if(rtl(word.text)){
     // Native RTL boxes can extend into words already visited by the reading
     // iterator. Adjacent logical words bound the selectable region.
     if(i>0 && rtl(words.get(i-1).text)){
      Rect previous=words.get(i-1).box;
      if(previous.left>bounds.left && previous.left<bounds.right && previous.left-bounds.left>3)bounds.right=previous.left;
     }
     if(i+1<words.size() && rtl(words.get(i+1).text)){
      Rect next=words.get(i+1).box;
      if(next.right<bounds.right && next.right>bounds.left && bounds.right-next.right>3)bounds.left=next.right;
     }
    }
    result.add(new CopyOcr.Candidate(word.text,bounds,word.score,word.script,word.confidence));
   }
   return result;
  }
  private static boolean rtl(String text){for(int i=0;i<text.length();){int cp=text.codePointAt(i);i+=Character.charCount(cp);byte direction=Character.getDirectionality(cp);if(direction==Character.DIRECTIONALITY_RIGHT_TO_LEFT || direction==Character.DIRECTIONALITY_RIGHT_TO_LEFT_ARABIC)return true;if(direction==Character.DIRECTIONALITY_LEFT_TO_RIGHT)return false;}return false;}
  private static String compact(String text){StringBuilder result=new StringBuilder();for(int i=0;i<text.length();){int cp=text.codePointAt(i);i+=Character.charCount(cp);if(!Character.isWhitespace(cp))result.appendCodePoint(cp);}return java.text.Normalizer.normalize(result,java.text.Normalizer.Form.NFC);}
  public void close(){if(api!=null){TessBaseAPI retired=api;api=null;retired.recycle();}}
 }
}

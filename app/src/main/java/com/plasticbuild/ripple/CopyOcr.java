package com.plasticbuild.ripple;

import android.content.Context;
import android.graphics.Bitmap;
import android.graphics.Rect;
import android.graphics.RectF;
import com.google.android.gms.tasks.Tasks;
import com.google.android.gms.tasks.Task;
import com.google.mlkit.vision.common.InputImage;
import com.google.mlkit.vision.text.*;
import com.google.mlkit.vision.text.latin.TextRecognizerOptions;
import com.google.mlkit.vision.text.chinese.ChineseTextRecognizerOptions;
import com.google.mlkit.vision.text.devanagari.DevanagariTextRecognizerOptions;
import com.google.mlkit.vision.text.japanese.JapaneseTextRecognizerOptions;
import com.google.mlkit.vision.text.korean.KoreanTextRecognizerOptions;
import com.google.zxing.RGBLuminanceSource;
import com.google.zxing.ReaderException;
import com.google.zxing.common.GlobalHistogramBinarizer;
import com.google.zxing.oned.Code128Reader;
import java.text.Normalizer;
import java.util.*;
import java.util.concurrent.*;

/** Automatic bundled OCR, retaining the original language and screenshot word boxes. */
public final class CopyOcr {
 /** Retry only a compact, partly recognized numeric line and require a checksum match. */
 public static boolean canRetryUpsTrackingSelection(Rect area,String original){
  return (OcrLineContext.validUpsIdentifier(original.replaceAll("\\s+","")) ||
      original.trim().matches("(?:1Z|[0-9]{2,6})(?:\\s+[A-Z0-9]{2,6}){2,5}")) &&
      area.width()>=80 && area.height()>=14 && area.width()>=area.height()*3 &&
      (long)area.width()*area.height()<=300000;
 }
 /** A tracking line can sit directly above its machine-readable copy. */
 public static String readNearbyUpsBarcode(Bitmap source,Rect area,String original){
  if(!original.isBlank() && !canRetryUpsTrackingSelection(area,original))return null;
  if(area.width()<80 || area.height()<14 || area.width()<area.height()*3 ||
      (long)area.width()*area.height()>300000)return null;
  int left=Math.max(0,area.left-area.width()/2),right=Math.min(source.getWidth(),area.right+area.width()/2);
  if(right-left>2048)return null;
  int margin=Math.min(160,area.height()*3);
  int top=Math.max(0,area.top-margin),bottom=Math.min(source.getHeight(),area.bottom+margin);
  int step=Math.max(2,(bottom-top)/65);
  int[] pixels=new int[right-left];
  Code128Reader reader=new Code128Reader();
  Map<String,Integer> matches=new HashMap<>();
  for(int y=top;y<bottom;y+=step){
   if(Thread.currentThread().isInterrupted())return null;
   source.getPixels(pixels,0,pixels.length,left,y,pixels.length,1);
   try{
    var row=new GlobalHistogramBinarizer(new RGBLuminanceSource(pixels.length,1,pixels)).getBlackRow(0,null);
    var result=reader.decodeRow(y,row,null);
    String candidate=result.getText();
    if(!OcrLineContext.validUpsIdentifier(candidate) ||
        !OcrLineContext.barcodeAgreesWithSelection(candidate,original))continue;
    var points=result.getResultPoints();
    if(points.length<2)continue;
    float center=left+(points[0].getX()+points[1].getX())/2;
    if(center<area.left || center>=area.right)continue;
    matches.merge(candidate,1,Integer::sum);
   }catch(ReaderException unreadable){ /* Try the next row. */ }
  }
  return matches.size()==1 && matches.values().iterator().next()>=2 ? matches.keySet().iterator().next() : null;
 }
 public static String confirmUpsTrackingSelection(String line,String original){
  return OcrLineContext.recoveredUpsIdentifier(line,original);
 }
 public static String normalizedUpsSelection(String original){
  String compact=original.replaceAll("\\s+","");
  return OcrLineContext.validUpsIdentifier(compact)?compact:null;
 }
 public static String retryUpsTrackingSelection(Bitmap source,Rect area,String original) {
  Bitmap crop=null;
  TextRecognizer reader=null;
  Task<Text> pending=null;
  try{
   crop=Bitmap.createBitmap(source,area.left,area.top,area.width(),area.height());
   reader=TextRecognition.getClient(TextRecognizerOptions.DEFAULT_OPTIONS);
   pending=reader.process(InputImage.fromBitmap(crop,0));
   Text result=Tasks.await(pending,2,TimeUnit.SECONDS);
   String match=null;
   for(Text.TextBlock block:result.getTextBlocks())for(Text.Line line:block.getLines()){
    String candidate=OcrLineContext.recoveredUpsIdentifier(line.getText(),original);
    if(candidate!=null){
     if(match!=null && !match.equals(candidate))return null;
     match=candidate;
    }
   }
   return match;
  } catch(InterruptedException stopped){
   Thread.currentThread().interrupt();
   return null;
  } catch(ExecutionException | TimeoutException | RuntimeException failed){
   return null;
  } finally {
   Bitmap owned=crop==source?null:crop;
   TextRecognizer ownedReader=reader;
   Runnable release=()->{
    if(ownedReader!=null)ownedReader.close();
    if(owned!=null)owned.recycle();
   };
   if(pending!=null && !pending.isComplete())pending.addOnCompleteListener(Runnable::run,ignored->release.run());
   else release.run();
  }
 }

 static final class Candidate {
  final String text,normalized;
  final Rect box;
  final float score,confidence;
  final int script;
  final Object sourceLineKey;
  Candidate(String text,Rect box,float score,int script){this(text,box,score,script,Float.NaN);}
  Candidate(String text,Rect box,float score,int script,float confidence){this(text,box,score,script,confidence,null);}
  Candidate(String text,Rect box,float score,int script,float confidence,Object sourceLineKey){
   this.sourceLineKey=sourceLineKey;this.confidence=confidence;this.text=text;this.normalized=Normalizer.normalize(text,Normalizer.Form.NFC);
   this.box=new Rect(box);this.score=score;this.script=script;
  }
 }

 /** Blocking worker call; caller owns cancellation and the frozen bitmap. */
 public static List<OcrWord> recognize(Context context,Bitmap source) {
  return recognize(context,source,context==null?OcrProfiles.AUTO:OcrProfiles.selected(context),null);
 }

 /** Frozen screen profile, captured once alongside its inspection metadata. */
 public static List<OcrWord> recognizeScreen(Context context,Bitmap source,String profile) {
  return recognize(context,source,profile,null);
 }

 /** Transient bounded stage names only: no images, source strings or exception text. */
 /** Value-only same-Latin-pass table evidence; never shared with ordinary accepted words. */
 public static final class TableWord {
  public final String text; public final int left,top,right,bottom; public final float confidence;
  TableWord(String text,Rect box,float confidence){this.text=text;left=box.left;top=box.top;right=box.right;bottom=box.bottom;this.confidence=confidence;}
 }
 public static final class TableEvidence {
  public final List<TableWord> primaryLatinAnchors,rejectedDigits; public final boolean complete;
  TableEvidence(Trace trace){this(trace.tableAnchors,trace.tableDigits,trace.tableComplete);}
  TableEvidence(List<TableWord> anchors,List<TableWord> digits,boolean complete){
   if(anchors.size()>2048 || digits.size()>64)throw new IllegalArgumentException("Bounded table evidence required");
   primaryLatinAnchors=Collections.unmodifiableList(new ArrayList<>(anchors));
   rejectedDigits=Collections.unmodifiableList(new ArrayList<>(digits));this.complete=complete;}
 }
 /** Raw PRIMARY-pass routing hints only. Never accepted words or clipboard fallback. */
 public static final class MathLine {
  public final String text; public final int left,top,right,bottom; public final float confidence;
  public final boolean clipped;
  MathLine(String text,Rect box,float confidence,boolean clipped){
   this.text=text;left=box.left;top=box.top;right=box.right;bottom=box.bottom;
   this.confidence=confidence;this.clipped=clipped;
  }
 }
 public static final class MathEvidence {
  public static final int MAX_LINES=64,MAX_LINE_CHARACTERS=512;
  public final int inputWidth,inputHeight; public final boolean primaryCompleted,complete;
  public final List<MathLine> primaryLines;
  MathEvidence(int width,int height,boolean completed,boolean complete,List<MathLine> lines){
   if(lines.size()>MAX_LINES)throw new IllegalArgumentException("Bounded math evidence required");
   for(MathLine line:lines)if(line==null || line.text==null || line.text.length()>MAX_LINE_CHARACTERS ||
       line.left<0 || line.top<0 || line.right>width || line.bottom>height ||
       line.right-line.left<2 || line.bottom-line.top<3)throw new IllegalArgumentException("Invalid math evidence");
   inputWidth=width;inputHeight=height;primaryCompleted=completed;
   this.complete=complete && completed && width>0 && height>0;
   primaryLines=Collections.unmodifiableList(new ArrayList<>(lines));
  }
 }
 /** Copies values before admission from the existing Latin Task; no retained reader/Task/bitmap. */
 static final class MathCollector {
  final int width,height; final List<MathLine> lines=new ArrayList<>();
  boolean primaryCompleted,complete=true;
  MathCollector(int width,int height){this.width=width;this.height=height;}
  void observe(String text,Rect raw,float confidence){
   if(text==null || text.trim().isEmpty())return;
   Rect box=OcrAcceptance.bounds(raw,width,height);
   if(box==null || text.length()>MathEvidence.MAX_LINE_CHARACTERS || lines.size()>=MathEvidence.MAX_LINES){complete=false;return;}
   lines.add(new MathLine(text,box,confidence,!box.equals(raw)));
  }
  MathEvidence snapshot(){return new MathEvidence(width,height,primaryCompleted,complete,lines);}
 }
 public static final class ScreenRead {
  public final List<OcrWord> words;
  public final List<String> stages,warnings;
  public final TableEvidence tableEvidence; public final MathEvidence mathEvidence;
  private ScreenRead(List<OcrWord> words,Trace trace){
   this.words=words;stages=Collections.unmodifiableList(new ArrayList<>(trace.stages));
   warnings=Collections.unmodifiableList(new ArrayList<>(trace.warnings));tableEvidence=new TableEvidence(trace);mathEvidence=trace.math.snapshot();
  }
 }
 private static final class Trace {
  final List<String> stages=new ArrayList<>(),warnings=new ArrayList<>();
  final OcrNumericTrace numeric=new OcrNumericTrace();
  final MathCollector math;
  Trace(int width,int height){math=new MathCollector(width,height);}
  final Set<Candidate> primaryLatin=Collections.newSetFromMap(new IdentityHashMap<>());
  final List<TableWord> tableAnchors=new ArrayList<>(),tableDigits=new ArrayList<>();
  boolean tableComplete=true;
 }
 public static ScreenRead inspectScreen(Context context,Bitmap source,String profile){
  Trace trace=new Trace(source==null?0:source.getWidth(),source==null?0:source.getHeight());return new ScreenRead(recognize(context,source,profile,trace),trace);
 }

 /** Explicit per-request profile; PDF OCR never changes the screen preference. */
 public static List<OcrWord> recognize(Context context,Bitmap source,String profile) {
  return recognize(context,source,profile,null);
 }

 private static List<OcrWord> recognize(Context context,Bitmap source,String profile,Trace trace) {
  if(!OcrProfiles.isRecognized(profile))
   throw new IllegalArgumentException("Unknown OCR profile");
  if(context==null || source==null || source.isRecycled())return Collections.emptyList();
  try {
   TranslationEngine.initialize(context);
   List<Candidate> candidates=new ArrayList<>();
   Map<Candidate,OcrNumericTrace.Row> numericCandidates=trace==null?null:new IdentityHashMap<>();
   CjkOcrConsensus consensus=new CjkOcrConsensus();
   Map<CjkOcrConsensus.Rejected,List<Candidate>> consensusWords=new IdentityHashMap<>();
   InputImage input=InputImage.fromBitmap(source,0);
   boolean latinOnly=false;int successfulReaders=0;
   AdaptiveOcr adaptive=OcrProfiles.AUTO.equals(profile)?new AdaptiveOcr(source):null;
   for(int script=0;script<5;script++) {
    if(Thread.currentThread().isInterrupted())return null;
    TextRecognizer reader=null;
    Task<Text> pending=null;
    try {
     switch(script){
      case 1:reader=TextRecognition.getClient(new ChineseTextRecognizerOptions.Builder().build());break;
      case 2:reader=TextRecognition.getClient(new DevanagariTextRecognizerOptions.Builder().build());break;
      case 3:reader=TextRecognition.getClient(new JapaneseTextRecognizerOptions.Builder().build());break;
      case 4:reader=TextRecognition.getClient(new KoreanTextRecognizerOptions.Builder().build());break;
      default:reader=TextRecognition.getClient(TextRecognizerOptions.DEFAULT_OPTIONS);
     }
     pending=reader.process(input);
     Text result=Tasks.await(pending,60,TimeUnit.SECONDS);successfulReaders++;
     if(trace!=null)trace.stages.add(new String[]{"Latin reader","Chinese reader","Devanagari reader","Japanese reader","Korean reader"}[script]+" completed");
     if(adaptive!=null)adaptive.observe(result,script);
     for(Text.TextBlock block:result.getTextBlocks())for(Text.Line line:block.getLines()){
      // Fresh identity per actual reader line; never retain an ML Kit line/Task/bitmap.
      Object sourceLineKey=new Object();
      if(trace!=null && script==0)trace.math.observe(line.getText(),line.getBoundingBox(),line.getConfidence());
      boolean[] contextual=script==0?OcrLineContext.rescue(line,source.getWidth(),source.getHeight()):null;
      for(int elementIndex=0;elementIndex<line.getElements().size();elementIndex++){
      Text.Element element=line.getElements().get(elementIndex);
      Rect box=OcrAcceptance.bounds(element.getBoundingBox(),source.getWidth(),source.getHeight());String text=element.getText();
      OcrNumericTrace.Row numeric=trace!=null && OcrNumericTrace.singleDecimal(text)?trace.numeric.observe(script,element.getBoundingBox(),
          element.getConfidence(),line.getConfidence(),OcrAcceptance.confidence(element.getConfidence(),line.getConfidence()),line.getElements().size()):null;
      if(box==null || box.isEmpty() || text==null || text.trim().isEmpty()){OcrNumericTrace.decide(numeric,OcrNumericTrace.Stage.BOUNDS_REJECTED);continue;}
      float confidence=OcrAcceptance.confidence(element.getConfidence(),line.getConfidence());
      Rect recovered=script==0 && elementIndex==0 && text.length()==1 && Character.isLetter(text.charAt(0))
          ?OcrLineContext.clippedInitial(source,line,box):null;
      if(recovered!=null)box=recovered;
      if(recovered==null && !OcrAcceptance.word(text,confidence,line.getConfidence(),script,line.getElements().size())
          && (contextual==null || !contextual[elementIndex])){
       OcrNumericTrace.decide(numeric,OcrNumericTrace.Stage.ADMISSION_REJECTED);
       // Exact rejected singleton value from PRIMARY Latin only. Foreign copies are not corroboration.
       if(trace!=null && script==0 && line.getElements().size()==1 && text.length()==1 && text.charAt(0)>='0' && text.charAt(0)<='9' &&
           OcrAcceptance.available(element.getConfidence()) && box.equals(element.getBoundingBox())){
        if(trace.tableDigits.size()<64)trace.tableDigits.add(new TableWord(text,box,element.getConfidence()));else trace.tableComplete=false;
       }
       CjkOcrConsensus.Rejected rejected=consensus.offer(text,element.getBoundingBox(),element.getConfidence(),line.getConfidence(),
           script,line.getElements().size(),line.getText(),line.getBoundingBox(),source.getWidth(),source.getHeight());
       if(rejected!=null && script==1)consensusWords.put(rejected,CjkOcrAssembly.split(rejected.word,element));
       continue;
      }
      float score=score(text,confidence,script);
      if(score>=0){Candidate candidate=new Candidate(text,box,score,script,confidence,sourceLineKey);if(script==1||script==3)candidates.addAll(CjkOcrAssembly.split(candidate,element));else candidates.add(candidate);
       OcrNumericTrace.decide(numeric,OcrNumericTrace.Stage.CANDIDATE);if(numeric!=null && script==0)numericCandidates.put(candidate,numeric);
       if(trace!=null && script==0 && text.length()<=64 && OcrAcceptance.available(element.getConfidence()) && element.getConfidence()>=.75f){
        if(trace.primaryLatin.size()<2048)trace.primaryLatin.add(candidate);else trace.tableComplete=false;
       }
      }else OcrNumericTrace.decide(numeric,OcrNumericTrace.Stage.SCORE_REJECTED);
      }
     }
     if(trace!=null && script==0)trace.math.primaryCompleted=true;
     if(script==0 && OcrFastPath.useLatinOnly(source,result)){latinOnly=true;break;}
    }catch(InterruptedException e){Thread.currentThread().interrupt();return null;}
     catch(TimeoutException | ExecutionException e){if(trace!=null)trace.warnings.add(new String[]{"Latin","Chinese","Devanagari","Japanese","Korean"}[script]+" reader "+(e instanceof TimeoutException?"timed out":"failed"));if(adaptive!=null)adaptive.unavailable();android.util.Log.w("CircleCopyOCR","Script recognition failed",e);}
    finally{
     // The caller owns/recycles the input after this call. An interrupted await does not
     // cancel MLKit's asynchronous use of InputImage, so retain that ownership
     // until the actual task finishes. Never start a successor on early cancel.
     if(pending!=null && !pending.isComplete())finishReader(pending);
     if(reader!=null)reader.close();
    }
   }
   if(!latinOnly && !OcrProfiles.FAST.equals(profile))try{List<ExpandedOcr.Row> rows=ExpandedOcr.read(context,source);for(ExpandedOcr.Row row:rows)candidates.addAll(row.words);if(adaptive!=null)adaptive.observeExpanded(rows);if(!rows.isEmpty())successfulReaders++;if(trace!=null)trace.stages.add("Additional script pass completed");}
   catch(InterruptedException e){Thread.currentThread().interrupt();return null;}
   catch(Exception | LinkageError e){if(trace!=null)trace.warnings.add("Additional script pass unavailable");if(adaptive!=null)adaptive.unavailable();android.util.Log.w("CircleCopyOCR","Additional script recognition failed",e);}
   if(OcrProfiles.QUALITY.equals(profile) || adaptive!=null && adaptive.useQuality())try{candidates.addAll(QualityOcr.read(context,source));successfulReaders++;if(trace!=null)trace.stages.add("Quality pass completed");}
   catch(InterruptedException e){Thread.currentThread().interrupt();return null;}
   catch(Exception | LinkageError e){if(trace!=null)trace.warnings.add("Quality pass unavailable; keeping accepted words");android.util.Log.w("CircleCopyOCR","Quality pass failed; retaining preferred OCR",e);}
   CjkOcrRoi.Result recovery=CjkOcrRoi.recover(source,consensus,()->{if(Thread.currentThread().isInterrupted())throw new InterruptedException();});
   for(CjkOcrRoi.Recovered row:recovery.recovered){if(Thread.currentThread().isInterrupted())throw new InterruptedException();if(android.os.SystemClock.elapsedRealtime()>=recovery.deadline)break;candidates.addAll(row.copyWords);}
   promoteConsensus(consensus,consensusWords,candidates);
   if(Thread.currentThread().isInterrupted())throw new InterruptedException();
   List<Candidate> accepted=merge(candidates);
   if(trace!=null){
    trace.stages.add("Accepted "+accepted.size()+" of "+candidates.size()+" word candidates after merging and noise checks");
    for(Map.Entry<Candidate,OcrNumericTrace.Row> entry:numericCandidates.entrySet())
     OcrNumericTrace.decide(entry.getValue(),accepted.contains(entry.getKey())?OcrNumericTrace.Stage.ACCEPTED:OcrNumericTrace.Stage.MERGED_OUT);
    trace.stages.addAll(trace.numeric.lines());
   }
   List<OcrWord> words=new ArrayList<>(accepted.size());
   for(Candidate c:accepted){words.add(new RecognizedWord(c.text,new RectF(c.box),c.confidence,c.sourceLineKey));
    if(trace!=null && trace.primaryLatin.contains(c))trace.tableAnchors.add(new TableWord(c.text,c.box,c.confidence));
   }
   // A completed empty scan must not re-enter the permissive legacy fallback.
   if(Thread.currentThread().isInterrupted())throw new InterruptedException();
   return successfulReaders>0?words:null;
  }catch(InterruptedException e){Thread.currentThread().interrupt();return null;}
   catch(Exception | LinkageError e){if(trace!=null)trace.warnings.add("Bundled OCR unavailable; trying the fallback reader");android.util.Log.w("CircleCopyOCR","Using legacy OCR fallback",e);return null;}
 }

 /** Called once after the bundled readers; symbol splitting still uses the Chinese source geometry. */
 static void promoteConsensus(CjkOcrConsensus consensus,Map<CjkOcrConsensus.Rejected,List<Candidate>> words,List<Candidate> candidates){
  for(CjkOcrConsensus.Rejected rejected:consensus.confirmed()){
   List<Candidate> original=words.get(rejected);if(original!=null)candidates.addAll(original);
  }
 }

 static void finishReader(Task<?> task) {
  CountDownLatch finished=new CountDownLatch(1);
  task.addOnCompleteListener(Runnable::run,ignored->finished.countDown());
  boolean interrupted=Thread.interrupted();
  while(!task.isComplete())try{finished.await();}catch(InterruptedException ignored){interrupted=true;}
  if(interrupted)Thread.currentThread().interrupt();
 }

 /** Reconstruct selected text without changing its language or individual word strings. */
 public static String selectionText(List<?> selected) {
  return orderedText(selected,null,null);
 }

 /** Logical reading text and UTF-16 offsets indexed by the unchanged source-list positions. */
 public static final class IndexedText {
  public final String text;
  public final int[] starts,ends;
  IndexedText(String text,int[] starts,int[] ends){this.text=text;this.starts=starts;this.ends=ends;}
 }
 public static IndexedText indexedText(List<?> selected){
  int size=selected==null?0:selected.size();int[] starts=new int[size],ends=new int[size];
  Arrays.fill(starts,-1);Arrays.fill(ends,-1);
  return new IndexedText(orderedText(selected,starts,ends),starts,ends);
 }
 private static String orderedText(List<?> selected,int[] starts,int[] ends){
  if(selected==null || selected.isEmpty())return "";
  try {
   List<SelectedWord> words=new ArrayList<>(selected.size());
   int index=0;
   for(Object value:selected){
    if(!(value instanceof OcrWord))return spaceJoin(selected,starts,ends);
    String text=((OcrWord)value).text();
    RectF box=((OcrWord)value).bounds();
    if(text==null || box==null || box.right<=box.left || box.bottom<=box.top)return spaceJoin(selected,starts,ends);
    words.add(new SelectedWord(text,box,index++,((OcrWord)value).sourceLineKey()));
   }
   StringBuilder result=new StringBuilder();boolean firstRow=true;
   for(List<SelectedWord> line:selectionRows(words)){
    if(!firstRow)result.append('\n');firstRow=false;
    appendLine(result,line,starts,ends);
   }
   return result.toString();
  }catch(Exception | LinkageError e){return spaceJoin(selected,starts,ends);}
 }

 private static final class SelectedWord {
  final String text;
  final float left,top,right,bottom;
  final int direction,index;
  final Object sourceLineKey;
  SelectedWord(String text,RectF box){this(text,box,-1);}
  SelectedWord(String text,RectF box,int index){this(text,box,index,null);}
  SelectedWord(String text,RectF box,int index,Object sourceLineKey){this.text=text;left=box.left;top=box.top;right=box.right;bottom=box.bottom;direction=direction(text);this.index=index;this.sourceLineKey=sourceLineKey;}
 }

 /** Keep only bounded, geometrically continuous curved recognition lines atomic.
  * Unknown lineage and ordinary flat/multiline layouts use the previous grouping.
  * No text patterns, raw reader strings, or pairwise unions across lines are used. */
 private static List<List<SelectedWord>> selectionRows(List<SelectedWord> words){
  List<List<SelectedWord>> rows=new ArrayList<>();
  Set<SelectedWord> curved=Collections.newSetFromMap(new IdentityHashMap<>());
  if(words.size()<=4096){
   Map<Object,List<SelectedWord>> recognized=new IdentityHashMap<>();
   for(SelectedWord word:words)if(word.sourceLineKey!=null)
    recognized.computeIfAbsent(word.sourceLineKey,ignored->new ArrayList<>()).add(word);
   for(List<SelectedWord> run:recognized.values())if(continuousCurve(run)){rows.add(run);curved.addAll(run);}
  }
  Collections.sort(words,(a,b)->Float.compare(a.top,b.top));
  List<SelectedWord> line=new ArrayList<>();
  for(SelectedWord word:words){
   if(curved.contains(word))continue;
   if(!line.isEmpty()&&!sameLine(line.get(0),word)){rows.add(line);line=new ArrayList<>();}
   line.add(word);
  }
  if(!line.isEmpty())rows.add(line);
  // Existing top-first row order, including deterministic ties for atomic runs.
  if(!curved.isEmpty())Collections.sort(rows,(a,b)->{
   int top=Float.compare(rowTop(a),rowTop(b));
   if(top!=0)return top;
   int left=Float.compare(rowLeft(a),rowLeft(b));
   return left!=0?left:Integer.compare(rowIndex(a),rowIndex(b));
  });
  return rows;
 }
 private static float rowTop(List<SelectedWord> row){float value=Float.POSITIVE_INFINITY;for(SelectedWord w:row)value=Math.min(value,w.top);return value;}
 private static float rowLeft(List<SelectedWord> row){float value=Float.POSITIVE_INFINITY;for(SelectedWord w:row)value=Math.min(value,w.left);return value;}
 private static int rowIndex(List<SelectedWord> row){int value=Integer.MAX_VALUE;for(SelectedWord w:row)value=Math.min(value,w.index);return value;}
 private static boolean continuousCurve(List<SelectedWord> run){
  if(run.size()<3||run.size()>64)return false;
  Collections.sort(run,(a,b)->Float.compare(a.left,b.left));
  float[] heights=new float[run.size()];float top=Float.POSITIVE_INFINITY,bottom=Float.NEGATIVE_INFINITY;
  float smallest=Float.POSITIVE_INFINITY,largest=0;SelectedWord anchor=run.get(0);
  for(int i=0;i<run.size();i++){
   SelectedWord word=run.get(i);float height=word.bottom-word.top;
   if(!Float.isFinite(word.left)||!Float.isFinite(word.right)||!Float.isFinite(word.top)||!Float.isFinite(word.bottom)||height<=0)return false;
   heights[i]=height;smallest=Math.min(smallest,height);largest=Math.max(largest,height);
   top=Math.min(top,word.top);bottom=Math.max(bottom,word.bottom);if(word.top<anchor.top)anchor=word;
   if(i>0){
    SelectedWord previous=run.get(i-1);float other=previous.bottom-previous.top,maxHeight=Math.max(height,other);
    float gap=word.left-previous.right,overlap=Math.min(word.bottom,previous.bottom)-Math.max(word.top,previous.top);
    // Shared x ranges indicate stacked rows; a gutter or abrupt vertical step is not a curve.
    if(gap<0||gap>1.5f*maxHeight||overlap<.30f*Math.min(height,other)||
       Math.abs((word.top+word.bottom)-(previous.top+previous.bottom))>1.30f*maxHeight)return false;
   }
  }
  Arrays.sort(heights);float median=heights[heights.length/2];
  if(largest>smallest*1.8f||bottom-top>median*2.25f||run.get(run.size()-1).right-run.get(0).left<median*4)return false;
  for(SelectedWord word:run)if(!sameLine(anchor,word))return true;
  return false; // A flat line already works; do not change its legacy grouping.
 }

 private static boolean sameLine(SelectedWord a,SelectedWord b) {
  float height=Math.max(a.bottom-a.top,b.bottom-b.top);
  return Math.abs((a.top+a.bottom)-(b.top+b.bottom))<=height*1.1f && Math.min(a.bottom,b.bottom)>Math.max(a.top,b.top);
 }

 private static int direction(String text) {
  boolean number=false;
  for(int i=0;i<text.length();){
   int cp=text.codePointAt(i);i+=Character.charCount(cp);
   byte direction=Character.getDirectionality(cp);
   if(direction==Character.DIRECTIONALITY_RIGHT_TO_LEFT || direction==Character.DIRECTIONALITY_RIGHT_TO_LEFT_ARABIC)return 1;
   if(direction==Character.DIRECTIONALITY_LEFT_TO_RIGHT)return 0;
   if(Character.isDigit(cp))number=true;
  }
  return number?0:-1;
 }

 private static void appendLine(StringBuilder output,List<SelectedWord> line) {
  appendLine(output,line,null,null);
 }
 private static void appendLine(StringBuilder output,List<SelectedWord> line,int[] starts,int[] ends) {
  Collections.sort(line,(a,b)->Float.compare(a.left,b.left));
  int rtl=0,ltr=0,rightmost=-1;
  boolean sameBoxes=true;
  SelectedWord first=line.get(0);
  for(SelectedWord word:line){
   if(word.direction==1)rtl++;
   else if(word.direction==0 && containsLetter(word.text))ltr++;
   if(word.direction>=0 && containsLetter(word.text))rightmost=word.direction;
   if(word.left!=first.left || word.right!=first.right)sameBoxes=false;
  }
  List<SelectedWord> ordered=new ArrayList<>(line.size());
  if(rtl==0 || sameBoxes)ordered.addAll(line);
  else {
   boolean baseRtl=rtl>ltr || rightmost==1;
   List<List<SelectedWord>> runs=new ArrayList<>();
   List<Integer> directions=new ArrayList<>();
   int previous=-1;
   for(int i=0;i<line.size();i++){
    SelectedWord word=line.get(i);int next=word.direction;
    if(next<0){
     next=previous;
     if(next<0)for(int j=i+1;j<line.size();j++)if(line.get(j).direction>=0){next=line.get(j).direction;break;}
     if(next<0)next=baseRtl?1:0;
    }
    if(runs.isEmpty() || next!=previous){runs.add(new ArrayList<>());directions.add(next);}
    runs.get(runs.size()-1).add(word);previous=next;
   }
   for(int i=0;i<runs.size();i++){
    int index=baseRtl?runs.size()-1-i:i;
    List<SelectedWord> run=runs.get(index);
    if(directions.get(index)==1)for(int j=run.size()-1;j>=0;j--)ordered.add(run.get(j));
    else ordered.addAll(run);
   }
  }
  String previous=null;SelectedWord previousWord=null;
  for(SelectedWord word:ordered){
   if(previous!=null && needsSpace(previous,word.text) && thaiSpace(previousWord,word))output.append(' ');
   if(starts!=null&&word.index>=0)starts[word.index]=output.length();
   output.append(word.text);
   if(ends!=null&&word.index>=0)ends[word.index]=output.length();
   previous=word.text;previousWord=word;
  }
 }

 private static boolean thaiSpace(SelectedWord previous,SelectedWord next){
  int left=previous.text.codePointBefore(previous.text.length()),right=next.text.codePointAt(0);
  if(ExpandedOcr.script(left)!=15 || ExpandedOcr.script(right)!=15)return true;
  if(Character.getType(right)==Character.NON_SPACING_MARK || Character.getType(right)==Character.COMBINING_SPACING_MARK)return false;
  return next.left-previous.right>Math.max(3,Math.max(previous.bottom-previous.top,next.bottom-next.top)*.55f);
 }

 /** Shared visual reading order for reconciled rows, including RTL and Thai. */
 static String lineText(List<Candidate> candidates){
  List<SelectedWord> words=new ArrayList<>(candidates.size());
  for(Candidate c:candidates)words.add(new SelectedWord(c.text,new RectF(c.box)));
  StringBuilder result=new StringBuilder();appendLine(result,words);return result.toString();
 }

 private static boolean containsLetter(String text) {
  for(int i=0;i<text.length();){int cp=text.codePointAt(i);i+=Character.charCount(cp);if(Character.isLetter(cp))return true;}
  return false;
 }

 private static boolean needsSpace(String previous,String next) {
  if(previous.isEmpty() || next.isEmpty())return false;
  int left=previous.codePointBefore(previous.length()),right=next.codePointAt(0);
  if(Character.isWhitespace(left) || Character.isWhitespace(right))return false;
  if(cjk(left) && (cjk(right) || cjkPunctuation(right) || ",.!?;:".indexOf(right)>=0))return false;
  if(cjk(right) && (cjkPunctuation(left) || "([{\"".indexOf(left)>=0 || previous.codePointCount(0,previous.length())==1 && ",.!?;:".indexOf(left)>=0))return false;
  return true;
 }

 private static boolean cjk(int cp) {
  Character.UnicodeScript script=Character.UnicodeScript.of(cp);
  return script==Character.UnicodeScript.HAN || script==Character.UnicodeScript.HIRAGANA || script==Character.UnicodeScript.KATAKANA || cp==0x30fc || cp==0xff70 || cp==0x3099 || cp==0x309a;
 }

 private static boolean cjkPunctuation(int cp) {
  return cp>=0x3000 && cp<=0x303f || cp>=0xff00 && cp<=0xff65;
 }

 private static String spaceJoin(List<?> selected,int[] starts,int[] ends) {
  StringBuilder fallback=new StringBuilder();boolean first=true;int index=0;
  for(Object value:selected){
   String text;
   text=value instanceof OcrWord?((OcrWord)value).text():String.valueOf(value);
   if(!first)fallback.append(' ');
   if(starts!=null)starts[index]=fallback.length();
   fallback.append(text);
   if(ends!=null)ends[index]=fallback.length();
   index++;first=false;
  }
  return fallback.toString();
 }

 /** Confidence decides conflicts; script/diacritic evidence supplies only a small margin. */
 static float score(String text,float confidence,int script) {
  int letters=0,latin=0,nativeLetters=0,accented=0;
  for(int i=0;i<text.length();){
   int cp=text.codePointAt(i);i+=Character.charCount(cp);
   if(!Character.isLetter(cp))continue;
   letters++;
   Character.UnicodeScript unicode=Character.UnicodeScript.of(cp);
   if(unicode==Character.UnicodeScript.LATIN){latin++;if(cp>127)accented++;}
   if(script==1 && unicode==Character.UnicodeScript.HAN || script==2 && unicode==Character.UnicodeScript.DEVANAGARI || script==3 && (unicode==Character.UnicodeScript.HAN || unicode==Character.UnicodeScript.HIRAGANA || unicode==Character.UnicodeScript.KATAKANA) || script==4 && unicode==Character.UnicodeScript.HANGUL || script>=5 && ExpandedOcr.script(cp)==script)nativeLetters++;
  }
  if(letters>0 && latin==0 && nativeLetters==0)return -1;
  float quality=Float.isNaN(confidence)?0:Math.max(0,Math.min(1,confidence));
  if(letters==0)return quality+(script==0?0.03f:0);
  float evidence=nativeLetters>0?0.04f*nativeLetters/letters:(script==0?0.04f:0);
  return quality+evidence+0.035f*accented/letters;
 }

 static List<Candidate> merge(List<Candidate> candidates) {
  Collections.sort(candidates,(a,b)->{
   int quality=Float.compare(b.score,a.score);
   return quality!=0?quality:Integer.compare(a.script,b.script);
  });
  List<Candidate> accepted=new ArrayList<>();
  for(Candidate candidate:candidates){
   boolean duplicate=false;
   for(Candidate previous:accepted)if(sameWord(candidate,previous)){duplicate=true;break;}
   if(!duplicate)accepted.add(candidate);
  }
  Collections.sort(accepted,(a,b)->a.box.top==b.box.top?Integer.compare(a.box.left,b.box.left):Integer.compare(a.box.top,b.box.top));
  return accepted;
 }

 static boolean sameWord(Candidate a,Candidate b) {
  int width=Math.min(a.box.right,b.box.right)-Math.max(a.box.left,b.box.left);
  int height=Math.min(a.box.bottom,b.box.bottom)-Math.max(a.box.top,b.box.top);
  if(width<=0 || height<=0)return false;
  float intersection=width*(float)height;
  float areaA=a.box.width()*(float)a.box.height(),areaB=b.box.width()*(float)b.box.height();
  float smaller=Math.min(areaA,areaB);
  if(a.normalized.equals(b.normalized))return intersection/smaller>=0.6f;
  // Word-level conflicts only: touching neighboring words must remain selectable.
  return intersection/smaller>=0.70f || intersection/(areaA+areaB-intersection)>=0.45f;
 }
}

package com.plasticbuild.ripple;

import android.graphics.Rect;
import android.graphics.Bitmap;
import com.google.mlkit.vision.text.Text;
import java.util.*;

/** Reconciles recognizers at word boxes while retaining complete sentence rows. */
public final class ScreenOcr {
 /** Opt-in metadata only: no recognized strings, word objects, bitmap or Throwable is retained. */
 static final class Diagnostics {
  enum ReaderState { NOT_RUN, STARTED, COMPLETE, FAILED }
  enum Stage { RAW, EMPTY_TEXT, LINE_BOUNDS, LINE_SCORE, NO_WORDS, ADMITTED, COVERED, MERGE_DROPPED, OUTPUT }
  static final class Row {
   final int reader,ordinal,characters,elements;final Rect box;final float rawConfidence;
   int acceptedWords,boundsRejected,admissionRejected,scoreRejected,unknownWords,survivingWords,coveredBy=-1,consensusPeer=-1;
   float minConfidence=2,maxConfidence=-1,usedConfidence=-1,lineScore=-1;Stage stage=Stage.RAW;Rect output,cover;CjkOcrConsensus.Trace consensus;
   Row(int reader,int ordinal,Rect box,int chars,int elements,float confidence){this.reader=reader;this.ordinal=ordinal;this.box=box==null?null:new Rect(box);characters=chars;this.elements=elements;rawConfidence=safe(confidence);}
   void confidence(float value){if(OcrAcceptance.available(value)){minConfidence=Math.min(minConfidence,value);maxConfidence=Math.max(maxConfidence,value);}else unknownWords++;}
  }
  private final int[] seen=new int[5],stored=new int[5];private final ReaderState[] readers={ReaderState.NOT_RUN,ReaderState.NOT_RUN,ReaderState.NOT_RUN,ReaderState.NOT_RUN,ReaderState.NOT_RUN};private final List<Row> rows=new ArrayList<>();
  void reader(int script,ReaderState state){if(script>=0&&script<5)readers[script]=state;}
  Row line(int script,Rect box,int chars,int elements,float confidence){
   if(script<0||script>=5)return null;int ordinal=seen[script]++;if(stored[script]>=8)return null;
   stored[script]++;Row row=new Row(script,ordinal,box,chars,elements,confidence);rows.add(row);return row;
  }
  String report(Rect near,float glyphHeight){
   StringBuilder value=new StringBuilder("OCR candidate metadata (up to 8 lines/reader; no text)\n");
   for(int i=0;i<5;i++)value.append("Reader ").append(i).append(' ').append(readers[i].name()).append(" raw/recorded ").append(seen[i]).append('/').append(stored[i]).append('\n');
   int pad=Math.min(256,Math.max(32,(int)Math.ceil(Math.max(1,glyphHeight)*2)));
   for(Row row:rows){
    if(near!=null&&row.box!=null&&(row.box.bottom<=near.top-pad||row.box.top>=near.bottom+pad||row.box.right<=near.left-pad||row.box.left>=near.right+pad))continue;
    value.append("Candidate ").append(row.reader).append('/').append(row.ordinal).append(" box ").append(rect(row.box)).append(" chars/elements ").append(row.characters).append('/').append(row.elements)
     .append(" confidence raw/used/min/max ").append(number(row.rawConfidence)).append('/').append(number(row.usedConfidence)).append('/').append(number(row.minConfidence>1?-1:row.minConfidence)).append('/').append(number(row.maxConfidence))
     .append(" unknown ").append(row.unknownWords).append(" words accepted/bounds/admission/score ").append(row.acceptedWords).append('/').append(row.boundsRejected).append('/').append(row.admissionRejected).append('/').append(row.scoreRejected)
     .append(" lineScore ").append(number(row.lineScore)).append(" stage ").append(row.stage.name()).append(" survived ").append(row.survivingWords)
     .append(" consensusPeer ").append(row.consensusPeer);
    CjkOcrConsensus.Trace check=row.consensus;
    if(check!=null){
     value.append(" offer ").append(check.offer.name()).append(" elementBox ").append(rect(check.elementBox))
      .append(" element/line chars ").append(check.elementChars).append('/').append(check.lineChars)
      .append(" points/Han/other ").append(check.codePoints).append('/').append(check.hanPoints).append('/').append(check.otherPoints)
      .append(" elementLineEqual ").append(check.lineEqual)
      .append(" line geometry word/row/iou/center ").append(number(check.lineWordCoverage)).append('/').append(number(check.lineRowCoverage)).append('/').append(number(check.lineIou)).append('/').append(number(check.lineCenterGap));
     if(row.reader==1&&check.offer==CjkOcrConsensus.OfferReason.RETAINED)value.append(" confirmation ").append(check.confirmation.name())
      .append(" peers retained/opposite/aligned/equal/conflict ").append(check.peerRetained).append('/').append(check.peerOpposite).append('/').append(check.peerAligned).append('/').append(check.peerEqual).append('/').append(check.peerConflicts)
      .append(" bestPeer reader/equal ").append(check.peerReader).append('/').append(check.peerTextEqual).append(" box ").append(rect(check.peerBox))
      .append(" geometry word/row/iou/center ").append(number(check.peerWordCoverage)).append('/').append(number(check.peerRowCoverage)).append('/').append(number(check.peerIou)).append('/').append(number(check.peerCenterGap));
    }
    if(check!=null)value.append(" roi ").append(check.roi.name()).append(" chars/words ").append(check.roiChars).append('/').append(check.roiWords).append(" choice/line/minWordConfidence ").append(check.roiChoice).append('/').append(number(check.roiConfidence)).append('/').append(number(check.roiMinWordConfidence)).append(" box ").append(rect(check.roiBox));
    if(row.cover!=null)value.append(" coveredBy ").append(row.coveredBy).append(" box ").append(rect(row.cover));
    if(row.output!=null)value.append(" output ").append(rect(row.output));value.append('\n');
   }
   return value.toString();
  }
  private static float safe(float value){return OcrAcceptance.available(value)?value:-1;}
  private static String number(float value){return String.format(Locale.ROOT,"%.3f",Float.isFinite(value)?value:-1);}
  private static String rect(Rect r){return r==null?"none":r.left+","+r.top+","+r.right+","+r.bottom;}
 }
 public static final class Line {
  public final String text;
  public final Rect box;
  public final float quality;
  public final int block,script;
  public final List<Word> words;
  Line(String text,Rect box,float quality,int block,int script){this.text=text;this.box=new Rect(box);this.quality=quality;this.block=block;this.script=script;words=Collections.emptyList();}
  Line(String text,Rect box,float quality,int block,int script,List<CopyOcr.Candidate> source){this.text=text;this.box=new Rect(box);this.quality=quality;this.block=block;this.script=script;List<Word> copy=new ArrayList<>(source.size());for(CopyOcr.Candidate word:source)copy.add(new Word(word.text,word.box));words=Collections.unmodifiableList(copy);}
 }
 public static final class Word {public final String text;public final Rect box;Word(String text,Rect box){this.text=text;this.box=new Rect(box);}}

 private static final class SourceLine {
  final String text;
  final Rect box;
  final int block,script,letters,wordSpan;
  final List<CopyOcr.Candidate> words;
  final float confidence,quality;
  Diagnostics.Row diagnostic;
  SourceLine(String text,Rect box,int block,int script,List<CopyOcr.Candidate> words,float confidence){
   this.text=text;this.box=box;this.block=block;this.script=script;this.words=words;this.confidence=confidence;
   letters=letters(text);quality=CopyOcr.score(text,confidence,script);
   int left=box.right,right=box.left;for(CopyOcr.Candidate word:words){left=Math.min(left,word.box.left);right=Math.max(right,word.box.right);}wordSpan=Math.max(0,right-left);
  }
 }

 private final List<SourceLine> sources=new ArrayList<>();
 private final CjkOcrConsensus consensus=new CjkOcrConsensus();
 private final Map<CjkOcrConsensus.Rejected,SourceLine> consensusSources=new IdentityHashMap<>();
 private final Set<CjkOcrConsensus.Rejected> publishedConsensus=Collections.newSetFromMap(new IdentityHashMap<>());
 private int nextBlock;
 private final Diagnostics diagnostics;
 public ScreenOcr(){this(null);}
 ScreenOcr(Diagnostics diagnostics){this.diagnostics=diagnostics;}

 public void addExpanded(List<ExpandedOcr.Row> rows,int width,int height){
  Map<Integer,Integer> blocks=new HashMap<>();
  for(ExpandedOcr.Row row:rows){
   Rect box=clip(row.box,width,height);if(box==null)continue;
   List<CopyOcr.Candidate> words=new ArrayList<>();
   for(CopyOcr.Candidate word:row.words){Rect bounds=clip(word.box,width,height);if(bounds!=null && word.score>=0)words.add(new CopyOcr.Candidate(word.text,bounds,word.score,word.script,word.confidence));}
   if(words.isEmpty())continue;
   Integer block=blocks.get(row.block);if(block==null){block=nextBlock++;blocks.put(row.block,block);}
   sources.add(new SourceLine(row.text,box,block,row.script,words,row.confidence));
  }
 }

 public void add(Text recognized,int script,int bitmapWidth,int bitmapHeight) {
  if(recognized==null || bitmapWidth<=0 || bitmapHeight<=0)return;
  for(Text.TextBlock block:recognized.getTextBlocks()){
   int id=nextBlock++;
   for(Text.Line line:block.getLines()){
    String text=line.getText();Rect box=clip(line.getBoundingBox(),bitmapWidth,bitmapHeight);
    Diagnostics.Row trace=diagnostics==null?null:diagnostics.line(script,line.getBoundingBox(),text==null?0:text.length(),line.getElements().size(),line.getConfidence());
    if(text==null || text.trim().isEmpty()){if(trace!=null)trace.stage=Diagnostics.Stage.EMPTY_TEXT;continue;}
    if(box==null){if(trace!=null)trace.stage=Diagnostics.Stage.LINE_BOUNDS;continue;}
    List<CopyOcr.Candidate> words=new ArrayList<>();float total=0;int weight=0;
    for(Text.Element element:line.getElements()){
     String value=element.getText();Rect bounds=clip(element.getBoundingBox(),bitmapWidth,bitmapHeight);
     CopyOcr.Candidate admitted=admit(value,bounds,element.getConfidence(),line.getConfidence(),script,line.getElements().size(),trace);
     if(admitted==null)continue;
     words.add(admitted);float confidence=admitted.confidence;
     if(!Float.isNaN(confidence)){int length=Math.max(1,letters(value));total+=confidence*length;weight+=length;}
    }
    float confidence=weight==0?confidence(line.getConfidence(),Float.NaN):total/weight;
    if(!ready(text,confidence,script,words.size(),trace)){
     if(words.isEmpty() && line.getElements().size()==1){
      Text.Element element=line.getElements().get(0);
      considerConsensus(text,line.getBoundingBox(),element.getText(),element.getBoundingBox(),element.getConfidence(),
       line.getConfidence(),id,script,line.getElements().size(),bitmapWidth,bitmapHeight,trace);
     }
     continue;
    }
    if(words.size()!=line.getElements().size()){text=CopyOcr.lineText(words);box=union(words);}
    SourceLine accepted=new SourceLine(text,box,id,script,words,confidence);accepted.diagnostic=trace;if(trace!=null)trace.stage=Diagnostics.Stage.ADMITTED;sources.add(accepted);
   }
  }
 }

 /** Retain only eligible confidence failures until the distinct reader has completed. */
 void considerConsensus(String text,Rect lineBox,String word,Rect wordBox,float wordConfidence,float lineConfidence,
                        int block,int script,int elements,int width,int height,Diagnostics.Row trace){
  CjkOcrConsensus.Trace check=trace==null?null:new CjkOcrConsensus.Trace();
  CjkOcrConsensus.Rejected rejected=consensus.offer(word,wordBox,wordConfidence,lineConfidence,script,elements,text,lineBox,width,height,check);
  if(trace!=null)trace.consensus=check;
  if(rejected==null || script!=1)return;
  SourceLine pending=new SourceLine(text,new Rect(lineBox),block,script,Collections.singletonList(rejected.word),wordConfidence);
  pending.diagnostic=trace;consensusSources.put(rejected,pending);
 }

 /** Adds only a fresh normally admitted Chinese reread; weak conflicting rows remain unpromoted. */
 boolean recover(Bitmap bitmap,CjkOcrRoi.Check current)throws InterruptedException{
  CjkOcrRoi.Result recovery=CjkOcrRoi.recover(bitmap,consensus,current);
  for(CjkOcrRoi.Recovered row:recovery.recovered){
   current.current();if(android.os.SystemClock.elapsedRealtime()>=recovery.deadline)return false;SourceLine original=consensusSources.get(row.conflict.chinese);
   if(original!=null)sources.add(new SourceLine(row.text,new Rect(row.box),original.block,1,row.words,row.confidence));
  }
  current.current();return recovery.complete;
 }

 /** The unchanged word gates also provide their actual decision to opt-in metadata. */
 static CopyOcr.Candidate admit(String value,Rect bounds,float wordConfidence,float lineConfidence,int script,int wordCount,Diagnostics.Row trace){
  if(value==null||value.trim().isEmpty()||bounds==null){if(trace!=null)trace.boundsRejected++;return null;}
  float confidence=confidence(wordConfidence,lineConfidence);if(trace!=null)trace.confidence(confidence);
  if(!OcrAcceptance.word(value,confidence,lineConfidence,script,wordCount)){if(trace!=null)trace.admissionRejected++;return null;}
  float score=CopyOcr.score(value,confidence,script);if(score<0){if(trace!=null)trace.scoreRejected++;return null;}
  if(trace!=null)trace.acceptedWords++;return new CopyOcr.Candidate(value,bounds,score,script,confidence);
 }
 static boolean ready(String text,float confidence,int script,int wordCount,Diagnostics.Row trace){
  float score=CopyOcr.score(text,confidence,script);if(trace!=null){trace.usedConfidence=Diagnostics.safe(confidence);trace.lineScore=score;}
  if(score<0){if(trace!=null)trace.stage=Diagnostics.Stage.LINE_SCORE;return false;}
  if(wordCount==0){if(trace!=null)trace.stage=Diagnostics.Stage.NO_WORDS;return false;}
  if(trace!=null)trace.stage=Diagnostics.Stage.ADMITTED;return true;
 }

 public List<Line> lines() {
  for(CjkOcrConsensus.Rejected rejected:consensus.confirmed()){
   if(!publishedConsensus.add(rejected))continue;
   SourceLine line=consensusSources.get(rejected);if(line==null)continue;
   if(line.diagnostic!=null){line.diagnostic.acceptedWords++;line.diagnostic.usedConfidence=line.confidence;line.diagnostic.lineScore=line.quality;line.diagnostic.consensusPeer=3;line.diagnostic.stage=Diagnostics.Stage.ADMITTED;}
   sources.add(line);
  }
  List<SourceLine> retained=new ArrayList<>();
  for(SourceLine partial:sources){
   boolean covered=false;
   for(SourceLine complete:sources)if(complete!=partial && protects(complete,partial)){covered=true;if(partial.diagnostic!=null){partial.diagnostic.stage=Diagnostics.Stage.COVERED;partial.diagnostic.coveredBy=complete.script;partial.diagnostic.cover=new Rect(complete.box);}break;}
   if(!covered)retained.add(partial);
  }
  List<List<SourceLine>> rows=new ArrayList<>();
  for(SourceLine line:retained){
   List<SourceLine> row=null;
   for(int i=rows.size()-1;i>=0;i--){
    List<SourceLine> existing=rows.get(i);boolean joins=false;
    for(SourceLine previous:existing)if(sameRow(line,previous)){joins=true;break;}
    if(joins){if(row==null)row=existing;else{row.addAll(existing);rows.remove(i);}}
   }
   if(row==null){row=new ArrayList<>();rows.add(row);}row.add(line);
  }
  List<Line> result=new ArrayList<>(rows.size());
  for(List<SourceLine> row:rows){
   List<CopyOcr.Candidate> candidates=new ArrayList<>();for(SourceLine line:row)candidates.addAll(line.words);
   List<CopyOcr.Candidate> words=CopyOcr.merge(candidates);
   if(words.isEmpty())continue;
   // All candidates here share one source row; small glyph-top differences
   // must not scramble that row's reading order.
   Rect rowBounds=union(words);
   if(rowBounds.height()>rowBounds.width()*2)Collections.sort(words,(a,b)->Integer.compare(a.box.top,b.box.top));
   else Collections.sort(words,(a,b)->Integer.compare(a.box.left,b.box.left));
   SourceLine anchor=null;float best=-Float.MAX_VALUE;
   Rect bounds=union(words);
   for(SourceLine line:row)if(line.diagnostic!=null){int kept=0;for(CopyOcr.Candidate expected:line.words)for(CopyOcr.Candidate actual:words)if(expected.normalized.equals(actual.normalized)&&CopyOcr.sameWord(expected,actual)){kept++;break;}line.diagnostic.survivingWords=kept;line.diagnostic.stage=kept==0?Diagnostics.Stage.MERGE_DROPPED:Diagnostics.Stage.OUTPUT;}
   for(SourceLine line:row){
    float coverage=intersection(line.box,bounds)/(bounds.width()*(float)bounds.height());
    float quality=line.quality+0.10f*Math.min(1,coverage);
    if(quality>best){anchor=line;best=quality;}
   }
   SourceLine provenance=provenance(row,words,bounds,anchor);
   if(unchanged(anchor,words))result.add(new Line(anchor.text,anchor.box,anchor.quality,provenance.block,provenance.script,words));
   else result.add(new Line(rowBounds.height()>rowBounds.width()*2?join(words):CopyOcr.lineText(words),bounds,anchor.quality,provenance.block,provenance.script,words));
   for(SourceLine line:row)if(line.diagnostic!=null)line.diagnostic.output=new Rect(result.get(result.size()-1).box);
  }
  Collections.sort(result,(a,b)->a.box.top==b.box.top?Integer.compare(a.box.left,b.box.left):Integer.compare(a.box.top,b.box.top));
  return result;
 }

 /** Lineage stays with a covering primary reader even when another reader improves a word. */
 private static SourceLine provenance(List<SourceLine> row,List<CopyOcr.Candidate> words,Rect bounds,SourceLine anchor) {
  int script=preferredScript(words,anchor.script);SourceLine source=null;float best=-1;
  for(SourceLine line:row){
   if(line.script!=script || line.wordSpan<bounds.width()*0.80f)continue;
   float coverage=intersection(line.box,bounds)/(bounds.width()*(float)bounds.height());
   if(coverage<0.80f)continue;
   if(source==null || coverage>best || coverage==best && line.quality>source.quality){source=line;best=coverage;}
  }
  return source==null?anchor:source;
 }

 private static int preferredScript(List<CopyOcr.Candidate> words,int fallback) {
  int latin=0,han=0,deva=0,kana=0,hangul=0;int[] extra=new int[11];
  for(CopyOcr.Candidate word:words)for(int i=0;i<word.text.length();){
   int cp=word.text.codePointAt(i);i+=Character.charCount(cp);
   Character.UnicodeScript script=Character.UnicodeScript.of(cp);
   if(script==Character.UnicodeScript.LATIN)latin++;
   else if(script==Character.UnicodeScript.HAN)han++;
   else if(script==Character.UnicodeScript.DEVANAGARI)deva++;
   else if(script==Character.UnicodeScript.HIRAGANA || script==Character.UnicodeScript.KATAKANA)kana++;
   else if(script==Character.UnicodeScript.HANGUL)hangul++;
   else {int id=ExpandedOcr.script(cp);if(id>=5)extra[id-5]++;}
  }
  int cjk=han+kana;
  int maximum=Math.max(latin,Math.max(cjk,Math.max(deva,hangul))),winner=-1;
  for(int i=0;i<extra.length;i++)if(extra[i]>maximum){maximum=extra[i];winner=i+5;}
  if(winner>=5)return winner;
  if(latin==0 && cjk==0 && deva==0 && hangul==0)return fallback;
  if(latin>=cjk && latin>=deva && latin>=hangul)return 0;
  if(deva>=cjk && deva>=hangul)return 2;
  if(hangul>=cjk)return 4;
  return kana>0?3:1;
 }

 /** A tiny contained model fragment cannot replace a strong, substantially fuller row. */
 private static boolean protects(SourceLine complete,SourceLine partial) {
  boolean unknown=Float.isNaN(complete.confidence);
  if(!unknown && (complete.confidence<0.68f || !Float.isNaN(partial.confidence) && partial.confidence>complete.confidence+0.15f))return false;
  if(complete.letters<Math.max(4,partial.letters*2) || complete.box.width()<partial.box.width()*(unknown?2.0f:1.5f))return false;
  if(complete.wordSpan<complete.box.width()*0.60f)return false;
  return sameBaseline(complete.box,partial.box) && intersection(complete.box,partial.box)/(partial.box.width()*(float)partial.box.height())>=0.8f;
 }

 private static boolean sameBaseline(Rect a,Rect b) {
  float height=Math.max(a.height(),b.height());
  return Math.abs((a.top+a.bottom)-(b.top+b.bottom))<=height*1.1f && Math.min(a.bottom,b.bottom)>Math.max(a.top,b.top);
 }

 private static boolean sameRow(SourceLine a,SourceLine b) {
  if(!sameBaseline(a.box,b.box))return false;
  if(intersection(a.box,b.box)/Math.min(a.box.width()*(float)a.box.height(),b.box.width()*(float)b.box.height())>0.45f)return true;
  for(CopyOcr.Candidate x:a.words)for(CopyOcr.Candidate y:b.words)if(x.normalized.equals(y.normalized) && CopyOcr.sameWord(x,y))return true;
  return false;
 }

 private static float intersection(Rect a,Rect b) {
  int width=Math.min(a.right,b.right)-Math.max(a.left,b.left),height=Math.min(a.bottom,b.bottom)-Math.max(a.top,b.top);
  return width<=0 || height<=0?0:width*(float)height;
 }

 private static Rect clip(Rect source,int width,int height) {
  if(source==null)return null;
  int left=Math.max(0,source.left),top=Math.max(0,source.top),right=Math.min(width,source.right),bottom=Math.min(height,source.bottom);
  return right-left<=3 || bottom-top<=3?null:new Rect(left,top,right,bottom);
 }

 private static Rect union(List<CopyOcr.Candidate> words) {
  Rect box=new Rect(words.get(0).box);
  for(CopyOcr.Candidate word:words){box.left=Math.min(box.left,word.box.left);box.top=Math.min(box.top,word.box.top);box.right=Math.max(box.right,word.box.right);box.bottom=Math.max(box.bottom,word.box.bottom);}
  return box;
 }

 private static boolean unchanged(SourceLine anchor,List<CopyOcr.Candidate> words) {
  if(anchor.words.size()!=words.size())return false;
  for(CopyOcr.Candidate expected:anchor.words){
   boolean found=false;
   for(CopyOcr.Candidate actual:words)if(expected.normalized.equals(actual.normalized) && CopyOcr.sameWord(expected,actual)){found=true;break;}
   if(!found)return false;
  }
  return true;
 }

 private static String join(List<CopyOcr.Candidate> words) {
  StringBuilder text=new StringBuilder();String previous=null;
  for(CopyOcr.Candidate word:words){
   if(previous!=null && needsSpace(previous,word.text))text.append(' ');
   text.append(word.text);previous=word.text;
  }
  return text.toString();
 }

 private static boolean needsSpace(String previous,String next) {
  if(previous.isEmpty() || next.isEmpty())return false;
  int left=previous.codePointBefore(previous.length()),right=next.codePointAt(0);
  if(Character.isWhitespace(left) || Character.isWhitespace(right))return false;
  if(cjk(left) && (cjk(right) || punctuation(right) || ",.!?;:".indexOf(right)>=0))return false;
  return !cjk(right) || !(punctuation(left) || "([{\"".indexOf(left)>=0);
 }

 private static boolean cjk(int cp) {
  Character.UnicodeScript script=Character.UnicodeScript.of(cp);
  return script==Character.UnicodeScript.HAN || script==Character.UnicodeScript.HIRAGANA || script==Character.UnicodeScript.KATAKANA || cp==0x30fc || cp==0xff70 || cp==0x3099 || cp==0x309a;
 }
 private static boolean punctuation(int cp){return cp>=0x3000 && cp<=0x303f || cp>=0xff00 && cp<=0xff65;}
 private static float confidence(float value,float fallback){if(!available(value))value=fallback;return available(value)?value:Float.NaN;}
 private static boolean available(float value){return !Float.isNaN(value) && value>=0 && value<=1;}
 private static int letters(String text){int count=0;for(int i=0;i<text.length();){int cp=text.codePointAt(i);i+=Character.charCount(cp);if(Character.isLetter(cp))count++;}return count;}
}

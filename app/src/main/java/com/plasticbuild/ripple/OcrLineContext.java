package com.plasticbuild.ripple;

import android.graphics.Rect;
import com.google.mlkit.vision.text.Text;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;

/** Recover a short Latin token only inside an independently readable local line. */
final class OcrLineContext {
 private OcrLineContext(){}

 static final class Observation {
  final String text;
  final Rect box;
  final float confidence;
  Observation(String text,Rect box,float confidence){this.text=text;this.box=box;this.confidence=confidence;}
 }

 static boolean[] rescue(Text.Line line,int width,int height){
  List<Observation> words=new ArrayList<>(line.getElements().size());
  for(Text.Element word:line.getElements())words.add(new Observation(word.getText(),
      OcrAcceptance.bounds(word.getBoundingBox(),width,height),word.getConfidence()));
  return rescue(words,line.getConfidence(),0);
 }

 // Some Latin headings have their first glyph reported in the empty gap
 // immediately to its right. Verify the ink before accepting the original
 // reader's letter. This never derives a new letter or retries recognition.
 static Rect clippedInitial(android.graphics.Bitmap source,Text.Line line,Rect box) {
  List<Text.Element> row=line.getElements();
  if(row.size()<3 || box==null || box.width()>.4f*box.height())return null;
  Text.Element initial=row.get(0),one=row.get(1),two=row.get(2);
  return clippedInitial(source,line.getConfidence(),new Observation(initial.getText(),box,initial.getConfidence()),
      new Observation(one.getText(),one.getBoundingBox(),one.getConfidence()),
      new Observation(two.getText(),two.getBoundingBox(),two.getConfidence()));
 }

 static Rect clippedInitial(android.graphics.Bitmap source,float quality,Observation letter,Observation one,Observation two){
  if(source==null || source.getConfig()==android.graphics.Bitmap.Config.HARDWARE ||
      !OcrAcceptance.available(quality) || quality<.75f || !OcrAcceptance.available(letter.confidence) ||
      letter.confidence<.55f || !("A".equals(letter.text) || "I".equals(letter.text) || "a".equals(letter.text)) ||
      !OcrAcceptance.available(one.confidence) || !OcrAcceptance.available(two.confidence) ||
      one.confidence<.75f || two.confidence<.75f || latinLetters(one.text)<3 || latinLetters(two.text)<3 ||
      !adjacent(letter.box,one.box) || !adjacent(one.box,two.box))return null;
  Rect box=letter.box;
  int h=box.height();
  if(h<12 || h>192 || box.width()>.4f*h || box.left<1 || box.top<0 || box.bottom>source.getHeight() ||
     box.right>source.getWidth() || box.right>one.box.left || one.box.left-box.right>.2f*h)return null;
  int x0=Math.max(0,box.left-3*h/2),w=box.right-x0;
  int[] pixels=new int[w*h];
  source.getPixels(pixels,0,w,x0,box.top,w,h);
  int background=gray(pixels[w-1]);
  int left=w,top=h,right=-1,bottom=-1,count=0;
  for(int y=0;y<h;y++)for(int x=0;x<w;x++){
   int difference=Math.abs(gray(pixels[y*w+x])-background);
   // The old bounds must actually be blank, not a weak but well-placed glyph.
   if(x+x0>=box.left && difference>40)return null;
   if(difference<80)continue;
   left=Math.min(left,x);right=Math.max(right,x);top=Math.min(top,y);bottom=Math.max(bottom,y);count++;
  }
  if(right<0 || left==0 || box.left-(x0+right+1)>h*.25f)return null;
  Rect ink=new Rect(x0+left,box.top+top,x0+right+1,box.top+bottom+1);
  int area=ink.width()*ink.height();
  if(ink.width()>h*1.1f || ink.width()<h*.06f || count<area*.10f ||
      (!"I".equals(letter.text) && count>area*.75f) || !adjacent(ink,one.box))return null;
  return ink;
 }
 private static int gray(int pixel){return (77*((pixel>>16)&255)+150*((pixel>>8)&255)+29*(pixel&255))>>8;}

 /** Flags index the original observations. Rescued tokens never become anchors. */
 static boolean[] rescue(List<Observation> words,float lineConfidence,int script){
  boolean[] result=new boolean[words.size()];
  if(script!=0 || words.size()<3)return result;
  boolean[] anchors=new boolean[words.size()];
  List<Integer> order=new ArrayList<>(words.size());
  for(int i=0;i<words.size();i++){
   Observation word=words.get(i);order.add(i);
   anchors[i]=validBox(word.box) && OcrAcceptance.available(word.confidence) && word.confidence>=.75f
       && latinLetters(word.text)>=2 && OcrAcceptance.word(word.text,word.confidence,lineConfidence,0,words.size());
  }
  order.sort(Comparator.comparingInt(i->words.get(i).box==null?Integer.MIN_VALUE:words.get(i).box.left));
  recoverIdentifierGroups(words, order, result, lineConfidence);
  if(!OcrAcceptance.available(lineConfidence) || lineConfidence<.75f)return result;
  for(int position=0;position<order.size();position++){
   int index=order.get(position);Observation word=words.get(index);
   if(!validBox(word.box) || OcrAcceptance.word(word.text,word.confidence,lineConfidence,0,words.size())
       || !OcrAcceptance.available(word.confidence) || word.text==null || word.text.codePointCount(0,word.text.length())!=1)continue;
   boolean letter=latinLetters(word.text)==1 && word.confidence>=.60f;
   boolean punctuation="/\\-\u2013\u2014:;,.!?".contains(word.text) && word.confidence>=.50f;
   if(!letter && !punctuation)continue;
   if(position>0 && position+1<order.size()){
    int left=order.get(position-1),right=order.get(position+1);
    result[index]=anchors[left] && anchors[right] && adjacent(words.get(left).box,word.box)
        && adjacent(word.box,words.get(right).box);
   }
   // A letter can begin/end a phrase. Punctuation needs real words on both sides.
   if(letter && !result[index] && position+2<order.size()){
    int first=order.get(position+1),second=order.get(position+2);
    result[index]=anchors[first] && anchors[second] && adjacent(word.box,words.get(first).box)
        && adjacent(words.get(first).box,words.get(second).box);
   }
   if(letter && !result[index] && position>=2){
    int first=order.get(position-2),second=order.get(position-1);
    result[index]=anchors[first] && anchors[second] && adjacent(words.get(first).box,words.get(second).box)
        && adjacent(words.get(second).box,word.box);
   }
  }
  return result;
 }

 /** Keep weak mixed groups when the reader saw a complete, coherent UPS identifier. */
 private static void recoverIdentifierGroups(List<Observation> words,List<Integer> order,boolean[] result,float lineConfidence){
  for(int start=0;start<order.size();start++){
   StringBuilder identifier=new StringBuilder(18);
   int strongGroups=0;
   Rect previous=null;
   for(int position=start;position<order.size() && identifier.length()<18;position++){
    Observation word=words.get(order.get(position));
    if(!validBox(word.box) || word.text==null || !word.text.matches("[A-Z0-9]{1,18}")
        || !OcrAcceptance.available(word.confidence) || word.confidence<.32f
        || previous!=null && !adjacent(previous,word.box))break;
    if(position==start && !word.text.startsWith("1Z"))break;
    identifier.append(word.text);
    previous=word.box;
    if(word.confidence>=.75f)strongGroups++;
    if(identifier.length()==18 && strongGroups>=2 && validUpsIdentifier(identifier.toString())){
     for(int i=start;i<=position;i++){
      int index=order.get(i);
      Observation group=words.get(index);
      if(!OcrAcceptance.word(group.text,group.confidence,lineConfidence,0,words.size()))result[index]=true;
     }
    }
   }
  }
 }

 static boolean validUpsIdentifier(String text){
  if(!text.matches("1Z[A-Z0-9]{6}[0-9]{10}"))return false;
  int sum=0;
  for(int i=2;i<17;i++){
   char c=text.charAt(i);
   int value=c>='A'?(c-'A'+2)%10:c-'0';
   sum+=value*(i%2==0?1:2);
  }
  return (10-sum%10)%10==text.charAt(17)-'0';
 }

 /** Confirm that the second read contains the original numeric groups in order. */
 static String recoveredUpsIdentifier(String line,String original){
  if(line==null || line.length()>80)return null;
  String candidate=line.trim().toUpperCase(java.util.Locale.ROOT)
      .replaceFirst("^.*#\\s*:?\\s*","").replaceFirst("^TRACKING\\s*:?\\s*","")
      .replaceAll("\\s+","");
  String anchors=original.trim().replaceFirst("^(?:12|IZ|LZ)\\s+(?=[0-9]{3}\\s)", "1Z ");
  if(validUpsIdentifier(candidate) && exactGroupsInOrder(candidate,anchors))return candidate;
  if(candidate.length()!=18 || original.isBlank())return null;
  if(candidate.substring(0,2).matches("12|IZ|LZ")){
   String fixed="1Z"+candidate.substring(2);
   return validUpsIdentifier(fixed) && exactGroupsInOrder(fixed,anchors)?fixed:null;
  }
  // Only repair one visually ambiguous account character when the other reader
  // already confirms several digit groups and the checksum selects one spelling.
  long numericGroups=java.util.Arrays.stream(anchors.split("\\s+")).filter(group->group.matches("[0-9]{2,6}")).count();
  long confirmedDigits=anchors.chars().filter(c->c>='0' && c<='9').count();
  if(numericGroups<3 || confirmedDigits<8 || !candidate.matches("1Z[A-Z0-9]{6}[0-9]{10}"))return null;
  String match=null;
  for(int i=2;i<8;i++){
   if(candidate.charAt(i)!='G')continue;
   for(char alternative:new char[]{'5','6'}){
    String fixed=candidate.substring(0,i)+alternative+candidate.substring(i+1);
    if(validUpsIdentifier(fixed) && exactGroupsInOrder(fixed,anchors)){
     if(match!=null)return null;
     match=fixed;
    }
   }
  }
  return match;
 }

 private static boolean exactGroupsInOrder(String candidate,String original){
  if(original.isBlank())return true;
  int offset=0;
  for(String group:original.trim().split("\\s+")){
   int next=candidate.indexOf(group,offset);
   if(next<0)return false;
   offset=next+group.length();
  }
  return true;
 }

 /** The barcode computes its own checksum, so tolerate a small amount of OCR noise. */
 static boolean barcodeAgreesWithSelection(String candidate,String original){
  if(original.isBlank())return true;
  int offset=0,matches=0,matchedDigits=0,misses=0;
  for(String group:original.trim().split("\\s+")){
   int next=candidate.indexOf(group,offset);
   if(next<0){misses++;continue;}
   offset=next+group.length();
   matches++;
   matchedDigits+=group.length();
  }
  return misses==0 || misses<=2 && matches>=3 && matchedDigits>=8;
 }

 private static int latinLetters(String text){
  if(text==null)return 0;
  return (int)text.codePoints().filter(cp->Character.isLetter(cp) && Character.UnicodeScript.of(cp)==Character.UnicodeScript.LATIN).count();
 }
 private static boolean validBox(Rect box){return box!=null && box.width()>=2 && box.height()>=3;}
 private static boolean adjacent(Rect left,Rect right){
  if(!validBox(left) || !validBox(right))return false;
  float min=Math.min(left.height(),right.height()),max=Math.max(left.height(),right.height());
  float overlap=Math.min(left.bottom,right.bottom)-Math.max(left.top,right.top);
  float gap=right.left-left.right;
  return min>=max*.65f && overlap>=min*.80f
      && Math.abs(left.exactCenterY()-right.exactCenterY())<=max*.20f
      && gap>=-min*.15f && gap<=max*.80f;
 }
}

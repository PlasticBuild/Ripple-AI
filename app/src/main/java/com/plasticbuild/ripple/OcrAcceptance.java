package com.plasticbuild.ripple;

import android.graphics.Rect;
import java.text.Normalizer;

/** Admission checks, separate from cross-reader ranking and original Unicode output. */
public final class OcrAcceptance {
 private OcrAcceptance(){}
 static boolean available(float confidence){return Float.isFinite(confidence) && confidence>=0 && confidence<=1;}
 static float confidence(float word,float line){return available(word)?word:available(line)?line:Float.NaN;}
 static Rect bounds(Rect box,int width,int height){
  if(box==null || width<=0 || height<=0)return null;
  Rect clipped=new Rect(Math.max(0,box.left),Math.max(0,box.top),Math.min(width,box.right),Math.min(height,box.bottom));
  return clipped.width()>=2 && clipped.height()>=3?clipped:null;
 }
 public static boolean word(String text,float rawConfidence,float lineConfidence,int script,int wordsInLine){
  if(text==null || text.trim().isEmpty())return false;
  int significant=0,nativeLetters=0;
  for(int i=0;i<text.length();){
   int cp=text.codePointAt(i);i+=Character.charCount(cp);
   if(Character.isLetterOrDigit(cp))significant++;
   if(Character.isLetter(cp) && matches(cp,script))nativeLetters++;
  }
  // Isolated punctuation and icon-like symbols are not selectable text words.
  if(significant==0 || script>0 && nativeLetters==0)return false;
  float quality=confidence(rawConfidence,lineConfidence);
  boolean lineSupport=wordsInLine>=2 && available(lineConfidence) && lineConfidence>=.85f;
  if(!available(quality))return script==0 && significant>=2;
  if(significant==1)return quality>=.90f || lineSupport && quality>=.45f;
  if(quality>=.60f)return true;
  if(lineSupport && quality>=.45f)return true;
  // These words come from a script-specific confirmation pass (or an imported
  // local reader), where weaker words can belong to a confirmed coherent line.
  return (script>=5 || script<0) && wordsInLine>=2 && available(lineConfidence)
      && lineConfidence>=.60f && quality>=.40f;
 }
 static boolean matches(int cp,int script){
  Character.UnicodeScript unicode=Character.UnicodeScript.of(cp);
  if(script==0)return unicode==Character.UnicodeScript.LATIN;
  if(script==1)return unicode==Character.UnicodeScript.HAN;
  if(script==2)return unicode==Character.UnicodeScript.DEVANAGARI;
  if(script==3)return unicode==Character.UnicodeScript.HAN || unicode==Character.UnicodeScript.HIRAGANA || unicode==Character.UnicodeScript.KATAKANA;
  if(script==4)return unicode==Character.UnicodeScript.HANGUL;
  if(script>=5)return ExpandedOcr.script(cp)==script;
  return Character.isLetter(cp);
 }
 private static int[] letters(String text,int script){
  if(text==null)return new int[0];
  return Normalizer.normalize(text,Normalizer.Form.NFD).codePoints()
      .filter(cp->Character.isLetter(cp) && matches(cp,script)).map(Character::toLowerCase).toArray();
 }
 /** Confirm discovery letters in reading order, allowing a second reader to
  * recover missing words. Normalization never changes the selectable output. */
 static boolean confirmed(String initial,String refined,int script){
  int[] before=letters(initial,script),after=letters(refined,script);
  if(before.length==0 || after.length==0)return false;
  int[] matched=new int[after.length+1];
  for(int value:before){
   int diagonal=0;
   for(int j=1;j<=after.length;j++){
    int previous=matched[j];
    matched[j]=value==after[j-1]?diagonal+1:Math.max(matched[j],matched[j-1]);
    diagonal=previous;
   }
  }
  return matched[after.length]>=Math.ceil(before.length*.80f);
 }
}

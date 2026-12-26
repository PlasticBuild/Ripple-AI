package com.plasticbuild.ripple;

import android.graphics.Rect;
import java.util.Arrays;
import java.util.List;
import org.junit.Test;
import org.junit.runner.RunWith;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.annotation.Config;
import static org.junit.Assert.*;

@RunWith(RobolectricTestRunner.class)
@Config(sdk=35,manifest=Config.NONE)
public class OcrLineContextTest {
 private static OcrLineContext.Observation word(String text,float confidence,int left,int top,int right,int bottom){
  return new OcrLineContext.Observation(text,new Rect(left,top,right,bottom),confidence);
 }
 private static OcrLineContext.Observation word(String text,float confidence,int left,int right){
  return word(text,confidence,left,100,right,130);
 }
 private static boolean[] rescue(OcrLineContext.Observation... words){
  return OcrLineContext.rescue(Arrays.asList(words),.81889206f,0);
 }
 @Test public void measuredHeadingKeepsLeadingAWithOriginalGeometry(){
  OcrLineContext.Observation article=word("A",.7109375f,65,209,116,265);
  Rect original=new Rect(article.box);
  assertFalse(OcrAcceptance.word("A",article.confidence,.81889206f,0,3));
  assertArrayEquals(new boolean[]{true,false,false},rescue(article,
      word("closer",.86067706f,140,209,340,265),word("look",.7832031f,365,209,498,265)));
  assertEquals(original,article.box);assertEquals("A",article.text);
 }
 @Test public void misplacedHeadingNeedsAnEmptyBoxAndAnActualAdjacentGlyph(){
  android.graphics.Bitmap bitmap=android.graphics.Bitmap.createBitmap(520,300,android.graphics.Bitmap.Config.ARGB_8888);
  try {
   bitmap.eraseColor(android.graphics.Color.BLACK);
   OcrLineContext.Observation article=word("A",.5625f,116,205,136,273);
   OcrLineContext.Observation next=word("closer",.827f,140,205,340,273);
   OcrLineContext.Observation last=word("look",.779f,365,205,498,273);
   assertNull(OcrLineContext.clippedInitial(bitmap,.786f,article,next,last));
   for(int y=209;y<265;y++)for(int x=65;x<116;x++){
    int dx=Math.abs(90-x);
    if(Math.abs(dx-(y-209)*25/55)<4 || (y>=245 && y<250 && dx<16))
     bitmap.setPixel(x,y,android.graphics.Color.WHITE);
   }
   Rect found=OcrLineContext.clippedInitial(bitmap,.786f,article,next,last);
   assertNotNull(found);assertTrue(found.contains(90,239));
   assertNull(OcrLineContext.clippedInitial(bitmap,.64f,article,next,last));
   assertNull(OcrLineContext.clippedInitial(bitmap,.786f,word("4",.59f,116,205,136,273),next,last));
   assertNull(OcrLineContext.clippedInitial(bitmap,.786f,word("A",.49f,116,205,136,273),next,last));
   assertNull(OcrLineContext.clippedInitial(bitmap,.786f,article,next,word("look",.52f,365,205,498,273)));
   bitmap.setPixel(128,239,android.graphics.Color.WHITE);
   assertNull(OcrLineContext.clippedInitial(bitmap,.786f,article,next,last));
  }finally{bitmap.recycle();}
 }
 @Test public void measuredFooterKeepsSlashOnlyBetweenReadableWords(){
  List<OcrLineContext.Observation> footer=Arrays.asList(
      word("Separate",.8847656f,67,2296,186,2322),word("words",.8921875f,196,2296,276,2322),
      word("/",.5390625f,285,2296,293,2322),word("separate",.9003906f,302,2296,417,2322),
      word("columns",.8420759f,428,2296,539,2322));
  assertArrayEquals(new boolean[]{false,false,true,false,false},OcrLineContext.rescue(footer,.8681304f,0));
 }
 @Test public void isolatedCharactersAndSingleAnchorStayRejected(){
  assertArrayEquals(new boolean[]{false},rescue(word("A",.71f,10,30)));
  assertArrayEquals(new boolean[]{false,false},rescue(word("A",.71f,10,30),word("word",.9f,40,100)));
  assertArrayEquals(new boolean[]{false,false,false},rescue(word("A",.71f,10,30),word("word",.9f,40,100),word("other",.61f,110,170)));
 }
 @Test public void recoveredLettersCannotBecomeAnchorsForEachOther(){
  assertArrayEquals(new boolean[]{false,false,false},rescue(word("A",.71f,10,30),word("I",.7f,40,50),word("word",.9f,60,120)));
 }
 @Test public void decorativeSymbolsAndStandaloneDigitsStayRejected(){
  for(String token:new String[]{"+","=","♡","0","...","\uFFFD"})
   assertArrayEquals(token,new boolean[]{false,false,false},rescue(word("word",.9f,10,60),word(token,.7f,70,80),word("text",.9f,90,140)));
 }
 @Test public void punctuationAtEitherLineEdgeIsNotRescued(){
  assertArrayEquals(new boolean[]{false,false,false},rescue(word("/",.7f,10,20),word("word",.9f,30,80),word("text",.9f,90,140)));
  assertArrayEquals(new boolean[]{false,false,false},rescue(word("word",.9f,10,60),word("text",.9f,70,120),word("/",.7f,130,140)));
 }
 @Test public void distantColumnsDoNotSupplyContext(){
  assertArrayEquals(new boolean[]{false,false,false},rescue(word("A",.71f,10,30),word("word",.9f,400,450),word("text",.9f,460,510)));
  assertArrayEquals(new boolean[]{false,false,false},rescue(word("word",.9f,10,60),word("/",.7f,70,80),word("text",.9f,500,550)));
 }
 @Test public void differentBaselinesAndFontSizesDoNotSupplyContext(){
  assertArrayEquals(new boolean[]{false,false,false},rescue(word("A",.71f,10,85,30,115),word("word",.9f,40,100),word("text",.9f,110,160)));
  assertArrayEquals(new boolean[]{false,false,false},rescue(word("A",.71f,10,50,30,180),word("word",.9f,40,100),word("text",.9f,110,160)));
 }
 @Test public void invalidOrOverlappingBoxesDoNotSupplyContext(){
  assertArrayEquals(new boolean[]{false,false,false},rescue(new OcrLineContext.Observation("A",null,.71f),word("word",.9f,40,100),word("text",.9f,110,160)));
  assertArrayEquals(new boolean[]{false,false,false},rescue(word("A",.71f,10,55),word("word",.9f,40,100),word("text",.9f,110,160)));
 }
 @Test public void candidateNeedsItsOwnConfidence(){
  for(float confidence:new float[]{.59f,Float.NaN,0f})
   assertArrayEquals(new boolean[]{false,false,false},rescue(word("A",confidence,10,30),word("word",.9f,40,100),word("text",.9f,110,160)));
  assertArrayEquals(new boolean[]{false,false,false},rescue(word("word",.9f,10,60),word("/",.49f,70,80),word("text",.9f,90,140)));
 }
 @Test public void uncertainLineAndNonLatinReaderKeepExistingPolicy(){
  List<OcrLineContext.Observation> words=Arrays.asList(word("A",.71f,10,30),word("word",.9f,40,100),word("text",.9f,110,160));
  assertArrayEquals(new boolean[]{false,false,false},OcrLineContext.rescue(words,.74f,0));
  assertArrayEquals(new boolean[]{false,false,false},OcrLineContext.rescue(words,.82f,1));
  assertArrayEquals(new boolean[]{false,false,false},rescue(word("و",.71f,10,30),word("word",.9f,40,100),word("text",.9f,110,160)));
 }
 @Test public void visualOrderingDoesNotChangeOriginalIndices(){
  assertArrayEquals(new boolean[]{false,true,false},rescue(word("text",.9f,110,160),word("A",.71f,10,30),word("word",.9f,40,100)));
 }
 @Test public void completeTrackingIdentifierKeepsWeakMixedGroups(){
  assertArrayEquals(new boolean[]{true,false,true,false,false,false},rescue(
      word("1Z",.40f,10,45),word("460",.95f,53,104),word("AB2",.43f,112,163),
      word("03",.97f,171,206),word("1234",.93f,214,282),word("5677",.92f,290,358)));
 }
 @Test public void incompleteTrackingIdentifierDoesNotRescueWeakGroups(){
  assertArrayEquals(new boolean[]{false,false,false},rescue(
      word("1Z",.40f,10,45),word("460",.95f,53,104),word("AB2",.43f,112,163)));
 }
 @Test public void croppedReadMustMatchThePrimaryGroupsAndCheckDigit(){
  assertEquals("1Z460AB20312345677",OcrLineContext.recoveredUpsIdentifier("1Z 460 AB2 03 1234 5677","460 03 1234 5677"));
  assertNull(OcrLineContext.recoveredUpsIdentifier("1Z 460 AB2 03 1234 5678","460 03 1234 5678"));
  assertNull(OcrLineContext.recoveredUpsIdentifier("1Z 460 AB2 03 1234 5677","460 08 1234 5677"));
 }
 @Test public void barcodeRequiresSeveralMatchingGroupsWhenOcrMadeMistakes(){
  assertTrue(OcrLineContext.barcodeAgreesWithSelection("1Z460AB20312345677","19 460 03 1235 5677"));
  assertFalse(OcrLineContext.barcodeAgreesWithSelection("1Z460AB20312345677","19 460 04 1235 5677"));
 }
 @Test public void croppedReadHandlesPrefixAndConfirmsTheSurvivingGroups(){
  String original="460 03 1234 5677";
  assertEquals("1Z460AB20312345677",OcrLineContext.recoveredUpsIdentifier("G #: 12 460 AB2 03 1234 5677",original));
  assertEquals("1Z460AB20312345677",OcrLineContext.recoveredUpsIdentifier("1Z 460 AB2 03 1234 5677","1Z 460 03 1234 5677"));
  assertNull(OcrLineContext.recoveredUpsIdentifier("IZ 460 AB2 03 1234 5678",original));
  String wrapped="12 460 03 1234\n5677";
  assertTrue(CopyOcr.canRetryUpsTrackingSelection(new Rect(0,0,610,90),wrapped));
  assertEquals("1Z460AB20312345677",OcrLineContext.recoveredUpsIdentifier("1Z 460 AB2 03 1234 5677",wrapped));
 }

 @Test public void skewedLabelAccountCharacterNeedsOneChecksumMatchAndStrongAnchors(){
  String mistaken="1Z 460 ABG 03 1234 5671";
  assertEquals("1Z460AB50312345671",OcrLineContext.recoveredUpsIdentifier(mistaken,"12 460 03 1234\n5671"));
  assertNull(OcrLineContext.recoveredUpsIdentifier(mistaken,"460 5671"));
  assertNull(OcrLineContext.recoveredUpsIdentifier(mistaken,"460 03 1234 5678"));
 }

 @Test public void barcodeIsRecognizedAboveOrInsideTheCircledArea(){
  var bitmap=android.graphics.Bitmap.createBitmap(460,260,android.graphics.Bitmap.Config.ARGB_8888);
  try {
   bitmap.eraseColor(android.graphics.Color.WHITE);
   var barcode=new com.google.zxing.oned.Code128Writer().encode("1Z460AB20312345677",
       com.google.zxing.BarcodeFormat.CODE_128,350,38);
   int[] pixels=new int[350*38];
   for(int y=0;y<38;y++)for(int x=0;x<350;x++)pixels[y*350+x]=barcode.get(x,y)?0xff000000:0xffffffff;
   bitmap.setPixels(pixels,0,350,55,70,350,38);
   String groups="460 03 1234 5677";
   assertEquals("1Z460AB20312345677",CopyOcr.readNearbyUpsBarcode(bitmap,new Rect(95,112,365,145),groups));
   assertEquals("1Z460AB20312345677",CopyOcr.readNearbyUpsBarcode(bitmap,new Rect(85,65,375,125),groups));
   assertNull(CopyOcr.readNearbyUpsBarcode(bitmap,new Rect(95,112,365,145),"850 12 8322 3511"));
  } finally { bitmap.recycle(); }
 }
}

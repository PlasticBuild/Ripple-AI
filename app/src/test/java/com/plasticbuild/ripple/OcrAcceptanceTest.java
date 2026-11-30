package com.plasticbuild.ripple;
import org.junit.Test;
import static org.junit.Assert.*;
/** Replay observations exercise admission, not native model execution. */
public class OcrAcceptanceTest {
 @Test public void isolatedSymbolsDoNotBecomeWords(){
  for(String t:new String[]{null,"","  ","—","...","=","+","/","♡","\uFFFD"}) assertFalse(String.valueOf(t),OcrAcceptance.word(t,.99f,.99f,0,1));
 }
 @Test public void weakWallpaperAndIconFragmentsAreRejected(){
  assertFalse(OcrAcceptance.word("rn",.12f,.22f,0,1));assertFalse(OcrAcceptance.word("lll",.39f,.46f,0,1));
  assertFalse(OcrAcceptance.word("I",.68f,.68f,0,1));assertFalse(OcrAcceptance.word("ก",.39f,.46f,15,1));
 }
 @Test public void ordinaryWordsNeedReliableWordOrLineEvidence(){
  assertTrue(OcrAcceptance.word("Gallery",.60f,.60f,0,1));assertFalse(OcrAcceptance.word("Gallery",.59f,.70f,0,1));
  assertTrue(OcrAcceptance.word("from",.45f,.85f,0,4));assertFalse(OcrAcceptance.word("from",.44f,.85f,0,4));assertFalse(OcrAcceptance.word("from",.45f,.84f,0,4));
 }
 @Test public void TurkishAndOtherLatinTextKeepsItsOriginalCharacters(){
  for(String t:new String[]{"sakalı","test","etmek","şeker","İstanbul","çığ","görüşürüz","déjà","façade","Straße","Łódź","điện"}) assertTrue(t,OcrAcceptance.word(t,.91f,.92f,0,3));
 }
 @Test public void shortWordsRemainWithoutWeakIsolatedSingleLetters(){
  assertTrue(OcrAcceptance.word("to",.61f,.65f,0,1));assertTrue(OcrAcceptance.word("a",.90f,.90f,0,1));assertFalse(OcrAcceptance.word("a",.89f,.89f,0,1));
  assertTrue(OcrAcceptance.word("I",.45f,.85f,0,3));assertFalse(OcrAcceptance.word("I",.44f,.85f,0,3));
 }
 @Test public void numericLabelsAndTimesRemainCopyable(){
  for(String t:new String[]{"843","8:21","48%","12.5","2026-10-01","١٢٣"}) assertTrue(t,OcrAcceptance.word(t,.86f,.89f,0,1));
  assertTrue(OcrAcceptance.word("0",.95f,.95f,0,1));assertFalse(OcrAcceptance.word("0",.55f,.55f,0,1));
 }
 @Test public void nativeReadersKeepTheirOwnScripts(){
  String[] words={"中文","नमस्ते","ありがとう","안녕하세요","مرحبا","Привет","สวัสดี"};int[] scripts={1,2,3,4,5,6,15};
  for(int i=0;i<words.length;i++)assertTrue(words[i],OcrAcceptance.word(words[i],.80f,.85f,scripts[i],1));
  assertTrue(OcrAcceptance.word("猫",.95f,.95f,1,1));assertTrue(OcrAcceptance.word("家",.45f,.85f,3,3));assertTrue(OcrAcceptance.word("و",.95f,.95f,5,1));
 }
 @Test public void foreignReadersNeedNativeScriptEvidence(){
  assertFalse(OcrAcceptance.word("Gallery",.99f,.99f,1,1));assertFalse(OcrAcceptance.word("مرحبا",.99f,.99f,1,1));
  assertFalse(OcrAcceptance.word("中文",.99f,.99f,5,1));assertFalse(OcrAcceptance.word("Привет",.99f,.99f,15,1));assertFalse(OcrAcceptance.word("843",.99f,.99f,1,1));
 }
 @Test public void confirmedNativeLinesCanKeepTheirWeakerWords(){
  assertTrue(OcrAcceptance.word("مرحبا",.40f,.60f,5,3));assertFalse(OcrAcceptance.word("مرحبا",.39f,.60f,5,3));
  assertFalse(OcrAcceptance.word("مرحبا",.40f,.59f,5,3));assertFalse(OcrAcceptance.word("مرحبا",.40f,.60f,5,1));assertTrue(OcrAcceptance.word("çeşme",.40f,.60f,-1,3));
 }
 @Test public void unknownWordConfidenceCanUseReliableLineEvidence(){
  assertTrue(OcrAcceptance.word("Gallery",Float.NaN,Float.NaN,0,1));assertTrue(OcrAcceptance.word("sakalı",Float.NaN,Float.NaN,0,1));
  assertFalse(OcrAcceptance.word("I",Float.NaN,Float.NaN,0,1));assertFalse(OcrAcceptance.word("مرحبا",Float.NaN,Float.NaN,5,1));assertFalse(OcrAcceptance.word("中文",Float.NaN,Float.NaN,1,1));
  assertTrue(OcrAcceptance.word("مرحبا",Float.NaN,.85f,5,3));assertTrue(OcrAcceptance.word("مرحبا",Float.NaN,.70f,5,1));
 }
 @Test public void zeroConfidenceIsNotUnavailableConfidence(){
  assertFalse(OcrAcceptance.word("Gallery",0f,0f,0,1));assertFalse(OcrAcceptance.word("sakalı",0f,Float.NaN,0,1));assertFalse(OcrAcceptance.word("مرحبا",0f,.99f,5,3));
 }
 @Test public void confirmationAllowsCaseMarksAndRecoveredWords(){
  assertTrue(OcrAcceptance.confirmed("şeker","SEKER",0));assertTrue(OcrAcceptance.confirmed("مرحبا","مَرْحَبًا",5));
  assertTrue(OcrAcceptance.confirmed("مرحب","مرحبا",5));assertTrue(OcrAcceptance.confirmed("سلا","سلام",5));assertTrue(OcrAcceptance.confirmed("สวัสดี","สวัสดี",15));
  assertTrue(OcrAcceptance.confirmed("שלום","שלוםעולם",10));
 }
 @Test public void confirmationRejectsDifferentWordsAndNonNativeContent(){
  assertFalse(OcrAcceptance.confirmed("sakalı","tears",0));assertFalse(OcrAcceptance.confirmed("中文","中心",1));assertFalse(OcrAcceptance.confirmed("مرحبا","مرحلة",5));
  assertFalse(OcrAcceptance.confirmed("...","...",0));assertFalse(OcrAcceptance.confirmed("843","843",0));assertFalse(OcrAcceptance.confirmed("Gallery","Gallery",1));
  assertFalse(OcrAcceptance.confirmed("مرحبا","Gallery",5));assertFalse(OcrAcceptance.confirmed("ı","i",0));
 }
}

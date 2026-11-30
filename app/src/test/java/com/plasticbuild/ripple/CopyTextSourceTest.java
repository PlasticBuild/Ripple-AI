package com.plasticbuild.ripple;
import android.graphics.RectF;
import org.junit.Test;
import org.junit.runner.RunWith;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.annotation.Config;
import java.util.*;
import static org.junit.Assert.*;
@RunWith(RobolectricTestRunner.class)
@Config(sdk=35, manifest=Config.NONE)
public class CopyTextSourceTest {
 private OcrWord word(String text,float x,float y,float width){return new RecognizedWord(text,new RectF(x,y,x+width,y+24));}
 @Test public void localColumnsStaySeparateAcrossDensities(){
  for(float scale:new float[]{.5f,1f,2f,3f}) for(float gutter:new float[]{60f,120f,360f}) {
   List<OcrWord> words=new ArrayList<>();
   for(int row=0;row<5;row++)for(int side=0;side<2;side++)for(int column=0;column<4;column++) {
    float x=(side*(200+gutter)+column*50)*scale, y=row*36*scale;
    words.add(new RecognizedWord((side==0?"L":"R")+row+column,new RectF(x,y,x+40*scale,y+24*scale)));
   }
   List<Object> selected=CopySelection.select(words,0,35);assertEquals(20,selected.size());
   for(Object value:selected)assertTrue(((OcrWord)value).text().startsWith("L"));
   assertFalse(CopySelection.sameRegion(words,0,4));assertTrue(((OcrWord)words.get(CopySelection.constrain(words,0,28))).text().startsWith("L3"));CopySelection.release();
  }
 }
 @Test public void typedWordsPreserveTurkishAndFindWrappedPhrases(){
  List<OcrWord> words=Arrays.asList(word("sakalı",0,0,60),word("unrelated",400,0,90),word("test",70,0,40),word("etmek",0,36,60));
  List<Object> local=CopySelection.select(words,0,3);assertEquals("sakalı test\netmek",CopyOcr.selectionText(local));
  CopyOcr.IndexedText indexed=CopyOcr.indexedText(local);
  for(int i=0;i<local.size();i++)assertEquals(((OcrWord)local.get(i)).text(),indexed.text.substring(indexed.starts[i],indexed.ends[i]));
  List<CopyFindIndex.Hit> hits=CopyFindIndex.matches(words,"SAKALI TEST ETMEK");assertEquals(1,hits.size());assertArrayEquals(new int[]{0,2,3},hits.get(0).indices);
  assertTrue(CopyFindIndex.matches(words,"sakalı unrelated").isEmpty());
 }
 @Test public void rightToLeftCopyUsesLogicalWordOrder(){
  List<OcrWord> words=Arrays.asList(word("بالعالم",0,0,80),word("مرحبا",100,0,60));assertEquals("مرحبا بالعالم",CopyOcr.selectionText(words));
  CopyOcr.IndexedText indexed=CopyOcr.indexedText(words);
  for(int i=0;i<words.size();i++)assertEquals(words.get(i).text(),indexed.text.substring(indexed.starts[i],indexed.ends[i]));assertEquals(1,CopyFindIndex.matches(words,"مرحبا بالعالم").size());
 }
 @Test public void replacedWordsInvalidateGeometryAndEmptyFindIsSafe(){
  List<OcrWord> mutable=new ArrayList<>(Arrays.asList(word("old",0,0,50),word("screen",60,0,70)));assertEquals(1,CopySelection.groups(mutable).size());
  mutable.clear();mutable.add(word("new",400,200,70));assertEquals("new",CopyOcr.selectionText(CopySelection.select(mutable,0,0)));
  assertTrue(CopyFindIndex.matches(mutable,"old").isEmpty());assertTrue(CopyFindIndex.matches(mutable,"").isEmpty());CopySelection.release();
 }
}

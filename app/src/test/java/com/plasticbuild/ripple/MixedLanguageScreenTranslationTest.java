package com.plasticbuild.ripple;

import android.graphics.Rect;
import java.util.*;
import org.junit.Test;
import org.junit.runner.RunWith;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.annotation.Config;
import static org.junit.Assert.*;

/** Synthetic detector decisions exercise the production assignment/grouping path without model or network. */
@RunWith(RobolectricTestRunner.class)
@Config(sdk=35)
public class MixedLanguageScreenTranslationTest {
    private static final String FRENCH="Bonjour, le cercle bleu est en haut.";
    private static final String SPANISH="Hola, el círculo azul está arriba.";
    private static final String ENGLISH="The blue circle is near the top.";
    private static ScreenTranslator.Region row(String text,int index,int block){
        ScreenTranslator.Region r=new ScreenTranslator.Region(new Rect(30,40+index*48,650,80+index*48),text);
        r.block=block;r.script=0;return r;
    }
    private static String joined(ScreenTranslator.Region... rows){return ScreenTranslationPlan.translationText(ScreenTranslationPlan.text(Arrays.asList(rows)));}
    private static List<String> languages(List<ScreenTranslator.Region> rows){
        List<String> result=new ArrayList<>();for(ScreenTranslator.Region row:rows)result.add(row.language);return result;
    }
    private static final class Detector implements ScreenTranslationPlan.LanguageDetector {
        final Map<String,String> answers=new HashMap<>();final List<String> calls=new ArrayList<>();
        Detector answer(String text,boolean independent,String language){answers.put(independent+":"+text,language);return this;}
        public String detect(String text,boolean independent){
            String key=independent+":"+text;calls.add(key);
            assertTrue("Unexpected context or detector request: "+key,answers.containsKey(key));return answers.get(key);
        }
    }
    private static Detector sentences(){return new Detector().answer(FRENCH,true,"fr").answer(SPANISH,true,"es").answer(ENGLISH,true,"en");}

    @Test public void referenceRowsStaySearchableButNeverInheritTheSurroundingLanguage()throws Exception {
        for(String input:Arrays.asList("auto","fr")){
            List<ScreenTranslator.Region> rows=Arrays.asList(row(FRENCH,0,4),row("1234 5678 9012 3456 7890 12",1,4),
                row("https://example.org/A",2,4),row("AZ-123456",3,4),row(FRENCH,4,4));
            Detector detector=sentences();
            ScreenTranslationPlan.assignLanguages(rows,input,detector);
            assertEquals(Arrays.asList("fr","zxx","zxx","zxx","fr"),languages(rows));
            assertEquals("auto".equals(input)?2:0,detector.calls.size());
            List<ScreenTranslator.Region> units=ScreenTranslationPlan.units(rows);
            assertEquals(rows,units);
            assertSame(rows.get(1),units.get(1));
        }
    }

    @Test public void inlineAddressDoesNotVoteOnTheLanguage()throws Exception {
        List<ScreenTranslator.Region> rows=Collections.singletonList(row(FRENCH+" https://example.org/docs",0,0));
        Detector detector=sentences();
        ScreenTranslationPlan.assignLanguages(rows,"auto",detector);
        assertEquals(Collections.singletonList("fr"),languages(rows));
        assertEquals(1,detector.calls.size());
    }

    @Test public void neighboringSentencesKeepThreeLanguagesInsideOneOcrBlock()throws Exception {
        List<ScreenTranslator.Region> rows=Arrays.asList(row(FRENCH,0,4),row(SPANISH,1,4),row(ENGLISH,2,4));
        Detector detector=sentences();ScreenTranslationPlan.assignLanguages(rows,"auto",detector);
        assertEquals(Arrays.asList("fr","es","en"),languages(rows));
        List<ScreenTranslator.Region> requests=ScreenTranslationPlan.units(rows);
        assertEquals(3,requests.size());assertEquals(Arrays.asList("fr","es","en"),languages(requests));
        assertEquals(FRENCH,requests.get(0).original);assertEquals(SPANISH,requests.get(1).original);
        assertEquals(3,detector.calls.size());
    }

    @Test public void neighboringSentencesKeepLanguagesAcrossSeparateOcrBlocks()throws Exception {
        List<ScreenTranslator.Region> rows=Arrays.asList(row(FRENCH,0,1),row(SPANISH,1,2),row(ENGLISH,2,3));
        ScreenTranslationPlan.assignLanguages(rows,"auto",sentences());
        assertEquals(Arrays.asList("fr","es","en"),languages(ScreenTranslationPlan.units(rows)));
    }

    @Test public void knownConflictsAreBoundariesEvenWhenOcrBlockMatches(){
        ScreenTranslator.Region first=row(FRENCH,0,7),next=row(SPANISH,1,7);
        assertTrue(ScreenTranslationPlan.adjacent(first,next));
        first.language="fr";next.language="es";
        assertFalse(ScreenTranslationPlan.adjacent(first,next));
        assertEquals(2,ScreenTranslationPlan.paragraphs(Arrays.asList(first,next)).size());
    }

    @Test public void unknownBetweenConflictingSentencesDoesNotBorrowEitherLanguage()throws Exception {
        ScreenTranslator.Region first=row(FRENCH,0,5),unknown=row("…",1,5),last=row(SPANISH,2,5);
        List<ScreenTranslator.Region> rows=Arrays.asList(first,unknown,last);
        Detector detector=sentences().answer("…",false,"und");
        ScreenTranslationPlan.assignLanguages(rows,"auto",detector);
        assertEquals(Arrays.asList("fr","und","es"),languages(rows));
        assertEquals(3,ScreenTranslationPlan.units(rows).size());
        assertFalse(detector.calls.contains("false:"+joined(first,unknown,last)));
    }

    @Test public void wrappedAmbiguousFragmentUsesConsistentLocalSentenceContext()throws Exception {
        ScreenTranslator.Region first=row("sur",0,2),last=row(FRENCH,1,2);
        List<ScreenTranslator.Region> rows=Arrays.asList(first,last);
        Detector detector=sentences().answer(joined(first,last),false,"fr");
        ScreenTranslationPlan.assignLanguages(rows,"auto",detector);
        assertEquals(Arrays.asList("fr","fr"),languages(rows));
        assertEquals(1,ScreenTranslationPlan.units(rows).size());
        assertEquals(2,detector.calls.size());
    }

    @Test public void agreeingSentenceNeighborsResolveAnUnknownCaptionBridge()throws Exception {
        ScreenTranslator.Region first=row(FRENCH,0,2),middle=row("…",1,2),last=row("Je suis ici.",2,2);
        List<ScreenTranslator.Region> rows=Arrays.asList(first,middle,last);
        Detector detector=sentences().answer(last.original,true,"fr").answer(joined(first,middle,last),false,"und");
        ScreenTranslationPlan.assignLanguages(rows,"auto",detector);
        assertEquals(Arrays.asList("fr","fr","fr"),languages(rows));
    }

    @Test public void conflictingParagraphVoteCannotReplaceAConfidentSentence()throws Exception {
        ScreenTranslator.Region first=row(FRENCH,0,2),last=row("…",1,2);
        Detector detector=sentences().answer(joined(first,last),false,"es").answer(last.original,false,"und");
        List<ScreenTranslator.Region> rows=Arrays.asList(first,last);
        ScreenTranslationPlan.assignLanguages(rows,"auto",detector);
        assertEquals(Arrays.asList("fr","und"),languages(rows));
    }

    @Test public void uncertainSentenceCanStillUseTheLocalCaptionDecision()throws Exception {
        ScreenTranslator.Region first=row(FRENCH,0,2),last=row("ici",1,2);
        Detector detector=new Detector().answer(FRENCH,true,"und").answer(joined(first,last),false,"fr");
        List<ScreenTranslator.Region> rows=Arrays.asList(first,last);
        ScreenTranslationPlan.assignLanguages(rows,"auto",detector);
        assertEquals(Arrays.asList("fr","fr"),languages(rows));
    }

    @Test public void shortHanCaptionKeepsCombinedContextAcrossReaderAndBlockIds()throws Exception {
        ScreenTranslator.Region first=row("分离式按键，",0,1),last=row("防止误触手感更顺畅",1,2);
        first.script=1;last.script=3;first.language="ja";last.language="zh";
        List<ScreenTranslator.Region> rows=Arrays.asList(first,last);
        Detector detector=new Detector().answer(joined(first,last),false,"zh");
        ScreenTranslationPlan.assignLanguages(rows,"auto",detector);
        assertEquals(Arrays.asList("zh","zh"),languages(rows));
        assertEquals(1,detector.calls.size());assertEquals(1,ScreenTranslationPlan.units(rows).size());
    }

    @Test public void shortJapaneseHanAndKanaCaptionUsesCombinedJapaneseContext()throws Exception {
        ScreenTranslator.Region first=row("快適な操作",0,1),last=row("なめらかな動き",1,2);
        first.script=1;last.script=3;
        Detector detector=new Detector().answer(joined(first,last),false,"ja");
        List<ScreenTranslator.Region> rows=Arrays.asList(first,last);
        ScreenTranslationPlan.assignLanguages(rows,"auto",detector);
        assertEquals(Arrays.asList("ja","ja"),languages(rows));assertEquals(1,detector.calls.size());
    }

    @Test public void fourHanCardsKeepFourLocalContextsWithoutPageWideVoting()throws Exception {
        String[] headings={"流线型收腰，","中高背设计，","分离式按键，","磨砂手感，"};
        String[] captions={"更易抓握","支撑掌心操控更灵活","防止误触手感更顺畅","防滑耐磨"};
        List<ScreenTranslator.Region> rows=new ArrayList<>();Detector detector=new Detector();
        for(int i=0;i<4;i++){
            ScreenTranslator.Region first=row(headings[i],i*5,i*2),last=row(captions[i],i*5+1,i*2+1);
            first.script=1;last.script=3;rows.add(first);rows.add(last);
            detector.answer(joined(first,last),false,"zh");
        }
        ScreenTranslationPlan.assignLanguages(rows,"auto",detector);
        assertEquals(4,detector.calls.size());assertEquals(4,ScreenTranslationPlan.units(rows).size());
        for(ScreenTranslator.Region region:rows)assertEquals("zh",region.language);
    }

    @Test public void scriptFallbackDoesNotBecomeAConfidentSentenceVote(){
        assertEquals("und",TranslationLanguages.confident(Collections.emptyList(),"中文标签"));
        assertEquals("zh",TranslationLanguages.resolve(Collections.emptyList(),"中文标签"));
    }

    @Test public void sentencePolicyRetainsShortCompleteLatinSentencesButNotTinyCaptions(){
        assertTrue(TranslationLanguages.independentLine("Je suis ici."));
        assertTrue(TranslationLanguages.independentLine("\"Je suis ici.\""));
        assertTrue(TranslationLanguages.independentLine("A blue circle is visible"));
        assertFalse(TranslationLanguages.independentLine("in blue"));
        assertFalse(TranslationLanguages.independentLine("防滑耐磨。"));
        assertFalse(TranslationLanguages.independentLine("支撑掌心操控更灵活"));
    }

    @Test public void separateColumnsCannotBorrowOneAnotherLanguage()throws Exception {
        ScreenTranslator.Region first=row("bonjour",0,1),last=row("hola",0,2);
        last.box.offset(700,0);
        Detector detector=new Detector().answer(first.original,false,"fr").answer(last.original,false,"es");
        List<ScreenTranslator.Region> rows=Arrays.asList(first,last);
        ScreenTranslationPlan.assignLanguages(rows,"auto",detector);
        assertEquals(Arrays.asList("fr","es"),languages(rows));assertEquals(2,detector.calls.size());
    }

    @Test public void explicitInputLanguageDoesNotInvokeAutomaticDetection()throws Exception {
        List<ScreenTranslator.Region> rows=Arrays.asList(row(FRENCH,0,1),row(SPANISH,1,1),row(ENGLISH,2,1));
        ScreenTranslationPlan.assignLanguages(rows,"fr",(text,independent)->{throw new AssertionError("Manual input must not detect");});
        assertEquals(Arrays.asList("fr","fr","fr"),languages(rows));
    }

    @Test(expected=InterruptedException.class) public void cancellationInterruptsDetectionWithoutReplacingTheDecision()throws Exception {
        ScreenTranslationPlan.assignLanguages(Collections.singletonList(row(FRENCH,0,1)),"auto",
            (text,independent)->{throw new InterruptedException("synthetic cancellation");});
    }
}

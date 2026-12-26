package com.plasticbuild.ripple;

import android.graphics.Rect;
import java.util.*;

/** Local text context and safe paragraph boxes; never votes across the whole screen. */
final class ScreenTranslationPlan {
    // BCP 47 "no linguistic content". Retain these boxes for Find and collision checks.
    static final String VERBATIM = "zxx";
    static List<List<ScreenTranslator.Region>> paragraphs(List<ScreenTranslator.Region> source) {
        List<ScreenTranslator.Region> ordered=new ArrayList<>(source);
        Collections.sort(ordered,(a,b)->a.box.top==b.box.top?Integer.compare(a.box.left,b.box.left):Integer.compare(a.box.top,b.box.top));
        List<List<ScreenTranslator.Region>> result=new ArrayList<>();
        for(ScreenTranslator.Region region:ordered){
            List<ScreenTranslator.Region> chosen=null;int best=Integer.MAX_VALUE;
            // OCR often splits the two lines of a short label into separate blocks.
            // Prefer its same block, then only a strongly aligned adjacent line.
            for(int i=result.size()-1;i>=Math.max(0,result.size()-32);i--){
                List<ScreenTranslator.Region> candidate=result.get(i);
                ScreenTranslator.Region last=candidate.get(candidate.size()-1);
                if(!adjacent(last,region))continue;
                int score=(last.block==region.block?0:100000)+Math.max(0,region.box.top-last.box.bottom);
                if(score<best){best=score;chosen=candidate;}
            }
            if(chosen==null){chosen=new ArrayList<>();result.add(chosen);}
            chosen.add(region);
        }
        return result;
    }

    static boolean adjacent(ScreenTranslator.Region first,ScreenTranslator.Region next) {
        if(VERBATIM.equals(first.language)||VERBATIM.equals(next.language))return false;
        if(known(first.language)&&known(next.language)&&!first.language.equals(next.language))return false;
        int firstWriting=writingSystem(first.original),nextWriting=writingSystem(next.original);
        if(firstWriting>=0&&nextWriting>=0&&firstWriting!=nextWriting)return false;
        float height=Math.max(first.box.height(),next.box.height());
        float small=Math.min(first.box.height(),next.box.height());
        if(small<=0)return false;
        int gap=next.box.top-first.box.bottom;
        // Same-row columns and separate labels are not wrapped sentence lines.
        if(next.box.top<=first.box.top+first.box.height()/2 || gap>height*0.9f || gap<-height*0.4f)return false;
        int overlap=Math.min(first.box.right,next.box.right)-Math.max(first.box.left,next.box.left);
        if(first.block!=next.block){
            boolean sameLanguage=first.language!=null&&first.language.equals(next.language)&&!"und".equals(first.language);
            boolean sameWriting=firstWriting>=0&&firstWriting==nextWriting;
            if(first.script!=next.script&&!sameLanguage&&!sameWriting||height>small*1.5f||gap>small*.65f||
                Math.abs(first.box.left-next.box.left)>small*.45f||
                overlap<Math.min(first.box.width(),next.box.width())*.6f)return false;
        }
        return overlap>=Math.min(first.box.width(),next.box.width())*0.35f
            || Math.abs(first.box.left-next.box.left)<=height*0.6f;
    }

    interface LanguageDetector { String detect(String text,boolean independent) throws Exception; }
    private static boolean known(String language){return language!=null&&!"und".equals(language);}
    private static String detected(LanguageDetector detector,String text,boolean independent)throws Exception {
        String normalized=translationText(text);
        String sample=new LocalTranslationText(normalized).detectionText();
        String language=detector.detect(sample.isEmpty()?normalized:sample,independent);
        return known(language)?language:"und";
    }

    static void assignLanguages(List<ScreenTranslator.Region> source,String input,LanguageDetector detector)throws Exception {
        boolean automatic="auto".equals(input);
        for(ScreenTranslator.Region region:source) {
            region.language=new LocalTranslationText(region.original).literalRow()?VERBATIM:(automatic?"und":input);
        }
        if(!automatic)return;
        // Form only local geometric context before installing independent language boundaries.
        for(List<ScreenTranslator.Region> paragraph:paragraphs(source)){
            if(VERBATIM.equals(paragraph.get(0).language))continue;
            Set<String> anchors=new HashSet<>();boolean unresolved=false;
            for(ScreenTranslator.Region region:paragraph){
                if(TranslationLanguages.independentLine(region.original))
                    region.language=detected(detector,region.original,true);
                if(known(region.language))anchors.add(region.language);else unresolved=true;
            }
            if(!unresolved)continue;
            if(anchors.isEmpty()){
                String context=detected(detector,text(paragraph),false);
                for(ScreenTranslator.Region region:paragraph)region.language=context;
                continue;
            }
            String context="und";
            if(anchors.size()==1){
                String anchor=anchors.iterator().next();
                String paragraphVote=detected(detector,text(paragraph),false);
                // A contradictory paragraph vote cannot overwrite a confidently identified line.
                if(!known(paragraphVote)||anchor.equals(paragraphVote))context=anchor;
            }
            for(int i=0;i<paragraph.size();){
                if(known(paragraph.get(i).language)){i++;continue;}
                int end=i+1;while(end<paragraph.size()&&!known(paragraph.get(end).language))end++;
                String language=context;
                if(!known(language)){
                    language=detected(detector,text(paragraph.subList(i,end)),false);
                    // Conflicting neighbors leave an ambiguous bridge unresolved.
                    if(!known(language)&&anchors.size()>1)language=neighborLanguage(paragraph,i,end);
                }
                for(int j=i;j<end;j++)paragraph.get(j).language=language;
                i=end;
            }
        }
    }

    /** Reader provenance can differ for the same Han caption; page-wide language votes are never used. */
    private static int writingSystem(String text){
        Map<Character.UnicodeScript,Integer> counts=new HashMap<>();
        if(text!=null)for(int i=0;i<text.length();){int cp=text.codePointAt(i);i+=Character.charCount(cp);if(!Character.isLetter(cp))continue;
            Character.UnicodeScript script=Character.UnicodeScript.of(cp);
            if(script==Character.UnicodeScript.HIRAGANA||script==Character.UnicodeScript.KATAKANA)script=Character.UnicodeScript.HAN;
            if(script!=Character.UnicodeScript.COMMON&&script!=Character.UnicodeScript.INHERITED)counts.put(script,counts.getOrDefault(script,0)+1);
        }
        Character.UnicodeScript best=null;int maximum=0;
        for(Map.Entry<Character.UnicodeScript,Integer> entry:counts.entrySet())if(entry.getValue()>maximum||entry.getValue()==maximum&&best!=null&&entry.getKey().ordinal()<best.ordinal()){best=entry.getKey();maximum=entry.getValue();}
        return best==null?-1:best.ordinal();
    }

    /** These are visual wraps in one measured paragraph, not separate translation requests. */
    static String translationText(String text){return text==null?"":text.replaceAll("[\\r\\n]+"," ").trim();}

    static String text(List<ScreenTranslator.Region> parts) {
        StringBuilder result=new StringBuilder();
        for(ScreenTranslator.Region part:parts){if(result.length()>0)result.append('\n');result.append(part.original);}
        return result.toString();
    }

    static String neighborLanguage(List<ScreenTranslator.Region> paragraph,int start,int end) {
        String before=start>0?paragraph.get(start-1).language:"und";
        String after=end<paragraph.size()?paragraph.get(end).language:"und";
        if(before==null)before="und";if(after==null)after="und";
        if(!"und".equals(before)&&!"und".equals(after)&&!before.equals(after))return "und";
        return !"und".equals(before)?before:after;
    }

    static List<ScreenTranslator.Region> units(List<ScreenTranslator.Region> source) {
        List<ScreenTranslator.Region> result=new ArrayList<>();
        for(List<ScreenTranslator.Region> paragraph:paragraphs(source)){
            List<ScreenTranslator.Region> sameLanguage=new ArrayList<>();
            for(ScreenTranslator.Region region:paragraph){
                if(!sameLanguage.isEmpty()&&!Objects.equals(sameLanguage.get(0).language,region.language)){
                    append(result,sameLanguage,source);sameLanguage=new ArrayList<>();
                }
                sameLanguage.add(region);
            }
            if(!sameLanguage.isEmpty())append(result,sameLanguage,source);
        }
        Collections.sort(result,(a,b)->a.box.top==b.box.top?Integer.compare(a.box.left,b.box.left):Integer.compare(a.box.top,b.box.top));
        TranslationFitDiagnostics.units(result);
        return result;
    }

    private static void append(List<ScreenTranslator.Region> output,List<ScreenTranslator.Region> parts,List<ScreenTranslator.Region> source) {
        if(parts.size()==1){output.add(parts.get(0));return;}
        ScreenTranslator.Region combined=new ScreenTranslator.Region(parts.get(0));
        combined.diagnostics=TranslationFitDiagnostics.group(parts);
        combined.language=parts.get(0).language;
        Set<ScreenTranslator.Region> members=Collections.newSetFromMap(new IdentityHashMap<>());
        members.addAll(parts);
        for(ScreenTranslator.Region part:parts){combined.box.union(part.box);combined.height=Math.max(combined.height,part.height);combined.quality=Math.min(combined.quality,part.quality);}
        for(ScreenTranslator.Region other:source){
            if(members.contains(other))continue;
            if(Math.min(combined.box.right,other.box.right)>Math.max(combined.box.left,other.box.left)
                &&Math.min(combined.box.bottom,other.box.bottom)>Math.max(combined.box.top,other.box.top)){
                // Keep independent lines if the paragraph rectangle would cover unrelated text.
                output.addAll(parts);return;
            }
        }
        combined.original=text(parts);combined.capturedText=combined.original;combined.captureBox=new android.graphics.Rect(combined.box);output.add(combined);
    }
}

package com.plasticbuild.ripple;

import com.google.mlkit.nl.languageid.IdentifiedLanguage;
import com.google.mlkit.nl.translate.TranslateLanguage;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;

/** Detect each local text unit without making a minority language follow the whole page. */
public final class TranslationLanguages {
    private static final String UNKNOWN="und";
    private static final float MIN_CONFIDENCE=0.45f,PHRASE_CONFIDENCE=0.30f,MIN_LEAD=0.15f;

    public static String resolve(List<IdentifiedLanguage> candidates,String text) {
        return resolve(confident(candidates,text),text,UNKNOWN);
    }

    /** Candidate confidence only; script fallback must not become a conflicting sentence anchor. */
    static String confident(List<IdentifiedLanguage> candidates,String text) {
        Map<String,Float> scores=new HashMap<>();
        if(candidates!=null)for(IdentifiedLanguage candidate:candidates){
            if(candidate==null)continue;
            float confidence=candidate.getConfidence();
            if(Float.isNaN(confidence) || confidence<0 || confidence>1)continue;
            String raw=candidate.getLanguageTag();
            String language=canonical(raw);
            // An unsupported leading candidate must not be replaced by a weaker supported one.
            String key=UNKNOWN.equals(language) && raw!=null?raw.toLowerCase(Locale.US):language;
            Float previous=scores.get(key);
            if(previous==null || confidence>previous)scores.put(key,confidence);
        }
        String best=UNKNOWN;float first=-1,second=-1;
        for(Map.Entry<String,Float> candidate:scores.entrySet()){
            float confidence=candidate.getValue();
            if(confidence>first){second=first;first=confidence;best=candidate.getKey();}
            else if(confidence>second)second=confidence;
        }
        float minimum=isPhrase(text)?PHRASE_CONFIDENCE:MIN_CONFIDENCE;
        String detected=first>=minimum && first-Math.max(0,second)+0.000001f>=MIN_LEAD?canonical(best):UNKNOWN;
        return detected;
    }

    /** The third argument is retained for compatibility; page-wide language votes are ignored. */
    public static String resolve(String detected,String text,String ignoredPageLanguage) {
        detected=canonical(detected);
        if(text==null)text="";
        if("en".equals(detected) || UNKNOWN.equals(detected)) {
            boolean han=false,kana=false,korean=false;int letters=0;Map<Character.UnicodeScript,Integer> counts=new HashMap<>();
            for(int offset=0;offset<text.length();){
                int c=text.codePointAt(offset);offset+=Character.charCount(c);
                Character.UnicodeScript script=Character.UnicodeScript.of(c);
                if(Character.isLetter(c)){letters++;counts.put(script,counts.getOrDefault(script,0)+1);}
                han |= script==Character.UnicodeScript.HAN;
                kana |= script==Character.UnicodeScript.HIRAGANA || script==Character.UnicodeScript.KATAKANA;
                korean |= script==Character.UnicodeScript.HANGUL;
            }
            if(kana)return "ja";
            if(korean)return "ko";
            if(han)return "zh";
            // A distinct writing system can identify these supported languages
            // even on short labels. Arabic and Cyrillic remain language-ID driven.
            Character.UnicodeScript[] scripts={Character.UnicodeScript.BENGALI,Character.UnicodeScript.GREEK,Character.UnicodeScript.GUJARATI,Character.UnicodeScript.HEBREW,Character.UnicodeScript.GEORGIAN,Character.UnicodeScript.KANNADA,Character.UnicodeScript.TAMIL,Character.UnicodeScript.TELUGU,Character.UnicodeScript.THAI};
            String[] languages={"bn","el","gu","he","ka","kn","ta","te","th"};
            for(int i=0;i<scripts.length;i++)if(counts.getOrDefault(scripts[i],0)>letters*.5f)return languages[i];
        }
        return detected;
    }

    /** Call only with context from the same local block and no confident language conflicts. */
    public static String resolveContext(String detected,String localContext) {
        String language=canonical(detected);
        return UNKNOWN.equals(language)?canonical(localContext):language;
    }

    private static String canonical(String tag) {
        if(tag==null || UNKNOWN.equals(tag))return UNKNOWN;
        String language=TranslateLanguage.fromLanguageTag(tag);
        return language==null?UNKNOWN:language;
    }

    /** Short Han and wrapped labels need caption context; substantial lines can keep their own vote. */
    static boolean independentLine(String text) {
        if(text==null)return false;
        if(isPhrase(text))return true;
        String trimmed=text.trim();if(trimmed.isEmpty())return false;
        int letters=0;boolean han=false;
        for(int offset=0;offset<trimmed.length();){
            int cp=trimmed.codePointAt(offset);offset+=Character.charCount(cp);
            if(Character.isLetter(cp))letters++;
            han |= Character.UnicodeScript.of(cp)==Character.UnicodeScript.HAN;
        }
        int limit=trimmed.length(),end=trimmed.codePointBefore(limit);
        while(limit>0&&(end=='\"'||end=='\''||Character.getType(end)==Character.END_PUNCTUATION||Character.getType(end)==Character.FINAL_QUOTE_PUNCTUATION)){
            limit-=Character.charCount(end);if(limit==0)return false;end=trimmed.codePointBefore(limit);
        }
        boolean sentence=end=='.'||end=='!'||end=='?'||end==0x3002||end==0xff01||end==0xff1f;
        return sentence&&letters>=6&&(!han||letters>=12);
    }

    private static boolean isPhrase(String text) {
        if(text==null)return false;
        int letters=0,words=0;boolean inWord=false;
        for(int offset=0;offset<text.length();){
            int c=text.codePointAt(offset);offset+=Character.charCount(c);
            if(Character.isLetter(c)){
                letters++;if(!inWord){words++;inWord=true;}
            }else {
                int type=Character.getType(c);
                if(type!=Character.NON_SPACING_MARK && type!=Character.COMBINING_SPACING_MARK && type!=Character.ENCLOSING_MARK && c!='\'' && c!=0x2019)inWord=false;
            }
        }
        return letters>=12 && words>=3;
    }
}

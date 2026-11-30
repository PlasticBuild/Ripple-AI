package com.plasticbuild.ripple;

import java.util.LinkedHashMap;
import java.util.Map;

/** Bounded, in-memory results owned by one screen session and its worker. */
public final class TranslationMemo {
    public interface LanguageLoader { String load() throws Exception; }
    private final Map<String,String> languages;
    private final Map<String,String> translations;

    public TranslationMemo(int capacity) {
        if(capacity<1)throw new IllegalArgumentException("Cache capacity must be positive");
        languages=bounded(capacity);
        translations=bounded(capacity);
    }

    private static Map<String,String> bounded(final int capacity) {
        return new LinkedHashMap<String,String>(capacity,0.75f,true) {
            protected boolean removeEldestEntry(Map.Entry<String,String> eldest) {
                return size()>capacity;
            }
        };
    }

    public String language(String text,LanguageLoader loader)throws Exception {
        String answer=languages.get(text);
        if(answer!=null)return answer;
        answer=loader.load();
        if(answer!=null)languages.put(text,answer);
        return answer;
    }

    private static String key(String source,String target,String text) {
        return source+'\u0000'+target+'\u0000'+text;
    }

    public String translation(String source,String target,String text) {
        return translations.get(key(source,target,text));
    }

    public void rememberTranslation(String source,String target,String text,String answer) {
        if(answer!=null && !answer.trim().isEmpty())translations.put(key(source,target,text),answer);
    }

    public void clear() { languages.clear();translations.clear(); }
}

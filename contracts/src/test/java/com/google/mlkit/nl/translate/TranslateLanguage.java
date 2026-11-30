package com.google.mlkit.nl.translate;
import java.util.*;
/** Pinned snapshot verified against ML Kit translate 17.0.3. */
public final class TranslateLanguage {
 public static final String ENGLISH="en";
 private static final List<String> TAGS=Collections.unmodifiableList(Arrays.asList("af","sq","ar","be","bg","bn","ca","zh","hr","cs","da","nl","en","eo","et","fi","fr","gl","ka","de","el","gu","ht","he","hi","hu","is","id","ga","it","ja","kn","ko","lt","lv","mk","mr","ms","mt","no","fa","pl","pt","ro","ru","sk","sl","es","sv","sw","tl","ta","te","th","tr","uk","ur","vi","cy"));
 public static List<String> getAllLanguages(){return TAGS;}
 public static String fromLanguageTag(String tag){return TAGS.contains(tag)?tag:null;}
}

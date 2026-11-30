package com.plasticbuild.ripple;

import java.text.BreakIterator;
import java.text.Normalizer;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;
import java.util.Locale;

/** Case-insensitive screen-text matching with offsets into the unchanged OCR text. */
public final class FindText {
    private FindText() {}
    public static final class Match {
        public final int start, end;
        Match(int start, int end) { this.start=start; this.end=end; }
    }
    public static List<Match> matches(String text, String query) {
        if(text==null || query==null || query.trim().isEmpty())return Collections.emptyList();
        Folded source=fold(text), needle=fold(query.trim());
        if(needle.text.isEmpty())return Collections.emptyList();
        List<Match> out=new ArrayList<>();
        for(int at=source.text.indexOf(needle.text);at>=0;at=source.text.indexOf(needle.text,at+needle.text.length())) {
            int start=source.starts[at],end=source.ends[at+needle.text.length()-1];
            if(out.isEmpty() || start>=out.get(out.size()-1).end)out.add(new Match(start,end));
        }
        return out;
    }
    private static final class Folded {
        final String text; final int[] starts,ends;
        Folded(String text,int[] starts,int[] ends){this.text=text;this.starts=starts;this.ends=ends;}
    }
    private static Folded fold(String value) {
        StringBuilder text=new StringBuilder(value.length());
        int[] starts=new int[Math.max(8,value.length())],ends=new int[starts.length];
        BreakIterator characters=BreakIterator.getCharacterInstance(Locale.ROOT);characters.setText(value);
        int start=characters.first();
        for(int end=characters.next();end!=BreakIterator.DONE;start=end,end=characters.next()) {
            String cluster=Normalizer.normalize(value.substring(start,end),Normalizer.Form.NFC);
            for(int at=0;at<cluster.length();) {
                int original=cluster.codePointAt(at);at+=Character.charCount(original);
                int folded=Character.toLowerCase(Character.toUpperCase(original));
                int offset=text.length();text.appendCodePoint(folded);
                if(text.length()>starts.length){starts=Arrays.copyOf(starts,Math.max(text.length(),starts.length*2));ends=Arrays.copyOf(ends,starts.length);}
                for(int i=offset;i<text.length();i++){starts[i]=start;ends[i]=end;}
            }
        }
        return new Folded(text.toString(),starts,ends);
    }
}

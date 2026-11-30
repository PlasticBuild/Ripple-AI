package com.plasticbuild.ripple;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;

/** Conservative escalation evidence; these thresholds are heuristics, not accuracy estimates. */
final class OcrAutoPolicy {
    static final int MAX_WORDS = 256, MAX_TEXT = 1024, MAX_BLOCKS = 8;
    private OcrAutoPolicy() {}

    static final class Evidence {
        private final List<String> blocks = new ArrayList<>();
        private int words, letters, weakWords, faintWords, textLength;
        private boolean uncertain;

        void word(String text, float confidence, int luminanceRange) {
            int count = supportedLetters(text);
            if (count < 0) { uncertain = true; return; }
            if (count == 0) return;
            if (++words > MAX_WORDS) { uncertain = true; return; }
            letters += count;
            if (Float.isFinite(confidence) && confidence >= 0 && confidence < .85f) weakWords++;
            // A flat/blank sample is not evidence of faint text.
            if (luminanceRange >= 8 && luminanceRange <= 64) faintWords++;
        }

        void block(String text) {
            int count = supportedLetters(text);
            if (count == 0) return; // Numbers/punctuation alone cannot identify a language.
            if (count < 12 || text.length() > MAX_TEXT || blocks.size() >= MAX_BLOCKS
                    || textLength + text.length() + 1 > MAX_TEXT) { uncertain = true; return; }
            blocks.add(text);
            textLength += text.length() + 1;
        }

        void otherScript() { uncertain = true; }

        boolean canConsiderQuality() {
            return !uncertain && words >= 2 && letters >= 12 && !blocks.isEmpty()
                    && (weakWords >= 2 || faintWords >= 2);
        }

        List<String> languageBlocks() { return Collections.unmodifiableList(blocks); }
        String languageText() { return String.join("\n", blocks); }
    }

    /** Only the English/Turkish alphabet is eligible for the bundled eng+tur add-on. */
    static int supportedLetters(String text) {
        if (text == null || text.length() > MAX_TEXT) return -1;
        int count = 0;
        for (int i = 0; i < text.length();) {
            int cp = text.codePointAt(i); i += Character.charCount(cp);
            if (!Character.isLetter(cp)) {
                int type = Character.getType(cp);
                if (type == Character.NON_SPACING_MARK || type == Character.COMBINING_SPACING_MARK
                        || cp == 0xfffd) return -1;
                continue;
            }
            if (!(cp >= 'A' && cp <= 'Z' || cp >= 'a' && cp <= 'z'
                    || "ÇĞİÖŞÜçğıöşü".indexOf(cp) >= 0)) return -1;
            count++;
        }
        return count;
    }

    static boolean strongSupportedLanguage(String language, float confidence, float runnerUp) {
        return ("en".equals(language) || "tr".equals(language))
                && Float.isFinite(confidence) && confidence >= .80f && confidence <= 1
                && Float.isFinite(runnerUp) && runnerUp >= 0 && runnerUp <= 1
                && confidence - runnerUp >= .20f;
    }

    static int luminance(int argb) {
        return (77 * (argb >>> 16 & 255) + 150 * (argb >>> 8 & 255) + 29 * (argb & 255)) >>> 8;
    }
}

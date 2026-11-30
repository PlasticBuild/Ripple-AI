package com.plasticbuild.ripple;

import org.junit.Test;
import static org.junit.Assert.*;

public class OcrAutoPolicyTest {
    private static OcrAutoPolicy.Evidence words(float confidence, int range) {
        OcrAutoPolicy.Evidence evidence = new OcrAutoPolicy.Evidence();
        evidence.word("Readable", confidence, range);
        evidence.word("paragraph", confidence, range);
        evidence.block("Readable paragraph");
        return evidence;
    }

    @Test public void clearGeneralTextKeepsBalanced() {
        assertFalse(words(.98f, 220).canConsiderQuality());
    }
    @Test public void weakAcceptedWordsMayRequestLanguageGate() {
        assertTrue(words(.75f, 220).canConsiderQuality());
    }
    @Test public void faintMeasuredWordsMayRequestLanguageGate() {
        assertTrue(words(.98f, 32).canConsiderQuality());
    }
    @Test public void missingConfidenceAndUnreadableOrFlatPixelsAreNotDifficulty() {
        assertFalse(words(Float.NaN, -1).canConsiderQuality());
        assertFalse(words(Float.NaN, 0).canConsiderQuality());
        assertFalse(words(Float.POSITIVE_INFINITY, 0).canConsiderQuality());
    }
    @Test public void oneWeakWordOrShortFragmentDoesNotEscalate() {
        OcrAutoPolicy.Evidence one = new OcrAutoPolicy.Evidence();
        one.word("Readable", .7f, 220); one.word("paragraph", .99f, 220);
        one.block("Readable paragraph");
        assertFalse(one.canConsiderQuality());
        OcrAutoPolicy.Evidence shortText = new OcrAutoPolicy.Evidence();
        shortText.word("Hi", .7f, 32); shortText.word("all", .7f, 32); shortText.block("Hi all");
        assertFalse(shortText.canConsiderQuality());
    }
    @Test public void turkishLettersAreSupportedWithoutChangingText() {
        String text = "Türkçe yazı şüphe değil";
        assertTrue(OcrAutoPolicy.supportedLetters(text) >= 12);
        OcrAutoPolicy.Evidence evidence = new OcrAutoPolicy.Evidence();
        evidence.word("Türkçe", .7f, 220); evidence.word("yazısı", .7f, 220); evidence.block(text);
        assertTrue(evidence.canConsiderQuality());
        assertEquals(text, evidence.languageText());
    }
    @Test public void otherLatinAccentsNonLatinAndReplacementMarksStayBalanced() {
        for (String text : new String[]{"élève", "Ελληνικά", "العربية", "日本語", "e\u0301", "bad\ufffd"}) {
            assertEquals(-1, OcrAutoPolicy.supportedLetters(text));
            OcrAutoPolicy.Evidence evidence = words(.7f, 32);
            evidence.word(text, .7f, 32);
            assertFalse(evidence.canConsiderQuality());
        }
    }
    @Test public void confirmedOtherScriptOrUnavailableReaderVetoesQuality() {
        OcrAutoPolicy.Evidence evidence = words(.7f, 32);
        evidence.otherScript();
        assertFalse(evidence.canConsiderQuality());
    }
    @Test public void ambiguousSmallBlockVetoesOtherwiseDifficultPage() {
        OcrAutoPolicy.Evidence evidence = words(.7f, 32);
        evidence.block("hola");
        assertFalse(evidence.canConsiderQuality());
    }
    @Test public void excessiveEvidenceFailsClosedInsteadOfUsingTruncatedLanguage() {
        OcrAutoPolicy.Evidence words = words(.7f, 32);
        for (int i = 0; i < OcrAutoPolicy.MAX_WORDS; i++) words.word("Readable", .7f, 32);
        assertFalse(words.canConsiderQuality());
        OcrAutoPolicy.Evidence blocks = words(.7f, 32);
        for (int i = 0; i < OcrAutoPolicy.MAX_BLOCKS; i++) blocks.block("Readable paragraph");
        assertFalse(blocks.canConsiderQuality());
        OcrAutoPolicy.Evidence longText = words(.7f, 32);
        longText.block("a".repeat(OcrAutoPolicy.MAX_TEXT + 1));
        assertFalse(longText.canConsiderQuality());
    }
    @Test public void languageNeedsStrongEnglishOrTurkishAndClearLead() {
        assertTrue(OcrAutoPolicy.strongSupportedLanguage("en", .95f, .02f));
        assertTrue(OcrAutoPolicy.strongSupportedLanguage("tr", .9f, .1f));
        assertFalse(OcrAutoPolicy.strongSupportedLanguage("de", .99f, 0));
        assertFalse(OcrAutoPolicy.strongSupportedLanguage("und", .99f, 0));
        assertFalse(OcrAutoPolicy.strongSupportedLanguage("en", .79f, 0));
        assertFalse(OcrAutoPolicy.strongSupportedLanguage("en", .85f, .7f));
        assertFalse(OcrAutoPolicy.strongSupportedLanguage("tr", Float.NaN, 0));
        assertFalse(OcrAutoPolicy.strongSupportedLanguage("en", 1.1f, 0));
        assertFalse(OcrAutoPolicy.strongSupportedLanguage("en", .9f, -1));
    }
    @Test public void luminanceIsMeasuredFromRgbInsteadOfInventedOcrConfidence() {
        assertEquals(0, OcrAutoPolicy.luminance(0xff000000));
        assertEquals(255, OcrAutoPolicy.luminance(0xffffffff));
        assertEquals(32, OcrAutoPolicy.luminance(0xff202020));
    }
    @Test public void screenDefaultAndLegacyFastNormalizeToAutoButManualChoicesRemain() {
        assertEquals(OcrProfiles.AUTO, OcrProfiles.screenProfile(null));
        assertEquals(OcrProfiles.AUTO, OcrProfiles.screenProfile(OcrProfiles.FAST));
        assertEquals(OcrProfiles.AUTO, OcrProfiles.screenProfile("unknown"));
        assertEquals(OcrProfiles.BALANCED, OcrProfiles.screenProfile(OcrProfiles.BALANCED));
        assertEquals(OcrProfiles.QUALITY, OcrProfiles.screenProfile(OcrProfiles.QUALITY));
    }
    @Test public void explicitFrozenFastRemainsRecognizedAndUnknownExplicitProfilesReject() {
        for (String profile : new String[]{OcrProfiles.AUTO, OcrProfiles.FAST, OcrProfiles.BALANCED, OcrProfiles.QUALITY})
            assertTrue(OcrProfiles.isRecognized(profile));
        assertFalse(OcrProfiles.isRecognized(null));
        assertFalse(OcrProfiles.isRecognized("unknown"));
    }
}

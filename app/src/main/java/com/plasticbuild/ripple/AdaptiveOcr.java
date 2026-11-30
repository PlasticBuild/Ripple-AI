package com.plasticbuild.ripple;

import android.graphics.Bitmap;
import android.graphics.Rect;
import android.os.SystemClock;
import com.google.android.gms.tasks.Tasks;
import com.google.mlkit.nl.languageid.IdentifiedLanguage;
import com.google.mlkit.nl.languageid.LanguageIdentification;
import com.google.mlkit.nl.languageid.LanguageIdentificationOptions;
import com.google.mlkit.nl.languageid.LanguageIdentifier;
import com.google.mlkit.vision.text.Text;
import java.util.List;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;

/** Reuses the completed Balanced scan; never reads, writes or downloads a model remotely. */
final class AdaptiveOcr {
    private final OcrAutoPolicy.Evidence evidence = new OcrAutoPolicy.Evidence();
    private final Bitmap image;
    private int sampledWords;

    AdaptiveOcr(Bitmap image) { this.image = image; }

    void observe(Text result, int script) throws InterruptedException {
        if (result == null) return;
        for (Text.TextBlock block : result.getTextBlocks()) {
            StringBuilder accepted = new StringBuilder();
            for (Text.Line line : block.getLines()) for (Text.Element word : line.getElements()) {
                check();
                String text = word.getText();
                float confidence = OcrAcceptance.confidence(word.getConfidence(), line.getConfidence());
                Rect box = OcrAcceptance.bounds(word.getBoundingBox(), image.getWidth(), image.getHeight());
                if (box == null) continue;
                if (!OcrAcceptance.word(text, confidence, line.getConfidence(), script,
                        line.getElements().size())) {
                    // Copy Text may rescue contextual words that ordinary word admission rejects.
                    // Do not ignore that uncertain fragment when deciding a whole-image add-on.
                    if (script == 0 && text != null && OcrAutoPolicy.supportedLetters(text) != 0) evidence.otherScript();
                    continue;
                }
                if (script != 0) { evidence.otherScript(); continue; }
                int range = sampledWords++ < 32 ? luminanceRange(box) : -1;
                evidence.word(text, confidence, range);
                // Stop retaining text once the bounded evidence is exceeded.
                if (text != null && accepted.length() + text.length() + 1 <= OcrAutoPolicy.MAX_TEXT) {
                    if (accepted.length() > 0) accepted.append(' ');
                    accepted.append(text);
                } else { evidence.otherScript(); }
            }
            if (script == 0) evidence.block(accepted.toString());
        }
    }

    void observeExpanded(List<ExpandedOcr.Row> rows) {
        for (ExpandedOcr.Row row : rows) if (row.script >= 5 && !row.words.isEmpty()) evidence.otherScript();
    }

    void unavailable() { evidence.otherScript(); }

    boolean useQuality() throws InterruptedException {
        check();
        if (!evidence.canConsiderQuality()) return false;
        // com.google.mlkit:language-id is already bundled (not the Play-services download variant).
        LanguageIdentifier identifier = null;
        try {
            identifier = LanguageIdentification.getClient(new LanguageIdentificationOptions.Builder()
                    .setConfidenceThreshold(.01f).build());
            long deadline = SystemClock.elapsedRealtime() + 2000;
            String language = supported(identifier, evidence.languageText(), deadline);
            if (language == null) return false;
            // Whole-text detection alone can hide a different language in a second block.
            if (evidence.languageBlocks().size() > 1) for (String block : evidence.languageBlocks()) {
                check();
                if (!language.equals(supported(identifier, block, deadline))) return false;
            }
            check();
            return true;
        } catch (ExecutionException | TimeoutException | RuntimeException | LinkageError unavailable) {
            return false; // Uncertain language evidence keeps the completed Balanced result.
        } finally { if (identifier != null) identifier.close(); }
    }

    private static String supported(LanguageIdentifier identifier, String text, long deadline)
            throws InterruptedException, ExecutionException, TimeoutException {
        check();
        long remaining = deadline - SystemClock.elapsedRealtime();
        if (remaining <= 0) return null;
        List<IdentifiedLanguage> languages = Tasks.await(identifier.identifyPossibleLanguages(text),
                remaining, TimeUnit.MILLISECONDS);
        String best = null; float confidence = -1, second = 0;
        for (IdentifiedLanguage language : languages) {
            float value = language.getConfidence();
            if (!Float.isFinite(value) || value < 0 || value > 1) return null;
            if (value > confidence) { second = Math.max(0, confidence); confidence = value; best = language.getLanguageTag(); }
            else second = Math.max(second, value);
        }
        return OcrAutoPolicy.strongSupportedLanguage(best, confidence, second) ? best : null;
    }

    /** At most 32 word boxes × 81 pixels, no bitmap copy or retained pixel buffers. */
    private int luminanceRange(Rect box) throws InterruptedException {
        int low = 255, high = 0;
        try {
            for (int y = 0; y < 9; y++) {
                check();
                for (int x = 0; x < 9; x++) {
                    int pixel = image.getPixel(box.left + (box.width() - 1) * x / 8,
                            box.top + (box.height() - 1) * y / 8);
                    if ((pixel >>> 24) != 255) return -1;
                    int luma = OcrAutoPolicy.luminance(pixel);
                    low = Math.min(low, luma); high = Math.max(high, luma);
                }
            }
            return high - low;
        } catch (RuntimeException unreadable) { return -1; }
    }

    private static void check() throws InterruptedException {
        if (Thread.currentThread().isInterrupted()) throw new InterruptedException();
    }
}

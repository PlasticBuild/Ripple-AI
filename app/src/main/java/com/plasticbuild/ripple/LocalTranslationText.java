package com.plasticbuild.ripple;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeoutException;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/** Per-request ranges. Literal fields stay in the original string, never in model placeholders. */
final class LocalTranslationText {
    // Prefer a grouped tracking number over an individual word. Bounded repetition
    // avoids pathological backtracking on a long OCR result without whitespace.
    private static final Pattern FIELD = Pattern.compile(
        "[\\t\\r\\n\\u2028\\u2029]|[\\p{L}\\p{M}]++[:：](?!//)|\\+?\\p{Nd}{1,6}(?:[ \\u00A0\\u202F-]\\p{Nd}{2,6}){2,15}+(?![\\p{L}\\p{N}])|[^\\s\\p{Z}]++");
    private static final Pattern ADDRESS = Pattern.compile(
        "(?i)[(<\\[]?(?:(?:https?://|www\\.)\\S+|[^@\\s]+@[^@\\s]+\\.[^@\\s]+)");
    private static final Pattern IDENTIFIER = Pattern.compile(
        "[(<#\\[]?[A-Za-z0-9][A-Za-z0-9_/-]*[)>\\].,;:]?");
    private final String source;
    private final List<int[]> words = new ArrayList<>();
    private boolean hasLiteral;

    LocalTranslationText(String source) {
        this.source = source;
        int start = 0;
        Matcher fields = FIELD.matcher(source);
        while (fields.find()) {
            String field = fields.group();
            boolean separator = field.length() == 1 && space(field.charAt(0));
            if (!separator && !literal(field)) continue;
            if (!separator) hasLiteral = true;
            addWords(start, fields.start());
            start = fields.end();
        }
        addWords(start, source.length());
    }

    private static boolean literal(String field) {
        if ((field.indexOf('@') >= 0 || field.indexOf('.') >= 0 || field.indexOf(':') >= 0)
                && ADDRESS.matcher(field).matches()) return true;
        int digits = 0;
        boolean letters = false;
        for (int i = 0; i < field.length();) {
            int cp = field.codePointAt(i);
            i += Character.charCount(cp);
            if (Character.isDigit(cp)) digits++;
            else if (Character.isLetter(cp)) letters = true;
        }
        // Leave normal quantities in their sentence. Avoid treating e.g. Japanese dates as IDs.
        return letters ? digits >= 4 && IDENTIFIER.matcher(field).matches() : digits >= 5;
    }

    private static boolean space(char ch) {
        return Character.isWhitespace(ch) || Character.isSpaceChar(ch);
    }

    private void addWords(int start, int end) {
        while (start < end && space(source.charAt(start))) start++;
        while (end > start && space(source.charAt(end - 1))) end--;
        for (int i = start; i < end;) {
            int cp = source.codePointAt(i);
            if (Character.isLetter(cp)) {
                words.add(new int[] {start, end});
                return;
            }
            if (Character.isDigit(cp)) hasLiteral = true;
            i += Character.charCount(cp);
        }
    }

    boolean hasWords() { return !words.isEmpty(); }
    // Keep ellipses available as language-context bridges on the screen.
    boolean literalRow() { return hasLiteral && !hasWords(); }

    String detectionText() {
        StringBuilder text = new StringBuilder();
        for (int[] range : words) {
            if (text.length() > 0) text.append(' ');
            text.append(source, range[0], range[1]);
        }
        return text.toString();
    }

    /** A suspending caller can translate asynchronously, then use translated() to reassemble. */
    List<String> parts() {
        List<String> result = new ArrayList<>(words.size());
        for (int[] range : words) result.add(source.substring(range[0], range[1]));
        return result;
    }

    interface Translate {
        String apply(String text) throws InterruptedException, ExecutionException, TimeoutException;
    }

    String translated(Translate translate) throws InterruptedException, ExecutionException, TimeoutException {
        if (!hasWords()) return source;
        StringBuilder result = new StringBuilder(source.length());
        Map<String,String> seen = new HashMap<>();
        int start = 0;
        for (int[] range : words) {
            if (Thread.currentThread().isInterrupted()) throw new InterruptedException();
            result.append(source, start, range[0]);
            String original = source.substring(range[0], range[1]);
            String answer = seen.get(original);
            if (answer == null) {
                answer = translate.apply(original);
                if (answer == null || answer.trim().isEmpty())
                    throw new ExecutionException(new IllegalStateException("No translation was returned. Tap Retry."));
                seen.put(original, answer);
            }
            result.append(answer);
            start = range[1];
        }
        return result.append(source, start, source.length()).toString();
    }
}

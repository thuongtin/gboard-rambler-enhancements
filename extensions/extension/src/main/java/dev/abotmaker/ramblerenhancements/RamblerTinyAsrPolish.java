package dev.abotmaker.ramblerenhancements;

import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Lightweight post-processing for TinyASR transcripts, adapted from Keyless's {@code Polish.kt}.
 */
final class RamblerTinyAsrPolish {
    private static final Pattern ENGLISH_FILLER = Pattern.compile(
            "(?i)(?<![\\p{L}\\p{N}'\\u2019-])(?:u+m+|u+h+m*|e+rm+|h+m{2,}|m{3,})(?![\\p{L}\\p{N}'\\u2019-])");

    private RamblerTinyAsrPolish() {
    }

    /**
     * Cleans raw TinyASR output without altering surrounding text:
     * normalizes English guillemets, optionally removes English spoken fillers, and strips
     * trailing cut-off ellipsis markers emitted when the speaker stops mid-thought.
     */
    static String clean(String raw, String lang, boolean removeFillers) {
        if (raw == null) {
            return "";
        }
        String text = raw.trim();
        if (text.isEmpty()) {
            return "";
        }
        if ("en".equalsIgnoreCase(lang)) {
            text = text.replace('\u00AB', '"').replace('\u00BB', '"');
            if (removeFillers) {
                text = removeEnglishFillers(text);
            }
        }
        if (text.endsWith("...")) {
            text = text.substring(0, text.length() - 3);
        } else if (text.endsWith("\u2026")) {
            text = text.substring(0, text.length() - 1);
        }
        return rtrim(text);
    }

    private static String removeEnglishFillers(String input) {
        StringBuilder out = new StringBuilder(input.length());
        boolean capitalizeNext = false;
        int at = 0;
        Matcher matcher = ENGLISH_FILLER.matcher(input);
        while (matcher.find()) {
            capitalizeNext = appendSegment(out, input.substring(at, matcher.start()), capitalizeNext);
            at = matcher.end();
            int markStart = at;
            while (at < input.length() && isFillerPunctuation(input.charAt(at))) {
                at++;
            }
            String mark = input.substring(markStart, at);
            if (capitalizeNext || isSentenceStart(out)) {
                capitalizeNext = true;
            } else {
                char sentenceEnd = firstSentenceEnd(mark);
                if (sentenceEnd != 0) {
                    while (out.length() > 0 && (out.charAt(out.length() - 1) == ' '
                            || out.charAt(out.length() - 1) == ',')) {
                        out.setLength(out.length() - 1);
                    }
                    out.append(sentenceEnd);
                }
            }
        }
        appendSegment(out, input.substring(at), capitalizeNext);
        return out.toString().trim();
    }

    private static boolean appendSegment(
            StringBuilder out, String segment, boolean capitalizeNext) {
        String part = segment;
        if (capitalizeNext) {
            part = ltrimSpaces(part);
            if (part.isEmpty()) {
                return true;
            }
            part = Character.toUpperCase(part.charAt(0)) + part.substring(1);
            out.append(part);
            return false;
        }
        if (out.length() == 0 || Character.isWhitespace(out.charAt(out.length() - 1))) {
            part = ltrimSpaces(part);
        }
        out.append(part);
        return false;
    }

    private static boolean isFillerPunctuation(char c) {
        return c == ',' || c == '.' || c == '\u2026' || c == '-' || c == '?' || c == '!';
    }

    private static boolean isSentenceStart(StringBuilder out) {
        int i = out.length() - 1;
        while (i >= 0 && Character.isWhitespace(out.charAt(i))) {
            i--;
        }
        if (i < 0) {
            return true;
        }
        char last = out.charAt(i);
        return last == '.' || last == '?' || last == '!' || last == '\n';
    }

    private static char firstSentenceEnd(String mark) {
        for (int i = 0; i < mark.length(); i++) {
            char c = mark.charAt(i);
            if (c == '.' || c == '?' || c == '!') {
                return c;
            }
        }
        return 0;
    }

    private static String ltrimSpaces(String s) {
        int i = 0;
        while (i < s.length() && s.charAt(i) == ' ') {
            i++;
        }
        return s.substring(i);
    }

    private static String rtrim(String s) {
        int end = s.length();
        while (end > 0 && Character.isWhitespace(s.charAt(end - 1))) {
            end--;
        }
        return s.substring(0, end);
    }
}

package dev.abotmaker.ramblerenhancements;

import java.util.ArrayList;
import java.util.List;
import java.util.Locale;

/**
 * Puts another transcript in place of the words Rambler heard, without touching the rest of the
 * field.
 *
 * <p>Rambler's result is not always just the new words. Unless it may only append, it is the whole
 * field after the edit, and the user may have asked for a change instead of dictating. Then
 * Rambler's result has to stay, because a transcript of the request is not the answer to it.</p>
 */
final class RamblerTranscriptMerge {
    private static final int MAX_TOKENS = 1_500;
    /** Two transcripts of the same speech share at least this much, even when one is poor. */
    private static final double SAME_SPEECH = 0.34;
    /** The text around the new words is unchanged, so this is very likely dictation. */
    private static final double SAME_SPEECH_BETWEEN = 0.2;
    private static final double KEEPS_OLD_TEXT = 0.5;

    private RamblerTranscriptMerge() {
    }

    /** The text in the field around the cursor or selection. Unknown when it could not be read. */
    static final class Field {
        static final Field UNKNOWN = new Field(false, "", "", false, "");

        final boolean known;
        final String before;
        final String after;
        final boolean hasSelection;
        /** Null when it isn't known whether text is selected. */
        final String selected;

        private Field(boolean known, String before, String after,
                boolean hasSelection, String selected) {
            this.selected = selected;
            this.known = known;
            this.before = before;
            this.after = after;
            this.hasSelection = hasSelection;
        }

        static Field of(String before, String after, boolean hasSelection) {
            return new Field(true, before == null ? "" : before, after == null ? "" : after,
                    hasSelection, "");
        }

        /** @param selected empty when nothing is selected, null when that isn't known */
        static Field of(String before, String after, String selected) {
            return new Field(true, before == null ? "" : before, after == null ? "" : after,
                    selected != null && !selected.isEmpty(), selected);
        }

        private boolean isEmpty() {
            return known && "".equals(selected) && !hasSelection && before.isEmpty() && after.isEmpty();
        }
    }

    /**
     * Rambler's result with its new words replaced.
     *
     * @param transcript the words to put in, or an empty text to take the new words out
     * @return null when the result is not plain dictation and has to stay as it is
     */
    static String replaceWords(String raw, String transcript, boolean appendOnly, Field field) {
        String words = transcript.trim();
        if (appendOnly || field.isEmpty()) {
            return aroundWords(raw, words);
        }
        if (field.selected == null) {
            // It could be an answer to a request about the selected text.
            return null;
        }
        if (field.known) {
            boolean keepsBefore = raw.startsWith(field.before);
            int from = keepsBefore ? field.before.length() : 0;
            boolean keepsAfter = raw.length() - from >= field.after.length()
                    && raw.endsWith(field.after);
            if (keepsBefore && keepsAfter) {
                int to = raw.length() - field.after.length();
                String middle = replaceBetween(raw.substring(from, to), words, field);
                return middle == null ? null
                        : raw.substring(0, from) + middle + raw.substring(to);
            }
            if (!(field.before + field.after).trim().isEmpty()) {
                // Some of the user's text is in there too, and it isn't clear which part.
                return null;
            }
        }
        return !words.isEmpty() && sameSpeech(raw, words, SAME_SPEECH)
                && !keepsOldText(raw, field.selected) ? aroundWords(raw, words) : null;
    }

    /** @param middle what Rambler put between the unchanged text before and after the cursor */
    private static String replaceBetween(String middle, String words, Field field) {
        if (middle.trim().isEmpty()) {
            return null;
        }
        if (field.hasSelection) {
            // It could be the selected text with a change the user asked for.
            return !words.isEmpty() && sameSpeech(middle, words, SAME_SPEECH)
                    && !keepsOldText(middle, field.selected) ? aroundWords(middle, words) : null;
        }
        return words.isEmpty() || sameSpeech(middle, words, SAME_SPEECH_BETWEEN)
                ? aroundWords(middle, words) : null;
    }

    private static boolean keepsOldText(String result, String oldText) {
        List<String> old = tokens(oldText);
        return !old.isEmpty()
                && (double) shared(tokens(result), old) / old.size() >= KEEPS_OLD_TEXT;
    }

    /** Keeps the space Rambler put before and after its words. */
    private static String aroundWords(String raw, String words) {
        String trimmed = raw.trim();
        if (trimmed.isEmpty() || words.isEmpty()) {
            return words;
        }
        int start = raw.indexOf(trimmed);
        return raw.substring(0, start) + words + raw.substring(start + trimmed.length());
    }

    private static boolean sameSpeech(String one, String other, double needed) {
        List<String> a = tokens(one);
        List<String> b = tokens(other);
        int longer = Math.max(a.size(), b.size());
        return longer > 0 && (double) shared(a, b) / longer >= needed;
    }

    /** Words, or single characters in scripts that don't put spaces between words. */
    static List<String> tokens(String text) {
        List<String> tokens = new ArrayList<>();
        StringBuilder word = new StringBuilder();
        String lower = text.toLowerCase(Locale.ROOT);
        for (int i = 0; i < lower.length() && tokens.size() < MAX_TOKENS; ) {
            int c = lower.codePointAt(i);
            i += Character.charCount(c);
            boolean single = hasNoSpaces(c);
            int type = Character.getType(c);
            boolean mark = type == Character.NON_SPACING_MARK
                    || type == Character.COMBINING_SPACING_MARK;
            if (single || !(Character.isLetterOrDigit(c) || mark)) {
                if (word.length() > 0) {
                    tokens.add(word.toString());
                    word.setLength(0);
                }
                if (single) {
                    tokens.add(new String(Character.toChars(c)));
                }
            } else {
                word.appendCodePoint(c);
            }
        }
        if (word.length() > 0) {
            tokens.add(word.toString());
        }
        return tokens;
    }

    private static boolean hasNoSpaces(int c) {
        if (!Character.isLetter(c)) {
            return false;
        }
        Character.UnicodeScript script = Character.UnicodeScript.of(c);
        return script == Character.UnicodeScript.HAN
                || script == Character.UnicodeScript.HIRAGANA
                || script == Character.UnicodeScript.KATAKANA
                || script == Character.UnicodeScript.THAI
                || script == Character.UnicodeScript.LAO
                || script == Character.UnicodeScript.KHMER
                || script == Character.UnicodeScript.MYANMAR;
    }

    /** How many tokens both have in the same order. */
    static int shared(List<String> a, List<String> b) {
        int[] row = new int[b.size() + 1];
        for (String token : a) {
            int diagonal = 0;
            for (int j = 1; j <= b.size(); j++) {
                int above = row[j];
                row[j] = token.equals(b.get(j - 1))
                        ? diagonal + 1
                        : Math.max(above, row[j - 1]);
                diagonal = above;
            }
        }
        return row[b.size()];
    }
}

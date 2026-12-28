package dev.abotmaker.ramblerenhancements;

import java.text.Normalizer;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collection;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

/**
 * Replaces misheard spellings in a transcript with the vocabulary term the user meant.
 *
 * <p>The longest spelling wins, only whole words count, and capital letters make no difference.
 * Every term also protects itself, so a term that contains another term's spelling stays whole.
 * Replaced text is never looked at again.</p>
 */
final class RamblerSoundsLike {
    static final RamblerSoundsLike NONE = new RamblerSoundsLike(
            new ArrayList<RamblerGeminiVocabulary.Term>(), new ArrayList<String>());

    private static final class Rule {
        final int[] pattern;
        /** Null for a term that protects itself. */
        final String replacement;

        Rule(int[] pattern, String replacement) {
            this.pattern = pattern;
            this.replacement = replacement;
        }
    }

    /** By first letter. In each list, protecting rules come first. */
    private final Map<Integer, List<Rule>> rules = new HashMap<>();

    /** {@code correct} are words that must stay as they are, without spellings of their own. */
    RamblerSoundsLike(
            Collection<RamblerGeminiVocabulary.Term> terms, Collection<String> correct) {
        boolean anySpelling = false;
        for (RamblerGeminiVocabulary.Term term : terms) {
            anySpelling |= !term.soundsLike.isEmpty();
        }
        if (!anySpelling) {
            return;
        }
        for (RamblerGeminiVocabulary.Term term : terms) {
            addRule(term.text, null);
        }
        for (String word : correct) {
            addRule(word, null);
        }
        for (RamblerGeminiVocabulary.Term term : terms) {
            for (String spelling : term.soundsLike) {
                addRule(spelling, term.text);
            }
        }
    }

    private void addRule(String pattern, String replacement) {
        int[] folded = fold(codePoints(pattern == null ? "" : compose(pattern).trim()));
        if (folded.length == 0) {
            return;
        }
        List<Rule> sameStart = rules.get(folded[0]);
        if (sameStart == null) {
            sameStart = new ArrayList<>();
            rules.put(folded[0], sameStart);
        }
        sameStart.add(new Rule(folded, replacement));
    }

    boolean isEmpty() {
        return rules.isEmpty();
    }

    String apply(String text) {
        if (text == null || text.isEmpty() || rules.isEmpty()) {
            return text;
        }
        int[] original = codePoints(compose(text));
        int[] folded = fold(original);
        StringBuilder out = new StringBuilder(text.length() + 16);
        int at = 0;
        while (at < original.length) {
            Rule best = longestMatch(folded, at);
            if (best == null) {
                out.appendCodePoint(original[at++]);
                continue;
            }
            int end = at + best.pattern.length;
            if (best.replacement == null) {
                out.append(new String(original, at, end - at));
            } else if (Character.isUpperCase(original[at]) && startsSentence(out)) {
                int first = best.replacement.codePointAt(0);
                out.appendCodePoint(Character.toTitleCase(first))
                        .append(best.replacement, Character.charCount(first),
                                best.replacement.length());
            } else {
                out.append(best.replacement);
            }
            at = end;
        }
        return out.toString();
    }

    private Rule longestMatch(int[] text, int at) {
        List<Rule> candidates = rules.get(text[at]);
        Rule best = null;
        if (candidates != null) {
            for (Rule rule : candidates) {
                if ((best == null || rule.pattern.length > best.pattern.length)
                        && matches(rule.pattern, text, at)) {
                    best = rule;
                }
            }
        }
        return best;
    }

    private static boolean matches(int[] pattern, int[] text, int at) {
        int end = at + pattern.length;
        if (end > text.length) {
            return false;
        }
        for (int i = 0; i < pattern.length; i++) {
            if (pattern[i] != text[at + i]) {
                return false;
            }
        }
        boolean cutsStart = at > 0 && isWordPart(pattern[0]) && isWordPart(text[at - 1]);
        boolean cutsEnd = end < text.length
                && isWordPart(pattern[pattern.length - 1]) && isWordPart(text[end]);
        return !cutsStart && !cutsEnd;
    }

    private static boolean isWordPart(int codePoint) {
        int type = Character.getType(codePoint);
        return Character.isLetterOrDigit(codePoint)
                || type == Character.NON_SPACING_MARK
                || type == Character.COMBINING_SPACING_MARK;
    }

    private static boolean startsSentence(StringBuilder before) {
        int end = before.length();
        while (end > 0 && Character.isWhitespace(before.charAt(end - 1))) {
            end--;
        }
        return end == 0 || ".!?\u2026\u3002".indexOf(before.charAt(end - 1)) >= 0;
    }

    private static String compose(String text) {
        return Normalizer.normalize(text, Normalizer.Form.NFC);
    }

    private static int[] codePoints(String text) {
        int[] points = new int[text.codePointCount(0, text.length())];
        for (int i = 0, at = 0; i < points.length; i++) {
            points[i] = text.codePointAt(at);
            at += Character.charCount(points[i]);
        }
        return points;
    }

    /** One letter stays one letter, so positions are the same as in the original. */
    private static int[] fold(int[] text) {
        int[] folded = Arrays.copyOf(text, text.length);
        for (int i = 0; i < folded.length; i++) {
            folded[i] = Character.toLowerCase(folded[i]);
        }
        return folded;
    }
}

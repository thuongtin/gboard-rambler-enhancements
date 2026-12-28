package dev.abotmaker.ramblerenhancements;

import android.content.Context;
import android.content.SharedPreferences;

import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;

import java.text.Normalizer;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Collections;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;

/**
 * Names and special words for Gemini, each with the spellings Gemini tends to write instead.
 * What is in here is never logged.
 */
final class RamblerGeminiVocabulary {
    static final String PREF_KEY = "pref_rambler_gemini_vocabulary";
    static final String BACKUP_KEY = "geminiVocabulary";

    /** Gemini accepts 1,000 terms per request. */
    static final int MAX_TERMS = 1_000;
    static final int MAX_SOUNDS_LIKE = 16;
    static final int MAX_TERM_CHARS = 120;

    static final class Term {
        final String text;
        final List<String> soundsLike;
        final boolean enabled;

        /** Cleans what it is given. {@link #text} is empty when it can't be used. */
        Term(String text, Collection<String> soundsLike, boolean enabled) {
            this.text = normalize(text);
            this.soundsLike = cleanSoundsLike(this.text, soundsLike);
            this.enabled = enabled;
        }

        Term withEnabled(boolean on) {
            return new Term(text, soundsLike, on);
        }

        String key() {
            return keyOf(text);
        }

        boolean matches(String query) {
            String wanted = keyOf(normalize(query));
            if (wanted.isEmpty() || key().contains(wanted)) {
                return true;
            }
            for (String spelling : soundsLike) {
                if (keyOf(spelling).contains(wanted)) {
                    return true;
                }
            }
            return false;
        }
    }

    enum SaveResult { SAVED, INVALID, DUPLICATE, FULL, FAILED }

    static final class ImportSummary {
        int added;
        /** Terms that were there already and got more spellings. */
        int extended;
        /** Terms that were there already, invalid lines, and terms over the limit. */
        int skipped;
        boolean saved = true;
    }

    private RamblerGeminiVocabulary() {
    }

    // ---- Cleaning ----

    /** One line without extra spaces, or an empty text when it is unusable. */
    static String normalize(String raw) {
        if (raw == null) {
            return "";
        }
        StringBuilder out = new StringBuilder();
        boolean space = false;
        String composed = Normalizer.normalize(raw, Normalizer.Form.NFC);
        for (int i = 0; i < composed.length(); i++) {
            char c = composed.charAt(i);
            if (Character.isWhitespace(c) || Character.isSpaceChar(c)
                    || Character.isISOControl(c) || c == '\uFEFF') {
                space = out.length() > 0;
                continue;
            }
            if (space) {
                out.append(' ');
                space = false;
            }
            out.append(c);
        }
        return out.codePointCount(0, out.length()) > MAX_TERM_CHARS ? "" : out.toString();
    }

    private static String keyOf(String text) {
        return text.toLowerCase(Locale.ROOT);
    }

    /** Commas separate spellings everywhere, so a spelling never has one. */
    static List<String> cleanSoundsLike(String term, Collection<String> raw) {
        List<String> clean = new ArrayList<>();
        Set<String> seen = new HashSet<>();
        seen.add(keyOf(term));
        for (String entry : raw == null ? Collections.<String>emptyList() : raw) {
            for (String part : (entry == null ? "" : entry).split("[,\\n\\r]")) {
                String spelling = normalize(part);
                if (clean.size() < MAX_SOUNDS_LIKE
                        && isUsableSpelling(spelling) && seen.add(keyOf(spelling))) {
                    clean.add(spelling);
                }
            }
        }
        return Collections.unmodifiableList(clean);
    }

    /** A single letter would be replaced all over the text. */
    private static boolean isUsableSpelling(String spelling) {
        int substance = 0;
        for (int i = 0; i < spelling.length(); i++) {
            char c = spelling.charAt(i);
            if (c > 127 || Character.isLetterOrDigit(c)) {
                substance++;
            }
        }
        return substance >= 2;
    }

    /** Keeps the first of equal terms, and no more than the limit. */
    static List<Term> sanitize(Collection<Term> raw) {
        Map<String, Term> kept = new LinkedHashMap<>();
        for (Term term : raw) {
            if (kept.size() >= MAX_TERMS) {
                break;
            }
            if (!term.text.isEmpty() && !kept.containsKey(term.key())) {
                kept.put(term.key(), term);
            }
        }
        return new ArrayList<>(kept.values());
    }

    // ---- Storing ----

    static List<Term> read(Context context) {
        SharedPreferences prefs = RamblerEnhancementsSettings.preferencesOrNull(context);
        try {
            return prefs == null
                    ? new ArrayList<Term>()
                    : fromJson(new JSONArray(prefs.getString(PREF_KEY, "[]")));
        } catch (JSONException | ClassCastException broken) {
            return new ArrayList<>();
        }
    }

    static boolean write(Context context, Collection<Term> terms) {
        SharedPreferences prefs = RamblerEnhancementsSettings.preferencesOrNull(context);
        return prefs != null
                && prefs.edit().putString(PREF_KEY, toJson(sanitize(terms)).toString()).commit();
    }

    static JSONArray toJson(Collection<Term> terms) {
        JSONArray out = new JSONArray();
        try {
            for (Term term : terms) {
                out.put(new JSONObject()
                        .put("term", term.text)
                        .put("soundsLike", new JSONArray(term.soundsLike))
                        .put("enabled", term.enabled));
            }
        } catch (JSONException impossible) {
            throw new IllegalStateException(impossible);
        }
        return out;
    }

    static List<Term> fromJson(JSONArray in) {
        List<Term> terms = new ArrayList<>();
        for (int i = 0; i < in.length(); i++) {
            JSONObject entry = in.optJSONObject(i);
            if (entry == null) {
                continue;
            }
            List<String> spellings = new ArrayList<>();
            JSONArray saved = entry.optJSONArray("soundsLike");
            for (int j = 0; saved != null && j < saved.length(); j++) {
                spellings.add(saved.optString(j, ""));
            }
            terms.add(new Term(
                    entry.optString("term", ""), spellings, entry.optBoolean("enabled", true)));
        }
        return sanitize(terms);
    }

    // ---- Changing ----

    /** Adds {@code term}, or puts it in the place of {@code replaced}. */
    static SaveResult save(Context context, String replaced, Term term) {
        if (term.text.isEmpty()) {
            return SaveResult.INVALID;
        }
        List<Term> terms = read(context);
        int place = -1;
        for (int i = 0; i < terms.size(); i++) {
            boolean isReplaced = replaced != null && terms.get(i).key().equals(keyOf(replaced));
            if (isReplaced) {
                place = i;
            } else if (terms.get(i).key().equals(term.key())) {
                return SaveResult.DUPLICATE;
            }
        }
        if (place >= 0) {
            terms.set(place, term);
        } else if (terms.size() >= MAX_TERMS) {
            return SaveResult.FULL;
        } else {
            terms.add(term);
        }
        return write(context, terms) ? SaveResult.SAVED : SaveResult.FAILED;
    }

    static boolean remove(Context context, String text) {
        List<Term> terms = read(context);
        for (int i = 0; i < terms.size(); i++) {
            if (terms.get(i).key().equals(keyOf(text))) {
                terms.remove(i);
                return write(context, terms);
            }
        }
        return true;
    }

    // ---- Text files ----

    /** One term per line: {@code term} or {@code term: spelling, spelling}. */
    static String toText(Collection<Term> terms) {
        StringBuilder out = new StringBuilder();
        for (Term term : terms) {
            for (int i = 0; i < term.text.length(); i++) {
                char c = term.text.charAt(i);
                if (c == '\\' || (c == ':' && endsTerm(term.text, i))) {
                    out.append('\\');
                }
                out.append(c);
            }
            String separator = ": ";
            for (String spelling : term.soundsLike) {
                out.append(separator).append(spelling);
                separator = ", ";
            }
            out.append('\n');
        }
        return out.toString();
    }

    static List<Term> parseText(String text) {
        List<Term> terms = new ArrayList<>();
        for (String line : (text == null ? "" : text).split("[\\r\\n]+")) {
            if (!normalize(line).isEmpty() || line.trim().length() > MAX_TERM_CHARS) {
                terms.add(parseLine(line));
            }
        }
        return terms;
    }

    private static Term parseLine(String line) {
        StringBuilder term = new StringBuilder();
        for (int i = 0; i < line.length(); i++) {
            char c = line.charAt(i);
            boolean escapes = c == '\\' && i + 1 < line.length()
                    && (line.charAt(i + 1) == '\\' || line.charAt(i + 1) == ':');
            if (escapes) {
                term.append(line.charAt(++i));
            } else if (c == ':' && endsTerm(line, i)) {
                return new Term(term.toString(),
                        Collections.singletonList(line.substring(i + 1)), true);
            } else {
                term.append(c);
            }
        }
        return new Term(term.toString(), null, true);
    }

    /** A colon inside a word, as in 16:9 or a web address, belongs to the term. */
    private static boolean endsTerm(String text, int colon) {
        return colon + 1 == text.length() || Character.isWhitespace(text.charAt(colon + 1));
    }

    /** Adds terms from a file. Terms that are there already keep their switch and get spellings. */
    static ImportSummary importText(Context context, String text) {
        ImportSummary summary = new ImportSummary();
        Map<String, Term> terms = new LinkedHashMap<>();
        for (Term term : read(context)) {
            terms.put(term.key(), term);
        }
        for (Term term : parseText(text)) {
            Term present = terms.get(term.key());
            if (term.text.isEmpty() || (present == null && terms.size() >= MAX_TERMS)) {
                summary.skipped++;
            } else if (present == null) {
                terms.put(term.key(), term);
                summary.added++;
            } else {
                List<String> spellings = new ArrayList<>(present.soundsLike);
                spellings.addAll(term.soundsLike);
                Term merged = new Term(present.text, spellings, present.enabled);
                if (merged.soundsLike.size() > present.soundsLike.size()) {
                    terms.put(term.key(), merged);
                    summary.extended++;
                } else {
                    summary.skipped++;
                }
            }
        }
        if (summary.added + summary.extended > 0) {
            summary.saved = write(context, terms.values());
        }
        return summary;
    }

    // ---- For a dictation ----

    static List<Term> enabled(Collection<Term> terms) {
        List<Term> on = new ArrayList<>();
        for (Term term : terms) {
            if (term.enabled) {
                on.add(term);
            }
        }
        return on;
    }

    /** What goes to Gemini: the user's terms first, then other words while there is room. */
    static List<String> forRequest(Collection<Term> enabled, Collection<String> otherWords) {
        Map<String, String> words = new LinkedHashMap<>();
        for (Term term : enabled) {
            words.put(term.key(), term.text);
        }
        for (String other : otherWords) {
            String word = normalize(other);
            if (words.size() >= MAX_TERMS) {
                break;
            }
            if (!word.isEmpty() && !words.containsKey(keyOf(word))) {
                words.put(keyOf(word), word);
            }
        }
        return new ArrayList<>(words.values());
    }
}

package dev.abotmaker.ramblerenhancements;

import android.content.Context;
import android.content.SharedPreferences;
import android.view.inputmethod.InputMethodManager;
import android.view.inputmethod.InputMethodSubtype;

import org.json.JSONException;
import org.json.JSONObject;

import java.util.List;
import java.util.Locale;

/** Persistent settings and keyboard-language mapping for Telegram TinyASR. */
final class RamblerTinyAsrSettings {
    static final String PREF_KEY_DICTATION = "pref_rambler_tinyasr_dictation";
    static final String PREF_KEY_PREVIEW = "pref_rambler_tinyasr_preview";
    static final String PREF_KEY_FALLBACK = "pref_rambler_tinyasr_fallback";
    static final String PREF_KEY_WAIT_SECONDS = "pref_rambler_tinyasr_wait_seconds";
    static final String PREF_KEY_LANGUAGE = "pref_rambler_tinyasr_language";
    static final String PREF_KEY_REMOVE_FILLERS = "pref_rambler_tinyasr_remove_fillers";
    static final String PREF_KEY_USE_VOCABULARY = "pref_rambler_tinyasr_use_vocabulary";
    static final String PREF_KEY_LAST_OUTCOME = "pref_rambler_tinyasr_last_outcome";

    static final String[] OPTION_KEYS = {
            PREF_KEY_DICTATION,
            PREF_KEY_PREVIEW,
            PREF_KEY_FALLBACK,
            PREF_KEY_WAIT_SECONDS,
            PREF_KEY_LANGUAGE,
            PREF_KEY_REMOVE_FILLERS,
            PREF_KEY_USE_VOCABULARY,
            PREF_KEY_LAST_OUTCOME
    };

    static final String LANG_KEYBOARD = "keyboard";
    static final String LANG_AUTO = "auto";
    static final int DEFAULT_WAIT_SECONDS = 6;
    static final int[] WAIT_SECONDS = {3, 6, 12};

    private RamblerTinyAsrSettings() {
    }

    static boolean readForDictation(Context context) {
        return readBoolean(context, PREF_KEY_DICTATION, false);
    }

    static boolean readForPreview(Context context) {
        return readBoolean(context, PREF_KEY_PREVIEW, false);
    }

    static boolean readFallback(Context context) {
        return readBoolean(context, PREF_KEY_FALLBACK, true);
    }

    static boolean readRemoveFillers(Context context) {
        return readBoolean(context, PREF_KEY_REMOVE_FILLERS, true);
    }

    static boolean readUseVocabulary(Context context) {
        return readBoolean(context, PREF_KEY_USE_VOCABULARY, true);
    }

    static boolean writeForDictation(Context context, boolean on) {
        boolean ok = writeBoolean(context, PREF_KEY_DICTATION, on);
        if (ok && on && RamblerGeminiTranscriptSettings.readForDictation(context)) {
            RamblerGeminiTranscriptSettings.writeForDictation(context, false);
        }
        return ok;
    }

    static boolean writeForPreview(Context context, boolean on) {
        boolean ok = writeBoolean(context, PREF_KEY_PREVIEW, on);
        if (ok && on && RamblerGeminiTranscriptSettings.readForPreview(context)) {
            RamblerGeminiTranscriptSettings.writeForPreview(context, false);
        }
        return ok;
    }

    static boolean writeFallback(Context context, boolean on) {
        return writeBoolean(context, PREF_KEY_FALLBACK, on);
    }

    static boolean writeRemoveFillers(Context context, boolean on) {
        return writeBoolean(context, PREF_KEY_REMOVE_FILLERS, on);
    }

    static boolean writeUseVocabulary(Context context, boolean on) {
        return writeBoolean(context, PREF_KEY_USE_VOCABULARY, on);
    }

    static int readWaitSeconds(Context context) {
        SharedPreferences prefs = RamblerEnhancementsSettings.preferencesOrNull(context);
        return prefs == null
                ? DEFAULT_WAIT_SECONDS
                : normalizeWait(prefs.getInt(PREF_KEY_WAIT_SECONDS, DEFAULT_WAIT_SECONDS));
    }

    static boolean writeWaitSeconds(Context context, int seconds) {
        SharedPreferences prefs = RamblerEnhancementsSettings.preferencesOrNull(context);
        return prefs != null
                && prefs.edit().putInt(PREF_KEY_WAIT_SECONDS, normalizeWait(seconds)).commit();
    }

    private static int normalizeWait(int seconds) {
        for (int allowed : WAIT_SECONDS) {
            if (allowed == seconds) {
                return seconds;
            }
        }
        return DEFAULT_WAIT_SECONDS;
    }

    static String readLanguage(Context context) {
        SharedPreferences prefs = RamblerEnhancementsSettings.preferencesOrNull(context);
        return normalizeLanguage(prefs == null ? null : prefs.getString(PREF_KEY_LANGUAGE, null));
    }

    static boolean writeLanguage(Context context, String choice) {
        SharedPreferences prefs = RamblerEnhancementsSettings.preferencesOrNull(context);
        return prefs != null
                && prefs.edit().putString(PREF_KEY_LANGUAGE, normalizeLanguage(choice)).commit();
    }

    static String normalizeLanguage(String choice) {
        String trimmed = choice == null ? "" : choice.trim();
        if (trimmed.isEmpty() || LANG_KEYBOARD.equalsIgnoreCase(trimmed)) {
            return LANG_KEYBOARD;
        }
        if (LANG_AUTO.equalsIgnoreCase(trimmed)) {
            return LANG_AUTO;
        }
        for (RamblerTinyAsrModels.Pack pack : RamblerTinyAsrModels.allPacks()) {
            for (RamblerTinyAsrModels.Language lang : pack.languages) {
                if (lang.code.equalsIgnoreCase(trimmed)) {
                    return lang.code;
                }
            }
        }
        return LANG_KEYBOARD;
    }

    static String languageLabel(Context context, String choice) {
        String normalized = normalizeLanguage(choice);
        if (LANG_KEYBOARD.equals(normalized)) {
            return RamblerText.get(context, R.string.rambler_gt_language_keyboard);
        }
        if (LANG_AUTO.equals(normalized)) {
            return RamblerText.get(context, R.string.rambler_gt_language_auto);
        }
        for (RamblerTinyAsrModels.Pack pack : RamblerTinyAsrModels.allPacks()) {
            for (RamblerTinyAsrModels.Language lang : pack.languages) {
                if (lang.code.equals(normalized)) {
                    return lang.name.equals(lang.nativeName)
                            ? lang.name
                            : lang.name + " (" + lang.nativeName + ")";
                }
            }
        }
        return normalized;
    }

    /** Maps a BCP-47 keyboard locale tag (e.g. {@code vi-VN}, {@code en-US}) to a TinyASR code. */
    static String fromKeyboardTag(String tag) {
        if (tag == null || tag.trim().isEmpty()) {
            return null;
        }
        Locale locale = Locale.forLanguageTag(tag.trim().replace('_', '-'));
        String lang = canonicalLanguage(locale.getLanguage());
        String country = locale.getCountry();
        String script = locale.getScript();
        if (lang.isEmpty()) {
            return null;
        }
        if ("zh".equals(lang)) {
            if ("HK".equalsIgnoreCase(country) || "MO".equalsIgnoreCase(country)) {
                return "yue";
            }
            if ("TW".equalsIgnoreCase(country) || "Hant".equalsIgnoreCase(script)) {
                return "zh-Hant";
            }
            return "zh-Hans";
        }
        if ("sr".equals(lang)) {
            return "Latn".equalsIgnoreCase(script) ? "sr_latn" : "sr";
        }
        if ("nb".equals(lang)) {
            return "no-Bokm\u00e5l";
        }
        if ("nn".equals(lang)) {
            return "no-Nynorsk";
        }
        if ("uz".equals(lang)) {
            return "Cyrl".equalsIgnoreCase(script) ? "uz-Cyrl" : "uz-Latn";
        }
        if ("ar".equals(lang) && !country.isEmpty()) {
            String regional = "ar-" + country.toUpperCase(Locale.ROOT);
            if (RamblerTinyAsrModels.packForLanguage(regional) != null) {
                return regional;
            }
            return "ar";
        }
        RamblerTinyAsrModels.Pack exact = RamblerTinyAsrModels.packForLanguage(lang);
        if (exact != null) {
            for (RamblerTinyAsrModels.Language candidate : exact.languages) {
                if (candidate.code.equalsIgnoreCase(lang)) {
                    return candidate.code;
                }
            }
            return exact.languages.get(0).code;
        }
        return null;
    }

    static String activeKeyboardTag(Context context) {
        if (context == null) {
            return "";
        }
        try {
            InputMethodManager imm = (InputMethodManager)
                    context.getSystemService(Context.INPUT_METHOD_SERVICE);
            InputMethodSubtype subtype = imm == null ? null : imm.getCurrentInputMethodSubtype();
            if (subtype == null) {
                return "";
            }
            String tag = subtype.getLanguageTag();
            return tag.isEmpty() ? subtype.getLocale().replace('_', '-') : tag;
        } catch (RuntimeException unavailable) {
            return "";
        }
    }

    /**
     * Resolves the single explicit language code to decode with, or {@code null} when auto-detection
     * across multiple installed languages should run.
     */
    static String resolveTargetLanguage(
            Context context, String preference, String keyboardTagOverride) {
        List<String> installed = RamblerTinyAsrModels.installedLanguageCodes(context);
        if (installed.isEmpty()) {
            return null;
        }
        String choice = normalizeLanguage(preference);
        if (!LANG_KEYBOARD.equals(choice) && !LANG_AUTO.equals(choice)) {
            return installed.contains(choice) ? choice : null;
        }
        if (LANG_KEYBOARD.equals(choice)) {
            String tag = keyboardTagOverride != null
                    ? keyboardTagOverride : activeKeyboardTag(context);
            String mapped = fromKeyboardTag(tag);
            if (mapped != null && installed.contains(mapped)) {
                return mapped;
            }
        }
        if (installed.size() == 1) {
            return installed.get(0);
        }
        // Multiple languages installed: auto-detect via TinyLID if available, else first installed.
        if (RamblerTinyAsrModels.isSupportInstalled(context, RamblerTinyAsrModels.LID_MODEL)) {
            return null;
        }
        return installed.get(0);
    }

    private static String canonicalLanguage(String language) {
        if (language == null) {
            return "";
        }
        switch (language.toLowerCase(Locale.ROOT)) {
            case "iw":
                return "he";
            case "in":
                return "id";
            case "no":
                return "nb";
            case "cmn":
                return "zh";
            default:
                return language.toLowerCase(Locale.ROOT);
        }
    }

    static void writeUsed(Context context, long tookMs, String lang) {
        String safeLang = lang == null ? "" : lang.replace(':', '_');
        writeOutcome(context, "OK:" + tookMs + ":" + safeLang);
    }

    static void writeProblem(Context context, RamblerTinyAsrRuntime.Problem problem) {
        writeOutcome(context, problem.name());
    }

    private static void writeOutcome(Context context, String outcome) {
        SharedPreferences prefs = RamblerEnhancementsSettings.preferencesOrNull(context);
        if (prefs != null) {
            prefs.edit().putString(PREF_KEY_LAST_OUTCOME, outcome).apply();
        }
    }

    static String readOutcomeCode(Context context) {
        SharedPreferences prefs = RamblerEnhancementsSettings.preferencesOrNull(context);
        return prefs == null ? "" : prefs.getString(PREF_KEY_LAST_OUTCOME, "");
    }

    static String describeLastOutcome(Context context) {
        String code = readOutcomeCode(context);
        if (code.isEmpty()) {
            return "";
        }
        try {
            if (code.startsWith("OK:")) {
                String rest = code.substring(3);
                int sep = rest.indexOf(':');
                long ms = sep >= 0
                        ? Long.parseLong(rest.substring(0, sep))
                        : Long.parseLong(rest);
                String lang = sep >= 0 ? rest.substring(sep + 1) : "";
                if (!lang.isEmpty()) {
                    return RamblerText.format(
                            context, R.string.rambler_ta_last_used_lang, lang, ms / 1000.0);
                }
                return RamblerText.format(
                        context, R.string.rambler_ta_last_used, ms / 1000.0);
            }
            return RamblerText.format(
                    context,
                    R.string.rambler_ta_last_kept,
                    RamblerTinyAsrRuntime.Problem.valueOf(code).describe(context));
        } catch (IllegalArgumentException unknown) {
            return "";
        }
    }

    static void exportTo(Context context, JSONObject out) throws JSONException {
        out.put("tinyAsrDictation", readForDictation(context));
        out.put("tinyAsrPreview", readForPreview(context));
        out.put("tinyAsrFallback", readFallback(context));
        out.put("tinyAsrWaitSeconds", readWaitSeconds(context));
        out.put("tinyAsrLanguage", readLanguage(context));
        out.put("tinyAsrRemoveFillers", readRemoveFillers(context));
        out.put("tinyAsrUseVocabulary", readUseVocabulary(context));
    }

    static void importFrom(Context context, JSONObject in) {
        if (in.has("tinyAsrDictation")) {
            writeForDictation(context, in.optBoolean("tinyAsrDictation"));
        }
        if (in.has("tinyAsrPreview")) {
            writeForPreview(context, in.optBoolean("tinyAsrPreview"));
        }
        if (in.has("tinyAsrFallback")) {
            writeFallback(context, in.optBoolean("tinyAsrFallback", true));
        }
        if (in.has("tinyAsrWaitSeconds")) {
            writeWaitSeconds(context, in.optInt("tinyAsrWaitSeconds"));
        }
        if (in.has("tinyAsrLanguage")) {
            writeLanguage(context, in.optString("tinyAsrLanguage"));
        }
        if (in.has("tinyAsrRemoveFillers")) {
            writeRemoveFillers(context, in.optBoolean("tinyAsrRemoveFillers", true));
        }
        if (in.has("tinyAsrUseVocabulary")) {
            writeUseVocabulary(context, in.optBoolean("tinyAsrUseVocabulary", true));
        }
    }

    private static boolean readBoolean(Context context, String key, boolean fallback) {
        SharedPreferences prefs = RamblerEnhancementsSettings.preferencesOrNull(context);
        return prefs == null ? fallback : prefs.getBoolean(key, fallback);
    }

    private static boolean writeBoolean(Context context, String key, boolean value) {
        SharedPreferences prefs = RamblerEnhancementsSettings.preferencesOrNull(context);
        return prefs != null && prefs.edit().putBoolean(key, value).commit();
    }
}

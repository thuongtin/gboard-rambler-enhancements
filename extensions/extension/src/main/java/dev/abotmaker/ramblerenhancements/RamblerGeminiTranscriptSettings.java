package dev.abotmaker.ramblerenhancements;

import android.content.Context;
import android.content.SharedPreferences;

import org.json.JSONException;
import org.json.JSONObject;

import java.util.regex.Pattern;

/** What the user chose for Gemini transcript. The key itself belongs to the AI service. */
final class RamblerGeminiTranscriptSettings {
    static final String PREF_KEY_DICTATION = "pref_rambler_gemini_transcript_dictation";
    static final String PREF_KEY_PREVIEW = "pref_rambler_gemini_transcript_preview";
    static final String PREF_KEY_FALLBACK = "pref_rambler_gemini_transcript_fallback";
    static final String PREF_KEY_WAIT_SECONDS = "pref_rambler_gemini_transcript_wait_seconds";
    static final String PREF_KEY_MODEL = "pref_rambler_gemini_transcript_model";
    /** One of {@link RamblerGeminiLanguages#choices()}. */
    static final String PREF_KEY_LANGUAGE = "pref_rambler_gemini_transcript_language";
    /** How the last dictation went. Never holds words or an error text from the server. */
    static final String PREF_KEY_LAST_OUTCOME = "pref_rambler_gemini_transcript_last_outcome";

    static final String[] OPTION_KEYS = {
            PREF_KEY_DICTATION,
            PREF_KEY_PREVIEW,
            PREF_KEY_FALLBACK,
            PREF_KEY_WAIT_SECONDS,
            PREF_KEY_MODEL,
            PREF_KEY_LANGUAGE,
            PREF_KEY_LAST_OUTCOME
    };

    static final String DEFAULT_MODEL = "gemini-transcribe-1";
    static final int DEFAULT_WAIT_SECONDS = 6;
    static final int[] WAIT_SECONDS = {3, 6, 12};

    private static final Pattern MODEL = Pattern.compile("[A-Za-z0-9._-]{1,80}");

    private RamblerGeminiTranscriptSettings() {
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

    static boolean writeForDictation(Context context, boolean on) {
        boolean ok = writeBoolean(context, PREF_KEY_DICTATION, on);
        if (ok && on && RamblerTinyAsrSettings.readForDictation(context)) {
            RamblerTinyAsrSettings.writeForDictation(context, false);
        }
        return ok;
    }

    static boolean writeForPreview(Context context, boolean on) {
        boolean ok = writeBoolean(context, PREF_KEY_PREVIEW, on);
        if (ok && on && RamblerTinyAsrSettings.readForPreview(context)) {
            RamblerTinyAsrSettings.writeForPreview(context, false);
        }
        return ok;
    }

    static boolean writeFallback(Context context, boolean on) {
        return writeBoolean(context, PREF_KEY_FALLBACK, on);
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

    static String readModel(Context context) {
        SharedPreferences prefs = RamblerEnhancementsSettings.preferencesOrNull(context);
        return prefs == null
                ? DEFAULT_MODEL
                : normalizeModel(prefs.getString(PREF_KEY_MODEL, DEFAULT_MODEL));
    }

    static boolean writeModel(Context context, String model) {
        SharedPreferences prefs = RamblerEnhancementsSettings.preferencesOrNull(context);
        return prefs != null
                && prefs.edit().putString(PREF_KEY_MODEL, normalizeModel(model)).commit();
    }

    /** The model goes into a web address, so anything unusual becomes the default. */
    static String normalizeModel(String model) {
        String name = model == null ? "" : model.trim();
        if (name.startsWith("models/")) {
            name = name.substring("models/".length());
        }
        return MODEL.matcher(name).matches() ? name : DEFAULT_MODEL;
    }

    static String readLanguage(Context context) {
        SharedPreferences prefs = RamblerEnhancementsSettings.preferencesOrNull(context);
        return RamblerGeminiLanguages.normalize(
                prefs == null ? null : prefs.getString(PREF_KEY_LANGUAGE, null));
    }

    static boolean writeLanguage(Context context, String choice) {
        SharedPreferences prefs = RamblerEnhancementsSettings.preferencesOrNull(context);
        return prefs != null && prefs.edit()
                .putString(PREF_KEY_LANGUAGE, RamblerGeminiLanguages.normalize(choice)).commit();
    }

    /** Saves that the last dictation used Gemini's words. */
    static void writeUsed(Context context, long tookMs) {
        writeOutcome(context, "OK:" + tookMs);
    }

    static void writeProblem(Context context, RamblerGeminiTranscript.Problem problem) {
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

    /** One line about the last dictation, or an empty text before the first one. */
    static String describeLastOutcome(Context context) {
        String code = readOutcomeCode(context);
        try {
            if (code.startsWith("OK:")) {
                return RamblerText.format(context, R.string.rambler_gt_last_used,
                        Long.parseLong(code.substring(3)) / 1000.0);
            }
            return code.isEmpty() ? "" : RamblerText.format(context, R.string.rambler_gt_last_kept,
                    RamblerGeminiTranscript.Problem.valueOf(code).describe(context));
        } catch (IllegalArgumentException unknown) {
            return "";
        }
    }

    static void exportTo(Context context, JSONObject out) throws JSONException {
        out.put("geminiTranscriptDictation", readForDictation(context));
        out.put("geminiTranscriptPreview", readForPreview(context));
        out.put("geminiTranscriptFallback", readFallback(context));
        out.put("geminiTranscriptWaitSeconds", readWaitSeconds(context));
        out.put("geminiTranscriptModel", readModel(context));
        out.put("geminiTranscriptLanguage", readLanguage(context));
    }

    static void importFrom(Context context, JSONObject in) {
        if (in.has("geminiTranscriptDictation")) {
            writeForDictation(context, in.optBoolean("geminiTranscriptDictation"));
        }
        if (in.has("geminiTranscriptPreview")) {
            writeForPreview(context, in.optBoolean("geminiTranscriptPreview"));
        }
        if (in.has("geminiTranscriptFallback")) {
            writeFallback(context, in.optBoolean("geminiTranscriptFallback", true));
        }
        if (in.has("geminiTranscriptWaitSeconds")) {
            writeWaitSeconds(context, in.optInt("geminiTranscriptWaitSeconds"));
        }
        if (in.has("geminiTranscriptModel")) {
            writeModel(context, in.optString("geminiTranscriptModel"));
        }
        if (in.has("geminiTranscriptLanguage")) {
            writeLanguage(context, in.optString("geminiTranscriptLanguage"));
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

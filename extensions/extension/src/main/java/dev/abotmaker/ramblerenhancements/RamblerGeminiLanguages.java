package dev.abotmaker.ramblerenhancements;

import android.content.Context;
import android.view.inputmethod.InputMethodManager;
import android.view.inputmethod.InputMethodSubtype;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;
import java.util.Locale;

/** The languages Gemini can be told to expect in a recording. */
final class RamblerGeminiLanguages {
    /** Gemini finds out by itself. Nothing is sent. */
    static final String AUTO = "auto";
    /** The language of the keyboard that is open when the dictation starts. */
    static final String KEYBOARD = "keyboard";

    /** From https://aistudio.google.com/docs/transcribe, English and Vietnamese first. */
    private static final String[] CODES = {
            "en-US", "vi-VN",
            "af-ZA", "am-ET", "ar-EG", "as-IN", "az-AZ", "be-BY", "bg-BG", "bn-BD", "bn-IN",
            "bs-BA", "ca-ES", "ceb", "cmn-Hans-CN", "cs-CZ", "da-DK", "de-DE", "el-GR", "en-GB",
            "en-IN", "es-419", "es-US", "et-EE", "fa-IR", "fi-FI", "fil-PH", "fr-FR", "gl-ES",
            "gu-IN", "ha-NG", "he-IL", "hi-IN", "hr-HR", "hu-HU", "hy-AM", "id-ID", "is-IS",
            "it-IT", "ja-JP", "jv-ID", "ka-GE", "kea-CV", "kk-KZ", "km-KH", "kn-IN", "ko-KR",
            "ky-KG", "ln-CD", "lt-LT", "lv-LV", "mk-MK", "ml-IN", "mn-MN", "mr-IN", "ms-MY",
            "mt-MT", "my-MM", "nb-NO", "ne-NP", "nl-NL", "or-IN", "pa-IN", "pl-PL", "pt-BR",
            "pt-PT", "ro-RO", "ru-RU", "rup-BG", "sd-Arab-IN", "sk-SK", "sl-SI", "sr-RS",
            "sv-SE", "sw-KE", "te-IN", "tg-TJ", "th-TH", "tr-TR", "uk-UA", "uz-UZ",
            "yue-Hant-HK"
    };

    private RamblerGeminiLanguages() {
    }

    static List<String> codes() {
        return Collections.unmodifiableList(Arrays.asList(CODES));
    }

    /** All choices in the order they are shown. */
    static List<String> choices() {
        List<String> choices = new ArrayList<>();
        choices.add(AUTO);
        choices.add(KEYBOARD);
        choices.addAll(codes());
        return choices;
    }

    static String normalize(String choice) {
        for (String known : choices()) {
            if (known.equalsIgnoreCase(choice == null ? "" : choice.trim())) {
                return known;
            }
        }
        return AUTO;
    }

    static String label(Context context, String choice) {
        switch (choice) {
            case AUTO:
                return RamblerText.get(context, R.string.rambler_gt_language_auto);
            case KEYBOARD:
                return RamblerText.get(context, R.string.rambler_gt_language_keyboard);
            case "en-US":
                return "English (US)";
            case "vi-VN":
                return "Ti\u1ebfng Vi\u1ec7t";
            default:
                return RamblerText.nativeDisplayName(choice);
        }
    }

    /** What to send for the user's choice. Empty lets Gemini find out by itself. */
    static List<String> forRequest(Context context, String choice) {
        String code = KEYBOARD.equals(choice)
                ? fromKeyboard(keyboardTag(context))
                : AUTO.equals(choice) ? null : choice;
        return code == null
                ? Collections.<String>emptyList()
                : Collections.singletonList(code);
    }

    private static String keyboardTag(Context context) {
        try {
            InputMethodManager manager = (InputMethodManager)
                    context.getSystemService(Context.INPUT_METHOD_SERVICE);
            InputMethodSubtype subtype =
                    manager == null ? null : manager.getCurrentInputMethodSubtype();
            if (subtype == null) {
                return "";
            }
            String tag = subtype.getLanguageTag();
            return tag.isEmpty() ? subtype.getLocale().replace('_', '-') : tag;
        } catch (RuntimeException unavailable) {
            return "";
        }
    }

    /** The code for a keyboard's language, or null when Gemini has none for it. */
    static String fromKeyboard(String tag) {
        if (tag == null || tag.trim().isEmpty()) {
            return null;
        }
        Locale keyboard = Locale.forLanguageTag(tag.trim());
        String language = currentCode(keyboard.getLanguage());
        String country = keyboard.getCountry();
        if (language.equals("zh")) {
            if (country.equals("HK") || country.equals("MO")) {
                return "yue-Hant-HK";
            }
            // Gemini has no code for Mandarin in traditional letters.
            boolean traditional = country.equals("TW") || keyboard.getScript().equals("Hant");
            return traditional ? null : "cmn-Hans-CN";
        }
        if (language.equals("es") && !country.isEmpty() && !country.equals("ES")) {
            return country.equals("US") ? "es-US" : "es-419";
        }
        String sameLanguage = null;
        for (String code : CODES) {
            Locale known = Locale.forLanguageTag(code);
            if (!currentCode(known.getLanguage()).equals(language)) {
                continue;
            }
            if (known.getCountry().equals(country)) {
                return code;
            }
            sameLanguage = sameLanguage == null ? code : sameLanguage;
        }
        return sameLanguage;
    }

    /** Java and Android still use old codes for some languages. */
    private static String currentCode(String language) {
        switch (language) {
            case "iw":
                return "he";
            case "in":
                return "id";
            case "tl":
                return "fil";
            case "no":
                return "nb";
            case "cmn":
                return "zh";
            default:
                return language;
        }
    }
}

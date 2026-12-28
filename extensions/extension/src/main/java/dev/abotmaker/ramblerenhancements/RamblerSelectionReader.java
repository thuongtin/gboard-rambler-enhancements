package dev.abotmaker.ramblerenhancements;

import android.inputmethodservice.InputMethodService;
import android.os.Build;
import android.view.inputmethod.ExtractedText;
import android.view.inputmethod.ExtractedTextRequest;
import android.view.inputmethod.InputConnection;
import android.view.inputmethod.SurroundingText;

import java.lang.reflect.Field;
import java.lang.reflect.Modifier;

/**
 * Finds out which text is selected in the field.
 *
 * <p>Gboard hands the patch its own wrapper, not an {@link InputConnection}. What the wrapper
 * returns holds the whole text it read, so text that is neither before nor after the cursor is
 * selected. The connection to the app is asked when that doesn't answer the question.</p>
 */
final class RamblerSelectionReader {
    private RamblerSelectionReader() {
    }

    /** The selected text, empty when nothing is selected, or null when it can't be told. */
    static String read(Object pcn, RamblerLearnedFixesTracker.SurroundingText around) {
        String held = around == null ? null : fromHeldText(around);
        boolean nothingAround = around == null || around.before == null || around.after == null
                || around.before.isEmpty() && around.after.isEmpty();
        if (held != null && !(held.isEmpty() && nothingAround)) {
            return held;
        }
        // An empty text could be any field of the class, so it alone doesn't prove much.
        String asked = fromConnection(connectionOf(pcn));
        return asked == null ? held : asked;
    }

    private static String fromHeldText(RamblerLearnedFixesTracker.SurroundingText around) {
        if (around.source == null || around.before == null || around.after == null) {
            return null;
        }
        int sides = around.before.length() + around.after.length();
        String selected = null;
        for (Class<?> cls = around.source.getClass();
                cls != null && cls != Object.class; cls = cls.getSuperclass()) {
            for (Field field : cls.getDeclaredFields()) {
                if (Modifier.isStatic(field.getModifiers()) || field.getType().isPrimitive()) {
                    continue;
                }
                Object value;
                try {
                    field.setAccessible(true);
                    value = field.get(around.source);
                } catch (Throwable ignored) {
                    continue;
                }
                if (!(value instanceof CharSequence)) {
                    continue;
                }
                String text = value.toString();
                if (text.length() < sides || !text.startsWith(around.before)
                        || !text.endsWith(around.after)) {
                    continue;
                }
                String between = text.substring(
                        around.before.length(), text.length() - around.after.length());
                if (selected == null || between.length() > selected.length()) {
                    selected = between;
                }
            }
        }
        return selected;
    }

    private static InputConnection connectionOf(Object pcn) {
        if (pcn instanceof InputConnection) {
            return (InputConnection) pcn;
        }
        try {
            InputMethodService service = RamblerPostDictationByok.activeImeServiceOrNull();
            return service == null ? null : service.getCurrentInputConnection();
        } catch (Throwable ignored) {
            return null;
        }
    }

    static String fromConnection(InputConnection connection) {
        if (connection == null) {
            return null;
        }
        try {
            CharSequence selected = connection.getSelectedText(0);
            if (selected != null && selected.length() > 0) {
                return selected.toString();
            }
            // Apps also return null when they don't support the question.
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                SurroundingText around = connection.getSurroundingText(1, 1, 0);
                if (around != null) {
                    return part(around.getText(),
                            around.getSelectionStart(), around.getSelectionEnd());
                }
            }
            ExtractedText all = connection.getExtractedText(new ExtractedTextRequest(), 0);
            return all == null ? null : part(all.text, all.selectionStart, all.selectionEnd);
        } catch (Throwable ignored) {
            return null;
        }
    }

    private static String part(CharSequence text, int start, int end) {
        int from = Math.min(start, end);
        int to = Math.max(start, end);
        return text == null || from < 0 || to > text.length()
                ? null
                : text.subSequence(from, to).toString();
    }
}

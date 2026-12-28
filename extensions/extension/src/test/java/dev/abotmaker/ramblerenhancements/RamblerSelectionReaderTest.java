package dev.abotmaker.ramblerenhancements;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertNull;

import android.text.Editable;
import android.text.Selection;
import android.text.SpannableStringBuilder;
import android.view.View;
import android.view.inputmethod.BaseInputConnection;
import android.view.inputmethod.InputConnection;

import org.junit.Test;
import org.junit.runner.RunWith;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.RuntimeEnvironment;
import org.robolectric.annotation.Config;

import java.util.Random;

@RunWith(RobolectricTestRunner.class)
@Config(sdk = 34)
public class RamblerSelectionReaderTest {
    private static final class Held {
        @SuppressWarnings("unused")
        private final int start;
        @SuppressWarnings("unused")
        private final CharSequence text;

        Held(int start, CharSequence text) {
            this.start = start;
            this.text = text;
        }
    }

    private static InputConnection editor(String text, int start, int end) {
        Editable editable = new SpannableStringBuilder(text);
        Selection.setSelection(editable, start, end);
        return new BaseInputConnection(new View(RuntimeEnvironment.getApplication()), true) {
            @Override
            public Editable getEditable() {
                return editable;
            }
        };
    }

    private static RamblerLearnedFixesTracker.SurroundingText around(
            String text, int start, int end, Object source) {
        return new RamblerLearnedFixesTracker.SurroundingText(
                text.substring(0, start), text.substring(end), source);
    }

    @Test
    public void findsTheSelectionInWhatTheKeyboardRead() {
        Random random = new Random(1);
        for (int i = 0; i < 500; i++) {
            StringBuilder letters = new StringBuilder("a");
            for (int n = random.nextInt(12); n > 0; n--) {
                letters.append(random.nextBoolean() ? 'a' : 'b');
            }
            String text = letters.toString();
            int start = random.nextInt(text.length() + 1);
            int end = start + random.nextInt(text.length() - start + 1);
            assertEquals(text + " " + start + "-" + end, text.substring(start, end),
                    RamblerSelectionReader.read(
                            new Object(), around(text, start, end, new Held(start, text))));
        }
    }

    @Test
    public void asksTheAppWhenTheKeyboardDoesNotSay() {
        String text = "Dear Sam";
        assertEquals("Sam", RamblerSelectionReader.read(
                editor(text, 5, 8), around(text, 5, 8, null)));
        assertEquals(text, RamblerSelectionReader.read(editor(text, 0, 8), null));
        // An unrelated empty text must not hide that everything is selected.
        assertEquals(text, RamblerSelectionReader.read(
                editor(text, 0, 8), around(text, 0, 8, new Held(0, ""))));
    }

    @Test
    public void saysWhenItCannotTell() {
        assertNull(RamblerSelectionReader.read(new Object(), around("Dear", 4, 4, null)));
        assertNull(RamblerSelectionReader.read(null, null));
    }
}

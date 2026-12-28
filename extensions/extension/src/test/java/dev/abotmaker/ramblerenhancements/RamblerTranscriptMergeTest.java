package dev.abotmaker.ramblerenhancements;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertNull;

import dev.abotmaker.ramblerenhancements.RamblerTranscriptMerge.Field;

import org.junit.Test;

import java.util.Random;

public class RamblerTranscriptMergeTest {
    private static final Field EMPTY = Field.of("", "", false);

    private static String merge(String raw, String words, Field field) {
        return RamblerTranscriptMerge.replaceWords(raw, words, false, field);
    }

    @Test
    public void replacesWhatWasDictatedIntoAnEmptyField() {
        assertEquals("Xin chào Ethan", merge("Sin chao Ithan", "Xin chào Ethan", EMPTY));
        assertEquals("", merge("Something", "", EMPTY));
    }

    @Test
    public void appendOnlyReplacesEverythingAndKeepsSpaces() {
        assertEquals(" new words\n", RamblerTranscriptMerge.replaceWords(
                " knew birds\n", "new words", true, Field.UNKNOWN));
    }

    /** Text the user already had must never change, whatever was said. */
    @Test
    public void textAroundTheCursorStays() {
        String[] words = {"meet", "me", "at", "noon", "xin", "chào", "bạn", "明天", "見", "3", "ok."};
        for (int seed = 0; seed < 2_000; seed++) {
            Random random = new Random(seed);
            String before = phrase(random, words, 6);
            String after = phrase(random, words, 6);
            String spoken = "s" + phrase(random, words, 8);
            String gemini = spoken + " extra";
            String raw = before + " " + spoken + " " + after;
            assertEquals("seed " + seed, before + " " + gemini + " " + after,
                    merge(raw, gemini, Field.of(before, after, false)));
        }
    }

    private static String phrase(Random random, String[] words, int max) {
        StringBuilder text = new StringBuilder();
        for (int i = random.nextInt(max); i >= 0; i--) {
            text.append(words[random.nextInt(words.length)]).append(i == 0 ? "" : " ");
        }
        return text.toString();
    }

    @Test
    public void keepsRamblersAnswerToARequest() {
        Field field = Field.of("Dear Sam, see you on Monday", "", false);
        assertNull(merge("Dear Sam, see you on Tuesday", "change Monday to Tuesday", field));
        assertNull(merge("Hi Sam, see you Monday!", "make it more casual", field));
        assertNull(merge("Dear Sam, see you on Monday", "never mind", field));
        assertNull(merge("Dear Sam, see you on Monday 🙂🎉 party", "add an emoji please", field));
    }

    @Test
    public void unknownFieldNeedsTheSameSpeech() {
        assertEquals("see you at the harbour",
                merge("see you at the harbor", "see you at the harbour", Field.UNKNOWN));
        assertNull(merge("Best regards, Sam", "sign it with my name", Field.UNKNOWN));
        assertNull(merge("Whatever was there", "", Field.UNKNOWN));
    }

    @Test
    public void comparesScriptsWithoutSpacesByCharacter() {
        assertEquals("我們明天見面吧", merge("我们明天見面", "我們明天見面吧", Field.UNKNOWN));
    }
}

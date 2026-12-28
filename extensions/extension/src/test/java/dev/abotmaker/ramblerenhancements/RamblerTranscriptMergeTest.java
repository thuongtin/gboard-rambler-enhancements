package dev.abotmaker.ramblerenhancements;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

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

    private static final String OLD =
            "I wanted to ask whether we could move our lunch to some other day next week.";
    private static final String HEARD = "Meet when at the harbor tomorrow morning.";
    private static final String SPOKEN = "Meet Nguyen at the harbour tomorrow morning.";

    @Test
    public void textAroundAReplacedSelectionStays() {
        assertEquals("Dear Sam, " + SPOKEN + " Regards, Alex.",
                merge("Dear Sam, " + HEARD + " Regards, Alex.", SPOKEN,
                        Field.of("Dear Sam, ", " Regards, Alex.", OLD)));
        assertEquals("Dear Sam, " + SPOKEN,
                merge("Dear Sam, " + HEARD, SPOKEN, Field.of("Dear Sam, ", "", OLD)));
        assertEquals(SPOKEN + " Regards, Alex.",
                merge(HEARD + " Regards, Alex.", SPOKEN, Field.of("", " Regards, Alex.", OLD)));
        assertEquals(SPOKEN, merge(HEARD, SPOKEN, Field.of("", "", OLD)));
        assertEquals("nothing is selected", "Dear Sam, " + SPOKEN + " Regards, Alex.",
                merge("Dear Sam, " + HEARD + " Regards, Alex.", SPOKEN,
                        Field.of("Dear Sam, ", " Regards, Alex.", "")));
    }

    @Test
    public void ramblersResultStaysWhenTheTextAroundTheWordsIsNotTheSame() {
        String[] results = {
                "Hi Sam, " + HEARD + " Regards, Alex.",
                "Dear Sam, " + HEARD + " Best, Alex.",
                "Hi Samuel, " + HEARD + " Cheers!",
                HEARD};
        for (String selected : new String[] {OLD, ""}) {
            Field field = Field.of("Dear Sam, ", " Regards, Alex.", selected);
            for (String result : results) {
                assertNull(result, merge(result, SPOKEN, field));
            }
        }
        assertNull("the ends overlap", merge("one two", "one two", Field.of("one ", " two", OLD)));
    }

    @Test
    public void anEditedSelectionStaysAsRamblerMadeIt() {
        Field field = Field.of("Dear Sam, ", " Regards, Alex.", "see you on Monday at noon");
        assertNull(merge("Dear Sam, see you on Tuesday at noon Regards, Alex.",
                "see you on Tuesday at noon instead", field));
        assertNull(merge("Dear Sam, until Monday! Regards, Alex.", "make it shorter", field));
        assertNull("deleted", merge("Dear Sam,  Regards, Alex.", "delete that", field));
        assertNull("nothing to put in",
                merge("Dear Sam, " + HEARD + " Regards, Alex.", "", field));
    }

    /** Either the text around the selection is still all there, or nothing is replaced. */
    @Test
    public void textAroundASelectionIsNeverLost() {
        String[] words = {"meet", "me", "at", "noon", "xin", "ch\u00e0o", "\u660e\u5929", "3", "ok."};
        int replaced = 0;
        for (int seed = 0; seed < 2_000; seed++) {
            Random random = new Random(seed);
            String before = random.nextInt(4) == 0 ? "" : phrase(random, words, 6) + " ";
            String after = random.nextInt(4) == 0 ? "" : " " + phrase(random, words, 6);
            String spoken = "s" + phrase(random, words, 8);
            String merged = merge(before + spoken + after, spoken + " extra",
                    Field.of(before, after, "old " + phrase(random, words, 12)));
            if (merged != null) {
                replaced++;
                assertEquals("seed " + seed, before + spoken + " extra" + after, merged);
            }
        }
        assertTrue("replaced " + replaced, replaced > 500);
    }

    @Test
    public void anUnknownFieldKeepsRamblersResult() {
        String heard = "We should meet at the harbor tomorrow morning.";
        String words = "We should meet at the harbour tomorrow morning.";
        assertNull(merge("Existing note. " + heard, words, Field.UNKNOWN));
        assertNull("nothing tells that the field was empty", merge(heard, words, Field.UNKNOWN));
        assertNull(merge("Whatever was there", "", Field.UNKNOWN));
        assertEquals("only new words", words,
                RamblerTranscriptMerge.replaceWords(heard, words, true, Field.UNKNOWN));
    }

    @Test
    public void comparesScriptsWithoutSpacesByCharacter() {
        assertEquals("我們明天見面吧", merge(
                "我们明天見面", "我們明天見面吧", Field.of("", "", "晚安")));
    }
}

package dev.abotmaker.ramblerenhancements;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertTrue;

import android.app.AlertDialog;
import android.content.Context;
import android.content.Intent;
import android.os.Looper;
import android.view.View;
import android.view.ViewGroup;
import android.widget.EditText;
import android.widget.TextView;

import dev.abotmaker.ramblerenhancements.RamblerGeminiVocabulary.ImportSummary;
import dev.abotmaker.ramblerenhancements.RamblerGeminiVocabulary.SaveResult;
import dev.abotmaker.ramblerenhancements.RamblerGeminiVocabulary.Term;

import org.json.JSONObject;
import org.junit.After;
import org.junit.Before;
import org.junit.Test;
import org.junit.runner.RunWith;
import org.robolectric.Robolectric;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.RuntimeEnvironment;
import org.robolectric.Shadows;
import org.robolectric.android.controller.ActivityController;
import org.robolectric.annotation.Config;
import org.robolectric.shadows.ShadowAlertDialog;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;
import java.util.Random;

@RunWith(RobolectricTestRunner.class)
@Config(sdk = 34, qualifiers = "en-rUS")
public final class RamblerGeminiVocabularyTest {
    private final Context context = RuntimeEnvironment.getApplication();
    private boolean livePreview;

    @Before
    public void setUp() {
        livePreview = RamblerDynamicConfig.FEATURE_LIVE_PREVIEW;
        RamblerDynamicConfig.FEATURE_LIVE_PREVIEW = true;
        RamblerFlagRuntime.clearForTesting();
    }

    @After
    public void tearDown() {
        RamblerDynamicConfig.FEATURE_LIVE_PREVIEW = livePreview;
    }

    private static Term term(String text, String... soundsLike) {
        return new Term(text, Arrays.asList(soundsLike), true);
    }

    private static String fix(String text, Term... terms) {
        return new RamblerSoundsLike(Arrays.asList(terms), Collections.<String>emptyList())
                .apply(text);
    }

    private static List<String> texts(List<Term> terms) {
        List<String> texts = new ArrayList<>();
        for (Term term : terms) {
            texts.add(term.text);
        }
        return texts;
    }

    // ---- Cleaning ----

    @Test
    public void termsAreCleaned() {
        assertEquals("Visual Studio Code", term("  Visual\n Studio\u00a0\tCode \u0000").text);
        assertEquals("", term(" \n ").text);
        assertEquals("", new Term(null, null, true).text);
        assertEquals(120, term("a".repeat(120)).text.length());
        assertEquals("", term("a".repeat(121)).text);
        assertEquals("Ti\u1ebfng", term("Tie\u0302\u0301ng").text);
    }

    @Test
    public void spellingsAreCleaned() {
        assertEquals(Arrays.asList("o ca", "or car"),
                term("Orca", " o  ca ", "O CA", "orca", "x", "", null, "or car").soundsLike);
        assertEquals(Arrays.asList("one", "two"), term("Term", "one, two,, ONE").soundsLike);
        String[] many = new String[20];
        for (int i = 0; i < many.length; i++) {
            many[i] = "spelling " + i;
        }
        assertEquals(16, term("Term", many).soundsLike.size());
    }

    @Test
    public void onlyAThousandDifferentTermsAreKept() {
        List<Term> raw = new ArrayList<>();
        raw.add(term("First"));
        raw.add(term("FIRST", "other"));
        raw.add(term(""));
        for (int i = 0; i < 1_200; i++) {
            raw.add(term("term " + i));
        }
        List<Term> clean = RamblerGeminiVocabulary.sanitize(raw);
        assertEquals(1_000, clean.size());
        assertEquals("First", clean.get(0).text);
        assertEquals("term 998", clean.get(999).text);

        assertTrue(RamblerGeminiVocabulary.write(context, raw));
        assertEquals(SaveResult.FULL, RamblerGeminiVocabulary.save(context, null, term("New")));
        assertEquals(SaveResult.SAVED,
                RamblerGeminiVocabulary.save(context, "first", term("Renamed")));
        assertEquals("Renamed", RamblerGeminiVocabulary.read(context).get(0).text);
    }

    // ---- Storing ----

    @Test
    public void termsAreAddedChangedAndRemoved() {
        assertEquals(SaveResult.SAVED,
                RamblerGeminiVocabulary.save(context, null, term("Orca", "o ca")));
        assertEquals(SaveResult.SAVED, RamblerGeminiVocabulary.save(context, null, term("Zed")));
        assertEquals(SaveResult.DUPLICATE,
                RamblerGeminiVocabulary.save(context, null, term("orca")));
        assertEquals(SaveResult.DUPLICATE,
                RamblerGeminiVocabulary.save(context, "Zed", term("ORCA")));
        assertEquals(SaveResult.INVALID, RamblerGeminiVocabulary.save(context, null, term(" ")));
        assertEquals(SaveResult.SAVED,
                RamblerGeminiVocabulary.save(context, "Orca", term("ORCA", "or car")));
        assertEquals(SaveResult.SAVED, RamblerGeminiVocabulary.save(
                context, "Zed", term("Zed").withEnabled(false)));

        List<Term> stored = RamblerGeminiVocabulary.read(context);
        assertEquals(Arrays.asList("ORCA", "Zed"), texts(stored));
        assertEquals(Collections.singletonList("or car"), stored.get(0).soundsLike);
        assertEquals(Collections.singletonList("ORCA"),
                texts(RamblerGeminiVocabulary.enabled(stored)));

        assertTrue(RamblerGeminiVocabulary.remove(context, "orca"));
        assertEquals(Collections.singletonList("Zed"),
                texts(RamblerGeminiVocabulary.read(context)));
    }

    @Test
    public void brokenStorageIsAnEmptyList() {
        RamblerEnhancementsSettings.preferencesOrNull(context).edit()
                .putString(RamblerGeminiVocabulary.PREF_KEY, "[{\"term\":").commit();
        assertTrue(RamblerGeminiVocabulary.read(context).isEmpty());
        RamblerEnhancementsSettings.preferencesOrNull(context).edit()
                .putString(RamblerGeminiVocabulary.PREF_KEY, "[1,{},{\"term\":\"Orca\"}]").commit();
        assertEquals(Collections.singletonList("Orca"),
                texts(RamblerGeminiVocabulary.read(context)));
    }

    @Test
    public void backupBringsTheTermsBackAndDefaultsLeaveThemAlone() throws Exception {
        List<Term> terms = Arrays.asList(
                term("Orca", "o ca"), term("Zed").withEnabled(false));
        RamblerGeminiVocabulary.write(context, terms);
        String stored = RamblerGeminiVocabulary.toJson(terms).toString();
        String backup = RamblerBackupManager.exportJson(context);

        assertTrue(RamblerDefaultSettings.restore(context));
        assertEquals(2, RamblerGeminiVocabulary.read(context).size());

        RamblerGeminiVocabulary.write(context, Collections.<Term>emptyList());
        assertTrue(RamblerBackupManager.importJson(context, backup).success);
        assertEquals(stored, RamblerGeminiVocabulary.toJson(
                RamblerGeminiVocabulary.read(context)).toString());

        JSONObject older = new JSONObject(backup);
        older.remove(RamblerGeminiVocabulary.BACKUP_KEY);
        assertTrue(RamblerBackupManager.importJson(context, older.toString()).success);
        assertEquals("an older backup keeps them",
                2, RamblerGeminiVocabulary.read(context).size());
    }

    // ---- Text files ----

    @Test
    public void readsTextFiles() {
        RamblerGeminiVocabulary.write(context,
                Collections.singletonList(term("Orca", "o ca").withEnabled(false)));
        ImportSummary summary = RamblerGeminiVocabulary.importText(context,
                "\uFEFForca: O CA, or car\r\n\r\nNext.js\n16:9\nhttps://example.com\nNext.js\n"
                        + "a".repeat(200) + "\n: only spellings\n");
        assertEquals(3, summary.added);
        assertEquals(1, summary.extended);
        assertEquals(3, summary.skipped);
        List<Term> terms = RamblerGeminiVocabulary.read(context);
        assertEquals(Arrays.asList("Orca", "Next.js", "16:9", "https://example.com"),
                texts(terms));
        assertEquals(Arrays.asList("o ca", "or car"), terms.get(0).soundsLike);
        assertFalse(terms.get(0).enabled);
    }

    @Test
    public void everyTermSurvivesATextFile() {
        String[] pieces = {"a", "B", ":", "\\", " ", "#", "\u1ed1c", "\"", "."};
        Random random = new Random(7);
        for (int round = 0; round < 2_000; round++) {
            Term original = term(randomText(random, pieces),
                    randomText(random, pieces), randomText(random, pieces));
            if (original.text.isEmpty()) {
                continue;
            }
            String file = RamblerGeminiVocabulary.toText(Collections.singletonList(original));
            List<Term> read = RamblerGeminiVocabulary.parseText(file);
            assertEquals(file, 1, read.size());
            assertEquals(file, original.text, read.get(0).text);
            assertEquals(file, original.soundsLike, read.get(0).soundsLike);
        }
    }

    private static String randomText(Random random, String[] pieces) {
        StringBuilder text = new StringBuilder();
        for (int i = random.nextInt(7); i >= 0; i--) {
            text.append(pieces[random.nextInt(pieces.length)]);
        }
        return text.toString();
    }

    // ---- Misheard spellings ----

    @Test
    public void wholeMisheardWordsAreReplaced() {
        Term orca = term("Orca", "\u1ed1c c\u00e0", "o ca");
        Term config = term("config", "c\u1ea7n ph\u00edch", "con ph\u00edch");
        assertEquals("M\u1edf Orca r\u1ed3i s\u1eeda config, \u0111\u1eebng s\u1eeda toca hay \u1ed1c c\u00e0ng.",
                fix("M\u1edf \u1ed1c c\u00e0 r\u1ed3i s\u1eeda con ph\u00edch, \u0111\u1eebng s\u1eeda toca hay \u1ed1c c\u00e0ng.",
                        orca, config));
        assertEquals("s\u1eeda config", fix("s\u1eeda Con Ph\u00edch", config));
        assertEquals("(Orca)", fix("(O CA)", orca));
        assertEquals("the letters may be composed differently",
                "Orca", fix("o\u0302\u0301c ca\u0300", orca));
    }

    @Test
    public void aSentenceStillStartsWithACapitalLetter() {
        Term config = term("config", "con ph\u00edch");
        Term deadline = term("deadline", "dead line");
        assertEquals("Config xong. Deadline l\u00e0 mai",
                fix("Con ph\u00edch xong. Dead Line l\u00e0 mai", config, deadline));
        assertEquals("config xong", fix("con ph\u00edch xong", config));
    }

    @Test
    public void theLongestSpellingWinsAndTermsProtectThemselves() {
        assertEquals("New York City", fix("nu yok siti",
                term("New York", "nu yok"), term("New York City", "nu yok siti")));
        Term next = term("next", "n\u1ebfch");
        Term nextJs = term("Next.js");
        assertEquals("next v\u00e0 Next.js", fix("n\u1ebfch v\u00e0 Next.js", next, nextJs));
        assertEquals("Open Code Hub, open code it", fix("Open Code Hub, open it",
                term("Open Code Hub"), term("open code", "open")));
        assertEquals("replaced text is not looked at again",
                "ab cd zz", fix("xy ab", term("ab cd", "xy"), term("zz", "ab")));
        assertEquals("a dictionary word is right as it is", "Orka", new RamblerSoundsLike(
                Collections.singletonList(term("Orca", "orka")),
                Collections.singletonList("Orka")).apply("Orka"));
    }

    @Test
    public void withoutSpellingsNothingChanges() {
        assertTrue(new RamblerSoundsLike(Collections.singletonList(term("Go", "g", "go")),
                Collections.singletonList("word")).isEmpty());
        assertEquals("Tie\u0302\u0301ng", fix("Tie\u0302\u0301ng", term("Go")));
    }

    @Test
    public void correctTextNeverChanges() {
        Random random = new Random(11);
        Term[] terms = {term("alpha", "al fa", "beta x"), term("beta", "bay ta"),
                term("alpha beta", "al"), term("C++", "see plus")};
        for (int round = 0; round < 500; round++) {
            StringBuilder text = new StringBuilder();
            for (int i = random.nextInt(6); i >= 0; i--) {
                text.append(terms[random.nextInt(terms.length)].text)
                        .append(random.nextBoolean() ? " " : ", ");
            }
            assertEquals(text.toString(), fix(text.toString(), terms));
        }
    }

    // ---- What goes to Gemini ----

    @Test
    public void theUsersTermsComeFirstAndTheLimitHolds() {
        List<String> dictionary = new ArrayList<>(Arrays.asList("ORCA", " Sam ", ""));
        for (int i = 0; i < 1_100; i++) {
            dictionary.add("word " + i);
        }
        List<String> words = RamblerGeminiVocabulary.forRequest(
                Arrays.asList(term("Zed"), term("Orca")), dictionary);
        assertEquals(1_000, words.size());
        assertEquals(Arrays.asList("Zed", "Orca", "Sam", "word 0"), words.subList(0, 4));
    }

    @Test
    public void theRequestHasOnlyWhatIsSet() throws Exception {
        List<String> none = Collections.emptyList();
        JSONObject plain = options(none, none);
        assertFalse(plain.has("customVocabulary"));
        assertFalse(plain.has("languageCodes"));
        assertFalse(options(Collections.singletonList(" "), none).has("customVocabulary"));

        List<String> many = new ArrayList<>();
        for (int i = 0; i < 1_001; i++) {
            many.add("word " + i);
        }
        JSONObject full = options(many, Collections.singletonList("vi-VN"));
        assertEquals(1_000, full.getJSONArray("customVocabulary").length());
        assertEquals("[\"vi-VN\"]", full.getJSONArray("languageCodes").toString());
    }

    private static JSONObject options(List<String> vocabulary, List<String> languages)
            throws Exception {
        return new JSONObject(RamblerGeminiTranscribeClient.requestJson(
                new byte[] {1}, vocabulary, languages))
                .getJSONObject("generationConfig").getJSONObject("audioTranscriptionConfig");
    }

    // ---- Default language ----

    @Test
    public void theDefaultLanguageIsRemembered() {
        assertEquals("auto", RamblerGeminiTranscriptSettings.readLanguage(context));
        for (String choice : RamblerGeminiLanguages.choices()) {
            assertTrue(RamblerGeminiTranscriptSettings.writeLanguage(context, choice));
            assertEquals(choice, RamblerGeminiTranscriptSettings.readLanguage(context));
            assertFalse(choice, RamblerGeminiLanguages.label(context, choice).isEmpty());
        }
        RamblerGeminiTranscriptSettings.writeLanguage(context, "xx-YY");
        assertEquals("auto", RamblerGeminiTranscriptSettings.readLanguage(context));

        assertTrue(RamblerGeminiLanguages.forRequest(context, "auto").isEmpty());
        assertEquals(Collections.singletonList("vi-VN"),
                RamblerGeminiLanguages.forRequest(context, "vi-VN"));
    }

    @Test
    public void everyLanguageHasItsOwnName() {
        List<String> names = new ArrayList<>();
        for (String choice : RamblerGeminiLanguages.choices()) {
            String name = RamblerGeminiLanguages.label(context, choice);
            assertFalse(choice + " " + name, names.contains(name));
            names.add(name);
        }
    }

    @Test
    public void theKeyboardsLanguageBecomesACodeGeminiKnows() {
        String[][] expected = {
                {"vi", "vi-VN"}, {"vi-VN", "vi-VN"}, {"en-GB", "en-GB"}, {"en-AU", "en-US"},
                {"pt-PT", "pt-PT"}, {"iw", "he-IL"}, {"in-ID", "id-ID"}, {"no", "nb-NO"},
                {"tl", "fil-PH"}, {"es-MX", "es-419"}, {"es-US", "es-US"}, {"zh-CN", "cmn-Hans-CN"},
                {"zh-HK", "yue-Hant-HK"}, {"zh-TW", null}, {"eo", null}, {"", null}, {null, null}};
        for (String[] pair : expected) {
            assertEquals(pair[0], pair[1], RamblerGeminiLanguages.fromKeyboard(pair[0]));
        }
        for (String code : RamblerGeminiLanguages.codes()) {
            assertNotNull(code, RamblerGeminiLanguages.fromKeyboard(code));
        }
    }

    // ---- The page ----

    private RamblerEnhancementsActivity openPage() {
        RamblerEnhancementsActivity activity = Robolectric.buildActivity(
                RamblerEnhancementsActivity.class,
                new Intent(context, RamblerEnhancementsActivity.class).putExtra(
                        RamblerEnhancementsActivity.EXTRA_SECTION,
                        RamblerEnhancementsActivity.SECTION_GEMINI_VOCABULARY)).setup().get();
        idle();
        return activity;
    }

    private static void idle() {
        Shadows.shadowOf(Looper.getMainLooper()).idle();
    }

    private static <V extends View> List<V> find(View root, Class<V> type) {
        List<V> found = new ArrayList<>();
        if (type.isInstance(root)) {
            found.add(type.cast(root));
        }
        if (root instanceof ViewGroup group) {
            for (int i = 0; i < group.getChildCount(); i++) {
                found.addAll(find(group.getChildAt(i), type));
            }
        }
        return found;
    }

    private static String shownIn(View root) {
        StringBuilder text = new StringBuilder();
        for (TextView view : find(root, TextView.class)) {
            text.append(view.getText()).append('\n');
        }
        return text.toString();
    }

    @Test
    public void aTermIsAddedOnThePage() {
        RamblerEnhancementsActivity activity = openPage();
        assertTrue(shownIn(activity.getContentContainerForTesting()).contains("No terms yet."));
        activity.findRegisteredRowForTesting(RamblerGeminiVocabularyPage.KEY_ADD).performClick();
        idle();
        AlertDialog dialog = ShadowAlertDialog.getLatestAlertDialog();
        List<EditText> fields = find(dialog.getWindow().getDecorView(), EditText.class);
        dialog.getButton(AlertDialog.BUTTON_POSITIVE).performClick();
        idle();
        assertTrue("an empty term keeps the dialog open", dialog.isShowing());
        fields.get(0).setText("Orca");
        fields.get(1).setText("or car, orka");
        dialog.getButton(AlertDialog.BUTTON_POSITIVE).performClick();
        idle();
        assertFalse(dialog.isShowing());
        Term saved = RamblerGeminiVocabulary.read(context).get(0);
        assertEquals("Orca", saved.text);
        assertEquals(Arrays.asList("or car", "orka"), saved.soundsLike);
        assertTrue(shownIn(activity.getContentContainerForTesting())
                .contains("1 of 1000 terms, 1 in use."));
    }

    @Test
    public void theListIsSearchedAndTermsAreSwitchedOff() {
        RamblerGeminiVocabulary.write(context,
                Arrays.asList(term("Orca", "or car"), term("Zed"), term("Zeta")));
        RamblerEnhancementsActivity activity = openPage();
        activity.findRegisteredRowForTesting(RamblerGeminiVocabularyPage.KEY_TERMS).performClick();
        idle();
        View window = ShadowAlertDialog.getLatestAlertDialog().getWindow().getDecorView();
        assertEquals(3, find(window, RamblerUiKit.PillSwitchView.class).size());
        EditText search = find(window, EditText.class).get(0);
        search.setText("nothing");
        assertTrue(shownIn(window).contains("No term matches the search."));
        search.setText("OR CAR");
        List<RamblerUiKit.PillSwitchView> switches =
                find(window, RamblerUiKit.PillSwitchView.class);
        assertEquals(1, switches.size());
        switches.get(0).performClick();
        idle();
        assertEquals(Arrays.asList("Zed", "Zeta"), texts(RamblerGeminiVocabulary.enabled(
                RamblerGeminiVocabulary.read(context))));
        assertTrue(shownIn(activity.getContentContainerForTesting())
                .contains("3 of 1000 terms, 2 in use."));
    }

    @Test
    public void theTranscriptPageShowsWhatChangedOnTheVocabularyPage() {
        ActivityController<RamblerEnhancementsActivity> transcript = Robolectric.buildActivity(
                RamblerEnhancementsActivity.class,
                new Intent(context, RamblerEnhancementsActivity.class).putExtra(
                        RamblerEnhancementsActivity.EXTRA_SECTION,
                        RamblerEnhancementsActivity.SECTION_GEMINI_TRANSCRIPT)).setup();
        idle();
        RamblerEnhancementsActivity page = transcript.get();
        String before = shownIn(page.getContentContainerForTesting());
        assertTrue(before, before.contains("No terms yet."));
        assertTrue(before, before.contains("Detect automatically."));

        page.findRegisteredRowForTesting(RamblerGeminiTranscriptPage.KEY_VOCABULARY).performClick();
        assertEquals(RamblerEnhancementsActivity.SECTION_GEMINI_VOCABULARY,
                Shadows.shadowOf(page).getNextStartedActivity()
                        .getStringExtra(RamblerEnhancementsActivity.EXTRA_SECTION));
        transcript.pause().stop();
        RamblerGeminiVocabulary.write(context, Collections.singletonList(term("Orca", "or car")));
        RamblerGeminiTranscriptSettings.writeLanguage(context, "vi-VN");
        transcript.restart().start().resume();
        idle();

        String after = shownIn(page.getContentContainerForTesting());
        assertTrue(after, after.contains("1 of 1000 terms, 1 in use."));
        assertFalse(after, after.contains("No terms yet."));
        assertTrue(after, after.contains(RamblerGeminiLanguages.label(context, "vi-VN")));
        assertFalse(after, after.contains("Detect automatically."));
    }

    @Test
    public void theDefaultLanguageIsChosenOnThePage() {
        RamblerEnhancementsActivity activity = openPage();
        assertTrue(shownIn(activity.getContentContainerForTesting())
                .contains("Detect automatically."));
        activity.findRegisteredRowForTesting(
                RamblerGeminiVocabularyPage.KEY_LANGUAGE).performClick();
        idle();
        Shadows.shadowOf(ShadowAlertDialog.getLatestAlertDialog()).clickOnItem(
                RamblerGeminiLanguages.choices().indexOf("vi-VN"));
        idle();
        assertEquals("vi-VN", RamblerGeminiTranscriptSettings.readLanguage(context));
        assertTrue(shownIn(activity.getContentContainerForTesting())
                .contains("Ti\u1ebfng Vi\u1ec7t."));
    }

    @Test
    public void theDebugReportNeverShowsTerms() {
        RamblerGeminiVocabulary.write(context,
                Collections.singletonList(term("Secretproject", "sea credit")));
        String report = RamblerDebugReport.build(context);
        assertTrue(report.contains("gemini vocabulary terms"));
        assertFalse(report.contains("Secretproject"));
        assertFalse(report.contains("sea credit"));
    }
}

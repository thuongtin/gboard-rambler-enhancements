package dev.abotmaker.ramblerenhancements;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

import android.content.Context;
import android.content.Intent;
import android.os.Looper;
import android.text.InputType;
import android.view.inputmethod.EditorInfo;

import dev.abotmaker.ramblerenhancements.RamblerGeminiTranscript.Problem;
import dev.abotmaker.ramblerenhancements.RamblerWritingToolsByokClient.CallResult;
import dev.abotmaker.ramblerenhancements.RamblerWritingToolsByokClient.HttpResponse;

import org.json.JSONArray;
import org.json.JSONObject;
import org.junit.After;
import org.junit.Before;
import org.junit.Test;
import org.junit.runner.RunWith;
import org.robolectric.Robolectric;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.RuntimeEnvironment;
import org.robolectric.Shadows;
import org.robolectric.annotation.Config;

import java.net.SocketTimeoutException;
import java.net.UnknownHostException;
import java.time.Duration;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.Deque;
import java.util.List;
import java.util.Random;

@RunWith(RobolectricTestRunner.class)
@Config(sdk = 34, qualifiers = "en-rUS")
public class RamblerGeminiTranscriptTest {
    private static final String KEY = "sample-key";

    private final Deque<Runnable> work = new ArrayDeque<>();
    private final List<String> usedKeys = new ArrayList<>();
    private final List<String> sent = new ArrayList<>();
    private final Overlay overlay = new Overlay();
    private boolean productivity;
    private boolean livePreview;
    private boolean cursorEditing;
    private Context context;
    private EditorInfo editor;
    private Mic mic;
    private Field pcn;
    private Keyboard keyboard;

    /** The text field, with the method names RamblerDynamicConfig has before patching. */
    public static final class Field {
        private final EditorInfo info;
        String before = "";
        String selected = "";
        String after = "";
        boolean unreadable;
        boolean hidesSelection;

        Field(EditorInfo info) {
            this.info = info;
        }

        public EditorInfo k() {
            return info;
        }

        public Object m(int before, int after, int flags) {
            if (unreadable) {
                return null;
            }
            return hidesSelection
                    ? new Sides(this.before)
                    : new Around(this.before, selected, this.after);
        }
    }

    /** Keeps the whole text, with the positions of the cursor or selection. */
    public static final class Around {
        private final CharSequence text;
        private final int start;
        private final int end;

        Around(String before, String selected, String after) {
            text = before + selected + after;
            start = before.length();
            end = start + selected.length();
        }

        public CharSequence o() {
            return text.subSequence(0, start);
        }

        public CharSequence n() {
            return text.subSequence(end, text.length());
        }
    }

    /** Tells what is around the cursor, but not whether anything is selected. */
    public static final class Sides {
        private final char[] before;

        Sides(String before) {
            this.before = before.toCharArray();
        }

        public CharSequence o() {
            return new String(before);
        }

        public CharSequence n() {
            return "";
        }
    }

    private static final class Mic implements RamblerLivePreviewRuntime.S3Host {
        private final Context context;
        RamblerLivePreviewRuntime.StreamCallback google;

        Mic(Context context) {
            this.context = context;
        }

        @Override public Context ramblerLivePreviewS3Context() { return context; }
        @Override public boolean ramblerLivePreviewIsJetson() { return true; }
        @Override public Object ramblerLivePreviewOpenStream(
                int channels, Object kpp, RamblerLivePreviewRuntime.StreamCallback callback) {
            google = callback;
            return new Object();
        }
        @Override public void ramblerLivePreviewSendAudio(Object stream, Object packet) { }
        @Override public void ramblerLivePreviewFinishStream(Object stream) { }
        @Override public void ramblerLivePreviewMutateHeader(Object mutator, Object builder) { }
        @Override public String ramblerLivePreviewExtractText(Object spans) { return null; }
    }

    private static final class Overlay implements RamblerLivePreviewRuntime.OverlaySink {
        String shown = "";
        int hides;
        int processing;

        @Override public void markPaused() { }
        @Override public void showListening() { }
        @Override public void update(String committed, String partial) {
            shown = committed + "|" + partial;
        }
        @Override public void markProcessing() { processing++; }
        @Override public void hide() { hides++; }
    }

    /** Inserts a result the way Gboard does. */
    private final class Keyboard implements RamblerRotationRuntime.Host {
        String inserted;
        int insertions;

        @Override public Enum<?> ramblerRotationUiState() { return null; }
        @Override public boolean ramblerRotationStop() { return true; }
        @Override public void ramblerRotationFinish(boolean delayed) { }
        @Override public String ramblerRotationText(Object result) { return result.toString(); }
        @Override public void ramblerRotationDeliver(Object result, Object mode, String extra) {
            inserted = RamblerTextPipeline.processCommitText(pcn, result.toString());
            insertions++;
        }
    }

    @Before
    public void setUp() {
        productivity = RamblerDynamicConfig.FEATURE_PRODUCTIVITY_TOOLS;
        livePreview = RamblerDynamicConfig.FEATURE_LIVE_PREVIEW;
        cursorEditing = RamblerDynamicConfig.FEATURE_CURSOR_EDITING;
        RamblerDynamicConfig.FEATURE_PRODUCTIVITY_TOOLS = true;
        RamblerDynamicConfig.FEATURE_LIVE_PREVIEW = true;
        context = RuntimeEnvironment.getApplication();
        // Otherwise it keeps the application of an earlier test.
        RamblerFlagRuntime.clearForTesting();
        RamblerLivePreviewRuntime.resetForTesting();
        RamblerPauseResumeRuntime.resetForTesting();
        RamblerTextPipeline.clearForTesting();
        RamblerLivePreviewRuntime.setOverlaySinkForTesting(overlay);
        RamblerGeminiTranscript.resetForTesting(work::add);
        editor = new EditorInfo();
        editor.packageName = "example.editor";
        editor.inputType = InputType.TYPE_CLASS_TEXT;
        RamblerTextPipeline.rememberActiveEditorInfo(editor);
        pcn = new Field(editor);
        mic = new Mic(context);
        keyboard = new Keyboard();
        RamblerWritingToolsByokClient.writeProviderApiKeys(context,
                Collections.singletonMap(RamblerWritingToolsByokClient.PRESET_ID_GEMINI, KEY));
        RamblerGeminiTranscriptSettings.writeForDictation(context, true);
        answer(200, transcript("Meet Nguyen at the harbour."));
    }

    @After
    public void tearDown() {
        RamblerDynamicConfig.FEATURE_PRODUCTIVITY_TOOLS = productivity;
        RamblerDynamicConfig.FEATURE_LIVE_PREVIEW = livePreview;
        RamblerDynamicConfig.FEATURE_CURSOR_EDITING = cursorEditing;
        RamblerGeminiTranscript.resetForTesting(null);
        RamblerGeminiTranscribeClient.setTransportForTesting(null);
        RamblerPauseResumeRuntime.resetForTesting();
        RamblerLivePreviewRuntime.resetForTesting();
        RamblerTextPipeline.clearForTesting();
        RamblerFlagRuntime.clearForTesting();
        RamblerEnhancementsSettings.preferencesOrNull(context).edit().clear().commit();
    }

    private static String transcript(String words) {
        return "{\"candidates\":[{\"content\":{\"parts\":[{\"text\":\"" + words + "\"}]}}]}";
    }

    private void answer(int status, String body) {
        RamblerGeminiTranscribeClient.setTransportForTesting((url, key, request, timeout) -> {
            usedKeys.add(key);
            sent.add(url + " " + (request == null ? "" : new String(request, "UTF-8")));
            return new HttpResponse(status, body);
        });
    }

    private void startTalking() {
        RamblerLivePreviewRuntime.onS3RememberKpp(mic, new Object());
        RamblerLivePreviewRuntime.onS3AudioStreamStart(mic, 1);
        RamblerGeminiTranscript.onDictationStarted();
        RamblerLivePreviewRuntime.onExtensionSessionStart();
        say(OggSamples.headers());
    }

    private void say(byte[] sound) {
        RamblerLivePreviewRuntime.onS3AudioPacket(mic, OggSamples.audioPacket(sound));
    }

    private void dictate() {
        startTalking();
        say(OggSamples.sound(new Random(1), 48_000));
        RamblerLivePreviewRuntime.onS3AudioStreamEnd(mic);
    }

    /** Gboard's result arrives. It goes straight in unless it is held. */
    private boolean googleHeard(String words) {
        boolean held = RamblerRotationRuntime.onVoiceText(keyboard, words, null, "");
        if (!held) {
            keyboard.ramblerRotationDeliver(words, null, "");
        }
        return held;
    }

    private void geminiAnswers() {
        while (!work.isEmpty()) {
            work.poll().run();
        }
        idle();
    }

    private static void idle() {
        Shadows.shadowOf(Looper.getMainLooper()).idle();
    }

    private static void pass(long millis) {
        Shadows.shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(millis));
    }

    // ---- Voice typing ----

    @Test
    public void offByDefault() {
        RamblerEnhancementsSettings.preferencesOrNull(context).edit().clear().commit();
        dictate();
        assertTrue(work.isEmpty());
        assertFalse(googleHeard("Meet when at the harbor."));
        assertEquals("Meet when at the harbor.", keyboard.inserted);
        assertEquals("", RamblerGeminiTranscriptSettings.readOutcomeCode(context));
    }

    @Test
    public void waitsForGeminiAndInsertsItsWordsOnce() {
        dictate();
        assertTrue(googleHeard("Meet when at the harbor."));
        assertEquals(0, keyboard.insertions);
        geminiAnswers();
        assertEquals("Meet Nguyen at the harbour.", keyboard.inserted);
        pass(20_000);
        assertEquals(1, keyboard.insertions);
        assertTrue(RamblerGeminiTranscriptSettings.readOutcomeCode(context).startsWith("OK:"));
    }

    @Test
    public void theVocabularyAndLanguageGoAlongAndMisheardTermsAreCorrected() throws Exception {
        RamblerGeminiVocabulary.write(context, Arrays.asList(
                new RamblerGeminiVocabulary.Term(
                        "Orca", Collections.singletonList("or car"), true),
                new RamblerGeminiVocabulary.Term(
                        "Unused", Collections.singletonList("harbour"), false)));
        RamblerGeminiTranscriptSettings.writeLanguage(context, "vi-VN");
        answer(200, transcript("Meet or car at the harbour."));
        dictate();
        googleHeard("Meet when at the harbor.");
        geminiAnswers();
        assertEquals("Meet Orca at the harbour.", keyboard.inserted);
        JSONObject options = new JSONObject(sent.get(0).split(" ", 2)[1])
                .getJSONObject("generationConfig").getJSONObject("audioTranscriptionConfig");
        assertEquals("[\"Orca\"]", options.getJSONArray("customVocabulary").toString());
        assertEquals("[\"vi-VN\"]", options.getJSONArray("languageCodes").toString());
    }

    @Test
    public void nothingIsHeldWhenGeminiWasFaster() {
        dictate();
        geminiAnswers();
        assertFalse(googleHeard("Meet when at the harbor."));
        assertEquals("Meet Nguyen at the harbour.", keyboard.inserted);
    }

    @Test
    public void lateAnswerIsNotInserted() {
        dictate();
        assertTrue(googleHeard("Meet when at the harbor."));
        pass(5_900);
        assertEquals(0, keyboard.insertions);
        pass(200);
        assertEquals("Meet when at the harbor.", keyboard.inserted);
        geminiAnswers();
        assertEquals(1, keyboard.insertions);
        assertEquals("LATE", RamblerGeminiTranscriptSettings.readOutcomeCode(context));
    }

    @Test
    public void googleStepsInWhenGeminiFails() {
        answer(500, "{}");
        dictate();
        googleHeard("Meet when at the harbor.");
        geminiAnswers();
        assertEquals("Meet when at the harbor.", keyboard.inserted);
        assertEquals("SERVER", RamblerGeminiTranscriptSettings.readOutcomeCode(context));
    }

    @Test
    public void withoutFallbackNothingIsInsertedAndGooglesWordsAreInTheHistory() {
        RamblerGeminiTranscriptSettings.writeFallback(context, false);
        RamblerEnhancementsSettings.writeHistoryEnabled(context, true);
        answer(500, "{}");
        dictate();
        googleHeard("Meet when at the harbor.");
        geminiAnswers();
        assertEquals("", keyboard.inserted);
        assertTrue(RamblerEnhancementsSettings.preferencesOrNull(context)
                .getString(RamblerTextPipeline.PREF_KEY_HISTORY_JSON, "")
                .contains("Meet when at the harbor."));
    }

    @Test
    public void withoutFallbackAnUnreadableFieldKeepsRamblersResult() {
        RamblerGeminiTranscriptSettings.writeFallback(context, false);
        pcn.unreadable = true;
        answer(500, "{}");
        dictate();
        googleHeard("Dear Sam, meet at the harbor.");
        geminiAnswers();
        assertEquals("Dear Sam, meet at the harbor.", keyboard.inserted);
        assertEquals("SERVER", RamblerGeminiTranscriptSettings.readOutcomeCode(context));
    }

    @Test
    public void anUnreadableFieldKeepsItsTextUnlessOnlyNewWordsAreAdded() {
        pcn.unreadable = true;
        answer(200, transcript("We should meet at the harbour tomorrow morning."));
        assertStaysAsRamblerMadeIt(
                "Existing note. We should meet at the harbor tomorrow morning.");

        RamblerDynamicConfig.FEATURE_CURSOR_EDITING = true;
        RamblerFlagRuntime.setAppendOnlyOverrideForTesting(true);
        dictate();
        googleHeard("We should meet at the harbor tomorrow morning.");
        geminiAnswers();
        assertEquals("We should meet at the harbour tomorrow morning.", keyboard.inserted);
    }

    @Test
    public void missingKeyAndUnreadableSoundAreNamed() {
        RamblerEnhancementsSettings.preferencesOrNull(context).edit().clear().commit();
        RamblerGeminiTranscriptSettings.writeForDictation(context, true);
        dictate();
        googleHeard("Hello there");
        geminiAnswers();
        assertEquals("Hello there", keyboard.inserted);
        assertEquals("NO_KEY", RamblerGeminiTranscriptSettings.readOutcomeCode(context));
        assertTrue(sent.isEmpty());

        RamblerLivePreviewRuntime.onS3RememberKpp(mic, new Object());
        RamblerLivePreviewRuntime.onS3AudioPacket(mic, new Object());
        RamblerLivePreviewRuntime.onS3AudioStreamEnd(mic);
        assertFalse(googleHeard("Hello again"));
        assertEquals("Hello again", keyboard.inserted);
        assertEquals("NO_AUDIO", RamblerGeminiTranscriptSettings.readOutcomeCode(context));
    }

    @Test
    public void anEditOfTheFieldStaysAsRamblerMadeIt() {
        pcn.before = "Dear Sam, see you on Monday";
        answer(200, transcript("Change Monday to Tuesday"));
        dictate();
        googleHeard("Dear Sam, see you on Tuesday");
        geminiAnswers();
        assertEquals("Dear Sam, see you on Tuesday", keyboard.inserted);
        assertEquals("NOT_DICTATION", RamblerGeminiTranscriptSettings.readOutcomeCode(context));
    }

    private void assertStaysAsRamblerMadeIt(String result) {
        dictate();
        googleHeard(result);
        geminiAnswers();
        assertEquals(result, keyboard.inserted);
        assertEquals("NOT_DICTATION", RamblerGeminiTranscriptSettings.readOutcomeCode(context));
    }

    @Test
    public void aCommandForAllSelectedTextIsNotInserted() {
        pcn.selected = "Dear Sir or Madam, I would like to enquire about my order.";
        answer(200, transcript("Make it more casual"));
        assertStaysAsRamblerMadeIt("Hey, just checking on my order!");
    }

    @Test
    public void aCommandThatRepeatsTheSelectedTextIsNotInserted() {
        pcn.selected = "See you on Tuesday at the office";
        answer(200, transcript("Make it see you on Tuesday at the office at nine"));
        assertStaysAsRamblerMadeIt("See you on Tuesday at the office at nine");
    }

    @Test
    public void anUnknownSelectionIsNotTakenForAnEmptyField() {
        pcn.hidesSelection = true;
        answer(200, transcript("Make it more casual"));
        assertStaysAsRamblerMadeIt("Hey, just checking on my order!");
    }

    @Test
    public void newWordsOverASelectionAreGeminis() {
        pcn.selected = "Lorem ipsum";
        dictate();
        googleHeard("Meet when at the harbor.");
        geminiAnswers();
        assertEquals("Meet Nguyen at the harbour.", keyboard.inserted);
    }

    @Test
    public void textAroundASelectionStaysInTheField() {
        pcn.before = "Dear Sam, ";
        pcn.selected = "I wanted to ask whether we could move our lunch to some other day.";
        pcn.after = " Regards, Alex.";
        dictate();
        googleHeard("Dear Sam, Meet when at the harbor. Regards, Alex.");
        geminiAnswers();
        assertEquals("Dear Sam, Meet Nguyen at the harbour. Regards, Alex.", keyboard.inserted);
    }

    @Test
    public void cancellingDropsTheRecording() {
        dictate();
        assertTrue(googleHeard("Never mind"));
        RamblerGeminiTranscript.onDictationAborted();
        geminiAnswers();
        pass(20_000);
        assertEquals(0, keyboard.insertions);
    }

    @Test
    public void aNewDictationDoesNotLoseTheHeldOne() {
        dictate();
        assertTrue(googleHeard("First words"));
        startTalking();
        idle();
        assertEquals("First words", keyboard.inserted);
        say(OggSamples.sound(new Random(2), 48_000));
        RamblerLivePreviewRuntime.onS3AudioStreamEnd(mic);
        answer(200, transcript("Second words, better"));
        assertTrue(googleHeard("Second birds better"));
        geminiAnswers();
        assertEquals("Second words, better", keyboard.inserted);
        assertEquals(2, keyboard.insertions);
    }

    @Test
    public void leavingTheFieldInsertsWhatIsThere() {
        dictate();
        assertTrue(googleHeard("Meet when at the harbor."));
        RamblerLearnedFixesTracker.onExtensionDeactivate();
        assertEquals("Meet when at the harbor.", keyboard.inserted);
    }

    @Test
    public void passwordAndPrivateFieldsAreNeverRecorded() {
        editor.inputType = InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_VARIATION_PASSWORD;
        dictate();
        editor.inputType = InputType.TYPE_CLASS_TEXT;
        editor.imeOptions = EditorInfo.IME_FLAG_NO_PERSONALIZED_LEARNING;
        dictate();
        assertTrue(work.isEmpty());
    }

    /** Whatever order things happen in, each result is inserted exactly once. */
    @Test
    public void everyOrderInsertsOnce() {
        for (int seed = 0; seed < 300; seed++) {
            Random random = new Random(seed);
            boolean works = random.nextBoolean();
            answer(works ? 200 : 503, works ? transcript("one two three four") : "{}");
            keyboard.insertions = 0;
            keyboard.inserted = null;
            dictate();
            List<Runnable> steps = new ArrayList<>(Arrays.asList(
                    () -> googleHeard("one too three for"),
                    this::geminiAnswers,
                    () -> pass(random.nextInt(9_000)),
                    () -> RamblerLivePreviewRuntime.onS3SessionClose(mic)));
            Collections.shuffle(steps, random);
            for (Runnable step : steps) {
                step.run();
            }
            pass(20_000);
            assertEquals("seed " + seed, 1, keyboard.insertions);
            assertTrue("seed " + seed, works
                    ? Arrays.asList("one two three four", "one too three for")
                            .contains(keyboard.inserted)
                    : "one too three for".equals(keyboard.inserted));
        }
    }

    private static EditorInfo field(int inputType, int imeOptions) {
        EditorInfo info = new EditorInfo();
        info.packageName = "example.other";
        info.inputType = inputType;
        info.imeOptions = imeOptions;
        return info;
    }

    private void talkAndPause(String googleWords, int seed) {
        startTalking();
        RamblerPauseResumeRuntime.onListeningStarted();
        say(OggSamples.sound(new Random(seed), 48_000));
        assertTrue(RamblerPauseResumeRuntime.pauseFromHost(context, keyboard));
        RamblerLivePreviewRuntime.onS3AudioStreamEnd(mic);
        assertTrue(RamblerPauseResumeRuntime.onVoiceText(keyboard, googleWords, null, ""));
        geminiAnswers();
    }

    private void goTo(EditorInfo info) {
        RamblerTextPipeline.onExtensionActivate(new Object(), info);
        pcn = new Field(info);
    }

    private void resumeAndTalk(int seed) {
        resumeWith(OggSamples.sound(new Random(seed), 48_000));
    }

    private void resumeWith(byte[] sound) {
        assertTrue(RamblerPauseResumeRuntime.prepareResumeForExternalTrigger());
        startTalking();
        RamblerPauseResumeRuntime.onListeningStarted();
        say(sound);
        RamblerLivePreviewRuntime.onS3AudioStreamEnd(mic);
        geminiAnswers();
    }

    @Test
    public void aPausedDictationIsNotRecordedInAPrivateField() {
        EditorInfo[] fields = {
                field(InputType.TYPE_CLASS_TEXT, EditorInfo.IME_FLAG_NO_PERSONALIZED_LEARNING),
                field(InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_VARIATION_PASSWORD, 0),
                null};
        for (boolean fallback : new boolean[] {true, false}) {
            RamblerGeminiTranscriptSettings.writeFallback(context, fallback);
            for (EditorInfo privateField : fields) {
                goTo(editor);
                talkAndPause("Meet when", 1);
                int requests = sent.size();
                goTo(privateField);
                resumeAndTalk(2);
                assertEquals("no sound from the private field", requests, sent.size());
                assertTrue(work.isEmpty());
                assertFalse(googleHeard("at the harbor."));
                assertEquals("Google's words for both parts",
                        "Meet when at the harbor.", keyboard.inserted);
                RamblerPauseResumeRuntime.resetForTesting();
            }
        }
    }

    @Test
    public void afterAPrivatePartTheWholeDictationIsGoogles() {
        talkAndPause("Meet when", 1);
        goTo(field(InputType.TYPE_CLASS_TEXT, EditorInfo.IME_FLAG_NO_PERSONALIZED_LEARNING));
        assertTrue(RamblerPauseResumeRuntime.prepareResumeForExternalTrigger());
        int requests = sent.size();
        talkAndPause("at the", 2);
        goTo(editor);
        resumeAndTalk(3);
        assertEquals(requests, sent.size());
        assertFalse(googleHeard("harbor."));
        assertEquals("Meet when at the harbor.", keyboard.inserted);

        RamblerPauseResumeRuntime.resetForTesting();
        dictate();
        geminiAnswers();
        googleHeard("Meet when at the harbor.");
        assertEquals("the next dictation is Gemini's again",
                "Meet Nguyen at the harbour.", keyboard.inserted);
    }

    @Test
    public void aPausedDictationGoesOnInAnotherOrdinaryField() {
        answer(200, transcript("Meet Nguyen"));
        talkAndPause("Meet when", 1);
        goTo(field(InputType.TYPE_CLASS_TEXT, EditorInfo.IME_ACTION_SEND));
        answer(200, transcript("at the harbour."));
        resumeAndTalk(2);
        assertEquals(2, sent.size());
        assertFalse(googleHeard("at the harbor."));
        assertEquals("Meet Nguyen at the harbour.", keyboard.inserted);
    }

    private static final String[] NO_WORDS = {
            "{\"promptFeedback\":{\"blockReason\":\"SAFETY\"}}",
            "{\"candidates\":[{\"finishReason\":\"PROHIBITED_CONTENT\"}]}",
            "{\"candidates\":[{\"finishReason\":\"STOP\"}]}",
            "{\"candidates\":[]}"};

    @Test
    public void aPartGeminiDidNotWriteDownIsNotLeftOut() {
        for (boolean fallback : new boolean[] {true, false}) {
            RamblerGeminiTranscriptSettings.writeFallback(context, fallback);
            for (int i = 0; i < NO_WORDS.length; i++) {
                for (boolean first : new boolean[] {true, false}) {
                    answer(200, first ? NO_WORDS[i] : transcript("Meet Nguyen"));
                    talkAndPause("Meet when", 1);
                    answer(200, first ? transcript("at the harbour.") : NO_WORDS[i]);
                    resumeAndTalk(2);
                    assertFalse(googleHeard("at the harbor."));
                    String name = "answer " + i + " first " + first + " fallback " + fallback;
                    assertEquals(name, fallback ? "Meet when at the harbor." : "",
                            keyboard.inserted);
                    assertEquals(name, i < 2 ? "REFUSED" : "EMPTY",
                            RamblerGeminiTranscriptSettings.readOutcomeCode(context));
                    RamblerPauseResumeRuntime.resetForTesting();
                }
            }
        }
    }

    private static String ended(String words, String reason) {
        return "{\"candidates\":[{\"content\":{\"parts\":[{\"text\":\"" + words
                + "\"}]},\"finishReason\":\"" + reason + "\"}]}";
    }

    @Test
    public void anUnfinishedTranscriptNeverReplacesGooglesWords() {
        RamblerDynamicConfig.FEATURE_CURSOR_EDITING = true;
        RamblerEnhancementsSettings.writeHistoryEnabled(context, true);
        String google = "Meet when at the harbor.";
        String blocked = "{\"promptFeedback\":{\"blockReason\":\"SAFETY\"},"
                + transcript("Meet Nguyen").substring(1);
        for (boolean appendOnly : new boolean[] {false, true}) {
            RamblerFlagRuntime.setAppendOnlyOverrideForTesting(appendOnly);
            for (boolean fallback : new boolean[] {true, false}) {
                RamblerGeminiTranscriptSettings.writeFallback(context, fallback);
                for (String body : new String[] {
                        ended("Meet Nguyen", "MAX_TOKENS"), ended("Meet Nguyen", "SAFETY"),
                        ended("Meet Nguyen", "OTHER"), blocked}) {
                    String name = body + " append only " + appendOnly + " fallback " + fallback;
                    RamblerEnhancementsSettings.preferencesOrNull(context).edit()
                            .remove(RamblerTextPipeline.PREF_KEY_HISTORY_JSON).commit();
                    answer(200, body);
                    dictate();
                    googleHeard(google);
                    geminiAnswers();
                    assertEquals(name, fallback ? google : "", keyboard.inserted);
                    assertEquals(name, "INCOMPLETE",
                            RamblerGeminiTranscriptSettings.readOutcomeCode(context));
                    if (!fallback) {
                        assertTrue(name, RamblerEnhancementsSettings.preferencesOrNull(context)
                                .getString(RamblerTextPipeline.PREF_KEY_HISTORY_JSON, "")
                                .contains(google));
                    }
                }
                answer(200, ended("Meet Nguyen at the harbour.", "STOP"));
                dictate();
                googleHeard(google);
                geminiAnswers();
                assertEquals("Meet Nguyen at the harbour.", keyboard.inserted);
                assertTrue(RamblerGeminiTranscriptSettings.readOutcomeCode(context)
                        .startsWith("OK:"));
            }
        }
    }

    @Test
    public void anUnfinishedPartOfAPausedDictationIsNotUsed() {
        for (boolean fallback : new boolean[] {true, false}) {
            RamblerGeminiTranscriptSettings.writeFallback(context, fallback);
            for (boolean first : new boolean[] {true, false}) {
                answer(200, ended("Meet", first ? "MAX_TOKENS" : "STOP"));
                talkAndPause("Meet when", 1);
                answer(200, ended("at the", first ? "STOP" : "MAX_TOKENS"));
                resumeAndTalk(2);
                assertFalse(googleHeard("at the harbor."));
                assertEquals("first " + first + " fallback " + fallback,
                        fallback ? "Meet when at the harbor." : "", keyboard.inserted);
                RamblerPauseResumeRuntime.resetForTesting();
            }
        }
    }

    @Test
    public void aSilentPartIsLeftOut() {
        for (boolean fallback : new boolean[] {true, false}) {
            RamblerGeminiTranscriptSettings.writeFallback(context, fallback);
            answer(200, transcript("Meet Nguyen."));
            talkAndPause("Meet when.", 1);
            answer(200, "{\"candidates\":[{\"finishReason\":\"STOP\"}]}");
            resumeWith(OggSamples.silence(48_000));
            assertFalse(googleHeard(" "));
            assertEquals("Meet Nguyen.", keyboard.inserted);
            RamblerPauseResumeRuntime.resetForTesting();
        }
    }

    @Test
    public void aRefusalIsNeverTakenForSilence() {
        answer(200, transcript("Meet Nguyen"));
        talkAndPause("Meet when", 1);
        answer(200, NO_WORDS[0]);
        resumeWith(OggSamples.silence(48_000));
        assertFalse(googleHeard("at the harbor."));
        assertEquals("Meet when at the harbor.", keyboard.inserted);
    }

    @Test
    public void partsAreJoinedTheWayPausedDictationsAre() {
        String[][] cases = {
                {"I wanted to ask you about.", "The meeting tomorrow.",
                        "I wanted to ask you about the meeting tomorrow."},
                {"First sentence.", "Second sentence.", "First sentence. Second sentence."},
                {"I think that.", "I'm ready.", "I think that I'm ready."},
                {"Please check the.", "API response.", "Please check the API response."},
                {"Wait...", "Done.", "Wait... Done."},
                {"Meet Dr.", "Smith.", "Meet Dr. Smith."}};
        for (String[] parts : cases) {
            answer(200, transcript(parts[0]));
            talkAndPause("First birds", 1);
            answer(200, transcript(parts[1]));
            resumeAndTalk(2);
            assertFalse(googleHeard("second birds"));
            assertEquals(parts[2], keyboard.inserted);
            RamblerPauseResumeRuntime.resetForTesting();
        }
    }

    @Test
    public void joinedPartsKeepTheTextAroundThem() {
        answer(200, transcript("I wanted to ask you about."));
        talkAndPause("Dear Sam, I wanted to ask you about.", 1);
        answer(200, transcript("The meeting tomorrow."));
        pcn.before = "Dear Sam, ";
        resumeAndTalk(2);
        assertFalse(googleHeard("Dear Sam, The meeting tomorrow."));
        assertEquals("Dear Sam, I wanted to ask you about the meeting tomorrow.",
                keyboard.inserted);
    }

    @Test
    public void thePreviewIsGooglesAgainInAPrivateField() {
        RamblerLivePreviewRuntime.setEnabledOverrideForTesting(Boolean.TRUE);
        RamblerGeminiTranscriptSettings.writeForPreview(context, true);
        RamblerGeminiTranscriptSettings.writeFallback(context, false);
        startTalking();
        RamblerPauseResumeRuntime.onListeningStarted();
        say(OggSamples.sound(new Random(1), 48_000));
        mic.google.onPartial("meet when");
        assertTrue(RamblerPauseResumeRuntime.pauseFromHost(context, keyboard));
        RamblerLivePreviewRuntime.onListeningStopped();
        RamblerLivePreviewRuntime.onS3AudioStreamEnd(mic);
        assertTrue(RamblerPauseResumeRuntime.onVoiceText(keyboard, "Meet when", null, ""));
        geminiAnswers();
        int requests = sent.size();

        goTo(field(InputType.TYPE_CLASS_TEXT, EditorInfo.IME_FLAG_NO_PERSONALIZED_LEARNING));
        assertTrue(RamblerPauseResumeRuntime.prepareResumeForExternalTrigger());
        startTalking();
        RamblerPauseResumeRuntime.onListeningStarted();
        Random random = new Random(2);
        say(OggSamples.sound(random, 48_000));
        pass(2_600);
        say(OggSamples.sound(random, 96_000));
        geminiAnswers();
        assertEquals(requests, sent.size());
        mic.google.onPartial("at the harbor");
        idle();
        assertTrue(overlay.shown, overlay.shown.contains("at the harbor"));
    }

    @Test
    public void bothPartsOfAPausedDictationAreUsed() {
        startTalking();
        RamblerPauseResumeRuntime.onListeningStarted();
        say(OggSamples.sound(new Random(1), 48_000));
        assertTrue(RamblerPauseResumeRuntime.pauseFromHost(context, keyboard));
        RamblerLivePreviewRuntime.onS3AudioStreamEnd(mic);
        assertTrue(RamblerPauseResumeRuntime.onVoiceText(keyboard, "Meet when", null, ""));
        answer(200, transcript("Meet Nguyen"));
        geminiAnswers();
        assertEquals("nothing goes in while paused", 0, keyboard.insertions);

        assertTrue(RamblerPauseResumeRuntime.prepareResumeForExternalTrigger());
        startTalking();
        RamblerPauseResumeRuntime.onListeningStarted();
        say(OggSamples.sound(new Random(2), 48_000));
        RamblerLivePreviewRuntime.onS3AudioStreamEnd(mic);
        answer(200, transcript("at the harbour."));
        geminiAnswers();
        RamblerGeminiTranscript.Outcome outcome = RamblerGeminiTranscript.applyFinal(
                context, pcn, editor, "Meet when at the harbor.");
        assertEquals("Meet Nguyen at the harbour.", outcome.text);
    }

    // ---- Live preview ----

    @Test
    public void previewShowsGeminisWordsAndReturnsToGoogleWhenItFails() {
        RamblerLivePreviewRuntime.setEnabledOverrideForTesting(Boolean.TRUE);
        RamblerGeminiTranscriptSettings.writeForDictation(context, false);
        RamblerGeminiTranscriptSettings.writeForPreview(context, true);
        answer(200, transcript("Meet Nguyen"));
        startTalking();
        Random random = new Random(3);
        say(OggSamples.sound(random, 48_000));
        mic.google.onPartial("meet when");
        pass(2_600);
        say(OggSamples.sound(random, 96_000));
        geminiAnswers();
        assertEquals("|Meet Nguyen", overlay.shown);
        mic.google.onPartial("meet when at");
        idle();
        assertEquals("|Meet Nguyen", overlay.shown);

        answer(429, "{}");
        pass(2_600);
        say(OggSamples.sound(random, 144_000));
        geminiAnswers();
        assertEquals("|meet when at", overlay.shown);
        int requests = sent.size();
        pass(2_600);
        say(OggSamples.sound(random, 192_000));
        geminiAnswers();
        assertEquals("stops asking", requests, sent.size());

        RamblerLivePreviewRuntime.onS3AudioStreamEnd(mic);
        assertTrue("no request for the final text", work.isEmpty());
        assertFalse(googleHeard("Meet when at"));
    }

    @Test
    public void previewStaysUpUntilTheWordsAreInserted() {
        RamblerLivePreviewRuntime.setEnabledOverrideForTesting(Boolean.TRUE);
        startTalking();
        say(OggSamples.sound(new Random(1), 48_000));
        mic.google.onPartial("meet when");
        idle();
        RamblerLivePreviewRuntime.onS3AudioStreamEnd(mic);
        assertTrue(googleHeard("Meet when at the harbor."));
        RamblerLivePreviewRuntime.onFinalResultDelivered();
        idle();
        assertEquals(0, overlay.hides);
        assertTrue(overlay.processing > 0);
        geminiAnswers();
        assertEquals(1, overlay.hides);
    }

    // ---- Requests ----

    @Test
    public void requestCarriesTheSoundButNotTheKey() throws Exception {
        CallResult result = RamblerGeminiTranscribeClient.transcribe(
                Collections.singletonList(KEY), "gemini-transcribe-1",
                OggSamples.headers(), Arrays.asList("Nguyen", " ", null));
        assertTrue(result.success);
        String[] request = sent.get(0).split(" ", 2);
        assertTrue(request[0], request[0].startsWith("https://"));
        assertTrue(request[0], request[0].endsWith("/models/gemini-transcribe-1:generateContent"));
        assertFalse(sent.get(0).contains(KEY));
        JSONObject body = new JSONObject(request[1]);
        JSONObject sound = body.getJSONArray("contents").getJSONObject(0)
                .getJSONArray("parts").getJSONObject(0).getJSONObject("inlineData");
        assertEquals("audio/ogg", sound.getString("mimeType"));
        JSONArray words = body.getJSONObject("generationConfig")
                .getJSONObject("audioTranscriptionConfig").getJSONArray("customVocabulary");
        assertEquals("[\"Nguyen\"]", words.toString());
    }

    @Test
    public void nextKeyIsTriedOnlyWhenTheKeyIsTheProblem() {
        List<String> keys = Arrays.asList("one", "two");
        answer(429, "{}");
        assertFalse(RamblerGeminiTranscribeClient.testConnection(keys, "m").success);
        assertEquals(keys, usedKeys);
        usedKeys.clear();
        answer(500, "{}");
        assertFalse(RamblerGeminiTranscribeClient.testConnection(keys, "m").success);
        assertEquals(Collections.singletonList("one"), usedKeys);
    }

    @Test
    public void networkProblemsAreToldApart() {
        assertEquals(Problem.OFFLINE, problemOf(new UnknownHostException("x")));
        assertEquals(Problem.TIMEOUT, problemOf(new SocketTimeoutException("x")));
        answer(404, "{}");
        assertEquals(Problem.BAD_MODEL, Problem.of(RamblerGeminiTranscribeClient.testConnection(
                Collections.singletonList(KEY), "m")));
        answer(200, "{\"candidates\":[]}");
        assertEquals(Problem.EMPTY, Problem.of(RamblerGeminiTranscribeClient.transcribe(
                Collections.singletonList(KEY), "m", new byte[1], null)));
        for (Problem problem : Problem.values()) {
            assertFalse(problem.name(), problem.describe(context).isEmpty());
        }
    }

    private static Problem problemOf(Exception thrown) {
        RamblerGeminiTranscribeClient.setTransportForTesting((url, key, body, timeout) -> {
            throw thrown;
        });
        return Problem.of(RamblerGeminiTranscribeClient.testConnection(
                Collections.singletonList(KEY), "m"));
    }

    @Test
    public void readsBothShapesOfAnswerAndSkipsThoughts() throws Exception {
        assertEquals("one two", RamblerGeminiTranscribeClient.parseTranscript(
                "{\"candidates\":[{\"content\":{\"parts\":["
                        + "{\"text\":\"hidden\",\"thought\":true},{\"text\":\" one \"},"
                        + "{\"audioTranscription\":{\"text\":\"two\"}}]}}]}"));
    }

    @Test
    public void anOddModelNameNeverReachesTheAddress() {
        for (String odd : new String[]{"", null, "../files", "a b", "m?key=1", "m:x"}) {
            assertEquals("gemini-transcribe-1",
                    RamblerGeminiTranscriptSettings.normalizeModel(odd));
        }
        assertEquals("other-1", RamblerGeminiTranscriptSettings.normalizeModel("models/other-1"));
    }

    // ---- Settings ----

    @Test
    public void backupKeepsTheChoicesWithoutTheKey() throws Exception {
        RamblerGeminiTranscriptSettings.writeForPreview(context, true);
        RamblerGeminiTranscriptSettings.writeFallback(context, false);
        RamblerGeminiTranscriptSettings.writeWaitSeconds(context, 12);
        RamblerGeminiTranscriptSettings.writeModel(context, "other-1");
        RamblerGeminiTranscriptSettings.writeLanguage(context, "vi-VN");
        String backup = RamblerBackupManager.exportJson(context);
        assertFalse(backup.contains(KEY));

        assertTrue(RamblerDefaultSettings.restore(context));
        assertFalse(RamblerGeminiTranscriptSettings.readForDictation(context));
        assertFalse(RamblerGeminiTranscriptSettings.readForPreview(context));
        assertTrue(RamblerGeminiTranscriptSettings.readFallback(context));
        assertEquals(6, RamblerGeminiTranscriptSettings.readWaitSeconds(context));
        assertEquals("gemini-transcribe-1", RamblerGeminiTranscriptSettings.readModel(context));
        assertEquals("auto", RamblerGeminiTranscriptSettings.readLanguage(context));
        assertEquals("the key stays", Collections.singletonList(KEY),
                RamblerGeminiTranscribeClient.readKeys(context));

        assertTrue(RamblerBackupManager.importJson(context, backup).success);
        assertTrue(RamblerGeminiTranscriptSettings.readForDictation(context));
        assertTrue(RamblerGeminiTranscriptSettings.readForPreview(context));
        assertFalse(RamblerGeminiTranscriptSettings.readFallback(context));
        assertEquals(12, RamblerGeminiTranscriptSettings.readWaitSeconds(context));
        assertEquals("other-1", RamblerGeminiTranscriptSettings.readModel(context));
        assertEquals("vi-VN", RamblerGeminiTranscriptSettings.readLanguage(context));
    }

    @Test
    public void pageOpensWithAndWithoutAKeyAndNeverShowsIt() {
        assertTrue(pageText().contains("Gemini key saved"));
        assertFalse(pageText().contains(KEY));
        RamblerGeminiTranscriptSettings.writeProblem(context, Problem.LATE);
        assertTrue(pageText(), pageText().contains("Gemini took too long."));
        RamblerEnhancementsSettings.preferencesOrNull(context).edit().clear().commit();
        assertTrue(pageText().contains("Gemini key missing"));
        assertNull(RamblerGeminiTranscribeClient.readKeys(context).stream().findAny().orElse(null));
    }

    private String pageText() {
        RamblerEnhancementsActivity activity = Robolectric.buildActivity(
                RamblerEnhancementsActivity.class,
                new Intent(context, RamblerEnhancementsActivity.class).putExtra(
                        RamblerEnhancementsActivity.EXTRA_SECTION,
                        RamblerEnhancementsActivity.SECTION_GEMINI_TRANSCRIPT)).setup().get();
        idle();
        StringBuilder text = new StringBuilder();
        collect(activity.getContentContainerForTesting(), text);
        return text.toString();
    }

    private static void collect(android.view.View view, StringBuilder text) {
        if (view instanceof android.widget.TextView label) {
            text.append(label.getText()).append('\n');
        } else if (view instanceof android.view.ViewGroup group) {
            for (int i = 0; i < group.getChildCount(); i++) {
                collect(group.getChildAt(i), text);
            }
        }
    }
}

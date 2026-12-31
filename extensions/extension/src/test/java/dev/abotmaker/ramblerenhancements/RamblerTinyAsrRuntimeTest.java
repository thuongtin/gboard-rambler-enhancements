package dev.abotmaker.ramblerenhancements;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

import android.content.Context;
import android.content.Intent;
import android.os.Looper;
import android.text.InputType;
import android.view.inputmethod.EditorInfo;
import android.widget.FrameLayout;
import android.widget.TextView;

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

import java.io.File;
import java.io.FileOutputStream;
import java.time.Duration;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Deque;
import java.util.List;

@RunWith(RobolectricTestRunner.class)
@Config(sdk = 34, qualifiers = "en-rUS")
public class RamblerTinyAsrRuntimeTest {
    private final Deque<Runnable> engineQueue = new ArrayDeque<>();
    private final Overlay overlay = new Overlay();
    private Context context;
    private EditorInfo editor;
    private RamblerGeminiTranscriptTest.Field pcn;
    private FakeMic mic;
    private FakeKeyboard keyboard;
    private FakeNativeBackend nativeBackend;
    private boolean productivity;
    private boolean livePreview;
    private boolean cursorEditing;

    private static final class FakeMic implements RamblerLivePreviewRuntime.S3Host {
        private final Context context;

        FakeMic(Context context) {
            this.context = context;
        }

        @Override public Context ramblerLivePreviewS3Context() { return context; }
        @Override public boolean ramblerLivePreviewIsJetson() { return true; }
        @Override public Object ramblerLivePreviewOpenStream(
                int channels, Object kpp, RamblerLivePreviewRuntime.StreamCallback callback) {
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

        @Override public void showListening() { }
        @Override public void update(String committed, String partial) {
            shown = committed + "|" + partial;
        }
        @Override public void markProcessing() { }
        @Override public void markPaused() { }
        @Override public void hide() { hides++; }
    }

    private final class FakeKeyboard implements RamblerRotationRuntime.Host {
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

    private static final class FakeNativeBackend implements RamblerTinyAsrNative.Backend {
        boolean available = true;
        String previewText = "";
        String finalText = "Xin ch\u00e0o th\u1ebf gi\u1edbi.";
        String lastStartedLang;
        String[] lastContextWords;
        String detectedLang = "vi";
        boolean detectOnlySpeech;
        int detectCalls;
        int maxDetectSamples;
        int pushedSpeechSamples;
        boolean throwOnFinish;
        int pushCalls;
        int finishCalls;
        int cancelCalls;

        @Override public boolean isAvailable() { return available; }
        @Override public String loadError() { return available ? "" : "UnsatisfiedLinkError"; }
        @Override public int version() { return 10; }
        @Override public int pinThread() { return 2; }
        @Override public long load(String asrPath, String vadPath, String paraPath, int threads) { return 101L; }
        @Override public void free(long engine) { }

        @Override
        public long start(long engine, String lang, String[] words, int beam, boolean live) {
            lastStartedLang = lang;
            lastContextWords = words;
            return 202L;
        }

        @Override
        public String push(long dictation, float[] pcm, int count) {
            pushCalls++;
            for (int i = 0; i < count; i++) {
                if (Math.abs(pcm[i]) >= 0.5f) {
                    pushedSpeechSamples++;
                }
            }
            return previewText;
        }

        @Override
        public String finish(long dictation) {
            finishCalls++;
            if (throwOnFinish) {
                throw new IllegalStateException("decode failed");
            }
            return finalText;
        }

        @Override public void cancel(long dictation) { cancelCalls++; }
        @Override public long loadDetector(String modelPath, String vadPath, int threads) { return 303L; }
        @Override public void freeDetector(long detector) { }

        @Override
        public String detect(long detector, float[] pcm, int count, String[] candidates, float[] probOut) {
            detectCalls++;
            if (count > maxDetectSamples) {
                maxDetectSamples = count;
            }
            if (detectOnlySpeech) {
                int speechSamples = 0;
                for (int i = 0; i < count; i++) {
                    if (Math.abs(pcm[i]) >= 0.5f) {
                        speechSamples++;
                    }
                }
                if (speechSamples < RamblerTinyAsrAudio.TARGET_SAMPLE_RATE) {
                    probOut[0] = 0.0f;
                    return null;
                }
            }
            probOut[0] = 0.95f;
            return detectedLang;
        }
    }

    @Before
    public void setUp() throws Exception {
        productivity = RamblerDynamicConfig.FEATURE_PRODUCTIVITY_TOOLS;
        livePreview = RamblerDynamicConfig.FEATURE_LIVE_PREVIEW;
        cursorEditing = RamblerDynamicConfig.FEATURE_CURSOR_EDITING;
        RamblerDynamicConfig.FEATURE_PRODUCTIVITY_TOOLS = true;
        RamblerDynamicConfig.FEATURE_LIVE_PREVIEW = true;
        context = RuntimeEnvironment.getApplication();
        RamblerFlagRuntime.clearForTesting();
        RamblerLivePreviewRuntime.resetForTesting();
        RamblerPauseResumeRuntime.resetForTesting();
        RamblerTextPipeline.clearForTesting();
        RamblerGeminiTranscript.resetForTesting(Runnable::run);
        RamblerTinyAsrRuntime.resetForTesting();
        RamblerTinyAsrModels.resetForTesting(Runnable::run, null);
        RamblerTinyAsrModels.deleteAll(context);
        RamblerEnhancementsSettings.preferencesOrNull(context).edit().clear().commit();

        nativeBackend = new FakeNativeBackend();
        RamblerTinyAsrNative.setBackendForTesting(nativeBackend);
        RamblerTinyAsrEngine.resetForTesting(new RamblerTinyAsrEngine.WorkRunner() {
            @Override public void post(Runnable task) { engineQueue.add(task); }
            @Override public void postDelayed(Runnable task, long delayMs) { }
            @Override public void removeCallbacks(Runnable task) { }
        });
        RamblerTinyAsrAudio.setDecoderFactoryForTesting(header -> new RamblerTinyAsrAudio.StreamingDecoder() {
            @Override public float[] decodePacket(byte[] opusPacket) { return new float[320]; }
            @Override public float[] flush() { return new float[160]; }
            @Override public void close() { }
        });
        RamblerLivePreviewRuntime.setOverlaySinkForTesting(overlay);

        editor = new EditorInfo();
        editor.packageName = "example.chat";
        editor.inputType = InputType.TYPE_CLASS_TEXT;
        RamblerTextPipeline.rememberActiveEditorInfo(editor);
        pcn = new RamblerGeminiTranscriptTest.Field(editor);
        mic = new FakeMic(context);
        keyboard = new FakeKeyboard();

        installFakeModels("vi");
        RamblerTinyAsrSettings.writeForDictation(context, true);
        RamblerTinyAsrSettings.writeLanguage(context, "vi");
    }

    @After
    public void tearDown() {
        RamblerDynamicConfig.FEATURE_PRODUCTIVITY_TOOLS = productivity;
        RamblerDynamicConfig.FEATURE_LIVE_PREVIEW = livePreview;
        RamblerDynamicConfig.FEATURE_CURSOR_EDITING = cursorEditing;
        RamblerTinyAsrRuntime.resetForTesting();
        RamblerTinyAsrEngine.resetForTesting(null);
        RamblerTinyAsrNative.setBackendForTesting(null);
        RamblerTinyAsrAudio.setDecoderFactoryForTesting(null);
        RamblerTinyAsrModels.deleteAll(context);
        RamblerTinyAsrModels.resetForTesting(null, null);
        RamblerGeminiTranscript.resetForTesting(null);
        RamblerPauseResumeRuntime.resetForTesting();
        RamblerLivePreviewRuntime.resetForTesting();
        RamblerTextPipeline.clearForTesting();
        RamblerFlagRuntime.clearForTesting();
        RamblerEnhancementsSettings.preferencesOrNull(context).edit().clear().commit();
    }

    private void installFakeModels(String... packIds) throws Exception {
        File vad = RamblerTinyAsrModels.supportFile(context, RamblerTinyAsrModels.VAD_MODEL);
        try (FileOutputStream out = new FileOutputStream(vad)) {
            out.write(new byte[]{1, 2, 3, 4});
        }
        for (String id : packIds) {
            File pack = RamblerTinyAsrModels.packFile(context, id);
            try (FileOutputStream out = new FileOutputStream(pack)) {
                out.write(new byte[]{5, 6, 7, 8});
            }
        }
    }

    private void drainEngine() {
        while (!engineQueue.isEmpty()) {
            engineQueue.poll().run();
        }
        Shadows.shadowOf(Looper.getMainLooper()).idle();
    }

    private void startTalking() {
        RamblerLivePreviewRuntime.onS3RememberKpp(mic, new Object());
        RamblerLivePreviewRuntime.onS3AudioStreamStart(mic, 1);
        RamblerGeminiTranscript.onDictationStarted();
        RamblerLivePreviewRuntime.onExtensionSessionStart();
        say(RamblerTinyAsrAudioTest.validOggHeaders(1, 312));
    }

    private void say(byte[] oggBytes) {
        RamblerLivePreviewRuntime.onS3AudioPacket(mic, OggSamples.audioPacket(oggBytes));
    }

    private void dictateOnePacket() {
        startTalking();
        say(OggSamples.page(960, new byte[]{10, 20, 30, 40}));
        RamblerLivePreviewRuntime.onS3AudioStreamEnd(mic);
    }

    private boolean googleHeard(String words) {
        boolean held = RamblerRotationRuntime.onVoiceText(keyboard, words, null, "");
        if (!held) {
            keyboard.ramblerRotationDeliver(words, null, "");
        }
        return held;
    }

    @Test
    public void configPersistenceBackupAndDefaultRestoreWork() throws Exception {
        RamblerTinyAsrSettings.writeForDictation(context, true);
        RamblerTinyAsrSettings.writeForPreview(context, true);
        RamblerTinyAsrSettings.writeFallback(context, false);
        RamblerTinyAsrSettings.writeWaitSeconds(context, 12);
        RamblerTinyAsrSettings.writeLanguage(context, "vi");
        RamblerTinyAsrSettings.writeRemoveFillers(context, false);
        RamblerTinyAsrSettings.writeUseVocabulary(context, false);

        String exported = RamblerBackupManager.exportJson(context);
        assertTrue(exported.contains("\"tinyAsrDictation\": true"));
        assertTrue(exported.contains("\"tinyAsrLanguage\": \"vi\""));

        RamblerDefaultSettings.restore(context);
        assertFalse(RamblerTinyAsrSettings.readForDictation(context));
        assertFalse(RamblerTinyAsrSettings.readForPreview(context));
        assertTrue(RamblerTinyAsrSettings.readFallback(context));
        assertEquals(6, RamblerTinyAsrSettings.readWaitSeconds(context));
        assertEquals(RamblerTinyAsrSettings.LANG_KEYBOARD, RamblerTinyAsrSettings.readLanguage(context));
        assertTrue(RamblerTinyAsrSettings.readRemoveFillers(context));
        assertTrue(RamblerTinyAsrSettings.readUseVocabulary(context));
        // Models remain on disk after restoring default settings.
        assertTrue(RamblerTinyAsrModels.isPackInstalled(context, "vi"));

        RamblerBackupManager.ImportResult imported = RamblerBackupManager.importJson(context, exported);
        assertTrue(imported.success);
        assertTrue(RamblerTinyAsrSettings.readForDictation(context));
        assertTrue(RamblerTinyAsrSettings.readForPreview(context));
        assertFalse(RamblerTinyAsrSettings.readFallback(context));
        assertEquals(12, RamblerTinyAsrSettings.readWaitSeconds(context));
        assertEquals("vi", RamblerTinyAsrSettings.readLanguage(context));
        assertFalse(RamblerTinyAsrSettings.readRemoveFillers(context));
        assertFalse(RamblerTinyAsrSettings.readUseVocabulary(context));
    }

    @Test
    public void backspaceScrubberYieldsWhileTinyAsrRecordsOrTranscribes() {
        RamblerBackspaceScrubber.setOverridesForTesting(null, editor);
        try {
            assertTrue(RamblerBackspaceScrubber.isAllowedNow(new FrameLayout(context)));
            startTalking();
            assertFalse(RamblerBackspaceScrubber.isAllowedNow(new FrameLayout(context)));
            say(OggSamples.page(960, new byte[]{10, 20, 30, 40}));
            RamblerLivePreviewRuntime.onS3AudioStreamEnd(mic);
            assertFalse(RamblerBackspaceScrubber.isAllowedNow(new FrameLayout(context)));
            drainEngine();
            googleHeard("xin chao");
            assertTrue(RamblerBackspaceScrubber.isAllowedNow(new FrameLayout(context)));
        } finally {
            RamblerBackspaceScrubber.resetForTesting();
        }
    }

    @Test
    public void providerSelectionIsMutuallyExclusiveBetweenGeminiAndTinyAsr() {
        RamblerGeminiTranscriptSettings.writeForDictation(context, true);
        assertTrue(RamblerGeminiTranscriptSettings.readForDictation(context));
        assertFalse(RamblerTinyAsrSettings.readForDictation(context));

        RamblerTinyAsrSettings.writeForDictation(context, true);
        assertTrue(RamblerTinyAsrSettings.readForDictation(context));
        assertFalse(RamblerGeminiTranscriptSettings.readForDictation(context));

        RamblerGeminiTranscriptSettings.writeForPreview(context, true);
        assertTrue(RamblerGeminiTranscriptSettings.readForPreview(context));
        assertFalse(RamblerTinyAsrSettings.readForPreview(context));

        RamblerTinyAsrSettings.writeForPreview(context, true);
        assertTrue(RamblerTinyAsrSettings.readForPreview(context));
        assertFalse(RamblerGeminiTranscriptSettings.readForPreview(context));
    }

    @Test
    public void mapsKeyboardLocaleTagsToTinyAsrCodes() {
        assertEquals("vi", RamblerTinyAsrSettings.fromKeyboardTag("vi-VN"));
        assertEquals("en", RamblerTinyAsrSettings.fromKeyboardTag("en-US"));
        assertEquals("zh-Hant", RamblerTinyAsrSettings.fromKeyboardTag("zh-TW"));
        assertEquals("zh-Hans", RamblerTinyAsrSettings.fromKeyboardTag("zh-CN"));
        assertEquals("yue", RamblerTinyAsrSettings.fromKeyboardTag("zh-HK"));
        assertEquals("he", RamblerTinyAsrSettings.fromKeyboardTag("iw-IL"));
        assertEquals("id", RamblerTinyAsrSettings.fromKeyboardTag("in-ID"));
        assertNull(RamblerTinyAsrSettings.fromKeyboardTag(""));
    }

    @Test
    public void transcribesWithTinyAsrAppliesVocabularyAndPreservesSurroundingText() {
        RamblerGeminiVocabulary.write(context, Collections.singletonList(
                new RamblerGeminiVocabulary.Term(
                        "Morphe", Collections.singletonList("mo phi"), true)));
        nativeBackend.finalText = "C\u00e0i mo phi l\u00ean m\u00e1y...";
        pcn.before = "Ghi ch\u00fa: ";
        pcn.selected = "c\u0169";
        pcn.after = " xong.";

        dictateOnePacket();
        assertTrue(googleHeard("Ghi ch\u00fa: C\u00e0i mo phi l\u00ean m\u00e1y xong."));
        assertEquals(0, keyboard.insertions);
        drainEngine();

        assertEquals(1, keyboard.insertions);
        assertEquals("Ghi ch\u00fa: C\u00e0i Morphe l\u00ean m\u00e1y xong.", keyboard.inserted);
        assertEquals("vi", nativeBackend.lastStartedLang);
        assertNotNull(nativeBackend.lastContextWords);
        assertEquals("Morphe", nativeBackend.lastContextWords[0]);
        assertTrue(RamblerTinyAsrSettings.readOutcomeCode(context).startsWith("OK:"));
    }

    @Test
    public void polishCleansEnglishFillersAndEllipsisWithoutTouchingVietnamese() {
        assertEquals(
                "I think we should go.",
                RamblerTinyAsrPolish.clean("Um, I think we should go.", "en", true));
        assertEquals(
                "I think we should go.",
                RamblerTinyAsrPolish.clean("I uh think we should go.", "en", true));
        assertEquals(
                "The term \"bug\" is used",
                RamblerTinyAsrPolish.clean("The term \u00abbug\u00bb is used...", "en", true));
        assertEquals(
                "Um, meet me at nine",
                RamblerTinyAsrPolish.clean("Um, meet me at nine…", "en", false));
        assertEquals(
                "Ch\u00e0o b\u1ea1n",
                RamblerTinyAsrPolish.clean("Ch\u00e0o b\u1ea1n...", "vi", true));
    }

    @Test
    public void fallsBackSafelyToGoogleWhenNativeUnavailableOrModelMissingOrError() {
        // 1. Native library unavailable
        nativeBackend.available = false;
        dictateOnePacket();
        assertTrue(googleHeard("Google fallback one."));
        drainEngine();
        assertEquals("Google fallback one.", keyboard.inserted);
        assertEquals("NO_NATIVE_LIB", RamblerTinyAsrSettings.readOutcomeCode(context));

        // 2. Model missing
        nativeBackend.available = true;
        RamblerTinyAsrModels.deleteAll(context);
        dictateOnePacket();
        assertTrue(googleHeard("Google fallback two."));
        drainEngine();
        assertEquals("Google fallback two.", keyboard.inserted);
        assertEquals("MODEL_MISSING", RamblerTinyAsrSettings.readOutcomeCode(context));

        // 3. Inference exception with fallback ON
        try {
            installFakeModels("vi");
        } catch (Exception e) {
            throw new RuntimeException(e);
        }
        nativeBackend.throwOnFinish = true;
        dictateOnePacket();
        assertTrue(googleHeard("Google fallback three."));
        drainEngine();
        assertEquals("Google fallback three.", keyboard.inserted);
        assertEquals("INFERENCE_ERROR", RamblerTinyAsrSettings.readOutcomeCode(context));
    }

    @Test
    public void timeoutReleasesGoogleResultAndMarksLate() {
        dictateOnePacket();
        assertTrue(googleHeard("Google timely result."));
        Shadows.shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(6_200));
        assertEquals("Google timely result.", keyboard.inserted);
        assertEquals("LATE", RamblerTinyAsrSettings.readOutcomeCode(context));
        drainEngine();
        assertEquals(1, keyboard.insertions);
    }

    @Test
    public void passwordAndPrivateFieldsAreNeverRecordedByTinyAsr() {
        editor.inputType = InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_VARIATION_PASSWORD;
        dictateOnePacket();
        drainEngine();
        assertEquals(0, nativeBackend.pushCalls);
        assertEquals(0, nativeBackend.finishCalls);

        editor.inputType = InputType.TYPE_CLASS_TEXT;
        editor.imeOptions = EditorInfo.IME_FLAG_NO_PERSONALIZED_LEARNING;
        dictateOnePacket();
        drainEngine();
        assertEquals(0, nativeBackend.pushCalls);
        assertEquals(0, nativeBackend.finishCalls);
    }

    @Test
    public void livePreviewStreamsPartialWordsFromTinyAsr() {
        RamblerLivePreviewRuntime.setEnabledOverrideForTesting(Boolean.TRUE);
        RamblerTinyAsrSettings.writeForPreview(context, true);
        nativeBackend.previewText = "Xin ch\u00e0o";

        startTalking();
        say(OggSamples.page(960, new byte[]{1, 2, 3, 4}));
        drainEngine();

        assertEquals("|Xin ch\u00e0o", overlay.shown);
    }

    @Test
    public void settingsPageRefreshesSummariesOnResume() {
        RamblerEnhancementsTest.setAllFeatureFlagsForUiTest(true);
        RamblerDynamicConfig.FEATURE_LIVE_PREVIEW = true;
        Intent intent = new Intent(context, RamblerEnhancementsActivity.class);
        intent.putExtra(
                RamblerEnhancementsActivity.EXTRA_SECTION,
                RamblerEnhancementsActivity.SECTION_TINYASR);
        ActivityController<RamblerEnhancementsActivity> controller =
                Robolectric.buildActivity(RamblerEnhancementsActivity.class, intent).setup();
        RamblerEnhancementsActivity activity = controller.get();

        // Simulate returning after a dictation updated last outcome and vocabulary changed.
        RamblerTinyAsrSettings.writeUsed(context, 420L, "vi");
        RamblerGeminiVocabulary.write(context, Collections.singletonList(
                new RamblerGeminiVocabulary.Term("TinyASR", null, true)));
        controller.pause().resume();

        String pageText = collectAllText(activity.getContentContainerForTesting());
        assertTrue(pageText, pageText.contains("TinyASR (vi)"));
        assertTrue(pageText, pageText.contains("1 of 1,000") || pageText.contains("1 of 1000"));
        activity.finish();
        RamblerEnhancementsTest.setAllFeatureFlagsForUiTest(false);
    }

    @Test
    public void pageRebuildsDoNotLeakModelListeners() throws Exception {
        // Finding 2 regression: rebuilding TinyASR page repeatedly must replace/detach old listener.
        RamblerEnhancementsTest.setAllFeatureFlagsForUiTest(true);
        RamblerDynamicConfig.FEATURE_LIVE_PREVIEW = true;
        java.lang.reflect.Field listenersField =
                RamblerTinyAsrModels.class.getDeclaredField("LISTENERS");
        listenersField.setAccessible(true);
        @SuppressWarnings("unchecked")
        List<RamblerTinyAsrModels.Listener> listeners =
                (List<RamblerTinyAsrModels.Listener>) listenersField.get(null);
        listeners.clear();

        Intent intent = new Intent(context, RamblerEnhancementsActivity.class);
        intent.putExtra(
                RamblerEnhancementsActivity.EXTRA_SECTION,
                RamblerEnhancementsActivity.SECTION_TINYASR);
        ActivityController<RamblerEnhancementsActivity> controller =
                Robolectric.buildActivity(RamblerEnhancementsActivity.class, intent).setup();
        RamblerEnhancementsActivity activity = controller.get();
        try {
            assertEquals("Initial build should register exactly 1 listener", 1, listeners.size());
            for (int i = 0; i < 5; i++) {
                activity.refreshUiPreservingScroll();
            }
            assertEquals(
                    "Repeated page rebuilds must not accumulate listeners",
                    1, listeners.size());
        } finally {
            controller.pause().stop().destroy();
            RamblerEnhancementsTest.setAllFeatureFlagsForUiTest(false);
        }
        assertEquals("Destroying the page must unregister its listener", 0, listeners.size());
    }

    @Test
    public void mixedBackendsKeepGeminiDictationWithTinyAsrPreviewAndViceVersa() {
        // Finding 3 regression: enabling TinyASR preview + Gemini dictation (or vice versa)
        // must let each backend handle its own independently selected output mode.
        RamblerLivePreviewRuntime.setEnabledOverrideForTesting(Boolean.TRUE);
        RamblerWritingToolsByokClient.writeProviderApiKeys(context,
                Collections.singletonMap(RamblerWritingToolsByokClient.PRESET_ID_GEMINI, "test-key"));
        RamblerGeminiTranscribeClient.setTransportForTesting((url, key, request, timeout) ->
                new RamblerWritingToolsByokClient.HttpResponse(
                        200,
                        "{\"candidates\":[{\"content\":{\"parts\":[{\"text\":\"Gemini final words.\"}]}}]}"));

        // Case A: Gemini dictation + TinyASR preview
        RamblerTinyAsrSettings.writeForDictation(context, false);
        RamblerGeminiTranscriptSettings.writeForDictation(context, true);
        RamblerTinyAsrSettings.writeForPreview(context, true);
        nativeBackend.previewText = "TinyASR live";

        startTalking();
        say(OggSamples.page(960, new byte[]{10, 20, 30, 40}));
        drainEngine();
        assertEquals("|TinyASR live", overlay.shown);
        RamblerLivePreviewRuntime.onS3AudioStreamEnd(mic);
        assertFalse(googleHeard("Google heard something."));
        assertEquals("Gemini final words.", keyboard.inserted);

        // Case B: TinyASR dictation + Gemini preview
        RamblerTinyAsrRuntime.resetForTesting();
        RamblerLivePreviewRuntime.resetForTesting();
        RamblerLivePreviewRuntime.setOverlaySinkForTesting(overlay);
        RamblerLivePreviewRuntime.setEnabledOverrideForTesting(Boolean.TRUE);
        keyboard.insertions = 0;
        keyboard.inserted = null;
        overlay.shown = "";
        RamblerTinyAsrSettings.writeForDictation(context, true);
        RamblerGeminiTranscriptSettings.writeForPreview(context, true);
        nativeBackend.finalText = "TinyASR final words.";

        startTalking();
        say(OggSamples.page(48_000, new byte[]{10, 20, 30, 40}));
        Shadows.shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(2_600));
        say(OggSamples.page(96_000, new byte[]{50, 60, 70, 80}));
        Shadows.shadowOf(Looper.getMainLooper()).idle();
        assertEquals("|Gemini final words.", overlay.shown);
        RamblerLivePreviewRuntime.onS3AudioStreamEnd(mic);
        assertTrue(googleHeard("Google heard something."));
        drainEngine();
        assertEquals("TinyASR final words.", keyboard.inserted);
        RamblerGeminiTranscribeClient.setTransportForTesting(null);
    }

    @Test
    public void previewOwnershipReturnsToGoogleWhenTinyAsrFails() {
        // Finding 4 regression: if TinyASR preview fails (native missing or decoder error),
        // it must release preview ownership back to Google respecting fallback setting.
        RamblerLivePreviewRuntime.setEnabledOverrideForTesting(Boolean.TRUE);
        RamblerTinyAsrSettings.writeForDictation(context, false);
        RamblerTinyAsrSettings.writeForPreview(context, true);
        RamblerTinyAsrSettings.writeFallback(context, true);

        final RamblerLivePreviewRuntime.StreamCallback[] googleStream =
                new RamblerLivePreviewRuntime.StreamCallback[1];
        RamblerLivePreviewRuntime.S3Host capturingMic = new RamblerLivePreviewRuntime.S3Host() {
            @Override public Context ramblerLivePreviewS3Context() { return context; }
            @Override public boolean ramblerLivePreviewIsJetson() { return true; }
            @Override public Object ramblerLivePreviewOpenStream(
                    int channels, Object kpp, RamblerLivePreviewRuntime.StreamCallback callback) {
                googleStream[0] = callback;
                return new Object();
            }
            @Override public void ramblerLivePreviewSendAudio(Object stream, Object packet) { }
            @Override public void ramblerLivePreviewFinishStream(Object stream) { }
            @Override public void ramblerLivePreviewMutateHeader(Object mutator, Object builder) { }
            @Override public String ramblerLivePreviewExtractText(Object spans) { return null; }
        };

        nativeBackend.available = false;
        RamblerLivePreviewRuntime.onS3RememberKpp(capturingMic, new Object());
        RamblerLivePreviewRuntime.onS3AudioStreamStart(capturingMic, 1);
        RamblerGeminiTranscript.onDictationStarted();
        RamblerLivePreviewRuntime.onExtensionSessionStart();
        // First packet arrives before engine worker executes begin(), claiming preview ownership.
        RamblerLivePreviewRuntime.onS3AudioPacket(
                capturingMic, OggSamples.audioPacket(RamblerTinyAsrAudioTest.validOggHeaders(1, 312)));
        // Google buffers partial words while TinyASR holds preview ownership.
        assertNotNull(googleStream[0]);
        googleStream[0].onPartial("Google fallback preview");
        Shadows.shadowOf(Looper.getMainLooper()).idle();
        // Now engine worker runs begin(), sees native unavailable, and must return preview to Google.
        drainEngine();

        assertEquals(
                "Google's buffered preview words must reappear when TinyASR preview fails with fallback ON",
                "|Google fallback preview", overlay.shown);

        // Case B: fallback OFF keeps Google's buffered preview hidden on failure.
        RamblerTinyAsrRuntime.resetForTesting();
        RamblerLivePreviewRuntime.resetForTesting();
        RamblerLivePreviewRuntime.setOverlaySinkForTesting(overlay);
        RamblerLivePreviewRuntime.setEnabledOverrideForTesting(Boolean.TRUE);
        overlay.shown = "";
        RamblerTinyAsrSettings.writeFallback(context, false);

        RamblerLivePreviewRuntime.onS3RememberKpp(capturingMic, new Object());
        RamblerLivePreviewRuntime.onS3AudioStreamStart(capturingMic, 1);
        RamblerGeminiTranscript.onDictationStarted();
        RamblerLivePreviewRuntime.onExtensionSessionStart();
        RamblerLivePreviewRuntime.onS3AudioPacket(
                capturingMic, OggSamples.audioPacket(RamblerTinyAsrAudioTest.validOggHeaders(1, 312)));
        googleStream[0].onPartial("Should stay hidden");
        Shadows.shadowOf(Looper.getMainLooper()).idle();
        drainEngine();
        assertEquals("", overlay.shown);

        // Case C: decoder IOException mid-stream with fallback ON also restores Google's preview.
        RamblerTinyAsrRuntime.resetForTesting();
        RamblerLivePreviewRuntime.resetForTesting();
        RamblerLivePreviewRuntime.setOverlaySinkForTesting(overlay);
        RamblerLivePreviewRuntime.setEnabledOverrideForTesting(Boolean.TRUE);
        overlay.shown = "";
        nativeBackend.available = true;
        RamblerTinyAsrSettings.writeFallback(context, true);
        RamblerTinyAsrAudio.setDecoderFactoryForTesting(header -> {
            throw new java.io.IOException("codec open failed");
        });

        RamblerLivePreviewRuntime.onS3RememberKpp(capturingMic, new Object());
        RamblerLivePreviewRuntime.onS3AudioStreamStart(capturingMic, 1);
        RamblerGeminiTranscript.onDictationStarted();
        RamblerLivePreviewRuntime.onExtensionSessionStart();
        RamblerLivePreviewRuntime.onS3AudioPacket(
                capturingMic, OggSamples.audioPacket(RamblerTinyAsrAudioTest.validOggHeaders(1, 312)));
        googleStream[0].onPartial("Google after decoder error");
        RamblerLivePreviewRuntime.onS3AudioPacket(
                capturingMic, OggSamples.audioPacket(OggSamples.page(960, new byte[]{1, 2, 3})));
        Shadows.shadowOf(Looper.getMainLooper()).idle();
        assertEquals("|Google after decoder error", overlay.shown);
    }

    @Test
    public void decoderFlushBackpressureTriggersFallbackInsteadOfTruncatedTranscript() {
        RamblerTinyAsrSettings.writeForDictation(context, true);
        RamblerTinyAsrSettings.writeFallback(context, true);
        RamblerTinyAsrAudio.setDecoderFactoryForTesting(header -> new RamblerTinyAsrAudio.StreamingDecoder() {
            @Override public float[] decodePacket(byte[] opusPacket) { return new float[320]; }
            @Override public float[] flush() throws java.io.IOException {
                throw new java.io.IOException("Opus decoder input backpressured during flush");
            }
            @Override public void close() { }
        });

        dictateOnePacket();
        drainEngine();
        assertFalse(googleHeard("Complete Google words."));
        assertEquals("Complete Google words.", keyboard.inserted);
        assertEquals("NO_AUDIO", RamblerTinyAsrSettings.readOutcomeCode(context));
    }

    @Test
    public void tinyAsrPageExposesTrySandboxAndStyledM3Dialogs() {
        Intent intent = new Intent(context, RamblerEnhancementsActivity.class);
        intent.putExtra(RamblerEnhancementsActivity.EXTRA_SECTION,
                RamblerEnhancementsActivity.SECTION_TINYASR);
        ActivityController<RamblerEnhancementsActivity> ctrl =
                Robolectric.buildActivity(RamblerEnhancementsActivity.class, intent).setup();
        RamblerEnhancementsActivity page = ctrl.get();
        try {
            android.view.View root = page.findViewById(android.R.id.content);
            android.view.View tryBtn = root.findViewWithTag("topbar_try_sandbox_btn");
            android.view.View drawer = root.findViewWithTag("subpage_sandbox_drawer");
            assertNotNull("TinyASR subpage should expose Try sandbox button", tryBtn);
            assertNotNull("TinyASR subpage should attach sandbox drawer", drawer);
            assertEquals(android.view.View.GONE, drawer.getVisibility());

            tryBtn.performClick();
            assertEquals(android.view.View.VISIBLE, drawer.getVisibility());

            android.view.View browseRow = page.findRegisteredRowForTesting(
                    RamblerTinyAsrPage.KEY_BROWSE_PACKS);
            assertNotNull(browseRow);
            browseRow.performClick();
            android.app.AlertDialog browseDialog =
                    org.robolectric.shadows.ShadowAlertDialog.getLatestAlertDialog();
            assertNotNull("All-packs dialog should open", browseDialog);
            assertTrue(browseDialog.isShowing());
            android.widget.EditText search = findFirstEditText(
                    browseDialog.getWindow().getDecorView());
            assertNotNull("All-packs dialog should contain a search EditText", search);
            assertNotNull("All-packs search input should use M3 styleInput background",
                    search.getBackground());
            browseDialog.dismiss();

            android.view.View langRow = page.findRegisteredRowForTesting(
                    RamblerTinyAsrPage.KEY_LANGUAGE);
            assertNotNull(langRow);
            langRow.performClick();
            android.app.AlertDialog langDialog =
                    org.robolectric.shadows.ShadowAlertDialog.getLatestAlertDialog();
            assertNotNull("Language picker M3 dialog should open", langDialog);
            assertTrue(langDialog.isShowing());
            langDialog.dismiss();
        } finally {
            ctrl.pause().stop().destroy();
        }
    }

    @Test
    public void packBrowserDialogRefreshesOnDownloadCompletionFailureAndCleansUpListener()
            throws Exception {
        java.lang.reflect.Field listenersField =
                RamblerTinyAsrModels.class.getDeclaredField("LISTENERS");
        listenersField.setAccessible(true);
        @SuppressWarnings("unchecked")
        List<RamblerTinyAsrModels.Listener> listeners =
                (List<RamblerTinyAsrModels.Listener>) listenersField.get(null);

        Deque<Runnable> downloadQueue = new ArrayDeque<>();
        RamblerTinyAsrModels.resetForTesting(downloadQueue::add, url -> {
            throw new java.io.IOException("simulated offline failure");
        });
        RamblerTinyAsrModels.deleteAll(context);

        Intent intent = new Intent(context, RamblerEnhancementsActivity.class);
        intent.putExtra(RamblerEnhancementsActivity.EXTRA_SECTION,
                RamblerEnhancementsActivity.SECTION_TINYASR);
        ActivityController<RamblerEnhancementsActivity> ctrl =
                Robolectric.buildActivity(RamblerEnhancementsActivity.class, intent).setup();
        RamblerEnhancementsActivity page = ctrl.get();
        try {
            int baselineListeners = listeners.size();
            android.view.View browseRow = page.findRegisteredRowForTesting(
                    RamblerTinyAsrPage.KEY_BROWSE_PACKS);
            assertNotNull(browseRow);
            browseRow.performClick();

            android.app.AlertDialog browseDialog =
                    org.robolectric.shadows.ShadowAlertDialog.getLatestAlertDialog();
            assertNotNull(browseDialog);
            assertTrue(browseDialog.isShowing());
            assertEquals("Pack browser dialog should register its own model listener",
                    baselineListeners + 1, listeners.size());

            // Tap Vietnamese pack row inside the dialog -> enters DOWNLOADING state.
            android.view.View viRow = findRowContainingText(
                    browseDialog.getWindow().getDecorView(), "Vietnamese (Ti\u1ebfng Vi\u1ec7t)");
            assertNotNull(viRow);
            viRow.performClick();
            Shadows.shadowOf(Looper.getMainLooper()).idle();
            assertTrue("Row should show Downloading while queued",
                    collectAllText(browseDialog.getWindow().getDecorView()).contains("Downloading"));

            // Run queued download which fails -> dialog must refresh automatically to Retry/failed.
            while (!downloadQueue.isEmpty()) {
                downloadQueue.poll().run();
            }
            Shadows.shadowOf(Looper.getMainLooper()).idle();
            String afterFail = collectAllText(browseDialog.getWindow().getDecorView());
            assertTrue("Dialog should update to failed state after download failure: " + afterFail,
                    afterFail.contains("Download failed") && afterFail.contains("[Retry]"));

            // Now simulate installation completing externally while dialog remains open.
            installFakeModels(RamblerTinyAsrModels.PACK_VIETNAMESE);
            java.lang.reflect.Field activeStatusField =
                    RamblerTinyAsrModels.class.getDeclaredField("ACTIVE_STATUS");
            activeStatusField.setAccessible(true);
            ((java.util.Map<?, ?>) activeStatusField.get(null))
                    .remove(RamblerTinyAsrModels.PACK_VIETNAMESE);
            java.lang.reflect.Method notify = RamblerTinyAsrModels.class.getDeclaredMethod(
                    "notifyListeners", RamblerTinyAsrModels.PackStatus.class);
            notify.setAccessible(true);
            notify.invoke(null, new RamblerTinyAsrModels.PackStatus(
                    RamblerTinyAsrModels.PACK_VIETNAMESE,
                    RamblerTinyAsrModels.State.INSTALLED,
                    100L, 100L, 4096L, RamblerTinyAsrModels.DownloadError.NONE));
            Shadows.shadowOf(Looper.getMainLooper()).idle();

            String afterInstall = collectAllText(browseDialog.getWindow().getDecorView());
            assertTrue("Dialog should refresh to Installed: " + afterInstall,
                    afterInstall.contains("[Installed]"));

            // Tapping the newly installed row must open the delete confirmation dialog, not cancel.
            android.view.View installedViRow = findRowContainingText(
                    browseDialog.getWindow().getDecorView(), "Vietnamese (Ti\u1ebfng Vi\u1ec7t)");
            assertNotNull(installedViRow);
            installedViRow.performClick();
            Shadows.shadowOf(Looper.getMainLooper()).idle();
            android.app.AlertDialog deleteConfirm =
                    org.robolectric.shadows.ShadowAlertDialog.getLatestAlertDialog();
            assertNotNull(deleteConfirm);
            assertTrue("Tapping installed pack must show delete confirmation dialog",
                    deleteConfirm != browseDialog && deleteConfirm.isShowing());
            deleteConfirm.dismiss();

            // Dismissing the pack browser must remove its model listener.
            browseDialog.dismiss();
            Shadows.shadowOf(Looper.getMainLooper()).idle();
            assertEquals("Dismissing pack browser must remove its listener",
                    baselineListeners, listeners.size());
        } finally {
            ctrl.pause().stop().destroy();
        }
    }

    @Test
    public void autoDetectBoundsPendingAudioAndStillDetectsSpeechAfterLongSilence()
            throws Exception {
        installFakeModels(RamblerTinyAsrModels.PACK_VIETNAMESE, RamblerTinyAsrModels.PACK_ENGLISH);
        File lid = RamblerTinyAsrModels.supportFile(context, RamblerTinyAsrModels.LID_MODEL);
        try (FileOutputStream out = new FileOutputStream(lid)) {
            out.write(new byte[]{9, 10, 11, 12});
        }

        nativeBackend.detectOnlySpeech = true;
        nativeBackend.detectedLang = "vi";

        List<String> candidates = RamblerTinyAsrModels.installedLanguageCodes(context);
        assertTrue(candidates.size() > 1);
        RamblerTinyAsrEngine.Take take = new RamblerTinyAsrEngine.Take(
                context, null, candidates, Collections.emptyList(), false, null, null);
        RamblerTinyAsrEngine.begin(take);
        drainEngine();

        // Feed 20 seconds of pure silence in 0.5-second chunks (far past 8s DETECT_BY_SAMPLES).
        int maxAllowed = 8 * RamblerTinyAsrAudio.TARGET_SAMPLE_RATE;
        float[] halfSecondSilence = new float[RamblerTinyAsrAudio.TARGET_SAMPLE_RATE / 2];
        for (int i = 0; i < 40; i++) {
            RamblerTinyAsrEngine.feed(take, halfSecondSilence);
            drainEngine();
            assertTrue("Pending audio must stay bounded at <= 8s (chunk " + i + "), was "
                            + take.pendingSampleCountForTesting(),
                    take.pendingSampleCountForTesting() <= maxAllowed);
            assertTrue("detect() must never rescan > 8s of accumulated silence, got "
                            + nativeBackend.maxDetectSamples,
                    nativeBackend.maxDetectSamples <= maxAllowed);
        }
        assertEquals("Dictation should not open during pure silence", 0L, take.handle);

        // Now feed 3 seconds of speech (0.75f amplitude) after the 20 seconds of silence.
        float[] halfSecondSpeech = new float[RamblerTinyAsrAudio.TARGET_SAMPLE_RATE / 2];
        java.util.Arrays.fill(halfSecondSpeech, 0.75f);
        int expectedSpeechSamples = 6 * halfSecondSpeech.length;
        for (int i = 0; i < 6; i++) {
            RamblerTinyAsrEngine.feed(take, halfSecondSpeech);
            drainEngine();
        }

        RamblerTinyAsrEngine.Outcome[] result = new RamblerTinyAsrEngine.Outcome[1];
        RamblerTinyAsrEngine.finish(take, out -> result[0] = out);
        drainEngine();

        assertNotNull(result[0]);
        assertTrue("Speech after long leading silence must transcribe cleanly", result[0].success);
        assertEquals("vi", result[0].lang);
        assertEquals("All speech samples after leading silence must reach TinyASR push()",
                expectedSpeechSamples, nativeBackend.pushedSpeechSamples);
        assertTrue("No detect() call should exceed 8s window",
                nativeBackend.maxDetectSamples <= maxAllowed);

        // Also verify a recording that is 100% silence finishes cleanly with bounded memory.
        nativeBackend.maxDetectSamples = 0;
        nativeBackend.finalText = "";
        RamblerTinyAsrEngine.Take silentTake = new RamblerTinyAsrEngine.Take(
                context, null, candidates, Collections.emptyList(), false, null, null);
        RamblerTinyAsrEngine.begin(silentTake);
        drainEngine();
        for (int i = 0; i < 40; i++) {
            RamblerTinyAsrEngine.feed(silentTake, halfSecondSilence);
            drainEngine();
            assertTrue(silentTake.pendingSampleCountForTesting() <= maxAllowed);
        }
        RamblerTinyAsrEngine.Outcome[] silentOutcome = new RamblerTinyAsrEngine.Outcome[1];
        RamblerTinyAsrEngine.finish(silentTake, out -> silentOutcome[0] = out);
        drainEngine();
        assertNotNull(silentOutcome[0]);
        assertFalse(silentOutcome[0].success);
        assertEquals(RamblerTinyAsrRuntime.Problem.EMPTY, silentOutcome[0].problem);
        assertEquals(0, silentTake.pendingSampleCountForTesting());
        assertTrue(nativeBackend.maxDetectSamples <= maxAllowed);
    }

    private static android.view.View findRowContainingText(android.view.View view, String needle) {
        if (view instanceof android.view.ViewGroup) {
            android.view.ViewGroup group = (android.view.ViewGroup) view;
            if (group.hasOnClickListeners() && collectAllText(group).contains(needle)) {
                return group;
            }
            for (int i = 0; i < group.getChildCount(); i++) {
                android.view.View found = findRowContainingText(group.getChildAt(i), needle);
                if (found != null) {
                    return found;
                }
            }
        }
        return null;
    }

    private static android.widget.EditText findFirstEditText(android.view.View view) {
        if (view instanceof android.widget.EditText) {
            return (android.widget.EditText) view;
        }
        if (view instanceof android.view.ViewGroup) {
            android.view.ViewGroup group = (android.view.ViewGroup) view;
            for (int i = 0; i < group.getChildCount(); i++) {
                android.widget.EditText found = findFirstEditText(group.getChildAt(i));
                if (found != null) {
                    return found;
                }
            }
        }
        return null;
    }

    private static String collectAllText(android.view.View view) {
        StringBuilder sb = new StringBuilder();
        if (view instanceof TextView) {
            sb.append(((TextView) view).getText()).append('\n');
        } else if (view instanceof android.view.ViewGroup) {
            android.view.ViewGroup group = (android.view.ViewGroup) view;
            for (int i = 0; i < group.getChildCount(); i++) {
                sb.append(collectAllText(group.getChildAt(i)));
            }
        }
        return sb.toString();
    }
}

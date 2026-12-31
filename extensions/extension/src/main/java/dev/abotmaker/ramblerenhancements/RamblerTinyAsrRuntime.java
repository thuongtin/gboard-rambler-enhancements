package dev.abotmaker.ramblerenhancements;

import android.content.Context;
import android.os.Handler;
import android.os.Looper;
import android.os.SystemClock;
import android.view.inputmethod.EditorInfo;

import java.io.IOException;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;

/**
 * Replaces Google's voice typing result (and optionally Live Preview) with on-device
 * Telegram TinyASR inference on the audio packets Gboard captures.
 *
 * <p>Mirrors {@link RamblerGeminiTranscript}'s safety contract:
 * <ul>
 *   <li>No-op when disabled.</li>
 *   <li>Never taps password fields, private fields ({@code IME_FLAG_NO_PERSONALIZED_LEARNING}),
 *       or custom prompt inputs — including across pause/resume field changes.</li>
 *   <li>Preserves surrounding text and edit commands via {@link RamblerTranscriptMerge}.</li>
 *   <li>Falls back cleanly to Google when the native engine or model pack is unavailable.</li>
 *   <li>Applies {@link RamblerTinyAsrPolish} + {@link RamblerSoundsLike} before feeding into
 *       {@link RamblerTextPipeline}.</li>
 * </ul></p>
 */
public final class RamblerTinyAsrRuntime {
    private static final String TAG = "RamblerTinyAsr";
    private static final int FIELD_REACH = 5_000;
    private static final int MAX_AUDIO_BYTES = 16 * 1024 * 1024;

    enum Problem {
        NO_NATIVE_LIB,
        MODEL_MISSING,
        NO_AUDIO,
        LATE,
        NOT_DICTATION,
        EMPTY,
        INFERENCE_ERROR,
        TOO_LONG;

        String describe(Context context) {
            switch (this) {
                case NO_NATIVE_LIB:
                    return RamblerText.get(context, R.string.rambler_ta_err_no_native);
                case MODEL_MISSING:
                    return RamblerText.get(context, R.string.rambler_ta_err_model_missing);
                case NO_AUDIO:
                    return RamblerText.get(context, R.string.rambler_gt_err_no_audio);
                case LATE:
                    return RamblerText.get(context, R.string.rambler_ta_err_late);
                case NOT_DICTATION:
                    return RamblerText.get(context, R.string.rambler_gt_err_not_dictation);
                case EMPTY:
                    return RamblerText.get(context, R.string.rambler_ta_err_empty);
                case TOO_LONG:
                    return RamblerText.get(context, R.string.rambler_ta_err_too_long);
                default:
                    return RamblerText.get(context, R.string.rambler_ta_err_inference);
            }
        }
    }

    private enum JobState { RECORDING, PROCESSING, DONE, FAILED }

    private static final class Job {
        final Session session;
        final Object host;
        final RamblerOggAudio.PacketReader reader = new RamblerOggAudio.PacketReader();
        final RamblerTinyAsrAudio.IncrementalDemuxer demuxer =
                new RamblerTinyAsrAudio.IncrementalDemuxer();
        RamblerTinyAsrAudio.StreamingDecoder decoder;
        RamblerTinyAsrEngine.Take take;
        int totalOggBytes;
        JobState state = JobState.RECORDING;
        String text = "";
        String detectedLang = "";
        Problem problem;
        boolean previewOn;
        long previewSessionId;

        Job(Session session, Object host) {
            this.session = session;
            this.host = host;
        }

        void fail(Problem why) {
            state = JobState.FAILED;
            problem = why;
            closeDecoderQuietly();
            if (take != null) {
                RamblerTinyAsrEngine.cancel(take);
                take = null;
            }
        }

        void closeDecoderQuietly() {
            if (decoder != null) {
                try {
                    decoder.close();
                } catch (Throwable ignored) {
                }
                decoder = null;
            }
        }
    }

    private static final class Session {
        final Context context;
        final boolean forDictation;
        final boolean removeFillers;
        final boolean useVocabulary;
        final String explicitLang;
        final List<String> candidates;
        final List<Job> jobs = new ArrayList<>();
        long recordedAtMs = SystemClock.elapsedRealtime();
        boolean settled;
        private List<String> vocabulary;
        private RamblerSoundsLike corrections = RamblerSoundsLike.NONE;

        Session(Context context, boolean forDictation, String keyboardTagOverride) {
            this.context = context;
            this.forDictation = forDictation;
            this.removeFillers = RamblerTinyAsrSettings.readRemoveFillers(context);
            this.useVocabulary = RamblerTinyAsrSettings.readUseVocabulary(context);
            this.candidates = RamblerTinyAsrModels.installedLanguageCodes(context);
            this.explicitLang = RamblerTinyAsrSettings.resolveTargetLanguage(
                    context, RamblerTinyAsrSettings.readLanguage(context), keyboardTagOverride);
        }

        synchronized List<String> vocabulary() {
            if (vocabulary == null) {
                if (!useVocabulary) {
                    vocabulary = Collections.emptyList();
                    corrections = RamblerSoundsLike.NONE;
                } else {
                    List<String> dictWords = RamblerEnhancementsSettings.readUseDictionaryWords(context)
                            ? RamblerMuseStatsBridge.readWords(context)
                            : null;
                    if (dictWords == null) {
                        dictWords = Collections.emptyList();
                    }
                    List<RamblerGeminiVocabulary.Term> terms =
                            RamblerGeminiVocabulary.enabled(RamblerGeminiVocabulary.read(context));
                    corrections = new RamblerSoundsLike(terms, dictWords);
                    vocabulary = RamblerGeminiVocabulary.forRequest(terms, dictWords);
                }
            }
            return vocabulary;
        }

        String postProcess(String raw, String lang) {
            String cleaned = RamblerTinyAsrPolish.clean(raw, lang, removeFillers);
            RamblerSoundsLike fixes;
            synchronized (this) {
                fixes = corrections;
            }
            return fixes.apply(cleaned);
        }

        boolean has(JobState state) {
            for (Job job : jobs) {
                if (job.state == state) {
                    return true;
                }
            }
            return false;
        }

        boolean isWaiting() {
            return forDictation && !settled && has(JobState.PROCESSING) && !has(JobState.RECORDING);
        }
    }

    private static final class Held {
        final Session session;
        final Runnable deliver;
        final Runnable onTimeout = RamblerTinyAsrRuntime::releaseHeld;

        Held(Session session, Runnable deliver) {
            this.session = session;
            this.deliver = deliver;
        }
    }

    private static final Object LOCK = new Object();
    private static final Handler MAIN = new Handler(Looper.getMainLooper());
    private static volatile String keyboardTagOverrideForTest;
    private static Session current;
    private static Held held;
    private static boolean dismissalDeferred;

    private RamblerTinyAsrRuntime() {
    }

    static void resetForTesting() {
        synchronized (LOCK) {
            if (held != null) {
                MAIN.removeCallbacks(held.onTimeout);
            }
            if (current != null) {
                for (Job job : current.jobs) {
                    job.closeDecoderQuietly();
                    if (job.take != null) {
                        RamblerTinyAsrEngine.cancel(job.take);
                    }
                }
            }
            current = null;
            held = null;
            dismissalDeferred = false;
        }
        keyboardTagOverrideForTest = null;
    }

    static void setKeyboardTagOverrideForTesting(String tag) {
        keyboardTagOverrideForTest = tag;
    }

    /** True while a TinyASR session is recording or a dictation still waits for its transcript. */
    static boolean isCapturing() {
        synchronized (LOCK) {
            return held != null || (current != null
                    && (current.has(JobState.RECORDING) || current.isWaiting()));
        }
    }

    /** True when TinyASR owns either voice typing or live preview. */
    static boolean isActiveForDictation(Context context) {
        return context != null
                && RamblerDynamicConfig.FEATURE_PRODUCTIVITY_TOOLS
                && RamblerTinyAsrSettings.readForDictation(context);
    }

    static boolean isActiveForPreview(Context context) {
        return context != null
                && RamblerTinyAsrSettings.readForPreview(context)
                && RamblerLivePreviewRuntime.isEnabled(context);
    }

    // ---- Recording lifecycle ----

    static void onRecordingStarting(RamblerLivePreviewRuntime.S3Host host) {
        try {
            if (host == null || !host.ramblerLivePreviewIsJetson()) {
                return;
            }
            releaseHeld();
            Context context = host.ramblerLivePreviewS3Context();
            boolean continues = RamblerPauseResumeRuntime.isSessionActive();
            boolean allowed = mayRecordInCurrentField();
            synchronized (LOCK) {
                if (continues) {
                    if (!allowed) {
                        cancelCurrentLocked();
                    } else if (current != null) {
                        Job job = addJob(current, host);
                        startTakeForJob(job);
                    }
                    return;
                }
                cancelCurrentLocked();
            }
            if (context == null) {
                return;
            }
            boolean forDictation = isActiveForDictation(context);
            boolean forPreview = isActiveForPreview(context);
            if (!(forDictation || forPreview) || !allowed) {
                return;
            }
            Session session = new Session(context, forDictation, keyboardTagOverrideForTest);
            Job first;
            synchronized (LOCK) {
                current = session;
                first = addJob(session, host);
                first.previewOn = forPreview;
            }
            startTakeForJob(first);
        } catch (Throwable err) {
            RamblerLog.w(TAG, "Could not start TinyASR session", err);
        }
    }

    private static void startTakeForJob(Job job) {
        Session session = job.session;
        List<String> vocab = session.vocabulary();
        RamblerTinyAsrEngine.Take take = new RamblerTinyAsrEngine.Take(
                session.context,
                session.explicitLang,
                session.candidates,
                vocab,
                job.previewOn,
                preview -> onLivePreview(job, preview),
                why -> releasePreviewToGoogle(job, why));
        synchronized (LOCK) {
            if (job.state != JobState.RECORDING) {
                return;
            }
            job.take = take;
        }
        RamblerTinyAsrEngine.begin(take);
    }

    private static void releasePreviewToGoogle(Job job, Problem why) {
        long previewId;
        Context ctx;
        synchronized (LOCK) {
            if (!job.previewOn) {
                return;
            }
            job.previewOn = false;
            previewId = job.previewSessionId;
            job.previewSessionId = 0L;
            ctx = job.session.context;
        }
        if (previewId != 0L) {
            RamblerLog.w(TAG, "TinyASR preview stopped: " + why);
            RamblerLivePreviewRuntime.returnToGoogle(
                    previewId, RamblerTinyAsrSettings.readFallback(ctx));
        }
    }

    private static void onLivePreview(Job job, String rawPreview) {
        long previewId;
        synchronized (LOCK) {
            if (!job.previewOn || job.state != JobState.RECORDING) {
                return;
            }
            previewId = job.previewSessionId;
        }
        if (previewId == 0L) {
            previewId = RamblerLivePreviewRuntime.claimForGemini();
            synchronized (LOCK) {
                job.previewSessionId = previewId;
            }
        }
        if (previewId != 0L && rawPreview != null && !rawPreview.trim().isEmpty()) {
            String lang = job.take != null && job.take.resolvedLang != null
                    ? job.take.resolvedLang
                    : (job.session.explicitLang != null ? job.session.explicitLang : "");
            String cleaned = job.session.postProcess(rawPreview, lang);
            if (!cleaned.isEmpty()) {
                RamblerLivePreviewRuntime.showFromGemini(previewId, "", cleaned);
            }
        }
    }

    static void onAudioPacket(Object host, Object packet) {
        try {
            Job job;
            byte[] sound;
            synchronized (LOCK) {
                job = recordingOf(host);
                if (job == null || job.reader.failed()) {
                    return;
                }
                sound = job.reader.read(packet);
                if (sound.length == 0) {
                    return;
                }
                if (job.totalOggBytes + sound.length > MAX_AUDIO_BYTES) {
                    job.fail(Problem.TOO_LONG);
                    sound = null;
                } else {
                    job.totalOggBytes += sound.length;
                    if (job.previewOn && job.previewSessionId == 0L) {
                        job.previewSessionId = RamblerLivePreviewRuntime.claimForGemini();
                    }
                }
            }
            if (sound == null) {
                releasePreviewToGoogle(job, Problem.TOO_LONG);
                return;
            }
            decodeAndFeed(job, sound);
        } catch (Throwable err) {
            RamblerLog.w(TAG, "TinyASR audio packet error", err);
        }
    }

    private static void decodeAndFeed(Job job, byte[] oggBytes) {
        List<byte[]> opusPackets = job.demuxer.feed(oggBytes);
        RamblerTinyAsrAudio.OpusHeader header = job.demuxer.header();
        if (header == null || opusPackets.isEmpty()) {
            return;
        }
        RamblerTinyAsrEngine.Take take;
        RamblerTinyAsrAudio.StreamingDecoder decoder;
        boolean openFailed = false;
        synchronized (LOCK) {
            if (job.state != JobState.RECORDING || job.take == null) {
                return;
            }
            take = job.take;
            if (job.decoder == null) {
                try {
                    job.decoder = RamblerTinyAsrAudio.openDecoder(header);
                } catch (IOException err) {
                    RamblerLog.w(TAG, "Failed to open Opus decoder", err);
                    job.fail(Problem.NO_AUDIO);
                    openFailed = true;
                }
            }
            decoder = job.decoder;
        }
        if (openFailed) {
            releasePreviewToGoogle(job, Problem.NO_AUDIO);
            return;
        }
        for (byte[] opusPkt : opusPackets) {
            try {
                float[] pcm = decoder.decodePacket(opusPkt);
                if (pcm.length > 0) {
                    RamblerTinyAsrEngine.feed(take, pcm);
                }
            } catch (IOException err) {
                RamblerLog.w(TAG, "Opus packet decode failed", err);
                synchronized (LOCK) {
                    job.fail(Problem.NO_AUDIO);
                }
                releasePreviewToGoogle(job, Problem.NO_AUDIO);
                return;
            }
        }
    }

    static void onRecordingEnded(Object host) {
        Job job;
        RamblerTinyAsrEngine.Take take;
        RamblerTinyAsrAudio.StreamingDecoder decoder;
        synchronized (LOCK) {
            job = recordingOf(host);
            if (job == null) {
                return;
            }
            if (!job.session.forDictation) {
                Problem previewProblem = job.take != null ? job.take.problem : null;
                job.state = JobState.DONE;
                job.closeDecoderQuietly();
                if (job.take != null) {
                    RamblerTinyAsrEngine.cancel(job.take);
                    job.take = null;
                }
                if (previewProblem != null) {
                    // Release outside lock below.
                    take = null;
                    decoder = null;
                } else {
                    return;
                }
            } else if (job.demuxer.header() == null || job.take == null) {
                job.fail(Problem.NO_AUDIO);
                take = null;
                decoder = null;
            } else {
                job.state = JobState.PROCESSING;
                job.session.recordedAtMs = SystemClock.elapsedRealtime();
                take = job.take;
                decoder = job.decoder;
                job.decoder = null;
            }
        }
        if (take == null) {
            releasePreviewToGoogle(job, job.problem != null ? job.problem : Problem.INFERENCE_ERROR);
            return;
        }
        if (decoder != null) {
            boolean flushFailed = false;
            try {
                float[] tail = decoder.flush();
                if (tail.length > 0) {
                    RamblerTinyAsrEngine.feed(take, tail);
                }
            } catch (Throwable err) {
                RamblerLog.w(TAG, "Opus decoder flush failed", err);
                flushFailed = true;
            } finally {
                try {
                    decoder.close();
                } catch (Throwable ignored) {
                }
            }
            if (flushFailed) {
                boolean finished;
                synchronized (LOCK) {
                    job.fail(Problem.NO_AUDIO);
                    finished = job.session == current && !job.session.has(JobState.PROCESSING);
                }
                releasePreviewToGoogle(job, Problem.NO_AUDIO);
                if (finished) {
                    MAIN.post(() -> onSessionReady(job.session));
                }
                return;
            }
        }
        RamblerTinyAsrEngine.finish(take, outcome -> onJobFinished(job, outcome));
    }

    static void onConnectionClosed(Object host) {
        Job failed;
        synchronized (LOCK) {
            failed = recordingOf(host);
            if (failed != null) {
                failed.fail(Problem.NO_AUDIO);
            }
        }
        if (failed != null) {
            releasePreviewToGoogle(failed, Problem.NO_AUDIO);
        }
    }

    private static void onJobFinished(Job job, RamblerTinyAsrEngine.Outcome outcome) {
        Session session = job.session;
        boolean finished;
        synchronized (LOCK) {
            if (job.state != JobState.PROCESSING) {
                return;
            }
            job.take = null;
            if (outcome.success) {
                String processed = session.postProcess(outcome.text, outcome.lang);
                if (processed.trim().isEmpty()) {
                    job.fail(Problem.EMPTY);
                } else {
                    job.state = JobState.DONE;
                    job.text = processed;
                    job.detectedLang = outcome.lang;
                }
            } else {
                job.fail(outcome.problem == null ? Problem.INFERENCE_ERROR : outcome.problem);
            }
            finished = session == current && !session.has(JobState.PROCESSING);
        }
        RamblerLog.i(TAG, "TinyASR transcript: "
                + (outcome.success ? "ok lang=" + outcome.lang : outcome.problem)
                + " ms=" + outcome.elapsedMs);
        if (finished) {
            MAIN.post(() -> onSessionReady(session));
        }
    }

    private static void onSessionReady(Session session) {
        synchronized (LOCK) {
            if (session != current || session.has(JobState.PROCESSING)) {
                return;
            }
        }
        releaseHeld();
        finishDeferredDismissal();
    }

    // ---- Holding Google's result ----

    static boolean holdFinal(
            RamblerRotationRuntime.Host host, Object result, Object mode, String extra) {
        Session session;
        synchronized (LOCK) {
            session = current;
            if (session == null || !session.isWaiting()) {
                return false;
            }
        }
        String googleText = host.ramblerRotationText(result);
        return googleText != null && hold(() -> {
            host.ramblerRotationDeliver(result, mode, extra);
            synchronized (LOCK) {
                if (session != current) {
                    return;
                }
                current = null;
            }
            saveToHistory(session.context, RamblerTextPipeline.activeEditorInfoOrNull(), googleText);
        });
    }

    static boolean whenReady(Runnable deliver) {
        return hold(deliver);
    }

    private static boolean hold(Runnable deliver) {
        Held replaced;
        Held next;
        int waitMs;
        synchronized (LOCK) {
            if (current == null || !current.isWaiting()) {
                return false;
            }
            waitMs = RamblerTinyAsrSettings.readWaitSeconds(current.context) * 1_000;
            next = new Held(current, deliver);
            replaced = held;
            held = next;
        }
        if (replaced != null) {
            MAIN.removeCallbacks(replaced.onTimeout);
        }
        MAIN.postDelayed(next.onTimeout, waitMs);
        return true;
    }

    static void releaseHeld() {
        Held released;
        synchronized (LOCK) {
            released = held;
            if (released == null) {
                return;
            }
            if (Looper.myLooper() == Looper.getMainLooper()) {
                held = null;
                released.session.settled = true;
            }
        }
        if (Looper.myLooper() != Looper.getMainLooper()) {
            MAIN.post(() -> {
                boolean same;
                synchronized (LOCK) {
                    same = held == released;
                }
                if (same) {
                    releaseHeld();
                }
            });
            return;
        }
        MAIN.removeCallbacks(released.onTimeout);
        try {
            released.deliver.run();
        } catch (Throwable err) {
            RamblerLog.w(TAG, "Could not deliver held TinyASR result", err);
        }
        finishDeferredDismissal();
    }

    static void onDictationStarted() {
        releaseHeld();
        boolean paused = RamblerPauseResumeRuntime.isSessionActive();
        synchronized (LOCK) {
            if (!paused && current != null && !current.has(JobState.RECORDING)) {
                cancelCurrentLocked();
            }
        }
    }

    static void onDictationAborted() {
        if (RamblerPauseResumeRuntime.isSessionActive()) {
            return;
        }
        synchronized (LOCK) {
            if (held != null) {
                MAIN.removeCallbacks(held.onTimeout);
            }
            held = null;
            cancelCurrentLocked();
        }
        finishDeferredDismissal();
    }

    // ---- Applying final text ----

    static RamblerGeminiTranscript.Outcome applyFinal(
            Context context, Object pcn, EditorInfo editor, String raw) {
        Session session;
        List<String> parts = new ArrayList<>();
        String lastLang = "";
        Problem problem = null;
        synchronized (LOCK) {
            session = current;
            if (session == null || !session.forDictation || session.has(JobState.RECORDING)) {
                return null;
            }
            current = null;
            for (Job job : session.jobs) {
                if (job.state == JobState.DONE) {
                    parts.add(job.text);
                    if (!job.detectedLang.isEmpty()) {
                        lastLang = job.detectedLang;
                    }
                }
            }
            for (Job job : session.jobs) {
                boolean leaveOut = job.problem == Problem.EMPTY && !parts.isEmpty();
                if (job.state != JobState.DONE && !leaveOut && problem == null) {
                    problem = job.state == JobState.FAILED ? job.problem : Problem.LATE;
                }
            }
        }
        if (raw.trim().isEmpty()) {
            return RamblerGeminiTranscript.Outcome.unchanged(raw);
        }
        boolean appendOnly = RamblerFlagRuntime.isAppendOnlyEnabled();
        RamblerTranscriptMerge.Field field = appendOnly
                ? RamblerTranscriptMerge.Field.UNKNOWN
                : readField(pcn);
        if (problem == null && !parts.isEmpty()) {
            String merged = RamblerTranscriptMerge.replaceWords(
                    raw, RamblerPauseResumeRuntime.joinSegments(parts, null), appendOnly, field);
            if (merged == null) {
                RamblerTinyAsrSettings.writeProblem(context, Problem.NOT_DICTATION);
                return RamblerGeminiTranscript.Outcome.unchanged(raw);
            }
            RamblerTinyAsrSettings.writeUsed(
                    context, SystemClock.elapsedRealtime() - session.recordedAtMs, lastLang);
            return RamblerGeminiTranscript.Outcome.replaced(merged);
        }
        if (problem == null) {
            problem = Problem.EMPTY;
        }
        RamblerTinyAsrSettings.writeProblem(context, problem);
        if (RamblerTinyAsrSettings.readFallback(context)) {
            show(context, R.string.rambler_gt_err_kept, problem);
            return RamblerGeminiTranscript.Outcome.unchanged(raw);
        }
        String without = RamblerTranscriptMerge.replaceWords(raw, "", appendOnly, field);
        if (without == null) {
            show(context, R.string.rambler_gt_err_kept, problem);
            return RamblerGeminiTranscript.Outcome.unchanged(raw);
        }
        saveToHistory(context, editor, raw);
        show(context, R.string.rambler_gt_err_withheld, problem);
        return RamblerGeminiTranscript.Outcome.withheld(without);
    }

    static boolean deferPreviewDismissal() {
        Session session;
        synchronized (LOCK) {
            session = current;
            if (session == null || !session.isWaiting()) {
                return false;
            }
            dismissalDeferred = true;
        }
        MAIN.postDelayed(() -> {
            synchronized (LOCK) {
                if (held != null || session != current) {
                    return;
                }
            }
            finishDeferredDismissal();
        }, RamblerTinyAsrSettings.readWaitSeconds(session.context) * 1_000L);
        return true;
    }

    private static void finishDeferredDismissal() {
        synchronized (LOCK) {
            if (!dismissalDeferred) {
                return;
            }
            dismissalDeferred = false;
        }
        RamblerLivePreviewRuntime.hideAfterProcessing();
    }

    private static boolean mayRecordInCurrentField() {
        EditorInfo editor = RamblerTextPipeline.activeEditorInfoOrNull();
        return editor != null
                && !RamblerLearnedFixesTracker.isSensitiveOrPasswordField(editor)
                && !RamblerPostDictationByok.isCustomPromptInputActive();
    }

    private static Job addJob(Session session, Object host) {
        Job job = new Job(session, host);
        job.previewOn = !session.jobs.isEmpty()
                && session.jobs.get(session.jobs.size() - 1).previewOn;
        session.jobs.add(job);
        session.settled = false;
        return job;
    }

    private static Job recordingOf(Object host) {
        for (int i = current == null ? -1 : current.jobs.size() - 1; i >= 0; i--) {
            Job job = current.jobs.get(i);
            if (job.host == host && job.state == JobState.RECORDING) {
                return job;
            }
        }
        return null;
    }

    private static void cancelCurrentLocked() {
        if (current == null) {
            return;
        }
        for (Job job : current.jobs) {
            job.closeDecoderQuietly();
            if (job.take != null) {
                RamblerTinyAsrEngine.cancel(job.take);
                job.take = null;
            }
        }
        current = null;
    }

    private static void show(Context context, int message, Problem problem) {
        RamblerKeyboardMessage.show(
                context, RamblerText.format(context, message, problem.describe(context)));
    }

    private static RamblerTranscriptMerge.Field readField(Object pcn) {
        RamblerLearnedFixesTracker.SurroundingText around =
                RamblerLearnedFixesTracker.readAround(pcn, FIELD_REACH);
        if (around == null || around.before == null || around.after == null) {
            return RamblerTranscriptMerge.Field.UNKNOWN;
        }
        return RamblerTranscriptMerge.Field.of(
                around.before, around.after, RamblerSelectionReader.read(pcn, around));
    }

    private static void saveToHistory(Context context, EditorInfo editor, String text) {
        if (!text.trim().isEmpty()
                && RamblerEnhancementsSettings.readHistoryEnabled(context)
                && !RamblerLearnedFixesTracker.isSensitiveOrPasswordField(editor)) {
            RamblerTextPipeline.recordHistory(
                    context,
                    editor == null ? "" : editor.packageName,
                    text.trim(),
                    System.currentTimeMillis());
        }
    }
}

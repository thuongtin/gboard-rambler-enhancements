package dev.abotmaker.ramblerenhancements;

import android.content.Context;
import android.os.Handler;
import android.os.Looper;
import android.os.SystemClock;
import android.view.inputmethod.EditorInfo;

import dev.abotmaker.ramblerenhancements.RamblerWritingToolsByokClient.CallResult;

import java.io.ByteArrayOutputStream;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.concurrent.Executor;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;

/**
 * Replaces the words Google heard with Gemini's transcript of the same recording.
 *
 * <p>Gboard still records and sends the sound to Google. This class copies the sound on its way,
 * sends it to Gemini when the recording ends, and holds Google's result back until Gemini has
 * answered or the longest wait is over. From there the result takes its usual way, so snippets,
 * replacements, history and AI actions work on Gemini's words as they do on Google's.</p>
 */
final class RamblerGeminiTranscript {
    private static final String TAG = "RamblerGeminiTranscript";
    private static final long PREVIEW_INTERVAL_MS = 2_500;
    /** Older sound is not sent again. Its words stay as they are. */
    private static final long PREVIEW_SETTLED_AFTER_MS = 12_000;
    private static final int FIELD_REACH = 5_000;

    /** Why Gemini's words were not used. */
    enum Problem {
        NO_KEY, NO_AUDIO, LATE, NOT_DICTATION, REFUSED, INCOMPLETE,
        // The rest have the names of RamblerByokError.Kind.
        OFFLINE, TIMEOUT, BAD_KEY, RATE_LIMIT, BAD_MODEL, TOO_LONG, SERVER, EMPTY, OTHER;

        static Problem of(CallResult result) {
            if (RamblerGeminiTranscribeClient.isIncomplete(result)) {
                return INCOMPLETE;
            }
            return RamblerGeminiTranscribeClient.isRefusal(result)
                    ? REFUSED : valueOf(RamblerByokError.classify(result).name());
        }

        String describe(Context context) {
            String service = "Gemini";
            switch (this) {
                case NO_KEY:
                    return RamblerText.get(context, R.string.rambler_gt_err_no_key);
                case NO_AUDIO:
                    return RamblerText.get(context, R.string.rambler_gt_err_no_audio);
                case LATE:
                    return RamblerText.get(context, R.string.rambler_gt_err_late);
                case NOT_DICTATION:
                    return RamblerText.get(context, R.string.rambler_gt_err_not_dictation);
                case REFUSED:
                    return RamblerText.get(context, R.string.rambler_gt_err_refused);
                case INCOMPLETE:
                    return RamblerText.get(context, R.string.rambler_gt_err_incomplete);
                case OFFLINE:
                    return RamblerText.format(context, R.string.rambler_err_offline, service);
                case TIMEOUT:
                    return RamblerText.format(context, R.string.rambler_err_timeout, service);
                case BAD_KEY:
                    return RamblerText.format(context, R.string.rambler_err_key, service);
                case RATE_LIMIT:
                    return RamblerText.format(context, R.string.rambler_err_rate, service);
                case BAD_MODEL:
                    return RamblerText.format(context, R.string.rambler_err_model, service);
                case TOO_LONG:
                    return RamblerText.format(context, R.string.rambler_err_too_long, service);
                case EMPTY:
                    return RamblerText.format(context, R.string.rambler_err_empty, service);
                default:
                    return RamblerText.format(context, R.string.rambler_err_other, service);
            }
        }
    }

    private enum JobState { RECORDING, SENDING, DONE, FAILED }

    /** One recording. A paused dictation has one for each part. */
    private static final class Job {
        final Session session;
        final Object host;
        final RamblerOggAudio.PacketReader reader = new RamblerOggAudio.PacketReader();
        ByteArrayOutputStream audio = new ByteArrayOutputStream();
        JobState state = JobState.RECORDING;
        String text = "";
        Problem problem;
        /** Gemini wrote nothing, and the recording itself shows that nobody spoke. */
        boolean silent;

        boolean previewOn;
        boolean previewBusy;
        long previewSessionId;
        long previewAskedAtMs;
        int previewSettledTo;
        String previewSettled = "";

        Job(Session session, Object host) {
            this.session = session;
            this.host = host;
        }

        void fail(Problem why) {
            state = JobState.FAILED;
            problem = why;
            audio = null;
        }
    }

    private static final class Session {
        final Context context;
        final boolean forDictation;
        final String model;
        final List<Job> jobs = new ArrayList<>();
        long recordedAtMs = SystemClock.elapsedRealtime();
        /** The wait is over: Google's result goes on, with or without Gemini's words. */
        boolean settled;
        private List<String> keys;
        final List<String> languageCodes;
        private List<String> vocabulary;
        private RamblerSoundsLike corrections = RamblerSoundsLike.NONE;

        Session(Context context, boolean forDictation) {
            this.context = context;
            this.forDictation = forDictation;
            this.model = RamblerGeminiTranscriptSettings.readModel(context);
            this.languageCodes = RamblerGeminiLanguages.forRequest(
                    context, RamblerGeminiTranscriptSettings.readLanguage(context));
        }

        /** Slow, because it decrypts the keys. Only for worker threads. */
        synchronized List<String> keys() {
            if (keys == null) {
                keys = RamblerGeminiTranscribeClient.readKeys(context);
            }
            return keys;
        }

        synchronized List<String> vocabulary() {
            if (vocabulary == null) {
                List<String> words = RamblerEnhancementsSettings.readUseDictionaryWords(context)
                        ? RamblerMuseStatsBridge.readWords(context)
                        : null;
                if (words == null) {
                    words = Collections.emptyList();
                }
                List<RamblerGeminiVocabulary.Term> terms =
                        RamblerGeminiVocabulary.enabled(RamblerGeminiVocabulary.read(context));
                corrections = new RamblerSoundsLike(terms, words);
                vocabulary = RamblerGeminiVocabulary.forRequest(terms, words);
            }
            return vocabulary;
        }

        /** Asks Gemini and puts the user's terms where it wrote one of their other spellings. */
        CallResult transcribe(List<String> keys, byte[] audio) {
            CallResult result = RamblerGeminiTranscribeClient.transcribe(
                    keys, model, audio, vocabulary(), languageCodes);
            if (!result.success) {
                return result;
            }
            RamblerSoundsLike fixes;
            synchronized (this) {
                fixes = corrections;
            }
            return CallResult.ok(fixes.apply(result.text), result.httpCode, result.elapsedMs);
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
            return forDictation && !settled && has(JobState.SENDING) && !has(JobState.RECORDING);
        }
    }

    /** Google's result while Gemini is still working. */
    private static final class Held {
        final Session session;
        final Runnable deliver;
        final Runnable onTimeout = RamblerGeminiTranscript::releaseHeld;

        Held(Session session, Runnable deliver) {
            this.session = session;
            this.deliver = deliver;
        }
    }

    /** Guards everything below. Never held while calling a class that has a lock too. */
    private static final Object LOCK = new Object();
    private static final Handler MAIN = new Handler(Looper.getMainLooper());
    private static final Executor WORKERS = newWorkers();

    private static volatile Executor executor = WORKERS;
    private static Session current;
    private static Held held;
    private static boolean dismissalDeferred;

    private RamblerGeminiTranscript() {
    }

    private static ExecutorService newWorkers() {
        ThreadPoolExecutor pool = new ThreadPoolExecutor(
                3, 3, 30, TimeUnit.SECONDS, new LinkedBlockingQueue<>(), task -> {
            Thread thread = new Thread(task, "rambler-gemini-transcript");
            thread.setDaemon(true);
            return thread;
        });
        pool.allowCoreThreadTimeOut(true);
        return pool;
    }

    static void resetForTesting(Executor testExecutor) {
        synchronized (LOCK) {
            if (held != null) {
                MAIN.removeCallbacks(held.onTimeout);
            }
            current = null;
            held = null;
            dismissalDeferred = false;
        }
        executor = testExecutor == null ? WORKERS : testExecutor;
    }

    // ---- Recording ----

    /** A recording is about to start. */
    static void onRecordingStarting(RamblerLivePreviewRuntime.S3Host host) {
        RamblerTinyAsrRuntime.onRecordingStarting(host);
        try {
            if (!host.ramblerLivePreviewIsJetson()) {
                return;
            }
            releaseHeld();
            Context context = host.ramblerLivePreviewS3Context();
            if (RamblerTinyAsrRuntime.isActiveForDictation(context)
                    || RamblerTinyAsrRuntime.isActiveForPreview(context)) {
                synchronized (LOCK) {
                    current = null;
                }
                return;
            }
            boolean continues = RamblerPauseResumeRuntime.isSessionActive();
            boolean allowed = mayRecordInCurrentField();
            synchronized (LOCK) {
                if (continues) {
                    // Gemini needs every part, or its text would lose words. One part it may not
                    // hear leaves the whole dictation to Google.
                    if (!allowed) {
                        current = null;
                    } else if (current != null) {
                        addJob(current, host);
                    }
                    return;
                }
                current = null;
            }
            if (context == null) {
                return;
            }
            boolean forDictation = RamblerDynamicConfig.FEATURE_PRODUCTIVITY_TOOLS
                    && RamblerGeminiTranscriptSettings.readForDictation(context);
            boolean forPreview = RamblerGeminiTranscriptSettings.readForPreview(context)
                    && RamblerLivePreviewRuntime.isEnabled(context);
            if (!(forDictation || forPreview)) {
                return;
            }
            if (!allowed) {
                return;
            }
            Session session = new Session(context, forDictation);
            synchronized (LOCK) {
                current = session;
                addJob(session, host).previewOn = forPreview;
            }
        } catch (Throwable err) {
            RamblerLog.w(TAG, "Could not start", err);
        }
    }

    /** The user can change fields while paused, so this is asked for each part. */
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

    static void onAudioPacket(Object host, Object packet) {
        RamblerTinyAsrRuntime.onAudioPacket(host, packet);
        try {
            Job job;
            synchronized (LOCK) {
                job = recordingOf(host);
                if (job == null || job.reader.failed()) {
                    return;
                }
                byte[] sound = job.reader.read(packet);
                if (sound.length == 0) {
                    return;
                }
                if (job.audio.size() + sound.length > RamblerGeminiTranscribeClient.MAX_AUDIO_BYTES) {
                    job.fail(Problem.TOO_LONG);
                    return;
                }
                job.audio.write(sound, 0, sound.length);
            }
            askForPreview(job);
        } catch (Throwable err) {
            RamblerLog.w(TAG, "Could not copy a sound packet", err);
        }
    }

    /** All sound of this recording was sent. */
    static void onRecordingEnded(Object host) {
        RamblerTinyAsrRuntime.onRecordingEnded(host);
        Job job;
        byte[] audio;
        synchronized (LOCK) {
            job = recordingOf(host);
            if (job == null) {
                return;
            }
            audio = job.audio.toByteArray();
            job.audio = null;
            if (!job.session.forDictation) {
                job.state = JobState.DONE;
                return;
            }
            if (!RamblerOggAudio.isOgg(audio)) {
                RamblerLog.w(TAG, "No usable sound in the packets");
                job.fail(Problem.NO_AUDIO);
                return;
            }
            job.state = JobState.SENDING;
            job.session.recordedAtMs = SystemClock.elapsedRealtime();
        }
        executor.execute(() -> transcribe(job, audio));
    }

    /** The connection closed. Without an end before it, the recording was cut off. */
    static void onConnectionClosed(Object host) {
        RamblerTinyAsrRuntime.onConnectionClosed(host);
        synchronized (LOCK) {
            Job job = recordingOf(host);
            if (job != null) {
                job.fail(Problem.NO_AUDIO);
            }
        }
    }

    private static void transcribe(Job job, byte[] audio) {
        Session session = job.session;
        CallResult result = null;
        Problem problem;
        try {
            List<String> keys = session.keys();
            if (keys.isEmpty()) {
                problem = Problem.NO_KEY;
            } else {
                result = session.transcribe(keys, audio);
                problem = result.success ? null : Problem.of(result);
            }
        } catch (Throwable err) {
            RamblerLog.w(TAG, "Transcription failed: " + err.getClass().getSimpleName());
            problem = Problem.OTHER;
        }
        boolean silent = problem == Problem.EMPTY && RamblerOggAudio.hasNoSpeech(audio);
        boolean finished;
        synchronized (LOCK) {
            if (job.state != JobState.SENDING) {
                return;
            }
            job.silent = silent;
            if (problem == null) {
                job.state = JobState.DONE;
                job.text = result.text;
            } else {
                job.fail(problem);
            }
            finished = session == current && !session.has(JobState.SENDING);
        }
        RamblerLog.i(TAG, "Transcript: " + (problem == null ? "ok" : problem.name())
                + (result == null ? "" : " http=" + result.httpCode + " ms=" + result.elapsedMs)
                + " bytes=" + audio.length);
        if (finished) {
            MAIN.post(() -> onSessionReady(session));
        }
    }

    private static void onSessionReady(Session session) {
        synchronized (LOCK) {
            if (session != current || session.has(JobState.SENDING)) {
                return;
            }
        }
        releaseHeld();
        finishDeferredDismissal();
    }

    // ---- Google's result ----

    /** Keeps Google's result until Gemini has answered. False when there is nothing to wait for. */
    static boolean holdFinal(
            RamblerRotationRuntime.Host host, Object result, Object mode, String extra) {
        if (RamblerTinyAsrRuntime.holdFinal(host, result, mode, extra)) {
            return true;
        }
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
            // applyFinal takes the session, so Gboard didn't insert anything.
            RamblerLog.w(TAG, "Gboard did not insert the result after the wait");
            saveToHistory(session.context, RamblerTextPipeline.activeEditorInfoOrNull(), googleText);
        });
    }

    /** Runs the delivery of a paused dictation once Gemini has answered. Call on the main thread. */
    static void whenReady(Runnable deliver) {
        if (RamblerTinyAsrRuntime.whenReady(deliver)) {
            return;
        }
        if (!hold(deliver)) {
            deliver.run();
        }
    }

    private static boolean hold(Runnable deliver) {
        Held replaced;
        Held next;
        int waitMs;
        synchronized (LOCK) {
            if (current == null || !current.isWaiting()) {
                return false;
            }
            waitMs = RamblerGeminiTranscriptSettings.readWaitSeconds(current.context) * 1_000;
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

    /** Lets a held result go on now, with Gemini's words only if they are here already. */
    static void releaseHeld() {
        RamblerTinyAsrRuntime.releaseHeld();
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
            RamblerLog.w(TAG, "Could not deliver the held result", err);
        }
        finishDeferredDismissal();
    }

    /** Called when Gboard starts a dictation. Leaves the recording that belongs to it alone. */
    static void onDictationStarted() {
        RamblerTinyAsrRuntime.onDictationStarted();
        releaseHeld();
        boolean paused = RamblerPauseResumeRuntime.isSessionActive();
        synchronized (LOCK) {
            if (!paused && current != null && !current.has(JobState.RECORDING)) {
                current = null;
            }
        }
    }

    /** The user threw the dictation away. */
    static void onDictationAborted() {
        RamblerTinyAsrRuntime.onDictationAborted();
        if (RamblerPauseResumeRuntime.isSessionActive()) {
            return;
        }
        synchronized (LOCK) {
            if (held != null) {
                MAIN.removeCallbacks(held.onTimeout);
            }
            held = null;
            current = null;
        }
        finishDeferredDismissal();
    }

    // ---- Inserting ----

    static final class Outcome {
        final String text;
        /** Gemini failed and the user doesn't want Google's words instead. */
        final boolean withheld;

        private Outcome(String text, boolean withheld) {
            this.text = text;
            this.withheld = withheld;
        }

        static Outcome unchanged(String raw) {
            return new Outcome(raw, false);
        }

        static Outcome replaced(String text) {
            return new Outcome(text, false);
        }

        static Outcome withheld(String text) {
            return new Outcome(text, true);
        }
    }

    /** Gboard is about to insert {@code raw}. Returns the text to insert instead. */
    static Outcome applyFinal(Context context, Object pcn, EditorInfo editor, String raw) {
        Outcome tinyAsr = RamblerTinyAsrRuntime.applyFinal(context, pcn, editor, raw);
        if (tinyAsr != null) {
            return tinyAsr;
        }
        Outcome unchanged = new Outcome(raw, false);
        Session session;
        List<String> parts = new ArrayList<>();
        Problem problem = null;
        synchronized (LOCK) {
            session = current;
            if (session == null || !session.forDictation || session.has(JobState.RECORDING)) {
                return unchanged;
            }
            current = null;
            for (Job job : session.jobs) {
                if (job.state == JobState.DONE) {
                    parts.add(job.text);
                }
            }
            for (Job job : session.jobs) {
                boolean leaveOut = job.silent && !parts.isEmpty();
                if (job.state != JobState.DONE && !leaveOut && problem == null) {
                    problem = job.state == JobState.FAILED ? job.problem : Problem.LATE;
                }
            }
        }
        if (raw.trim().isEmpty()) {
            return unchanged;
        }
        boolean appendOnly = RamblerFlagRuntime.isAppendOnlyEnabled();
        RamblerTranscriptMerge.Field field = appendOnly
                ? RamblerTranscriptMerge.Field.UNKNOWN
                : readField(pcn);
        if (problem == null) {
            String merged = RamblerTranscriptMerge.replaceWords(
                    raw, RamblerPauseResumeRuntime.joinSegments(parts, null), appendOnly, field);
            if (merged == null) {
                RamblerGeminiTranscriptSettings.writeProblem(context, Problem.NOT_DICTATION);
                return unchanged;
            }
            RamblerGeminiTranscriptSettings.writeUsed(
                    context, SystemClock.elapsedRealtime() - session.recordedAtMs);
            return new Outcome(merged, false);
        }

        RamblerGeminiTranscriptSettings.writeProblem(context, problem);
        if (RamblerGeminiTranscriptSettings.readFallback(context)) {
            show(context, R.string.rambler_gt_err_kept, problem);
            return unchanged;
        }
        String without = RamblerTranscriptMerge.replaceWords(raw, "", appendOnly, field);
        if (without == null) {
            show(context, R.string.rambler_gt_err_kept, problem);
            return unchanged;
        }
        saveToHistory(context, editor, raw);
        show(context, R.string.rambler_gt_err_withheld, problem);
        return new Outcome(without, true);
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

    // ---- Live preview ----

    /** True while the preview should stay up, because the result is not in the field yet. */
    static boolean deferPreviewDismissal() {
        if (RamblerTinyAsrRuntime.deferPreviewDismissal()) {
            return true;
        }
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
        }, RamblerGeminiTranscriptSettings.readWaitSeconds(session.context) * 1_000L);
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

    private static void askForPreview(Job job) {
        long previewSessionId;
        synchronized (LOCK) {
            if (!job.previewOn) {
                return;
            }
            previewSessionId = job.previewSessionId;
        }
        long now = SystemClock.elapsedRealtime();
        if (previewSessionId == 0) {
            previewSessionId = RamblerLivePreviewRuntime.claimForGemini();
            synchronized (LOCK) {
                job.previewSessionId = previewSessionId;
                job.previewAskedAtMs = now;
            }
            return;
        }
        byte[] excerpt;
        int to;
        long excerptMs;
        synchronized (LOCK) {
            if (job.previewBusy || job.audio == null
                    || now - job.previewAskedAtMs < PREVIEW_INTERVAL_MS) {
                return;
            }
            byte[] audio = job.audio.toByteArray();
            int header = RamblerOggAudio.headerEnd(audio);
            to = RamblerOggAudio.wholePagesEnd(audio);
            job.previewAskedAtMs = now;
            if (header > 0 && to <= Math.max(header, job.previewSettledTo)) {
                return;
            }
            excerptMs = header < 0 ? 0
                    : RamblerOggAudio.durationMs(audio, job.previewSettledTo, to);
            excerpt = header < 0 ? null
                    : RamblerOggAudio.excerpt(audio, header, job.previewSettledTo, to);
            job.previewBusy = true;
        }
        if (excerpt == null) {
            finishPreview(job, null, 0, 0);
            return;
        }
        executor.execute(() -> {
            CallResult result = null;
            try {
                List<String> keys = job.session.keys();
                if (!keys.isEmpty()) {
                    result = job.session.transcribe(keys, excerpt);
                }
            } catch (Throwable err) {
                RamblerLog.w(TAG, "Preview failed: " + err.getClass().getSimpleName());
            }
            finishPreview(job, result, to, excerptMs);
        });
    }

    private static void finishPreview(Job job, CallResult result, int to, long excerptMs) {
        // Silence is a normal answer while the user is still thinking.
        boolean silent = result != null && !result.success
                && RamblerByokError.classify(result) == RamblerByokError.Kind.EMPTY;
        boolean failed = result == null || !(result.success || silent);
        String settled;
        String partial;
        long previewSessionId;
        synchronized (LOCK) {
            job.previewBusy = false;
            previewSessionId = job.previewSessionId;
            String words = failed || silent ? "" : result.text;
            if (failed) {
                job.previewOn = false;
            } else if (excerptMs >= PREVIEW_SETTLED_AFTER_MS) {
                job.previewSettledTo = to;
                job.previewSettled = (job.previewSettled + " " + words).trim();
                words = "";
            }
            settled = job.previewSettled;
            partial = words;
        }
        if (failed) {
            RamblerLog.w(TAG, "Preview stopped: "
                    + (result == null ? "not available" : Problem.of(result).name()));
            RamblerLivePreviewRuntime.returnToGoogle(previewSessionId,
                    RamblerGeminiTranscriptSettings.readFallback(job.session.context));
        } else {
            RamblerLivePreviewRuntime.showFromGemini(previewSessionId, settled, partial);
        }
    }
}

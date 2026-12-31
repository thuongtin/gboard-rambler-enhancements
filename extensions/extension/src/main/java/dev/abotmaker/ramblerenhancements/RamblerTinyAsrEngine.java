package dev.abotmaker.ramblerenhancements;

import android.content.Context;
import android.os.Handler;
import android.os.HandlerThread;
import android.os.Process;
import android.os.SystemClock;

import java.io.File;
import java.util.List;

/**
 * Single-threaded owner of Telegram TinyASR native handles.
 *
 * <p>All native calls execute sequentially on one dedicated thread pinned to big cores (clamped
 * to 1..4 threads), matching Keyless's {@code Speech.kt}. Loaded models are cached across
 * dictations and unloaded automatically after 5 minutes of inactivity to release ~120 MB RAM.</p>
 */
final class RamblerTinyAsrEngine {
    private static final String TAG = "RamblerTinyAsrEngine";
    static final int BEAM_WIDTH = 4;
    static final int MAX_CONTEXT_WORDS = 64;
    private static final int DETECT_AFTER_SAMPLES = 4 * RamblerTinyAsrAudio.TARGET_SAMPLE_RATE;
    private static final int DETECT_BY_SAMPLES = 8 * RamblerTinyAsrAudio.TARGET_SAMPLE_RATE;
    private static final float DETECT_CONFIDENCE = 0.8f;
    private static final long IDLE_UNLOAD_MS = 5 * 60_000L;

    interface PreviewCallback {
        void onPreview(String text);
    }

    interface ErrorCallback {
        void onError(RamblerTinyAsrRuntime.Problem problem);
    }

    interface DoneCallback {
        void onDone(Outcome outcome);
    }

    static final class Outcome {
        final boolean success;
        final String text;
        final String lang;
        final long elapsedMs;
        final RamblerTinyAsrRuntime.Problem problem;

        private Outcome(
                boolean success,
                String text,
                String lang,
                long elapsedMs,
                RamblerTinyAsrRuntime.Problem problem) {
            this.success = success;
            this.text = text == null ? "" : text;
            this.lang = lang == null ? "" : lang;
            this.elapsedMs = elapsedMs;
            this.problem = problem;
        }

        static Outcome ok(String text, String lang, long elapsedMs) {
            return new Outcome(true, text, lang, elapsedMs, null);
        }

        static Outcome fail(RamblerTinyAsrRuntime.Problem problem, long elapsedMs) {
            return new Outcome(false, "", "", elapsedMs, problem);
        }
    }

    static final class Take {
        final Context context;
        final String explicitLang;
        final List<String> candidates;
        final String[] contextWords;
        final boolean livePreview;
        final PreviewCallback previewCallback;
        final ErrorCallback errorCallback;

        String resolvedLang;
        long handle;
        float[] heldAudio = new float[0];
        int heldNextThreshold = DETECT_AFTER_SAMPLES;
        long startedAtMs;
        long totalSamples;
        String lastPreview = "";
        RamblerTinyAsrRuntime.Problem problem;
        volatile boolean finished;

        Take(
                Context context,
                String explicitLang,
                List<String> candidates,
                List<String> contextWords,
                boolean livePreview,
                PreviewCallback previewCallback,
                ErrorCallback errorCallback) {
            this.context = context;
            this.explicitLang = explicitLang;
            this.candidates = candidates;
            this.contextWords = trimContextWords(contextWords);
            this.livePreview = livePreview;
            this.previewCallback = previewCallback;
            this.errorCallback = errorCallback;
            this.startedAtMs = SystemClock.elapsedRealtime();
        }

        void fail(RamblerTinyAsrRuntime.Problem why) {
            if (problem != null) {
                return;
            }
            problem = why;
            if (errorCallback != null) {
                try {
                    errorCallback.onError(why);
                } catch (Throwable ignored) {
                }
            }
        }
    }

    interface WorkRunner {
        void post(Runnable task);

        void postDelayed(Runnable task, long delayMs);

        void removeCallbacks(Runnable task);
    }

    private static final Object INIT_LOCK = new Object();
    private static volatile WorkRunner runner;

    // Touched strictly on the engine worker thread (or synchronously under test runner).
    private static int threads = 2;
    private static boolean pinned;
    private static long engineHandle;
    private static String loadedPackId;
    private static long detectorHandle;
    private static Take activeTake;

    private static final Runnable IDLE_UNLOAD = () -> {
        if (activeTake == null) {
            dropHandlesLocked();
        }
    };

    private RamblerTinyAsrEngine() {
    }

    static void resetForTesting(WorkRunner testRunner) {
        synchronized (INIT_LOCK) {
            if (runner != null) {
                runner.removeCallbacks(IDLE_UNLOAD);
            }
            dropHandlesLocked();
            activeTake = null;
            pinned = false;
            threads = 2;
            runner = testRunner;
        }
    }

    private static WorkRunner work() {
        WorkRunner current = runner;
        if (current != null) {
            return current;
        }
        synchronized (INIT_LOCK) {
            if (runner == null) {
                HandlerThread thread = new HandlerThread(
                        "rambler-tinyasr-engine", Process.THREAD_PRIORITY_DISPLAY);
                thread.start();
                final Handler handler = new Handler(thread.getLooper());
                runner = new WorkRunner() {
                    @Override
                    public void post(Runnable task) {
                        handler.post(task);
                    }

                    @Override
                    public void postDelayed(Runnable task, long delayMs) {
                        handler.postDelayed(task, delayMs);
                    }

                    @Override
                    public void removeCallbacks(Runnable task) {
                        handler.removeCallbacks(task);
                    }
                };
            }
            return runner;
        }
    }

    static void forgetPack(String packId) {
        if (packId == null) {
            return;
        }
        work().post(() -> {
            if (activeTake == null && packId.equals(loadedPackId)) {
                dropHandlesLocked();
            }
        });
    }

    static void unloadAll() {
        work().post(() -> {
            if (activeTake == null) {
                dropHandlesLocked();
            }
        });
    }

    static void begin(Take take) {
        WorkRunner w = work();
        w.removeCallbacks(IDLE_UNLOAD);
        w.post(() -> {
            ensurePinned();
            if (activeTake != null && activeTake != take) {
                closeTake(activeTake);
            }
            activeTake = take;
            if (!RamblerTinyAsrNative.isAvailable()) {
                take.fail(RamblerTinyAsrRuntime.Problem.NO_NATIVE_LIB);
                return;
            }
            if (take.candidates.isEmpty()
                    || !RamblerTinyAsrModels.isSupportInstalled(
                            take.context, RamblerTinyAsrModels.VAD_MODEL)) {
                take.fail(RamblerTinyAsrRuntime.Problem.MODEL_MISSING);
                return;
            }
            try {
                if (take.explicitLang != null) {
                    openDictation(take, take.explicitLang);
                } else {
                    ensureDetectorLoaded(take.context);
                }
            } catch (Throwable err) {
                RamblerLog.w(TAG, "TinyASR begin failed: " + err.getMessage());
                take.fail(RamblerTinyAsrRuntime.Problem.INFERENCE_ERROR);
            }
        });
    }

    static void feed(Take take, float[] pcm16k) {
        if (take == null || take.finished || pcm16k == null || pcm16k.length == 0) {
            return;
        }
        work().post(() -> {
            if (activeTake != take || take.problem != null) {
                return;
            }
            take.totalSamples += pcm16k.length;
            try {
                if (take.handle == 0L) {
                    take.heldAudio = concat(take.heldAudio, pcm16k);
                    if (take.heldAudio.length >= take.heldNextThreshold) {
                        decideLanguage(take, false);
                    }
                } else {
                    pushAudio(take, pcm16k);
                }
            } catch (Throwable err) {
                RamblerLog.w(TAG, "TinyASR feed failed: " + err.getMessage());
                take.fail(RamblerTinyAsrRuntime.Problem.INFERENCE_ERROR);
            }
        });
    }

    static void finish(Take take, DoneCallback callback) {
        if (take == null) {
            return;
        }
        take.finished = true;
        work().post(() -> {
            long elapsedMs = Math.max(0L, SystemClock.elapsedRealtime() - take.startedAtMs);
            Outcome outcome;
            try {
                if (take.problem != null) {
                    outcome = Outcome.fail(take.problem, elapsedMs);
                } else if (take.totalSamples == 0L) {
                    outcome = Outcome.fail(RamblerTinyAsrRuntime.Problem.NO_AUDIO, elapsedMs);
                } else {
                    if (take.handle == 0L && take.heldAudio.length > 0) {
                        decideLanguage(take, true);
                    }
                    if (take.handle == 0L) {
                        outcome = Outcome.fail(RamblerTinyAsrRuntime.Problem.EMPTY, elapsedMs);
                    } else {
                        long handle = take.handle;
                        take.handle = 0L; // Freed by native finish() even on error.
                        String text = RamblerTinyAsrNative.backend().finish(handle);
                        String lang = take.resolvedLang != null
                                ? take.resolvedLang : take.candidates.get(0);
                        elapsedMs = Math.max(0L, SystemClock.elapsedRealtime() - take.startedAtMs);
                        if (text == null || text.trim().isEmpty()) {
                            outcome = Outcome.fail(RamblerTinyAsrRuntime.Problem.EMPTY, elapsedMs);
                        } else {
                            outcome = Outcome.ok(text.trim(), lang, elapsedMs);
                        }
                    }
                }
            } catch (Throwable err) {
                RamblerLog.w(TAG, "TinyASR finish failed: " + err.getMessage());
                outcome = Outcome.fail(
                        RamblerTinyAsrRuntime.Problem.INFERENCE_ERROR,
                        Math.max(0L, SystemClock.elapsedRealtime() - take.startedAtMs));
            } finally {
                closeTake(take);
            }
            if (callback != null) {
                callback.onDone(outcome);
            }
        });
    }

    static void cancel(Take take) {
        if (take == null) {
            return;
        }
        take.finished = true;
        work().post(() -> closeTake(take));
    }

    private static void ensurePinned() {
        if (!pinned && RamblerTinyAsrNative.isAvailable()) {
            pinned = true;
            int bigCores = RamblerTinyAsrNative.backend().pinThread();
            threads = Math.max(1, Math.min(4, bigCores));
        }
    }

    private static void ensureDetectorLoaded(Context context) {
        if (detectorHandle != 0L) {
            return;
        }
        File lidFile = RamblerTinyAsrModels.supportFile(context, RamblerTinyAsrModels.LID_MODEL);
        File vadFile = RamblerTinyAsrModels.supportFile(context, RamblerTinyAsrModels.VAD_MODEL);
        if (!lidFile.isFile() || !vadFile.isFile()) {
            return;
        }
        detectorHandle = RamblerTinyAsrNative.backend().loadDetector(
                lidFile.getAbsolutePath(), vadFile.getAbsolutePath(), threads);
    }

    private static long ensureEngineLoaded(Context context, String lang) {
        RamblerTinyAsrModels.Pack pack = RamblerTinyAsrModels.packForLanguage(lang);
        if (pack == null || !RamblerTinyAsrModels.isRuntimeReadyForPack(context, pack.id)) {
            throw new IllegalStateException("Pack not installed for language: " + lang);
        }
        if (engineHandle != 0L && pack.id.equals(loadedPackId)) {
            return engineHandle;
        }
        if (engineHandle != 0L) {
            RamblerTinyAsrNative.backend().free(engineHandle);
            engineHandle = 0L;
            loadedPackId = null;
        }
        File asrFile = RamblerTinyAsrModels.packFile(context, pack.id);
        File vadFile = RamblerTinyAsrModels.supportFile(context, RamblerTinyAsrModels.VAD_MODEL);
        File paraFile = RamblerTinyAsrModels.supportFile(context, RamblerTinyAsrModels.PARA_MODEL);
        String paraPath = paraFile.isFile() && paraFile.length() > 0L
                ? paraFile.getAbsolutePath() : null;
        long t0 = SystemClock.elapsedRealtime();
        engineHandle = RamblerTinyAsrNative.backend().load(
                asrFile.getAbsolutePath(), vadFile.getAbsolutePath(), paraPath, threads);
        loadedPackId = pack.id;
        RamblerLog.i(TAG, "Loaded TinyASR pack " + pack.id + " in "
                + (SystemClock.elapsedRealtime() - t0) + "ms (" + threads + " threads)");
        return engineHandle;
    }

    private static void openDictation(Take take, String lang) {
        long eng = ensureEngineLoaded(take.context, lang);
        take.resolvedLang = lang;
        take.handle = RamblerTinyAsrNative.backend().start(
                eng, lang, take.contextWords, BEAM_WIDTH, take.livePreview);
    }

    private static void pushAudio(Take take, float[] pcm) {
        String preview = RamblerTinyAsrNative.backend().push(take.handle, pcm, pcm.length);
        if (take.livePreview && preview != null && !preview.equals(take.lastPreview)) {
            take.lastPreview = preview;
            if (!take.finished && take.previewCallback != null) {
                take.previewCallback.onPreview(preview);
            }
        }
    }

    private static void decideLanguage(Take take, boolean force) {
        String chosen = null;
        if (detectorHandle != 0L && take.candidates.size() > 1) {
            float[] prob = new float[1];
            String detected = RamblerTinyAsrNative.backend().detect(
                    detectorHandle,
                    take.heldAudio,
                    take.heldAudio.length,
                    take.candidates.toArray(new String[0]),
                    prob);
            if (!force && (detected == null
                    || (prob[0] < DETECT_CONFIDENCE && take.heldAudio.length < DETECT_BY_SAMPLES))) {
                take.heldNextThreshold = take.heldAudio.length + RamblerTinyAsrAudio.TARGET_SAMPLE_RATE;
                return;
            }
            chosen = detected;
        } else if (force || take.candidates.size() == 1) {
            chosen = take.candidates.get(0);
        }
        if (chosen == null) {
            if (!force) {
                return;
            }
            chosen = take.candidates.get(0);
        }
        openDictation(take, chosen);
        float[] buffered = take.heldAudio;
        take.heldAudio = new float[0];
        if (buffered.length > 0) {
            pushAudio(take, buffered);
        }
    }

    private static void closeTake(Take take) {
        if (take.handle != 0L) {
            try {
                RamblerTinyAsrNative.backend().cancel(take.handle);
            } catch (Throwable ignored) {
            }
            take.handle = 0L;
        }
        take.heldAudio = new float[0];
        if (activeTake == take) {
            activeTake = null;
        }
        scheduleIdleUnload();
    }

    private static void scheduleIdleUnload() {
        WorkRunner w = runner;
        if (w != null) {
            w.removeCallbacks(IDLE_UNLOAD);
            w.postDelayed(IDLE_UNLOAD, IDLE_UNLOAD_MS);
        }
    }

    private static void dropHandlesLocked() {
        if (engineHandle != 0L) {
            try {
                RamblerTinyAsrNative.backend().free(engineHandle);
            } catch (Throwable ignored) {
            }
            engineHandle = 0L;
            loadedPackId = null;
        }
        if (detectorHandle != 0L) {
            try {
                RamblerTinyAsrNative.backend().freeDetector(detectorHandle);
            } catch (Throwable ignored) {
            }
            detectorHandle = 0L;
        }
    }

    static String[] trimContextWords(List<String> words) {
        if (words == null || words.isEmpty()) {
            return new String[0];
        }
        int limit = Math.min(words.size(), MAX_CONTEXT_WORDS);
        String[] out = new String[limit];
        for (int i = 0; i < limit; i++) {
            out[i] = words.get(i);
        }
        return out;
    }

    private static float[] concat(float[] a, float[] b) {
        if (a.length == 0) {
            return b;
        }
        float[] combined = new float[a.length + b.length];
        System.arraycopy(a, 0, combined, 0, a.length);
        System.arraycopy(b, 0, combined, a.length, b.length);
        return combined;
    }
}

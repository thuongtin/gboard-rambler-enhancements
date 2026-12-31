package dev.abotmaker.ramblerenhancements;

/**
 * JNI bridge to the bundled Telegram TinyASR native engine ({@code libtinyasr_rambler.so}).
 *
 * <p>Loading is guarded so missing ABIs or root-mount installs (where injected APK native libs
 * cannot be resolved) degrade cleanly with {@link #isAvailable()} returning {@code false} instead
 * of crashing Gboard.</p>
 */
public final class RamblerTinyAsrNative {
    static final String LIBRARY_NAME = "tinyasr_rambler";

    /** Testable native engine surface mirroring the Rust JNI functions. */
    interface Backend {
        boolean isAvailable();

        String loadError();

        int version();

        int pinThread();

        long load(String asrPath, String vadPath, String paraPath, int threads);

        void free(long engine);

        long start(long engine, String lang, String[] words, int beam, boolean live);

        String push(long dictation, float[] pcm, int count);

        String finish(long dictation);

        void cancel(long dictation);

        long loadDetector(String modelPath, String vadPath, int threads);

        void freeDetector(long detector);

        String detect(long detector, float[] pcm, int count, String[] candidates, float[] probOut);
    }

    private static final class JniBackend implements Backend {
        private volatile boolean attempted;
        private volatile boolean loaded;
        private volatile String error = "";

        private synchronized void ensureLoaded() {
            if (attempted) {
                return;
            }
            attempted = true;
            try {
                System.loadLibrary(LIBRARY_NAME);
                loaded = true;
                error = "";
            } catch (Throwable err) {
                loaded = false;
                error = err.getClass().getSimpleName()
                        + (err.getMessage() == null ? "" : ": " + err.getMessage());
            }
        }

        @Override
        public boolean isAvailable() {
            ensureLoaded();
            return loaded;
        }

        @Override
        public String loadError() {
            ensureLoaded();
            return error;
        }

        @Override
        public int version() {
            ensureLoaded();
            return loaded ? RamblerTinyAsrNative.version() : 0;
        }

        @Override
        public int pinThread() {
            ensureLoaded();
            return loaded ? RamblerTinyAsrNative.pinThread() : 1;
        }

        @Override
        public long load(String asrPath, String vadPath, String paraPath, int threads) {
            return RamblerTinyAsrNative.load(asrPath, vadPath, paraPath, threads);
        }

        @Override
        public void free(long engine) {
            RamblerTinyAsrNative.free(engine);
        }

        @Override
        public long start(long engine, String lang, String[] words, int beam, boolean live) {
            return RamblerTinyAsrNative.start(engine, lang, words, beam, live);
        }

        @Override
        public String push(long dictation, float[] pcm, int count) {
            return RamblerTinyAsrNative.push(dictation, pcm, count);
        }

        @Override
        public String finish(long dictation) {
            return RamblerTinyAsrNative.finish(dictation);
        }

        @Override
        public void cancel(long dictation) {
            RamblerTinyAsrNative.cancel(dictation);
        }

        @Override
        public long loadDetector(String modelPath, String vadPath, int threads) {
            return RamblerTinyAsrNative.loadDetector(modelPath, vadPath, threads);
        }

        @Override
        public void freeDetector(long detector) {
            RamblerTinyAsrNative.freeDetector(detector);
        }

        @Override
        public String detect(
                long detector, float[] pcm, int count, String[] candidates, float[] probOut) {
            return RamblerTinyAsrNative.detect(detector, pcm, count, candidates, probOut);
        }
    }

    private static final Backend DEFAULT_BACKEND = new JniBackend();
    private static volatile Backend backend = DEFAULT_BACKEND;

    private RamblerTinyAsrNative() {
    }

    static Backend backend() {
        return backend;
    }

    static void setBackendForTesting(Backend testBackend) {
        backend = testBackend == null ? DEFAULT_BACKEND : testBackend;
    }

    static boolean isAvailable() {
        return backend.isAvailable();
    }

    static String loadError() {
        return backend.loadError();
    }

    public static native int version();

    public static native int pinThread();

    public static native long load(String asrPath, String vadPath, String paraPath, int threads);

    public static native void free(long engine);

    public static native long start(
            long engine, String lang, String[] words, int beam, boolean live);

    public static native String push(long dictation, float[] pcm, int count);

    public static native String finish(long dictation);

    public static native void cancel(long dictation);

    public static native long loadDetector(String modelPath, String vadPath, int threads);

    public static native void freeDetector(long detector);

    public static native String detect(
            long detector, float[] pcm, int count, String[] candidates, float[] probOut);
}

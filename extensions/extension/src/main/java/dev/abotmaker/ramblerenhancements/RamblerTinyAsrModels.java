package dev.abotmaker.ramblerenhancements;

import android.content.Context;

import java.io.BufferedInputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.net.ConnectException;
import java.net.HttpURLConnection;
import java.net.SocketTimeoutException;
import java.net.URL;
import java.net.UnknownHostException;
import java.security.DigestInputStream;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.Executor;
import java.util.concurrent.Executors;
import java.util.zip.GZIPInputStream;

/**
 * Manages on-device Telegram TinyASR model packs and shared support models inside app-internal
 * storage ({@code filesDir/tinyasr_models}).
 *
 * <p>No model weights are bundled in git or in the Morphe {@code .mpp} package. Every file is
 * downloaded on demand from the pinned {@code TelegramMessenger/TinyASR} Hugging Face revision and
 * verified against its exact byte size and SHA-256 digest before atomic extraction.</p>
 */
final class RamblerTinyAsrModels {
    private static final String TAG = "RamblerTinyAsrModels";
    static final String MODEL_DIR_NAME = "tinyasr_models";
    static final String HF_REVISION = "0b8ad96c026b90e3d47e20fa2b3d7b0c87a68239";
    static final String BASE_URL =
            "https://huggingface.co/TelegramMessenger/TinyASR/resolve/" + HF_REVISION + "/models/";

    static final String PACK_VIETNAMESE = "vi";
    static final String PACK_ENGLISH = "en-ru-uk";

    static final SupportFile VAD_MODEL = new SupportFile(
            "silero_vad.onnx",
            "silero_vad.onnx.gz",
            1_936_861L,
            "4f4fd094f7d05a852d037c5c190c91fd2c0b87047f4f788da63ad7322e7fbc13");
    static final SupportFile PARA_MODEL = new SupportFile(
            "tinypar.tpar",
            "tinypar.tpar.gz",
            714_826L,
            "cc84c450dd4e4fd84932e09f1e4154cced22ce2026a2e949d26ceeca072a4d50");
    static final SupportFile LID_MODEL = new SupportFile(
            "tinylid.bin",
            "tinylid.bin.gz",
            3_877_996L,
            "40237963d6012b31ac8a62a3efe887f0a1a1a07ed6dd99bf0b3e48b739029876");

    static final class SupportFile {
        final String fileName;
        final String remoteName;
        final long compressedBytes;
        final String sha256;

        SupportFile(String fileName, String remoteName, long compressedBytes, String sha256) {
            this.fileName = fileName;
            this.remoteName = remoteName;
            this.compressedBytes = compressedBytes;
            this.sha256 = sha256;
        }

        String url() {
            return BASE_URL + remoteName;
        }
    }

    static final class Language {
        final String code;
        final String name;
        final String nativeName;

        Language(String code, String name, String nativeName) {
            this.code = code;
            this.name = name;
            this.nativeName = nativeName;
        }
    }

    static final class Pack {
        final String id;
        final long compressedBytes;
        final String sha256;
        final List<Language> languages;

        Pack(String id, long compressedBytes, String sha256, Language... languages) {
            this.id = id;
            this.compressedBytes = compressedBytes;
            this.sha256 = sha256;
            this.languages = Collections.unmodifiableList(Arrays.asList(languages));
        }

        String fileName() {
            return id + ".tzf";
        }

        String url() {
            return BASE_URL + id + ".tzf.gz";
        }

        boolean containsLanguage(String code) {
            if (code == null) {
                return false;
            }
            for (Language lang : languages) {
                if (lang.code.equalsIgnoreCase(code)) {
                    return true;
                }
            }
            return false;
        }

        String displaySummary() {
            StringBuilder sb = new StringBuilder();
            for (int i = 0; i < languages.size(); i++) {
                if (i > 0) {
                    sb.append(", ");
                }
                sb.append(languages.get(i).name);
            }
            return sb.toString();
        }
    }

    enum State {
        NOT_INSTALLED,
        DOWNLOADING,
        VERIFYING,
        INSTALLED,
        FAILED
    }

    enum DownloadError {
        NONE,
        OFFLINE,
        CORRUPT,
        LOW_SPACE,
        HTTP_ERROR,
        CANCELLED,
        IO_ERROR
    }

    static final class PackStatus {
        final String packId;
        final State state;
        final long downloadedBytes;
        final long totalBytes;
        final long diskBytes;
        final DownloadError error;

        PackStatus(
                String packId,
                State state,
                long downloadedBytes,
                long totalBytes,
                long diskBytes,
                DownloadError error) {
            this.packId = packId;
            this.state = state;
            this.downloadedBytes = downloadedBytes;
            this.totalBytes = totalBytes;
            this.diskBytes = diskBytes;
            this.error = error;
        }

        int progressPercent() {
            if (totalBytes <= 0L) {
                return 0;
            }
            return (int) Math.min(100L, Math.max(0L, (downloadedBytes * 100L) / totalBytes));
        }
    }

    interface Listener {
        void onModelsChanged(String packId, PackStatus status);
    }

    interface Transport {
        InputStream open(String url) throws IOException;
    }

    private static final Transport DEFAULT_TRANSPORT = url -> {
        HttpURLConnection conn = (HttpURLConnection) new URL(url).openConnection();
        conn.setConnectTimeout(15_000);
        conn.setReadTimeout(30_000);
        conn.setInstanceFollowRedirects(true);
        int code = conn.getResponseCode();
        if (code != HttpURLConnection.HTTP_OK) {
            conn.disconnect();
            throw new HttpStatusException(code);
        }
        return new HttpClosingInputStream(conn, conn.getInputStream());
    };

    private static final class HttpStatusException extends IOException {
        final int code;

        HttpStatusException(int code) {
            super("HTTP " + code);
            this.code = code;
        }
    }

    private static final class HttpClosingInputStream extends InputStream {
        private final HttpURLConnection conn;
        private final InputStream delegate;

        HttpClosingInputStream(HttpURLConnection conn, InputStream delegate) {
            this.conn = conn;
            this.delegate = delegate;
        }

        @Override
        public int read() throws IOException {
            return delegate.read();
        }

        @Override
        public int read(byte[] b, int off, int len) throws IOException {
            return delegate.read(b, off, len);
        }

        @Override
        public void close() throws IOException {
            try {
                delegate.close();
            } finally {
                conn.disconnect();
            }
        }
    }

    private static final class CancelledException extends IOException {
    }

    private static final class CorruptDownloadException extends IOException {
        CorruptDownloadException(String detail) {
            super(detail);
        }
    }

    /** Complete catalog of official Telegram TinyASR packs (Vietnamese & English first). */
    private static final List<Pack> CATALOG = buildCatalog();
    private static final Map<String, Pack> PACK_BY_ID = indexPacks(CATALOG);

    private static final Executor DEFAULT_EXECUTOR = Executors.newSingleThreadExecutor(r -> {
        Thread t = new Thread(r, "rambler-tinyasr-downloads");
        t.setDaemon(true);
        return t;
    });

    private static volatile Executor executor = DEFAULT_EXECUTOR;
    private static volatile Transport transport = DEFAULT_TRANSPORT;

    private static final ConcurrentHashMap<String, PackStatus> ACTIVE_STATUS =
            new ConcurrentHashMap<>();
    private static final ConcurrentHashMap<String, Boolean> CANCEL_FLAGS =
            new ConcurrentHashMap<>();
    private static final Set<String> ACTIVE_TEMP_FILES = ConcurrentHashMap.newKeySet();
    private static final CopyOnWriteArrayList<Listener> LISTENERS =
            new CopyOnWriteArrayList<>();

    private RamblerTinyAsrModels() {
    }

    static void resetForTesting(Executor testExecutor, Transport testTransport) {
        ACTIVE_STATUS.clear();
        CANCEL_FLAGS.clear();
        ACTIVE_TEMP_FILES.clear();
        LISTENERS.clear();
        executor = testExecutor == null ? DEFAULT_EXECUTOR : testExecutor;
        transport = testTransport == null ? DEFAULT_TRANSPORT : testTransport;
    }

    static void addListener(Listener listener) {
        if (listener != null) {
            LISTENERS.addIfAbsent(listener);
        }
    }

    static void removeListener(Listener listener) {
        if (listener != null) {
            LISTENERS.remove(listener);
        }
    }

    static List<Pack> allPacks() {
        return CATALOG;
    }

    static Pack packById(String id) {
        return id == null ? null : PACK_BY_ID.get(id);
    }

    static Pack packForLanguage(String langCode) {
        if (langCode == null || langCode.trim().isEmpty()) {
            return null;
        }
        String trimmed = langCode.trim();
        for (Pack pack : CATALOG) {
            if (pack.containsLanguage(trimmed)) {
                return pack;
            }
        }
        String base = trimmed.contains("-")
                ? trimmed.substring(0, trimmed.indexOf('-'))
                : (trimmed.contains("_") ? trimmed.substring(0, trimmed.indexOf('_')) : trimmed);
        for (Pack pack : CATALOG) {
            for (Language lang : pack.languages) {
                String langBase = lang.code.contains("-")
                        ? lang.code.substring(0, lang.code.indexOf('-'))
                        : (lang.code.contains("_")
                        ? lang.code.substring(0, lang.code.indexOf('_')) : lang.code);
                if (langBase.equalsIgnoreCase(base)) {
                    return pack;
                }
            }
        }
        return null;
    }

    static File modelDir(Context context) {
        File dir = new File(context.getFilesDir(), MODEL_DIR_NAME);
        if (!dir.exists()) {
            dir.mkdirs();
        }
        return dir;
    }

    static File packFile(Context context, String packId) {
        return new File(modelDir(context), packId + ".tzf");
    }

    static File supportFile(Context context, SupportFile support) {
        return new File(modelDir(context), support.fileName);
    }

    static boolean isSupportInstalled(Context context, SupportFile support) {
        File f = supportFile(context, support);
        return f.isFile() && f.length() > 0L;
    }

    static boolean isPackInstalled(Context context, String packId) {
        if (context == null || packId == null) {
            return false;
        }
        File f = packFile(context, packId);
        return f.isFile() && f.length() > 0L;
    }

    static boolean isRuntimeReadyForPack(Context context, String packId) {
        return isPackInstalled(context, packId) && isSupportInstalled(context, VAD_MODEL);
    }

    static List<Pack> installedPacks(Context context) {
        List<Pack> out = new ArrayList<>();
        if (context == null) {
            return out;
        }
        for (Pack pack : CATALOG) {
            if (isPackInstalled(context, pack.id)) {
                out.add(pack);
            }
        }
        return out;
    }

    static List<String> installedLanguageCodes(Context context) {
        List<String> codes = new ArrayList<>();
        for (Pack pack : installedPacks(context)) {
            for (Language lang : pack.languages) {
                codes.add(lang.code);
            }
        }
        return codes;
    }

    static long totalDiskBytes(Context context) {
        if (context == null) {
            return 0L;
        }
        File dir = new File(context.getFilesDir(), MODEL_DIR_NAME);
        File[] files = dir.listFiles();
        if (files == null) {
            return 0L;
        }
        long total = 0L;
        for (File file : files) {
            if (file.isFile() && !file.getName().endsWith(".part")) {
                total += file.length();
            }
        }
        return total;
    }

    static String formatBytes(long bytes) {
        if (bytes < 1024L) {
            return bytes + " B";
        }
        double kb = bytes / 1024.0;
        if (kb < 1024.0) {
            return String.format(Locale.US, "%.0f KB", kb);
        }
        double mb = kb / 1024.0;
        return String.format(Locale.US, "%.1f MB", mb);
    }

    static PackStatus statusOf(Context context, String packId) {
        PackStatus live = ACTIVE_STATUS.get(packId);
        if (live != null) {
            return live;
        }
        Pack pack = packById(packId);
        long total = pack == null ? 0L : pack.compressedBytes;
        File file = context == null ? null : packFile(context, packId);
        if (file != null && file.isFile() && file.length() > 0L) {
            return new PackStatus(
                    packId, State.INSTALLED, total, total, file.length(), DownloadError.NONE);
        }
        return new PackStatus(packId, State.NOT_INSTALLED, 0L, total, 0L, DownloadError.NONE);
    }

    static boolean hasActiveDownloads() {
        if (!ACTIVE_TEMP_FILES.isEmpty()) {
            return true;
        }
        for (PackStatus status : ACTIVE_STATUS.values()) {
            if (status.state == State.DOWNLOADING || status.state == State.VERIFYING) {
                return true;
            }
        }
        return false;
    }

    static void cleanupStalePartials(Context context) {
        if (context == null || hasActiveDownloads()) {
            return;
        }
        File dir = new File(context.getFilesDir(), MODEL_DIR_NAME);
        File[] parts = dir.listFiles((d, name) -> name.endsWith(".part"));
        if (parts != null) {
            for (File part : parts) {
                if (!ACTIVE_TEMP_FILES.contains(part.getName())) {
                    part.delete();
                }
            }
        }
    }

    /** Starts an asynchronous, SHA-256 verified download of a pack (plus required support models). */
    static boolean startDownload(Context context, String packId) {
        if (context == null) {
            return false;
        }
        final Pack pack = packById(packId);
        if (pack == null) {
            return false;
        }
        PackStatus existing = ACTIVE_STATUS.get(packId);
        if (existing != null
                && (existing.state == State.DOWNLOADING || existing.state == State.VERIFYING)) {
            return false;
        }
        final Context appCtx = context.getApplicationContext();
        CANCEL_FLAGS.remove(packId);
        long totalBytes = computeTotalDownloadBytes(appCtx, pack);
        updateStatus(new PackStatus(
                packId, State.DOWNLOADING, 0L, totalBytes, 0L, DownloadError.NONE));
        executor.execute(() -> runDownloadJob(appCtx, pack, totalBytes));
        return true;
    }

    static void cancelDownload(String packId) {
        if (packId != null) {
            CANCEL_FLAGS.put(packId, Boolean.TRUE);
        }
    }

    /** Deletes a downloaded pack and frees any loaded native handle for it. */
    static boolean deletePack(Context context, String packId) {
        if (context == null || packId == null) {
            return false;
        }
        cancelDownload(packId);
        RamblerTinyAsrEngine.forgetPack(packId);
        File file = packFile(context, packId);
        boolean ok = !file.exists() || file.delete();
        ACTIVE_STATUS.remove(packId);
        Pack pack = packById(packId);
        notifyListeners(new PackStatus(
                packId, State.NOT_INSTALLED, 0L,
                pack == null ? 0L : pack.compressedBytes, 0L, DownloadError.NONE));
        return ok;
    }

    /** Deletes all downloaded packs and shared support models. */
    static boolean deleteAll(Context context) {
        if (context == null) {
            return false;
        }
        for (String id : ACTIVE_STATUS.keySet()) {
            CANCEL_FLAGS.put(id, Boolean.TRUE);
        }
        RamblerTinyAsrEngine.unloadAll();
        File dir = new File(context.getFilesDir(), MODEL_DIR_NAME);
        File[] files = dir.listFiles();
        boolean ok = true;
        if (files != null) {
            for (File f : files) {
                if (f.isFile()) {
                    ok &= f.delete();
                }
            }
        }
        ACTIVE_STATUS.clear();
        notifyListeners(new PackStatus("*", State.NOT_INSTALLED, 0L, 0L, 0L, DownloadError.NONE));
        return ok;
    }

    static int totalLanguageCountWith(Context context, Pack incomingPack) {
        Set<String> codes = new LinkedHashSet<>(installedLanguageCodes(context));
        if (incomingPack != null) {
            for (Language lang : incomingPack.languages) {
                codes.add(lang.code);
            }
        }
        return codes.size();
    }

    static boolean needsLanguageDetector(Context context, Pack incomingPack) {
        return context != null
                && totalLanguageCountWith(context, incomingPack) > 1
                && !isSupportInstalled(context, LID_MODEL);
    }

    /** Ensures TinyLID is downloaded on demand when multiple languages require auto-detection. */
    static boolean ensureLanguageDetectorSync(Context context) {
        if (context == null) {
            return false;
        }
        if (isSupportInstalled(context, LID_MODEL)) {
            return true;
        }
        try {
            File dir = modelDir(context);
            downloadAndExtract(
                    dir,
                    LID_MODEL.url(),
                    LID_MODEL.compressedBytes,
                    LID_MODEL.sha256,
                    supportFile(context, LID_MODEL),
                    null,
                    null);
            return true;
        } catch (IOException err) {
            RamblerLog.w(TAG, "TinyLID download failed: " + err.getMessage());
            return false;
        }
    }

    /** Asynchronously downloads TinyLID when multiple languages are installed without it. */
    static boolean ensureLanguageDetectorAsync(Context context) {
        if (!needsLanguageDetector(context, null)) {
            return false;
        }
        final Context appCtx = context.getApplicationContext();
        executor.execute(() -> {
            if (ensureLanguageDetectorSync(appCtx)) {
                notifyListeners(new PackStatus(
                        LID_MODEL.fileName, State.INSTALLED,
                        LID_MODEL.compressedBytes, LID_MODEL.compressedBytes,
                        supportFile(appCtx, LID_MODEL).length(), DownloadError.NONE));
            }
        });
        return true;
    }

    private static long computeTotalDownloadBytes(Context context, Pack pack) {
        long total = isPackInstalled(context, pack.id) ? 0L : pack.compressedBytes;
        if (!isSupportInstalled(context, VAD_MODEL)) {
            total += VAD_MODEL.compressedBytes;
        }
        if (!isSupportInstalled(context, PARA_MODEL)) {
            total += PARA_MODEL.compressedBytes;
        }
        // Fetch TinyLID whenever total installed languages (including this pack) exceed 1.
        if (needsLanguageDetector(context, pack)) {
            total += LID_MODEL.compressedBytes;
        }
        return Math.max(total, pack.compressedBytes);
    }

    private static void runDownloadJob(Context context, Pack pack, long totalBytes) {
        File dir = modelDir(context);
        final long[] cumulative = {0L};
        final long[] lastNotified = {0L};
        try {
            if (!isSupportInstalled(context, VAD_MODEL)) {
                downloadAndExtract(
                        dir, VAD_MODEL.url(), VAD_MODEL.compressedBytes, VAD_MODEL.sha256,
                        supportFile(context, VAD_MODEL), pack.id,
                        delta -> reportProgress(pack.id, cumulative, lastNotified, delta, totalBytes));
            }
            if (!isSupportInstalled(context, PARA_MODEL)) {
                try {
                    downloadAndExtract(
                            dir, PARA_MODEL.url(), PARA_MODEL.compressedBytes, PARA_MODEL.sha256,
                            supportFile(context, PARA_MODEL), pack.id,
                            delta -> reportProgress(
                                    pack.id, cumulative, lastNotified, delta, totalBytes));
                } catch (CancelledException cancelled) {
                    throw cancelled;
                } catch (IOException optionalFailure) {
                    RamblerLog.w(TAG, "Optional tinypar download skipped: "
                            + optionalFailure.getMessage());
                }
            }
            if (!isPackInstalled(context, pack.id)) {
                downloadAndExtract(
                        dir, pack.url(), pack.compressedBytes, pack.sha256,
                        packFile(context, pack.id), pack.id,
                        delta -> reportProgress(pack.id, cumulative, lastNotified, delta, totalBytes));
            }
            if (needsLanguageDetector(context, null)) {
                try {
                    downloadAndExtract(
                            dir, LID_MODEL.url(), LID_MODEL.compressedBytes, LID_MODEL.sha256,
                            supportFile(context, LID_MODEL), pack.id,
                            delta -> reportProgress(
                                    pack.id, cumulative, lastNotified, delta, totalBytes));
                } catch (CancelledException cancelled) {
                    throw cancelled;
                } catch (IOException optionalFailure) {
                    RamblerLog.w(TAG, "Optional tinylid download skipped: "
                            + optionalFailure.getMessage());
                }
            }
            File finalFile = packFile(context, pack.id);
            ACTIVE_STATUS.remove(pack.id);
            notifyListeners(new PackStatus(
                    pack.id, State.INSTALLED, totalBytes, totalBytes,
                    finalFile.length(), DownloadError.NONE));
        } catch (CancelledException cancelled) {
            ACTIVE_STATUS.remove(pack.id);
            notifyListeners(new PackStatus(
                    pack.id, State.NOT_INSTALLED, 0L, pack.compressedBytes,
                    0L, DownloadError.CANCELLED));
        } catch (Throwable err) {
            DownloadError reason = classifyError(dir, err);
            RamblerLog.w(TAG, "TinyASR download failed for " + pack.id + ": " + reason, err);
            updateStatus(new PackStatus(
                    pack.id, State.FAILED, cumulative[0], totalBytes, 0L, reason));
        } finally {
            CANCEL_FLAGS.remove(pack.id);
        }
    }

    private interface ProgressSink {
        void onBytes(long delta);
    }

    private static void reportProgress(
            String packId, long[] cumulative, long[] lastNotified, long delta, long totalBytes) {
        cumulative[0] += delta;
        if (cumulative[0] - lastNotified[0] >= 256_000L || cumulative[0] >= totalBytes) {
            lastNotified[0] = cumulative[0];
            updateStatus(new PackStatus(
                    packId, State.DOWNLOADING, Math.min(cumulative[0], totalBytes),
                    totalBytes, 0L, DownloadError.NONE));
        }
    }

    static void downloadAndExtract(
            File dir,
            String url,
            long expectedBytes,
            String expectedSha256,
            File targetFile,
            String cancelKey,
            ProgressSink progress) throws IOException {
        if (cancelKey != null && Boolean.TRUE.equals(CANCEL_FLAGS.get(cancelKey))) {
            throw new CancelledException();
        }
        File gzPart = new File(dir, targetFile.getName() + ".gz.part");
        File outPart = new File(dir, targetFile.getName() + ".out.part");
        ACTIVE_TEMP_FILES.add(gzPart.getName());
        ACTIVE_TEMP_FILES.add(outPart.getName());
        try {
            MessageDigest digest;
            try {
                digest = MessageDigest.getInstance("SHA-256");
            } catch (NoSuchAlgorithmException impossible) {
                throw new IOException("SHA-256 unavailable", impossible);
            }
            long received = 0L;
            try (InputStream raw = transport.open(url);
                 DigestInputStream dis = new DigestInputStream(new BufferedInputStream(raw, 65_536), digest);
                 FileOutputStream fos = new FileOutputStream(gzPart)) {
                byte[] buf = new byte[65_536];
                int n;
                while ((n = dis.read(buf)) >= 0) {
                    if (n == 0) {
                        continue;
                    }
                    if (cancelKey != null && Boolean.TRUE.equals(CANCEL_FLAGS.get(cancelKey))) {
                        throw new CancelledException();
                    }
                    fos.write(buf, 0, n);
                    received += n;
                    if (progress != null) {
                        progress.onBytes(n);
                    }
                }
            }

            if (cancelKey != null) {
                updateStatus(new PackStatus(
                        cancelKey, State.VERIFYING, expectedBytes, expectedBytes,
                        0L, DownloadError.NONE));
            }

            String actualSha = hexOf(digest.digest());
            if (expectedBytes > 0L && received != expectedBytes) {
                throw new CorruptDownloadException(
                        "Size mismatch: expected " + expectedBytes + ", got " + received);
            }
            if (expectedSha256 != null && !expectedSha256.isEmpty()
                    && !expectedSha256.equalsIgnoreCase(actualSha)) {
                throw new CorruptDownloadException(
                        "SHA-256 mismatch: expected " + expectedSha256 + ", got " + actualSha);
            }

            try (GZIPInputStream gis = new GZIPInputStream(new FileInputStream(gzPart), 65_536);
                 FileOutputStream fos = new FileOutputStream(outPart)) {
                byte[] buf = new byte[65_536];
                int n;
                while ((n = gis.read(buf)) >= 0) {
                    if (cancelKey != null && Boolean.TRUE.equals(CANCEL_FLAGS.get(cancelKey))) {
                        throw new CancelledException();
                    }
                    if (n > 0) {
                        fos.write(buf, 0, n);
                    }
                }
            }
            if (targetFile.exists() && !targetFile.delete()) {
                throw new IOException("Cannot replace " + targetFile.getName());
            }
            if (!outPart.renameTo(targetFile)) {
                throw new IOException("Cannot finalize " + targetFile.getName());
            }
        } finally {
            gzPart.delete();
            outPart.delete();
            ACTIVE_TEMP_FILES.remove(gzPart.getName());
            ACTIVE_TEMP_FILES.remove(outPart.getName());
        }
    }

    private static DownloadError classifyError(File dir, Throwable err) {
        if (err instanceof CancelledException) {
            return DownloadError.CANCELLED;
        }
        if (err instanceof CorruptDownloadException) {
            return DownloadError.CORRUPT;
        }
        if (err instanceof HttpStatusException) {
            return DownloadError.HTTP_ERROR;
        }
        if (err instanceof UnknownHostException
                || err instanceof ConnectException
                || err instanceof SocketTimeoutException) {
            return DownloadError.OFFLINE;
        }
        if (dir != null && dir.getUsableSpace() < 100_000_000L) {
            return DownloadError.LOW_SPACE;
        }
        return DownloadError.IO_ERROR;
    }

    private static void updateStatus(PackStatus status) {
        ACTIVE_STATUS.put(status.packId, status);
        notifyListeners(status);
    }

    private static void notifyListeners(PackStatus status) {
        for (Listener listener : LISTENERS) {
            try {
                listener.onModelsChanged(status.packId, status);
            } catch (Throwable ignored) {
            }
        }
    }

    static String hexOf(byte[] bytes) {
        char[] hex = new char[bytes.length * 2];
        final char[] digits = "0123456789abcdef".toCharArray();
        for (int i = 0; i < bytes.length; i++) {
            int v = bytes[i] & 0xFF;
            hex[i * 2] = digits[v >>> 4];
            hex[i * 2 + 1] = digits[v & 0x0F];
        }
        return new String(hex);
    }

    private static Map<String, Pack> indexPacks(List<Pack> packs) {
        Map<String, Pack> map = new LinkedHashMap<>();
        for (Pack pack : packs) {
            map.put(pack.id, pack);
        }
        return Collections.unmodifiableMap(map);
    }

    private static List<Pack> buildCatalog() {
        List<Pack> list = new ArrayList<>(37);
        // Featured first: Vietnamese and English (with Russian & Ukrainian).
        list.add(new Pack("vi", 36_794_068L,
                "57435cb0ccc03aabd571b15fe550dcb5474f7abc75d4e7f541aaa7d5cf6d25fe",
                new Language("vi", "Vietnamese", "Ti\u1ebfng Vi\u1ec7t")));
        list.add(new Pack("en-ru-uk", 33_400_935L,
                "5215d4e6c90b9c119f1267862d83833ba5b6ea9c28c5df4ebefe4265e26f2f53",
                new Language("en", "English", "English"),
                new Language("ru", "Russian", "\u0420\u0443\u0441\u0441\u043a\u0438\u0439"),
                new Language("uk", "Ukrainian", "\u0423\u043a\u0440\u0430\u0457\u043d\u0441\u044c\u043a\u0430")));
        list.add(new Pack("en-es-it-pt", 32_201_841L,
                "7f2dcfcf16abd076769291aff538afa48ae08697c1ec69b90c7b9896f28b2e20",
                new Language("es", "Spanish", "Espa\u00f1ol"),
                new Language("it", "Italian", "Italiano"),
                new Language("pt", "Portuguese", "Portugu\u00eas")));
        list.add(new Pack("fr-de", 32_274_593L,
                "bad824503ae2250abab9004e36e863746e540209e01200a2294314e185a6b226",
                new Language("fr", "French", "Fran\u00e7ais"),
                new Language("de", "German", "Deutsch")));
        list.add(new Pack("zh", 37_248_428L,
                "533cd1ccf30fc6f4e0308dfa81f80f0323bacc51a927c1850a24e7a8e176bb59",
                new Language("zh-Hans", "Chinese (Simplified)", "\u7b80\u4f53\u4e2d\u6587"),
                new Language("zh-Hant", "Chinese (Traditional)", "\u7e41\u9ad4\u4e2d\u6587")));
        list.add(new Pack("ja", 38_764_152L,
                "a45ae9ceefd835f445129186d305162ee40a2c7603b2c8bd762e4a51cbb303d7",
                new Language("ja", "Japanese", "\u65e5\u672c\u8a9e"),
                new Language("ja-Hira", "Japanese (Hiragana)", "\u3072\u3089\u304c\u306a"),
                new Language("ja-Kana", "Japanese (Katakana)", "\u30ab\u30bf\u30ab\u30ca")));
        list.add(new Pack("ko", 37_771_646L,
                "90628502ceb88b0d06f7d47a0d01f2a2c5be7ff5df940050c8a58837396a24f0",
                new Language("ko", "Korean", "\ud55c\uad6d\uc5b4")));
        list.add(new Pack("yue", 39_728_127L,
                "8e7cce5aed5c546930259bb7f0eb5073b72194c2a403775b5b30e00c32fec29e",
                new Language("yue", "Cantonese", "\u7cb5\u8a9e")));
        list.add(new Pack("id-ms", 31_307_736L,
                "5f4dc3a9a59b4ffbac3dfcef3cbd487c1859cb3967f38c1400e7a85230ae7eac",
                new Language("id", "Indonesian", "Bahasa Indonesia"),
                new Language("ms", "Malay", "Bahasa Melayu")));
        list.add(new Pack("th-lo", 36_804_870L,
                "0293cfe94a3a344c308365e348570427d6436f7bcc737da961d69eedc4c2b7d8",
                new Language("th", "Thai", "\u0e44\u0e17\u0e22"),
                new Language("lo", "Lao", "\u0ea5\u0eb2\u0ea7")));
        list.add(new Pack("en-km", 30_127_841L,
                "3c967ecf85208ef859f8610084df306b844f01a82f072aeda1413f960774d590",
                new Language("km", "Khmer", "\u1781\u17d2\u1798\u17c2\u179a")));
        list.add(new Pack("my", 35_838_550L,
                "d0deec7b8c745e5f66424c3b98e745d300b0c5f881372a040216dfcbdffda7ce",
                new Language("my", "Burmese", "\u1019\u103c\u1014\u103a\u1019\u102c")));
        list.add(new Pack("ar", 31_288_180L,
                "ab77dcb6a17fd2b4b0d0ecf1534f6b1147ab28dbabcd6e5a4c4340bdd5eeb4e3",
                new Language("ar", "Arabic", "\u0627\u0644\u0639\u0631\u0628\u064a\u0629"),
                new Language("ar-EG", "Arabic (Egypt)", "\u0627\u0644\u0639\u0631\u0628\u064a\u0629"),
                new Language("ar-Levantine", "Arabic (Levant)", "\u0627\u0644\u0639\u0631\u0628\u064a\u0629"),
                new Language("ar-Gulf", "Arabic (Gulf)", "\u0627\u0644\u0639\u0631\u0628\u064a\u0629"),
                new Language("ar-IQ", "Arabic (Iraq)", "\u0627\u0644\u0639\u0631\u0628\u064a\u0629"),
                new Language("ar-MA", "Arabic (Morocco)", "\u0627\u0644\u0639\u0631\u0628\u064a\u0629"),
                new Language("ar-DZ", "Arabic (Algeria)", "\u0627\u0644\u0639\u0631\u0628\u064a\u0629"),
                new Language("ar-TN", "Arabic (Tunisia)", "\u0627\u0644\u0639\u0631\u0628\u064a\u0629"),
                new Language("ar-LY", "Arabic (Libya)", "\u0627\u0644\u0639\u0631\u0628\u064a\u0629"),
                new Language("ar-SD", "Arabic (Sudan)", "\u0627\u0644\u0639\u0631\u0628\u064a\u0629"),
                new Language("ar-YE", "Arabic (Yemen)", "\u0627\u0644\u0639\u0631\u0628\u064a\u0629"),
                new Language("ar-MR", "Arabic (Mauritania)", "\u0627\u0644\u0639\u0631\u0628\u064a\u0629")));
        list.add(new Pack("hi-mr-ur", 31_845_582L,
                "e3e961db0dfb0fc7508b70015280a1e7aae97d5a458840ca08b7d475e59a94ed",
                new Language("hi", "Hindi", "\u0939\u093f\u0928\u094d\u0926\u0940"),
                new Language("hi-Deva", "Hindi (Devanagari)", "\u0939\u093f\u0928\u094d\u0926\u0940"),
                new Language("mr", "Marathi", "\u092e\u0930\u093e\u0920\u0940"),
                new Language("mr-Deva", "Marathi (Devanagari)", "\u092e\u0930\u093e\u0920\u0940"),
                new Language("ur", "Urdu", "\u0627\u0631\u062f\u0648")));
        list.add(new Pack("bn", 35_834_382L,
                "acf676cdf33b97072f83224a5af7af105f1a4d86d7e448b6a4afc5d387cba791",
                new Language("bn", "Bengali", "\u09ac\u09be\u0982\u09b2\u09be")));
        list.add(new Pack("gu-bn-pa-si-or-as", 38_290_793L,
                "5199fb8981ed019731d7baa1b078043607814b9c10ee76f0ef741a4583d9c83d",
                new Language("gu", "Gujarati", "\u0a97\u0ac1\u0a9c\u0ab0\u0abe\u0aa4\u0ac0"),
                new Language("pa", "Punjabi", "\u0a2a\u0a70\u0a1c\u0a3e\u0a2c\u0a40"),
                new Language("si", "Sinhala", "\u0dc3\u0dd2\u0d82\u0dc4\u0dbd"),
                new Language("or", "Odia", "\u0b13\u0b21\u0b3c\u0b3f\u0b06"),
                new Language("as", "Assamese", "\u0985\u09b8\u09ae\u09c0\u09af\u09bc\u09be")));
        list.add(new Pack("ta-te-kn-ml", 38_749_394L,
                "650a602c38c3472f0edc7aed79419fa059dc1b8887dc2e49e2333503add04853",
                new Language("ta", "Tamil", "\u0ba4\u0bae\u0bbf\u0bb4\u0bcd"),
                new Language("te", "Telugu", "\u0c24\u0c46\u0c32\u0c41\u0c17\u0c41"),
                new Language("kn", "Kannada", "\u0c95\u0ca8\u0ccd\u0ca8\u0ca1"),
                new Language("ml", "Malayalam", "\u0d2e\u0d32\u0d2f\u0d3e\u0d33\u0d02")));
        list.add(new Pack("nl-sv-no-da-is-af", 38_278_216L,
                "f3953e13b986071c11fc333ae6d9ca973fc0a67e9364fb5203e4ac7082e8d234",
                new Language("nl", "Dutch", "Nederlands"),
                new Language("sv", "Swedish", "Svenska"),
                new Language("no-Bokm\u00e5l", "Norwegian (Bokm\u00e5l)", "Norsk bokm\u00e5l"),
                new Language("no-Nynorsk", "Norwegian (Nynorsk)", "Norsk nynorsk"),
                new Language("da", "Danish", "Dansk"),
                new Language("is", "Icelandic", "\u00cdslenska"),
                new Language("af", "Afrikaans", "Afrikaans")));
        list.add(new Pack("pl-cs-sk", 31_813_763L,
                "66ecf9a7b787e9dc77e8b1eb56357e38f309101ea8c531825b34961f8da891fd",
                new Language("pl", "Polish", "Polski"),
                new Language("cs", "Czech", "\u010ce\u0161tina"),
                new Language("sk", "Slovak", "Sloven\u010dina")));
        list.add(new Pack("tr-az", 31_313_496L,
                "8c24de3262e4615cb0734a32be7ebf9e48eaddf60d9a9bfd4f95d16bb0691a78",
                new Language("tr", "Turkish", "T\u00fcrk\u00e7e"),
                new Language("az", "Azerbaijani", "Az\u0259rbaycanca")));
        list.add(new Pack("hu-fi-et", 37_774_766L,
                "1a9748a89206e1dd0d34111d36e9c26e6ce81118da9258287601adcaaebca353",
                new Language("hu", "Hungarian", "Magyar"),
                new Language("fi", "Finnish", "Suomi"),
                new Language("et", "Estonian", "Eesti")));
        list.add(new Pack("bg-sr-hr-bs-sl-mk", 36_792_910L,
                "5a0818f88129b4ca15a6e5684901329a056661d9b8b8025d69ac8bb242d9d189",
                new Language("bg", "Bulgarian", "\u0411\u044a\u043b\u0433\u0430\u0440\u0441\u043a\u0438"),
                new Language("sr", "Serbian (Cyrillic)", "\u0421\u0440\u043f\u0441\u043a\u0438"),
                new Language("sr_latn", "Serbian (Latin)", "Srpski"),
                new Language("hr", "Croatian", "Hrvatski"),
                new Language("bs", "Bosnian", "Bosanski"),
                new Language("sl", "Slovenian", "Sloven\u0161\u010dina"),
                new Language("mk", "Macedonian", "\u041c\u0430\u043a\u0435\u0434\u043e\u043d\u0441\u043a\u0438")));
        list.add(new Pack("ro-sq", 36_809_390L,
                "3ded1e7a2330cf38ebabbf1521d90f91ab6f3c32fbf01be009910fc190546d91",
                new Language("ro", "Romanian", "Rom\u00e2n\u0103"),
                new Language("sq", "Albanian", "Shqip")));
        list.add(new Pack("el", 35_845_004L,
                "d3f8672c1908d2bcc34c92ee33b32ea89deea0c0e94559b923d5b4a7f3cc2361",
                new Language("el", "Greek", "\u0395\u03bb\u03bb\u03b7\u03bd\u03b9\u03ba\u03ac")));
        list.add(new Pack("he", 37_799_563L,
                "dcda824d137c690816796803af6dfccaab82beb3a1d9387e446803b12aa2d365",
                new Language("he", "Hebrew", "\u05e2\u05d1\u05e8\u05d9\u05ea")));
        list.add(new Pack("fa", 35_815_690L,
                "88dce8f9af55e337f325834222808017fe5764a35e5a8ac52375b4779808e71f",
                new Language("fa", "Persian", "\u0641\u0627\u0631\u0633\u06cc")));
        list.add(new Pack("be", 36_771_925L,
                "550c75a2e67f7d9a8f9a294a30d174ea3d4e6823035ce7905581f034c406f744",
                new Language("be", "Belarusian", "\u0411\u0435\u043b\u0430\u0440\u0443\u0441\u043a\u0430\u044f")));
        list.add(new Pack("lt-lv", 36_807_639L,
                "908d833e27a77289c20ff114b9567e45836d33eb7b79af037df649906b7d6991",
                new Language("lt", "Lithuanian", "Lietuvi\u0173"),
                new Language("lv", "Latvian", "Latvie\u0161u")));
        list.add(new Pack("ka-hy", 36_813_389L,
                "28977ea8f4dae34968e1bc8f717dc8c34773fdbad97e5991c4fa369e22e5d73b",
                new Language("ka", "Georgian", "\u10e5\u10d0\u10e0\u10d7\u10e3\u10da\u10d8"),
                new Language("hy", "Armenian", "\u0540\u0561\u0575\u0565\u0580\u0565\u0576")));
        list.add(new Pack("kk-ky", 37_766_858L,
                "9af0bc3bb49824d7c5e02a9f81118b19d5d8984af75479a8ab18e8e0ccc7bd12",
                new Language("kk", "Kazakh", "\u049a\u0430\u0437\u0430\u049b\u0448\u0430"),
                new Language("ky", "Kyrgyz", "\u041a\u044b\u0440\u0433\u044b\u0437\u0447\u0430")));
        list.add(new Pack("uz", 34_192_838L,
                "28593eb4d94907077162a508c3953913e25ee1ae7e1c49888812e86e4a955546",
                new Language("uz-Latn", "Uzbek (Latin)", "O\u02bbzbekcha"),
                new Language("uz-Latin-Russian", "Uzbek (Latin + Russian)", "O\u02bbzbekcha"),
                new Language("uz-Cyrl", "Uzbek (Cyrillic)", "\u040e\u0437\u0431\u0435\u043a\u0447\u0430")));
        list.add(new Pack("tg", 36_742_394L,
                "362f72d70df36b7c7dfeb78b440165d2c3035468dcb39eed0997aa371ebe2f69",
                new Language("tg", "Tajik", "\u0422\u043e\u04b7\u0438\u043a\u04e3")));
        list.add(new Pack("tk", 36_778_359L,
                "17c8a03f92f6a80f3d20536fea81b685b8fe801f7b2226c767cf0f27fb27c967",
                new Language("tk", "Turkmen", "T\u00fcrkmen\u00e7e")));
        list.add(new Pack("tt-ba", 37_754_681L,
                "3417ec872ce7cd9fff0935534a01d788d05b66d5c3e1b6c84f2b46d020442052",
                new Language("tt", "Tatar", "\u0422\u0430\u0442\u0430\u0440\u0447\u0430"),
                new Language("ba", "Bashkir", "\u0411\u0430\u0448\u04a1\u043e\u0440\u0442\u0441\u0430")));
        list.add(new Pack("ku", 36_787_158L,
                "142e1985f19571e75761fecd7d40d27d67f6c21090e4245cdebbb28205b08ae8",
                new Language("ku-Kurmanji", "Kurdish (Kurmanji)", "Kurmanc\u00ee"),
                new Language("ku-Sorani", "Kurdish (Sorani)", "\u0633\u06c6\u0631\u0627\u0646\u06cc")));
        list.add(new Pack("mn", 36_715_471L,
                "4ad0c074a4996f2e7de27a96504b5967fb53dc218b1c701c7c7b34d87f50f295",
                new Language("mn", "Mongolian", "\u041c\u043e\u043d\u0433\u043e\u043b")));
        list.add(new Pack("am", 36_730_123L,
                "51a75b6df8bdc1b1d220015c5a9849499dfe63b8e1c59b7e9d4fa5777f6bb827",
                new Language("am", "Amharic", "\u12a0\u121b\u122d\u129b")));
        return Collections.unmodifiableList(list);
    }
}

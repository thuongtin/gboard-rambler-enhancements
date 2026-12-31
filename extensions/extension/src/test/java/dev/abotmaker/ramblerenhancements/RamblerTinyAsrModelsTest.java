package dev.abotmaker.ramblerenhancements;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertTrue;

import android.content.Context;

import org.junit.After;
import org.junit.Before;
import org.junit.Test;
import org.junit.runner.RunWith;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.RuntimeEnvironment;
import org.robolectric.annotation.Config;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.ArrayList;
import java.util.List;
import java.util.zip.GZIPOutputStream;

@RunWith(RobolectricTestRunner.class)
@Config(sdk = 34, qualifiers = "en-rUS")
public class RamblerTinyAsrModelsTest {
    private Context context;

    @Before
    public void setUp() {
        context = RuntimeEnvironment.getApplication();
        RamblerTinyAsrEngine.resetForTesting(syncRunner());
        RamblerTinyAsrModels.resetForTesting(Runnable::run, null);
        RamblerTinyAsrModels.deleteAll(context);
    }

    @After
    public void tearDown() {
        RamblerTinyAsrModels.deleteAll(context);
        RamblerTinyAsrModels.resetForTesting(null, null);
        RamblerTinyAsrEngine.resetForTesting(null);
    }

    private static RamblerTinyAsrEngine.WorkRunner syncRunner() {
        return new RamblerTinyAsrEngine.WorkRunner() {
            @Override public void post(Runnable task) { task.run(); }
            @Override public void postDelayed(Runnable task, long delayMs) { }
            @Override public void removeCallbacks(Runnable task) { }
        };
    }

    private static byte[] gzip(String content) throws IOException {
        ByteArrayOutputStream baos = new ByteArrayOutputStream();
        try (GZIPOutputStream gos = new GZIPOutputStream(baos)) {
            gos.write(content.getBytes(StandardCharsets.UTF_8));
        }
        return baos.toByteArray();
    }

    private static String sha256(byte[] data) throws Exception {
        MessageDigest md = MessageDigest.getInstance("SHA-256");
        return RamblerTinyAsrModels.hexOf(md.digest(data));
    }

    @Test
    public void catalogContainsVietnameseAndEnglishWithPinnedChecksums() {
        assertEquals(37, RamblerTinyAsrModels.allPacks().size());
        RamblerTinyAsrModels.Pack vi = RamblerTinyAsrModels.packById("vi");
        RamblerTinyAsrModels.Pack en = RamblerTinyAsrModels.packById("en-ru-uk");
        assertNotNull(vi);
        assertNotNull(en);
        assertEquals(36_794_068L, vi.compressedBytes);
        assertEquals("57435cb0ccc03aabd571b15fe550dcb5474f7abc75d4e7f541aaa7d5cf6d25fe", vi.sha256);
        assertEquals(vi, RamblerTinyAsrModels.packForLanguage("vi"));
        assertEquals(en, RamblerTinyAsrModels.packForLanguage("en"));
        assertTrue(vi.url().startsWith(RamblerTinyAsrModels.BASE_URL));
        assertTrue(vi.url().endsWith("vi.tzf.gz"));
    }

    @Test
    public void downloadAndExtractVerifiesSha256SizeAndAtomicallyExtracts() throws Exception {
        byte[] gz = gzip("tinyasr-model-payload-vietnamese");
        String hash = sha256(gz);
        RamblerTinyAsrModels.resetForTesting(Runnable::run, url -> new ByteArrayInputStream(gz));

        File dir = RamblerTinyAsrModels.modelDir(context);
        File target = new File(dir, "vi.tzf");
        RamblerTinyAsrModels.downloadAndExtract(dir, "https://example.invalid/vi.tzf.gz",
                gz.length, hash, target, null, null);

        assertTrue(target.isFile());
        assertEquals("tinyasr-model-payload-vietnamese".length(), target.length());
        assertTrue(RamblerTinyAsrModels.isPackInstalled(context, "vi"));
        assertEquals(target.length(), RamblerTinyAsrModels.totalDiskBytes(context));
        assertEquals(1, RamblerTinyAsrModels.installedPacks(context).size());
        assertEquals(0, dir.listFiles((d, name) -> name.endsWith(".part")).length);
    }

    @Test
    public void rejectsSha256MismatchAndLeavesNoPartialFiles() throws Exception {
        byte[] gz = gzip("tampered-payload");
        RamblerTinyAsrModels.resetForTesting(Runnable::run, url -> new ByteArrayInputStream(gz));

        File dir = RamblerTinyAsrModels.modelDir(context);
        File target = new File(dir, "vi.tzf");
        boolean threw = false;
        try {
            RamblerTinyAsrModels.downloadAndExtract(
                    dir,
                    "https://example.invalid/vi.tzf.gz",
                    gz.length,
                    "0000000000000000000000000000000000000000000000000000000000000000",
                    target,
                    null,
                    null);
        } catch (IOException expected) {
            threw = true;
            assertTrue(expected.getMessage().contains("SHA-256 mismatch"));
        }
        assertTrue(threw);
        assertFalse(target.exists());
        assertEquals(0, dir.listFiles((d, name) -> name.endsWith(".part")).length);
    }

    @Test
    public void rejectsSizeMismatch() throws Exception {
        byte[] gz = gzip("short-payload");
        String hash = sha256(gz);
        RamblerTinyAsrModels.resetForTesting(Runnable::run, url -> new ByteArrayInputStream(gz));

        File dir = RamblerTinyAsrModels.modelDir(context);
        File target = new File(dir, "vi.tzf");
        boolean threw = false;
        try {
            RamblerTinyAsrModels.downloadAndExtract(
                    dir, "https://example.invalid/vi.tzf.gz", gz.length + 10, hash, target, null, null);
        } catch (IOException expected) {
            threw = true;
            assertTrue(expected.getMessage().contains("Size mismatch"));
        }
        assertTrue(threw);
        assertFalse(target.exists());
    }

    @Test
    public void startDownloadFailureTransitionsToFailedStateAndDeleteCleansStorage() throws Exception {
        List<RamblerTinyAsrModels.State> states = new ArrayList<>();
        RamblerTinyAsrModels.resetForTesting(Runnable::run, url -> {
            throw new java.net.UnknownHostException("offline");
        });
        RamblerTinyAsrModels.addListener((id, status) -> states.add(status.state));

        assertTrue(RamblerTinyAsrModels.startDownload(context, "vi"));
        RamblerTinyAsrModels.PackStatus status = RamblerTinyAsrModels.statusOf(context, "vi");
        assertEquals(RamblerTinyAsrModels.State.FAILED, status.state);
        assertEquals(RamblerTinyAsrModels.DownloadError.OFFLINE, status.error);
        assertTrue(states.contains(RamblerTinyAsrModels.State.DOWNLOADING));
        assertTrue(states.contains(RamblerTinyAsrModels.State.FAILED));

        // Simulate installed files and verify deletePack + deleteAll.
        File viFile = RamblerTinyAsrModels.packFile(context, "vi");
        File vadFile = RamblerTinyAsrModels.supportFile(context, RamblerTinyAsrModels.VAD_MODEL);
        try (java.io.FileOutputStream out = new java.io.FileOutputStream(viFile)) {
            out.write(new byte[128]);
        }
        try (java.io.FileOutputStream out = new java.io.FileOutputStream(vadFile)) {
            out.write(new byte[64]);
        }
        assertTrue(RamblerTinyAsrModels.isRuntimeReadyForPack(context, "vi"));
        assertEquals(192L, RamblerTinyAsrModels.totalDiskBytes(context));

        assertTrue(RamblerTinyAsrModels.deletePack(context, "vi"));
        assertFalse(RamblerTinyAsrModels.isPackInstalled(context, "vi"));
        assertEquals(64L, RamblerTinyAsrModels.totalDiskBytes(context));

        assertTrue(RamblerTinyAsrModels.deleteAll(context));
        assertEquals(0L, RamblerTinyAsrModels.totalDiskBytes(context));
    }

    @Test
    public void cleanupStalePartialsPreservesActiveDownloadTempFiles() throws Exception {
        // Finding 1 regression: page refresh on progress calls cleanupStalePartials() while
        // downloadAndExtract() is actively streaming into <target>.gz.part.
        byte[] payload = new byte[300_000]; // > 256 KB so reportProgress triggers mid-download
        for (int i = 0; i < payload.length; i++) {
            payload[i] = (byte) (i * 31);
        }
        ByteArrayOutputStream baos = new ByteArrayOutputStream();
        try (GZIPOutputStream gos = new GZIPOutputStream(baos)) {
            gos.write(payload);
        }
        byte[] gz = baos.toByteArray();
        String hash = sha256(gz);

        // Pre-install VAD and PARA so only the pack itself downloads, using a custom listener that
        // simulates RamblerTinyAsrPage.build() calling cleanupStalePartials() on every progress update.
        File dir = RamblerTinyAsrModels.modelDir(context);
        File vad = RamblerTinyAsrModels.supportFile(context, RamblerTinyAsrModels.VAD_MODEL);
        File para = RamblerTinyAsrModels.supportFile(context, RamblerTinyAsrModels.PARA_MODEL);
        try (java.io.FileOutputStream out = new java.io.FileOutputStream(vad)) {
            out.write(new byte[]{1});
        }
        try (java.io.FileOutputStream out = new java.io.FileOutputStream(para)) {
            out.write(new byte[]{2});
        }

        // Simulate an active download by calling startDownload with a stream whose read triggers
        // cleanupStalePartials() mid-stream (matching UI progress refresh during download).
        RamblerTinyAsrModels.resetForTesting(Runnable::run, url -> new ByteArrayInputStream(gz) {
            private boolean triggered;

            @Override
            public int read(byte[] b, int off, int len) {
                int n = super.read(b, off, len);
                if (!triggered && n > 0) {
                    triggered = true;
                    RamblerTinyAsrModels.cleanupStalePartials(context);
                }
                return n;
            }
        });

        File target = new File(dir, "vi.tzf");
        // Put pack in DOWNLOADING state via a real downloadAndExtract invocation while active.
        RamblerTinyAsrModels.downloadAndExtract(
                dir, "https://example.invalid/vi.tzf.gz", gz.length, hash, target, "vi", null);
        assertTrue("Active .gz.part must survive cleanupStalePartials and unpack cleanly", target.isFile());
        assertEquals(payload.length, target.length());
    }

    @Test
    public void multilingualSinglePackDownloadsTinyLidAndEnablesAutoDetect() throws Exception {
        // Finding 5 regression: installing only en-ru-uk (3 languages in 1 pack) must also fetch
        // tinylid.bin so Auto-detect runs TinyLID instead of always defaulting to "en".
        List<String> requestedUrls = new ArrayList<>();
        RamblerTinyAsrModels.resetForTesting(Runnable::run, url -> {
            requestedUrls.add(url);
            throw new IOException("stop-after-url-capture");
        });

        // Pre-install VAD, PARA, and en-ru-uk so runDownloadJob reaches the TinyLID check.
        File vad = RamblerTinyAsrModels.supportFile(context, RamblerTinyAsrModels.VAD_MODEL);
        File para = RamblerTinyAsrModels.supportFile(context, RamblerTinyAsrModels.PARA_MODEL);
        File enPack = RamblerTinyAsrModels.packFile(context, RamblerTinyAsrModels.PACK_ENGLISH);
        try (java.io.FileOutputStream out = new java.io.FileOutputStream(vad)) {
            out.write(new byte[]{1});
        }
        try (java.io.FileOutputStream out = new java.io.FileOutputStream(para)) {
            out.write(new byte[]{2});
        }
        try (java.io.FileOutputStream out = new java.io.FileOutputStream(enPack)) {
            out.write(new byte[]{3});
        }

        assertTrue(RamblerTinyAsrModels.startDownload(context, RamblerTinyAsrModels.PACK_ENGLISH));
        assertTrue(
                "Expected tinylid.bin.gz to be requested for multilingual pack en-ru-uk, got: "
                        + requestedUrls,
                requestedUrls.contains(RamblerTinyAsrModels.LID_MODEL.url()));

        // Also verify ensureLanguageDetectorAsync repairs an already-installed multilingual pack
        // and that resolveTargetLanguage returns null (Auto-detect via TinyLID) once installed.
        requestedUrls.clear();
        assertTrue(RamblerTinyAsrModels.needsLanguageDetector(context, null));
        assertTrue(RamblerTinyAsrModels.ensureLanguageDetectorAsync(context));
        assertTrue(requestedUrls.contains(RamblerTinyAsrModels.LID_MODEL.url()));

        File lid = RamblerTinyAsrModels.supportFile(context, RamblerTinyAsrModels.LID_MODEL);
        try (java.io.FileOutputStream out = new java.io.FileOutputStream(lid)) {
            out.write(new byte[]{4});
        }
        assertFalse(RamblerTinyAsrModels.needsLanguageDetector(context, null));
        assertEquals(null, RamblerTinyAsrSettings.resolveTargetLanguage(
                context, RamblerTinyAsrSettings.LANG_AUTO, null));
    }
}

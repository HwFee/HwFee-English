package com.hwfee.english;

import android.content.Context;
import android.net.Uri;
import android.webkit.WebResourceRequest;
import android.webkit.WebResourceResponse;

import org.json.JSONObject;
import org.junit.After;
import org.junit.Before;
import org.junit.Test;
import org.junit.runner.RunWith;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.RuntimeEnvironment;
import org.robolectric.annotation.Config;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.InputStream;
import java.lang.reflect.Field;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.util.Collections;
import java.util.Map;

import static org.junit.Assert.*;

@RunWith(RobolectricTestRunner.class)
@Config(sdk = 28, manifest = Config.NONE)
public class LessonPerfBenchmarkTest {
    private Context context;
    private LessonStore store;

    @Before public void setup() {
        context = RuntimeEnvironment.getApplication();
        store = LessonStore.get(context);
        clearLessons();
    }

    @After public void cleanup() {
        clearLessons();
    }

    private void clearLessons() {
        File[] entries = store.root().listFiles();
        if (entries != null) {
            for (File entry : entries) {
                if (entry.isDirectory()) LessonStore.deleteTree(entry);
            }
        }
        clearServerCacheReflectively();
    }

    private static void clearServerCacheReflectively() {
        try {
            Field field = LessonServer.class.getDeclaredField("HTML_CACHE");
            field.setAccessible(true);
            Object map = field.get(null);
            if (map instanceof java.util.Map) ((java.util.Map<?, ?>) map).clear();
        } catch (Exception ignored) {
        }
    }

    private static WebResourceRequest request(String path, String range) {
        return new WebResourceRequest() {
            public Uri getUrl() { return Uri.parse("https://localhost" + path); }
            public boolean isForMainFrame() { return true; }
            public boolean isRedirect() { return false; }
            public boolean hasGesture() { return false; }
            public String getMethod() { return "GET"; }
            public Map<String, String> getRequestHeaders() {
                return range == null ? Collections.emptyMap() : Collections.singletonMap("Range", range);
            }
        };
    }

    private static byte[] drain(WebResourceResponse response) throws Exception {
        assertNotNull(response);
        try (InputStream in = response.getData()) {
            ByteArrayOutputStream out = new ByteArrayOutputStream();
            byte[] buf = new byte[16 * 1024];
            int n;
            while ((n = in.read(buf)) > 0) out.write(buf, 0, n);
            return out.toByteArray();
        }
    }

    private File writeLesson(String id, String html, String metaTitle) throws Exception {
        File dir = new File(store.root(), id);
        assertTrue(dir.mkdirs() || dir.isDirectory());
        Files.write(new File(dir, "player.html").toPath(), html.getBytes(StandardCharsets.UTF_8));
        JSONObject meta = new JSONObject()
                .put("id", id).put("dir", "/lessons/" + id).put("title", metaTitle)
                .put("podcast", "6 Minute English").put("image", "images/cover.jpg")
                .put("segments", 40).put("duration", 3600).put("rate", 135)
                .put("rate_unit", "wpm").put("importedAt", System.currentTimeMillis());
        Files.write(new File(dir, "meta.json").toPath(), meta.toString().getBytes(StandardCharsets.UTF_8));
        return dir;
    }

    private static String realisticPlayerHtml() throws Exception {
        String template = new String(Files.readAllBytes(java.nio.file.Path.of(
                "src/main/assets/public/listen/player.template.html")), StandardCharsets.UTF_8);
        StringBuilder sentences = new StringBuilder();
        for (int i = 0; i < 600; i++) {
            if (i > 0) sentences.append(',');
            sentences.append("{\"n\":").append(i + 1).append(",\"a\":").append(i * 5)
                    .append(",\"b\":").append(i * 5 + 4.8).append(",\"s\":\"Sentence number ").append(i)
                    .append(" with realistic English content for timing.\",\"t\":\"第").append(i).append("句中文翻译。\",\"w\":[0,2]}");
        }
        String data = "{\"id\":\"bench\",\"title\":\"Benchmark lesson\",\"podcast\":\"Test\",\"audio\":\"audio/episode.mp4\","
                + "\"duration\":3000,\"segments\":[" + segmentsJson() + "],\"sentences\":[" + sentences + "]}";
        return template.replace("__DATA__", data).replace("__TITLE__", "Benchmark lesson");
    }

    private static String segmentsJson() {
        StringBuilder out = new StringBuilder();
        for (int s = 0; s < 40; s++) {
            if (s > 0) out.append(',');
            out.append("{\"n\":").append(s + 1).append(",\"from\":").append(s * 15).append(",\"to\":")
                    .append(s * 15 + 15).append(",\"start\":").append(s * 75).append(",\"end\":")
                    .append(s * 75 + 75).append(",\"rate\":130}");
        }
        return out.toString();
    }

    @Test public void benchmarkServerHtmlAndStoreHits() throws Exception {
        String html = realisticPlayerHtml();
        File dir = writeLesson("bench", html, "Benchmark");
        File audio = new File(dir, "audio/episode.mp4");
        assertTrue(audio.getParentFile().mkdirs() || audio.getParentFile().isDirectory());
        byte[] audioBytes = new byte[256 * 1024];
        for (int i = 0; i < audioBytes.length; i++) audioBytes[i] = (byte) (i * 31);
        Files.write(audio.toPath(), audioBytes);

        WebResourceResponse warm = LessonServer.serveLesson(store, request("/lessons/bench/player.html", null));
        byte[] warmBytes = drain(warm);
        int expectedSize = warmBytes.length;

        // Warm up the JIT & caches before measuring serve overhead.
        WebResourceRequest playerReq = request("/lessons/bench/player.html", null);
        for (int i = 0; i < 50; i++) drain(LessonServer.serveLesson(store, playerReq));
        int iterations = 500;
        long start = System.nanoTime();
        long totalBytes = 0;
        for (int i = 0; i < iterations; i++) {
            WebResourceResponse r = LessonServer.serveLesson(store, playerReq);
            totalBytes += r.getData().available();
            r.getData().close();
        }
        double playerAvgMs = (System.nanoTime() - start) / 1_000_000.0 / iterations;
        assertEquals((long) expectedSize * iterations, totalBytes);

        // Measure fixed WebResourceResponse construction overhead to isolate LessonServer work.
        long fixedStart = System.nanoTime();
        for (int i = 0; i < iterations; i++) {
            WebResourceResponse empty = new WebResourceResponse("text/html", "utf-8", 200, "OK",
                    new java.util.LinkedHashMap<String, String>(), new java.io.ByteArrayInputStream(new byte[0]));
            fixedOverheadSink += empty.getData().available();
            empty.getData().close();
        }
        double fixedResponseUs = (System.nanoTime() - fixedStart) / 1_000.0 / iterations;
        assertTrue(fixedOverheadSink >= 0);

        // Direct uncached read + injection cost (same pipeline the cold loader runs).
        int uncachedIters = 50;
        long uStart = System.nanoTime();
        for (int i = 0; i < uncachedIters; i++) {
            String text = new String(Files.readAllBytes(dir.toPath().resolve("player.html")), StandardCharsets.UTF_8);
            text = LessonServer.injectPlayerFixes(text);
            text = LessonServer.injectNativeAudioHooks(text);
            text = LessonServer.injectPlayerIdentity(text);
            text = LessonServer.injectActivityFixes(text);
            byte[] b = text.getBytes(StandardCharsets.UTF_8);
            checksumSink += b.length;
        }
        double playerUncachedMs = (System.nanoTime() - uStart) / 1_000_000.0 / uncachedIters;
        assertTrue(checksumSink > 0);

        byte[] again = drain(LessonServer.serveLesson(store, request("/lessons/bench/player.html", null)));
        assertArrayEquals(warmBytes, again);
        assertTrue(new String(again, StandardCharsets.UTF_8).contains("player-shim.js"));

        int rangeIters = 500;
        long rStart = System.nanoTime();
        for (int i = 0; i < rangeIters; i++) {
            WebResourceResponse rr = LessonServer.serveLesson(store, request("/lessons/bench/audio/episode.mp4", "bytes=100-1123"));
            assertEquals(206, rr.getStatusCode());
            byte[] slice = drain(rr);
            assertEquals(1024, slice.length);
        }
        double rangeAvgUs = (System.nanoTime() - rStart) / 1_000.0 / rangeIters;

        for (int i = 1; i < 39; i++) writeLesson("lesson" + i, html, "Lesson " + i);
        store.libraryDataJson();
        Thread.sleep(5);
        String json = store.libraryDataJson();
        assertEquals(39, new JSONObject(json).getJSONArray("lessons").length());
        int jsonIters = 500;
        long jStart = System.nanoTime();
        long checksum = 0;
        for (int i = 0; i < jsonIters; i++) checksum += store.libraryDataJson().length();
        double jsonAvgUs = (System.nanoTime() - jStart) / 1_000.0 / jsonIters;
        assertTrue(checksum > 0);

        double libAvgMs = -1;
        double libUncachedMs = 0;
        try {
            WebResourceResponse l0 = LessonServer.serveLibrary(context, store);
            byte[] b0 = drain(l0);
            for (int i = 0; i < 20; i++) drain(LessonServer.serveLibrary(context, store));
            int libIters = 500;
            long lStart = System.nanoTime();
            long libChecksum = 0;
            for (int i = 0; i < libIters; i++) {
                WebResourceResponse resp = LessonServer.serveLibrary(context, store);
                libChecksum += resp.getData().available();
                resp.getData().close();
            }
            libAvgMs = (System.nanoTime() - lStart) / 1_000_000.0 / libIters;
            assertEquals((long) b0.length * libIters, libChecksum);
        } catch (Exception unavailableAsset) {
            String rawSeed = new String(Files.readAllBytes(java.nio.file.Path.of(
                    "src/main/assets/public/listen/library.html")), StandardCharsets.UTF_8);
            Field fixedField = LessonServer.class.getDeclaredField("cachedLibraryFixedTemplate");
            fixedField.setAccessible(true);
            fixedField.set(null, LessonServer.injectLibraryFixes(rawSeed));
            WebResourceResponse l0 = LessonServer.serveLibrary(context, store);
            byte[] b0 = drain(l0);
            assertTrue(new String(b0, StandardCharsets.UTF_8).contains("hwfee-library-fixes"));
            int libIters = 200;
            long lStart = System.nanoTime();
            long libChecksum = 0;
            for (int i = 0; i < libIters; i++) {
                WebResourceResponse resp = LessonServer.serveLibrary(context, store);
                libChecksum += resp.getData().available();
                resp.getData().close();
            }
            libAvgMs = (System.nanoTime() - lStart) / 1_000_000.0 / libIters;
            assertEquals((long) b0.length * libIters, libChecksum);
        }
        String rawLib = new String(Files.readAllBytes(java.nio.file.Path.of(
                "src/main/assets/public/listen/library.html")), StandardCharsets.UTF_8);
        long luStart = System.nanoTime();
        checksum = 0;
        for (int i = 0; i < 200; i++) {
            String h = LessonServer.injectLibraryFixes(rawLib.replace("__DATA__",
                    LessonRequestSupport.escapeJsonForHtmlScript(json)));
            checksum += h.getBytes(StandardCharsets.UTF_8).length;
        }
        libUncachedMs = (System.nanoTime() - luStart) / 1_000_000.0 / 200;
        assertTrue(checksum > 0);

        System.out.printf(java.util.Locale.ROOT,
                "[LISTEN_PERF] playerCachedServeUs=%.2f fixedRespOverheadUs=%.2f playerUncachedMs=%.4f speedup=%.1fx rangeServeAvgUs=%.3f storeJsonHitAvgUs=%.3f libraryCachedMs=%.5f libraryUncachedMs=%.4f libSpeedup=%.1fx playerHtmlBytes=%d%n",
                playerAvgMs * 1000, fixedResponseUs, playerUncachedMs, playerUncachedMs / Math.max(playerAvgMs - fixedResponseUs / 1000.0, 1e-6),
                rangeAvgUs, jsonAvgUs, libAvgMs, libUncachedMs, libUncachedMs / Math.max(libAvgMs, 1e-6), expectedSize);
    }

    private static volatile long checksumSink;
    private static volatile long fixedOverheadSink;

    @Test public void benchmarkSingleFileMetadataStripping() throws Exception {
        String base64 = "A".repeat(8 * 1024 * 1024);
        String html = "<html><script id=\"data\" type=\"application/json\">{\"id\":\"solo\",\"title\":\"Solo lesson\","
                + "\"audio\":\"data:audio/mp4;base64," + base64 + "\",\"duration\":3600}</script></html>";
        int open = html.indexOf('>', html.indexOf("application/json")) + 1;
        int close = html.indexOf("</script>", open);

        // Warm up
        for (int i = 0; i < 3; i++) {
            String p = html.substring(open, close).trim().replaceAll("\"data:[^\"]{512,}\"", "\"\"");
            assertEquals("solo", new JSONObject(p).getString("id"));
            String s = LessonStore.stripDataUrls(html, open, close).trim();
            assertEquals("solo", new JSONObject(s).getString("id"));
        }
        int iters = 12;
        long oldStart = System.nanoTime();
        for (int i = 0; i < iters; i++) {
            String payload = html.substring(open, close).trim()
                    .replaceAll("\"data:[^\"]{512,}\"", "\"\"");
            checksumSink += new JSONObject(payload).getString("id").length();
        }
        double oldMs = (System.nanoTime() - oldStart) / 1_000_000.0 / iters;
        long newStart = System.nanoTime();
        for (int i = 0; i < iters; i++) {
            String payload = LessonStore.stripDataUrls(html, open, close).trim();
            checksumSink += new JSONObject(payload).getString("id").length();
        }
        double newMs = (System.nanoTime() - newStart) / 1_000_000.0 / iters;
        assertEquals(LessonStore.stripDataUrls(html, open, close).trim(),
                html.substring(open, close).trim().replaceAll("\"data:[^\"]{512,}\"", "\"\""));
        System.out.printf(java.util.Locale.ROOT,
                "[LISTEN_IMPORT_PERF] base64Bytes=%d regexStripParseMs=%.3f linearStripParseMs=%.3f speedup=%.1fx%n",
                html.length(), oldMs, newMs, oldMs / newMs);
    }
}

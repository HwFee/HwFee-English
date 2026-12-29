package com.hwfee.english;

import android.content.Context;
import android.net.Uri;
import android.webkit.WebResourceRequest;
import android.webkit.WebResourceResponse;

import org.json.JSONArray;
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
import java.io.FileOutputStream;
import java.io.InputStream;
import java.lang.reflect.Field;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.concurrent.Callable;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.zip.ZipEntry;
import java.util.zip.ZipOutputStream;

import static org.junit.Assert.*;

@RunWith(RobolectricTestRunner.class)
@Config(sdk = 28, manifest = Config.NONE)
public class LessonServerCacheTest {
    private Context context;
    private LessonStore store;

    @Before public void setup() {
        context = RuntimeEnvironment.getApplication();
        store = LessonStore.get(context);
        cleanRoot();
        LessonServer.invalidateLessonContent();
    }

    @After public void cleanup() {
        cleanRoot();
        LessonServer.invalidateLessonContent();
    }

    private void cleanRoot() {
        File[] entries = store.root().listFiles();
        if (entries != null) {
            for (File entry : entries) {
                if (entry.isDirectory()) LessonStore.deleteTree(entry);
            }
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

    private File writePlayer(String id, String html) throws Exception {
        File dir = new File(store.root(), id);
        assertTrue(dir.mkdirs() || dir.isDirectory());
        File player = new File(dir, "player.html");
        Files.write(player.toPath(), html.getBytes(StandardCharsets.UTF_8));
        JSONObject meta = new JSONObject().put("id", id).put("dir", "/lessons/" + id)
                .put("title", id).put("segments", 1).put("duration", 10);
        Files.write(new File(dir, "meta.json").toPath(), meta.toString().getBytes(StandardCharsets.UTF_8));
        return player;
    }

    private static String playerHtml(String id, String marker) {
        String data = "{\"id\":\"" + id + "\",\"title\":\"" + marker + "\",\"audio\":\"audio/a.mp4\","
                + "\"segments\":[{\"n\":1,\"from\":0,\"to\":1,\"start\":0,\"end\":10}],"
                + "\"sentences\":[{\"n\":1,\"a\":0,\"b\":9,\"s\":\"Hello " + marker + "\",\"t\":\"你好\"}]}";
        return "<!doctype html><html><head><title>" + marker + "</title></head><body>"
                + "<script id=\"data\" type=\"application/json\">" + data + "</script>"
                + "<script>var D=JSON.parse(document.getElementById('data').textContent);"
                + "function renderTop(){}function renderSteps(){}function renderStage(){}function renderTicks(){}"
                + "function renderSide(){}function renderCtl(){}function renderTime(){}"
                + "renderTop();renderSteps();renderStage();renderTicks();renderSide();renderCtl();renderTime();"
                + "</script></body></html>";
    }

    private static byte[] uncachedPlayerBytes(String html) {
        html = LessonServer.injectPlayerFixes(html);
        html = LessonServer.injectNativeAudioHooks(html);
        html = LessonServer.injectPlayerIdentity(html);
        html = LessonServer.injectActivityFixes(html);
        if (!html.contains("player-shim.js")) {
            String tag = "<script src=\"/listen/player-shim.js\"></script><script src=\"/listen/player-v3.js\"></script>";
            int body = html.lastIndexOf("</body>");
            html = body >= 0 ? html.substring(0, body) + tag + html.substring(body) : html + tag;
        }
        return html.getBytes(StandardCharsets.UTF_8);
    }

    @Test public void cachedPlayerServeMatchesUncachedPipelineAndLeavesDiskUntouched() throws Exception {
        String raw = playerHtml("c1", "原始标题 <b>& \"quotes\"");
        File player = writePlayer("c1", raw);
        byte[] expected = uncachedPlayerBytes(raw);
        byte[] first = drain(LessonServer.serveLesson(store, request("/lessons/c1/player.html", null)));
        byte[] cached = drain(LessonServer.serveLesson(store, request("/lessons/c1/player.html", null)));
        assertArrayEquals(expected, first);
        assertArrayEquals(expected, cached);
        assertEquals(raw, new String(Files.readAllBytes(player.toPath()), StandardCharsets.UTF_8));
    }

    @Test public void cacheRefreshesWhenFileMtimeOrLengthChanges() throws Exception {
        File player = writePlayer("c1", playerHtml("c1", "版本一"));
        String one = new String(drain(LessonServer.serveLesson(store, request("/lessons/c1/player.html", null))), StandardCharsets.UTF_8);
        assertTrue(one.contains("版本一"));
        assertFalse(one.contains("版本二加长"));

        String updated = playerHtml("c1", "版本二加长标记");
        Files.write(player.toPath(), updated.getBytes(StandardCharsets.UTF_8));
        player.setLastModified(System.currentTimeMillis() + 5000);
        String two = new String(drain(LessonServer.serveLesson(store, request("/lessons/c1/player.html", null))), StandardCharsets.UTF_8);
        assertTrue(two.contains("版本二加长"));
        assertFalse(two.contains("版本一"));
    }

    @Test public void removeReturns404ImmediatelyAndImportBustsGenerationEvenWithSameSizeAndMtime() throws Exception {
        String original = playerHtml("kept", "AAAA");
        String replacement = playerHtml("kept", "BBBB");
        assertEquals(original.length(), replacement.length());
        assertTrue(importFiles("cet4/kept/player.html", original).imported.contains("cet4-kept"));
        File installed = new File(store.root(), "cet4-kept/player.html");
        long mtime = installed.lastModified();
        String served1 = new String(drain(LessonServer.serveLesson(store, request("/lessons/cet4-kept/player.html", null))), StandardCharsets.UTF_8);
        assertTrue(served1.contains("AAAA"));

        assertTrue(store.remove("cet4-kept"));
        assertEquals(404, LessonServer.serveLesson(store, request("/lessons/cet4-kept/player.html", null)).getStatusCode());
        assertEquals(0, new JSONObject(store.libraryDataJson()).getJSONArray("lessons").length());

        assertTrue(importFiles("cet4/kept/player.html", original).imported.contains("cet4-kept"));
        File installed2 = new File(store.root(), "cet4-kept/player.html");
        assertEquals(original, new String(Files.readAllBytes(installed2.toPath()), StandardCharsets.UTF_8));
        assertTrue(installed2.setLastModified(mtime));

        // Directly plant a same-size, same-mtime file then invalidate through store import path.
        Files.write(installed2.toPath(), replacement.getBytes(StandardCharsets.UTF_8));
        installed2.setLastModified(mtime);
        LessonServer.invalidateLessonContent();
        String served2 = new String(drain(LessonServer.serveLesson(store, request("/lessons/cet4-kept/player.html", null))), StandardCharsets.UTF_8);
        assertTrue(served2.contains("BBBB"));
        assertFalse(served2.contains("AAAA"));
    }

    @Test public void directMetaEditIsPickedUpWithinDeepCheckWindow() throws Exception {
        writePlayer("m1", playerHtml("m1", "Meta"));
        File meta = new File(store.root(), "m1/meta.json");
        JSONObject first = new JSONObject(store.libraryDataJson()).getJSONArray("lessons").getJSONObject(0);
        assertEquals("m1", first.getString("title"));
        JSONObject edited = new JSONObject(metaToString(meta)).put("title", "改过的标题");
        Files.write(meta.toPath(), edited.toString().getBytes(StandardCharsets.UTF_8));
        meta.setLastModified(System.currentTimeMillis() + 5000);
        assertNotNull(store.libraryDataJson());
        Thread.sleep(350);
        assertTrue(store.libraryDataJson().contains("改过的标题"));
    }

    private static String metaToString(File meta) throws Exception {
        return new String(Files.readAllBytes(meta.toPath()), StandardCharsets.UTF_8);
    }

    @Test public void concurrentColdAndWarmRequestsNeverCrossCourses() throws Exception {
        int courses = 12;
        List<byte[]> expected = new ArrayList<>();
        for (int i = 0; i < courses; i++) {
            String raw = playerHtml("course" + i, "TOKEN_COURSE_" + i + "_专属标题");
            writePlayer("course" + i, raw);
            expected.add(uncachedPlayerBytes(raw));
        }
        ExecutorService pool = Executors.newFixedThreadPool(8);
        try {
            List<Future<Boolean>> futures = new ArrayList<>();
            for (int t = 0; t < 8; t++) {
                final int seed = t;
                futures.add(pool.submit(new Callable<Boolean>() {
                    @Override public Boolean call() throws Exception {
                        for (int i = 0; i < 120; i++) {
                            int index = (i * 7 + seed * 3) % courses;
                            byte[] body = drain(LessonServer.serveLesson(store,
                                    request("/lessons/course" + index + "/player.html", null)));
                            if (!java.util.Arrays.equals(expected.get(index), body)) return false;
                            String text = new String(body, StandardCharsets.UTF_8);
                            if (!text.contains("TOKEN_COURSE_" + index + "_")) return false;
                            for (int other = 0; other < courses; other++) {
                                if (other != index && text.contains("TOKEN_COURSE_" + other + "_专属标题")) return false;
                            }
                        }
                        return true;
                    }
                }));
            }
            for (Future<Boolean> future : futures) assertTrue(future.get());
        } finally {
            pool.shutdownNow();
        }
    }

    @Test public void htmlCacheIsBoundedAndOversizedDocumentsAreStillServed() throws Exception {
        StringBuilder pad = new StringBuilder();
        for (int i = 0; i < 13 * 1024 * 1024; i++) pad.append('x');
        String oversized = playerHtml("big", "big").replace("</body>", "<!--" + pad + "--></body>");
        assertTrue(oversized.length() > 12 * 1024 * 1024);
        writePlayer("big", oversized);
        byte[] big1 = drain(LessonServer.serveLesson(store, request("/lessons/big/player.html", null)));
        byte[] big2 = drain(LessonServer.serveLesson(store, request("/lessons/big/player.html", null)));
        assertArrayEquals(big1, big2);
        assertArrayEquals(uncachedPlayerBytes(oversized), big1);

        for (int i = 0; i < 20; i++) writePlayer("p" + i, playerHtml("p" + i, "Course " + i));
        for (int i = 0; i < 20; i++) {
            drain(LessonServer.serveLesson(store, request("/lessons/p" + i + "/player.html", null)));
        }
        Field field = LessonServer.class.getDeclaredField("HTML_CACHE");
        field.setAccessible(true);
        Map<?, ?> map = (Map<?, ?>) field.get(null);
        synchronized (map) {
            assertTrue("cache entries must stay bounded, was " + map.size(), map.size() <= 8);
        }
    }

    @Test public void serveLibraryCachedBytesMatchOriginalOrderAndTrackStoreChanges() throws Exception {
        writePlayer("a1", playerHtml("a1", "A1"));
        writePlayer("a2", playerHtml("a2", "A2"));
        String rawTemplate = new String(Files.readAllBytes(java.nio.file.Path.of(
                "src/main/assets/public/listen/library.html")), StandardCharsets.UTF_8);
        ensureLibraryFixedTemplate(rawTemplate);

        String data = store.libraryDataJson();
        String legacyOrder = LessonServer.injectLibraryFixes(
                rawTemplate.replace("__DATA__", LessonRequestSupport.escapeJsonForHtmlScript(data)));
        byte[] served1 = drain(LessonServer.serveLibrary(context, store));
        byte[] served2 = drain(LessonServer.serveLibrary(context, store));
        assertArrayEquals(legacyOrder.getBytes(StandardCharsets.UTF_8), served1);
        assertArrayEquals(served1, served2);

        writePlayer("a3", playerHtml("a3", "新增的课"));
        Thread.sleep(300);
        String refreshed = store.libraryDataJson();
        assertTrue("refreshed libraryDataJson should contain a3: " + refreshed, refreshed.contains("a3"));
        byte[] served3 = drain(LessonServer.serveLibrary(context, store));
        String served3Text = new String(served3, StandardCharsets.UTF_8);
        assertTrue("served3 should contain a3 dir, length=" + served3.length
                + " dataSnippet=" + refreshed.substring(0, Math.min(300, refreshed.length())),
                served3Text.contains("a3"));
        assertFalse(java.util.Arrays.equals(served1, served3));

        // Empty library hint replacement still matches the legacy regex path.
        assertTrue(store.remove("a1"));
        assertTrue(store.remove("a2"));
        assertTrue(store.remove("a3"));
        String emptyData = store.libraryDataJson();
        assertTrue(emptyData.contains("\"lessons\":[]"));
        String legacyEmpty = LessonServer.injectLibraryFixes(
                rawTemplate.replace("__DATA__", LessonRequestSupport.escapeJsonForHtmlScript(emptyData)))
                .replaceAll("还没有课。运行 python3[^\"]*", "还没有课。点右上角的导入按钮，选择 cherina-pod 课程 ZIP。");
        assertArrayEquals(legacyEmpty.getBytes(StandardCharsets.UTF_8),
                drain(LessonServer.serveLibrary(context, store)));
    }

    private static void ensureLibraryFixedTemplate(String rawTemplate) throws Exception {
        try {
            LessonServer.serveLibrary(RuntimeEnvironment.getApplication(), LessonStore.get(RuntimeEnvironment.getApplication()));
        } catch (Exception missingAssets) {
            Field field = LessonServer.class.getDeclaredField("cachedLibraryFixedTemplate");
            field.setAccessible(true);
            field.set(null, LessonServer.injectLibraryFixes(rawTemplate));
        }
    }

    private LessonStore.Report importFiles(String... entries) throws Exception {
        File archive = File.createTempFile("lesson-cache-", ".zip", context.getCacheDir());
        try {
            try (ZipOutputStream zip = new ZipOutputStream(new FileOutputStream(archive))) {
                for (int i = 0; i < entries.length; i += 2) {
                    zip.putNextEntry(new ZipEntry(entries[i]));
                    zip.write(entries[i + 1].getBytes(StandardCharsets.UTF_8));
                    zip.closeEntry();
                }
            }
            return store.importZip(Uri.fromFile(archive), context, LessonStore.ImportMode.REPLACE);
        } finally {
            archive.delete();
        }
    }

    @Test public void stripDataUrlsMatchesRegexOnBoundariesAndEdgeCases() throws Exception {
        StringBuilder longPayload = new StringBuilder("\"data:audio/mp4;base64,");
        for (int i = 0; i < 600; i++) longPayload.append('A');
        longPayload.append('"');
        String[] pieces = {
            "", "\"plain\"", "\"data:short\"", longPayload.toString(),
            "\"data:" + "B".repeat(505) + "\"", // 505 chars after data: < 512
            "\"data:" + "C".repeat(506) + "\"", // 506 chars after data: < 512
            "\"data:" + "D".repeat(507) + "\"", // 507 chars after data: < 512 (NOT stripped)
            "\"data:" + "E".repeat(508) + "\"", // 513 >= 512
            "unterminated \"data:" + "F".repeat(700),
            "prefix \"data:short\" suffix " + longPayload,
            "\"nested \\\"data:stilltext\\\" inside quotes\"",
        };
        java.util.Random random = new java.util.Random(42);
        for (int trial = 0; trial < 200; trial++) {
            StringBuilder sb = new StringBuilder("<script>\n");
            for (int j = 0; j < 6; j++) sb.append(pieces[random.nextInt(pieces.length)]).append(j % 2 == 0 ? "," : "\n");
            sb.append("\n</script>");
            String full = sb.toString();
            int from = Math.min(full.length(), random.nextInt(12));
            int to = Math.max(from, full.length() - random.nextInt(12));
            String slice = full.substring(from, to);
            String expected = slice.replaceAll("\"data:[^\"]{512,}\"", "\"\"");
            assertEquals("case " + trial, expected, LessonStore.stripDataUrls(full, from, to));
        }
    }

@Test public void stripDataUrlsAdjacentQuotesSurrogatesAndRandomizedFuzzMatchRegex() {
        java.util.regex.Pattern regex = java.util.regex.Pattern.compile("\"data:[^\"]{512,}\"");
        String long600 = "\"data:audio/mp4;base64," + "A".repeat(600) + "\"";

        // Explicit regression for Bug 9.2.5: short "data:foo" closing quote touches next "data:...
        String bugCase = "\"data:foo\"" + long600;
        String strippedBug = LessonStore.stripDataUrls(bugCase, 0, bugCase.length());
        assertEquals(regex.matcher(bugCase).replaceAll("\"\""), strippedBug);
        assertEquals("\"data:foo\"\"\"", strippedBug);
        String sharedQuote = "\"data:foo" + long600;
        assertEquals(regex.matcher(sharedQuote).replaceAll("\"\""),
                LessonStore.stripDataUrls(sharedQuote, 0, sharedQuote.length()));

        // Multiple adjacent short data strings must never hang or skip the long one at the end.
        String manyShort = "\"data:a\"".repeat(200) + long600;
        assertEquals(regex.matcher(manyShort).replaceAll("\"\""), LessonStore.stripDataUrls(manyShort, 0, manyShort.length()));

        // Code-point vs UTF-16-char boundary: 256 emoji are 512 UTF-16 chars but only 256 code points.
        String emoji256 = "\"data:" + "\uD83D\uDE00".repeat(256) + "\"";
        String emoji512 = "\"data:" + "\uD83D\uDE00".repeat(512) + "\"";
        assertEquals(regex.matcher(emoji256).replaceAll("\"\""), LessonStore.stripDataUrls(emoji256, 0, emoji256.length()));
        assertEquals(regex.matcher(emoji512).replaceAll("\"\""), LessonStore.stripDataUrls(emoji512, 0, emoji512.length()));
        assertEquals(emoji256, LessonStore.stripDataUrls(emoji256, 0, emoji256.length()));
        assertEquals("\"\"", LessonStore.stripDataUrls(emoji512, 0, emoji512.length()));

        String[] corpus = {
            "", "\"\"", "\"data:\"", "\"data:x\"", long600, "\"data:" + "B".repeat(511) + "\"",
            "\"data:" + "C".repeat(512) + "\"", "\"data:" + "D".repeat(513) + "\"",
            emoji256, emoji512, "\"data:" + "\uD83D\uDE00".repeat(511) + "Z\"",
            "\"unclosed data:" + "E".repeat(700),
            "\"escaped \\\" quote\"data:" + "F".repeat(600) + "\"",
            "\n\r\t", ",", ":", "{", "}", "data:", "\"data", "\uD800", "\uDC00"
        };
        java.util.Random rnd = new java.util.Random(20261229L);
        for (int trial = 0; trial < 1500; trial++) {
            StringBuilder sb = new StringBuilder();
            int count = 3 + rnd.nextInt(14);
            for (int j = 0; j < count; j++) {
                sb.append(corpus[rnd.nextInt(corpus.length)]);
                if (rnd.nextInt(2) == 0) sb.append(corpus[rnd.nextInt(4)]); // adjacency without separator
            }
            String full = sb.toString();
            int from = rnd.nextInt(Math.min(full.length(), 12) + 1);
            int to = full.length() - rnd.nextInt(Math.min(full.length() - from, 12) + 1);
            String slice = full.substring(from, to);
            String expected = regex.matcher(slice).replaceAll("\"\"");
            assertEquals("fuzz trial " + trial + " slice [" + from + "," + to + ")", expected,
                    LessonStore.stripDataUrls(full, from, to));
        }
    }

    @Test public void htmlCacheKeysIsolateKindPathLengthAndMtimeWithoutCrossCourseCollisions() throws Exception {
        LessonServer.invalidateLessonContent();
        File dir = new File(store.root(), "key-test");
        assertTrue(dir.mkdirs() || dir.isDirectory());
        File fileA = new File(dir, "a.html");
        Files.write(fileA.toPath(), "raw".getBytes(StandardCharsets.UTF_8));
        AtomicInteger loads = new AtomicInteger();
        byte[] p1 = LessonServer.cachedHtmlBytes("p", fileA, 3L, 111L, () -> { loads.incrementAndGet(); return "P1".getBytes(StandardCharsets.UTF_8); });
        byte[] h1 = LessonServer.cachedHtmlBytes("h", fileA, 3L, 111L, () -> { loads.incrementAndGet(); return "H1".getBytes(StandardCharsets.UTF_8); });
        assertEquals("P1", new String(p1, StandardCharsets.UTF_8));
        assertEquals("H1", new String(h1, StandardCharsets.UTF_8));
        assertEquals(2, loads.get());

        // Repeat with identical keys returns cached bytes (loader must not run again).
        assertEquals("P1", new String(LessonServer.cachedHtmlBytes("p", fileA, 3L, 111L, () -> {
            throw new AssertionError("cache hit must not call loader");
        }), StandardCharsets.UTF_8));

        // Different mtime or length on the same path must load fresh bytes.
        assertEquals("P2", new String(LessonServer.cachedHtmlBytes("p", fileA, 3L, 112L, () -> "P2".getBytes(StandardCharsets.UTF_8)), StandardCharsets.UTF_8));
        assertEquals("P3", new String(LessonServer.cachedHtmlBytes("p", fileA, 4L, 112L, () -> "P3".getBytes(StandardCharsets.UTF_8)), StandardCharsets.UTF_8));
    }

    @Test public void htmlCacheEnforcesEntryCountTotalBytesAndSingleEntryLimits() throws Exception {
        LessonServer.invalidateLessonContent();
        File dir = new File(store.root(), "limits");
        assertTrue(dir.mkdirs() || dir.isDirectory());
        File f = new File(dir, "entry.html");
        Files.write(f.toPath(), new byte[1]);

        // 1) Single-entry > 12 MB is never cached.
        byte[] twelveMbPlus = new byte[12 * 1024 * 1024 + 1];
        Arrays.fill(twelveMbPlus, (byte) 7);
        AtomicInteger bigLoads = new AtomicInteger();
        for (int i = 0; i < 2; i++) {
            byte[] out = LessonServer.cachedHtmlBytes("big", f, 1L, i, () -> { bigLoads.incrementAndGet(); return twelveMbPlus; });
            assertEquals(twelveMbPlus.length, out.length);
        }
        assertEquals(2, bigLoads.get());
        Map<?, ?> cache = htmlCacheMap();
        synchronized (cache) { assertEquals(0, cache.size()); }

        // 2) Total 32 MB bound: 8 entries of 5 MB each (each <= 12 MB single-entry limit) -> >32 MB evicts LRU.
        byte[] fiveMb = new byte[5 * 1024 * 1024];
        Arrays.fill(fiveMb, (byte) 3);
        for (int i = 0; i < 8; i++) {
            LessonServer.cachedHtmlBytes("cap", f, i + 1, i, () -> fiveMb);
        }
        synchronized (cache) {
            long sum = 0;
            for (Object entry : cache.entrySet()) {
                Object val = ((Map.Entry<?, ?>) entry).getValue();
                Field bytesField = val.getClass().getDeclaredField("bytes");
                bytesField.setAccessible(true);
                sum += ((byte[]) bytesField.get(val)).length;
            }
            assertTrue("cache byte sum must be <= 32MB, was " + sum, sum <= 32L * 1024 * 1024);
            assertTrue("cache entry count must be <= 8, was " + cache.size(), cache.size() <= 8);
            assertEquals(sum, htmlCacheBytesField());
        }

        // 3) Entry count bound (8) for small entries.
        LessonServer.invalidateLessonContent();
        byte[] tiny = new byte[256];
        for (int i = 0; i < 25; i++) {
            LessonServer.cachedHtmlBytes("cnt", new File(dir, "f" + i + ".html"), i + 1, 1L, () -> tiny);
        }
        synchronized (cache) {
            assertTrue(cache.size() <= 8);
            assertEquals(8, cache.size());
            assertEquals(8 * 256, htmlCacheBytesField());
        }
    }

    private static Map<?, ?> htmlCacheMap() throws Exception {
        Field field = LessonServer.class.getDeclaredField("HTML_CACHE");
        field.setAccessible(true);
        return (Map<?, ?>) field.get(null);
    }

    private static long htmlCacheBytesField() throws Exception {
        Field field = LessonServer.class.getDeclaredField("htmlCacheBytes");
        field.setAccessible(true);
        return field.getLong(null);
    }

    @Test public void rangeAudioRequestsServe206And416UnchangedAndLibraryInvalidatesOnImportAndRemove() throws Exception {
        File player = writePlayer("rangeCourse", playerHtml("rangeCourse", "RangeCourse"));
        File audio = new File(player.getParentFile(), "audio/track.mp4");
        assertTrue(audio.getParentFile().mkdirs() || audio.getParentFile().isDirectory());
        byte[] audioBytes = new byte[1024];
        for (int i = 0; i < audioBytes.length; i++) audioBytes[i] = (byte) (i % 251);
        Files.write(audio.toPath(), audioBytes);
        String audioUrl = "/lessons/rangeCourse/audio/track.mp4";

        WebResourceResponse r1 = LessonServer.serveLesson(store, request(audioUrl, "bytes=100-199"));
        assertEquals(206, r1.getStatusCode());
        assertEquals("bytes 100-199/1024", r1.getResponseHeaders().get("Content-Range"));
        byte[] slice1 = drain(r1);
        assertEquals(100, slice1.length);
        for (int i = 0; i < 100; i++) assertEquals(audioBytes[100 + i], slice1[i]);

        WebResourceResponse r2 = LessonServer.serveLesson(store, request(audioUrl, "bytes=-50"));
        assertEquals(206, r2.getStatusCode());
        assertEquals("bytes 974-1023/1024", r2.getResponseHeaders().get("Content-Range"));
        assertEquals(50, drain(r2).length);

        WebResourceResponse r3 = LessonServer.serveLesson(store, request(audioUrl, "bytes=1000-"));
        assertEquals(206, r3.getStatusCode());
        assertEquals(24, drain(r3).length);

        WebResourceResponse r416 = LessonServer.serveLesson(store, request(audioUrl, "bytes=9999-"));
        assertEquals(416, r416.getStatusCode());
        assertEquals("bytes */1024", r416.getResponseHeaders().get("Content-Range"));
        assertEquals(0, drain(r416).length);

        // Multi-range falls through to 200 full body (unchanged HEAD semantics).
        WebResourceResponse multi = LessonServer.serveLesson(store, request(audioUrl, "bytes=0-1,5-6"));
        assertEquals(200, multi.getStatusCode());
        assertArrayEquals(audioBytes, drain(multi));

        // Player with Range header is still served as full injected HTML 200 (unchanged HEAD semantics).
        WebResourceResponse pr = LessonServer.serveLesson(store, request("/lessons/rangeCourse/player.html", "bytes=0-10"));
        assertEquals(200, pr.getStatusCode());
        assertArrayEquals(uncachedPlayerBytes(playerHtml("rangeCourse", "RangeCourse")), drain(pr));

        // Library page cached byte[] must invalidate immediately on import and on remove (no 250ms wait).
        String rawTemplate = new String(Files.readAllBytes(java.nio.file.Path.of(
                "src/main/assets/public/listen/library.html")), StandardCharsets.UTF_8);
        ensureLibraryFixedTemplate(rawTemplate);
        byte[] lib0 = drain(LessonServer.serveLibrary(context, store));
        assertTrue(new String(lib0, StandardCharsets.UTF_8).contains("rangeCourse"));

        assertTrue(importFiles("cet4/freshLib/player.html", playerHtml("freshLib", "FreshLibraryCourse")).imported
                .contains("cet4-freshLib"));
        byte[] lib1 = drain(LessonServer.serveLibrary(context, store));
        assertTrue("import must bust library cached bytes immediately: " + new String(lib1, StandardCharsets.UTF_8).length(),
                new String(lib1, StandardCharsets.UTF_8).contains("cet4-freshLib"));

        assertTrue(store.remove("rangeCourse"));
        assertTrue(store.remove("cet4-freshLib"));
        byte[] lib2 = drain(LessonServer.serveLibrary(context, store));
        String lib2Text = new String(lib2, StandardCharsets.UTF_8);
        assertFalse(lib2Text.contains("rangeCourse"));
        assertFalse(lib2Text.contains("cet4-freshLib"));
        assertTrue(lib2Text.contains("\"lessons\":[]"));
    }
}

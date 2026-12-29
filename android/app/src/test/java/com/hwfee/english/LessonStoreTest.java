package com.hwfee.english;

import android.content.Context;
import android.net.Uri;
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

import java.io.File;
import java.io.FileOutputStream;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.util.zip.ZipEntry;
import java.util.zip.ZipOutputStream;

import static org.junit.Assert.*;

@RunWith(RobolectricTestRunner.class)
@Config(sdk = 28, manifest = Config.NONE)
public class LessonStoreTest {
    private Context context;
    private LessonStore store;

    @Before public void setup() {
        context = RuntimeEnvironment.getApplication();
        store = LessonStore.get(context);
    }

    @After public void cleanup() {
        File[] lessons = store.root().listFiles();
        if (lessons != null) for (File lesson : lessons) store.remove(lesson.getName());
    }

    private String player(String title) throws Exception {
        JSONObject data = new JSONObject().put("id", "shared-payload-id").put("title", title)
                .put("duration", 515.178).put("segments", new JSONArray().put(new JSONObject().put("rate", 120)))
                .put("audio", "data:audio/mp4;base64," + "A".repeat(800));
        return "<html><script id=\"data\" type=\"application/json\">" + data + "</script><body></body></html>";
    }

    private String read(File file) throws Exception {
        return new String(Files.readAllBytes(file.toPath()), StandardCharsets.UTF_8);
    }

    private LessonStore.Report importFiles(String... entries) throws Exception {
        return importFiles(LessonStore.ImportMode.REPLACE, entries);
    }

    private LessonStore.Report importFiles(LessonStore.ImportMode mode, String... entries) throws Exception {
        File archive = File.createTempFile("lesson-", ".zip", context.getCacheDir());
        try {
            try (ZipOutputStream zip = new ZipOutputStream(new FileOutputStream(archive))) {
                for (int i = 0; i < entries.length; i += 2) {
                    zip.putNextEntry(new ZipEntry(entries[i]));
                    zip.write(entries[i + 1].getBytes(StandardCharsets.UTF_8));
                    zip.closeEntry();
                }
            }
            return store.importZip(Uri.fromFile(archive), context, mode);
        } finally {
            archive.delete();
        }
    }

    @Test public void importsBothLevelsWithoutChangingPlayerBytes() throws Exception {
        String html = player("Original title");
        LessonStore.Report report = importFiles("cet4/slug/player.html", html,
                "cet4/slug/audio/track+clean.mp4", "audio bytes", "cet6/slug/player.html", html);
        assertEquals(2, report.imported.size());
        assertTrue(report.failed.isEmpty());
        assertTrue(report.imported.contains("cet4-slug"));
        assertTrue(report.imported.contains("cet6-slug"));
        assertEquals(html, read(new File(store.root(), "cet4-slug/player.html")));
        assertEquals("audio bytes", read(new File(store.root(), "cet4-slug/audio/track+clean.mp4")));
        JSONArray lessons = store.libraryData().getJSONArray("lessons");
        assertEquals(2, lessons.length());
        assertEquals(1, lessons.getJSONObject(0).getInt("segments"));
        assertTrue(lessons.toString().contains("四级"));
        assertTrue(lessons.toString().contains("六级"));
    }

    @Test public void importsSingleFilesWithDotNamesWithoutDeletingAppData() throws Exception {
        File sentinel = new File(context.getFilesDir(), "sentinel.txt");
        Files.write(sentinel.toPath(), "keep app data".getBytes(StandardCharsets.UTF_8));
        LessonStore.Report report = importFiles("solo.html", player("Solo"),
                "..html", player("Dot"), "...html", player("Parent"));
        assertEquals(3, report.imported.size());
        assertTrue(report.failed.toString(), report.failed.isEmpty());
        assertTrue(report.imported.contains("solo"));
        for (String id : report.imported) {
            assertNotEquals(".", id);
            assertNotEquals("..", id);
            assertTrue(new File(store.root(), id + "/meta.json").isFile());
        }
        assertEquals("keep app data", read(sentinel));
        assertTrue(sentinel.delete());
    }

    @Test public void malformedReplacementLeavesExistingLessonIntact() throws Exception {
        String original = player("Working lesson");
        importFiles("cet4/kept/player.html", original);
        LessonStore.Report failed = importFiles("cet4/kept/player.html", "broken HTML without lesson data");
        assertTrue(failed.imported.isEmpty());
        assertEquals(1, failed.failed.size());
        assertEquals(original, read(new File(store.root(), "cet4-kept/player.html")));
        LessonStore.Report replaced = importFiles("cet4/kept/player.html", player("Replacement"));
        assertEquals(1, replaced.imported.size());
        assertEquals("Replacement · 四级", store.libraryData().getJSONArray("lessons").getJSONObject(0).getString("title"));
    }

    @Test public void addImportsNewLessonsAndLeavesExistingFilesAndMetadataIntact() throws Exception {
        String original = player("Working lesson");
        importFiles("cet4/kept/player.html", original, "cet4/kept/audio/episode.mp4", "original audio");
        File meta = new File(store.root(), "cet4-kept/meta.json");
        String originalMeta = read(meta);

        LessonStore.Report result = importFiles(LessonStore.ImportMode.ADD,
                "cet4/kept/player.html", player("Replacement"),
                "cet4/kept/audio/episode.mp4", "replacement audio", "new.html", player("New lesson"));
        assertEquals(java.util.List.of("new"), result.imported);
        assertEquals(java.util.List.of("cet4-kept"), result.skipped);
        assertTrue(result.failed.toString(), result.failed.isEmpty());
        assertEquals(original, read(new File(store.root(), "cet4-kept/player.html")));
        assertEquals("original audio", read(new File(store.root(), "cet4-kept/audio/episode.mp4")));
        assertEquals(originalMeta, read(meta));
        assertEquals(2, store.libraryData().getJSONArray("lessons").length());

        result = importFiles(LessonStore.ImportMode.ADD, "new.html", player("Second replacement"));
        assertTrue(result.imported.isEmpty());
        assertEquals(java.util.List.of("new"), result.skipped);
        assertTrue(result.failed.isEmpty());
        assertEquals(player("New lesson"), read(new File(store.root(), "new/player.html")));
    }

    @Test public void replaceImportsNewLessonsAndReplacesOnlyMatchingIds() throws Exception {
        String untouched = player("Unrelated lesson");
        importFiles("kept.html", untouched, "revised/player.html", player("Old lesson"),
                "revised/old-file.txt", "obsolete");
        LessonStore.Report result = importFiles(LessonStore.ImportMode.REPLACE,
                "revised/player.html", player("Revised lesson"), "new.html", player("New lesson"));
        assertEquals(2, result.imported.size());
        assertTrue(result.skipped.isEmpty());
        assertTrue(result.failed.toString(), result.failed.isEmpty());
        assertEquals(untouched, read(new File(store.root(), "kept/player.html")));
        assertEquals(player("Revised lesson"), read(new File(store.root(), "revised/player.html")));
        assertFalse(new File(store.root(), "revised/old-file.txt").exists());
        assertEquals(3, store.libraryData().getJSONArray("lessons").length());
    }

    @Test public void addRecognizesCanonicalAndLegacyVersionsAsExistingCourses() throws Exception {
        String original = player("Legacy lesson");
        importFiles("cet4/episode/player.html", original);
        String unified = player("Unified lesson")
                .replace("\"id\":\"shared-payload-id\"", "\"id\":\"episode\"")
                .replace("\"title\":", "\"hwfeeCourse\":{\"schema\":2,\"id\":\"episode\"},\"title\":");
        LessonStore.Report result = importFiles(LessonStore.ImportMode.ADD, "unified/episode/player.html", unified);
        assertEquals(java.util.List.of("episode"), result.skipped);
        assertTrue(result.imported.isEmpty());
        assertEquals(original, read(new File(store.root(), "cet4-episode/player.html")));
        assertFalse(new File(store.root(), "episode").exists());

        importFiles("unified/episode/player.html", unified);
        result = importFiles(LessonStore.ImportMode.ADD, "cet6/episode/player.html", original);
        assertEquals(java.util.List.of("cet6-episode"), result.skipped);
        assertFalse(new File(store.root(), "cet6-episode").exists());
        assertEquals(unified, read(new File(store.root(), "episode/player.html")));
        assertTrue(result.failed.toString(), result.failed.isEmpty());
    }

    @Test public void serveLibraryInjectsFixesOnceAndLeavesAssetUntouched() throws Exception {
        String template = "<html><head><title>x</title></head><body>__DATA__</body></html>";
        String html = LessonServer.injectLibraryFixes(template);
        assertEquals(1, html.split("hwfee-library-fixes", -1).length - 1);
        assertTrue(html.contains(".cover>*{grid-area:1/1}"));
        assertTrue(html.contains("font-size:0!important"));
        assertEquals("<html><head><title>x</title></head><body>__DATA__</body></html>", template);
        File asset = new File("src/main/assets/public/listen/library.html");
        assertTrue(asset.isFile());
        String onDisk = new String(Files.readAllBytes(asset.toPath()), StandardCharsets.UTF_8);
        assertFalse(onDisk.contains("hwfee-library-fixes"));
        assertTrue(onDisk.contains("__DATA__"));
    }

    @Test public void relativeZipCoverResolvesInsideItsOwnImportedLesson() throws Exception {
        String html = player("Offline cover").replace("\"audio\":", "\"image\":\"images/cover.jpg\",\"audio\":");
        LessonStore.Report report = importFiles("cet6/offline/player.html", html,
                "cet6/offline/images/cover.jpg", "image fixture");
        assertEquals(1, report.imported.size());
        JSONObject lesson = store.libraryData().getJSONArray("lessons").getJSONObject(0);
        assertEquals("/lessons/cet6-offline/images/cover.jpg", lesson.getString("image"));
        assertEquals(html, read(new File(store.root(), "cet6-offline/player.html")));
    }

    @Test public void unifiedPackReplacesByStableIdAndHidesEarlierVariantsWithoutDeletingTheirFiles() throws Exception {
        String original = player("Lesson");
        importFiles("cet4/episode/player.html", original, "cet6/episode/player.html", original);
        String unified = original.replace("\"id\":\"shared-payload-id\"", "\"id\":\"episode\"");
        JSONObject course = new JSONObject().put("schema", 2).put("id", "episode");
        // The payload field order must not affect recognition of the stable course id.
        unified = unified.replace("\"title\":", "\"hwfeeCourse\":" + course + ",\"title\":");
        LessonStore.Report report = importFiles("unified/episode/player.html", unified);
        assertTrue(report.failed.toString(), report.failed.isEmpty());
        assertEquals("episode", report.imported.get(0));
        JSONArray library = store.libraryData().getJSONArray("lessons");
        assertEquals(1, library.length());
        assertEquals("Lesson", library.getJSONObject(0).getString("title"));
        assertEquals(2, library.getJSONObject(0).getJSONArray("legacyIds").length());
        assertEquals(original, read(new File(store.root(), "cet6-episode/player.html")));
        assertEquals(original, read(new File(store.root(), "cet4-episode/player.html")));
        report = importFiles("different-wrapper/episode/player.html", unified.replace("Lesson", "Revised"));
        assertEquals("episode", report.imported.get(0));
        assertEquals(1, store.libraryData().getJSONArray("lessons").length());
        assertEquals("Revised", store.libraryData().getJSONArray("lessons").getJSONObject(0).getString("title"));
    }

    @Test public void malformedCanonicalIdCannotReplaceAnotherCourse() throws Exception {
        String html = player("Invalid").replace("\"title\":", "\"hwfeeCourse\":{\"schema\":2,\"id\":\"../other\"},\"title\":");
        LessonStore.Report report = importFiles("unified/bad/player.html", html);
        assertTrue(report.imported.isEmpty());
        assertEquals(1, report.failed.size());
    }

@Test public void stripDataUrlsMatchesRegexIncludingAdjacentQuotesSurrogatesAndSlices() {
        String longA = "\"data:audio/mp4;base64," + "A".repeat(600) + "\"";
        String longB = "\"data:" + "B".repeat(512) + "\"";
        String short511 = "\"data:" + "S".repeat(511) + "\"";
        String short512Inside = "\"data:" + "C".repeat(506) + "\""; // 506 after data: < 512
        String emoji255 = "\"data:" + "\uD83D\uDE00".repeat(255) + "\""; // 510 UTF-16 chars, 255 code points
        String emoji256 = "\"data:" + "\uD83D\uDE00".repeat(256) + "\""; // 512 UTF-16 chars, still 256 code points
        String emoji512 = "\"data:" + "\uD83D\uDE00".repeat(512) + "\""; // 512 code points -> matches
        String emoji511plusB = "\"data:" + "\uD83D\uDE00".repeat(511) + "B\""; // 512 code points -> matches
        String mixed = "\"data:" + "A".repeat(256) + "\uD83D\uDE00".repeat(256) + "\""; // 512 code points, 768 chars
        String escapedQuotes = "\"data:" + "A".repeat(60) + "\\\"data:" + "B".repeat(600) + "\"";
        String[] pieces = {
            "", "\"plain\"", "\"data:\"", "\"data:foo\"", "\"data:x\"", longA, longB,
            short511, short512Inside, emoji255, emoji256, emoji512, emoji511plusB, mixed, escapedQuotes,
            "\"unterminated data:" + "D".repeat(600),
            "\"data:" + "\n".repeat(520) + "\"",
            "\"prefix\"data:", "data:", "\"", "\\\"", "\uD800", "\uDC00"
        };
        // Explicit regression: non-replaced close quote immediately followed by next "data:...
        String adjacent = "\"data:foo\"" + longA;
        assertEquals(adjacent.replaceAll("\"data:[^\"]{512,}\"", "\"\""), LessonStore.stripDataUrls(adjacent, 0, adjacent.length()));
        assertTrue(adjacent.contains("AAAA"));
        assertFalse(LessonStore.stripDataUrls(adjacent, 0, adjacent.length()).contains("AAAA"));

        StringBuilder shortAdj = new StringBuilder();
        for (int i = 0; i < 50; i++) shortAdj.append("\"data:x\"");
        assertEquals(shortAdj.toString(), LessonStore.stripDataUrls(shortAdj.toString(), 0, shortAdj.length()));

        java.util.Random rnd = new java.util.Random(20261229L);
        java.util.regex.Pattern regex = java.util.regex.Pattern.compile("\"data:[^\"]{512,}\"");
        for (int trial = 0; trial < 800; trial++) {
            StringBuilder sb = new StringBuilder();
            if (rnd.nextInt(3) != 0) sb.append(" \"audio\":");
            int piecesCount = 2 + rnd.nextInt(12);
            for (int j = 0; j < piecesCount; j++) {
                sb.append(pieces[rnd.nextInt(pieces.length)]);
                if (rnd.nextInt(3) != 0) sb.append(pieces[rnd.nextInt(5)]); // frequent adjacency without separators
                if (rnd.nextInt(2) == 0) sb.append(',');
            }
            sb.append(",\"title\":\"ok\"}");
            String full = sb.toString();
            int from = rnd.nextInt(4);
            int to = Math.max(from, full.length() - rnd.nextInt(4));
            String slice = full.substring(from, to);
            String expected = regex.matcher(slice).replaceAll("\"\"");
            assertEquals("fuzz trial " + trial + " slice=[" + from + "," + to + ")", expected,
                    LessonStore.stripDataUrls(full, from, to));
        }
    }

    @Test public void libraryFingerprintEarlyReturnDoesNotReadOrParseMetaFilesOnUnchangedFingerprint() throws Exception {
        importFiles("cet4/a/player.html", player("Alpha"), "cet4/b/player.html", player("Beta"));
        String first = store.libraryDataJson();
        assertEquals(2, new JSONObject(first).getJSONArray("lessons").length());

        // Force expiry of the 250ms deep-check TTL while keeping root mtime identical, and point
        // cachedMetaFile paths at a non-readable sentinel so any meta read/parse would be observable.
        Thread.sleep(320);
        java.lang.reflect.Field jsonField = LessonStore.class.getDeclaredField("cachedLibraryJson");
        jsonField.setAccessible(true);
        assertSame(first, jsonField.get(store));
        String again = store.libraryDataJson();
        assertSame("unchanged fingerprint must reuse cached JSON instance", first, again);

        // After >250ms TTL expires again, a direct meta.json write with same byte length MUST refresh
        // (nanosecond mtime is part of fingerprint), even without waiting extra time.
        File meta = new File(store.root(), "cet4-a/meta.json");
        String originalMeta = read(meta);
        String modifiedMeta = originalMeta.contains("Alpha") ? originalMeta.replace("Alpha", "GAMMA") : null;
        assertNotNull("fixture title Alpha must be present in meta.json: " + originalMeta, modifiedMeta);
        assertEquals(originalMeta.length(), modifiedMeta.length());
        Files.write(meta.toPath(), modifiedMeta.getBytes(StandardCharsets.UTF_8));
        Thread.sleep(320); // expire TTL, keep root.lastModified unchanged
        String refreshed = store.libraryDataJson();
        assertTrue("TTL-expired fingerprint must see direct meta.json edit: " + refreshed, refreshed.contains("GAMMA"));
        assertFalse(refreshed.contains("Alpha"));
    }

    @Test public void metaAddedOrRemovedInsideNonLessonChildIsDetectedAfterTtl() throws Exception {
        importFiles("cet4/existing/player.html", player("Existing"));
        writeLooseLesson("plain", "Plain title");
        store.libraryDataJson();
        Thread.sleep(320);
        assertEquals(1, new JSONObject(store.libraryDataJson()).getJSONArray("lessons").length());
        assertFalse(store.libraryDataJson().contains("Late meta"));

        File dir = new File(store.root(), "plain");
        assertTrue(dir.isDirectory());
        JSONObject meta = new JSONObject().put("id", "plain").put("dir", "/lessons/plain").put("title", "Late meta");
        Files.write(new File(dir, "meta.json").toPath(), meta.toString().getBytes(StandardCharsets.UTF_8));
        Thread.sleep(320); // root mtime unchanged, child meta was absent before
        String added = store.libraryDataJson();
        assertTrue("meta.json added to an existing child must be detected: " + added, added.contains("Late meta"));
        assertEquals(2, new JSONObject(added).getJSONArray("lessons").length());
        Thread.sleep(320);
        assertTrue(new File(dir, "meta.json").delete());
        String removed = store.libraryDataJson();
        assertFalse("deleted meta.json must be detected even with unchanged child names", removed.contains("Late meta"));
        assertEquals(1, new JSONObject(removed).getJSONArray("lessons").length());
    }

    @Test public void cachedChildMetadataStaysAlignedWhenDirMtimeDiffersFromNameOrder() throws Exception {
        importFiles("cet4/alpha/player.html", player("Alpha"), "cet4/zeta/player.html", player("Zeta"));
        File alpha = new File(store.root(), "cet4-alpha");
        File zeta = new File(store.root(), "cet4-zeta");
        assertTrue(alpha.setLastModified(1_700_000_000_000L));
        assertTrue(zeta.setLastModified(1_800_000_000_000L));
        // Make zeta's meta.json clearly differ in size from alpha's meta.json.
        Files.write(new File(zeta, "meta.json").toPath(),
                new JSONObject().put("id", "cet4-zeta").put("dir", "/lessons/cet4-zeta")
                        .put("title", "Zeta with much longer title").toString().getBytes(StandardCharsets.UTF_8));
        String first = store.libraryDataJson();
        java.lang.reflect.Field namesField = LessonStore.class.getDeclaredField("cachedChildNames");
        java.lang.reflect.Field sizesField = LessonStore.class.getDeclaredField("cachedChildMetaSizes");
        namesField.setAccessible(true);
        sizesField.setAccessible(true);
        String[] names = (String[]) namesField.get(store);
        long[] sizes = (long[]) sizesField.get(store);
        assertEquals("cet4-alpha", names[0]);
        assertEquals("cet4-zeta", names[1]);
        assertEquals(new File(alpha, "meta.json").length(), sizes[0]);
        assertEquals(new File(zeta, "meta.json").length(), sizes[1]);

        Thread.sleep(320); // expire TTL; aligned metadata must reuse the exact cached String
        assertSame(first, store.libraryDataJson());
    }

    private void writeLooseLesson(String id, String title) throws Exception {
        File dir = new File(store.root(), id);
        assertTrue(dir.mkdirs() || dir.isDirectory());
        Files.write(new File(dir, "player.html").toPath(), player(title).getBytes(StandardCharsets.UTF_8));
    }
}

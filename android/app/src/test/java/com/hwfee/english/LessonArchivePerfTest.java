package com.hwfee.english;

import org.json.JSONArray;
import org.json.JSONObject;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.FilterInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.security.MessageDigest;
import java.util.Arrays;
import java.util.Comparator;
import java.util.List;
import java.util.Map;
import java.util.Random;
import java.util.TreeMap;
import java.util.zip.ZipEntry;
import java.util.zip.ZipOutputStream;

import static org.junit.Assert.assertArrayEquals;
import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertTrue;

/** Deterministic + timing benchmark for LessonArchive extraction and list payload pass-through. */
public class LessonArchivePerfTest {
    @Rule public TemporaryFolder temporaryFolder = new TemporaryFolder();

    private static final class CountingInputStream extends FilterInputStream {
        long readCalls;
        long bytesRead;

        CountingInputStream(InputStream in) {
            super(in);
        }

        @Override public int read() throws IOException {
            readCalls++;
            int value = super.read();
            if (value != -1) bytesRead++;
            return value;
        }

        @Override public int read(byte[] b, int off, int len) throws IOException {
            readCalls++;
            int n = super.read(b, off, len);
            if (n > 0) bytesRead += n;
            return n;
        }
    }

    private static final class Sample {
        final long medianMs;
        final long rawReadCalls;
        final long rawBytesRead;
        final int filesWritten;
        final long bytesWritten;

        Sample(long medianMs, long rawReadCalls, long rawBytesRead,
               int filesWritten, long bytesWritten) {
            this.medianMs = medianMs;
            this.rawReadCalls = rawReadCalls;
            this.rawBytesRead = rawBytesRead;
            this.filesWritten = filesWritten;
            this.bytesWritten = bytesWritten;
        }
    }

    private static long median(long[] values) {
        long[] copy = values.clone();
        Arrays.sort(copy);
        return copy[copy.length / 2];
    }

    private static void buildRealisticZip(File zipFile, TreeMap<String, byte[]> expected) throws IOException {
        Random random = new Random(20261229L);
        byte[] audio = new byte[1500 * 1024];
        random.nextBytes(audio);
        StringBuilder sentenceBlock = new StringBuilder();
        for (int i = 0; i < 900; i++) {
            sentenceBlock.append("{\"n\":").append(i).append(",\"t\":\"第").append(i)
                    .append("句中英对照讲义内容 sample transcript line with words\"},");
        }
        String html = "<!doctype html><html><head><title>精听</title></head><body><script id=\"data\" type=\"application/json\">"
                + "{\"segments\":[" + sentenceBlock + "]}</script>" + sentenceBlock + "</body></html>";
        byte[] htmlBytes = html.getBytes(StandardCharsets.UTF_8);
        byte[] metaBytes = "{\"title\":\"Benchmark lesson\",\"duration\":3600,\"rate\":130}".getBytes(StandardCharsets.UTF_8);
        byte[] notesBytes = new byte[12 * 1024];
        random.nextBytes(notesBytes);

        try (ZipOutputStream out = new ZipOutputStream(new FileOutputStream(zipFile))) {
            out.setLevel(4);
            for (int lesson = 0; lesson < 39; lesson++) {
                String base = (lesson % 2 == 0 ? "cet4/slug-" : "cet6/slug-") + lesson + "/";
                put(out, expected, base + "player.html", htmlBytes, random);
                out.putNextEntry(new ZipEntry(base + "audio/")); // explicit directory entry
                out.closeEntry();
                put(out, expected, base + "audio/episode.mp4", audio, random);
                put(out, expected, base + "source-meta.json", metaBytes, random);
                for (int part = 0; part < 8; part++) {
                    put(out, expected, base + "notes/section-" + part + ".md", notesBytes, random);
                }
                if (lesson % 7 == 0) {
                    // Skipped macOS metadata entries still decompress and charge the byte budget.
                    put(out, expected, "__MACOSX/" + base + "._player.html", new byte[2048], random, true);
                }
            }
        }
    }

    private static void put(ZipOutputStream out, TreeMap<String, byte[]> expected, String name,
                            byte[] payload, Random random, boolean skipFromExpected) throws IOException {
        out.putNextEntry(new ZipEntry(name));
        out.write(payload);
        out.closeEntry();
        if (!skipFromExpected) expected.put(name, payload);
    }

    private static void put(ZipOutputStream out, TreeMap<String, byte[]> expected, String name,
                            byte[] payload, Random random) throws IOException {
        put(out, expected, name, payload, random, false);
    }

    private static long[] countExtractedTree(File root, long[] countAndBytes) {
        File[] children = root.listFiles();
        if (children != null) {
            for (File child : children) {
                if (child.isDirectory()) countExtractedTree(child, countAndBytes);
                else {
                    countAndBytes[0]++;
                    countAndBytes[1] += child.length();
                }
            }
        }
        return countAndBytes;
    }

    private static byte[] treeDigest(File root, File base) throws Exception {
        MessageDigest digest = MessageDigest.getInstance("SHA-256");
        TreeMap<String, byte[]> files = new TreeMap<>();
        collectFiles(base, root, files);
        for (var entry : files.entrySet()) {
            digest.update(entry.getKey().getBytes(StandardCharsets.UTF_8));
            digest.update((byte) 0);
            digest.update(MessageDigest.getInstance("SHA-256").digest(entry.getValue()));
        }
        return digest.digest();
    }

    private static void collectFiles(File base, File dir, TreeMap<String, byte[]> out) throws IOException {
        File[] children = dir.listFiles();
        if (children == null) return;
        Arrays.sort(children, Comparator.comparing(File::getName));
        for (File child : children) {
            if (child.isDirectory()) collectFiles(base, child, out);
            else out.put(base.toURI().relativize(child.toURI()).getPath(), Files.readAllBytes(child.toPath()));
        }
    }

    @Test public void benchmarkRealisticLibraryExtraction() throws Exception {
        File zipFile = new File(temporaryFolder.getRoot(), "library.zip");
        TreeMap<String, byte[]> expected = new TreeMap<>();
        buildRealisticZip(zipFile, expected);

        // Warmup JIT
        File warmDir = new File(temporaryFolder.getRoot(), "warm");
        try (InputStream raw = new FileInputStream(zipFile)) {
            LessonArchive.extract(raw, warmDir, LessonArchive.MAX_BYTES);
        }
        assertEquals(expected.size(), countExtractedTree(warmDir, new long[2])[0]);
        byte[] warmDigest = treeDigest(warmDir, warmDir);
        LessonPath.deleteLessonTree(warmDir);

        long[] times = new long[5];
        Sample last = null;
        for (int i = 0; i < times.length; i++) {
            File dest = new File(temporaryFolder.getRoot(), "extract-" + i);
            CountingInputStream counting = new CountingInputStream(new FileInputStream(zipFile));
            long t0 = System.nanoTime();
            try (InputStream in = counting) {
                LessonArchive.extract(in, dest, LessonArchive.MAX_BYTES);
            }
            long elapsedMs = (System.nanoTime() - t0) / 1_000_000L;
            long[] stats = countExtractedTree(dest, new long[2]);
            last = new Sample(elapsedMs, counting.readCalls, counting.bytesRead,
                    (int) stats[0], stats[1]);
            times[i] = elapsedMs;
            assertArrayEquals(warmDigest, treeDigest(dest, dest));
            LessonPath.deleteLessonTree(dest);
        }

        long rawBytesExpected = expected.values().stream().mapToLong(b -> b.length).sum();
        assertEquals(last.filesWritten, expected.size());
        assertEquals(rawBytesExpected, last.bytesWritten);
        System.out.printf(java.util.Locale.ROOT,
                "[ARCHIVE_PERF] zipFileBytes=%d uncompBytes=%d files=%d medianMs=%d rawReadCalls=%d rawBytesRead=%d%n",
                zipFile.length(), last.bytesWritten, last.filesWritten, median(times),
                last.rawReadCalls, last.rawBytesRead);
        assertTrue(zipFile.length() > 0);
    }

    @Test public void benchmarkListPayloadSerializationVsCachedString() throws Exception {
        JSONArray lessons = new JSONArray();
        for (int i = 0; i < 39; i++) {
            lessons.put(new JSONObject()
                    .put("id", "lesson-" + i)
                    .put("dir", "/lessons/lesson-" + i)
                    .put("title", "Lesson title 第 " + i + " 课")
                    .put("podcast", "Six Minute English")
                    .put("image", "/lessons/lesson-" + i + "/images/cover.jpg")
                    .put("legacyIds", Arrays.asList("cet4-" + i, "cet6-" + i))
                    .put("segments", 40).put("duration", 3600.0).put("rate", 132)
                    .put("rate_unit", "wpm").put("importedAt", 1798000000000L + i));
        }
        String cachedJson = new JSONObject().put("ui", "zh").put("lessons", lessons).toString();

        int iterations = 2000;
        // Warmup
        for (int i = 0; i < 200; i++) new JSONObject(cachedJson).toString();

        long t0 = System.nanoTime();
        long sink = 0;
        for (int i = 0; i < iterations; i++) sink += new JSONObject(cachedJson).toString().length();
        long oldMs = (System.nanoTime() - t0) / 1_000_000L;

        long t1 = System.nanoTime();
        for (int i = 0; i < iterations; i++) sink += cachedJson.length();
        long newMs = (System.nanoTime() - t1) / 1_000_000L;

        assertTrue(sink > 0);
        assertEquals(new JSONObject(cachedJson).getJSONArray("lessons").length(), lessons.length());
        System.out.printf(java.util.Locale.ROOT,
                "[LIST_JSON_PERF] iterations=%d oldParsePlusStringifyMs=%d newPassThroughMs=%d%n",
                iterations, oldMs, newMs);
        assertTrue(oldMs > 0);
    }
}

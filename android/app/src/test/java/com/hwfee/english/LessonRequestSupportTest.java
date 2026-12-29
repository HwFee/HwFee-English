package com.hwfee.english;

import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

import java.io.File;
import java.io.RandomAccessFile;
import java.nio.file.Files;

import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertArrayEquals;
import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

public class LessonRequestSupportTest {
    @Rule public TemporaryFolder temporaryFolder = new TemporaryFolder();

    @Test public void resolvesDecodedPathsAndPreservesPlusAndPercentNames() throws Exception {
        File root = temporaryFolder.newFolder("lessons");
        File lesson = new File(root, "lesson..id");
        assertTrue(lesson.mkdir());
        File asset = new File(lesson, "track+100%.mp4");
        assertTrue(asset.createNewFile());

        assertEquals(asset.getCanonicalFile(), LessonRequestSupport.resolveLessonFile(
                root, "lesson..id/track+100%.mp4"));
        assertNull(LessonRequestSupport.resolveLessonFile(root, "../outside"));
        assertNull(LessonRequestSupport.resolveLessonFile(root, ""));
    }

    @Test public void rejectsCanonicalPathsThatEscapeThroughSymlinks() throws Exception {
        File root = temporaryFolder.newFolder("lessons");
        File outside = temporaryFolder.newFolder("outside");
        SymlinkSupport.createOrSkip(new File(root, "linked").toPath(), outside.toPath());
        assertNull(LessonRequestSupport.resolveLessonFile(root, "linked/secret.txt"));
        File realLesson = new File(root, "real-lesson");
        assertTrue(realLesson.mkdir());
        assertTrue(new File(outside, "secret.html").createNewFile());
        SymlinkSupport.createOrSkip(new File(realLesson, "player.html").toPath(),
                new File(outside, "secret.html").toPath());
        assertNull(LessonRequestSupport.resolveLessonFile(root, "real-lesson"));
    }

    @Test public void escapesLessThanBeforeEmbeddingJsonInScript() {
        String escaped = LessonRequestSupport.escapeJsonForHtmlScript(
                "{\"title\":\"</script><script>alert(1)</script>\"}");
        assertEquals("{\"title\":\"\\u003c/script>\\u003cscript>alert(1)\\u003c/script>\"}", escaped);
        assertFalse(escaped.contains("<"));
    }

    @Test public void parsesSingleRangesAndRejectsUnsatisfiableOrMultipleRanges() {
        assertArrayEquals(new long[]{0, 3}, LessonRequestSupport.parseRange("bytes=0-3", 10));
        assertArrayEquals(new long[]{6, 9}, LessonRequestSupport.parseRange("bytes=-4", 10));
        assertArrayEquals(new long[]{0, 9}, LessonRequestSupport.parseRange("bytes=-40", 10));
        assertNull(LessonRequestSupport.parseRange("bytes=10-11", 10));
        assertNull(LessonRequestSupport.parseRange("bytes=--1", 10));
        assertTrue(LessonRequestSupport.isMultiRange("bytes=0-0,1-1"));
        assertNull(LessonRequestSupport.parseRange("bytes=0-0,1-1", 10));
    }

    @Test public void rangeStreamReturnsZeroForZeroLengthReadsEvenAtEnd() throws Exception {
        File file = temporaryFolder.newFile("range.bin");
        Files.write(file.toPath(), new byte[]{1});
        try (LessonRequestSupport.RangeStream stream = new LessonRequestSupport.RangeStream(
                new RandomAccessFile(file, "r"), 0)) {
            assertEquals(0, stream.read(new byte[0], 0, 0));
            assertEquals(-1, stream.read(new byte[1], 0, 1));
        }
    }

@Test public void nonExistentPathLaterCreatedAsDirectoryResolvesPlayerHtml() throws Exception {
        File root = temporaryFolder.newFolder("lessons-late-dir");
        File lesson = new File(root, "lesson");
        assertNull(LessonRequestSupport.resolveLessonFile(root, "lesson"));
        assertTrue(lesson.mkdir());
        assertNull(LessonRequestSupport.resolveLessonFile(root, "lesson"));
        File player = new File(lesson, "player.html");
        Files.write(player.toPath(), "player-body".getBytes(StandardCharsets.UTF_8));

        File resolved = LessonRequestSupport.resolveLessonFile(root, "lesson");
        assertNotNull(resolved);
        assertEquals(player.getCanonicalFile(), resolved);
        assertEquals(player.getCanonicalFile(), LessonRequestSupport.resolveLessonFile(root, "lesson"));
    }

    @Test public void repeated404ProbesNeverPoisonSubsequentFileCreation() throws Exception {
        File root = temporaryFolder.newFolder("lessons-404");
        Map<?, ?> cache = resolvedPathsMap();
        int sizeBefore;
        synchronized (cache) { sizeBefore = cache.size(); }
        for (int i = 0; i < 600; i++) {
            assertNull(LessonRequestSupport.resolveLessonFile(root, "course/audio/track.mp4"));
        }
        synchronized (cache) {
            assertEquals("404 probes must not populate RESOLVED_PATHS", sizeBefore, cache.size());
        }
        File audio = new File(root, "course/audio/track.mp4");
        assertTrue(audio.getParentFile().mkdirs());
        Files.write(audio.toPath(), new byte[]{1, 2, 3});
        assertEquals(audio.getCanonicalFile(), LessonRequestSupport.resolveLessonFile(root, "course/audio/track.mp4"));
        synchronized (cache) {
            assertTrue(cache.containsValue(audio.getCanonicalFile()));
        }
    }

    @Test public void cachedFileReplacedByDirectoryOrDeletedIsNotServedStale() throws Exception {
        File root = temporaryFolder.newFolder("lessons-replaced");
        File entry = new File(root, "entry");
        Files.write(entry.toPath(), "file".getBytes(StandardCharsets.UTF_8));
        assertEquals(entry.getCanonicalFile(), LessonRequestSupport.resolveLessonFile(root, "entry"));

        assertTrue(entry.delete());
        assertTrue(entry.mkdir());
        assertNull(LessonRequestSupport.resolveLessonFile(root, "entry"));

        File player = new File(entry, "player.html");
        Files.write(player.toPath(), "dir-player".getBytes(StandardCharsets.UTF_8));
        assertEquals(player.getCanonicalFile(), LessonRequestSupport.resolveLessonFile(root, "entry"));

        assertTrue(player.delete());
        assertNull(LessonRequestSupport.resolveLessonFile(root, "entry"));
    }

    @Test public void concurrentRootSwitchingNeverObservesTornCanonicalPair() throws Exception {
        File base = temporaryFolder.getRoot();
        List<File> roots = new ArrayList<>();
        List<String> canonicalPaths = new ArrayList<>();
        for (int i = 0; i < 8; i++) {
            File root = new File(base, "root-" + i);
            File lessonDir = new File(root, "course-" + i);
            assertTrue(lessonDir.mkdirs());
            Files.write(new File(lessonDir, "player.html").toPath(),
                    ("player-" + i).getBytes(StandardCharsets.UTF_8));
            roots.add(root);
            canonicalPaths.add(root.getCanonicalFile().getPath());
        }
        LessonRequestSupport.invalidateResolvedPaths();
        ExecutorService pool = Executors.newFixedThreadPool(8);
        try {
            CountDownLatch start = new CountDownLatch(1);
            AtomicReference<String> failure = new AtomicReference<>();
            List<Future<?>> futures = new ArrayList<>();
            for (int t = 0; t < 8; t++) {
                final int offset = t;
                futures.add(pool.submit(() -> {
                    start.await();
                    for (int step = 0; step < 1500 && failure.get() == null; step++) {
                        int idx = (step * 3 + offset) % roots.size();
                        File root = roots.get(idx);
                        File resolved = LessonRequestSupport.resolveLessonFile(root, "course-" + idx);
                        if (resolved == null) {
                            failure.set("expected player.html for root " + idx + " got null");
                            break;
                        }
                        String path = resolved.getPath();
                        String expectedPrefix = canonicalPaths.get(idx) + File.separator + "course-" + idx + File.separator;
                        if (!path.startsWith(expectedPrefix)) {
                            failure.set("torn pair: root " + idx + " canonicalPrefix=" + canonicalPaths.get(idx)
                                    + " but resolved=" + path);
                            break;
                        }
                        String content = new String(Files.readAllBytes(resolved.toPath()), StandardCharsets.UTF_8);
                        if (!("player-" + idx).equals(content)) {
                            failure.set("wrong content for root " + idx + ": " + content);
                            break;
                        }
                    }
                    return null;
                }));
            }
            start.countDown();
            for (Future<?> future : futures) future.get(20, TimeUnit.SECONDS);
            assertNull(String.valueOf(failure.get()), failure.get());
        } finally {
            pool.shutdownNow();
        }
    }

    @Test public void distinctRootAndRelativePathsNeverCollideInResolvedCache() throws Exception {
        File base = temporaryFolder.getRoot();
        File rootA = new File(base, "alpha");
        File rootB = new File(base, "alphabeta");
        File fileA = new File(rootA, "gamma/player.html");
        File fileB = new File(rootB, "player.html");
        assertTrue(fileA.getParentFile().mkdirs());
        assertTrue(fileB.getParentFile().mkdirs());
        Files.write(fileA.toPath(), "A".getBytes(StandardCharsets.UTF_8));
        Files.write(fileB.toPath(), "B".getBytes(StandardCharsets.UTF_8));

        assertEquals(fileA.getCanonicalFile(), LessonRequestSupport.resolveLessonFile(rootA, "gamma/player.html"));
        assertEquals(fileB.getCanonicalFile(), LessonRequestSupport.resolveLessonFile(rootB, "player.html"));
        assertFalse(fileA.getCanonicalFile().equals(LessonRequestSupport.resolveLessonFile(rootB, "gamma/player.html")));
    }

    @SuppressWarnings("unchecked")
    private static Map<?, ?> resolvedPathsMap() throws Exception {
        java.lang.reflect.Field field = LessonRequestSupport.class.getDeclaredField("RESOLVED_PATHS");
        field.setAccessible(true);
        return (Map<?, ?>) field.get(null);
    }
}


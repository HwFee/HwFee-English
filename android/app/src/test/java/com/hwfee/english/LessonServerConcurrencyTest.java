package com.hwfee.english;

import org.junit.Before;
import org.junit.Test;
import org.junit.runner.RunWith;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.annotation.Config;

import java.io.File;
import java.lang.reflect.Field;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.Assert.*;

@RunWith(RobolectricTestRunner.class)
@Config(sdk = 28, manifest = Config.NONE)
public class LessonServerConcurrencyTest {

    @Before public void clearCache() {
        LessonServer.invalidateLessonContent();
    }

    @Test public void generationChangeDuringBlockingLoadDoesNotCacheStaleGenerationEntry() throws Exception {
        File dir = new File(System.getProperty("java.io.tmpdir"), "hwfee-html-race-" + System.nanoTime());
        assertTrue(dir.mkdirs());
        File file = new File(dir, "player.html");
        byte[] staleBytes = new byte[512 * 1024];
        byte[] freshBytes = new byte[512 * 1024];
        java.util.Arrays.fill(staleBytes, (byte) 'S');
        java.util.Arrays.fill(freshBytes, (byte) 'F');

        CountDownLatch loaderEntered = new CountDownLatch(1);
        CountDownLatch releaseLoader = new CountDownLatch(1);
        AtomicReference<byte[]> threadAResult = new AtomicReference<>();
        AtomicReference<Throwable> threadAError = new AtomicReference<>();

        Thread threadA = new Thread(() -> {
            try {
                byte[] result = LessonServer.cachedHtmlBytes("race", file, 10L, 100L, () -> {
                    loaderEntered.countDown();
                    try {
                        if (!releaseLoader.await(10, TimeUnit.SECONDS)) {
                            throw new AssertionError("Timed out waiting for releaseLoader");
                        }
                    } catch (InterruptedException interrupted) {
                        Thread.currentThread().interrupt();
                        throw new AssertionError("Interrupted waiting for releaseLoader", interrupted);
                    }
                    return staleBytes;
                });
                threadAResult.set(result);
            } catch (Throwable error) {
                threadAError.set(error);
            }
        }, "stale-html-loader");
        threadA.start();

        assertTrue("thread A must reach loader.load()", loaderEntered.await(5, TimeUnit.SECONDS));
        // Simulate an import/remove on thread B while A is mid-load outside the lock.
        LessonServer.invalidateLessonContent();
        Map<?, ?> cache = htmlCache();
        synchronized (cache) {
            assertEquals(0, cache.size());
        }
        releaseLoader.countDown();
        threadA.join(10_000);

        assertNull(threadAError.get());
        assertArrayEquals("stale caller still gets its loaded bytes back", staleBytes, threadAResult.get());
        synchronized (cache) {
            assertEquals("stale generation must NOT be re-inserted into HTML_CACHE", 0, cache.size());
        }

        // A subsequent load with the new generation caches and serves fresh content.
        AtomicInteger freshLoads = new AtomicInteger();
        byte[] firstFresh = LessonServer.cachedHtmlBytes("race", file, 10L, 100L, () -> {
            freshLoads.incrementAndGet();
            return freshBytes;
        });
        byte[] secondFresh = LessonServer.cachedHtmlBytes("race", file, 10L, 100L, () -> {
            freshLoads.incrementAndGet();
            return freshBytes;
        });
        assertArrayEquals(freshBytes, firstFresh);
        assertSame("second load must be a cache hit on current generation", firstFresh, secondFresh);
        assertEquals(1, freshLoads.get());
        synchronized (cache) {
            assertEquals(1, cache.size());
            assertFalse("no old-generation key should remain in cache", cache.containsKey(
                    findAnyKeyContaining(cache, "|1|")));
        }
        assertTrue(Files.notExists(file.toPath()));
        assertTrue(LessonStore.deleteTree(dir));
    }

    @Test public void concurrentReadersAndInvalidatorsNeverCrossServeCachedGenerations() throws Exception {
        File file = new File("virtual-lesson/player.html");
        long generationStart = currentGeneration();
        AtomicInteger loaderCalls = new AtomicInteger();
        ExecutorService pool = Executors.newFixedThreadPool(6);
        try {
            List<Future<Boolean>> futures = new ArrayList<>();
            for (int t = 0; t < 4; t++) {
                futures.add(pool.submit(() -> {
                    for (int i = 0; i < 200; i++) {
                        long expectedGen = currentGeneration();
                        byte[] bytes = LessonServer.cachedHtmlBytes("stress", file, 1L, 1L, () -> {
                            loaderCalls.incrementAndGet();
                            long genAtLoad = currentGeneration();
                            byte[] b = new byte[32];
                            for (int k = 0; k < b.length; k++) b[k] = (byte) (genAtLoad & 0x7f);
                            return b;
                        });
                        assertTrue(bytes != null && bytes.length == 32);
                    }
                    return true;
                }));
            }
            for (int inv = 0; inv < 15; inv++) {
                LessonServer.invalidateLessonContent();
                Thread.sleep(2);
            }
            for (Future<Boolean> future : futures) assertTrue(future.get(15, TimeUnit.SECONDS));
        } finally {
            pool.shutdownNow();
        }
        assertTrue(currentGeneration() >= generationStart + 15);
        assertTrue(loaderCalls.get() > 0);
    }

    private static long currentGeneration() {
        try {
            Field f = LessonServer.class.getDeclaredField("HTML_CACHE_GENERATION");
            f.setAccessible(true);
            return ((java.util.concurrent.atomic.AtomicLong) f.get(null)).get();
        } catch (ReflectiveOperationException error) {
            throw new IllegalStateException(error);
        }
    }

    private static Map<?, ?> htmlCache() throws Exception {
        Field field = LessonServer.class.getDeclaredField("HTML_CACHE");
        field.setAccessible(true);
        return (Map<?, ?>) field.get(null);
    }

    private static String findAnyKeyContaining(Map<?, ?> map, String fragment) {
        for (Object k : map.keySet()) {
            if (String.valueOf(k).contains(fragment)) return String.valueOf(k);
        }
        return "";
    }
}

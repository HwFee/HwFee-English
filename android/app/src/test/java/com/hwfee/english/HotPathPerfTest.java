package com.hwfee.english;

import android.content.Context;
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
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.file.Files;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;

import javax.crypto.KeyGenerator;
import javax.crypto.SecretKey;

import static org.junit.Assert.*;

@RunWith(RobolectricTestRunner.class)
@Config(sdk = 28, manifest = Config.NONE)
public class HotPathPerfTest {
    private Context context;
    private SecretKey vaultKey;

    @Before public void setup() throws Exception {
        context = RuntimeEnvironment.getApplication();
        context.deleteDatabase("llm-cache.db");
        KeyGenerator generator = KeyGenerator.getInstance("AES");
        generator.init(128);
        vaultKey = generator.generateKey();
        Vault.keyProviderForTest = () -> vaultKey;
        Vault.resetCacheForTest();
    }

    @After public void tearDown() {
        Vault.keyProviderForTest = null;
        Vault.resetCacheForTest();
        context.deleteDatabase("llm-cache.db");
    }

    private static double timeMs(Runnable action) {
        long start = System.nanoTime();
        action.run();
        return (System.nanoTime() - start) / 1_000_000.0;
    }

    private static void report(String metric, double value) {
        System.out.println("PERF_RESULT " + metric + "=" + String.format(java.util.Locale.ROOT, "%.3f", value));
    }

    @Test public void vaultRepeatedReads() throws Exception {
        Vault.remove(context, "perf.secret");
        Vault.put(context, "perf.secret", "sk-perf-secret-value-1234567890");
        assertEquals("sk-perf-secret-value-1234567890", Vault.get(context, "perf.secret"));
        double best = Double.MAX_VALUE;
        for (int round = 0; round < 5; round++) {
            final int n = 300;
            double ms = timeMs(() -> {
                for (int i = 0; i < n; i++) Vault.get(context, "perf.secret");
            });
            best = Math.min(best, ms);
        }
        report("vault_300_gets_best_ms", best);
        assertEquals("sk-perf-secret-value-1234567890", Vault.get(context, "perf.secret"));
        Vault.remove(context, "perf.secret");
        assertNull(Vault.get(context, "perf.secret"));
    }

    @Test public void usageStoreBurstAndPersistence() throws Exception {
        LlmCache cache = new LlmCache(context);
        UsageStore usage = new UsageStore(cache);
        for (int i = 0; i < 100; i++) usage.reuse("shanbay", "scope-a", "扇贝", "translation", false);
        usage.snapshot(1, "scope-a");
        double best = Double.MAX_VALUE;
        long expectedHits = 100;
        for (int round = 0; round < 5; round++) {
            double ms = timeMs(() -> {
                for (int i = 0; i < 1000; i++) usage.reuse("shanbay", "scope-a", "扇贝", "translation", false);
            });
            best = Math.min(best, ms);
            expectedHits += 1000;
            JSONObject snapshot = usage.snapshot(1, "scope-a");
            long actual = snapshot.getJSONObject("shanbay").getJSONObject("stats").getLong("cacheHits");
            assertEquals(expectedHits, actual);
            assertEquals(expectedHits, snapshot.getJSONObject("shanbay").getJSONObject("currentSessionStats").getLong("cacheHits"));
        }
        // Also verify sub-threshold unflushed deltas survive reopen without a snapshot() flush.
        usage.reuse("shanbay", "scope-a", "扇贝", "translation", false);
        expectedHits++;
        report("usage_1000_reuse_best_ms", best);
        cache.close();
        LlmCache reopened = new LlmCache(context);
        UsageStore usage2 = new UsageStore(reopened);
        long persisted = usage2.snapshot(1, "scope-a").getJSONObject("shanbay").getJSONObject("stats").getLong("cacheHits");
        assertEquals(expectedHits, persisted);
        reopened.close();
    }

    @Test public void pretranslateAllCachedQueryLoad() throws Exception {
        LlmCache cache = new LlmCache(context);
        LlmRepository repository = new LlmRepository(cache, new LlmClient(500, 500));
        LlmClient.Config config = new LlmClient.Config("https://api.deepseek.com/v1", "deepseek-flash");
        List<String> texts = new ArrayList<>();
        long now = System.currentTimeMillis();
        for (int i = 0; i < 200; i++) {
            String sentence = "Cached sentence number " + i + " with some words to translate.";
            texts.add(sentence);
            cache.put(LlmRepository.cacheId("translation", config, sentence), "第 " + i + " 句译文内容", now);
        }
        Map<String, String> expectedCached = new java.util.HashMap<>();
        for (int i = 0; i < 200; i++) {
            expectedCached.put(LlmRepository.cacheId("translation", config, texts.get(i)), "第 " + i + " 句译文内容");
        }
        double best = Double.MAX_VALUE;
        for (int round = 0; round < 5; round++) {
            final List<String> copy = texts;
            double[] out = new double[1];
            out[0] = timeMs(() -> {
                try { repository.pretranslate(null, config, copy, () -> true); }
                catch (Exception e) { throw new RuntimeException(e); }
            });
            JSONObject result = repository.pretranslate(null, config, texts, () -> true);
            assertEquals(200, result.getInt("cached"));
            assertEquals(200, result.getInt("completed"));
            assertEquals(200, result.getInt("total"));
            assertEquals(0, result.getInt("translated"));
            assertFalse(result.getBoolean("stopped"));
            assertTrue(result.getLong("expiresAt") > System.currentTimeMillis());
            for (Map.Entry<String, String> entry : expectedCached.entrySet()) {
                assertEquals(entry.getValue(), cache.get(entry.getKey(), System.currentTimeMillis()));
            }
            best = Math.min(best, out[0]);
        }
        report("pretranslate_200_cached_best_ms", best);
        cache.close();
    }

    @Test public void labelAndWordValidationAndAlignment() {
        double labelMs = timeMs(() -> {
            for (int i = 0; i < 50_000; i++) {
                SourceAlign.meaningfulLabel("主语");
                SourceAlign.meaningfulLabel("其他");
            }
        });
        report("meaningful_100k_best_candidate_ms", labelMs);

        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < 80; i++) sb.append("word").append(i).append(' ');
        String sentence = sb.toString();
        assertEquals(80, SentenceService.words(sentence));
        assertEquals(sentence, SentenceService.validate("analysis", sentence));
        double wordsMs = timeMs(() -> {
            for (int i = 0; i < 5_000; i++) SentenceService.validate("analysis", sentence);
        });
        report("validate_5k_best_candidate_ms", wordsMs);

        StringBuilder sourceSb = new StringBuilder();
        for (int i = 0; i < 400; i++) sourceSb.append("the quick brown fox jumps over dog ");
        sourceSb.append("needle ending here.");
        String source = sourceSb.toString();
        StringBuilder partSb = new StringBuilder("the quick brown fox ");
        for (int i = 0; i < 12; i++) partSb.append("jumps ");
        String part = partSb.toString();
        assertTrue(SourceAlign.startOf(source, 0, part) < 0);
        double alignMs = Double.MAX_VALUE;
        for (int r = 0; r < 5; r++) {
            alignMs = Math.min(alignMs, timeMs(() -> {
                for (int i = 0; i < 500; i++) SourceAlign.startOf(source, 0, part);
            }));
        }
        report("startOf_500_adversarial_best_ms", alignMs);
    }

    @Test public void pcmSentenceAppendThroughput() throws Exception {
        File folder = Files.createTempDirectory("pcm-perf").toFile();
        File wav = new File(folder, "clip.wav");
        ByteBuffer packet = ByteBuffer.allocate(4096).order(ByteOrder.LITTLE_ENDIAN);
        for (int i = 0; i < 1024; i++) packet.putShort((short) (i & 0xff));
        double best = Double.MAX_VALUE;
        for (int round = 0; round < 5; round++) {
            double ms = timeMs(() -> {
                try (PcmSentence pcm = new PcmSentence(wav, 48000, 2, 0, 60_000_000)) {
                    for (int i = 0; i < 1024; i++) {
                        packet.clear();
                        packet.position(0).limit(4096);
                        pcm.append(packet, (i * 4096L * 1_000_000L) / (48000L * 2));
                    }
                } catch (Exception e) { throw new RuntimeException(e); }
            });
            best = Math.min(best, ms);
        }
        byte[] bytes = Files.readAllBytes(wav.toPath());
        report("pcm_4mb_append_best_ms", best);
        assertEquals(44 + 1024 * 4096, bytes.length);
        Files.deleteIfExists(wav.toPath());
        folder.delete();
    }

    @Test public void cookieValidationHotPath() throws Exception {
        StringBuilder cookieSb = new StringBuilder("auth_token=abcdef1234567890; csrftoken=csrf1234567890;");
        for (int i = 0; i < 40; i++) cookieSb.append(" key").append(i).append("=value").append(i).append(';');
        String cookie = cookieSb.toString();
        assertNotNull(ShanbayClient.validateCookie(cookie));
        double best = Double.MAX_VALUE;
        for (int round = 0; round < 5; round++) {
            double ms = timeMs(() -> {
                for (int i = 0; i < 30_000; i++) {
                    try { ShanbayClient.validateCookie(cookie); }
                    catch (Exception e) { throw new RuntimeException(e); }
                }
            });
            best = Math.min(best, ms);
        }
        report("validateCookie_30k_best_ms", best);
    }
}

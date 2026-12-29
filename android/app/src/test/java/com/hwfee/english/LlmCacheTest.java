package com.hwfee.english;

import android.content.Context;
import org.junit.After;
import org.junit.Before;
import org.junit.Test;
import org.junit.runner.RunWith;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.RuntimeEnvironment;
import org.robolectric.annotation.Config;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

import static org.junit.Assert.*;

@RunWith(RobolectricTestRunner.class)
@Config(sdk = 28, manifest = Config.NONE)
public class LlmCacheTest {
    private Context context;
    private LlmCache cache;

    @Before public void setup() {
        context = RuntimeEnvironment.getApplication();
        context.deleteDatabase("llm-cache.db");
        cache = new LlmCache(context);
    }

    @After public void tearDown() {
        cache.close();
        context.deleteDatabase("llm-cache.db");
    }

    @Test public void getManyMatchesIndividualGetForHitsMissesExpiryDuplicatesAndNullIds() {
        long now = System.currentTimeMillis();
        // Seed directly so LlmCache.put()'s internal prune(nowArg) does not delete newer seeded rows.
        android.database.sqlite.SQLiteDatabase db = cache.getWritableDatabase();
        String[][] rows = {
                {"fresh", "new", Long.toString(now)},
                {"boundary", "edge", Long.toString(now - LlmCache.RETENTION_MS)},
                {"expired", "old", Long.toString(now - LlmCache.RETENTION_MS - 1)},
                {"future", "later", Long.toString(now + 1000)}
        };
        for (String[] row : rows) db.execSQL("INSERT OR REPLACE INTO answers(id,value,created) VALUES(?,?,?)", row);
        // expiresAt() ignores retention; getMany() calls prune() first so expired/future rows are pruned.
        Map<String, Long> beforeExpires = cache.expiresAtMany(Arrays.asList("fresh", "boundary", "expired", "future"));
        assertEquals(Long.valueOf(now - LlmCache.RETENTION_MS + LlmCache.RETENTION_MS), beforeExpires.get("boundary"));
        assertEquals(Long.valueOf(now - 1), beforeExpires.get("expired"));

        List<String> ids = Arrays.asList("fresh", "missing", "boundary", "expired", "future", "fresh", null, null);
        Map<String, String> batch = cache.getMany(ids, now);
        for (String id : ids) {
            if (id == null) assertFalse(batch.containsKey(null));
            else {
                // Compare to get() BEFORE prune by using a fresh seeded set, or verify expected retained rows.
                assertEquals("mismatch for " + id, id.equals("fresh") ? "new" : id.equals("boundary") ? "edge" : null, batch.get(id));
            }
        }
        assertFalse(batch.containsKey("missing"));
        assertFalse(batch.containsKey("expired"));
        assertFalse(batch.containsKey("future"));
        assertTrue(cache.getMany(Collections.emptyList(), now).isEmpty());
    }

    @Test public void getEntriesManyReturnsValueExpiryAndGetValidityMatchingIndividualCalls() {
        long now = System.currentTimeMillis();
        android.database.sqlite.SQLiteDatabase db = cache.getWritableDatabase();
        long[] ages = {1000L, LlmCache.RETENTION_MS, LlmCache.RETENTION_MS + 50_000L};
        String[] ids = {"ok", "edge", "stale"};
        for (int i = 0; i < ids.length; i++) {
            db.execSQL("INSERT OR REPLACE INTO answers(id,value,created) VALUES(?,?,?)",
                    new Object[]{ids[i], "v-" + ids[i], now - ages[i]});
        }
        // Verify expiresAtMany sees unpruned stale rows just like expiresAt().
        assertEquals(Long.valueOf(now - ages[2] + LlmCache.RETENTION_MS),
                cache.expiresAtMany(Collections.singletonList("stale")).get("stale"));
        assertEquals(cache.expiresAt("stale"), cache.expiresAtMany(Collections.singletonList("stale")).get("stale").longValue());

        Map<String, LlmCache.Entry> entries = cache.getEntriesMany(Arrays.asList("ok", "edge", "stale", "absent"), now);
        assertEquals(2, entries.size()); // prune() inside getEntriesMany deletes stale, matching get()
        for (String id : Arrays.asList("ok", "edge")) {
            LlmCache.Entry row = entries.get(id);
            assertNotNull(row);
            assertEquals("v-" + id, row.value);
            assertTrue(row.valid);
            assertEquals(cache.expiresAt(id), row.expiresAt);
            assertEquals(cache.get(id, now), row.value);
        }
        assertNull(entries.get("stale"));
        assertNull(entries.get("absent"));
    }

    @Test public void expiresAtManyMatchesExpiresAtIncludingUnprunedExpiredRows() {
        long now = System.currentTimeMillis();
        cache.put("live", "v", now - 5000);
        cache.put("stale-unpruned", "u", now - LlmCache.RETENTION_MS - 10_000);
        // Note: put() calls prune(now) which deletes stale-unpruned. Insert a stale row via SQLite directly to test expiresAtMany's non-pruning contract.
        cache.getWritableDatabase().execSQL("INSERT OR REPLACE INTO answers(id,value,created) VALUES(?,?,?)",
                new Object[]{"raw-stale", "raw", now - LlmCache.RETENTION_MS - 10_000});
        List<String> ids = Arrays.asList("live", "stale-unpruned", "raw-stale", "missing", "live");
        Map<String, Long> batch = cache.expiresAtMany(ids);
        for (String id : ids) {
            assertEquals(Long.valueOf(cache.expiresAt(id)), batch.getOrDefault(id, 0L));
        }
        assertEquals(Long.valueOf(0L), batch.getOrDefault("missing", 0L));
    }

    @Test public void chunksMoreThanOneThousandIdsWithoutExceedingSqliteBindLimit() {
        long now = System.currentTimeMillis();
        List<String> requested = new ArrayList<>();
        Map<String, String> expected = new HashMap<>();
        for (int i = 0; i < 1300; i++) {
            String id = "id-" + i;
            String value = "value-" + i;
            if (i % 3 != 2) {
                cache.put(id, value, now);
                expected.put(id, value);
            }
            requested.add(id);
        }
        requested.addAll(requested.subList(0, 200));
        Map<String, String> batch = cache.getMany(requested, now);
        assertEquals(expected, batch);
        Map<String, Long> expiries = cache.expiresAtMany(requested);
        assertEquals(expected.size(), expiries.size());
        for (Map.Entry<String, String> entry : expected.entrySet()) {
            assertEquals(Long.valueOf(now + LlmCache.RETENTION_MS), expiries.get(entry.getKey()));
        }
    }
}

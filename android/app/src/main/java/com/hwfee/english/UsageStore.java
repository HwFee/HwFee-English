package com.hwfee.english;

import android.content.ContentValues;
import android.database.Cursor;
import android.database.sqlite.SQLiteDatabase;
import android.database.sqlite.SQLiteException;
import android.os.SystemClock;
import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;
import java.text.SimpleDateFormat;
import java.util.Calendar;
import java.util.Date;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.Locale;
import java.util.Map;
import java.util.TimeZone;

/** Daily numeric counters only. No sentence, translation, cookie or key is stored in this ledger. */
final class UsageStore implements AutoCloseable {
    private static final int FLUSH_OPS_THRESHOLD = 1000;
    private static final int FLUSH_ROWS_THRESHOLD = 64;
    private static final long FLUSH_INTERVAL_MS = 1000;
    private static final int METRIC_SLOTS = 28;
    private static final int IDX_REQUESTS = 0, IDX_SUCCESSES = 1, IDX_FAILURES = 2, IDX_CANCELLED = 3;
    private static final int IDX_CACHE_HITS = 4, IDX_JOINED_REQUESTS = 5, IDX_TOTAL_LATENCY_MS = 6;
    private static final int IDX_INPUT_TOKENS = 7, IDX_OUTPUT_TOKENS = 8, IDX_TOTAL_TOKENS = 9;
    private static final int IDX_CACHED_INPUT_TOKENS = 10, IDX_REASONING_TOKENS = 11;
    private static final int IDX_INPUT_REPORTS = 12, IDX_OUTPUT_REPORTS = 13, IDX_TOTAL_REPORTS = 14;
    private static final int IDX_CACHED_INPUT_REPORTS = 15, IDX_REASONING_REPORTS = 16;
    private static final int IDX_USAGE_REPORTS = 17, IDX_COMPLETE_USAGE_REPORTS = 18;
    private static final int IDX_RUNS = 19, IDX_COMPLETED_SENTENCES = 20, IDX_CACHED_SENTENCES = 21;
    private static final int IDX_SHANBAY_SENTENCES = 22, IDX_LLM_SENTENCES = 23, IDX_STOPPED_RUNS = 24;
    private static final int IDX_FAILED_RUNS = 25, IDX_ANALYZED_SENTENCES = 26, IDX_CACHED_ANALYSES = 27;
    private static final String[] METRIC_NAMES = {
            "requests", "successes", "failures", "cancelled", "cacheHits", "joinedRequests", "totalLatencyMs",
            "inputTokens", "outputTokens", "totalTokens", "cachedInputTokens", "reasoningTokens",
            "_inputTokensReports", "_outputTokensReports", "_totalTokensReports", "_cachedInputTokensReports",
            "_reasoningTokensReports", "usageReports", "completeUsageReports",
            "runs", "completedSentences", "cachedSentences", "shanbaySentences", "llmSentences",
            "stoppedRuns", "failedRuns", "analyzedSentences", "cachedAnalyses"
    };
    private static final String[] COUNTERS = {"requests", "successes", "failures", "cancelled", "cacheHits", "joinedRequests", "totalLatencyMs"};
    private static final String[] TOKENS = {"inputTokens", "outputTokens", "totalTokens", "cachedInputTokens", "reasoningTokens"};
    private static final String[] JOBS = {"runs", "completedSentences", "cachedSentences", "shanbaySentences", "llmSentences", "stoppedRuns", "failedRuns", "analyzedSentences", "cachedAnalyses"};
    private static final TimeZone SHANGHAI = TimeZone.getTimeZone("Asia/Shanghai");
    private static final ThreadLocal<SimpleDateFormat> DAY_FORMAT = ThreadLocal.withInitial(() -> {
        SimpleDateFormat format = new SimpleDateFormat("yyyy-MM-dd", Locale.ROOT);
        format.setTimeZone(SHANGHAI);
        format.setLenient(false);
        return format;
    });

    private static final class DayCache {
        long second = Long.MIN_VALUE;
        String day = "";
    }

    private static final class Key {
        final String day, provider, scope, model, task;
        private final int hash;

        Key(String day, String provider, String scope, String model, String task) {
            this.day = day; this.provider = provider; this.scope = scope; this.model = model; this.task = task;
            int h = day.hashCode();
            h = h * 31 + provider.hashCode();
            h = h * 31 + scope.hashCode();
            h = h * 31 + model.hashCode();
            hash = h * 31 + task.hashCode();
        }

        @Override public int hashCode() { return hash; }

        @Override public boolean equals(Object other) {
            if (this == other) return true;
            if (!(other instanceof Key)) return false;
            Key k = (Key) other;
            return day.equals(k.day) && provider.equals(k.provider) && scope.equals(k.scope)
                    && model.equals(k.model) && task.equals(k.task);
        }
    }

    private final ThreadLocal<DayCache> dayCache = ThreadLocal.withInitial(DayCache::new);
    private final LlmCache cache;
    private final Map<Key, long[]> pending = new HashMap<>();
    private int pendingOps;
    private long lastFlushElapsed = SystemClock.elapsedRealtime();
    private volatile int droppedRecords;
    private boolean closed;
    private final Runnable closeHook = this::flushPending;
    private final java.util.concurrent.atomic.AtomicInteger activeShanbay = new java.util.concurrent.atomic.AtomicInteger();
    private final java.util.concurrent.atomic.AtomicInteger activeLlm = new java.util.concurrent.atomic.AtomicInteger();

    UsageStore(LlmCache cache) {
        this.cache = cache;
        cache.addBeforeCloseHook(closeHook);
    }

    static String day(long timestamp) {
        return DAY_FORMAT.get().format(new Date(timestamp));
    }

    private String today(long now) {
        DayCache cached = dayCache.get();
        long second = now / 1000L;
        if (cached.second != second) {
            cached.second = second;
            cached.day = day(now);
        }
        return cached.day;
    }

    private void addDelta(String provider, String scope, String model, String task, long[] values) {
        synchronized (this) {
            if (closed) { droppedRecords++; return; }
            String day = today(System.currentTimeMillis());
            Key key = new Key(day, provider, scope, model, task);
            long[] sum = pending.get(key);
            if (sum == null) { sum = new long[METRIC_SLOTS]; pending.put(key, sum); }
            for (int i = 0; i < METRIC_SLOTS; i++) sum[i] += values[i];
            pendingOps++;
            long elapsed = SystemClock.elapsedRealtime();
            if (pendingOps >= FLUSH_OPS_THRESHOLD || pending.size() >= FLUSH_ROWS_THRESHOLD
                    || elapsed - lastFlushElapsed >= FLUSH_INTERVAL_MS) {
                flushLocked();
            }
        }
    }

    synchronized void flushForTest() { flushPending(); }

    void flush() { flushPending(); }

    private void flushPending() {
        synchronized (this) { flushLocked(); }
    }

    private void flushLocked() {
        if (pending.isEmpty()) {
            lastFlushElapsed = SystemClock.elapsedRealtime();
            return;
        }
        int batchOps = pendingOps;
        SQLiteDatabase database = null;
        boolean transaction = false;
        try {
            database = cache.getWritableDatabase();
            database.beginTransaction();
            transaction = true;
            for (Map.Entry<Key, long[]> entry : pending.entrySet()) {
                Key key = entry.getKey();
                long[] values = entry.getValue();
                String[] args = {key.day, key.provider, key.scope, key.model, key.task};
                JSONObject current = new JSONObject();
                try (Cursor cursor = database.query("usage_daily", new String[]{"metrics"},
                        "day=? AND provider=? AND scope=? AND model=? AND task=?", args, null, null, null)) {
                    if (cursor.moveToFirst()) current = new JSONObject(cursor.getString(0));
                }
                for (int i = 0; i < METRIC_SLOTS; i++) {
                    if (values[i] != 0) current.put(METRIC_NAMES[i], current.optLong(METRIC_NAMES[i], 0) + values[i]);
                }
                ContentValues row = new ContentValues();
                row.put("day", key.day); row.put("provider", key.provider); row.put("scope", key.scope);
                row.put("model", key.model); row.put("task", key.task); row.put("metrics", current.toString());
                if (database.insertWithOnConflict("usage_daily", null, row, SQLiteDatabase.CONFLICT_REPLACE) < 0) {
                    throw new SQLiteException("usage write failed");
                }
            }
            database.setTransactionSuccessful();
        } catch (Exception unavailable) {
            // Pending deltas belong exclusively to this monitor while flushing; drop the failed batch cleanly.
            droppedRecords += batchOps;
        } finally {
            pending.clear();
            pendingOps = 0;
            lastFlushElapsed = SystemClock.elapsedRealtime();
            if (database != null && transaction) try { database.endTransaction(); }
            catch (RuntimeException unavailable) { droppedRecords++; }
        }
    }

    @Override public void close() {
        synchronized (this) {
            if (closed) return;
            flushLocked();
            closed = true;
        }
        cache.removeBeforeCloseHook(closeHook);
    }

    void request(String provider, String scope, String model, String task, boolean success, boolean cancelled, long elapsedMs, JSONObject usage) {
        long[] delta = new long[METRIC_SLOTS];
        delta[IDX_REQUESTS] = 1;
        if (success) delta[IDX_SUCCESSES] = 1;
        else if (cancelled) delta[IDX_CANCELLED] = 1;
        else delta[IDX_FAILURES] = 1;
        delta[IDX_TOTAL_LATENCY_MS] = Math.max(0, elapsedMs);
        if (provider.equals("llm")) {
            Long input = count(usage, "prompt_tokens", "input_tokens");
            Long output = count(usage, "completion_tokens", "output_tokens");
            Long total = count(usage, "total_tokens");
            if (total == null && input != null && output != null) total = input + output;
            Long cached = count(usage, "prompt_cache_hit_tokens");
            if (cached == null) cached = count(usage == null ? null : usage.optJSONObject("prompt_tokens_details"), "cached_tokens");
            Long reasoning = count(usage == null ? null : usage.optJSONObject("completion_tokens_details"), "reasoning_tokens");
            addToken(delta, IDX_INPUT_TOKENS, IDX_INPUT_REPORTS, input);
            addToken(delta, IDX_OUTPUT_TOKENS, IDX_OUTPUT_REPORTS, output);
            addToken(delta, IDX_TOTAL_TOKENS, IDX_TOTAL_REPORTS, total);
            addToken(delta, IDX_CACHED_INPUT_TOKENS, IDX_CACHED_INPUT_REPORTS, cached);
            addToken(delta, IDX_REASONING_TOKENS, IDX_REASONING_REPORTS, reasoning);
            if (input != null || output != null || total != null) delta[IDX_USAGE_REPORTS] = 1;
            if (input != null && output != null && total != null) delta[IDX_COMPLETE_USAGE_REPORTS] = 1;
        }
        addDelta(provider, scope, model, task, delta);
    }

    private static void addToken(long[] delta, int valueSlot, int reportSlot, Long value) {
        if (value == null) return;
        delta[valueSlot] = value;
        delta[reportSlot] = 1;
    }
    void llm(LlmClient.Config config, String task, boolean success, JSONObject usage, long elapsedMs) {
        request("llm", config.baseUrl, config.model, task, success, false, elapsedMs, usage);
    }

    void started(String provider) { (provider.equals("shanbay") ? activeShanbay : activeLlm).incrementAndGet(); }
    void finished(String provider) { (provider.equals("shanbay") ? activeShanbay : activeLlm).decrementAndGet(); }

    LlmClient.UsageObserver observer() {
        return new LlmClient.UsageObserver() {
            @Override public void started() { UsageStore.this.started("llm"); }
            @Override public void record(LlmClient.Config config, String task, boolean success, JSONObject usage, long elapsedMs) {
                try { llm(config, task, success, usage, elapsedMs); }
                finally { UsageStore.this.finished("llm"); }
            }
        };
    }

    void reuse(String provider, String scope, String model, String task, boolean joined) {
        long[] delta = new long[METRIC_SLOTS];
        delta[joined ? IDX_JOINED_REQUESTS : IDX_CACHE_HITS] = 1;
        addDelta(provider, scope, model, task, delta);
    }

    void pretranslation(String scope, int completed, int cached, int shanbay, int llm, boolean stopped, boolean failed, int analyzed, int cachedAnalyses) {
        long[] delta = new long[METRIC_SLOTS];
        delta[IDX_RUNS] = 1;
        delta[IDX_COMPLETED_SENTENCES] = completed;
        delta[IDX_CACHED_SENTENCES] = cached;
        delta[IDX_SHANBAY_SENTENCES] = shanbay;
        delta[IDX_LLM_SENTENCES] = llm;
        delta[IDX_STOPPED_RUNS] = stopped ? 1 : 0;
        delta[IDX_FAILED_RUNS] = failed ? 1 : 0;
        delta[IDX_ANALYZED_SENTENCES] = analyzed;
        delta[IDX_CACHED_ANALYSES] = cachedAnalyses;
        addDelta("pretranslation", scope, "", "pretranslation", delta);
    }

    private static Long count(JSONObject object, String... keys) {
        if (object == null) return null;
        for (String key : keys) {
            Object value = object.opt(key);
            if (value instanceof Number) {
                double number = ((Number) value).doubleValue();
                if (number >= 0 && number <= 100000000 && number == Math.rint(number)) return ((Number) value).longValue();
            }
        }
        return null;
    }

    private static void add(JSONObject target, JSONObject values) throws JSONException {
        for (java.util.Iterator<String> keys = values.keys(); keys.hasNext();) {
            String key = keys.next(); target.put(key, target.optLong(key, 0) + values.getLong(key));
        }
    }

    private static JSONObject stats(JSONObject raw, boolean llm) throws JSONException {
        JSONObject result = new JSONObject();
        for (String counter : COUNTERS) result.put(counter, raw.optLong(counter, 0));
        long requests = raw.optLong("requests", 0);
        result.put("averageLatencyMs", requests == 0 ? JSONObject.NULL : raw.optLong("totalLatencyMs", 0) / requests);
        if (llm) {
            for (String token : TOKENS) result.put(token, raw.optLong("_" + token + "Reports", 0) == 0 ? JSONObject.NULL : raw.optLong(token, 0));
            result.put("usageReports", raw.optLong("usageReports", 0));
            result.put("missingUsageRequests", requests - raw.optLong("completeUsageReports", 0));
            result.put("tokenStatsComplete", requests > 0 && requests == raw.optLong("completeUsageReports", 0));
        }
        return result;
    }

    private static JSONObject jobs(JSONObject raw) throws JSONException {
        JSONObject value = new JSONObject();
        for (String name : JOBS) value.put(name, raw.optLong(name, 0));
        return value;
    }

    JSONObject snapshot(int days, String shanbayScope) throws JSONException {
        if (days < 1 || days > 3650) throw new IllegalArgumentException("统计天数应为 1–3650");
        flushPending();
        long now = System.currentTimeMillis();
        Calendar start = Calendar.getInstance(SHANGHAI); start.setTimeInMillis(now); start.add(Calendar.DATE, 1 - days);
        String from = day(start.getTimeInMillis()), to = day(now);
        JSONObject shanbay = new JSONObject(), shanbayCurrent = new JSONObject(), llm = new JSONObject(), job = new JSONObject();
        Map<String, JSONObject> models = new LinkedHashMap<>(), modelMeta = new LinkedHashMap<>(), daily = new LinkedHashMap<>();
        int corruptRows = 0;
        try (Cursor cursor = cache.getReadableDatabase().query("usage_daily", new String[]{"day", "provider", "scope", "model", "metrics"},
                "day>=? AND day<=?", new String[]{from, to}, null, null, "day ASC")) {
            while (cursor.moveToNext()) {
                JSONObject metrics;
                try { metrics = new JSONObject(cursor.getString(4)); }
                catch (JSONException invalid) { corruptRows++; continue; }
                String date = cursor.getString(0), provider = cursor.getString(1);
                JSONObject each = daily.get(date);
                if (each == null) { each = new JSONObject().put("date", date).put("shanbay", new JSONObject()).put("llm", new JSONObject()).put("pretranslation", new JSONObject()); daily.put(date, each); }
                if (provider.equals("shanbay")) {
                    add(shanbay, metrics); add(each.getJSONObject("shanbay"), metrics);
                    if (cursor.getString(2).equals(shanbayScope)) add(shanbayCurrent, metrics);
                }
                else if (provider.equals("llm")) {
                    add(llm, metrics); add(each.getJSONObject("llm"), metrics);
                    String id = new JSONArray().put(cursor.getString(2)).put(cursor.getString(3)).toString();
                    if (!models.containsKey(id)) { models.put(id, new JSONObject()); modelMeta.put(id, new JSONObject().put("baseUrl", cursor.getString(2)).put("model", cursor.getString(3))); }
                    add(models.get(id), metrics);
                } else if (provider.equals("pretranslation")) { add(job, metrics); add(each.getJSONObject("pretranslation"), metrics); }
            }
        }
        JSONArray byModel = new JSONArray(), daysOut = new JSONArray();
        for (String id : models.keySet()) byModel.put(modelMeta.get(id).put("stats", stats(models.get(id), true)));
        for (JSONObject value : daily.values()) daysOut.put(new JSONObject().put("date", value.getString("date"))
                .put("shanbay", stats(value.getJSONObject("shanbay"), false)).put("llm", stats(value.getJSONObject("llm"), true))
                .put("pretranslation", jobs(value.getJSONObject("pretranslation"))));
        long trackingSince = now;
        try (Cursor cursor = cache.getReadableDatabase().rawQuery("SELECT value FROM usage_meta WHERE id='trackingSince'", null)) {
            if (cursor.moveToFirst()) trackingSince = cursor.getLong(0);
        }
        return new JSONObject().put("schemaVersion", 1).put("observedAt", now).put("trackingSince", trackingSince)
                .put("period", new JSONObject().put("days", days).put("from", from).put("to", to).put("timeZone", "Asia/Shanghai"))
                .put("statsScope", "this_install_all_sessions")
                .put("shanbay", new JSONObject().put("stats", stats(shanbay, false)).put("currentSessionStats", stats(shanbayCurrent, false))
                        .put("inFlight", activeShanbay.get()))
                .put("llm", new JSONObject().put("stats", stats(llm, true)).put("byModel", byModel).put("inFlight", activeLlm.get()))
                .put("pretranslation", jobs(job)).put("daily", daysOut)
                .put("recording", new JSONObject().put("available", droppedRecords == 0 && corruptRows == 0)
                        .put("droppedRecordsSinceStart", droppedRecords).put("corruptRows", corruptRows));
    }
}

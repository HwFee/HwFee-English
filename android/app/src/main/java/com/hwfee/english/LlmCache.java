package com.hwfee.english;

import android.content.ContentValues;
import android.content.Context;
import android.database.Cursor;
import android.database.sqlite.SQLiteDatabase;
import android.database.sqlite.SQLiteOpenHelper;

import java.util.ArrayList;
import java.util.Collection;
import java.util.HashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CopyOnWriteArrayList;

/** Successful LLM answers, private to the app and expired 30 days after creation. */
final class LlmCache extends SQLiteOpenHelper {
    static final long RETENTION_MS = 30L * 24 * 60 * 60 * 1000;
    private static final int MAX_IN_BINDS = 500;
    private long lastPrune;
    private final CopyOnWriteArrayList<Runnable> beforeCloseHooks = new CopyOnWriteArrayList<>();

    LlmCache(Context context) {
        super(context.getApplicationContext(), "llm-cache.db", null, 2);
        setWriteAheadLoggingEnabled(true);
    }

    @Override public void onCreate(SQLiteDatabase db) {
        db.execSQL("CREATE TABLE answers (id TEXT PRIMARY KEY, value TEXT NOT NULL, created INTEGER NOT NULL)");
        db.execSQL("CREATE INDEX answers_created ON answers(created)");
        createUsage(db);
    }

    @Override public void onUpgrade(SQLiteDatabase db, int oldVersion, int newVersion) {
        if (oldVersion < 2) createUsage(db);
    }

    private void createUsage(SQLiteDatabase db) {
        db.execSQL("CREATE TABLE IF NOT EXISTS usage_daily (day TEXT NOT NULL, provider TEXT NOT NULL, scope TEXT NOT NULL, "
                + "model TEXT NOT NULL, task TEXT NOT NULL, metrics TEXT NOT NULL, PRIMARY KEY(day,provider,scope,model,task))");
        db.execSQL("CREATE TABLE IF NOT EXISTS usage_meta (id TEXT PRIMARY KEY, value INTEGER NOT NULL)");
        db.execSQL("INSERT OR IGNORE INTO usage_meta(id,value) VALUES('trackingSince',?)", new Object[]{System.currentTimeMillis()});
    }

    String get(String id, long now) {
        prune(now);
        try (Cursor cursor = getReadableDatabase().query("answers", new String[]{"value"},
                "id = ? AND created >= ? AND created <= ?",
                new String[]{id, Long.toString(now - RETENTION_MS), Long.toString(now)}, null, null, null)) {
            return cursor.moveToFirst() ? cursor.getString(0) : null;
        }
    }

    void put(String id, String value, long now) {
        prune(now);
        ContentValues row = new ContentValues();
        row.put("id", id);
        row.put("value", value);
        row.put("created", now);
        getWritableDatabase().insertWithOnConflict("answers", null, row, SQLiteDatabase.CONFLICT_REPLACE);
    }

    long expiresAt(String id) {
        try (Cursor cursor = getReadableDatabase().query("answers", new String[]{"created"},
                "id = ?", new String[]{id}, null, null, null)) {
            return cursor.moveToFirst() ? cursor.getLong(0) + RETENTION_MS : 0;
        }
    }

    /** One batched query per <=500 unique ids; missing or expired ids are absent, matching get(). */
    Map<String, String> getMany(Collection<String> ids, long now) {
        Map<String, String> result = new HashMap<>();
        queryByIds(ids, true, now, new String[]{"id", "value"}, "created >= ? AND created <= ? AND ",
                new String[]{Long.toString(now - RETENTION_MS), Long.toString(now)},
                cursor -> result.put(cursor.getString(0), cursor.getString(1)));
        return result;
    }

    /** Batch counterpart of expiresAt(): reads stored created timestamps without triggering prune(). */
    Map<String, Long> expiresAtMany(Collection<String> ids) {
        Map<String, Long> result = new HashMap<>();
        queryByIds(ids, false, 0L, new String[]{"id", "created"}, "", new String[0],
                cursor -> result.put(cursor.getString(0), cursor.getLong(1) + RETENTION_MS));
        return result;
    }

    static final class Entry {
        final String value;
        final long expiresAt;
        final boolean valid;

        Entry(String value, long expiresAt, boolean valid) {
            this.value = value;
            this.expiresAt = expiresAt;
            this.valid = valid;
        }
    }

    /**
     * Single-query batch lookup returning value, raw expiry and get()-validity per present row.
     * Mirrors prune(now) + get(id, now) + expiresAt(id) for both valid and not-yet-pruned expired rows.
     */
    Map<String, Entry> getEntriesMany(Collection<String> ids, long now) {
        Map<String, Entry> result = new HashMap<>();
        long minCreated = now - RETENTION_MS;
        queryByIds(ids, true, now, new String[]{"id", "value", "created"}, "", new String[0], cursor -> {
            long created = cursor.getLong(2);
            boolean valid = created >= minCreated && created <= now;
            result.put(cursor.getString(0), new Entry(cursor.getString(1), created + RETENTION_MS, valid));
        });
        return result;
    }

    private interface RowReader {
        void read(Cursor cursor);
    }

    private void queryByIds(Collection<String> ids, boolean pruneFirst, long now, String[] columns,
                            String prefixWhere, String[] prefixArgs, RowReader reader) {
        List<String> unique = uniqueIds(ids);
        if (unique.isEmpty()) return;
        if (pruneFirst) prune(now);
        SQLiteDatabase db = getReadableDatabase();
        for (int start = 0; start < unique.size(); start += MAX_IN_BINDS) {
            List<String> chunk = unique.subList(start, Math.min(start + MAX_IN_BINDS, unique.size()));
            String[] args = new String[prefixArgs.length + chunk.size()];
            System.arraycopy(prefixArgs, 0, args, 0, prefixArgs.length);
            for (int i = 0; i < chunk.size(); i++) args[prefixArgs.length + i] = chunk.get(i);
            try (Cursor cursor = db.query("answers", columns,
                    prefixWhere + "id IN (" + placeholders(chunk.size()) + ")", args, null, null, null)) {
                while (cursor.moveToNext()) reader.read(cursor);
            }
        }
    }

    private static List<String> uniqueIds(Collection<String> ids) {
        List<String> unique = new ArrayList<>();
        if (ids == null) return unique;
        for (String id : new LinkedHashSet<>(ids)) if (id != null) unique.add(id);
        return unique;
    }

    private static String placeholders(int count) {
        StringBuilder sql = new StringBuilder(count * 2);
        for (int i = 0; i < count; i++) {
            if (i > 0) sql.append(',');
            sql.append('?');
        }
        return sql.toString();
    }

    void addBeforeCloseHook(Runnable hook) { beforeCloseHooks.addIfAbsent(hook); }
    void removeBeforeCloseHook(Runnable hook) { beforeCloseHooks.remove(hook); }

    @Override public void close() {
        for (Runnable hook : beforeCloseHooks) {
            try { hook.run(); } catch (RuntimeException ignored) { /* Flush is best-effort on close. */ }
        }
        super.close();
    }

    synchronized void prune(long now) {
        if (lastPrune != 0 && now >= lastPrune && now - lastPrune < 60 * 60 * 1000) return;
        getWritableDatabase().delete("answers", "created < ? OR created > ?",
                new String[]{Long.toString(now - RETENTION_MS), Long.toString(now)});
        lastPrune = now;
    }
}

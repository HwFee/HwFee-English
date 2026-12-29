package com.hwfee.english;

import android.content.Context;
import android.net.Uri;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.file.Files;
import java.nio.file.attribute.BasicFileAttributes;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.IdentityHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.HashSet;
import java.util.Set;
import java.util.UUID;

/**
 * Owns imported lessons: extraction from a cherina-pod zip, the on-disk layout, and the
 * metadata the library page needs.
 *
 * Layout: filesDir/lessons/&lt;id&gt;/player.html + meta.json (+ audio/, handout.html, notes.md)
 *
 * Accepts both shapes cherina-pod ships:
 *  - folder form   cet4/&lt;slug&gt;/{player.html, audio/episode.mp4, ...}
 *  - single file   &lt;slug&gt;.html with the audio and lesson data inlined
 */
public class LessonStore {

    private static final String DATA_MARKER = "id=\"data\"";
    // Single-file lessons inline the audio as base64 inside the same JSON, so the payload can run
    // to several megabytes. The data URLs are stripped before parsing; only the rest is needed.
    private static final long META_SCAN_BYTES = 16L * 1024 * 1024;
    private static final int DATA_URL_MIN = 512;
    private static final String[] NOT_A_LESSON = {
            "index.html", "handout.html", "使用教程.html", "如何打开.html", "tutorial.html"
    };

    private static LessonStore instance;

    private final File root;
    private String cachedLibraryFingerprint;
    private String cachedLibraryJson;
    private String[] cachedChildNames;
    private long cachedRootMtime;
    private long cachedDeepCheckNano;
    private boolean[] cachedChildHasMeta = new boolean[0];
    private long[] cachedChildMetaMtimes = new long[0];
    private long[] cachedChildMetaSizes = new long[0];

    private LessonStore(Context context) {
        root = new File(context.getFilesDir(), "lessons");
    }

    public static synchronized LessonStore get(Context context) {
        if (instance == null) {
            instance = new LessonStore(context.getApplicationContext());
            //noinspection ResultOfMethodCallIgnored
            instance.root.mkdirs();
            try {
                new LessonInstaller(instance.root).recover();
                instance.cleanAbandonedImports();
            } catch (IOException ignored) {
                // Keep the backup intact; import retries recovery and reports any storage failure.
            }
        }
        return instance;
    }

    public File root() {
        return root;
    }

    private void invalidateLibraryCache() {
        cachedLibraryFingerprint = null;
        cachedLibraryJson = null;
        cachedChildNames = null;
        cachedRootMtime = 0L;
        cachedDeepCheckNano = 0L;
        cachedChildHasMeta = new boolean[0];
        cachedChildMetaMtimes = new long[0];
        cachedChildMetaSizes = new long[0];
        LessonServer.invalidateLessonContent();
    }

    /** Payload consumed by the cherina-pod index page, in exactly its own shape. */
    public synchronized JSONObject libraryData() {
        String json = libraryDataJson();
        try {
            return new JSONObject(json);
        } catch (Exception ignored) {
            return new JSONObject();
        }
    }

    /** Cached serialized library JSON; avoids re-parsing and re-serializing on cache hits. */
    public synchronized String libraryDataJson() {
        String cached = cachedLibraryJson;
        if (cached != null && cachedChildNames != null) {
            long now = System.nanoTime();
            long rootMtimeNow = root.lastModified();
            if (rootMtimeNow == cachedRootMtime) {
                if (now - cachedDeepCheckNano < 250_000_000L) return cached;
                String[] names = root.list();
                if (names != null) {
                    Arrays.sort(names);
                    boolean fresh = Arrays.equals(names, cachedChildNames);
                    for (int i = 0; fresh && i < names.length; i++) {
                        MetaStamp nowStamp = metaStamp(new File(root, names[i]));
                        if (nowStamp.isFile != cachedChildHasMeta[i]
                                || (nowStamp.isFile && (nowStamp.mtimeNanos != cachedChildMetaMtimes[i]
                                    || nowStamp.size != cachedChildMetaSizes[i]))) {
                            fresh = false;
                        }
                    }
                    if (fresh) {
                        cachedDeepCheckNano = now;
                        return cached;
                    }
                }
            }
        }
        long rootMtime = root.lastModified();
        File[] entries = root.listFiles();
        List<File> ordered = new ArrayList<>();
        if (entries != null) ordered.addAll(Arrays.asList(entries));
        Map<File, Long> dirMtimes = new IdentityHashMap<>();
        for (File child : ordered) {
            BasicFileAttributes dirAttrs = readAttributes(child);
            dirMtimes.put(child, dirAttrs == null ? child.lastModified() : dirAttrs.lastModifiedTime().toMillis());
        }
        Collections.sort(ordered, (a, b) -> Long.compare(dirMtimes.get(b), dirMtimes.get(a)));
        String[] childNames = new String[ordered.size()];
        for (int i = 0; i < ordered.size(); i++) {
            childNames[i] = ordered.get(i).getName();
        }
        Arrays.sort(childNames);
        boolean[] childHasMeta = new boolean[childNames.length];
        long[] childMetaMtimes = new long[childNames.length];
        long[] childMetaSizes = new long[childNames.length];
        StringBuilder fp = new StringBuilder(childNames.length * 32);
        for (int i = 0; i < childNames.length; i++) {
            MetaStamp stamp = metaStamp(new File(root, childNames[i]));
            childHasMeta[i] = stamp.isFile;
            childMetaMtimes[i] = stamp.mtimeNanos;
            childMetaSizes[i] = stamp.size;
            if (stamp.isFile) {
                fp.append(childNames[i]).append(':').append(stamp.mtimeNanos).append(':').append(stamp.size).append(';');
            }
        }
        String fingerprint = fp.toString();
        if (fingerprint.equals(cachedLibraryFingerprint) && cachedLibraryJson != null) {
            rememberMetaFiles(childHasMeta, childMetaMtimes, childMetaSizes, childNames, rootMtime);
            return cachedLibraryJson;
        }
        List<String> dirNames = new ArrayList<>(ordered.size());
        List<JSONObject> parsed = new ArrayList<>(ordered.size());
        Set<String> superseded = new HashSet<>();
        for (File dir : ordered) {
            int idx = Arrays.binarySearch(childNames, dir.getName());
            if (idx < 0 || !childHasMeta[idx]) continue;
            File meta = new File(dir, "meta.json");
            try {
                JSONObject lesson = new JSONObject(readText(meta, 1 << 20));
                JSONArray aliases = lesson.optJSONArray("legacyIds");
                if (aliases != null) for (int i = 0; i < aliases.length(); i++) superseded.add(aliases.getString(i));
                dirNames.add(dir.getName());
                parsed.add(lesson);
            } catch (Exception ignored) {
                // a half-written import must not take the whole library down
            }
        }
        JSONArray lessons = new JSONArray();
        for (int i = 0; i < parsed.size(); i++) {
            String dirName = dirNames.get(i);
            if (superseded.contains(dirName)) continue;
            JSONObject lesson = parsed.get(i);
            String image = lesson.optString("image", "");
            if (!image.isEmpty()) {
                // A ZIP owns its images beside player.html; library.html lives elsewhere.
                try {
                    lesson.put("image", new java.net.URI("/lessons/" + dirName + "/").resolve(image).toString());
                } catch (Exception ignored) {
                    // A bad optional cover must never remove the lesson from the library.
                }
            }
            lessons.put(lesson);
        }
        JSONObject data = new JSONObject();
        try {
            data.put("ui", "zh");
            data.put("lessons", lessons);
        } catch (Exception ignored) {
        }
        cachedLibraryFingerprint = fingerprint;
        cachedLibraryJson = data.toString();
        rememberMetaFiles(childHasMeta, childMetaMtimes, childMetaSizes, childNames, rootMtime);
        return cachedLibraryJson;
    }

    private void rememberMetaFiles(boolean[] hasMeta, long[] mtimes, long[] sizes,
                                   String[] childNames, long rootMtime) {
        cachedChildHasMeta = hasMeta;
        cachedChildMetaMtimes = mtimes;
        cachedChildMetaSizes = sizes;
        cachedChildNames = childNames;
        cachedRootMtime = rootMtime;
        cachedDeepCheckNano = System.nanoTime();
    }

    private static final class MetaStamp {
        final boolean isFile;
        final long mtimeNanos;
        final long size;

        MetaStamp(boolean isFile, long mtimeNanos, long size) {
            this.isFile = isFile;
            this.mtimeNanos = mtimeNanos;
            this.size = size;
        }
    }

    private static BasicFileAttributes readAttributes(File file) {
        try {
            return Files.readAttributes(file.toPath(), BasicFileAttributes.class);
        } catch (IOException | SecurityException error) {
            return null;
        }
    }

    private static MetaStamp metaStamp(File dir) {
        BasicFileAttributes attrs = readAttributes(new File(dir, "meta.json"));
        if (attrs == null || !attrs.isRegularFile()) return new MetaStamp(false, 0L, 0L);
        return new MetaStamp(true,
                attrs.lastModifiedTime().to(java.util.concurrent.TimeUnit.NANOSECONDS), attrs.size());
    }

    public enum ImportMode { ADD, REPLACE }

    public static class Report {
        public final List<String> imported = new ArrayList<>();
        public final List<String> skipped = new ArrayList<>();
        public final List<String> failed = new ArrayList<>();
    }

    public synchronized Report importZip(Uri uri, Context context) throws IOException {
        return importZip(uri, context, ImportMode.REPLACE);
    }

    public synchronized Report importZip(Uri uri, Context context, ImportMode mode) throws IOException {
        if (mode == null) throw new IllegalArgumentException("缺少导入方式");
        Report report = new Report();
        File staging = new File(root.getParentFile(), ".import-" + UUID.randomUUID());
        try {
            new LessonInstaller(root).recover();
            cleanAbandonedImports();
            unzip(uri, context, staging);
            Set<String> existing = mode == ImportMode.ADD ? existingCourseIds() : Collections.emptySet();
            collectLessons(staging, report, existing);
            if (report.imported.isEmpty() && report.skipped.isEmpty() && report.failed.isEmpty()) {
                throw new IOException("压缩包内没有找到可用课程");
            }
        } finally {
            invalidateLibraryCache();
            deleteTree(staging);
        }
        return report;
    }

    public synchronized boolean remove(String id) {
        File lesson = LessonPath.directLessonDirectory(root, id);
        if (lesson == null || !lesson.isDirectory()) return false;
        boolean removed = LessonPath.deleteLessonTree(lesson);
        if (removed) invalidateLibraryCache();
        return removed;
    }

    // ---------------------------------------------------------------- unzip

    private void cleanAbandonedImports() throws IOException {
        File parent = root.getCanonicalFile().getParentFile();
        File[] entries = parent.listFiles();
        if (entries == null) return;
        for (File entry : entries) {
            if (entry.getName().startsWith(".import-") && entry.isDirectory()) {
                LessonPath.deleteLessonTree(entry);
            }
        }
    }

    private void unzip(Uri uri, Context context, File dest) throws IOException {
        InputStream raw = context.getContentResolver().openInputStream(uri);
        if (raw == null) throw new IOException("无法读取所选文件");
        long budget = Math.min(LessonArchive.MAX_BYTES,
                Math.max(0, root.getParentFile().getUsableSpace() - LessonArchive.RESERVED_BYTES));
        LessonArchive.extract(raw, dest, budget);
    }

    // ------------------------------------------------------- lesson discovery

    private Set<String> existingCourseIds() {
        Set<String> ids = new HashSet<>();
        File[] entries = root.listFiles();
        if (entries != null) for (File entry : entries) ids.add(entry.getName());
        JSONArray lessons = libraryData().optJSONArray("lessons");
        for (int i = 0; lessons != null && i < lessons.length(); i++) {
            JSONArray aliases = lessons.optJSONObject(i).optJSONArray("legacyIds");
            if (aliases != null) for (int j = 0; j < aliases.length(); j++) ids.add(aliases.optString(j));
        }
        return ids;
    }

    private static boolean skipExisting(String id, JSONObject data, Set<String> existing, Report report) {
        if (report.imported.contains(id) || report.skipped.contains(id)) {
            throw new IllegalArgumentException("压缩包内课程 ID 重复");
        }
        JSONObject course = data.optJSONObject("hwfeeCourse");
        boolean unified = course != null && course.optInt("schema") == 2;
        boolean duplicate = existing.contains(id) || unified
                && (existing.contains("cet4-" + id) || existing.contains("cet6-" + id));
        if (duplicate) report.skipped.add(id);
        return duplicate;
    }

    private void collectLessons(File staging, Report report, Set<String> existing) {
        List<File> players = new ArrayList<>();
        List<File> singles = new ArrayList<>();
        walk(staging, players, singles);

        for (File player : players) {
            File lessonDir = player.getParentFile();
            if (lessonDir == null) continue;
            try {
                adoptFolderLesson(lessonDir, staging, report, existing);
            } catch (Exception error) {
                report.failed.add(lessonDir.getName() + "：" + error.getMessage());
            }
        }
        for (File single : singles) {
            try {
                adoptSingleFileLesson(single, staging, report, existing);
            } catch (Exception error) {
                report.failed.add(single.getName() + "：" + error.getMessage());
            }
        }
    }

    private void walk(File dir, List<File> players, List<File> singles) {
        File player = new File(dir, "player.html");
        if (player.isFile()) {
            players.add(player);
            return; // A folder lesson owns all of its assets, including other HTML files.
        }
        File[] children = dir.listFiles();
        if (children == null) return;
        for (File child : children) {
            if (child.isDirectory()) {
                walk(child, players, singles);
                continue;
            }
            String name = child.getName();
            if (name.equals("player.html")) {
                players.add(child);
            } else if (name.endsWith(".html") && !isNotALesson(name) && looksLikeLesson(child)) {
                singles.add(child);
            }
        }
    }

    private boolean isNotALesson(String name) {
        for (String skip : NOT_A_LESSON) if (skip.equals(name)) return true;
        return false;
    }

    /** Single-file lessons carry the inlined lesson payload near the top of the document. */
    private boolean looksLikeLesson(File file) {
        try {
            String head = readText(file, 64 * 1024);
            return head.contains(DATA_MARKER) && head.contains("application/json");
        } catch (IOException error) {
            return false;
        }
    }

    /**
     * The same episode ships twice (cet4/ and cet6/) with an identical id in its payload, so the
     * id has to come from the path, not from the lesson data. The level goes in the title instead.
     */
    private void adoptFolderLesson(File lessonDir, File staging, Report report, Set<String> existing) throws Exception {
        File player = new File(lessonDir, "player.html");
        JSONObject data = lessonData(player);
        if (data == null) throw new IOException("无法读取课程数据");
        String relative = staging.toURI().relativize(lessonDir.toURI()).getPath().replaceAll("/$", "");
        String id = importId(relative, data);
        if (skipExisting(id, data, existing, report)) return;
        writeMeta(new File(lessonDir, "meta.json"), id, data, data.has("hwfeeCourse") ? null : levelLabel(relative));
        new LessonInstaller(root).install(lessonDir, id);
        report.imported.add(id);
    }

    private void adoptSingleFileLesson(File file, File staging, Report report, Set<String> existing) throws Exception {
        String baseName = file.getName().substring(0, file.getName().length() - ".html".length());
        JSONObject data = lessonData(file);
        if (data == null) throw new IOException("无法读取课程数据");
        String relative = staging.toURI().relativize(file.toURI()).getPath();
        String id = importId(relative.replaceAll("\\.html$", ""), data);
        if (id.isEmpty()) id = sanitize(baseName);
        if (skipExisting(id, data, existing, report)) return;
        File prepared = new File(staging, ".prepared-" + UUID.randomUUID());
        if (!prepared.mkdirs()) throw new IOException("无法创建课程目录");
        try {
            File player = new File(prepared, "player.html");
            if (!file.renameTo(player)) throw new IOException("无法准备课程文件");
            writeMeta(new File(prepared, "meta.json"), id, data, data.has("hwfeeCourse") ? null : levelLabel(relative));
            new LessonInstaller(root).install(prepared, id);
        } finally {
            deleteTree(prepared);
        }
        report.imported.add(id);
    }

    /** cet4/cet6 folders carry two versions of one lesson; the label tells them apart in the list. */
    private static String levelLabel(String relative) {
        for (String part : relative.split("/")) {
            String lower = part.toLowerCase(Locale.ROOT);
            if (lower.equals("cet4")) return "四级";
            if (lower.equals("cet6")) return "六级";
            if (part.equals("四级")) return "四级";
            if (part.equals("六级")) return "六级";
        }
        return null;
    }

    private static String sanitize(String raw) {
        String safe = raw == null ? "" : raw.replaceAll("[^A-Za-z0-9._-]", "-");
        return safe.isEmpty() || safe.equals(".") || safe.equals("..")
                ? "lesson-" + UUID.randomUUID() : safe;
    }

    private static String importId(String relative, JSONObject data) throws IOException {
        JSONObject course = data.optJSONObject("hwfeeCourse");
        if (course != null && course.optInt("schema") == 2) {
            String id = course.optString("id", "");
            if (!id.matches("[A-Za-z0-9][A-Za-z0-9._-]{0,179}") || !id.equals(data.optString("id"))) {
                throw new IOException("课程 ID 无效");
            }
            return id;
        }
        return sanitize(relative.replace('/', '-'));
    }

    // -------------------------------------------------------------- metadata

    /** Library entry: whatever cherina-pod's index page expects, nothing more. */
    private void writeMeta(File metaFile, String id, JSONObject data, String levelSuffix) throws Exception {
        JSONObject meta = new JSONObject();
        meta.put("id", id);
        meta.put("dir", "/lessons/" + id);
        JSONObject course = data == null ? null : data.optJSONObject("hwfeeCourse");
        if (course != null && course.optInt("schema") == 2) {
            JSONArray aliases = new JSONArray();
            // Only the two earlier variants of this episode can be superseded.
            aliases.put("cet4-" + id); aliases.put("cet6-" + id);
            meta.put("legacyIds", aliases);
        }
        String title = data == null ? id : data.optString("title", id);
        meta.put("title", levelSuffix == null ? title : title + " · " + levelSuffix);
        meta.put("podcast", data == null ? "" : data.optString("podcast", ""));
        meta.put("image", data == null ? "" : data.optString("image", ""));

        JSONArray segments = data == null ? null : data.optJSONArray("segments");
        meta.put("segments", segments == null ? 0 : segments.length());

        double duration = data == null ? 0 : data.optDouble("duration", 0);
        meta.put("duration", duration);

        double rateSum = 0;
        int rateCount = 0;
        if (segments != null) {
            for (int i = 0; i < segments.length(); i++) {
                JSONObject segment = segments.optJSONObject(i);
                if (segment == null) continue;
                double rate = segment.optDouble("rate", 0);
                if (rate > 0) {
                    rateSum += rate;
                    rateCount++;
                }
            }
        }
        meta.put("rate", rateCount == 0 ? 0 : Math.round(rateSum / rateCount));
        meta.put("rate_unit", "wpm");
        meta.put("importedAt", System.currentTimeMillis());

        try (OutputStream os = new FileOutputStream(metaFile)) {
            os.write(meta.toString().getBytes(StandardCharsets.UTF_8));
        }
    }

    private JSONObject lessonData(File playerHtml) {
        try {
            String head = readText(playerHtml, META_SCAN_BYTES);
            int script = head.indexOf("application/json");
            if (script < 0) return null;
            int open = head.indexOf('>', script);
            if (open < 0) return null;
            int close = head.indexOf("</script>", open);
            if (close < 0) return null;
            // Drop inlined base64 blobs (data URLs) in one linear pass without copying the
            // multi-megabyte source string: only the stripped JSON is materialised.
            String payload = stripDataUrls(head, open + 1, close).trim();
            return new JSONObject(payload);
        } catch (Exception error) {
            return null;
        }
    }

    /** Equivalent to replacing /"data:[^"]{512,}"/ with "" over s[from, to), in O(n) with no regex. */
    static String stripDataUrls(String s, int from, int to) {
        StringBuilder out = new StringBuilder(Math.min(to - from, 64 * 1024));
        int cursor = from;
        int search = from;
        while (search < to) {
            int start = s.indexOf(DATA_URL_PREFIX, search);
            if (start < 0 || start >= to) break;
            int close = s.indexOf('"', start + DATA_URL_PREFIX.length());
            if (close < 0 || close >= to) break;
            int codePoints = s.codePointCount(start + DATA_URL_PREFIX.length(), close);
            if (codePoints >= DATA_URL_MIN) {
                out.append(s, cursor, start).append("\"\"");
                cursor = close + 1;
                search = close + 1;
            } else {
                // A non-matching close quote can itself open the next match ("data:foo"data:...).
                search = close;
            }
        }
        out.append(s, cursor, to);
        return out.toString();
    }

    private static final String DATA_URL_PREFIX = "\"data:";

    // ------------------------------------------------------------------- io

    private static String readText(File file, long limit) throws IOException {
        try (InputStream in = new FileInputStream(file)) {
            int capacity = (int) Math.min(limit, Math.max(8192L, file.length()));
            byte[] bytes = new byte[capacity];
            int total = 0;
            while (total < limit) {
                if (total == bytes.length) {
                    if (bytes.length >= limit) break;
                    int next = (int) Math.min(limit, (long) bytes.length * 2);
                    byte[] grown = new byte[next];
                    System.arraycopy(bytes, 0, grown, 0, total);
                    bytes = grown;
                }
                int read = in.read(bytes, total, Math.min(bytes.length - total, (int) (limit - total)));
                if (read < 0) break;
                total += read;
            }
            return new String(bytes, 0, total, StandardCharsets.UTF_8);
        }
    }

    static boolean deleteTree(File file) {
        if (!file.exists()) return true;
        if (file.isDirectory()) {
            File[] children = file.listFiles();
            if (children != null) for (File child : children) deleteTree(child);
        }
        return file.delete();
    }
}

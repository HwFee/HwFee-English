package com.hwfee.english;

import org.json.JSONException;

import java.io.BufferedInputStream;
import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.nio.charset.StandardCharsets;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;

/**
 * Network transport for in-app updates: checks the self-hosted US VPS mirror first and
 * falls back to GitHub Releases (or loopback MockWebServer fixtures in tests), then
 * downloads and verifies the APK safely.
 */
final class AppUpdateClient {
    static final int MAX_RELEASE_BYTES = 256 * 1024;
    static final int MAX_REDIRECTS = 5;
    static final long PROGRESS_INTERVAL_MS = 200;

    private final String[] releasesApis;
    private final AppUpdateSupport.UrlPolicy policy;
    private final int checkConnectTimeoutMs;
    private final int checkReadTimeoutMs;
    private final int downloadConnectTimeoutMs;
    private final int downloadReadTimeoutMs;

    interface ProgressListener {
        void onProgress(long loaded, long total, boolean done);
    }

    interface Clock {
        long elapsedMs();
    }

    static final class Failure extends IOException {
        final String code;

        Failure(String code, String message) {
            super(message);
            this.code = code;
        }
    }

    static final class Cancelled extends IOException {
        Cancelled() {
            super("cancelled");
        }
    }

    static final class CheckResult {
        final boolean noRelease;
        final AppUpdateSupport.Release release;

        CheckResult(boolean noRelease, AppUpdateSupport.Release release) {
            this.noRelease = noRelease;
            this.release = release;
        }
    }

    static final class DownloadResult {
        final File file;
        final boolean cached;
        final long size;

        DownloadResult(File file, boolean cached, long size) {
            this.file = file;
            this.cached = cached;
            this.size = size;
        }
    }

    AppUpdateClient() {
        this(new String[] { AppUpdateSupport.MIRROR_RELEASES_API, AppUpdateSupport.RELEASES_API },
                AppUpdateSupport.GITHUB_POLICY, 8_000, 10_000, 15_000, 30_000);
    }

    AppUpdateClient(String releasesApi, AppUpdateSupport.UrlPolicy policy,
                    int connectTimeoutMs, int readTimeoutMs) {
        this(new String[] { releasesApi }, policy,
                connectTimeoutMs, readTimeoutMs, connectTimeoutMs, readTimeoutMs);
    }

    AppUpdateClient(String[] releasesApis, AppUpdateSupport.UrlPolicy policy,
                    int connectTimeoutMs, int readTimeoutMs) {
        this(releasesApis, policy,
                connectTimeoutMs, readTimeoutMs, connectTimeoutMs, readTimeoutMs);
    }

    private AppUpdateClient(String[] releasesApis, AppUpdateSupport.UrlPolicy policy,
                            int checkConnectTimeoutMs, int checkReadTimeoutMs,
                            int downloadConnectTimeoutMs, int downloadReadTimeoutMs) {
        this.releasesApis = releasesApis == null ? new String[0] : releasesApis.clone();
        this.policy = policy;
        this.checkConnectTimeoutMs = checkConnectTimeoutMs;
        this.checkReadTimeoutMs = checkReadTimeoutMs;
        this.downloadConnectTimeoutMs = downloadConnectTimeoutMs;
        this.downloadReadTimeoutMs = downloadReadTimeoutMs;
    }

    CheckResult check(String currentVersion) throws Failure {
        if (releasesApis.length == 0) {
            throw new Failure("NETWORK_ERROR", "无法连接更新服务，请检查网络后重试");
        }
        Failure lastFailure = null;
        boolean sawNoRelease = false;
        for (String apiUrl : releasesApis) {
            if (apiUrl == null || apiUrl.isEmpty()) continue;
            try {
                CheckResult result = checkSingle(apiUrl, currentVersion);
                if (!result.noRelease) return result;
                sawNoRelease = true;
            } catch (Failure failure) {
                lastFailure = failure;
            }
        }
        if (sawNoRelease && lastFailure == null) {
            return new CheckResult(true, null);
        }
        throw lastFailure != null ? lastFailure
                : new Failure("NETWORK_ERROR", "无法连接更新服务，请检查网络后重试");
    }

    private CheckResult checkSingle(String apiUrl, String currentVersion) throws Failure {
        HttpURLConnection connection = null;
        try {
            connection = (HttpURLConnection) new URL(apiUrl).openConnection();
            connection.setRequestMethod("GET");
            connection.setConnectTimeout(checkConnectTimeoutMs);
            connection.setReadTimeout(checkReadTimeoutMs);
            connection.setUseCaches(false);
            connection.setInstanceFollowRedirects(false);
            connection.setRequestProperty("Accept", "application/vnd.github+json, application/json");
            connection.setRequestProperty("X-GitHub-Api-Version", "2022-11-28");
            connection.setRequestProperty("User-Agent", "HwFee-English/" + currentVersion);
            connection.setRequestProperty("Accept-Encoding", "identity");
            int status = connection.getResponseCode();
            if (status == 404) {
                drainQuietly(connection.getErrorStream());
                return new CheckResult(true, null);
            }
            if (status == 403 || status == 429) {
                drainQuietly(connection.getErrorStream());
                throw new Failure("RATE_LIMITED", "GitHub 更新服务暂时限流，请稍后再试");
            }
            if (status != 200) {
                drainQuietly(connection.getErrorStream());
                throw new Failure("NETWORK_ERROR", "检查更新失败（HTTP " + status + "）");
            }
            String body = readText(connection.getInputStream(), MAX_RELEASE_BYTES);
            AppUpdateSupport.Release release;
            try {
                release = AppUpdateSupport.parseRelease(body, currentVersion, policy);
            } catch (JSONException invalid) {
                throw new Failure("INVALID_RESPONSE", "更新信息格式无效，请稍后重试");
            }
            if (release.draft || release.prerelease) {
                return new CheckResult(true, null);
            }
            return new CheckResult(false, release);
        } catch (Failure failure) {
            throw failure;
        } catch (IOException | RuntimeException error) {
            throw new Failure("NETWORK_ERROR", "无法连接更新服务，请检查网络后重试");
        } finally {
            if (connection != null) connection.disconnect();
        }
    }

    DownloadResult download(AppUpdateSupport.Release release, File updatesDir,
                          AtomicBoolean cancelFlag, AtomicReference<HttpURLConnection> activeConn,
                          ProgressListener listener, Clock clock) throws IOException {
        if (release == null || !release.hasUpdate || release.apkUrl.isEmpty()) {
            throw new Failure("NO_UPDATE", "请先检查更新");
        }
        if (release.apkSize > AppUpdateSupport.MAX_APK_BYTES) {
            throw new Failure("SIZE_MISMATCH", "更新包体积异常，无法下载");
        }
        if (!updatesDir.isDirectory() && !updatesDir.mkdirs() && !updatesDir.isDirectory()) {
            throw new IOException("cache directory unavailable");
        }
        File target = new File(updatesDir,
                "hwfee-english-" + AppUpdateSupport.safeVersionSlug(release.version) + ".apk");
        if (isVerifiedApk(target, release)) {
            pruneUpdatesDir(updatesDir, target);
            if (listener != null) listener.onProgress(target.length(), target.length(), true);
            return new DownloadResult(target, true, target.length());
        }

        File part = new File(updatesDir, target.getName() + ".part");
        if (part.exists() && !part.delete() && part.exists()) {
            throw new IOException("stale part file");
        }

        HttpURLConnection connection = null;
        try {
            connection = openFollowingRedirects(release.apkUrl, cancelFlag, activeConn);
            if (cancelFlag.get()) throw new Cancelled();
            int status = connection.getResponseCode();
            if (status != 200) {
                drainQuietly(connection.getErrorStream());
                throw new IOException("HTTP " + status);
            }
            long headerLength = parseContentLength(connection.getHeaderField("Content-Length"));
            if (headerLength > AppUpdateSupport.MAX_APK_BYTES
                    || (release.apkSize > 0 && headerLength > 0 && headerLength != release.apkSize)) {
                throw new Failure("SIZE_MISMATCH", "下载文件大小异常，请重试");
            }
            long total = release.apkSize > 0 ? release.apkSize : Math.max(0, headerLength);
            long loaded = 0;
            long lastNotified = -PROGRESS_INTERVAL_MS;
            try (InputStream in = new BufferedInputStream(connection.getInputStream(), 64 * 1024);
                 FileOutputStream out = new FileOutputStream(part)) {
                byte[] buffer = new byte[64 * 1024];
                int read;
                while ((read = in.read(buffer)) != -1) {
                    if (cancelFlag.get()) throw new Cancelled();
                    if (loaded + read > AppUpdateSupport.MAX_APK_BYTES
                            || (release.apkSize > 0 && loaded + read > release.apkSize)) {
                        throw new Failure("SIZE_MISMATCH", "下载文件大小异常，请重试");
                    }
                    out.write(buffer, 0, read);
                    loaded += read;
                    long now = clock.elapsedMs();
                    if (now - lastNotified >= PROGRESS_INTERVAL_MS || (total > 0 && loaded >= total)) {
                        lastNotified = now;
                        if (listener != null) listener.onProgress(loaded, total, false);
                    }
                }
                out.flush();
            }
            if (cancelFlag.get()) throw new Cancelled();

            if (release.apkSize > 0 && part.length() != release.apkSize) {
                throw new Failure("SIZE_MISMATCH", "下载文件不完整，请重试");
            }
            if (part.length() <= 0 || part.length() > AppUpdateSupport.MAX_APK_BYTES) {
                throw new Failure("SIZE_MISMATCH", "下载文件不完整，请重试");
            }
            if (!release.sha256.isEmpty()
                    && !release.sha256.equalsIgnoreCase(AppUpdateSupport.sha256Hex(part))) {
                throw new Failure("DIGEST_MISMATCH", "更新包校验失败，请重试");
            }
            if (target.exists() && !target.delete() && target.exists()) {
                throw new IOException("cannot replace cached apk");
            }
            if (!part.renameTo(target)) throw new IOException("cannot move apk into place");
            part = null;
            pruneUpdatesDir(updatesDir, target);
            if (listener != null) listener.onProgress(target.length(), target.length(), true);
            return new DownloadResult(target, false, target.length());
        } catch (Cancelled | Failure known) {
            throw known;
        } catch (IOException | RuntimeException error) {
            if (cancelFlag.get()) throw new Cancelled();
            throw error;
        } finally {
            if (connection != null) {
                activeConn.compareAndSet(connection, null);
                connection.disconnect();
            }
            activeConn.set(null);
            if (part != null && part.exists()) part.delete();
        }
    }

    static boolean isVerifiedApk(File file, AppUpdateSupport.Release release) {
        if (file == null || !file.isFile() || file.length() <= 0
                || file.length() > AppUpdateSupport.MAX_APK_BYTES) {
            return false;
        }
        if (release.apkSize <= 0 && release.sha256.isEmpty()) return false;
        if (release.apkSize > 0 && file.length() != release.apkSize) return false;
        if (!release.sha256.isEmpty()) {
            try {
                return release.sha256.equalsIgnoreCase(AppUpdateSupport.sha256Hex(file));
            } catch (IOException error) {
                return false;
            }
        }
        return true;
    }

    static void pruneUpdatesDir(File dir, File keep) {
        if (dir == null || !dir.isDirectory()) return;
        File[] files = dir.listFiles();
        if (files == null) return;
        String keepName = keep == null ? null : keep.getName();
        for (File file : files) {
            if (!file.isFile()) continue;
            String name = file.getName();
            if ((name.endsWith(".apk") || name.endsWith(".part")) && !name.equals(keepName)) {
                file.delete();
            }
        }
    }

    private HttpURLConnection openFollowingRedirects(String startUrl, AtomicBoolean cancelFlag,
                                                     AtomicReference<HttpURLConnection> activeConn)
            throws IOException {
        String current = startUrl;
        for (int hop = 0; hop <= MAX_REDIRECTS; hop++) {
            if (cancelFlag.get()) throw new Cancelled();
            boolean allowed = hop == 0 ? policy.allowDownload(current) : policy.allowRedirect(current);
            if (!allowed) throw new Failure("INVALID_URL", "更新地址无效，请稍后重试");
            HttpURLConnection connection = (HttpURLConnection) new URL(current).openConnection();
            connection.setRequestMethod("GET");
            connection.setConnectTimeout(downloadConnectTimeoutMs);
            connection.setReadTimeout(downloadReadTimeoutMs);
            connection.setUseCaches(false);
            connection.setInstanceFollowRedirects(false);
            connection.setRequestProperty("Accept", "application/octet-stream");
            connection.setRequestProperty("Accept-Encoding", "identity");
            connection.setRequestProperty("User-Agent", "HwFee-English/update");
            activeConn.set(connection);
            if (cancelFlag.get()) {
                activeConn.compareAndSet(connection, null);
                connection.disconnect();
                throw new Cancelled();
            }
            try {
                int status = connection.getResponseCode();
                if (status == 301 || status == 302 || status == 303 || status == 307 || status == 308) {
                    String location = connection.getHeaderField("Location");
                    activeConn.compareAndSet(connection, null);
                    connection.disconnect();
                    if (location == null || location.isEmpty()) throw new IOException("missing redirect");
                    current = new URL(new URL(current), location).toString();
                    continue;
                }
                return connection;
            } catch (IOException | RuntimeException error) {
                activeConn.compareAndSet(connection, null);
                connection.disconnect();
                throw error;
            }
        }
        throw new Failure("TOO_MANY_REDIRECTS", "更新地址重定向过多，请稍后重试");
    }

    private static long parseContentLength(String header) {
        if (header == null) return 0;
        try {
            return Math.max(0, Long.parseLong(header.trim()));
        } catch (NumberFormatException ignored) {
            return 0;
        }
    }

    private static String readText(InputStream stream, int maxBytes) throws IOException {
        if (stream == null) return "";
        try (InputStream in = stream; ByteArrayOutputStream out = new ByteArrayOutputStream()) {
            byte[] buffer = new byte[8 * 1024];
            int read;
            while ((read = in.read(buffer)) != -1) {
                if (out.size() + read > maxBytes) {
                    throw new Failure("INVALID_RESPONSE", "更新信息格式无效，请稍后重试");
                }
                out.write(buffer, 0, read);
            }
            return out.toString(StandardCharsets.UTF_8.name());
        }
    }

    private static void drainQuietly(InputStream stream) {
        if (stream == null) return;
        try (InputStream in = stream) {
            byte[] buffer = new byte[1024];
            while (in.read(buffer) != -1) { /* drain so keep-alive/close stays clean */ }
        } catch (IOException ignored) { /* best-effort close */ }
    }
}

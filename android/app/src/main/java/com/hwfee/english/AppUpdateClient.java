package com.hwfee.english;

import org.json.JSONException;

import java.io.BufferedInputStream;
import java.io.File;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.util.Map;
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
    private static final String NETWORK_MESSAGE = "无法连接更新服务，请检查网络后重试";
    private static final String INVALID_RESPONSE_MESSAGE = "更新信息格式无效，请稍后重试";
    private static final String SIZE_MISMATCH_MESSAGE = "下载文件大小异常，请重试";
    private static final Map<String, String> DOWNLOAD_HEADERS = NetSupport.headers(
            "Accept", "application/octet-stream", "Accept-Encoding", "identity", "User-Agent", "HwFee-English/update");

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
            throw new Failure("NETWORK_ERROR", NETWORK_MESSAGE);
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
        throw lastFailure != null ? lastFailure : new Failure("NETWORK_ERROR", NETWORK_MESSAGE);
    }

    private CheckResult checkSingle(String apiUrl, String currentVersion) throws Failure {
        HttpURLConnection connection;
        try {
            connection = NetSupport.open(apiUrl, "GET", checkConnectTimeoutMs, checkReadTimeoutMs,
                    NetSupport.headers("Accept", "application/vnd.github+json, application/json",
                            "X-GitHub-Api-Version", "2022-11-28", "User-Agent", "HwFee-English/" + currentVersion,
                            "Accept-Encoding", "identity"), false);
        } catch (IOException | RuntimeException error) {
            throw new Failure("NETWORK_ERROR", NETWORK_MESSAGE);
        }
        try {
            int status = connection.getResponseCode();
            if (status == 404) {
                NetSupport.drainQuietly(connection.getErrorStream());
                return new CheckResult(true, null);
            }
            if (status == 403 || status == 429) {
                NetSupport.drainQuietly(connection.getErrorStream());
                throw new Failure("RATE_LIMITED", "GitHub 更新服务暂时限流，请稍后再试");
            }
            if (status != 200) {
                NetSupport.drainQuietly(connection.getErrorStream());
                throw new Failure("NETWORK_ERROR", "检查更新失败（HTTP " + status + "）");
            }
            String body = readText(connection.getInputStream(), MAX_RELEASE_BYTES);
            AppUpdateSupport.Release release;
            try {
                release = AppUpdateSupport.parseRelease(body, currentVersion, policy);
            } catch (JSONException invalid) {
                throw new Failure("INVALID_RESPONSE", INVALID_RESPONSE_MESSAGE);
            }
            return release.draft || release.prerelease
                    ? new CheckResult(true, null) : new CheckResult(false, release);
        } catch (Failure failure) {
            throw failure;
        } catch (IOException | RuntimeException error) {
            throw new Failure("NETWORK_ERROR", NETWORK_MESSAGE);
        } finally {
            NetSupport.disconnect(connection);
        }
    }

    DownloadResult download(AppUpdateSupport.Release release, File updatesDir,
                          AtomicBoolean cancelFlag, AtomicReference<HttpURLConnection> activeConn,
                          ProgressListener listener, Clock clock) throws IOException {
        requireDownloadable(release);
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
                NetSupport.drainQuietly(connection.getErrorStream());
                throw new IOException("HTTP " + status);
            }
            long headerLength = parseContentLength(connection.getHeaderField("Content-Length"));
            if (headerLength > AppUpdateSupport.MAX_APK_BYTES
                    || (release.apkSize > 0 && headerLength > 0 && headerLength != release.apkSize)) {
                throw new Failure("SIZE_MISMATCH", SIZE_MISMATCH_MESSAGE);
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
                        throw new Failure("SIZE_MISMATCH", SIZE_MISMATCH_MESSAGE);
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
            long actual = part.length();
            if (actual <= 0 || actual > AppUpdateSupport.MAX_APK_BYTES
                    || (release.apkSize > 0 && actual != release.apkSize)) {
                throw new Failure("SIZE_MISMATCH", "下载文件不完整，请重试");
            }
            if (!matchesSha256(part, release.sha256)) {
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
                NetSupport.disconnect(connection);
            }
            activeConn.set(null);
            if (part != null && part.exists()) part.delete();
        }
    }

    static void requireDownloadable(AppUpdateSupport.Release release) throws Failure {
        if (release == null || !release.hasUpdate || release.apkUrl.isEmpty()) {
            throw new Failure("NO_UPDATE", "请先检查更新");
        }
    }

    static boolean matchesSha256(File file, String expectedSha256) throws IOException {
        return expectedSha256 == null || expectedSha256.isEmpty()
                || expectedSha256.equalsIgnoreCase(AppUpdateSupport.sha256Hex(file));
    }

    static boolean isVerifiedApk(File file, AppUpdateSupport.Release release) {
        if (file == null || !file.isFile() || file.length() <= 0
                || file.length() > AppUpdateSupport.MAX_APK_BYTES) {
            return false;
        }
        if (release.apkSize <= 0 && release.sha256.isEmpty()) return false;
        if (release.apkSize > 0 && file.length() != release.apkSize) return false;
        try {
            return matchesSha256(file, release.sha256);
        } catch (IOException error) {
            return false;
        }
    }

    static void pruneUpdatesDir(File dir, File keep) {
        File[] files = dir == null ? null : dir.listFiles();
        if (files == null) return;
        String keepName = keep == null ? null : keep.getName();
        for (File file : files) {
            if (!file.isFile()) continue;
            String name = file.getName();
            if ((name.endsWith(".apk") || name.endsWith(".part")) && !name.equals(keepName)) file.delete();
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
            HttpURLConnection connection = NetSupport.open(current, "GET",
                    downloadConnectTimeoutMs, downloadReadTimeoutMs, DOWNLOAD_HEADERS, false);
            activeConn.set(connection);
            if (cancelFlag.get()) {
                activeConn.compareAndSet(connection, null);
                NetSupport.disconnect(connection);
                throw new Cancelled();
            }
            try {
                int status = connection.getResponseCode();
                if (NetSupport.isFollowedRedirect(status)) {
                    String location = connection.getHeaderField("Location");
                    activeConn.compareAndSet(connection, null);
                    NetSupport.disconnect(connection);
                    if (location == null || location.isEmpty()) throw new IOException("missing redirect");
                    current = new URL(new URL(current), location).toString();
                    continue;
                }
                return connection;
            } catch (IOException | RuntimeException error) {
                activeConn.compareAndSet(connection, null);
                NetSupport.disconnect(connection);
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
        try {
            return NetSupport.readText(stream, maxBytes);
        } catch (IoSupport.SizeLimitExceededException tooLarge) {
            throw new Failure("INVALID_RESPONSE", INVALID_RESPONSE_MESSAGE);
        }
    }
}

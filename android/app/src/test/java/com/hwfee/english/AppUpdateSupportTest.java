package com.hwfee.english;

import org.junit.After;
import org.junit.Test;

import java.io.File;
import java.io.FileOutputStream;
import java.net.HttpURLConnection;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.security.MessageDigest;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReference;

import okhttp3.mockwebserver.MockResponse;
import okhttp3.mockwebserver.MockWebServer;
import okhttp3.mockwebserver.RecordedRequest;
import okio.Buffer;

import static org.junit.Assert.*;

public class AppUpdateSupportTest {
    private File tempFile;
    private File tempDir;

    @After public void cleanup() {
        if (tempFile != null) tempFile.delete();
        if (tempDir != null) deleteTree(tempDir);
    }

    private static void deleteTree(File root) {
        if (root == null || !root.exists()) return;
        File[] children = root.listFiles();
        if (children != null) {
            for (File child : children) deleteTree(child);
        }
        root.delete();
    }

    private static String sha256(byte[] data) throws Exception {
        byte[] digest = MessageDigest.getInstance("SHA-256").digest(data);
        char[] hex = "0123456789abcdef".toCharArray();
        char[] out = new char[digest.length * 2];
        for (int i = 0; i < digest.length; i++) {
            int v = digest[i] & 0xFF;
            out[i * 2] = hex[v >>> 4];
            out[i * 2 + 1] = hex[v & 0x0F];
        }
        return new String(out);
    }

    private static AppUpdateSupport.UrlPolicy loopbackPolicy(MockWebServer server) {
        String downloadPrefix = server.url("/download/").toString();
        String redirectPrefix = server.url("/cdn/").toString();
        return new AppUpdateSupport.UrlPolicy() {
            @Override public boolean allowDownload(String url) { return url != null && url.startsWith(downloadPrefix); }
            @Override public boolean allowRedirect(String url) { return url != null && url.startsWith(redirectPrefix); }
        };
    }

    @Test public void versionComparisonUsesNumericSegments() {
        assertTrue(AppUpdateSupport.isNewer("v1.0.14", "1.0.13"));
        assertTrue(AppUpdateSupport.isNewer("1.0.10", "1.0.9"));
        assertTrue(AppUpdateSupport.isNewer("1.1", "1.0.99"));
        assertTrue(AppUpdateSupport.isNewer("2.0.0-beta.1", "1.9.9"));
        assertFalse(AppUpdateSupport.isNewer("1.0.13", "1.0.13"));
        assertFalse(AppUpdateSupport.isNewer("1.0.9", "1.0.13"));
        assertFalse(AppUpdateSupport.isNewer("not-a-version", "1.0.13"));
        assertFalse(AppUpdateSupport.isNewer("1.0.14", null));
        assertFalse(AppUpdateSupport.isNewer(null, "1.0.13"));
    }

    @Test public void releaseSelectsAnAllowedApkAssetAndReportsAnUpdate() throws Exception {
        String json = "{\"tag_name\":\"v1.0.14\","
                + "\"body\":\"修复逐句延迟\\n- 优化高亮\","
                + "\"html_url\":\"https://github.com/HwFee/HwFee-English/releases/tag/v1.0.14\","
                + "\"published_at\":\"2026-12-01T00:00:00Z\","
                + "\"assets\":["
                + "{\"name\":\"notes.txt\",\"browser_download_url\":\"https://github.com/HwFee/HwFee-English/releases/download/v1.0.14/notes.txt\"},"
                + "{\"name\":\"app-release.apk\",\"size\":10045000,\"digest\":\"sha256:" + "a".repeat(64) + "\","
                + "\"browser_download_url\":\"https://github.com/HwFee/HwFee-English/releases/download/v1.0.14/app-release.apk\"}]}";
        AppUpdateSupport.Release release = AppUpdateSupport.parseRelease(json, "1.0.13");
        assertEquals("v1.0.14", release.tag);
        assertEquals("1.0.14", release.version);
        assertTrue(release.newer);
        assertTrue(release.hasApk);
        assertTrue(release.hasUpdate);
        assertEquals("app-release.apk", release.apkName);
        assertEquals(10045000L, release.apkSize);
        assertEquals("a".repeat(64), release.sha256);
        assertTrue(release.notes.contains("修复逐句延迟"));
    }

    @Test public void nullJsonFieldsNeverBecomeLiteralNullStrings() throws Exception {
        String json = "{\"tag_name\":\"v1.0.14\",\"body\":null,\"html_url\":null,\"published_at\":null,"
                + "\"assets\":[{\"name\":\"app-release.apk\",\"size\":1024,\"digest\":null,"
                + "\"browser_download_url\":\"https://github.com/HwFee/HwFee-English/releases/download/v1.0.14/app-release.apk\"}]}";
        AppUpdateSupport.Release release = AppUpdateSupport.parseRelease(json, "1.0.13");
        assertTrue(release.hasUpdate);
        assertEquals("", release.notes);
        assertEquals("", release.htmlUrl);
        assertEquals("", release.publishedAt);
        assertEquals("", release.sha256);
    }

    @Test public void draftAndPrereleaseAreIgnoredEvenWithValidApk() throws Exception {
        String base = "\"tag_name\":\"v1.0.14\",\"assets\":[{\"name\":\"app-release.apk\",\"size\":10,"
                + "\"browser_download_url\":\"https://github.com/HwFee/HwFee-English/releases/download/v1.0.14/app-release.apk\"}]";
        AppUpdateSupport.Release draft = AppUpdateSupport.parseRelease("{\"draft\":true," + base + "}", "1.0.13");
        assertTrue(draft.draft);
        assertFalse(draft.hasUpdate);

        AppUpdateSupport.Release pre = AppUpdateSupport.parseRelease("{\"prerelease\":true," + base + "}", "1.0.13");
        assertTrue(pre.prerelease);
        assertFalse(pre.hasUpdate);
    }

    @Test public void skipsAndroidTestAndUnsignedAndPrefersNonDebugReleaseApk() throws Exception {
        String prefix = "https://github.com/HwFee/HwFee-English/releases/download/v1.0.14/";
        String json = "{\"tag_name\":\"v1.0.14\",\"assets\":["
                + "{\"name\":\"app-release-androidTest.apk\",\"size\":100,\"browser_download_url\":\"" + prefix + "app-release-androidTest.apk\"},"
                + "{\"name\":\"app-release-unsigned.apk\",\"size\":100,\"browser_download_url\":\"" + prefix + "app-release-unsigned.apk\"},"
                + "{\"name\":\"app-debug.apk\",\"size\":100,\"browser_download_url\":\"" + prefix + "app-debug.apk\"},"
                + "{\"name\":\"HwFee-English-v1.0.14-release.apk\",\"size\":200,\"browser_download_url\":\"" + prefix + "HwFee-English-v1.0.14-release.apk\"}]}";
        AppUpdateSupport.Release release = AppUpdateSupport.parseRelease(json, "1.0.13");
        assertEquals("HwFee-English-v1.0.14-release.apk", release.apkName);
        assertEquals(200L, release.apkSize);

        String onlyDebugOrCustom = "{\"tag_name\":\"v1.0.14\",\"assets\":["
                + "{\"name\":\"app-debug.apk\",\"size\":100,\"browser_download_url\":\"" + prefix + "app-debug.apk\"},"
                + "{\"name\":\"app-signed.apk\",\"size\":150,\"browser_download_url\":\"" + prefix + "app-signed.apk\"}]}";
        AppUpdateSupport.Release nonDebug = AppUpdateSupport.parseRelease(onlyDebugOrCustom, "1.0.13");
        assertEquals("app-signed.apk", nonDebug.apkName);

        String onlySkipped = "{\"tag_name\":\"v1.0.14\",\"assets\":["
                + "{\"name\":\"app-release-androidTest.apk\",\"size\":100,\"browser_download_url\":\"" + prefix + "app-release-androidTest.apk\"},"
                + "{\"name\":\"app-release-unsigned.apk\",\"size\":100,\"browser_download_url\":\"" + prefix + "app-release-unsigned.apk\"}]}";
        AppUpdateSupport.Release none = AppUpdateSupport.parseRelease(onlySkipped, "1.0.13");
        assertFalse(none.hasApk);
        assertFalse(none.hasUpdate);
    }

    @Test public void releaseWithoutAnApkAssetDoesNotOfferAnUpdate() throws Exception {
        String json = "{\"tag_name\":\"v1.0.14\",\"assets\":[{\"name\":\"notes.txt\","
                + "\"browser_download_url\":\"https://github.com/HwFee/HwFee-English/releases/download/v1.0.14/notes.txt\"}]}";
        AppUpdateSupport.Release release = AppUpdateSupport.parseRelease(json, "1.0.13");
        assertTrue(release.newer);
        assertFalse(release.hasApk);
        assertFalse(release.hasUpdate);
        assertEquals("", release.apkUrl);
        assertFalse(AppUpdateSupport.isAllowedDownloadUrl(release.apkUrl));
    }

    @Test public void releaseFromAnotherRepositoryIsNotOffered() throws Exception {
        String json = "{\"tag_name\":\"v1.0.14\",\"assets\":[{\"name\":\"app-release.apk\",\"size\":10,"
                + "\"browser_download_url\":\"https://github.com/someone/other/releases/download/v1.0.14/app-release.apk\"}]}";
        AppUpdateSupport.Release release = AppUpdateSupport.parseRelease(json, "1.0.13");
        assertTrue(release.newer);
        assertFalse(release.hasApk);
        assertFalse(release.hasUpdate);
    }

    @Test public void downloadUrlAllowlistStaysOnThisRepositoryAndMirrorOverHttps() {
        String ok = "https://github.com/HwFee/HwFee-English/releases/download/v1.0.14/app-release.apk";
        String mirrorOk = "https://dav.hwfee.me:8443/hwfee-english/releases/v1.0.15/HwFee-English-v1.0.15-release.apk";
        assertTrue(AppUpdateSupport.isAllowedDownloadUrl(ok));
        assertTrue(AppUpdateSupport.isAllowedDownloadUrl(mirrorOk));
        assertFalse(AppUpdateSupport.isAllowedDownloadUrl(ok.replace("https:", "http:")));
        assertFalse(AppUpdateSupport.isAllowedDownloadUrl(mirrorOk.replace("https:", "http:")));
        assertFalse(AppUpdateSupport.isAllowedDownloadUrl(
                "https://dav.hwfee.me/hwfee-english/releases/v1.0.15/HwFee-English-v1.0.15-release.apk"));
        assertFalse(AppUpdateSupport.isAllowedDownloadUrl(
                "https://dav.hwfee.me:8080/hwfee-english/releases/v1.0.15/HwFee-English-v1.0.15-release.apk"));
        assertFalse(AppUpdateSupport.isAllowedDownloadUrl(
                "https://dav.hwfee.me:8443/other/v1.0.15/HwFee-English-v1.0.15-release.apk"));
        assertFalse(AppUpdateSupport.isAllowedDownloadUrl(
                "https://dav.hwfee.me:8443/hwfee-english/releases/v1.0.15/../../evil.apk"));
        assertFalse(AppUpdateSupport.isAllowedDownloadUrl(
                "https://github.com/HwFee/Other/releases/download/v1.0.14/app-release.apk"));
        assertFalse(AppUpdateSupport.isAllowedDownloadUrl(
                "https://github.com/HwFee/HwFee-English/releases/download/v1.0.14/app-release.apk.exe"));
        assertFalse(AppUpdateSupport.isAllowedDownloadUrl(
                "https://github.com/HwFee/HwFee-English/releases/download/v1.0.14/../../evil.apk"));
        assertFalse(AppUpdateSupport.isAllowedDownloadUrl(
                "https://github.com@evil.example/HwFee/HwFee-English/releases/download/v1.0.14/app-release.apk"));
        assertFalse(AppUpdateSupport.isAllowedDownloadUrl(
                "https://github.com:8443/HwFee/HwFee-English/releases/download/v1.0.14/app-release.apk"));
        assertFalse(AppUpdateSupport.isAllowedDownloadUrl(null));
    }

    @Test public void redirectHostsAreLimitedToGitHubAndMirror() {
        assertTrue(AppUpdateSupport.isAllowedAssetHost("https://github.com/HwFee/HwFee-English/releases/download/v1.0.14/app-release.apk"));
        assertTrue(AppUpdateSupport.isAllowedAssetHost("https://objects.githubusercontent.com/github-production-release-asset/x"));
        assertTrue(AppUpdateSupport.isAllowedAssetHost("https://release-assets.githubusercontent.com/x"));
        assertTrue(AppUpdateSupport.isAllowedAssetHost("https://dav.hwfee.me:8443/hwfee-english/releases/v1.0.15/app-release.apk"));
        assertFalse(AppUpdateSupport.isAllowedAssetHost("https://dav.hwfee.me/hwfee-english/releases/v1.0.15/app-release.apk"));
        assertFalse(AppUpdateSupport.isAllowedAssetHost("https://.githubusercontent.com/x"));
        assertFalse(AppUpdateSupport.isAllowedAssetHost("https://..githubusercontent.com/x"));
        assertFalse(AppUpdateSupport.isAllowedAssetHost("http://objects.githubusercontent.com/x"));
        assertFalse(AppUpdateSupport.isAllowedAssetHost("https://evil.example/app.apk"));
        assertFalse(AppUpdateSupport.isAllowedAssetHost("https://objects.githubusercontent.com@evil.example/x"));
        assertFalse(AppUpdateSupport.isAllowedAssetHost(""));
    }

    @Test public void digestIsNormalizedAndSha256MatchesFileContents() throws Exception {
        assertEquals("a".repeat(64), AppUpdateSupport.normalizeDigest(" SHA256:" + "A".repeat(64) + " "));
        assertEquals("", AppUpdateSupport.normalizeDigest("sha256:xyz"));
        assertEquals("", AppUpdateSupport.normalizeDigest("md5:abc"));

        tempFile = Files.createTempFile("hwfee-update", ".apk").toFile();
        try (FileOutputStream out = new FileOutputStream(tempFile)) {
            out.write("hello".getBytes(StandardCharsets.UTF_8));
        }
        assertEquals("2cf24dba5fb0a30e26e83b2ac5b9e29e1b161e5c1fa7425e73043362938b9824",
                AppUpdateSupport.sha256Hex(tempFile));
    }

    @Test public void versionSlugCannotEscapeTheCacheDirectory() {
        assertEquals("1.0.14", AppUpdateSupport.safeVersionSlug("1.0.14"));
        assertEquals("1.0.14-rc_1", AppUpdateSupport.safeVersionSlug("1.0.14-rc/1"));
        assertEquals("update", AppUpdateSupport.safeVersionSlug(null));
        String slug = AppUpdateSupport.safeVersionSlug("../../evil");
        assertEquals(".._.._evil", slug);
        assertFalse(slug.contains("/"));
        assertFalse(slug.contains("\\"));
    }

    @Test public void clientCheckHandles200404RateLimitAndDraft() throws Exception {
        try (MockWebServer server = new MockWebServer()) {
            server.start();
            AppUpdateSupport.UrlPolicy policy = loopbackPolicy(server);
            AppUpdateClient client = new AppUpdateClient(server.url("/latest").toString(), policy, 2000, 2000);

            String apkUrl = server.url("/download/v1.0.14/HwFee-English-v1.0.14-release.apk").toString();
            server.enqueue(new MockResponse().setBody("{\"tag_name\":\"v1.0.14\",\"body\":null,"
                    + "\"assets\":[{\"name\":\"HwFee-English-v1.0.14-release.apk\",\"size\":10,\"browser_download_url\":\"" + apkUrl + "\"}]}"));
            AppUpdateClient.CheckResult ok = client.check("1.0.13");
            assertFalse(ok.noRelease);
            assertTrue(ok.release.hasUpdate);
            assertEquals("", ok.release.notes);
            RecordedRequest req = server.takeRequest(1, TimeUnit.SECONDS);
            assertNotNull(req);
            assertEquals("APPLICATION_JSON", "application/vnd.github+json, application/json", req.getHeader("Accept"));
            assertEquals("2022-11-28", req.getHeader("X-GitHub-Api-Version"));
            assertEquals("HwFee-English/1.0.13", req.getHeader("User-Agent"));
            assertEquals("identity", req.getHeader("Accept-Encoding"));

            server.enqueue(new MockResponse().setResponseCode(404));
            assertTrue(client.check("1.0.13").noRelease);

            server.enqueue(new MockResponse().setResponseCode(429));
            try {
                client.check("1.0.13");
                fail("expected RATE_LIMITED");
            } catch (AppUpdateClient.Failure failure) {
                assertEquals("RATE_LIMITED", failure.code);
            }

            server.enqueue(new MockResponse().setBody("{\"tag_name\":\"v1.0.14\",\"draft\":true,"
                    + "\"assets\":[{\"name\":\"app-release.apk\",\"size\":10,\"browser_download_url\":\"" + apkUrl + "\"}]}"));
            assertTrue(client.check("1.0.13").noRelease);
        }
    }

    @Test public void clientPrefersPrimaryMirrorAndFallsBackToSecondaryOnErrorOr404() throws Exception {
        try (MockWebServer primary = new MockWebServer();
             MockWebServer fallback = new MockWebServer()) {
            primary.start();
            fallback.start();
            String primaryDownload = primary.url("/download/").toString();
            String fallbackDownload = fallback.url("/download/").toString();
            AppUpdateSupport.UrlPolicy policy = new AppUpdateSupport.UrlPolicy() {
                @Override public boolean allowDownload(String url) {
                    return url != null && (url.startsWith(primaryDownload) || url.startsWith(fallbackDownload));
                }
                @Override public boolean allowRedirect(String url) { return allowDownload(url); }
            };
            AppUpdateClient client = new AppUpdateClient(
                    new String[] { primary.url("/latest.json").toString(), fallback.url("/latest").toString() },
                    policy, 2000, 2000);

            String primaryJson = "{\"tag_name\":\"v1.0.15\",\"assets\":[{\"name\":\"HwFee-English-v1.0.15-release.apk\","
                    + "\"size\":10,\"browser_download_url\":\"" + primaryDownload + "v1.0.15/app-release.apk\"}]}";
            String fallbackJson = "{\"tag_name\":\"v1.0.15\",\"assets\":[{\"name\":\"HwFee-English-v1.0.15-release.apk\","
                    + "\"size\":10,\"browser_download_url\":\"" + fallbackDownload + "v1.0.15/app-release.apk\"}]}";

            // 1. Primary succeeds -> fallback is never touched.
            primary.enqueue(new MockResponse().setBody(primaryJson));
            AppUpdateClient.CheckResult hit = client.check("1.0.14");
            assertFalse(hit.noRelease);
            assertEquals("1.0.15", hit.release.version);
            assertEquals(1, primary.getRequestCount());
            assertEquals(0, fallback.getRequestCount());

            // 2. Primary 500 -> falls back to secondary.
            primary.enqueue(new MockResponse().setResponseCode(500));
            fallback.enqueue(new MockResponse().setBody(fallbackJson));
            AppUpdateClient.CheckResult recovered = client.check("1.0.14");
            assertFalse(recovered.noRelease);
            assertEquals(fallbackDownload + "v1.0.15/app-release.apk", recovered.release.apkUrl);

            // 3. Primary 404 -> falls back to secondary; both 404 -> noRelease.
            primary.enqueue(new MockResponse().setResponseCode(404));
            fallback.enqueue(new MockResponse().setBody(fallbackJson));
            assertFalse(client.check("1.0.14").noRelease);

            primary.enqueue(new MockResponse().setResponseCode(404));
            fallback.enqueue(new MockResponse().setResponseCode(404));
            assertTrue(client.check("1.0.14").noRelease);

            // 4. Both rate-limited -> RATE_LIMITED propagates.
            primary.enqueue(new MockResponse().setResponseCode(429));
            fallback.enqueue(new MockResponse().setResponseCode(429));
            try {
                client.check("1.0.14");
                fail("expected RATE_LIMITED");
            } catch (AppUpdateClient.Failure failure) {
                assertEquals("RATE_LIMITED", failure.code);
            }
        }
    }

    @Test public void clientDownloadsThroughRedirectVerifiesDigestPrunesOldFilesAndReusesCache() throws Exception {
        tempDir = Files.createTempDirectory("hwfee-update-client").toFile();
        File oldApk = new File(tempDir, "hwfee-english-1.0.13.apk");
        File stalePart = new File(tempDir, "hwfee-english-1.0.14.apk.part");
        Files.write(oldApk.toPath(), new byte[]{1, 2, 3});
        Files.write(stalePart.toPath(), new byte[]{4, 5});

        byte[] payload = "signed-apk-payload-bytes".getBytes(StandardCharsets.UTF_8);
        String digest = sha256(payload);

        try (MockWebServer server = new MockWebServer()) {
            server.start();
            AppUpdateSupport.UrlPolicy policy = loopbackPolicy(server);
            AppUpdateClient client = new AppUpdateClient(server.url("/latest").toString(), policy, 2000, 2000);

            AppUpdateSupport.Release release = new AppUpdateSupport.Release();
            release.version = "1.0.14";
            release.hasApk = true;
            release.hasUpdate = true;
            release.apkName = "HwFee-English-v1.0.14-release.apk";
            release.apkUrl = server.url("/download/v1.0.14/HwFee-English-v1.0.14-release.apk").toString();
            release.apkSize = payload.length;
            release.sha256 = digest;

            server.enqueue(new MockResponse().setResponseCode(302)
                    .addHeader("Location", server.url("/cdn/asset.apk").toString()));
            server.enqueue(new MockResponse().setBody(new Buffer().write(payload)));

            List<Boolean> doneEvents = new ArrayList<>();
            AtomicLong clock = new AtomicLong(1000L);
            AppUpdateClient.DownloadResult first = client.download(
                    release, tempDir, new AtomicBoolean(false), new AtomicReference<>(),
                    (loaded, total, done) -> doneEvents.add(done), clock::get);

            assertFalse(first.cached);
            assertEquals(payload.length, first.size);
            assertTrue(first.file.isFile());
            assertArrayEquals(payload, Files.readAllBytes(first.file.toPath()));
            assertFalse("stale APK should be pruned", oldApk.exists());
            assertFalse("part file should not remain", stalePart.exists());
            assertTrue(doneEvents.contains(Boolean.TRUE));
            assertEquals(2, server.getRequestCount());

            AppUpdateClient.DownloadResult second = client.download(
                    release, tempDir, new AtomicBoolean(false), new AtomicReference<>(), null, clock::get);
            assertTrue(second.cached);
            assertEquals(first.file.getAbsolutePath(), second.file.getAbsolutePath());
            assertEquals(2, server.getRequestCount());
        }
    }

    @Test public void clientRejectsDisallowedRedirectSizeMismatchAndDigestMismatch() throws Exception {
        tempDir = Files.createTempDirectory("hwfee-update-errors").toFile();
        try (MockWebServer server = new MockWebServer()) {
            server.start();
            AppUpdateSupport.UrlPolicy policy = loopbackPolicy(server);
            AppUpdateClient client = new AppUpdateClient(server.url("/latest").toString(), policy, 2000, 2000);

            AppUpdateSupport.Release release = new AppUpdateSupport.Release();
            release.version = "1.0.14";
            release.hasApk = true;
            release.hasUpdate = true;
            release.apkName = "app-release.apk";
            release.apkUrl = server.url("/download/v1.0.14/app-release.apk").toString();
            release.apkSize = 5;
            release.sha256 = sha256("hello".getBytes(StandardCharsets.UTF_8));

            server.enqueue(new MockResponse().setResponseCode(302)
                    .addHeader("Location", "https://evil.example/evil.apk"));
            try {
                client.download(release, tempDir, new AtomicBoolean(false), new AtomicReference<>(), null, () -> 0L);
                fail("expected INVALID_URL");
            } catch (AppUpdateClient.Failure failure) {
                assertEquals("INVALID_URL", failure.code);
            }

            server.enqueue(new MockResponse().setBody("hi"));
            try {
                client.download(release, tempDir, new AtomicBoolean(false), new AtomicReference<>(), null, () -> 0L);
                fail("expected SIZE_MISMATCH");
            } catch (AppUpdateClient.Failure failure) {
                assertEquals("SIZE_MISMATCH", failure.code);
            }
            assertEquals(0, tempDir.listFiles().length);

            server.enqueue(new MockResponse().setBody("hello-too-long"));
            try {
                client.download(release, tempDir, new AtomicBoolean(false), new AtomicReference<>(), null, () -> 0L);
                fail("expected SIZE_MISMATCH on oversized stream");
            } catch (AppUpdateClient.Failure failure) {
                assertEquals("SIZE_MISMATCH", failure.code);
            }
            assertEquals(0, tempDir.listFiles().length);

            server.enqueue(new MockResponse().setBody("world"));
            try {
                client.download(release, tempDir, new AtomicBoolean(false), new AtomicReference<>(), null, () -> 0L);
                fail("expected DIGEST_MISMATCH");
            } catch (AppUpdateClient.Failure failure) {
                assertEquals("DIGEST_MISMATCH", failure.code);
            }
            assertEquals(0, tempDir.listFiles().length);
        }
    }

    @Test public void clientCancelAbortsBlockedDownloadAndCleansPartFile() throws Exception {
        tempDir = Files.createTempDirectory("hwfee-update-cancel").toFile();
        try (MockWebServer server = new MockWebServer()) {
            server.start();
            AppUpdateSupport.UrlPolicy policy = loopbackPolicy(server);
            AppUpdateClient client = new AppUpdateClient(server.url("/latest").toString(), policy, 2000, 10000);

            byte[] large = new byte[128 * 1024];
            server.enqueue(new MockResponse()
                    .setBody(new Buffer().write(large))
                    .throttleBody(1024, 250, TimeUnit.MILLISECONDS));

            AppUpdateSupport.Release release = new AppUpdateSupport.Release();
            release.version = "1.0.14";
            release.hasApk = true;
            release.hasUpdate = true;
            release.apkName = "app-release.apk";
            release.apkUrl = server.url("/download/v1.0.14/app-release.apk").toString();
            release.apkSize = large.length;

            AtomicBoolean cancelFlag = new AtomicBoolean(false);
            AtomicReference<HttpURLConnection> activeConn = new AtomicReference<>();
            AtomicBoolean firstProgress = new AtomicBoolean(false);
            ExecutorService pool = Executors.newSingleThreadExecutor();
            try {
                Future<?> future = pool.submit(() -> {
                    client.download(release, tempDir, cancelFlag, activeConn,
                            (loaded, total, done) -> firstProgress.set(true), System::currentTimeMillis);
                    return null;
                });
                long deadline = System.currentTimeMillis() + 3000;
                while ((!firstProgress.get() || activeConn.get() == null) && System.currentTimeMillis() < deadline) {
                    Thread.sleep(10);
                }
                assertTrue("download should start streaming", firstProgress.get());
                cancelFlag.set(true);
                HttpURLConnection conn = activeConn.getAndSet(null);
                if (conn != null) conn.disconnect();
                try {
                    future.get(3, TimeUnit.SECONDS);
                    fail("expected Cancelled");
                } catch (Exception execution) {
                    assertTrue(execution.getCause() instanceof AppUpdateClient.Cancelled);
                }
                assertEquals(0, tempDir.listFiles().length);
            } finally {
                pool.shutdownNow();
            }
        }
    }
}

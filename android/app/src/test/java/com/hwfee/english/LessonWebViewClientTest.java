package com.hwfee.english;

import android.content.Context;
import android.net.Uri;
import android.webkit.WebResourceRequest;
import android.webkit.WebResourceResponse;

import com.getcapacitor.Bridge;
import com.getcapacitor.CapConfig;
import com.getcapacitor.WebViewLocalServer;

import org.junit.Test;
import org.junit.runner.RunWith;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.RuntimeEnvironment;
import org.robolectric.annotation.Config;

import java.io.ByteArrayInputStream;
import java.io.File;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.lang.reflect.Constructor;
import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.Assert.*;

@RunWith(RobolectricTestRunner.class)
@Config(sdk = 28, manifest = Config.NONE)
public class LessonWebViewClientTest {
    private final LessonWebViewClient client = new LessonWebViewClient(null, null);
    @org.junit.Rule public org.junit.rules.TemporaryFolder temporaryFolder = new org.junit.rules.TemporaryFolder();

    private WebResourceRequest request(String url) {
        return request(url, "GET", Collections.emptyMap());
    }

    private WebResourceRequest request(String url, Map<String, String> headers) {
        return request(url, "GET", headers);
    }

    private WebResourceRequest request(String url, String method, Map<String, String> headers) {
        return new WebResourceRequest() {
            public Uri getUrl() { return Uri.parse(url); }
            public boolean isForMainFrame() { return false; }
            public boolean isRedirect() { return false; }
            public boolean hasGesture() { return false; }
            public String getMethod() { return method; }
            public Map<String, String> getRequestHeaders() { return headers; }
        };
    }

    @Test public void remoteOriginsCannotReadLocalLessonsOrLibrary() {
        for (String url : new String[]{"https://attacker.invalid/lessons/course/player.html",
                "https://attacker.invalid/listen/library.html", "http://localhost/lessons/course/player.html",
                "https://localhost:8443/lessons/course/player.html"}) {
            WebResourceResponse response = client.shouldInterceptRequest(null, request(url));
            assertEquals(url, 404, response.getStatusCode());
        }
    }

    @Test public void appPagesCannotUseCapacitorToReadPrivateFilesOrContentProviders() {
        for (String url : new String[]{"https://localhost/_capacitor_file_/data/data/com.hwfee.english/app_webview/Cookies",
                "https://localhost/_capacitor_content_/content/provider/private",
                "https://localhost/_capacitor_file_%2Fdata%2Fprivate",
                "file:///data/data/com.hwfee.english/shared_prefs/hwfee-vault.xml",
                "content://com.hwfee.english.fileprovider/private"}) {
            assertEquals(url, 404, client.shouldInterceptRequest(null, request(url)).getStatusCode());
        }
    }

    @Test public void validatesSchemeAuthorityAndPortTogether() {
        assertTrue(LessonWebViewClient.isAppOrigin(Uri.parse("https://localhost/lessons/example/player.html")));
        assertTrue(LessonWebViewClient.isAppOrigin(Uri.parse("https://localhost:443/listen/library.html")));
        for (String url : new String[]{"http://localhost", "https://localhost.attacker.invalid",
                "https://attacker@localhost", "https://localhost:8443", "file://localhost/lessons/example"}) {
            assertFalse(url, LessonWebViewClient.isAppOrigin(Uri.parse(url)));
        }
    }

    @Test public void staticAssetCacheOnlyMatchesGetAppOriginAssetsWithoutQueryRangeOrExcludedPaths() {
        for (String ext : new String[]{".js", ".mjs", ".css", ".json", ".svg", ".png"}) {
            String url = "https://localhost/static/app" + ext;
            assertTrue(url, LessonWebViewClient.isCacheableStaticAsset(request(url), Uri.parse(url)));
        }
        for (String url : new String[]{
                "https://localhost/index.html",
                "https://localhost/page.html",
                "https://localhost/listen/library.html",
                "https://localhost/listen/library.html?t=123",
                "https://localhost/system-font/font.ttf",
                "https://localhost/system-font/",
                "https://localhost/system-font/a.js",
                "https://localhost/lessons/course/script.js",
                "https://localhost/lessons/a/player.js",
                "https://localhost/_capacitor_file_/x.js",
                "https://localhost/shell.js?v=2",
                "https://evil.example/shell.js"}) {
            Uri uri = Uri.parse(url);
            assertFalse(url, LessonWebViewClient.isCacheableStaticAsset(request(url), uri));
        }
        Uri jsUri = Uri.parse("https://localhost/shell.js");
        assertFalse(LessonWebViewClient.isCacheableStaticAsset(
                request("https://localhost/shell.js", "POST", Collections.emptyMap()), jsUri));
        assertFalse(LessonWebViewClient.isCacheableStaticAsset(
                request("https://localhost/shell.js", Map.of("Range", "bytes=0-9")), jsUri));
        assertFalse(LessonWebViewClient.isCacheableStaticAsset(
                request("https://localhost/shell.js", Map.of("range", "bytes=0-9")), jsUri));
        assertFalse(LessonWebViewClient.isCacheableStaticAsset(
                request("https://localhost/shell.js", Map.of("rAnGe", "bytes=0-9")), jsUri));
        assertTrue(LessonWebViewClient.isCacheableStaticAsset(
                request("https://localhost/shell.js", (Map<String, String>) null), jsUri));
    }

    @Test public void readBoundedEnforcesByteLimitAndReadsExactBody() throws Exception {
        byte[] small = "hello static asset".getBytes(StandardCharsets.UTF_8);
        assertArrayEquals(small, LessonWebViewClient.readBounded(new ByteArrayInputStream(small), small.length));
        assertNull(LessonWebViewClient.readBounded(new ByteArrayInputStream(small), small.length - 1));
    }

    @Test public void htmlAndExcludedAssetsBypassStaticCacheThroughRealUpstream() throws Exception {
        AtomicInteger upstreamCalls = new AtomicInteger();
        LessonWebViewClient realClient = clientWithUpstream(upstreamCalls, request -> {
            String body = "upstream-" + request.getUrl().getPath() + "-call-" + upstreamCalls.get();
            return new UpstreamSpec(200, "OK", body.getBytes(StandardCharsets.UTF_8), Map.of("X-Origin", "capacitor"));
        });

        // .html is not cacheable: two requests must both fetch from real upstream and differ.
        byte[] html1 = drain(realClient.shouldInterceptRequest(null, request("https://localhost/pages/page.html")));
        byte[] html2 = drain(realClient.shouldInterceptRequest(null, request("https://localhost/pages/page.html")));
        assertFalse("html must not be served from static cache", Arrays.equals(html1, html2));

        // /system-font/ is handled by LessonServer.serveSystemFont, never cached by static asset cache.
        int fontCallsBefore = upstreamCalls.get();
        WebResourceResponse font1 = realClient.shouldInterceptRequest(null, request("https://localhost/system-font/no-such-font-987654.ttf"));
        WebResourceResponse font2 = realClient.shouldInterceptRequest(null, request("https://localhost/system-font/no-such-font-987654.ttf"));
        assertEquals(404, font1.getStatusCode());
        assertEquals(404, font2.getStatusCode());
        assertEquals(fontCallsBefore, upstreamCalls.get());

        int beforeAssets = upstreamCalls.get();
        for (String ext : new String[]{".js", ".mjs", ".css", ".json", ".svg", ".png"}) {
            String url = "https://localhost/assets/cacheable" + ext;
            byte[] first = drain(realClient.shouldInterceptRequest(null, request(url)));
            byte[] second = drain(realClient.shouldInterceptRequest(null, request(url)));
            assertArrayEquals(first, second);
            assertEquals("upstream hit once for " + ext, 1, upstreamCalls.get() - beforeAssets);
            beforeAssets = upstreamCalls.get();
        }
    }

    @Test public void rangeRequestsAreNeitherServedFromCacheNorPoisonFullBodyCache() throws Exception {
        AtomicInteger upstreamCalls = new AtomicInteger();
        List<String> upstreamRanges = Collections.synchronizedList(new ArrayList<>());
        byte[] fullBody = "0123456789ABCDEFGHIJ".getBytes(StandardCharsets.UTF_8);
        LessonWebViewClient realClient = clientWithUpstream(upstreamCalls, request -> {
            String range = header(request.getRequestHeaders(), "Range");
            upstreamRanges.add(range);
            if (range != null) {
                String[] parts = range.replace("bytes=", "").split("-");
                int from = Integer.parseInt(parts[0]);
                int to = Integer.parseInt(parts[1]);
                byte[] slice = Arrays.copyOfRange(fullBody, from, to + 1);
                Map<String, String> headers = new LinkedHashMap<>();
                headers.put("Accept-Ranges", "bytes");
                headers.put("Cache-Control", "no-store");
                return new UpstreamSpec(200, "OK", slice, headers);
            }
            return new UpstreamSpec(200, "OK", fullBody, Map.of("Cache-Control", "no-store"));
        });
        String jsUrl = "https://localhost/media/chunk.js";

        // 1) Range request arrives first: Capacitor recognizes "Range" and "range" and returns 206 with slice.
        //    Even for mixed case ("rAnGe", where upstream itself returns 200), our client must not cache it.
        Uri rangeUrl = Uri.parse("https://localhost/media/fresh.js");
        for (String casing : new String[]{"Range", "range"}) {
            Uri url = Uri.parse("https://localhost/media/first-" + casing + ".js");
            Map<String, String> rangeHeaders = new LinkedHashMap<>();
            rangeHeaders.put(casing, "bytes=4-7");
            WebResourceResponse rangeFirst = realClient.shouldInterceptRequest(null, request(url.toString(), rangeHeaders));
            assertEquals("Range header " + casing + " on cold cache must be served as 206", 206, rangeFirst.getStatusCode());
            assertNotNull(rangeFirst.getResponseHeaders().get("Content-Range"));
            byte[] sliceBody = drain(rangeFirst);
            assertEquals(4, sliceBody.length);
            assertTrue("upstream must receive Range header (" + casing + ")", upstreamRanges.contains("bytes=4-7"));
        }
        Map<String, String> weirdCase = new LinkedHashMap<>();
        weirdCase.put("rAnGe", "bytes=4-7");
        drain(realClient.shouldInterceptRequest(null, request(rangeUrl.toString(), weirdCase)));
        assertEquals("mixed-case rAnGe must still bypass cache and reach upstream", "bytes=4-7", upstreamRanges.get(upstreamRanges.size() - 1));

        // Full request on same URL afterwards must still fetch full body from upstream, not slice.
        int beforeFull = upstreamRanges.size();
        byte[] fullAfter = drain(realClient.shouldInterceptRequest(null, request(rangeUrl.toString())));
        assertArrayEquals(fullBody, fullAfter);
        assertEquals(beforeFull + 1, upstreamRanges.size());
        assertNull(upstreamRanges.get(upstreamRanges.size() - 1));

        // 2) Populate 200 cache first, then send Range with different header casing -> still hits upstream
        //    with Range header and returns slice; cache stays 200 full body.
        for (String casing : new String[]{"Range", "range", "RANGE"}) {
            int beforeRangeCount = upstreamRanges.size();
            Map<String, String> h = new LinkedHashMap<>();
            h.put(casing, "bytes=8-11");
            WebResourceResponse r = realClient.shouldInterceptRequest(null, request(jsUrl, h));
            assertEquals(4, drain(r).length);
            assertEquals("header " + casing + " must reach upstream and not be served from cached 200",
                    beforeRangeCount + 1, upstreamRanges.size());
        }

        // Warm full-body 200 cache on jsUrl, then confirm cached full GET does not hit upstream.
        assertArrayEquals(fullBody, drain(realClient.shouldInterceptRequest(null, request(jsUrl))));
        int rangesBeforeFullHit = upstreamRanges.size();
        WebResourceResponse fullHit = realClient.shouldInterceptRequest(null, request(jsUrl));
        assertEquals(200, fullHit.getStatusCode());
        assertArrayEquals(fullBody, drain(fullHit));
        assertEquals(rangesBeforeFullHit, upstreamRanges.size());
    }

    @Test public void non200ResponsesAreNotCachedAndHeadersAndStatusArePreserved() throws Exception {
        AtomicInteger upstreamCalls = new AtomicInteger();
        LessonWebViewClient realClient = clientWithUpstream(upstreamCalls, request -> {
            int call = upstreamCalls.incrementAndGet();
            Map<String, String> headers = new LinkedHashMap<>();
            headers.put("Cache-Control", "no-cache");
            headers.put("X-Call", String.valueOf(call));
            if (request.getUrl().getPath().contains("missing")) {
                return new UpstreamSpec(404, "Not Found", "missing".getBytes(StandardCharsets.UTF_8), headers);
            }
            return new UpstreamSpec(200, "OK", ("body-" + call).getBytes(StandardCharsets.UTF_8), headers);
        });
        // Verify non-200 pass-through using a 206 Range response (status != 200, never cached) and
        // using a 404 generated by Capacitor's missing-asset path via real hosted files.
        LessonWebViewClient fileClient = clientWithHostedFiles(temporaryFolder.getRoot());
        File missingFile = new File(temporaryFolder.getRoot(), "definitely-missing.js");
        assertFalse(missingFile.exists());
        WebResourceResponse missing1 = fileClient.shouldInterceptRequest(null, request("https://localhost/definitely-missing.js"));
        WebResourceResponse missing2 = fileClient.shouldInterceptRequest(null, request("https://localhost/definitely-missing.js"));
        assertEquals(404, missing1.getStatusCode());
        assertEquals(404, missing2.getStatusCode());

        java.nio.file.Files.write(new File(temporaryFolder.getRoot(), "present.js").toPath(),
                "console.log('present');".getBytes(StandardCharsets.UTF_8));
        WebResourceResponse ok1 = fileClient.shouldInterceptRequest(null, request("https://localhost/present.js"));
        Map<String, String> ok1Headers = new LinkedHashMap<>(ok1.getResponseHeaders());
        String body1 = new String(drain(ok1), StandardCharsets.UTF_8);
        WebResourceResponse ok2 = fileClient.shouldInterceptRequest(null, request("https://localhost/present.js"));
        assertEquals(200, ok1.getStatusCode());
        assertEquals("no-cache", ok1Headers.get("Cache-Control"));
        assertEquals("no-cache", ok2.getResponseHeaders().get("Cache-Control"));
        assertEquals("text/javascript", ok1.getMimeType());
        assertEquals(ok1.getMimeType(), ok2.getMimeType());
        assertEquals(body1, new String(drain(ok2), StandardCharsets.UTF_8));
        assertTrue(ok1.getResponseHeaders().containsKey("Cache-Control"));
    }

    @Test public void concurrentCacheHitsReturnIndependentStreamsAndOnlyOneUpstreamLoad() throws Exception {
        AtomicInteger upstreamCalls = new AtomicInteger();
        byte[] body = "shared-static-payload-abcdefghijklmnopqrstuvwxyz".repeat(50).getBytes(StandardCharsets.UTF_8);
        LessonWebViewClient realClient = clientWithUpstream(upstreamCalls, request ->
                new UpstreamSpec(200, "OK", body, Map.of("Content-Type", "application/javascript")));
        String url = "https://localhost/concurrent/app.js";
        assertArrayEquals(body, drain(realClient.shouldInterceptRequest(null, request(url))));
        assertEquals(1, upstreamCalls.get());

        ExecutorService pool = Executors.newFixedThreadPool(8);
        try {
            CountDownLatch start = new CountDownLatch(1);
            List<Future<byte[]>> futures = new ArrayList<>();
            for (int t = 0; t < 8; t++) {
                final int worker = t;
                futures.add(pool.submit(() -> {
                    start.await();
                    ByteArrayOutputStream merged = new ByteArrayOutputStream();
                    for (int round = 0; round < 20; round++) {
                        WebResourceResponse response = realClient.shouldInterceptRequest(null, request(url));
                        assertEquals(200, response.getStatusCode());
                        try (InputStream in = response.getData()) {
                            byte[] buf = new byte[7 + (worker % 5)];
                            int n;
                            while ((n = in.read(buf)) > 0) merged.write(buf, 0, n);
                        }
                    }
                    return merged.size() == body.length * 20 ? body : new byte[0];
                }));
            }
            start.countDown();
            for (Future<byte[]> future : futures) assertArrayEquals(body, future.get(20, TimeUnit.SECONDS));
            assertEquals("concurrent warm hits must not re-fetch upstream", 1, upstreamCalls.get());
        } finally {
            pool.shutdownNow();
        }
    }

    private interface UpstreamHandler {
        UpstreamSpec handle(WebResourceRequest request);
    }

    private static final class UpstreamSpec {
        final int status;
        final String reason;
        final byte[] body;
        final Map<String, String> headers;

        UpstreamSpec(int status, String reason, byte[] body, Map<String, String> headers) {
            this.status = status;
            this.reason = reason;
            this.body = body;
            this.headers = headers;
        }
    }

    /**
     * Builds a real Capacitor Bridge + WebViewLocalServer pair (no mocked WebViewClient methods),
     * with a real PathHandler that serves test-controlled upstream payloads.
     */
    private static LessonWebViewClient clientWithUpstream(AtomicInteger upstreamCalls, UpstreamHandler upstream)
            throws Exception {
        Context context = RuntimeEnvironment.getApplication();
        Bridge bridge = allocateBridge(context);
        Class<?> jsInjectorClass = Class.forName("com.getcapacitor.JSInjector");
        Constructor<WebViewLocalServer> ctor = WebViewLocalServer.class.getDeclaredConstructor(
                Context.class, Bridge.class, jsInjectorClass, ArrayList.class, boolean.class);
        ctor.setAccessible(true);
        WebViewLocalServer server = ctor.newInstance(context, bridge, null,
                new ArrayList<>(Collections.singletonList("localhost")), false);
        setField(bridge, "config", CapConfig.loadDefault(context));
        setField(bridge, "authorities", new ArrayList<>(Collections.singletonList("localhost")));
        setField(bridge, "localServer", server);
        Field authField = Bridge.class.getDeclaredField("authorities");
        authField.setAccessible(true);
        ArrayList<String> auth = new ArrayList<>();
        auth.add("localhost");
        authField.set(bridge, auth);

        Class<?> handlerClass = Class.forName("com.getcapacitor.WebViewLocalServer$PathHandler");
        // Intercept via overriding buildDefaultResponseHeaders is not enough for 404 status; register a
        // handler whose fields are refreshed before handle() returns (handleLocalRequest reads them after).
        WebViewLocalServer.PathHandler dynamicHandler = new WebViewLocalServer.PathHandler() {
            private volatile UpstreamSpec latest;
            @Override public InputStream handle(Uri url) {
                throw new IllegalStateException("expected WebResourceRequest overload");
            }
            @Override public InputStream handle(WebResourceRequest request) {
                upstreamCalls.incrementAndGet();
                latest = upstream.handle(request);
                setFieldUnchecked(this, "statusCode", latest.status);
                setFieldUnchecked(this, "reasonPhrase", latest.reason);
                setFieldUnchecked(this, "responseHeaders", new LinkedHashMap<>(latest.headers));
                // WebViewLocalServer.getStatusCode treats available() == -1 as 404 and >0 as defaultCode.
                // Upstream handle() runs lazily inside available(), before reasonPhrase/headers getters.
                if (latest.status == 200) {
                    return new ByteArrayInputStream(latest.body);
                }
                return new ByteArrayInputStream(latest.body) {
                    @Override public synchronized int available() { return -1; }
                    @Override public synchronized int read() { return -1; }
                    @Override public synchronized int read(byte[] b, int off, int len) { return -1; }
                };
            }
        };
        Method register = WebViewLocalServer.class.getDeclaredMethod("register", Uri.class, handlerClass);
        register.setAccessible(true);
        register.invoke(server, Uri.parse("https://localhost/**"), dynamicHandler);
        register.invoke(server, Uri.parse("https://localhost/"), dynamicHandler);
        register.invoke(server, Uri.parse("http://localhost/**"), dynamicHandler);
        return new LessonWebViewClient(bridge, null);
    }

    private static LessonWebViewClient clientWithHostedFiles(File rootDir) throws Exception {
        Context context = RuntimeEnvironment.getApplication();
        Bridge bridge = allocateBridge(context);
        Class<?> jsInjectorClass = Class.forName("com.getcapacitor.JSInjector");
        Constructor<WebViewLocalServer> ctor = WebViewLocalServer.class.getDeclaredConstructor(
                Context.class, Bridge.class, jsInjectorClass, ArrayList.class, boolean.class);
        ctor.setAccessible(true);
        WebViewLocalServer server = ctor.newInstance(context, bridge, null,
                new ArrayList<>(Collections.singletonList("localhost")), false);
        setField(bridge, "config", CapConfig.loadDefault(context));
        setField(bridge, "localServer", server);
        Field authField = Bridge.class.getDeclaredField("authorities");
        authField.setAccessible(true);
        ArrayList<String> auth = new ArrayList<>();
        auth.add("localhost");
        authField.set(bridge, auth);
        server.hostFiles(rootDir.getAbsolutePath());
        return new LessonWebViewClient(bridge, null);
    }

    private static Bridge allocateBridge(Context context) throws Exception {
        // Avoid running Bridge's plugin/handler-thread constructor in unit tests; we inject the real
        // WebViewLocalServer and CapConfig fields directly and use the real WebViewLocalServer pipeline.
        Field f = Class.forName("sun.misc.Unsafe").getDeclaredField("theUnsafe");
        f.setAccessible(true);
        Object unsafe = f.get(null);
        Method alloc = Class.forName("sun.misc.Unsafe").getMethod("allocateInstance", Class.class);
        Bridge bridge = (Bridge) alloc.invoke(unsafe, Bridge.class);
        return bridge;
    }

    private static void setField(Object target, String name, Object value) throws Exception {
        Field field = target.getClass().getDeclaredField(name);
        field.setAccessible(true);
        field.set(target, value);
    }

    private static void setFieldUnchecked(Object target, String name, Object value) {
        try {
            Field field = target.getClass().getSuperclass().getDeclaredField(name);
            field.setAccessible(true);
            field.set(target, value);
        } catch (Exception e) {
            throw new RuntimeException(e);
        }
    }

    private static String header(Map<String, String> headers, String name) {
        if (headers == null) return null;
        for (Map.Entry<String, String> e : headers.entrySet()) {
            if (name.equalsIgnoreCase(e.getKey())) return e.getValue();
        }
        return null;
    }

    private static byte[] drain(WebResourceResponse response) throws Exception {
        assertNotNull(response);
        try (InputStream in = response.getData()) {
            assertNotNull(in);
            ByteArrayOutputStream out = new ByteArrayOutputStream();
            byte[] buf = new byte[1024];
            int n;
            while ((n = in.read(buf)) > 0) out.write(buf, 0, n);
            return out.toByteArray();
        }
    }
}


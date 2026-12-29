package com.hwfee.english;

import android.net.Uri;
import android.webkit.WebResourceRequest;
import android.webkit.WebResourceResponse;
import android.webkit.WebView;

import com.getcapacitor.Bridge;
import com.getcapacitor.BridgeWebViewClient;

import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.util.HashMap;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

/**
 * Adds two routes to Capacitor's own asset server:
 *   /lessons/&lt;id&gt;/...   imported lesson files, with byte ranges honoured
 *   /listen/library.html  the library template with the live lesson index injected
 * Everything else falls through to Capacitor untouched.
 */
public class LessonWebViewClient extends BridgeWebViewClient {

    private static final int MAX_ASSET_BYTES = 1024 * 1024;
    private static final long MAX_CACHE_BYTES = 4L * 1024 * 1024;

    private final LessonStore store;
    private final Map<String, CachedAsset> assetCache = new ConcurrentHashMap<>();
    private long cachedAssetBytes = 0L;

    private static final class CachedAsset {
        final String mimeType;
        final String encoding;
        final int statusCode;
        final String reasonPhrase;
        final Map<String, String> headers;
        final byte[] body;

        CachedAsset(WebResourceResponse response, byte[] body) {
            this.mimeType = response.getMimeType();
            this.encoding = response.getEncoding();
            this.statusCode = response.getStatusCode();
            this.reasonPhrase = response.getReasonPhrase();
            Map<String, String> source = response.getResponseHeaders();
            this.headers = source == null ? null : new HashMap<>(source);
            this.body = body;
        }

        WebResourceResponse toResponse() {
            Map<String, String> headersCopy = headers == null ? null : new HashMap<>(headers);
            return new WebResourceResponse(mimeType, encoding, statusCode, reasonPhrase,
                    headersCopy, new ByteArrayInputStream(body));
        }
    }

    public LessonWebViewClient(Bridge bridge, LessonStore store) {
        super(bridge);
        this.store = store;
    }

    @Override
    public WebResourceResponse shouldInterceptRequest(WebView view, WebResourceRequest request) {
        Uri url = request.getUrl();
        String path = url.getPath();
        // This app never uses Capacitor's generic filesystem/content proxy. In a
        // shared-origin lesson, that proxy could expose WebView cookies and app files.
        if ("file".equalsIgnoreCase(url.getScheme()) || "content".equalsIgnoreCase(url.getScheme())
                || (isAppOrigin(url) && path != null && (path.startsWith("/_capacitor_file_")
                || path.startsWith("/_capacitor_content_")))) {
            return LessonServer.notFound();
        }
        if (path != null) {
            try {
                if (path.startsWith("/lessons/")) {
                    if (!isAppOrigin(url)) return LessonServer.notFound();
                    return LessonServer.serveLesson(store, request);
                }
                if (path.equals("/listen/library.html")) {
                    if (!isAppOrigin(url)) return LessonServer.notFound();
                    return LessonServer.serveLibrary(view.getContext(), store);
                }
                if (path.startsWith("/system-font/")) {
                    if (!isAppOrigin(url)) return LessonServer.notFound();
                    return LessonServer.serveSystemFont(path.substring("/system-font/".length()));
                }
                if (isCacheableStaticAsset(request, url)) {
                    return serveCachedStatic(view, request, url.toString());
                }
            } catch (Exception error) {
                return LessonServer.error("text/plain", "读取失败：" + error.getMessage());
            }
        }
        return super.shouldInterceptRequest(view, request);
    }

    private WebResourceResponse serveCachedStatic(WebView view, WebResourceRequest request, String cacheKey) throws IOException {
        CachedAsset cached = assetCache.get(cacheKey);
        if (cached != null) return cached.toResponse();
        WebResourceResponse upstream = super.shouldInterceptRequest(view, request);
        if (upstream == null || upstream.getData() == null || upstream.getStatusCode() != 200) {
            return upstream;
        }
        byte[] body;
        try (InputStream in = upstream.getData()) {
            body = readBounded(in, MAX_ASSET_BYTES);
        }
        if (body == null) {
            // Oversized stream: return a fresh response from upstream rather than caching it.
            return super.shouldInterceptRequest(view, request);
        }
        CachedAsset entry = new CachedAsset(upstream, body);
        synchronized (assetCache) {
            CachedAsset existing = assetCache.get(cacheKey);
            if (existing != null) return existing.toResponse();
            if (cachedAssetBytes + body.length > MAX_CACHE_BYTES) {
                assetCache.clear();
                cachedAssetBytes = 0L;
            }
            assetCache.put(cacheKey, entry);
            cachedAssetBytes += body.length;
        }
        return entry.toResponse();
    }

    static boolean isCacheableStaticAsset(WebResourceRequest request, Uri url) {
        if (!"GET".equalsIgnoreCase(request.getMethod()) || !isAppOrigin(url) || url.getQuery() != null) {
            return false;
        }
        Map<String, String> requestHeaders = request.getRequestHeaders();
        if (requestHeaders != null) {
            for (String name : requestHeaders.keySet()) {
                if ("Range".equalsIgnoreCase(name)) return false;
            }
        }
        String path = url.getPath();
        if (path == null || path.startsWith("/lessons/") || path.startsWith("/_capacitor")
                || path.equals("/listen/library.html") || path.startsWith("/system-font/")) {
            return false;
        }
        String lower = path.toLowerCase(Locale.ROOT);
        return lower.endsWith(".js") || lower.endsWith(".mjs") || lower.endsWith(".css")
                || lower.endsWith(".json") || lower.endsWith(".svg") || lower.endsWith(".png");
    }

    static byte[] readBounded(InputStream in, int maxBytes) throws IOException {
        try {
            return IoSupport.readBounded(in, maxBytes);
        } catch (IoSupport.SizeLimitExceededException tooLarge) {
            return null;
        }
    }

    static boolean isAppOrigin(Uri url) {
        return "https".equalsIgnoreCase(url.getScheme())
                && "localhost".equalsIgnoreCase(url.getHost())
                && (url.getPort() == -1 || url.getPort() == 443)
                && url.getUserInfo() == null;
    }
}

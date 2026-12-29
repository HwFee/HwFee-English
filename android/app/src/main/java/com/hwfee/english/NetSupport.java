package com.hwfee.english;

import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.nio.charset.StandardCharsets;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.ThreadFactory;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;

/** Shared HttpURLConnection setup, total-deadline timers, and origin checks. Callers own disconnecting. */
final class NetSupport {
    private static final ScheduledExecutorService DEADLINES =
            Executors.newSingleThreadScheduledExecutor(daemonThreadFactory("hwfee-http-deadline"));

    private NetSupport() {}

    static ThreadFactory daemonThreadFactory(String name) {
        return runnable -> {
            Thread thread = new Thread(runnable, name);
            thread.setDaemon(true);
            return thread;
        };
    }

    static Map<String, String> headers(String... keyValues) {
        Map<String, String> out = new LinkedHashMap<>();
        for (int i = 0; i + 1 < keyValues.length; i += 2) out.put(keyValues[i], keyValues[i + 1]);
        return out;
    }

    static HttpURLConnection open(String url, String method, int connectTimeoutMs, int readTimeoutMs,
                                  Map<String, String> headers) throws IOException {
        return open(url, method, connectTimeoutMs, readTimeoutMs, headers, true);
    }

    static HttpURLConnection open(String url, String method, int connectTimeoutMs, int readTimeoutMs,
                                  Map<String, String> headers, boolean useCaches) throws IOException {
        return configure((HttpURLConnection) new URL(url).openConnection(),
                method, connectTimeoutMs, readTimeoutMs, headers, useCaches);
    }

    static HttpURLConnection configure(HttpURLConnection connection, String method, int connectTimeoutMs,
                                       int readTimeoutMs, Map<String, String> headers) throws IOException {
        return configure(connection, method, connectTimeoutMs, readTimeoutMs, headers, true);
    }

    static HttpURLConnection configure(HttpURLConnection connection, String method, int connectTimeoutMs,
                                       int readTimeoutMs, Map<String, String> headers, boolean useCaches)
            throws IOException {
        connection.setRequestMethod(method);
        connection.setConnectTimeout(connectTimeoutMs);
        connection.setReadTimeout(readTimeoutMs);
        connection.setUseCaches(useCaches);
        connection.setInstanceFollowRedirects(false);
        if (headers != null) {
            for (Map.Entry<String, String> entry : headers.entrySet()) {
                connection.setRequestProperty(entry.getKey(), entry.getValue());
            }
        }
        return connection;
    }

    static void writeFixedBody(HttpURLConnection connection, byte[] body) throws IOException {
        connection.setDoOutput(true);
        connection.setFixedLengthStreamingMode(body.length);
        try (OutputStream output = connection.getOutputStream()) {
            output.write(body);
        }
    }

    static ScheduledFuture<?> startDeadline(HttpURLConnection connection, AtomicBoolean expired, long timeoutMs) {
        return DEADLINES.schedule(() -> {
            expired.set(true);
            connection.disconnect();
        }, timeoutMs, TimeUnit.MILLISECONDS);
    }

    static void cancelDeadline(ScheduledFuture<?> deadline) {
        if (deadline != null) deadline.cancel(false);
    }

    static void disconnect(HttpURLConnection connection) {
        if (connection == null) return;
        try { connection.disconnect(); } catch (RuntimeException ignored) { /* best-effort teardown */ }
    }

    static void closeErrorStream(HttpURLConnection connection) {
        if (connection != null) IoSupport.closeQuietly(connection.getErrorStream());
    }

    static void closeErrorStreamIfNonOk(HttpURLConnection connection, int status) {
        if (connection != null && (status < 200 || status >= 300)) {
            IoSupport.closeQuietly(connection.getErrorStream());
        }
    }

    static void drainQuietly(InputStream stream) {
        if (stream == null) return;
        try (InputStream in = stream) {
            byte[] buffer = new byte[1024];
            while (in.read(buffer) != -1) { /* drain so close stays clean */ }
        } catch (IOException ignored) { /* best-effort close */ }
    }

    static String readText(InputStream in, int maxBytes) throws IOException {
        if (in == null) return "";
        try (InputStream stream = in) {
            return new String(IoSupport.readBounded(stream, maxBytes), StandardCharsets.UTF_8);
        }
    }

    static boolean isHttps(String scheme, String userInfo) {
        return "https".equalsIgnoreCase(scheme) && userInfo == null;
    }

    static boolean isDefaultHttpsPort(int port) {
        return port == -1 || port == 443;
    }

    static boolean isFollowedRedirect(int status) {
        return status == 301 || status == 302 || status == 303 || status == 307 || status == 308;
    }

    static boolean hasControlChars(String value) {
        for (int i = 0; i < value.length(); i++) {
            char ch = value.charAt(i);
            if (ch < 0x20 || ch == 0x7f) return true;
        }
        return false;
    }
}

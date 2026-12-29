package com.hwfee.english;

import java.io.IOException;
import java.io.InputStream;
import java.net.HttpURLConnection;
import java.net.URI;
import java.net.URISyntaxException;
import java.nio.charset.StandardCharsets;
import java.util.Map;

/** Cookie-authenticated Shanbay HTTP transport. Only the plugin can supply production requests. */
final class ShanbayClient {
    static final String API_ORIGIN = "https://apiv3.shanbay.com";
    static final int MAX_RESPONSE_BYTES = 16 * 1024 * 1024;
    private static final String ORIGIN = "https://web.shanbay.com";

    private final String baseUrl;
    private String lastValidPath;

    ShanbayClient() {
        this(API_ORIGIN);
    }

    /** Internal constructor for loopback HTTP-server tests. */
    ShanbayClient(String baseUrl) {
        this.baseUrl = baseUrl.endsWith("/") ? baseUrl.substring(0, baseUrl.length() - 1) : baseUrl;
    }

    String request(String method, String path, String body, String cookie) throws ShanbayException {
        String verb = validateMethod(method);
        validatePathCached(path);
        String csrf = validateCookie(cookie);

        HttpURLConnection connection = null;
        try {
            Map<String, String> headers = NetSupport.headers(
                    "Accept", "application/json",
                    "Cookie", cookie,
                    "Origin", ORIGIN,
                    "Referer", ORIGIN + "/",
                    "User-Agent", "Mozilla/5.0",
                    "Accept-Encoding", "gzip");
            if (csrf != null) headers.put("X-CSRFToken", csrf);
            if (body != null) headers.put("Content-Type", "application/json");
            connection = NetSupport.open(baseUrl + path, verb, 20000, 30000, headers);
            if (body != null) NetSupport.writeFixedBody(connection, body.getBytes(StandardCharsets.UTF_8));

            int status = connection.getResponseCode();
            if (status == 204) {
                closeResponseStreams(connection);
                return "{}";
            }
            if (status >= 300 && status < 400) {
                closeResponseStreams(connection);
                throw new ShanbayException("REDIRECT_BLOCKED", "扇贝接口暂时不可用，请稍后再试");
            }
            if (status >= 400) {
                NetSupport.closeErrorStream(connection);
                throw statusError(status);
            }

            try (InputStream decoded = IoSupport.openDecodedStream(connection)) {
                if (decoded == null) return "";
                return new String(IoSupport.readBounded(decoded, MAX_RESPONSE_BYTES), StandardCharsets.UTF_8);
            }
        } catch (ShanbayException error) {
            throw error;
        } catch (IoSupport.SizeLimitExceededException error) {
            throw new ShanbayException("RESPONSE_TOO_LARGE", "扇贝返回内容过大，请稍后重试");
        } catch (IOException error) {
            throw new ShanbayException("NETWORK_ERROR", "网络连接失败，请检查网络后重试");
        } finally {
            NetSupport.disconnect(connection);
        }
    }

    private synchronized void validatePathCached(String path) throws ShanbayException {
        if (path != null && path.equals(lastValidPath)) return;
        validatePath(path);
        lastValidPath = path;
    }

    static String validateCookie(String cookie) throws ShanbayException {
        if (cookie == null || cookie.trim().isEmpty() || cookie.length() > 20000 || containsControl(cookie)) {
            throw new ShanbayException("INVALID_COOKIE", "Cookie 格式无效，请重新粘贴扇贝 Cookie");
        }
        String authToken = null;
        String csrf = null;
        for (String part : cookie.split(";")) {
            String[] pair = part.trim().split("=", 2);
            if (pair.length != 2) continue;
            String name = pair[0].trim();
            String value = pair[1].trim();
            if (name.equals("auth_token")) {
                if (value.isEmpty() || authToken != null) {
                    throw new ShanbayException("INVALID_COOKIE", "Cookie 格式无效，请重新粘贴扇贝 Cookie");
                }
                authToken = value;
            } else if (name.equals("csrftoken")) {
                csrf = value;
            }
        }
        if (authToken == null) {
            throw new ShanbayException("INVALID_COOKIE", "Cookie 中缺少 auth_token，请重新连接扇贝");
        }
        return csrf == null || csrf.isEmpty() ? null : csrf;
    }

    private static void validatePath(String path) throws ShanbayException {
        if (path == null || !path.startsWith("/") || path.startsWith("//") || containsHeaderBreak(path)) {
            throw invalidPath();
        }
        try {
            URI uri = new URI(path);
            if (uri.isAbsolute() || uri.getRawAuthority() != null || uri.getRawFragment() != null
                    || uri.getPath() == null || uri.getPath().isEmpty()
                    || containsControl(uri.getPath())) {
                throw invalidPath();
            }
            for (String segment : uri.getPath().split("/")) {
                if (segment.equals(".") || segment.equals("..")) throw invalidPath();
            }
        } catch (URISyntaxException error) {
            throw invalidPath();
        }
    }

    private static ShanbayException invalidPath() {
        return new ShanbayException("INVALID_ARGUMENT", "扇贝请求路径无效");
    }

    private static String validateMethod(String method) throws ShanbayException {
        if (method == null) throw new ShanbayException("INVALID_ARGUMENT", "不支持的请求方法");
        String normalized = method.toUpperCase(java.util.Locale.ROOT);
        if (!normalized.equals("GET") && !normalized.equals("POST") && !normalized.equals("DELETE")
                && !normalized.equals("PUT")) {
            throw new ShanbayException("INVALID_ARGUMENT", "不支持的请求方法");
        }
        return normalized;
    }

    private static ShanbayException statusError(int status) {
        if (status == 401) return new ShanbayException("UNAUTHORIZED", "登录已过期，请重新连接扇贝");
        if (status == 403) return new ShanbayException("FORBIDDEN", "请求被拒绝，请在扇贝网页确认登录状态");
        if (status == 412) return new ShanbayException("NOT_READY", "今日学习数据尚未就绪，请先打开官方学习页");
        if (status == 404) return new ShanbayException("NOT_FOUND", "扇贝没有这条内容");
        if (status == 429) return new ShanbayException("RATE_LIMITED", "请求太频繁，请稍后再试");
        return new ShanbayException("HTTP_ERROR", "扇贝接口暂时不可用，请稍后再试");
    }

    private static boolean containsHeaderBreak(String value) {
        return value.indexOf('\r') >= 0 || value.indexOf('\n') >= 0;
    }

    private static boolean containsControl(String value) {
        return NetSupport.hasControlChars(value);
    }

    private static void closeResponseStreams(HttpURLConnection connection) {
        NetSupport.closeErrorStream(connection);
        try {
            IoSupport.closeQuietly(connection.getInputStream());
        } catch (IOException ignored) {
        }
    }

    static final class ShanbayException extends Exception {
        final String code;

        ShanbayException(String code, String message) {
            super(message);
            this.code = code;
        }
    }

}

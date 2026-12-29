package com.hwfee.english;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.net.HttpURLConnection;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.Locale;
import java.util.zip.GZIPInputStream;

/** Shared stream decoding, bounded reading and hashing helpers for native HTTP/cache paths. */
final class IoSupport {
    private static final char[] HEX = "0123456789abcdef".toCharArray();

    private IoSupport() {}

    static InputStream openDecodedStream(HttpURLConnection connection) throws IOException {
        return wrapDecoded(connection, connection.getInputStream());
    }

    static InputStream wrapDecoded(HttpURLConnection connection, InputStream in) throws IOException {
        if (in == null) return null;
        if (!isGzip(connection == null ? null : connection.getContentEncoding())) return in;
        try {
            return new GZIPInputStream(in, 32 * 1024);
        } catch (IOException | RuntimeException failure) {
            closeQuietly(in);
            throw failure;
        }
    }

    static boolean isGzip(String contentEncoding) {
        if (contentEncoding == null) return false;
        for (String token : contentEncoding.toLowerCase(Locale.ROOT).split(",")) {
            if ("gzip".equals(token.trim())) return true;
        }
        return false;
    }

    static byte[] readAllBytes(InputStream in) throws IOException {
        ByteArrayOutputStream out = new ByteArrayOutputStream(16 * 1024);
        byte[] chunk = new byte[32 * 1024];
        int count;
        while ((count = in.read(chunk)) != -1) {
            if (count > 0) out.write(chunk, 0, count);
        }
        return out.toByteArray();
    }

    static byte[] readBounded(InputStream in, int maxBytes) throws IOException {
        if (maxBytes < 0) throw new IllegalArgumentException("Negative byte limit");
        ByteArrayOutputStream out = new ByteArrayOutputStream(Math.min(maxBytes, 16 * 1024));
        byte[] chunk = new byte[Math.min(32 * 1024, Math.max(1024, maxBytes))];
        int count;
        while ((count = in.read(chunk)) != -1) {
            if (count > maxBytes - out.size()) throw new SizeLimitExceededException();
            if (count > 0) out.write(chunk, 0, count);
        }
        return out.toByteArray();
    }

    static String sha256Hex(byte[] bytes) {
        return sha256Hex(bytes, 0, bytes.length);
    }

    static String sha256Hex(byte[] bytes, int offset, int length) {
        try {
            MessageDigest digest = MessageDigest.getInstance("SHA-256");
            digest.update(bytes, offset, length);
            return hex(digest.digest());
        } catch (NoSuchAlgorithmException error) {
            throw new IllegalStateException(error);
        }
    }

    static String sha256Hex(String text) {
        return sha256Hex(text.getBytes(StandardCharsets.UTF_8));
    }

    static String hex(byte[] digest) {
        char[] out = new char[digest.length * 2];
        for (int i = 0; i < digest.length; i++) {
            int value = digest[i] & 255;
            out[i * 2] = HEX[value >>> 4];
            out[i * 2 + 1] = HEX[value & 15];
        }
        return new String(out);
    }

    static void closeQuietly(InputStream in) {
        if (in == null) return;
        try { in.close(); } catch (IOException ignored) { }
    }

    static final class SizeLimitExceededException extends IOException {}
}

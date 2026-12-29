package com.hwfee.english;

import org.junit.Test;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.FilterInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.zip.GZIPOutputStream;

import static org.junit.Assert.*;

public class IoSupportTest {
    private static HttpURLConnection connectionWithEncoding(String encoding) throws Exception {
        return new HttpURLConnection(new URL("http://localhost/")) {
            @Override public void connect() {}
            @Override public void disconnect() {}
            @Override public boolean usingProxy() { return false; }
            @Override public String getContentEncoding() { return encoding; }
        };
    }

    private static byte[] gzip(byte[] bytes) throws IOException {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        try (GZIPOutputStream zip = new GZIPOutputStream(out)) {
            zip.write(bytes);
        }
        return out.toByteArray();
    }

    @Test public void decodesCaseInsensitiveGzipEncoding() throws Exception {
        byte[] body = "hello gzip".getBytes(StandardCharsets.UTF_8);
        HttpURLConnection connection = connectionWithEncoding("GZip");
        try (InputStream decoded = IoSupport.wrapDecoded(connection, new ByteArrayInputStream(gzip(body)))) {
            assertArrayEquals(body, IoSupport.readAllBytes(decoded));
        }
    }

    @Test public void badGzipHeaderClosesUnderlyingStream() throws Exception {
        final boolean[] closed = {false};
        InputStream tracking = new FilterInputStream(new ByteArrayInputStream(
                new byte[]{0, 0, 0, 0, 0, 0, 0, 0, 0, 0})) {
            @Override public void close() throws IOException {
                closed[0] = true;
                super.close();
            }
        };
        HttpURLConnection connection = connectionWithEncoding("gzip");
        assertThrows(IOException.class, () -> IoSupport.wrapDecoded(connection, tracking));
        assertTrue(closed[0]);
    }

    @Test public void failureDuringHeaderFillClosesUnderlyingStream() throws Exception {
        final boolean[] closed = {false};
        InputStream failingAfterHeader = new FilterInputStream(new ByteArrayInputStream(gzip(new byte[65536]))) {
            @Override public int read(byte[] b, int off, int len) throws IOException {
                throw new IOException("corrupt deflate stream");
            }
            @Override public void close() throws IOException {
                closed[0] = true;
                super.close();
            }
        };
        HttpURLConnection connection = connectionWithEncoding("gzip");
        assertThrows(IOException.class, () -> IoSupport.wrapDecoded(connection, failingAfterHeader));
        assertTrue(closed[0]);
    }

    @Test public void truncatedGzipBodyThrowsOnReadAndTryWithResourcesClosesStream() throws Exception {
        byte[] zipped = gzip(new byte[200_000]);
        byte[] truncated = new byte[zipped.length - 40];
        System.arraycopy(zipped, 0, truncated, 0, truncated.length);
        final boolean[] closed = {false};
        InputStream raw = new FilterInputStream(new ByteArrayInputStream(truncated)) {
            @Override public void close() throws IOException {
                closed[0] = true;
                super.close();
            }
        };
        try (InputStream decoded = IoSupport.wrapDecoded(connectionWithEncoding("gzip"), raw)) {
            assertThrows(IOException.class, () -> IoSupport.readAllBytes(decoded));
        }
        assertTrue(closed[0]);
    }

    @Test public void boundedReadThrowsOnLimitAndAllowsExactLimit() throws Exception {
        byte[] ten = new byte[10];
        assertArrayEquals(ten, IoSupport.readBounded(new ByteArrayInputStream(ten), 10));
        assertThrows(IoSupport.SizeLimitExceededException.class,
                () -> IoSupport.readBounded(new ByteArrayInputStream(ten), 9));
    }

    @Test public void sha256HexMatchesJdkDigestLowercase() throws Exception {
        byte[] input = "shanbay-cookie-abc".getBytes(StandardCharsets.UTF_8);
        byte[] digest = MessageDigest.getInstance("SHA-256").digest(input);
        StringBuilder expected = new StringBuilder();
        for (byte b : digest) expected.append(String.format(java.util.Locale.ROOT, "%02x", b & 255));
        assertEquals(expected.toString(), IoSupport.sha256Hex(input));
        assertEquals(expected.toString(), IoSupport.sha256Hex("shanbay-cookie-abc"));
        assertTrue(IoSupport.isGzip("br, GZIP"));
        assertFalse(IoSupport.isGzip("x-gzip"));
    }
}

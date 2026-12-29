package com.hwfee.english;

import android.content.Context;
import android.graphics.Bitmap;
import android.graphics.BitmapFactory;
import android.net.Uri;

import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.InputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.util.Arrays;

/** Bounded album-art loading, with a small disk cache for offline playback. */
public final class MediaArtwork {
    private static final int MAX_BYTES = 4 * 1024 * 1024;
    private static final int MAX_EDGE = 512;

    /** Decodes a local lesson cover URI only (no network); returns null on any invalid or oversized input. */
    public static Bitmap loadLocal(Context context, String source) {
        if (source == null || source.trim().isEmpty()) return null;
        Uri uri = Uri.parse(source);
        if (uri.getUserInfo() != null) return null;
        String scheme = uri.getScheme();
        String host = uri.getHost();
        if (scheme == null) {
            if (host != null && !host.isEmpty()) return null;
        } else if (!"https".equalsIgnoreCase(scheme) || !"localhost".equalsIgnoreCase(host)) {
            return null;
        }
        try {
            return loadLocalUri(context, uri);
        } catch (Exception ignored) {
            return null;
        }
    }

    static Bitmap load(Context context, String source) throws Exception {
        if (source == null || source.isEmpty()) return null;
        Uri uri = Uri.parse(source);
        if (!"https".equalsIgnoreCase(uri.getScheme()) || uri.getUserInfo() != null) return null;
        if ("localhost".equalsIgnoreCase(uri.getHost())) {
            return loadLocalUri(context, uri);
        }
        File cache = new File(context.getCacheDir(), "media-artwork");
        if (!cache.isDirectory()) cache.mkdirs();
        String hex = IoSupport.sha256Hex(source);
        File cached = new File(cache, hex + ".jpg");
        if (cached.isFile()) {
            try (InputStream in = new FileInputStream(cached)) {
                Bitmap image = decode(read(in));
                if (image != null) return image;
            }
        }
        HttpURLConnection connection = (HttpURLConnection) new URL(source).openConnection();
        connection.setConnectTimeout(8000);
        connection.setReadTimeout(8000);
        connection.setInstanceFollowRedirects(false);
        Bitmap image;
        try {
            if (connection.getResponseCode() != 200 || connection.getContentLength() > MAX_BYTES) return null;
            try (InputStream in = connection.getInputStream()) { image = decode(read(in)); }
        } finally { connection.disconnect(); }
        if (image != null) {
            try (FileOutputStream out = new FileOutputStream(cached)) {
                image.compress(Bitmap.CompressFormat.JPEG, 90, out);
            } catch (Exception ignored) { /* The session can use the decoded image without caching. */ }
            File[] entries = cache.listFiles();
            if (entries != null && entries.length > 32) {
                Arrays.sort(entries, (a, b) -> Long.compare(a.lastModified(), b.lastModified()));
                for (int i = 0; i < entries.length - 32; i++) entries[i].delete();
            }
        }
        return image;
    }

    private static Bitmap loadLocalUri(Context context, Uri uri) throws Exception {
        String path = uri.getPath();
        if (path == null || !path.startsWith("/lessons/")) return null;
        File file = LessonRequestSupport.resolveLessonFile(new File(context.getFilesDir(), "lessons"),
                path.substring("/lessons/".length()));
        if (file == null || !file.isFile() || file.length() > MAX_BYTES) return null;
        try (InputStream in = new FileInputStream(file)) { return decode(read(in)); }
    }

    private static byte[] read(InputStream in) throws Exception {
        try {
            return IoSupport.readBounded(in, MAX_BYTES);
        } catch (IoSupport.SizeLimitExceededException oversized) {
            return new byte[0];
        }
    }

    private static Bitmap decode(byte[] bytes) {
        BitmapFactory.Options options = new BitmapFactory.Options();
        options.inJustDecodeBounds = true;
        BitmapFactory.decodeByteArray(bytes, 0, bytes.length, options);
        if (options.outWidth <= 0 || options.outHeight <= 0) return null;
        options.inJustDecodeBounds = false;
        options.inSampleSize = 1;
        while (Math.max(options.outWidth, options.outHeight) / options.inSampleSize > MAX_EDGE) options.inSampleSize *= 2;
        return BitmapFactory.decodeByteArray(bytes, 0, bytes.length, options);
    }
}

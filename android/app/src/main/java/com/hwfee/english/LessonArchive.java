package com.hwfee.english;

import java.io.BufferedInputStream;
import java.io.File;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.util.zip.ZipEntry;
import java.util.zip.ZipInputStream;

/** Streaming extraction with a disk budget, including entries whose ZIP sizes are unknown. */
final class LessonArchive {
    static final long MAX_BYTES = 2L * 1024 * 1024 * 1024;
    static final long MAX_ENTRY_BYTES = 512L * 1024 * 1024;
    static final long RESERVED_BYTES = 32L * 1024 * 1024;
    private static final int MAX_ENTRIES = 20000;
    private static final int MAX_DEPTH = 32;
    private static final int RAW_BUFFER_BYTES = 64 * 1024;
    private static final int COPY_BUFFER_BYTES = 256 * 1024;

    private LessonArchive() {}

    static void extract(InputStream raw, File dest, long byteBudget) throws IOException {
        if (byteBudget <= 0) throw new IOException("存储空间不足，请清理后重试");
        try (ZipInputStream zip = new ZipInputStream(new BufferedInputStream(raw, RAW_BUFFER_BYTES))) {
            if (!dest.isDirectory() && !dest.mkdirs()) throw new IOException("无法创建导入目录");
            File baseDir = dest.getCanonicalFile();
            String prefix = baseDir.getPath() + File.separator;
            long limitBytes = Math.min(byteBudget, MAX_BYTES);
            byte[] buffer = new byte[COPY_BUFFER_BYTES];
            long total = 0;
            int count = 0;
            ZipEntry entry;
            while ((entry = zip.getNextEntry()) != null) {
                if (++count > MAX_ENTRIES) throw new IOException("压缩包内文件过多");
                String name = entry.getName();
                if (name.indexOf('\\') >= 0) name = name.replace('\\', '/');
                if (name.startsWith("/") || isAsciiDrivePath(name) || entryDepth(name) > MAX_DEPTH) {
                    throw new IOException("压缩包内路径无效或过深");
                }
                boolean isDir = entry.isDirectory();
                File out;
                if (hasDotSegment(name)) {
                    out = new File(baseDir, name).getCanonicalFile();
                    if (!out.getPath().startsWith(prefix) && !(isDir && out.equals(baseDir))) {
                        throw new IOException("压缩包内包含越界路径");
                    }
                } else {
                    // Fresh staging contains no symlinks we did not create, and non-".." relative
                    // paths cannot leave baseDir — skip a per-entry canonicalize syscall.
                    out = new File(baseDir, name);
                }
                boolean skip = isDir || name.startsWith("__MACOSX/") || name.endsWith(".DS_Store");
                if (isDir) {
                    if (!out.isDirectory() && !out.mkdirs()) throw new IOException("无法创建课程目录");
                }
                long allowedEntry = Math.min(MAX_ENTRY_BYTES, limitBytes - total);
                if (entry.getSize() > allowedEntry) {
                    throw new IOException("课程文件过大或存储空间不足");
                }
                if (skip) {
                    long entryBytes = 0;
                    int read;
                    while ((read = zip.read(buffer)) != -1) {
                        entryBytes += read;
                        total += read;
                        if (entryBytes > MAX_ENTRY_BYTES || total > limitBytes) {
                            throw new IOException("课程文件过大或存储空间不足");
                        }
                    }
                } else {
                    File parent = out.getParentFile();
                    if (parent != null && !parent.isDirectory() && !parent.mkdirs()) {
                        throw new IOException("无法创建课程目录");
                    }
                    long entryBytes = 0;
                    int read;
                    try (FileOutputStream os = new FileOutputStream(out)) {
                        while ((read = zip.read(buffer)) != -1) {
                            entryBytes += read;
                            total += read;
                            if (entryBytes > MAX_ENTRY_BYTES || total > limitBytes) {
                                throw new IOException("课程文件过大或存储空间不足");
                            }
                            os.write(buffer, 0, read);
                        }
                    }
                }
                zip.closeEntry();
            }
            if (count == 0) throw new IOException("压缩包为空或不是有效的 ZIP 文件");
        }
    }

    static boolean isAsciiDrivePath(String name) {
        if (name.length() < 2 || name.charAt(1) != ':') return false;
        char c = name.charAt(0);
        return (c >= 'A' && c <= 'Z') || (c >= 'a' && c <= 'z');
    }

    static int entryDepth(String name) {
        int slashes = 0;
        for (int i = 0; i < name.length(); i++) {
            if (name.charAt(i) == '/') slashes++;
        }
        return slashes + 1;
    }

    static boolean hasDotSegment(String name) {
        int n = name.length();
        int segStart = 0;
        for (int i = 0; i <= n; i++) {
            if (i == n || name.charAt(i) == '/') {
                int len = i - segStart;
                if (len == 0 || (len == 1 && name.charAt(segStart) == '.')
                        || (len == 2 && name.charAt(segStart) == '.' && name.charAt(segStart + 1) == '.')) {
                    return true;
                }
                segStart = i + 1;
            }
        }
        return false;
    }
}

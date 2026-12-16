package com.hwfee.english;

import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;

import java.io.File;
import java.io.FileInputStream;
import java.io.IOException;
import java.net.URI;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.Locale;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Pure helpers for the in-app update flow: version ordering, GitHub Release parsing,
 * release-asset URL allowlisting, and SHA-256 verification of the downloaded APK.
 */
final class AppUpdateSupport {
    static final String RELEASES_API =
            "https://api.github.com/repos/HwFee/HwFee-English/releases/latest";
    static final String MIRROR_RELEASES_API =
            "https://dav.hwfee.me:8443/hwfee-english/latest.json";
    static final String MIRROR_HOST = "dav.hwfee.me";
    static final int MIRROR_PORT = 8443;
    static final String MIRROR_DOWNLOAD_PREFIX = "/hwfee-english/releases/";
    static final String DOWNLOAD_PREFIX =
            "https://github.com/HwFee/HwFee-English/releases/download/";
    static final int MAX_NOTES_CHARS = 4000;
    static final long MAX_APK_BYTES = 256L * 1024 * 1024;
    private static final String GITHUB_ASSET_SUFFIX = ".githubusercontent.com";
    private static final Pattern VERSION =
            Pattern.compile("^[vV]?(\\d+(?:\\.\\d+)*)(?:[-+][0-9A-Za-z.+-]*)?$");
    private static final char[] HEX = "0123456789abcdef".toCharArray();

    interface UrlPolicy {
        boolean allowDownload(String url);
        boolean allowRedirect(String url);
    }

    static final UrlPolicy GITHUB_POLICY = new UrlPolicy() {
        @Override public boolean allowDownload(String url) { return isAllowedDownloadUrl(url); }
        @Override public boolean allowRedirect(String url) { return isAllowedAssetHost(url); }
    };

    private AppUpdateSupport() {}

    /** Numeric comparison of dotted version names; invalid candidates never look newer. */
    static boolean isNewer(String candidate, String current) {
        int[] left = parseVersion(candidate);
        int[] right = parseVersion(current);
        if (left == null || right == null) return false;
        int length = Math.max(left.length, right.length);
        for (int i = 0; i < length; i++) {
            int a = i < left.length ? left[i] : 0;
            int b = i < right.length ? right[i] : 0;
            if (a != b) return a > b;
        }
        return false;
    }

    static int[] parseVersion(String value) {
        if (value == null) return null;
        Matcher matcher = VERSION.matcher(value.trim());
        if (!matcher.matches()) return null;
        String[] parts = matcher.group(1).split("\\.");
        int[] numbers = new int[parts.length];
        try {
            for (int i = 0; i < parts.length; i++) numbers[i] = Integer.parseInt(parts[i]);
        } catch (NumberFormatException error) {
            return null;
        }
        return numbers;
    }

    /** Tag without the conventional leading "v", e.g. v1.0.14 becomes 1.0.14. */
    static String displayVersion(String tag) {
        if (tag == null) return "";
        String text = tag.trim();
        if (text.length() > 1 && (text.charAt(0) == 'v' || text.charAt(0) == 'V')
                && Character.isDigit(text.charAt(1))) {
            return text.substring(1);
        }
        return text;
    }

    static final class Release {
        String tag = "";
        String version = "";
        String notes = "";
        String htmlUrl = "";
        String apkName = "";
        String apkUrl = "";
        String sha256 = "";
        String publishedAt = "";
        long apkSize = 0;
        boolean draft = false;
        boolean prerelease = false;
        boolean newer = false;
        boolean hasApk = false;
        boolean hasUpdate = false;
    }

    static Release parseRelease(String json, String currentVersion) throws JSONException {
        return parseRelease(json, currentVersion, GITHUB_POLICY);
    }

    /**
     * Parses a GitHub release. An asset the app may download is required before an update
     * is offered, and its URL is checked against the supplied download URL policy.
     */
    static Release parseRelease(String json, String currentVersion, UrlPolicy policy) throws JSONException {
        JSONObject object = new JSONObject(json);
        Release release = new Release();
        release.tag = optText(object, "tag_name").trim();
        release.version = displayVersion(release.tag);
        release.draft = object.optBoolean("draft", false);
        release.prerelease = object.optBoolean("prerelease", false);
        release.notes = truncate(optText(object, "body").replace("\r\n", "\n"), MAX_NOTES_CHARS);
        release.htmlUrl = optText(object, "html_url");
        release.publishedAt = optText(object, "published_at");

        JSONArray assets = object.optJSONArray("assets");
        if (assets != null) {
            JSONObject chosen = null;
            int bestRank = -1;
            for (int i = 0; i < assets.length(); i++) {
                JSONObject asset = assets.optJSONObject(i);
                if (asset == null) continue;
                String name = optText(asset, "name");
                String lower = name.toLowerCase(Locale.US);
                if (!lower.endsWith(".apk") || lower.contains("androidtest") || lower.contains("unsigned")) {
                    continue;
                }
                String url = optText(asset, "browser_download_url");
                if (!policy.allowDownload(url)) continue;
                boolean isDebug = lower.contains("debug");
                boolean isRelease = lower.contains("release");
                int rank = (!isDebug && isRelease) ? 3 : (!isDebug ? 2 : (isRelease ? 1 : 0));
                if (rank > bestRank) {
                    bestRank = rank;
                    chosen = asset;
                    if (rank == 3) break;
                }
            }
            if (chosen != null) {
                release.hasApk = true;
                release.apkName = optText(chosen, "name");
                release.apkUrl = optText(chosen, "browser_download_url");
                release.apkSize = Math.max(0, chosen.optLong("size", 0));
                release.sha256 = normalizeDigest(optText(chosen, "digest"));
            }
        }

        release.newer = isNewer(release.version, currentVersion);
        release.hasUpdate = !release.draft && !release.prerelease && release.newer && release.hasApk;
        return release;
    }

    /** Android's org.json.JSONObject#optString returns literal "null" for JSON null values. */
    private static String optText(JSONObject object, String key) {
        if (object == null || object.isNull(key)) return "";
        return object.optString(key, "");
    }

    private static String truncate(String value, int limit) {
        if (value == null) return "";
        String text = value.trim();
        return text.length() <= limit ? text : text.substring(0, limit) + "…";
    }

    static boolean isAllowedDownloadUrl(String url) {
        if (url == null || url.isEmpty()) return false;
        try {
            URI uri = new URI(url);
            String path = uri.getPath();
            if (path == null || !path.toLowerCase(Locale.US).endsWith(".apk")) {
                return false;
            }
            if (path.contains("/../") || path.endsWith("/..") || path.contains("/./") || path.contains("\\")) {
                return false;
            }
            if (!"https".equalsIgnoreCase(uri.getScheme()) || uri.getUserInfo() != null) {
                return false;
            }
            String host = uri.getHost() == null ? "" : uri.getHost();
            int port = uri.getPort();
            boolean isGithub = "github.com".equalsIgnoreCase(host)
                    && (port == -1 || port == 443)
                    && path.startsWith("/HwFee/HwFee-English/releases/download/");
            boolean isMirror = MIRROR_HOST.equalsIgnoreCase(host)
                    && port == MIRROR_PORT
                    && path.startsWith(MIRROR_DOWNLOAD_PREFIX);
            return isGithub || isMirror;
        } catch (Exception error) {
            return false;
        }
    }

    /** Hosts the app may redirect or download an approved release APK from. */
    static boolean isAllowedAssetHost(String url) {
        if (url == null || url.isEmpty()) return false;
        try {
            URI uri = new URI(url);
            if (!"https".equalsIgnoreCase(uri.getScheme()) || uri.getUserInfo() != null) {
                return false;
            }
            String host = uri.getHost() == null ? "" : uri.getHost().toLowerCase(Locale.US);
            int port = uri.getPort();
            boolean validSubdomain = host.length() > GITHUB_ASSET_SUFFIX.length()
                    && host.endsWith(GITHUB_ASSET_SUFFIX)
                    && host.charAt(host.length() - GITHUB_ASSET_SUFFIX.length() - 1) != '.';
            boolean isGithub = (host.equals("github.com") || validSubdomain)
                    && (port == -1 || port == 443);
            boolean isMirror = MIRROR_HOST.equalsIgnoreCase(host) && port == MIRROR_PORT;
            return isGithub || isMirror;
        } catch (Exception error) {
            return false;
        }
    }

    static String normalizeDigest(String value) {
        if (value == null) return "";
        String text = value.trim().toLowerCase(Locale.US);
        if (text.startsWith("sha256:")) text = text.substring(7).trim();
        if (text.length() != 64) return "";
        for (int i = 0; i < text.length(); i++) {
            char c = text.charAt(i);
            if (!((c >= '0' && c <= '9') || (c >= 'a' && c <= 'f'))) return "";
        }
        return text;
    }

    static String sha256Hex(File file) throws IOException {
        try {
            MessageDigest digest = MessageDigest.getInstance("SHA-256");
            try (FileInputStream in = new FileInputStream(file)) {
                byte[] buffer = new byte[64 * 1024];
                int read;
                while ((read = in.read(buffer)) != -1) digest.update(buffer, 0, read);
            }
            byte[] bytes = digest.digest();
            char[] out = new char[bytes.length * 2];
            for (int i = 0; i < bytes.length; i++) {
                int value = bytes[i] & 0xFF;
                out[i * 2] = HEX[value >>> 4];
                out[i * 2 + 1] = HEX[value & 0x0F];
            }
            return new String(out);
        } catch (NoSuchAlgorithmException missing) {
            throw new IOException("SHA-256 unavailable");
        }
    }

    /** File-name-safe version fragment for the cached APK. */
    static String safeVersionSlug(String version) {
        if (version == null) return "update";
        StringBuilder out = new StringBuilder();
        for (int i = 0; i < version.length() && out.length() < 32; i++) {
            char c = version.charAt(i);
            boolean safe = (c >= '0' && c <= '9') || (c >= 'a' && c <= 'z')
                    || (c >= 'A' && c <= 'Z') || c == '.' || c == '-' || c == '_';
            out.append(safe ? c : '_');
        }
        return out.length() == 0 ? "update" : out.toString();
    }
}

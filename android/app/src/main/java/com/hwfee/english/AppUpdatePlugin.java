package com.hwfee.english;

import android.app.Activity;
import android.content.ActivityNotFoundException;
import android.content.ClipData;
import android.content.Intent;
import android.content.pm.PackageInfo;
import android.net.Uri;
import android.os.Build;
import android.os.SystemClock;
import android.provider.Settings;

import androidx.core.content.FileProvider;

import com.getcapacitor.JSObject;
import com.getcapacitor.Plugin;
import com.getcapacitor.PluginCall;
import com.getcapacitor.PluginMethod;
import com.getcapacitor.annotation.CapacitorPlugin;

import java.io.File;
import java.io.IOException;
import java.net.HttpURLConnection;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;

/**
 * In-app application updates: queries the US VPS release mirror with GitHub Releases
 * fallback, downloads the APK with progress and integrity checks, then hands it to the
 * system installer. No secrets or user data leave the device.
 */
@CapacitorPlugin(name = "AppUpdate")
public class AppUpdatePlugin extends Plugin {
    private static final ExecutorService REQUESTS = Executors.newFixedThreadPool(2, daemon("hwfee-update-check"));
    private static final ExecutorService DOWNLOADS = Executors.newSingleThreadExecutor(daemon("hwfee-update-download"));
    private static final ExecutorService INSTALLS = Executors.newSingleThreadExecutor(daemon("hwfee-update-install"));

    private final AppUpdateClient client = new AppUpdateClient();
    private volatile AppUpdateSupport.Release checkedRelease;
    private volatile AppUpdateSupport.Release downloadedRelease;
    private volatile File downloadedFile;
    private final AtomicBoolean downloading = new AtomicBoolean(false);
    private final AtomicBoolean cancelDownload = new AtomicBoolean(false);
    private final AtomicReference<HttpURLConnection> activeConnection = new AtomicReference<>();

    private static java.util.concurrent.ThreadFactory daemon(String name) {
        return runnable -> {
            Thread thread = new Thread(runnable, name);
            thread.setDaemon(true);
            return thread;
        };
    }

    /** Current installed version, for display next to the available update. */
    @PluginMethod
    public void getInfo(PluginCall call) {
        try {
            PackageInfo info = getContext().getPackageManager()
                    .getPackageInfo(getContext().getPackageName(), 0);
            JSObject out = new JSObject();
            out.put("versionName", info.versionName == null ? "" : info.versionName);
            out.put("versionCode", Build.VERSION.SDK_INT >= 28
                    ? (int) info.getLongVersionCode() : info.versionCode);
            call.resolve(out);
        } catch (Exception error) {
            call.reject("读取应用版本失败", "INFO_FAILED");
        }
    }

    /** Queries the update mirror (and GitHub Releases fallback); 404 means no release yet. */
    @PluginMethod
    public void check(PluginCall call) {
        REQUESTS.execute(() -> {
            String current = currentVersionName();
            try {
                AppUpdateClient.CheckResult result = client.check(current);
                if (result.noRelease) {
                    checkedRelease = null;
                    if (!downloading.get()) {
                        downloadedFile = null;
                        downloadedRelease = null;
                        AppUpdateClient.pruneUpdatesDir(updatesDir(), null);
                    }
                    JSObject out = baseInfo(current);
                    out.put("noRelease", true);
                    out.put("hasUpdate", false);
                    call.resolve(out);
                    return;
                }

                AppUpdateSupport.Release release = result.release;
                checkedRelease = release;
                if (!downloading.get()) {
                    if (!release.hasUpdate) {
                        downloadedFile = null;
                        downloadedRelease = null;
                        AppUpdateClient.pruneUpdatesDir(updatesDir(), null);
                    } else if (downloadedRelease != null && !sameRelease(downloadedRelease, release)) {
                        downloadedFile = null;
                        downloadedRelease = null;
                    }
                }
                JSObject out = baseInfo(current);
                out.put("noRelease", false);
                out.put("latestVersion", release.version);
                out.put("latestTag", release.tag);
                out.put("hasUpdate", release.hasUpdate);
                out.put("missingAsset", release.newer && !release.hasApk);
                out.put("apkName", release.apkName);
                out.put("apkSize", release.apkSize);
                out.put("sha256", release.sha256);
                out.put("notes", release.notes);
                out.put("htmlUrl", release.htmlUrl);
                out.put("publishedAt", release.publishedAt);
                call.resolve(out);
            } catch (AppUpdateClient.Failure failure) {
                call.reject(failure.getMessage(), failure.code);
            } catch (Exception error) {
                call.reject("无法连接更新服务，请检查网络后重试", "NETWORK_ERROR");
            }
        });
    }

    /**
     * Downloads the release APK of the last successful check. Finished, verified files are
     * reused, and the temporary part file never survives a failure or cancellation.
     */
    @PluginMethod
    public void download(PluginCall call) {
        AppUpdateSupport.Release release = checkedRelease;
        if (release == null || !release.hasUpdate || release.apkUrl.isEmpty()) {
            call.reject("请先检查更新", "NO_UPDATE");
            return;
        }
        if (!downloading.compareAndSet(false, true)) {
            call.reject("已有更新包正在下载", "BUSY");
            return;
        }
        cancelDownload.set(false);
        DOWNLOADS.execute(() -> {
            try {
                AppUpdateClient.DownloadResult result = client.download(
                        release, updatesDir(), cancelDownload, activeConnection,
                        this::notifyProgress, SystemClock::elapsedRealtime);
                downloadedFile = result.file;
                downloadedRelease = release;
                call.resolve(downloadResult(result.file, result.cached));
            } catch (AppUpdateClient.Cancelled cancelled) {
                call.reject("已取消下载", "CANCELLED");
            } catch (AppUpdateClient.Failure failure) {
                call.reject(failure.getMessage(), failure.code);
            } catch (Exception error) {
                if (cancelDownload.get()) {
                    call.reject("已取消下载", "CANCELLED");
                } else {
                    call.reject("下载更新包失败，请检查网络后重试", "NETWORK_ERROR");
                }
            } finally {
                downloading.set(false);
            }
        });
    }

    @PluginMethod
    public void cancelDownload(PluginCall call) {
        cancelDownload.set(true);
        disconnectActiveConnection();
        call.resolve();
    }

    @Override
    protected void handleOnDestroy() {
        cancelDownload.set(true);
        disconnectActiveConnection();
    }

    /**
     * Hands the verified APK to the system installer via FileProvider. On Android 8+ the
     * first attempt instead opens the "install unknown apps" page for this app.
     */
    @PluginMethod
    public void install(PluginCall call) {
        File file = downloadedFile;
        AppUpdateSupport.Release release = downloadedRelease;
        if (file == null || !file.isFile() || release == null) {
            call.reject("请先下载更新包", "NOT_DOWNLOADED");
            return;
        }
        INSTALLS.execute(() -> {
            if (file.length() <= 0 || (release.apkSize > 0 && file.length() != release.apkSize)) {
                file.delete();
                downloadedFile = null;
                downloadedRelease = null;
                call.reject("更新包不完整，请重新下载", "NOT_DOWNLOADED");
                return;
            }
            if (!release.sha256.isEmpty()) {
                try {
                    if (!release.sha256.equalsIgnoreCase(AppUpdateSupport.sha256Hex(file))) {
                        file.delete();
                        downloadedFile = null;
                        downloadedRelease = null;
                        call.reject("更新包校验失败，请重新下载", "DIGEST_MISMATCH");
                        return;
                    }
                } catch (IOException error) {
                    downloadedFile = null;
                    downloadedRelease = null;
                    call.reject("更新包校验失败，请重新下载", "NOT_DOWNLOADED");
                    return;
                }
            }
            Activity activity = getActivity();
            if (activity == null || activity.isFinishing() || activity.isDestroyed()) {
                call.reject("暂时无法打开安装器，请稍后重试", "NO_ACTIVITY");
                return;
            }
            activity.runOnUiThread(() -> {
                if (activity.isFinishing() || activity.isDestroyed()) {
                    call.reject("暂时无法打开安装器，请稍后重试", "NO_ACTIVITY");
                    return;
                }
                try {
                    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O
                            && !activity.getPackageManager().canRequestPackageInstalls()) {
                        Intent settings = new Intent(Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES,
                                Uri.parse("package:" + getContext().getPackageName()));
                        try {
                            activity.startActivity(settings);
                        } catch (ActivityNotFoundException missingScoped) {
                            try {
                                activity.startActivity(new Intent(Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES));
                            } catch (ActivityNotFoundException missingAny) {
                                call.reject("请在系统设置中手动允许本应用安装未知应用", "NO_SETTINGS");
                                return;
                            }
                        }
                        JSObject out = new JSObject();
                        out.put("needsPermission", true);
                        out.put("started", false);
                        call.resolve(out);
                        return;
                    }
                    Uri uri = Build.VERSION.SDK_INT >= Build.VERSION_CODES.N
                            ? FileProvider.getUriForFile(getContext(),
                                    getContext().getPackageName() + ".fileprovider", file)
                            : Uri.fromFile(file);
                    Intent installer = new Intent(Intent.ACTION_VIEW);
                    installer.setDataAndType(uri, "application/vnd.android.package-archive");
                    installer.addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION);
                    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.N) {
                        installer.setClipData(ClipData.newRawUri("apk", uri));
                    }
                    activity.startActivity(installer);
                    JSObject out = new JSObject();
                    out.put("needsPermission", false);
                    out.put("started", true);
                    call.resolve(out);
                } catch (ActivityNotFoundException missing) {
                    call.reject("没有可用的系统安装器", "NO_INSTALLER");
                } catch (Exception error) {
                    call.reject("无法打开系统安装器，请重试", "INSTALL_FAILED");
                }
            });
        });
    }

    private File updatesDir() {
        return new File(getContext().getCacheDir(), "updates");
    }

    private void disconnectActiveConnection() {
        HttpURLConnection conn = activeConnection.getAndSet(null);
        if (conn != null) {
            REQUESTS.execute(() -> {
                try { conn.disconnect(); } catch (RuntimeException ignored) { /* best-effort abort */ }
            });
        }
    }

    private static boolean sameRelease(AppUpdateSupport.Release a, AppUpdateSupport.Release b) {
        return a != null && b != null
                && a.version.equals(b.version)
                && a.apkUrl.equals(b.apkUrl)
                && a.apkSize == b.apkSize
                && a.sha256.equals(b.sha256);
    }

    private JSObject baseInfo(String current) {
        JSObject out = new JSObject();
        out.put("currentVersion", current);
        return out;
    }

    private JSObject downloadResult(File file, boolean cached) {
        JSObject out = new JSObject();
        out.put("downloaded", true);
        out.put("cached", cached);
        out.put("size", file.length());
        return out;
    }

    private void notifyProgress(long loaded, long total, boolean done) {
        JSObject progress = new JSObject();
        progress.put("loaded", loaded);
        progress.put("total", total);
        progress.put("done", done);
        notifyListeners("downloadProgress", progress);
    }

    private String currentVersionName() {
        try {
            PackageInfo info = getContext().getPackageManager()
                    .getPackageInfo(getContext().getPackageName(), 0);
            return info.versionName == null ? "" : info.versionName;
        } catch (Exception error) {
            return "";
        }
    }
}

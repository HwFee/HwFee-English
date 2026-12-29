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
    private static final ExecutorService REQUESTS = Executors.newFixedThreadPool(2, NetSupport.daemonThreadFactory("hwfee-update-check"));
    private static final ExecutorService DOWNLOADS = Executors.newSingleThreadExecutor(NetSupport.daemonThreadFactory("hwfee-update-download"));
    private static final ExecutorService INSTALLS = Executors.newSingleThreadExecutor(NetSupport.daemonThreadFactory("hwfee-update-install"));

    private final AppUpdateClient client = new AppUpdateClient();
    private volatile AppUpdateSupport.Release checkedRelease;
    private volatile AppUpdateSupport.Release downloadedRelease;
    private volatile File downloadedFile;
    private final AtomicBoolean downloading = new AtomicBoolean(false);
    private final AtomicBoolean cancelDownload = new AtomicBoolean(false);
    private final AtomicReference<HttpURLConnection> activeConnection = new AtomicReference<>();

    /** Current installed version, for display next to the available update. */
    @PluginMethod
    public void getInfo(PluginCall call) {
        try {
            PackageInfo info = packageInfo();
            JSObject out = new JSObject();
            out.put("versionName", info.versionName == null ? "" : info.versionName);
            out.put("versionCode", versionCodeOf(info));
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
                    if (!downloading.get()) resetDownloaded(true);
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
                        resetDownloaded(true);
                    } else if (downloadedRelease != null && !sameRelease(downloadedRelease, release)) {
                        resetDownloaded(false);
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
        try {
            AppUpdateClient.requireDownloadable(release);
        } catch (AppUpdateClient.Failure failure) {
            call.reject(failure.getMessage(), failure.code);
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
                rejectCorruptDownload(file, "更新包不完整，请重新下载", "NOT_DOWNLOADED", call);
                return;
            }
            try {
                if (!AppUpdateClient.matchesSha256(file, release.sha256)) {
                    rejectCorruptDownload(file, "更新包校验失败，请重新下载", "DIGEST_MISMATCH", call);
                    return;
                }
            } catch (IOException error) {
                rejectCorruptDownload(file, "更新包校验失败，请重新下载", "NOT_DOWNLOADED", call);
                return;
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
                        call.resolve(installResult(true, false));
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
                    call.resolve(installResult(false, true));
                } catch (ActivityNotFoundException missing) {
                    call.reject("没有可用的系统安装器", "NO_INSTALLER");
                } catch (Exception error) {
                    call.reject("无法打开系统安装器，请重试", "INSTALL_FAILED");
                }
            });
        });
    }

    private void rejectCorruptDownload(File file, String message, String code, PluginCall call) {
        file.delete();
        resetDownloaded(false);
        call.reject(message, code);
    }

    private void resetDownloaded(boolean prune) {
        downloadedFile = null;
        downloadedRelease = null;
        if (prune) AppUpdateClient.pruneUpdatesDir(updatesDir(), null);
    }

    private PackageInfo packageInfo() throws Exception {
        return getContext().getPackageManager().getPackageInfo(getContext().getPackageName(), 0);
    }

    private static int versionCodeOf(PackageInfo info) {
        return Build.VERSION.SDK_INT >= 28 ? (int) info.getLongVersionCode() : info.versionCode;
    }

    private File updatesDir() {
        return new File(getContext().getCacheDir(), "updates");
    }

    private void disconnectActiveConnection() {
        HttpURLConnection conn = activeConnection.getAndSet(null);
        if (conn != null) REQUESTS.execute(() -> NetSupport.disconnect(conn));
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

    private static JSObject installResult(boolean needsPermission, boolean started) {
        JSObject out = new JSObject();
        out.put("needsPermission", needsPermission);
        out.put("started", started);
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
            PackageInfo info = packageInfo();
            return info.versionName == null ? "" : info.versionName;
        } catch (Exception error) {
            return "";
        }
    }
}

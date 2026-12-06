package com.hwfee.english;

import android.app.Activity;
import android.content.Intent;
import android.net.Uri;

import androidx.activity.result.ActivityResult;
import androidx.appcompat.app.AlertDialog;

import com.getcapacitor.JSArray;
import com.getcapacitor.JSObject;
import com.getcapacitor.Plugin;
import com.getcapacitor.PluginCall;
import com.getcapacitor.PluginMethod;
import com.getcapacitor.annotation.ActivityCallback;
import com.getcapacitor.annotation.CapacitorPlugin;

import java.io.File;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.Set;

/** Import / list / remove lessons. Import runs off the main thread: a full library zip is 300 MB. */
@CapacitorPlugin(name = "Lessons", requestCodes = {LessonsPlugin.RC_ZIP})
public class LessonsPlugin extends Plugin {
    private static final java.util.concurrent.ExecutorService FILES = java.util.concurrent.Executors.newSingleThreadExecutor();

    static final int RC_ZIP = 7801;
    private HandoutPdfExporter pdfExporter;
    private final Set<AlertDialog> importDialogs = new HashSet<>();

    @PluginMethod
    public void saveHandoutPdf(PluginCall call) {
        String html = call.getString("html", "");
        String baseUrl = call.getString("baseUrl", "");
        Uri url = Uri.parse(baseUrl);
        if (html.isEmpty() || html.length() > 4 * 1024 * 1024
                || !LessonWebViewClient.isAppOrigin(url) || url.getPath() == null
                || !url.getPath().startsWith("/lessons/") || !url.getPath().endsWith("/handout.html")) {
            call.reject("讲义内容无效");
            return;
        }
        String title = call.getString("title", "精听讲义").replaceAll("[\\\\/:*?\"<>|]", "-");
        getActivity().runOnUiThread(() -> {
            if (pdfExporter != null) { call.reject("请先完成当前 PDF 的保存"); return; }
            pdfExporter = new HandoutPdfExporter(getActivity(), getBridge(), () -> pdfExporter = null);
            pdfExporter.open(html, baseUrl, title, call);
        });
    }

    @Override
    protected void handleOnDestroy() {
        getActivity().runOnUiThread(() -> {
            for (AlertDialog dialog : new ArrayList<>(importDialogs)) dialog.cancel();
        });
        if (pdfExporter != null) getActivity().runOnUiThread(() -> {
            if (pdfExporter != null) pdfExporter.close();
        });
    }

    @PluginMethod
    public void importZip(PluginCall call) {
        Intent intent = new Intent(Intent.ACTION_OPEN_DOCUMENT);
        intent.addCategory(Intent.CATEGORY_OPENABLE);
        intent.setType("*/*");
        intent.putExtra(Intent.EXTRA_MIME_TYPES, new String[]{"application/zip", "application/octet-stream"});
        startActivityForResult(call, intent, "zipPicked");
    }

    @ActivityCallback
    private void zipPicked(PluginCall call, ActivityResult result) {
        if (call == null) return;
        Intent data = result.getData();
        if (result.getResultCode() != Activity.RESULT_OK || data == null || data.getData() == null) {
            call.reject("已取消");
            return;
        }
        selectImportMode(call, data.getData());
    }

    /** A zip handed over by another app (share sheet or file open). */
    @PluginMethod
    public void consumeShared(PluginCall call) {
        Uri uri = MainActivity.takePendingShare();
        if (uri == null) {
            JSObject empty = new JSObject();
            empty.put("imported", new JSArray());
            empty.put("skipped", new JSArray());
            empty.put("failed", new JSArray());
            call.resolve(empty);
            return;
        }
        selectImportMode(call, uri);
    }

    private void selectImportMode(PluginCall call, Uri uri) {
        getActivity().runOnUiThread(() -> {
            if (getActivity().isFinishing() || getActivity().isDestroyed()) {
                call.reject("已取消导入");
                return;
            }
            AlertDialog dialog = new AlertDialog.Builder(getActivity())
                    .setTitle("导入方式")
                    .setItems(new String[]{"新增导入 · 跳过已有课程", "覆盖导入 · 替换已有课程"},
                            (choice, which) -> runImport(call, uri,
                                    which == 0 ? LessonStore.ImportMode.ADD : LessonStore.ImportMode.REPLACE))
                    .setNegativeButton("取消", (choice, which) -> call.reject("已取消导入"))
                    .setOnCancelListener(choice -> call.reject("已取消导入"))
                    .create();
            importDialogs.add(dialog);
            dialog.setOnDismissListener(choice -> importDialogs.remove(dialog));
            dialog.show();
        });
    }

    /**
     * Debug builds only: import a zip from a path instead of through the system picker, so the
     * extraction pipeline can be exercised from a test harness.
     */
    @PluginMethod
    public void importPath(PluginCall call) {
        boolean debuggable = (getContext().getApplicationInfo().flags
                & android.content.pm.ApplicationInfo.FLAG_DEBUGGABLE) != 0;
        if (!debuggable) {
            call.reject("仅调试版可用");
            return;
        }
        String path = call.getString("path");
        if (path == null || path.isEmpty()) {
            call.reject("缺少 path");
            return;
        }
        String mode = call.getString("mode", "replace");
        if (!mode.equals("add") && !mode.equals("replace")) {
            call.reject("导入方式无效");
            return;
        }
        runImport(call, Uri.fromFile(new File(path)),
                mode.equals("add") ? LessonStore.ImportMode.ADD : LessonStore.ImportMode.REPLACE);
    }

    private void runImport(PluginCall call, Uri uri, LessonStore.ImportMode mode) {
        FILES.execute(() -> {
            try {
                LessonStore.Report report = LessonStore.get(getContext()).importZip(uri, getContext(), mode);
                JSArray imported = new JSArray();
                for (String id : report.imported) imported.put(id);
                JSArray failed = new JSArray();
                for (String reason : report.failed) failed.put(reason);
                JSArray skipped = new JSArray();
                for (String id : report.skipped) skipped.put(id);
                JSObject out = new JSObject();
                out.put("imported", imported);
                out.put("failed", failed);
                out.put("skipped", skipped);
                call.resolve(out);
            } catch (Exception error) {
                call.reject("导入失败：" + error.getMessage());
            }
        });
    }

    /** Library payload as JSON text, which keeps the web side free of bridge-shaped objects. */
    @PluginMethod
    public void list(PluginCall call) {
        FILES.execute(() -> {
            try {
                JSObject out = new JSObject();
                out.put("data", LessonStore.get(getContext()).libraryData().toString());
                call.resolve(out);
            } catch (Exception error) { call.reject("读取课程失败，请重试"); }
        });
    }

    @PluginMethod
    public void remove(PluginCall call) {
        String id = call.getString("id");
        FILES.execute(() -> {
            try {
                boolean ok = LessonStore.get(getContext()).remove(id);
                JSObject out = new JSObject();
                out.put("removed", ok);
                call.resolve(out);
            } catch (Exception error) { call.reject("移除课程失败，请重试"); }
        });
    }
}

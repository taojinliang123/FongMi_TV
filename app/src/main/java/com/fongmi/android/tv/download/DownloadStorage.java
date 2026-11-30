package com.fongmi.android.tv.download;

import android.content.Context;
import android.net.Uri;
import android.os.Environment;

import androidx.documentfile.provider.DocumentFile;

import com.fongmi.android.tv.App;
import com.fongmi.android.tv.setting.DownloadSetting;
import com.github.catvod.utils.Path;

import java.io.File;
import java.io.FileInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;

// 下载文件落盘：下载过程始终在内部工作目录进行，完成后搬运到用户选定目录
// （未选时用应用专属外部目录，免授权；选了则走 SAF 树目录）
public final class DownloadStorage {

    private DownloadStorage() {
    }

    public static File workRoot() {
        File dir = new File(Path.cache(), "vod_download");
        if (!dir.exists()) dir.mkdirs();
        return dir;
    }

    public static File workDir(String taskId) {
        File dir = new File(workRoot(), taskId);
        if (!dir.exists()) dir.mkdirs();
        return dir;
    }

    public static void deleteWorkDir(String taskId) {
        deleteRecursive(new File(workRoot(), taskId));
    }

    public static File defaultDir() {
        File base = App.get().getExternalFilesDir(Environment.DIRECTORY_MOVIES);
        File dir = base == null ? new File(Path.files(), "download") : new File(base, "FongMi");
        if (!dir.exists()) dir.mkdirs();
        return dir;
    }

    public static String displayDir() {
        if (!DownloadSetting.hasCustomDir()) return defaultDir().getAbsolutePath();
        try {
            DocumentFile tree = DocumentFile.fromTreeUri(App.get(), Uri.parse(DownloadSetting.getDirUri()));
            String name = tree == null ? null : tree.getName();
            return name == null || name.isEmpty() ? DownloadSetting.getDirUri() : name;
        } catch (Exception e) {
            return DownloadSetting.getDirUri();
        }
    }

    // 把工作目录里的成品文件搬到目标目录，返回可播放的结果定位（文件路径或 content:// URI）
    public static String commit(File local, String fileName) throws IOException {
        if (!DownloadSetting.hasCustomDir()) {
            File target = unique(new File(defaultDir(), fileName));
            if (!local.renameTo(target)) {
                copy(new FileInputStream(local), new java.io.FileOutputStream(target));
                local.delete();
            }
            return target.getAbsolutePath();
        }
        Context context = App.get();
        DocumentFile tree = DocumentFile.fromTreeUri(context, Uri.parse(DownloadSetting.getDirUri()));
        if (tree == null || !tree.canWrite()) throw new IOException("download dir not writable");
        DocumentFile existing = tree.findFile(fileName);
        if (existing != null) existing.delete();
        DocumentFile file = tree.createFile(mimeOf(fileName), fileName);
        if (file == null) throw new IOException("create file failed");
        OutputStream out = context.getContentResolver().openOutputStream(file.getUri());
        if (out == null) throw new IOException("open output failed");
        copy(new FileInputStream(local), out);
        local.delete();
        return file.getUri().toString();
    }

    public static boolean resultExists(String resultUri) {
        if (resultUri == null || resultUri.isEmpty()) return false;
        if (resultUri.startsWith("content://")) {
            try {
                DocumentFile file = DocumentFile.fromSingleUri(App.get(), Uri.parse(resultUri));
                return file != null && file.exists();
            } catch (Exception e) {
                return false;
            }
        }
        return new File(resultUri).exists();
    }

    public static void deleteResult(String resultUri) {
        if (resultUri == null || resultUri.isEmpty()) return;
        if (resultUri.startsWith("content://")) {
            try {
                DocumentFile file = DocumentFile.fromSingleUri(App.get(), Uri.parse(resultUri));
                if (file != null) file.delete();
            } catch (Exception ignored) {
            }
        } else {
            new File(resultUri).delete();
        }
    }

    private static File unique(File target) {
        if (!target.exists()) return target;
        String name = target.getName();
        int dot = name.lastIndexOf('.');
        String base = dot > 0 ? name.substring(0, dot) : name;
        String ext = dot > 0 ? name.substring(dot) : "";
        for (int i = 1; i < 100; i++) {
            File candidate = new File(target.getParentFile(), base + "(" + i + ")" + ext);
            if (!candidate.exists()) return candidate;
        }
        return target;
    }

    private static String mimeOf(String fileName) {
        String lower = fileName.toLowerCase();
        if (lower.endsWith(".mp4") || lower.endsWith(".m4v")) return "video/mp4";
        if (lower.endsWith(".mkv")) return "video/x-matroska";
        if (lower.endsWith(".ts")) return "video/mp2t";
        if (lower.endsWith(".flv")) return "video/x-flv";
        if (lower.endsWith(".webm")) return "video/webm";
        return "video/*";
    }

    private static void copy(InputStream in, OutputStream out) throws IOException {
        try (InputStream input = in; OutputStream output = out) {
            byte[] buffer = new byte[256 * 1024];
            int read;
            while ((read = input.read(buffer)) != -1) output.write(buffer, 0, read);
            output.flush();
        }
    }

    private static void deleteRecursive(File file) {
        if (file == null || !file.exists()) return;
        if (file.isDirectory()) {
            File[] children = file.listFiles();
            if (children != null) for (File child : children) deleteRecursive(child);
        }
        file.delete();
    }
}

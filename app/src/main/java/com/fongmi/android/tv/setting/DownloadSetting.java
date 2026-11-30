package com.fongmi.android.tv.setting;

import com.github.catvod.utils.Prefers;

// 视频下载设置：下载器（内置 / 1DM 外置）与下载目录（SAF 树 URI，空 = 应用默认目录）
public class DownloadSetting {

    public static final int ENGINE_BUILTIN = 0;
    public static final int ENGINE_ONEDM = 1;

    public static int getEngine() {
        return Prefers.getInt("download_engine", ENGINE_BUILTIN);
    }

    public static void putEngine(int engine) {
        Prefers.put("download_engine", engine == ENGINE_ONEDM ? ENGINE_ONEDM : ENGINE_BUILTIN);
    }

    public static boolean isOneDm() {
        return getEngine() == ENGINE_ONEDM;
    }

    public static String getDirUri() {
        return Prefers.getString("download_dir", "");
    }

    public static void putDirUri(String uri) {
        Prefers.put("download_dir", uri == null ? "" : uri);
    }

    public static boolean hasCustomDir() {
        return !getDirUri().isEmpty();
    }
}

package com.fongmi.android.tv.download;

import android.content.ComponentName;
import android.content.Context;
import android.content.Intent;
import android.content.pm.PackageInfo;
import android.net.Uri;
import android.os.Bundle;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;

// 1DM 外置下载：按 1DM 官方开发者接口（Util1DM）构造 Intent，
// ACTION_VIEW + 组件 <包名>/idm.internet.download.manager.Downloader，
// 请求头走 extra_headers Bundle（需 1DM 版本码 >= 157），多链接走 url_list
public final class OneDmDownloader {

    public static final String PKG_PLUS = "idm.internet.download.manager.plus";
    public static final String PKG_NORMAL = "idm.internet.download.manager";
    public static final String PKG_LITE = "idm.internet.download.manager.adm.lite";
    private static final String DOWNLOADER_ACTIVITY = "idm.internet.download.manager.Downloader";
    private static final int MIN_VERSION_HEADERS = 157;

    public static class Item {
        public final String url;
        public final String fileName;
        public final Map<String, String> headers;

        public Item(String url, String fileName, Map<String, String> headers) {
            this.url = url;
            this.fileName = fileName;
            this.headers = headers;
        }
    }

    private OneDmDownloader() {
    }

    // 优先 1DM+，其次 1DM、1DM Lite；未安装返回 null
    public static String installedPackage(Context context) {
        for (String pkg : new String[]{PKG_PLUS, PKG_NORMAL, PKG_LITE}) {
            try {
                context.getPackageManager().getPackageInfo(pkg, 0);
                return pkg;
            } catch (Exception ignored) {
            }
        }
        return null;
    }

    public static boolean isInstalled(Context context) {
        return installedPackage(context) != null;
    }

    private static long versionCode(Context context, String pkg) {
        try {
            PackageInfo info = context.getPackageManager().getPackageInfo(pkg, 0);
            return info.getLongVersionCode();
        } catch (Exception e) {
            return 0;
        }
    }

    // 发送一个或多个下载到 1DM；成功打开 1DM 的下载编辑页返回 true
    public static boolean send(Context context, List<Item> items) {
        if (items == null || items.isEmpty()) return false;
        String pkg = installedPackage(context);
        if (pkg == null) return false;
        boolean rich = versionCode(context, pkg) >= MIN_VERSION_HEADERS;
        Intent intent = new Intent(Intent.ACTION_VIEW);
        intent.setComponent(new ComponentName(pkg, DOWNLOADER_ACTIVITY));
        intent.putExtra("secure_uri", false);
        if (items.size() == 1 || !rich) {
            Item item = items.get(0);
            intent.setData(Uri.parse(item.url));
            if (rich) putHeaders(intent, item);
            if (item.fileName != null && !item.fileName.isEmpty()) intent.putExtra("extra_filename", item.fileName);
        } else {
            ArrayList<String> urls = new ArrayList<>();
            ArrayList<String> names = new ArrayList<>();
            for (Item item : items) {
                urls.add(item.url);
                names.add(item.fileName == null ? "" : item.fileName);
            }
            intent.setData(Uri.parse(urls.get(0)));
            intent.putExtra("url_list", urls);
            intent.putExtra("url_list.filename", names);
            // 多链接共用第一条的请求头（同源剧集请求头一致）
            putHeaders(intent, items.get(0));
        }
        intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
        try {
            context.startActivity(intent);
            return true;
        } catch (Exception e) {
            return false;
        }
    }

    private static void putHeaders(Intent intent, Item item) {
        if (item.headers == null || item.headers.isEmpty()) return;
        Bundle bundle = new Bundle();
        for (Map.Entry<String, String> entry : item.headers.entrySet()) {
            bundle.putString(entry.getKey(), entry.getValue());
            String key = entry.getKey().toLowerCase();
            if (key.equals("user-agent")) intent.putExtra("extra_useragent", entry.getValue());
            else if (key.equals("referer")) intent.putExtra("extra_referer", entry.getValue());
            else if (key.equals("cookie")) intent.putExtra("extra_cookies", entry.getValue());
        }
        intent.putExtra("extra_headers", bundle);
    }
}

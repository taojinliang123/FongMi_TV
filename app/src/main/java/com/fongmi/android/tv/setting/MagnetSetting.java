package com.fongmi.android.tv.setting;

import com.github.catvod.utils.Prefers;

import java.util.ArrayList;
import java.util.List;

/** 磁力种子引擎：迅雷 / torrent(libtorrent) / 迅雷优先失败切 torrent。 */
public class MagnetSetting {

    public static final int ENGINE_THUNDER = 0;
    public static final int ENGINE_TORRENT = 1;
    public static final int ENGINE_BOTH = 2;

    public static int getEngine() {
        return Math.clamp(Prefers.getInt("magnet_engine", ENGINE_THUNDER), ENGINE_THUNDER, ENGINE_BOTH);
    }

    public static void putEngine(int engine) {
        Prefers.put("magnet_engine", Math.clamp(engine, ENGINE_THUNDER, ENGINE_BOTH));
    }

    public static boolean useTorrent() {
        return getEngine() != ENGINE_THUNDER;
    }

    /** Tracker 订阅地址原文（每行一个订阅 URL）。 */
    public static String getTrackerSubs() {
        return Prefers.getString("magnet_tracker_subs", "");
    }

    public static void putTrackerSubs(String subs) {
        Prefers.put("magnet_tracker_subs", subs == null ? "" : subs.trim());
    }

    public static List<String> getTrackerSubUrls() {
        List<String> urls = new ArrayList<>();
        for (String line : getTrackerSubs().split("\\R")) {
            String url = line.trim();
            if (url.startsWith("http://") || url.startsWith("https://")) urls.add(url);
        }
        return urls;
    }

    /** 更新 Tracker 时拼在订阅地址前面的代理前缀原文（每行一个，旧单值即一行），如 https://v6.gh-proxy.org/ */
    public static String getProxy() {
        return Prefers.getString("magnet_tracker_proxy", "");
    }

    public static void putProxy(String proxy) {
        Prefers.put("magnet_tracker_proxy", proxy == null ? "" : proxy.trim());
    }

    public static List<String> getProxies() {
        List<String> proxies = new ArrayList<>();
        for (String line : getProxy().split("\\R")) {
            String proxy = line.trim();
            if (!proxy.isEmpty()) proxies.add(proxy);
        }
        return proxies;
    }

    // torrent 可调参数（展开设置，迅雷用不到）：默认值保持原硬编码现值
    public static int getWindowPieces() { return clamp(Prefers.getInt("magnet_window_pieces", 16), 4, 64); }
    public static void putWindowPieces(int v) { Prefers.put("magnet_window_pieces", clamp(v, 4, 64)); }

    public static int getHttpAnnounces() { return clamp(Prefers.getInt("magnet_http_announces", 100), 10, 500); }
    public static void putHttpAnnounces(int v) { Prefers.put("magnet_http_announces", clamp(v, 10, 500)); }

    public static int getConnections() { return clamp(Prefers.getInt("magnet_connections", 200), 50, 1000); }
    public static void putConnections(int v) { Prefers.put("magnet_connections", clamp(v, 50, 1000)); }

    /** 下载限速 KB/s，0 = 不限速。 */
    public static int getDownloadLimitKb() { return clamp(Prefers.getInt("magnet_download_limit_kb", 0), 0, 102400); }
    public static void putDownloadLimitKb(int v) { Prefers.put("magnet_download_limit_kb", clamp(v, 0, 102400)); }

    /** 解析连续无进展放弃（分钟）。 */
    public static int getParseIdleMinutes() { return clamp(Prefers.getInt("magnet_parse_idle_minutes", 5), 1, 30); }
    public static void putParseIdleMinutes(int v) { Prefers.put("magnet_parse_idle_minutes", clamp(v, 1, 30)); }

    /** 下载/起播连续无进展放弃（秒）。 */
    public static int getDownloadIdleSeconds() { return clamp(Prefers.getInt("magnet_download_idle_seconds", 60), 10, 600); }
    public static void putDownloadIdleSeconds(int v) { Prefers.put("magnet_download_idle_seconds", clamp(v, 10, 600)); }

    private static int clamp(int v, int min, int max) { return Math.max(min, Math.min(max, v)); }
}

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
}

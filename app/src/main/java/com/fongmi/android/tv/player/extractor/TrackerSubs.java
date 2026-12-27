package com.fongmi.android.tv.player.extractor;

import com.fongmi.android.tv.setting.MagnetSetting;
import com.github.catvod.utils.Path;

import java.io.File;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;
import java.util.concurrent.TimeUnit;

import okhttp3.OkHttpClient;
import okhttp3.Request;
import okhttp3.Response;

/**
 * Tracker 订阅：按订阅地址（每行一个）拉取 tracker 列表。每个订阅先直连，
 * 失败后按代理列表（每行一个前缀）顺序逐个拼在订阅地址前面重试
 * （如 https://v6.gh-proxy.org/ + https://raw.githubusercontent.com/...），第一个成功即用。
 * 结果缓存 24 小时；拉取失败用旧缓存，无缓存返回空（只靠磁力自带 tracker + DHT）。
 */
final class TrackerSubs {

    private static final long MAX_AGE_MS = TimeUnit.HOURS.toMillis(24);

    private TrackerSubs() {
    }

    static List<String> trackers() {
        List<String> subs = MagnetSetting.getTrackerSubUrls();
        if (subs.isEmpty()) return List.of();
        File cache = Path.cache("torrent/trackers.txt");
        try {
            if (cache.isFile() && System.currentTimeMillis() - cache.lastModified() < MAX_AGE_MS) return read(cache);
            List<String> fetched = fetch(subs);
            if (!fetched.isEmpty()) {
                cache.getParentFile().mkdirs();
                Files.write(cache.toPath(), String.join("\n", fetched).getBytes(StandardCharsets.UTF_8));
                return fetched;
            }
        } catch (Exception ignored) {
        }
        try {
            return cache.isFile() ? read(cache) : List.of();
        } catch (Exception e) {
            return List.of();
        }
    }

    private static List<String> fetch(List<String> subs) {
        List<String> proxies = MagnetSetting.getProxies();
        Set<String> trackers = new LinkedHashSet<>();
        OkHttpClient client = new OkHttpClient.Builder().connectTimeout(15, TimeUnit.SECONDS).readTimeout(30, TimeUnit.SECONDS).build();
        for (String sub : subs) {
            // 先直连，失败后按代理顺序逐个重试，第一个成功即用
            if (fetchOne(client, sub, trackers)) continue;
            for (String proxy : proxies) {
                if (fetchOne(client, proxy + sub, trackers)) break;
            }
        }
        return new ArrayList<>(trackers);
    }

    private static boolean fetchOne(OkHttpClient client, String url, Set<String> trackers) {
        try (Response response = client.newCall(new Request.Builder().url(url).build()).execute()) {
            if (!response.isSuccessful() || response.body() == null) return false;
            int before = trackers.size();
            parse(response.body().string(), trackers);
            return trackers.size() > before;
        } catch (Exception e) {
            return false;
        }
    }

    private static List<String> read(File cache) throws Exception {
        Set<String> trackers = new LinkedHashSet<>();
        parse(new String(Files.readAllBytes(cache.toPath()), StandardCharsets.UTF_8), trackers);
        return new ArrayList<>(trackers);
    }

    private static void parse(String text, Set<String> trackers) {
        for (String line : text.split("\\R")) {
            String tracker = line.trim();
            if (tracker.startsWith("udp://") || tracker.startsWith("http://") || tracker.startsWith("https://") || tracker.startsWith("ws://") || tracker.startsWith("wss://")) trackers.add(tracker);
        }
    }
}

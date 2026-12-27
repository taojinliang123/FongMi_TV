package com.fongmi.android.tv.player.extractor;

import android.util.Log;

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
 * 返回前去重后只取前 {@link #MAX_TRACKERS} 条，避免几千条 tracker 全部 announce 拖慢启动。
 */
final class TrackerSubs {

    private static final String TAG = "TV-Playback";
    private static final long MAX_AGE_MS = TimeUnit.HOURS.toMillis(24);
    private static final int MAX_TRACKERS = 100;

    private TrackerSubs() {
    }

    static List<String> trackers() {
        List<String> subs = MagnetSetting.getTrackerSubUrls();
        if (subs.isEmpty()) {
            Log.i(TAG, "torrent trackers subs=0 result=0");
            return List.of();
        }
        File cache = Path.cache("torrent/trackers.txt");
        try {
            if (cache.isFile() && System.currentTimeMillis() - cache.lastModified() < MAX_AGE_MS) {
                List<String> cached = read(cache);
                Log.i(TAG, "torrent trackers subs=" + subs.size() + " cacheHit ageMin=" + (System.currentTimeMillis() - cache.lastModified()) / 60000 + " total=" + cached.size());
                return truncate(cached);
            }
            List<String> fetched = fetch(subs);
            if (!fetched.isEmpty()) {
                cache.getParentFile().mkdirs();
                Files.write(cache.toPath(), String.join("\n", fetched).getBytes(StandardCharsets.UTF_8));
                Log.i(TAG, "torrent trackers subs=" + subs.size() + " fetched total=" + fetched.size());
                return truncate(fetched);
            }
        } catch (Exception e) {
            Log.i(TAG, "torrent trackers error=" + e);
        }
        try {
            List<String> fallback = cache.isFile() ? read(cache) : List.of();
            Log.i(TAG, "torrent trackers subs=" + subs.size() + " fetchFailed fallbackCache total=" + fallback.size());
            return truncate(fallback);
        } catch (Exception e) {
            Log.i(TAG, "torrent trackers fallbackError=" + e);
            return List.of();
        }
    }

    /** 入参已去重（LinkedHashSet 保序），只取前 MAX_TRACKERS 条。 */
    private static List<String> truncate(List<String> trackers) {
        if (trackers.size() <= MAX_TRACKERS) {
            Log.i(TAG, "torrent trackers total=" + trackers.size() + " result=" + trackers.size());
            return trackers;
        }
        List<String> result = new ArrayList<>(trackers.subList(0, MAX_TRACKERS));
        Log.i(TAG, "torrent trackers total=" + trackers.size() + " truncated result=" + result.size());
        return result;
    }

    private static List<String> fetch(List<String> subs) {
        List<String> proxies = MagnetSetting.getProxies();
        Set<String> trackers = new LinkedHashSet<>();
        OkHttpClient client = new OkHttpClient.Builder().connectTimeout(15, TimeUnit.SECONDS).readTimeout(30, TimeUnit.SECONDS).build();
        for (String sub : subs) {
            // 先直连，失败后按代理顺序逐个重试，第一个成功即用
            int before = trackers.size();
            if (fetchOne(client, sub, trackers)) {
                Log.i(TAG, "torrent trackerSub ok via=direct added=" + (trackers.size() - before) + " url=" + sub);
                continue;
            }
            boolean ok = false;
            for (int i = 0; i < proxies.size(); i++) {
                if (fetchOne(client, proxies.get(i) + sub, trackers)) {
                    Log.i(TAG, "torrent trackerSub ok via=proxy" + i + " added=" + (trackers.size() - before) + " url=" + sub);
                    ok = true;
                    break;
                }
            }
            if (!ok) Log.i(TAG, "torrent trackerSub fail proxies=" + proxies.size() + " url=" + sub);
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

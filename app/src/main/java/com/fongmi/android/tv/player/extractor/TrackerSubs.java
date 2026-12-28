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
import java.util.concurrent.atomic.AtomicBoolean;

import okhttp3.OkHttpClient;
import okhttp3.Request;
import okhttp3.Response;

/**
 * Tracker 订阅：按订阅地址（每行一个）拉取 tracker 列表。每个订阅先直连，
 * 失败后按代理列表（每行一个前缀）顺序逐个拼在订阅地址前面重试
 * （如 https://v6.gh-proxy.org/ + https://raw.githubusercontent.com/...），第一个成功即用。
 * 每次打开软件后台自动更新并覆盖缓存；播磁力时直接用缓存（24 小时内不重拉），
 * 拉取失败用旧缓存，无缓存返回空（只靠磁力自带 tracker + DHT）。
 * 返回全量去重 tracker；由 Torrent 分批轮询加入（每批 300 条），
 * 避免几千条 tracker 一次全部 announce 拖慢启动，又不丢覆盖。
 */
public final class TrackerSubs {

    private static final String TAG = "TV-Playback";
    private static final AtomicBoolean REFRESHING = new AtomicBoolean();
    private static final long MAX_AGE_MS = TimeUnit.HOURS.toMillis(24);
    /** 内置默认订阅：与 Gopeed 内置的 11 条一致，与自定义订阅合并使用，自定义排前面。 */
    private static final List<String> DEFAULT_SUBS = List.of(
            "https://raw.githubusercontent.com/ngosang/trackerslist/master/trackers_all.txt",
            "https://raw.githubusercontent.com/ngosang/trackerslist/master/trackers_all_http.txt",
            "https://raw.githubusercontent.com/ngosang/trackerslist/master/trackers_all_https.txt",
            "https://raw.githubusercontent.com/ngosang/trackerslist/master/trackers_all_ip.txt",
            "https://raw.githubusercontent.com/ngosang/trackerslist/master/trackers_all_udp.txt",
            "https://raw.githubusercontent.com/ngosang/trackerslist/master/trackers_all_ws.txt",
            "https://raw.githubusercontent.com/ngosang/trackerslist/master/trackers_best.txt",
            "https://raw.githubusercontent.com/ngosang/trackerslist/master/trackers_best_ip.txt",
            "https://raw.githubusercontent.com/XIU2/TrackersListCollection/master/all.txt",
            "https://raw.githubusercontent.com/XIU2/TrackersListCollection/master/best.txt",
            "https://raw.githubusercontent.com/XIU2/TrackersListCollection/master/http.txt");

    private TrackerSubs() {
    }

    /** 每次打开软件后台更新一次订阅（不看缓存年龄）：成功覆盖缓存，失败保留旧缓存。不挡启动/起播。 */
    public static void refreshAsync() {
        if (!REFRESHING.compareAndSet(false, true)) return;
        Thread thread = new Thread(() -> {
            try {
                List<String> custom = MagnetSetting.getTrackerSubUrls();
                List<String> subs = mergedSubs(custom);
                List<String> fetched = fetch(subs);
                if (!fetched.isEmpty()) {
                    File cache = Path.cache("torrent/trackers.txt");
                    cache.getParentFile().mkdirs();
                    Files.write(cache.toPath(), String.join("\n", fetched).getBytes(StandardCharsets.UTF_8));
                    Log.i(TAG, "torrent trackers startupRefresh subs=" + subs.size() + " custom=" + custom.size() + " fetched total=" + fetched.size());
                } else {
                    Log.i(TAG, "torrent trackers startupRefresh subs=" + subs.size() + " custom=" + custom.size() + " failed keepCache");
                }
            } catch (Exception e) {
                Log.i(TAG, "torrent trackers startupRefresh error=" + e);
            } finally {
                REFRESHING.set(false);
            }
        }, "tracker-subs-refresh");
        thread.setDaemon(true);
        thread.start();
    }

    static List<String> trackers() {
        List<String> custom = MagnetSetting.getTrackerSubUrls();
        List<String> subs = mergedSubs(custom);
        File cache = Path.cache("torrent/trackers.txt");
        try {
            if (cache.isFile() && System.currentTimeMillis() - cache.lastModified() < MAX_AGE_MS) {
                List<String> cached = read(cache);
                Log.i(TAG, "torrent trackers subs=" + subs.size() + " custom=" + custom.size() + " cacheHit ageMin=" + (System.currentTimeMillis() - cache.lastModified()) / 60000 + " total=" + cached.size());
                return cached;
            }
            List<String> fetched = fetch(subs);
            if (!fetched.isEmpty()) {
                cache.getParentFile().mkdirs();
                Files.write(cache.toPath(), String.join("\n", fetched).getBytes(StandardCharsets.UTF_8));
                Log.i(TAG, "torrent trackers subs=" + subs.size() + " custom=" + custom.size() + " fetched total=" + fetched.size());
                return fetched;
            }
        } catch (Exception e) {
            Log.i(TAG, "torrent trackers error=" + e);
        }
        try {
            List<String> fallback = cache.isFile() ? read(cache) : List.of();
            Log.i(TAG, "torrent trackers subs=" + subs.size() + " custom=" + custom.size() + " fetchFailed fallbackCache total=" + fallback.size());
            return fallback;
        } catch (Exception e) {
            Log.i(TAG, "torrent trackers fallbackError=" + e);
            return List.of();
        }
    }

    /** 自定义订阅在前、内置在后合并去重，拉取与轮询都先自定义。 */
    private static List<String> mergedSubs(List<String> custom) {
        Set<String> subs = new LinkedHashSet<>(custom);
        subs.addAll(DEFAULT_SUBS);
        return new ArrayList<>(subs);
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

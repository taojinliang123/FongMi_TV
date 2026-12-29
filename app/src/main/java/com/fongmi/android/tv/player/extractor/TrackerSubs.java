package com.fongmi.android.tv.player.extractor;

import android.util.Log;

import com.fongmi.android.tv.setting.MagnetSetting;
import com.github.catvod.utils.Path;

import java.io.File;
import java.nio.charset.StandardCharsets;
import java.nio.file.AtomicMoveNotSupportedException;
import java.nio.file.Files;
import java.nio.file.StandardCopyOption;
import java.security.MessageDigest;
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
 * 返回全量去重 tracker；由 Torrent 一次全加并发 announce（自定义优先顺序保留）。
 * 缓存带订阅指纹：改了自定义订阅/代理后旧缓存不顶用；拉取成功率过低不覆盖旧缓存。
 */
public final class TrackerSubs {

    private static final String TAG = "TV-Playback";
    private static final AtomicBoolean REFRESHING = new AtomicBoolean();
    private static volatile long lastRefreshAt;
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
        // 指纹不符时每次播放都会触发，节流 10 分钟避免反复拉订阅
        if (System.currentTimeMillis() - lastRefreshAt < TimeUnit.MINUTES.toMillis(10)) return;
        if (!REFRESHING.compareAndSet(false, true)) return;
        lastRefreshAt = System.currentTimeMillis();
        Thread thread = new Thread(() -> {
            try {
                List<String> custom = MagnetSetting.getTrackerSubUrls();
                List<String> subs = mergedSubs(custom);
                FetchResult result = fetch(subs);
                File cache = Path.cache("torrent/trackers.txt");
                if (!result.trackers.isEmpty() && (result.reliable() || !cache.isFile() || result.trackers.size() >= cachedSize(cache))) {
                    writeCache(cache, subs, result.trackers);
                    Log.i(TAG, "torrent trackers startupRefresh subs=" + subs.size() + " custom=" + custom.size() + " ok=" + result.ok + "/" + result.total + " fetched total=" + result.trackers.size());
                } else {
                    Log.i(TAG, "torrent trackers startupRefresh subs=" + subs.size() + " custom=" + custom.size() + " ok=" + result.ok + "/" + result.total + " keepCache total=" + result.trackers.size());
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
            // 有缓存直接用，不同步重拉：订阅拉取要几十秒，堵在解析链上会让取消信号
            // 在 fetchMagnet 首轮检查前落地（start 后同毫秒 cancelled）。指纹不符/过期
            // 只后台刷新，刷到的新缓存下次播放生效；无缓存才同步拉。
            if (cache.isFile()) {
                List<String> cached = read(cache, null);
                if (cached != null && !cached.isEmpty()) {
                    boolean fresh = System.currentTimeMillis() - cache.lastModified() < MAX_AGE_MS
                            && read(cache, fingerprint(subs)) != null;
                    Log.i(TAG, "torrent trackers subs=" + subs.size() + " custom=" + custom.size() + " cacheHit ageMin=" + (System.currentTimeMillis() - cache.lastModified()) / 60000 + " fresh=" + fresh + " total=" + cached.size());
                    if (!fresh) refreshAsync();
                    return cached;
                }
            }
            FetchResult result = fetch(subs);
            if (!result.trackers.isEmpty() && (result.reliable() || !cache.isFile() || result.trackers.size() >= cachedSize(cache))) {
                writeCache(cache, subs, result.trackers);
                Log.i(TAG, "torrent trackers subs=" + subs.size() + " custom=" + custom.size() + " ok=" + result.ok + "/" + result.total + " fetched total=" + result.trackers.size());
                return result.trackers;
            }
            if (!result.trackers.isEmpty()) Log.i(TAG, "torrent trackers low success ok=" + result.ok + "/" + result.total + " keepCache");
        } catch (Exception e) {
            Log.i(TAG, "torrent trackers error=" + e);
        }
        try {
            // 拉取失败/成功率过低：旧缓存兜底（不看指纹，有总比没有强）
            List<String> fallback = cache.isFile() ? read(cache, null) : List.of();
            if (fallback == null) fallback = List.of();
            Log.i(TAG, "torrent trackers subs=" + subs.size() + " custom=" + custom.size() + " fetchFailed fallbackCache total=" + fallback.size());
            return fallback;
        } catch (Exception e) {
            Log.i(TAG, "torrent trackers fallbackError=" + e);
            return List.of();
        }
    }

    /** 旧缓存条数；拉取结果不比旧缓存少时即使成功率不过半也写，避免指纹永不更新、每次播放重拉。 */
    private static int cachedSize(File cache) {
        try {
            List<String> cached = cache.isFile() ? read(cache, null) : null;
            return cached == null ? 0 : cached.size();
        } catch (Exception e) {
            return 0;
        }
    }

    private static final class FetchResult {
        final List<String> trackers;
        final int ok;
        final int total;

        FetchResult(List<String> trackers, int ok, int total) {
            this.trackers = trackers;
            this.ok = ok;
            this.total = total;
        }

        /** 成功订阅过半才可信，避免网络抖动时缩水缓存覆盖全量。 */
        boolean reliable() {
            return total == 0 || ok * 2 >= total;
        }
    }

    private static String fingerprint(List<String> subs) {
        try {
            MessageDigest digest = MessageDigest.getInstance("MD5");
            for (String sub : subs) digest.update((sub + "\n").getBytes(StandardCharsets.UTF_8));
            for (String proxy : MagnetSetting.getProxies()) digest.update(("proxy:" + proxy + "\n").getBytes(StandardCharsets.UTF_8));
            StringBuilder hex = new StringBuilder();
            for (byte b : digest.digest()) hex.append(String.format("%02x", b));
            return hex.toString();
        } catch (Exception e) {
            return "";
        }
    }

    /** 原子写缓存：先写临时文件再 rename，启动刷新与播磁力并发写不读到半截。 */
    private static void writeCache(File cache, List<String> subs, List<String> trackers) throws Exception {
        cache.getParentFile().mkdirs();
        File tmp = new File(cache.getParentFile(), cache.getName() + ".tmp");
        Files.write(tmp.toPath(), ("#subs=" + fingerprint(subs) + "\n" + String.join("\n", trackers)).getBytes(StandardCharsets.UTF_8));
        try {
            Files.move(tmp.toPath(), cache.toPath(), StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
        } catch (AtomicMoveNotSupportedException e) {
            Files.move(tmp.toPath(), cache.toPath(), StandardCopyOption.REPLACE_EXISTING);
        }
    }

    /** 自定义订阅在前、内置在后合并去重，拉取与轮询都先自定义。 */
    private static List<String> mergedSubs(List<String> custom) {
        Set<String> subs = new LinkedHashSet<>(custom);
        subs.addAll(DEFAULT_SUBS);
        return new ArrayList<>(subs);
    }

    private static FetchResult fetch(List<String> subs) {
        List<String> proxies = MagnetSetting.getProxies();
        Set<String> trackers = new LinkedHashSet<>();
        int okCount = 0;
        OkHttpClient client = new OkHttpClient.Builder().connectTimeout(15, TimeUnit.SECONDS).readTimeout(30, TimeUnit.SECONDS).build();
        for (String sub : subs) {
            // 先直连，失败后按代理顺序逐个重试，第一个成功即用
            int before = trackers.size();
            if (fetchOne(client, sub, trackers)) {
                okCount++;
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
            if (ok) okCount++;
            else Log.i(TAG, "torrent trackerSub fail proxies=" + proxies.size() + " url=" + sub);
        }
        return new FetchResult(new ArrayList<>(trackers), okCount, subs.size());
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

    /** expectedFingerprint 非空时校验首行指纹，不一致返回 null（旧格式无指纹也算不一致）。 */
    private static List<String> read(File cache, String expectedFingerprint) throws Exception {
        String text = new String(Files.readAllBytes(cache.toPath()), StandardCharsets.UTF_8);
        if (expectedFingerprint != null && !text.startsWith("#subs=" + expectedFingerprint + "\n")) return null;
        Set<String> trackers = new LinkedHashSet<>();
        parse(text, trackers);
        return new ArrayList<>(trackers);
    }

    private static void parse(String text, Set<String> trackers) {
        for (String line : text.split("\\R")) {
            String tracker = line.trim();
            if (tracker.startsWith("udp://") || tracker.startsWith("http://") || tracker.startsWith("https://") || tracker.startsWith("ws://") || tracker.startsWith("wss://")) trackers.add(tracker);
        }
    }
}

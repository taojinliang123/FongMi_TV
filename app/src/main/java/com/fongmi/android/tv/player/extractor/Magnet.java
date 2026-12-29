package com.fongmi.android.tv.player.extractor;

import android.net.Uri;
import android.util.Base64;

import com.fongmi.android.tv.bean.Result;
import com.fongmi.android.tv.setting.MagnetSetting;
import com.fongmi.android.tv.utils.TorrentUrl;
import com.github.catvod.utils.CallTimeout;
import com.github.catvod.utils.UriUtil;

import java.nio.charset.StandardCharsets;
import java.util.concurrent.CancellationException;

/** 磁力种子引擎路由：迅雷 / torrent / 迅雷优先失败切换；ed2k/ftp 非迅雷时走 Gopeed 内核；thunder:// 先解包再按真实地址类型路由，解包失败回退迅雷。 */
public class Magnet implements Source.Extractor {

    private final Thunder thunder = new Thunder();
    private final Torrent torrent = new Torrent();
    private final Gopeed gopeed = new Gopeed();

    @Override
    public boolean match(Uri uri) {
        return thunder.match(uri);
    }

    @Override
    public String fetch(Result result) throws Exception {
        return fetch(result, result.getUrl().v());
    }

    @Override
    public String fetch(Result result, String id) throws Exception {
        // 磁力/种子解析要跑 tracker 轮询与有速度不超时的等待，远超普通解析的 30 秒任务超时，期间挂起计时
        Runnable resume = CallTimeout.suspendCurrent();
        try {
            String unwrapped = unwrap(TorrentUrl.original(result.getUrl().v()));
            if (unwrapped != null) {
                result.setUrl(unwrapped);
                if (!TorrentUrl.match(id)) id = unwrapped;
            }
            int engine = MagnetSetting.getEngine();
            Uri uri = UriUtil.uri(TorrentUrl.original(result.getUrl().v()));
            Source.Extractor fallback = torrent.match(uri) ? torrent
                    : gopeed.match(uri) ? gopeed : null;
            if (fallback == null && unwrapped != null && isHttp(uri)) {
                result.setDirect();
                return unwrapped;
            }
            if (engine == MagnetSetting.ENGINE_TORRENT && fallback != null) return fallback.fetch(result, id);
            if (engine == MagnetSetting.ENGINE_BOTH && fallback != null) {
                try {
                    return thunder.fetch(result, id);
                } catch (CancellationException e) {
                    throw e;
                } catch (Exception e) {
                    if (Thread.currentThread().isInterrupted()) throw new CancellationException();
                    result.setTorrentFile(null);
                    result.setResolvedEpisodes(java.util.List.of());
                    return fallback.fetch(result, id);
                }
            }
            return thunder.fetch(result, id);
        } finally {
            resume.run();
        }
    }

    @Override
    public String fetch(String url) throws Exception {
        Runnable resume = CallTimeout.suspendCurrent();
        try {
            String unwrapped = unwrap(url);
            if (unwrapped != null && isHttp(UriUtil.uri(unwrapped)) && !Thunder.Parser.isTorrent(unwrapped)) return unwrapped;
            return thunder.fetch(unwrapped != null ? unwrapped : url);
        } finally {
            resume.run();
        }
    }

    /** thunder:// 是 base64("AA" + 真实地址 + "ZZ") 包裹；解不开或内层类型不认识返回 null，调用方回退原迅雷路径。 */
    public static String unwrap(String url) {
        String current = url;
        for (int depth = 0; depth < 3; depth++) {
            if (current == null || !current.regionMatches(true, 0, "thunder://", 0, 10)) return depth == 0 ? null : current;
            String payload = Uri.decode(current.substring(10)).replaceAll("\\s", "");
            while (payload.length() % 4 != 0) payload += "=";
            String decoded;
            try {
                decoded = new String(Base64.decode(payload, Base64.DEFAULT), StandardCharsets.UTF_8).trim();
            } catch (IllegalArgumentException e) {
                return null;
            }
            if (decoded.length() <= 4 || !decoded.startsWith("AA") || !decoded.endsWith("ZZ")) return null;
            current = decoded.substring(2, decoded.length() - 2).trim();
        }
        if (current == null || current.regionMatches(true, 0, "thunder://", 0, 10)) return null;
        String scheme = UriUtil.scheme(UriUtil.uri(current));
        boolean known = "magnet".equals(scheme) || "ed2k".equals(scheme) || "ftp".equals(scheme)
                || "http".equals(scheme) || "https".equals(scheme) || Thunder.Parser.isTorrent(current);
        return known ? current : null;
    }

    private static boolean isHttp(Uri uri) {
        String scheme = UriUtil.scheme(uri);
        return "http".equals(scheme) || "https".equals(scheme);
    }

    @Override
    public void stop() {
        thunder.stop();
        torrent.stop();
        gopeed.stop();
    }

    @Override
    public void exit() {
        thunder.exit();
        torrent.exit();
        gopeed.exit();
    }
}

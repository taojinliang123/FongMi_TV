package com.fongmi.android.tv.player.extractor;

import android.net.Uri;

import com.fongmi.android.tv.bean.Result;
import com.fongmi.android.tv.setting.MagnetSetting;
import com.github.catvod.utils.CallTimeout;

import java.util.concurrent.CancellationException;

/** 磁力种子引擎路由：迅雷 / torrent / 迅雷优先失败切换；ed2k/ftp 非迅雷时走 Gopeed 内核，thunder:// 只走迅雷。 */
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
            int engine = MagnetSetting.getEngine();
            Source.Extractor fallback = torrent.match(result.getUrl().uri()) ? torrent
                    : gopeed.match(result.getUrl().uri()) ? gopeed : null;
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
            return thunder.fetch(url);
        } finally {
            resume.run();
        }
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

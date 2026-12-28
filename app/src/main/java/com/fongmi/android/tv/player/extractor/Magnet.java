package com.fongmi.android.tv.player.extractor;

import android.net.Uri;

import com.fongmi.android.tv.bean.Result;
import com.fongmi.android.tv.setting.MagnetSetting;
import com.github.catvod.utils.CallTimeout;

import java.util.concurrent.CancellationException;

/** 磁力种子引擎路由：迅雷 / torrent / 迅雷优先失败切 torrent。 */
public class Magnet implements Source.Extractor {

    private final Thunder thunder = new Thunder();
    private final Torrent torrent = new Torrent();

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
            if (engine == MagnetSetting.ENGINE_TORRENT && torrent.match(result.getUrl().uri())) return torrent.fetch(result, id);
            if (engine == MagnetSetting.ENGINE_BOTH && torrent.match(result.getUrl().uri())) {
                try {
                    return thunder.fetch(result, id);
                } catch (CancellationException e) {
                    throw e;
                } catch (Exception e) {
                    if (Thread.currentThread().isInterrupted()) throw new CancellationException();
                    return torrent.fetch(result, id);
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
    }

    @Override
    public void exit() {
        thunder.exit();
        torrent.exit();
    }
}

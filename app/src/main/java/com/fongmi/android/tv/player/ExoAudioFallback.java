package com.fongmi.android.tv.player;

import java.util.concurrent.atomic.AtomicBoolean;

/**
 * EXO 音频 FFmpeg 兜底状态（条目级，仿 RtspTransport）：默认 MediaCodec 音频渲染器优先，
 * FFmpeg 音频渲染器只接平台不支持的编码。但播放列表声明与实际编码不一致时
 * （如声明 AAC、实际 MP2），选轨按声明选了 MediaCodec，实际格式进来初始化失败，
 * 渲染器已绑定、不会改选 FFmpeg，整条播放被音频拖死。
 * 此时置位本状态并重建引擎：新渲染器集只留 FFmpeg 音频渲染器重试一次；
 * 新条目重置，下一条目仍按正常音频链走（直通/硬解不受影响）。
 */
public final class ExoAudioFallback {

    private static final AtomicBoolean forceFfmpeg = new AtomicBoolean(false);

    private ExoAudioFallback() {
    }

    public static boolean forceFfmpeg() {
        return forceFfmpeg.get();
    }

    /** 切到 FFmpeg 音频并返回是否真的切换了（已是 FFmpeg 返回 false，防重复重试） */
    public static boolean fallbackToFfmpeg() {
        return forceFfmpeg.compareAndSet(false, true);
    }

    public static void reset() {
        forceFfmpeg.set(false);
    }
}

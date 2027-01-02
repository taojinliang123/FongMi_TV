package com.fongmi.android.tv.player;

import java.util.Locale;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * RTSP 传输方式（当前条目级）：默认强制 RTP over TCP（NAT/防火墙后 UDP 收不到包，
 * 电信 PLTV 等源表现为长时间转圈、无轨道）；TCP 失败/超时后由 PlayerManager 切 UDP 重试一次，
 * 覆盖只支持 UDP 的摄像头/老 PLTV 源。新条目起播时重置回 TCP。
 * EXO（RtspMediaSource.setForceUseRtpTcp）与 IJK（rtsp_transport）共用同一状态，
 * 引擎兜底切换后传输方式不回跳，避免两引擎都只试 TCP。
 */
public final class RtspTransport {

    private static final AtomicBoolean useTcp = new AtomicBoolean(true);

    private RtspTransport() {
    }

    public static boolean isRtsp(String url) {
        if (url == null) return false;
        String lower = url.toLowerCase(Locale.ROOT);
        return lower.startsWith("rtsp://") || lower.startsWith("rtsps://");
    }

    public static boolean isRtspScheme(String scheme) {
        return "rtsp".equalsIgnoreCase(scheme) || "rtsps".equalsIgnoreCase(scheme);
    }

    public static boolean useTcp() {
        return useTcp.get();
    }

    /** 切到 UDP 并返回是否真的切换了（已是 UDP 返回 false，防重复重试） */
    public static boolean fallbackToUdp() {
        return useTcp.compareAndSet(true, false);
    }

    public static void reset() {
        useTcp.set(true);
    }
}

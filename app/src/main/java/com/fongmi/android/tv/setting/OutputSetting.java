package com.fongmi.android.tv.setting;

import android.os.Looper;

import com.fongmi.android.tv.App;
import com.github.catvod.utils.Prefers;

import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;

public class OutputSetting {

    public static final int RENDER_SURFACE = 0;
    public static final int RENDER_TEXTURE = 1;

    // 隧道运行时同步监听（PlayerManager 注册）：输出设置页改隧道也要立即作用到正在播放的引擎，
    // 不能只改持久化等下次重建。监听方会调播放器，回调统一切主线程（备份恢复在后台
    // 线程直写偏好/putTunnel 时不在后台线程碰播放器）
    private static final List<Runnable> TUNNEL_LISTENERS = new CopyOnWriteArrayList<>();

    public static void addTunnelListener(Runnable listener) {
        if (listener != null && !TUNNEL_LISTENERS.contains(listener)) TUNNEL_LISTENERS.add(listener);
    }

    public static void removeTunnelListener(Runnable listener) {
        TUNNEL_LISTENERS.remove(listener);
    }

    // 批处理：一次设置变更内含多步写入（开隧道=关 HDR+切渲染面+开隧道）时只在结束通知一次，
    // 避免监听方在中间状态（隧道已开、HDR 未关）同步运行时、多清一次预载
    private static int tunnelBatchDepth;
    private static boolean tunnelNotifyPending;

    private static synchronized void notifyTunnelListeners() {
        if (tunnelBatchDepth > 0) {
            tunnelNotifyPending = true;
            return;
        }
        if (Looper.myLooper() == Looper.getMainLooper()) {
            for (Runnable listener : TUNNEL_LISTENERS) listener.run();
        } else {
            App.post(() -> {
                for (Runnable listener : TUNNEL_LISTENERS) listener.run();
            });
        }
    }

    private static synchronized void beginTunnelBatch() {
        tunnelBatchDepth++;
    }

    private static synchronized void endTunnelBatch() {
        if (--tunnelBatchDepth == 0 && tunnelNotifyPending) {
            tunnelNotifyPending = false;
            notifyTunnelListeners();
        }
    }

    public static int getRender() {
        return Math.clamp(Prefers.getInt("output_render", RENDER_SURFACE), RENDER_SURFACE, RENDER_TEXTURE);
    }

    public static void putRender(int render) {
        int previous = getRender();
        int value = Math.clamp(render, RENDER_SURFACE, RENDER_TEXTURE);
        if (previous == value) return; // 同值不重复写、不重复通知
        beginTunnelBatch();
        try {
            Prefers.put("output_render", value);
            if (PlayerSetting.isExo() && isTunnel() && value == RENDER_TEXTURE) putTunnel(false);
            // 渲染面变化会翻转 isTunnelingEnabled，通知运行时同步选择器（批内只标记，结束发一次）
            notifyTunnelListeners();
        } finally {
            endTunnelBatch();
        }
    }

    public static @DolbyVisionPolicy.Mode int getDolbyVisionPolicy() {
        return DolbyVisionPolicy.clamp(Prefers.getInt("output_dolby_vision_policy", DolbyVisionPolicy.AUTO));
    }

    public static void putDolbyVisionPolicy(@DolbyVisionPolicy.Mode int mode) {
        Prefers.put("output_dolby_vision_policy", mode);
    }

    public static boolean isAudioPassThrough() {
        return Prefers.getBoolean("output_audio_pass_through", true);
    }

    public static void putAudioPassThrough(boolean audioPassThrough) {
        Prefers.put("output_audio_pass_through", audioPassThrough);
    }

    public static boolean isTunnel() {
        return Prefers.getBoolean("output_tunnel");
    }

    public static void putTunnel(boolean tunnel) {
        boolean tunnelChanged = isTunnel() != tunnel;
        boolean renderChanged = tunnel && getRender() != RENDER_SURFACE;
        if (!tunnelChanged && !renderChanged) return; // 同值不重复写、不重复通知
        beginTunnelBatch();
        try {
            // 先关 HDR 转 SDR 再切渲染面/开隧道：通知到达监听方时互斥已解，
            // 不会出现隧道运行时已开而转换还没关的中间状态
            if (tunnel) VideoSetting.putHdrToSdrEnabled(false);
            Prefers.put("output_tunnel", tunnel);
            if (tunnel) putRender(RENDER_SURFACE);
            notifyTunnelListeners();
        } finally {
            endTunnelBatch();
        }
    }

    public static boolean isTunnelingEnabled() {
        return isTunnel() && getRender() == RENDER_SURFACE;
    }

    public static int getMotion() {
        return Math.clamp(Prefers.getInt("output_motion"), 0, 2);
    }

    public static void putMotion(int motion) {
        Prefers.put("output_motion", Math.clamp(motion, 0, 2));
    }

    public static int getMotionFps() {
        return getMotionFps(getMotion());
    }

    public static int getMotionFps(int motion) {
        return switch (motion) {
            case 1 -> 60;
            case 2 -> 120;
            default -> 0;
        };
    }

    public static boolean isMpvGpuNext() {
        return Prefers.getBoolean("output_mpv_gpu_next");
    }

    public static void putMpvGpuNext(boolean gpuNext) {
        Prefers.put("output_mpv_gpu_next", gpuNext);
    }

    public static boolean isMpvVulkan() {
        return Prefers.getBoolean("output_mpv_vulkan");
    }

    public static void putMpvVulkan(boolean vulkan) {
        Prefers.put("output_mpv_vulkan", vulkan);
    }

    public static boolean isPreferAAC() {
        return Prefers.getBoolean("output_prefer_aac");
    }

    public static void putPreferAAC(boolean preferAAC) {
        Prefers.put("output_prefer_aac", preferAAC);
    }
}

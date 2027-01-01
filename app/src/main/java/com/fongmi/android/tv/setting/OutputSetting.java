package com.fongmi.android.tv.setting;

import com.github.catvod.utils.Prefers;

import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;

public class OutputSetting {

    public static final int RENDER_SURFACE = 0;
    public static final int RENDER_TEXTURE = 1;

    // 隧道运行时同步监听（PlayerManager 注册）：输出设置页改隧道也要立即作用到正在播放的引擎，
    // 不能只改持久化等下次重建。回调在调用 putTunnel/putRender 的线程执行（均为 UI 线程）
    private static final List<Runnable> TUNNEL_LISTENERS = new CopyOnWriteArrayList<>();

    public static void addTunnelListener(Runnable listener) {
        if (listener != null && !TUNNEL_LISTENERS.contains(listener)) TUNNEL_LISTENERS.add(listener);
    }

    public static void removeTunnelListener(Runnable listener) {
        TUNNEL_LISTENERS.remove(listener);
    }

    private static void notifyTunnelListeners() {
        for (Runnable listener : TUNNEL_LISTENERS) listener.run();
    }

    public static int getRender() {
        return Math.clamp(Prefers.getInt("output_render", RENDER_SURFACE), RENDER_SURFACE, RENDER_TEXTURE);
    }

    public static void putRender(int render) {
        int previous = getRender();
        Prefers.put("output_render", Math.clamp(render, RENDER_SURFACE, RENDER_TEXTURE));
        if (PlayerSetting.isExo() && isTunnel() && getRender() == RENDER_TEXTURE) putTunnel(false);
        // 渲染面变化会翻转 isTunnelingEnabled，通知运行时同步选择器
        if (previous != getRender()) notifyTunnelListeners();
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
        boolean changed = isTunnel() != tunnel;
        Prefers.put("output_tunnel", tunnel);
        if (tunnel) {
            putRender(RENDER_SURFACE);
            // 与 HDR 转 SDR 互斥（见 VideoSetting.putHdrToSdrEnabled）：开隧道自动关转换
            VideoSetting.putHdrToSdrEnabled(false);
        }
        if (changed) notifyTunnelListeners();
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

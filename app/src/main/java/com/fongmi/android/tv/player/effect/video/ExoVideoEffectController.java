package com.fongmi.android.tv.player.effect.video;

import androidx.media3.common.ColorInfo;
import androidx.media3.common.Effect;
import androidx.media3.effect.Brightness;
import androidx.media3.effect.ColorConversion;
import androidx.media3.effect.Contrast;
import androidx.media3.effect.HslAdjustment;
import androidx.media3.effect.RgbAdjustment;
import androidx.media3.exoplayer.ExoPlayer;

import java.util.ArrayList;
import java.util.List;

/**
 * 视频效果（官方 media3-effect 实现）：
 * 饱和度/色调 → HslAdjustment，对比度 → Contrast，亮度 → Brightness，色温 → RgbAdjustment。
 * 伽马、锐度、暗部提升、阈值在官方效果框架中没有等价物，已摘除（设置项保留但不生效）。
 * HDR 转 SDR（实验）：效果链末尾追加官方 ColorConversion 输出 BT.709 sRGB，
 * HDR（PQ/HLG）输入由管线色调映射到 SDR；仅调用方确认当前为 HDR 格式时传入。
 */
public final class ExoVideoEffectController {

    private boolean configured;
    private String appliedSignature;

    public void apply(ExoPlayer player, VideoEffectProfile profile, boolean hdrToSdr) {
        if (profile.isNoOp() && !hdrToSdr) {
            clear(player);
            return;
        }
        List<Effect> effects = new ArrayList<>();
        if (!profile.isColorNoOp()) {
            if (profile.getContrast() != 1.0f) effects.add(new Contrast(Math.clamp(profile.getContrast() - 1.0f, -1.0f, 1.0f)));
            if (profile.getBrightness() != 0.0f) effects.add(new Brightness(profile.getBrightness()));
            if (profile.redGain() != 1.0f || profile.blueGain() != 1.0f) effects.add(new RgbAdjustment.Builder().setRedScale(profile.redGain()).setGreenScale(1.0f).setBlueScale(profile.blueGain()).build());
        }
        if (profile.getSaturation() != 1.0f || profile.getHue() != 0.0f) {
            effects.add(new HslAdjustment.Builder().adjustSaturation((profile.getSaturation() - 1.0f) * 100.0f).adjustHue(profile.getHue()).build());
        }
        if (hdrToSdr) effects.add(ColorConversion.create(ColorInfo.SRGB_BT709_FULL));
        if (effects.isEmpty()) {
            clear(player);
            return;
        }
        // 效果没变不重复 setVideoEffects：每次调用都强制 GL 管线重新配置，
        // 引擎切换/轨道变化密集时撞上帧处理会报 VIDEO_FRAME_PROCESSING_FAILED
        String signature = hdrToSdr + "/" + profile.getContrast() + "/" + profile.getBrightness() + "/" + profile.redGain() + "/" + profile.blueGain() + "/" + profile.getSaturation() + "/" + profile.getHue();
        if (configured && signature.equals(appliedSignature)) return;
        player.setVideoEffects(effects);
        configured = true;
        appliedSignature = signature;
    }

    public void clear(ExoPlayer player) {
        if (!configured) return;
        player.setVideoEffects(List.of());
        configured = false;
        appliedSignature = null;
    }
}

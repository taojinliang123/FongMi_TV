package com.fongmi.android.tv.player.effect.video;

import androidx.media3.common.Effect;
import androidx.media3.effect.Brightness;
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
 */
public final class ExoVideoEffectController {

    private boolean configured;

    public void apply(ExoPlayer player, VideoEffectProfile profile) {
        if (profile.isNoOp()) {
            clear(player);
            return;
        }
        List<Effect> effects = new ArrayList<>();
        if (!profile.isColorNoOp()) {
            if (profile.getContrast() != 1.0f) effects.add(new Contrast(profile.getContrast()));
            if (profile.getBrightness() != 0.0f) effects.add(new Brightness(profile.getBrightness()));
            if (profile.redGain() != 1.0f || profile.blueGain() != 1.0f) effects.add(new RgbAdjustment.Builder().setRedScale(profile.redGain()).setGreenScale(1.0f).setBlueScale(profile.blueGain()).build());
        }
        if (profile.getSaturation() != 1.0f || profile.getHue() != 0.0f) {
            effects.add(new HslAdjustment.Builder().adjustSaturation((profile.getSaturation() - 1.0f) * 100.0f).adjustHue(profile.getHue()).build());
        }
        if (effects.isEmpty()) {
            clear(player);
            return;
        }
        player.setVideoEffects(effects);
        configured = true;
    }

    public void clear(ExoPlayer player) {
        if (!configured) return;
        player.setVideoEffects(List.of());
        configured = false;
    }
}

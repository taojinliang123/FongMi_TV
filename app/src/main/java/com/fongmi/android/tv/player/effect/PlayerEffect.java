package com.fongmi.android.tv.player.effect;

import com.fongmi.android.tv.R;
import com.fongmi.android.tv.player.effect.audio.AudioEffectBands;

import androidx.annotation.Nullable;

import java.util.List;

public interface PlayerEffect {

    PlayerEffect NONE = new PlayerEffect() {
    };

    default boolean supportsVideoEffect() {
        return false;
    }

    // HDR 转 SDR 单独判定：隧道模式下画质效果整体不可用，但开转换会自动关隧道，故隧道不挡此开关；
    // FFmpeg 扩展渲染器 / DRM 下转换本身不生效，仍不可选
    default boolean supportsHdrToSdr() {
        return supportsVideoEffect();
    }

    // HDR 转 SDR 灰掉原因（高级页显示，多因并列）；可用时返回空表
    default List<Integer> getHdrToSdrErrors() {
        return supportsHdrToSdr() ? List.of() : List.of(R.string.error_hdr_to_sdr_unsupported);
    }

    // 开关已开且当前视频确为 HDR、转换实际会挂（不计对比预览原画状态）：对比预览可用性判定
    default boolean hasHdrToSdrContent() {
        return false;
    }

    // 开关已开、梯子含 HDR 变体但当前已选 SDR 变体（转换无事可做）：面板提示用
    default boolean isSdrVariantSelected() {
        return false;
    }

    // 画质设置灰掉原因（多因并列）；可用时返回空表
    default List<Integer> getVideoEffectErrors() {
        return supportsVideoEffect() ? List.of() : List.of(R.string.error_video_effect_unsupported);
    }

    // 当前实际视频解码器名（面板灰掉原因附带）；未知返回 null
    @Nullable
    default String getVideoDecoderName() {
        return null;
    }

    default boolean supportsVideoSharpness() {
        return true;
    }

    default void applyVideoEffect() {
    }

    default void previewVideoEffect(boolean original) {
    }

    default boolean supportsAudioEffect() {
        return false;
    }

    default AudioEffectBands getAudioEffectBands() {
        return AudioEffectBands.EMPTY;
    }

    default int getAudioEffectError() {
        return R.string.error_audio_effect_unsupported;
    }

    default void applyAudioEffect() {
    }

    default void previewAudioEffect(boolean original) {
    }

    default boolean supportsSkipSilence() {
        return false;
    }

    default void setSkipSilenceEnabled(boolean enabled) {
    }
}

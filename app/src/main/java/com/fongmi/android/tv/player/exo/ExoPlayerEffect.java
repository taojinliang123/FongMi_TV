package com.fongmi.android.tv.player.exo;

import androidx.media3.common.C;
import androidx.media3.common.Format;
import androidx.media3.common.audio.AudioProcessor;
import androidx.media3.exoplayer.ExoPlayer;

import com.fongmi.android.tv.R;
import com.fongmi.android.tv.player.effect.PlayerEffect;
import com.fongmi.android.tv.player.effect.audio.AudioEffectBands;
import com.fongmi.android.tv.player.effect.audio.ExoAudioEffectController;
import com.fongmi.android.tv.player.effect.video.ExoVideoEffectController;
import com.fongmi.android.tv.player.effect.video.VideoEffectProfile;
import com.fongmi.android.tv.setting.VideoSetting;

/**
 * Exo 效果门面（官方 API）。原定制版的 getVideoEffectsSupport/getAudioProcessingSupport 查询不存在于
 * 官方 Media3：视频效果改为默认可用（setVideoEffects 由官方管线处理），音频效果以系统 Equalizer
 * 应用结果为准（失败后标记 audioEffectFailed 并回报错误文案）。
 */
public final class ExoPlayerEffect implements PlayerEffect {

    private final ExoAudioEffectController audioEffectController;
    private final ExoVideoEffectController videoEffectController;

    private boolean previewVideoEffect;
    private boolean previewAudioEffect;
    private boolean audioEffectFailed;
    private ExoPlayer player;

    public ExoPlayerEffect() {
        this.audioEffectController = new ExoAudioEffectController();
        this.videoEffectController = new ExoVideoEffectController();
    }

    public AudioProcessor getAudioProcessor() {
        return audioEffectController.getProcessor();
    }

    public void setPlayer(ExoPlayer player) {
        this.player = player;
        // 不要无条件 setVideoEffects(空)：会激活 GL 视频管线，引擎切换后建 EGL surface 失败；
        // 只在真有效果时由 applyVideoEffect 设置
    }

    public void release() {
        audioEffectController.release();
    }

    @Override
    public boolean supportsVideoEffect() {
        return player != null;
    }

    @Override
    public boolean supportsVideoSharpness() {
        // 官方 media3-effect 无锐化效果，VideoEffectProfile 的 sharpness 不生效。
        return false;
    }

    @Override
    public int getVideoEffectError() {
        return player == null ? R.string.error_video_effect_unsupported : 0;
    }

    @Override
    public void applyVideoEffect() {
        if (player == null) return;
        if (supportsVideoEffect()) videoEffectController.apply(player, getVideoProfile(), isHdrToSdrActive());
        else videoEffectController.clear(player);
    }

    @Override
    public void previewVideoEffect(boolean original) {
        if (previewVideoEffect == original) return;
        previewVideoEffect = original;
        applyVideoEffect();
    }

    @Override
    public boolean supportsAudioEffect() {
        return player != null && !audioEffectFailed;
    }

    @Override
    public AudioEffectBands getAudioEffectBands() {
        return AudioEffectBands.STANDARD;
    }

    @Override
    public int getAudioEffectError() {
        if (player == null) return R.string.error_audio_effect_unsupported;
        return audioEffectFailed ? R.string.error_audio_effect_apply : 0;
    }

    @Override
    public void applyAudioEffect() {
        if (player == null) return;
        audioEffectFailed = !audioEffectController.apply(player, previewAudioEffect);
    }

    public void clearAudioEffect() {
        audioEffectController.release();
        audioEffectFailed = false;
    }

    @Override
    public void previewAudioEffect(boolean original) {
        if (previewAudioEffect == original) return;
        previewAudioEffect = original;
        applyAudioEffect();
    }

    @Override
    public boolean supportsSkipSilence() {
        return player != null;
    }

    @Override
    public void setSkipSilenceEnabled(boolean enabled) {
        if (player != null) player.setSkipSilenceEnabled(enabled);
    }

    // 实验开关开且当前视频确为 HDR（PQ/HLG）才挂转换，SDR 不白走 GL 管线；
    // 轨道变化时会重新 apply，格式晚到也能补挂。预览原画时不转换。
    private boolean isHdrToSdrActive() {
        if (previewVideoEffect || !VideoSetting.isHdrToSdrEnabled()) return false;
        Format format = player.getVideoFormat();
        if (format == null || format.colorInfo == null) return false;
        int transfer = format.colorInfo.colorTransfer;
        return transfer == C.COLOR_TRANSFER_ST2084 || transfer == C.COLOR_TRANSFER_HLG;
    }

    private VideoEffectProfile getVideoProfile() {
        return previewVideoEffect ? VideoEffectProfile.off() : VideoSetting.getAppliedProfile();
    }
}

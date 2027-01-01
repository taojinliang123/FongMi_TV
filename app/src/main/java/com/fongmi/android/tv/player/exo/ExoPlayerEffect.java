package com.fongmi.android.tv.player.exo;

import androidx.annotation.Nullable;
import androidx.media3.common.C;
import androidx.media3.common.Format;
import androidx.media3.common.MediaItem;
import androidx.media3.common.Tracks;
import androidx.media3.common.audio.AudioProcessor;
import androidx.media3.exoplayer.ExoPlayer;

import com.fongmi.android.tv.R;
import com.fongmi.android.tv.player.effect.PlayerEffect;
import com.fongmi.android.tv.player.effect.audio.AudioEffectBands;
import com.fongmi.android.tv.player.effect.audio.ExoAudioEffectController;
import com.fongmi.android.tv.player.effect.video.ExoVideoEffectController;
import com.fongmi.android.tv.player.effect.video.VideoEffectProfile;
import com.fongmi.android.tv.setting.OutputSetting;
import com.fongmi.android.tv.setting.VideoSetting;

import java.util.ArrayList;
import java.util.List;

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
    // 实际视频解码器状态（AnalyticsListener 回报）：FFmpeg 扩展渲染器 / 安全解码器下视频效果不生效
    private int ffmpegDecoderCount;
    private int secureDecoderCount;
    @Nullable private Format videoInputFormat;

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

    public void onVideoDecoderInitialized(String decoderName) {
        if (isFfmpegDecoder(decoderName)) ffmpegDecoderCount++;
        if (isSecureDecoder(decoderName)) secureDecoderCount++;
        applyVideoEffect();
    }

    public void onVideoDecoderReleased(String decoderName) {
        if (isFfmpegDecoder(decoderName)) ffmpegDecoderCount = Math.max(0, ffmpegDecoderCount - 1);
        if (isSecureDecoder(decoderName)) secureDecoderCount = Math.max(0, secureDecoderCount - 1);
        applyVideoEffect();
    }

    // 解码器输入格式晚到（容器没带 colorInfo、轨道变化后才确知）时补挂 HDR 转换
    public void onVideoInputFormatChanged(@Nullable Format format) {
        videoInputFormat = format;
        applyVideoEffect();
    }

    public void resetInputFormat() {
        videoInputFormat = null;
    }

    private static boolean isFfmpegDecoder(String decoderName) {
        return decoderName != null && decoderName.startsWith("ffmpeg");
    }

    private static boolean isSecureDecoder(String decoderName) {
        return decoderName != null && decoderName.contains(".secure");
    }

    // 官方限制：视频效果只走默认 MediaCodecVideoRenderer，扩展渲染器（FFmpeg 软解）与
    // DRM 内容不生效；隧道直通绕过 GL 管线同样不生效。软件 MediaCodec 仍是默认渲染器，不在此列
    @Override
    public boolean supportsVideoEffect() {
        return supportsHdrToSdr() && !OutputSetting.isTunnelingEnabled();
    }

    @Override
    public boolean supportsHdrToSdr() {
        return player != null && ffmpegDecoderCount == 0 && !isDrmContent();
    }

    @Override
    public boolean supportsVideoSharpness() {
        // 官方 media3-effect 无锐化效果，VideoEffectProfile 的 sharpness 不生效。
        return false;
    }

    @Override
    public int getVideoEffectError() {
        if (supportsVideoEffect()) return 0;
        if (player != null && isDrmContent()) return R.string.error_video_effect_drm;
        if (player != null && ffmpegDecoderCount > 0) return R.string.error_video_effect_ffmpeg;
        if (player != null && OutputSetting.isTunnelingEnabled()) return R.string.error_video_effect_tunnel;
        return R.string.error_video_effect_unsupported;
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

    // 实验开关开且当前视频确为 HDR 才挂转换，SDR 不白走 GL 管线；预览原画时不转换。
    // 判定汇集解码器输入格式、当前视频格式与已选视频轨格式，任一确知 HDR 即挂；
    // 轨道/输入格式/解码器/首帧变化都会重新 apply，格式晚到也能补挂
    private boolean isHdrToSdrActive() {
        if (previewVideoEffect || !VideoSetting.isHdrToSdrEnabled()) return false;
        if (!supportsHdrToSdr() || OutputSetting.isTunnelingEnabled()) return false;
        for (Format format : candidateVideoFormats()) if (isHdrFormat(format)) return true;
        return false;
    }

    private static boolean isHdrFormat(@Nullable Format format) {
        if (format == null) return false;
        if ("video/dolby-vision".equals(format.sampleMimeType)) return true;
        if (format.codecs != null && (format.codecs.contains("dvhe.") || format.codecs.contains("dvh1."))) return true;
        if (format.colorInfo == null) return false;
        if (format.colorInfo.hdrStaticInfo != null) return true;
        int transfer = format.colorInfo.colorTransfer;
        return transfer == C.COLOR_TRANSFER_ST2084 || transfer == C.COLOR_TRANSFER_HLG;
    }

    private boolean isDrmContent() {
        if (secureDecoderCount > 0) return true;
        MediaItem item = player.getCurrentMediaItem();
        if (item != null && item.localConfiguration != null && item.localConfiguration.drmConfiguration != null) return true;
        for (Format format : candidateVideoFormats()) if (format.drmInitData != null) return true;
        return false;
    }

    private List<Format> candidateVideoFormats() {
        List<Format> formats = new ArrayList<>(3);
        if (videoInputFormat != null) formats.add(videoInputFormat);
        Format videoFormat = player.getVideoFormat();
        if (videoFormat != null) formats.add(videoFormat);
        for (Tracks.Group group : player.getCurrentTracks().getGroups()) {
            if (group.getType() != C.TRACK_TYPE_VIDEO) continue;
            for (int i = 0; i < group.length; i++) if (group.isTrackSelected(i)) formats.add(group.getTrackFormat(i));
        }
        return formats;
    }

    private VideoEffectProfile getVideoProfile() {
        return previewVideoEffect ? VideoEffectProfile.off() : VideoSetting.getAppliedProfile();
    }
}

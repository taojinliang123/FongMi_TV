package com.fongmi.android.tv.player.exo;

import androidx.annotation.Nullable;
import androidx.media3.common.C;
import androidx.media3.common.Format;
import androidx.media3.common.MediaItem;
import androidx.media3.common.Tracks;
import androidx.media3.common.audio.AudioProcessor;
import androidx.media3.exoplayer.ExoPlayer;
import androidx.media3.exoplayer.mediacodec.MediaCodecUtil;

import com.fongmi.android.tv.R;
import com.fongmi.android.tv.player.effect.PlayerEffect;
import com.fongmi.android.tv.player.effect.audio.AudioEffectBands;
import com.fongmi.android.tv.player.effect.audio.ExoAudioEffectController;
import com.fongmi.android.tv.player.effect.video.ExoVideoEffectController;
import com.fongmi.android.tv.player.effect.video.VideoEffectProfile;
import com.fongmi.android.tv.setting.OutputSetting;
import com.fongmi.android.tv.setting.VideoSetting;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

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
    private int drmSessionCount;
    @Nullable private Format videoInputFormat;
    // 解码器/DRM/输入格式变化通知（画质面板刷新灰度与勾选）；引擎释放时清除
    @Nullable private Runnable videoEffectListener;
    // 编码是否有平台解码器（设备属性，缓存）：起播缓冲期解码器未初始化时预判是否落 FFmpeg 扩展渲染器
    private final Map<String, Boolean> platformDecoderCache = new HashMap<>();

    public ExoPlayerEffect() {
        this.audioEffectController = new ExoAudioEffectController();
        this.videoEffectController = new ExoVideoEffectController();
    }

    public AudioProcessor getAudioProcessor() {
        return audioEffectController.getProcessor();
    }

    public void setVideoEffectListener(@Nullable Runnable listener) {
        videoEffectListener = listener;
    }

    private void notifyVideoEffectChanged() {
        if (videoEffectListener != null) videoEffectListener.run();
    }

    public void setPlayer(ExoPlayer player) {
        this.player = player;
        ffmpegDecoderCount = 0;
        secureDecoderCount = 0;
        drmSessionCount = 0;
        videoInputFormat = null;
        // 不要无条件 setVideoEffects(空)：会激活 GL 视频管线，引擎切换后建 EGL surface 失败；
        // 只在真有效果时由 applyVideoEffect 设置
    }

    public void release() {
        audioEffectController.release();
        player = null;
        ffmpegDecoderCount = 0;
        secureDecoderCount = 0;
        drmSessionCount = 0;
        videoInputFormat = null;
        previewVideoEffect = false;
        audioEffectFailed = false;
        videoEffectListener = null;
    }

    public void onVideoDecoderInitialized(String decoderName) {
        if (isFfmpegDecoder(decoderName)) ffmpegDecoderCount++;
        if (isSecureDecoder(decoderName)) secureDecoderCount++;
        applyVideoEffect();
        notifyVideoEffectChanged();
    }

    public void onVideoDecoderReleased(String decoderName) {
        if (isFfmpegDecoder(decoderName)) ffmpegDecoderCount = Math.max(0, ffmpegDecoderCount - 1);
        if (isSecureDecoder(decoderName)) secureDecoderCount = Math.max(0, secureDecoderCount - 1);
        // 释放瞬间不立即重挂效果：新解码器/渲染面未就绪时 setVideoEffects 有 EGL 风险，
        // 等初始化/首帧/输入格式事件再 apply（签名缓存防重复）；此处只通知面板刷新灰度
        notifyVideoEffectChanged();
    }

    // 解码器输入格式晚到（容器没带 colorInfo、轨道变化后才确知）时补挂 HDR 转换
    public void onVideoInputFormatChanged(@Nullable Format format) {
        videoInputFormat = format;
        applyVideoEffect();
        notifyVideoEffectChanged();
    }

    // 实际 DRM 会话（软件级 Widevine 解码器名不带 .secure 时靠此识别）
    public void onDrmSessionAcquired() {
        drmSessionCount++;
        applyVideoEffect();
        notifyVideoEffectChanged();
    }

    public void onDrmSessionReleased() {
        drmSessionCount = Math.max(0, drmSessionCount - 1);
        // 同解码器释放：不立即重挂，等后续初始化/轨道/首帧事件；只通知面板刷新灰度
        notifyVideoEffectChanged();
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
        return player != null && !isFfmpegDecoding() && !isDrmContent();
    }

    @Override
    public int getHdrToSdrError() {
        if (supportsHdrToSdr()) return 0;
        if (player != null && isDrmContent()) return R.string.error_hdr_to_sdr_drm;
        if (player != null && isFfmpegDecoding()) return R.string.error_hdr_to_sdr_ffmpeg;
        return R.string.error_hdr_to_sdr_unsupported;
    }

    // 实际已用 FFmpeg 扩展渲染器，或解码器尚未初始化（起播缓冲/预载消费间隙）但已选视频轨
    // 编码无平台解码器、必然落扩展渲染器时，都按 FFmpeg 软解判定，不等初始化事件才灰
    private boolean isFfmpegDecoding() {
        if (ffmpegDecoderCount > 0) return true;
        for (Format format : candidateVideoFormats()) {
            String mime = format.sampleMimeType;
            if (mime == null || !mime.startsWith("video/")) continue;
            if (hasPlatformDecoder(mime)) continue;
            // 杜比视界无专用解码器时仍可能走 HEVC 平台解码（基础层），不误判 FFmpeg
            if ("video/dolby-vision".equals(mime) && hasPlatformDecoder("video/hevc")) continue;
            return true;
        }
        return false;
    }

    private boolean hasPlatformDecoder(String mime) {
        Boolean cached = platformDecoderCache.get(mime);
        if (cached != null) return cached;
        boolean has;
        try {
            has = !MediaCodecUtil.getDecoderInfos(mime, false, false).isEmpty();
        } catch (MediaCodecUtil.DecoderQueryException e) {
            has = true; // 查询失败不误灰，等实际解码器初始化事件判定
        }
        platformDecoderCache.put(mime, has);
        return has;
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
        if (player != null && isFfmpegDecoding()) return R.string.error_video_effect_ffmpeg;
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
        return !previewVideoEffect && hasHdrToSdrContent();
    }

    @Override
    public boolean hasHdrToSdrContent() {
        if (!VideoSetting.isHdrToSdrEnabled()) return false;
        if (!supportsHdrToSdr() || OutputSetting.isTunnelingEnabled()) return false;
        for (Format format : candidateVideoFormats()) if (isHdrFormat(format)) return true;
        return false;
    }

    private static boolean isHdrFormat(@Nullable Format format) {
        if (format == null) return false;
        if ("video/dolby-vision".equals(format.sampleMimeType)) return true;
        if (format.codecs != null && (format.codecs.contains("dvhe.") || format.codecs.contains("dvh1."))) return true;
        if (format.colorInfo == null) return false;
        int transfer = format.colorInfo.colorTransfer;
        if (transfer == C.COLOR_TRANSFER_ST2084 || transfer == C.COLOR_TRANSFER_HLG) return true;
        // 静态元数据单独存在不算 HDR（SDR 也可能带）：需配合 BT.2020 色域才判定
        return format.colorInfo.hdrStaticInfo != null && format.colorInfo.colorSpace == C.COLOR_SPACE_BT2020;
    }

    // DRM 按实际证据判定，无证据不灰：安全解码器 / 已获取 DRM 会话 / 样本确为加密（cryptoType）。
    // drmInitData 单独存在只是清单带保护描述，样本未加密（如清流）时效果照常生效，不灰；
    // 已配置 DRM 会话时与 init data 互证，或格式尚未确知（起播缓冲）时保守判定，
    // 已确知清流格式（cryptoType 为 NONE 且无 init data）则不灰
    private boolean isDrmContent() {
        if (secureDecoderCount > 0 || drmSessionCount > 0) return true;
        List<Format> formats = candidateVideoFormats();
        boolean hasDrmInitData = false;
        for (Format format : formats) {
            if (format.cryptoType != C.CRYPTO_TYPE_NONE) return true;
            if (format.drmInitData != null) hasDrmInitData = true;
        }
        MediaItem item = player.getCurrentMediaItem();
        boolean drmConfigured = item != null && item.localConfiguration != null && item.localConfiguration.drmConfiguration != null;
        if (!drmConfigured) return false;
        return hasDrmInitData || formats.isEmpty();
    }

    private List<Format> candidateVideoFormats() {
        List<Format> formats = new ArrayList<>(3);
        if (player == null) return formats;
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

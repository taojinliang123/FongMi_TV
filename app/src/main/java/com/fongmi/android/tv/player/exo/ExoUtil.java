package com.fongmi.android.tv.player.exo;

import android.content.Context;
import android.os.Bundle;

import androidx.annotation.Nullable;
import androidx.media3.common.AudioAttributes;
import androidx.media3.common.MediaItem;
import androidx.media3.common.MimeTypes;
import androidx.media3.common.audio.AudioProcessor;
import androidx.media3.exoplayer.DefaultLoadControl;
import androidx.media3.exoplayer.DefaultRenderersFactory;
import androidx.media3.exoplayer.ExoPlayer;
import androidx.media3.exoplayer.LoadControl;
import androidx.media3.exoplayer.analytics.PlayerId;
import androidx.media3.exoplayer.audio.AudioSink;
import androidx.media3.exoplayer.audio.DefaultAudioSink;
import androidx.media3.exoplayer.mediacodec.MediaCodecInfo;
import androidx.media3.exoplayer.mediacodec.MediaCodecSelector;
import androidx.media3.exoplayer.mediacodec.MediaCodecUtil;
import androidx.media3.exoplayer.source.preload.DefaultPreloadManager;
import androidx.media3.exoplayer.trackselection.DefaultTrackSelector;

import com.fongmi.android.tv.App;
import com.fongmi.android.tv.player.DecodeMode;
import com.fongmi.android.tv.player.track.LangUtil;
import com.fongmi.android.tv.setting.OutputSetting;
import com.fongmi.android.tv.setting.PlayerSetting;
import com.fongmi.android.tv.setting.SpeedSetting;
import com.github.catvod.utils.Auth;

import io.github.anilbeesetti.nextlib.media3ext.ffdecoder.NextRenderersFactory;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.stream.Collectors;

public final class ExoUtil {

    public static ExoPlayer buildPlayer(DefaultPreloadManager.Builder preloadManagerBuilder) {
        ExoPlayer.Builder playerBuilder = new ExoPlayer.Builder(App.get()).setSkipSilenceEnabled(SpeedSetting.isSkipSilence());
        ExoPlayer player = preloadManagerBuilder.buildExoPlayer(playerBuilder);
        player.setAudioAttributes(AudioAttributes.DEFAULT, true);
        player.setHandleAudioBecomingNoisy(true);
        player.setPlayWhenReady(true);
        return player;
    }

    static LoadControl buildLoadControl(int maxPreloadBufferBytes) {
        int buffer = PlayerSetting.getBuffer();
        return new DefaultLoadControl.Builder()
                .setBufferDurationsMsForStreaming(DefaultLoadControl.DEFAULT_MIN_BUFFER_MS * buffer, DefaultLoadControl.DEFAULT_MAX_BUFFER_MS * buffer, DefaultLoadControl.DEFAULT_BUFFER_FOR_PLAYBACK_MS, DefaultLoadControl.DEFAULT_BUFFER_FOR_PLAYBACK_AFTER_REBUFFER_MS)
                .setBufferDurationsMsForLocalPlayback(DefaultLoadControl.DEFAULT_MIN_BUFFER_FOR_LOCAL_PLAYBACK_MS * buffer, DefaultLoadControl.DEFAULT_MAX_BUFFER_FOR_LOCAL_PLAYBACK_MS * buffer, DefaultLoadControl.DEFAULT_BUFFER_FOR_PLAYBACK_FOR_LOCAL_PLAYBACK_MS, DefaultLoadControl.DEFAULT_BUFFER_FOR_PLAYBACK_AFTER_REBUFFER_FOR_LOCAL_PLAYBACK_MS)
                .setPlayerTargetBufferBytes(PlayerId.PRELOAD.name, maxPreloadBufferBytes)
                .build();
    }

    public static Map<String, String> extractHeaders(MediaItem item) {
        Bundle extras = item.requestMetadata.extras;
        if (extras == null) return new HashMap<>();
        return extras.keySet().stream().filter(key -> extras.getString(key) != null).collect(Collectors.toMap(key -> key, extras::getString));
    }

    public static Auth.Context extractAuth(MediaItem item) {
        return item.localConfiguration != null && item.localConfiguration.tag instanceof Auth.Context auth ? auth : null;
    }

    static void configureTrackSelector(DefaultTrackSelector trackSelector) {
        DefaultTrackSelector.Parameters.Builder builder = trackSelector.buildUponParameters();
        if (OutputSetting.isPreferAAC()) builder.setPreferredAudioMimeType(MimeTypes.AUDIO_AAC);
        builder.setPreferredTextLanguages(LangUtil.getPreferredTextLanguages());
        builder.setTunnelingEnabled(OutputSetting.isTunnelingEnabled());
        builder.setForceHighestSupportedBitrate(true);
        trackSelector.setParameters(builder.build());
    }

    static DefaultRenderersFactory buildRenderersFactory() {
        return buildRenderersFactory(null, DecodeMode.AUTO, DecodeMode.AUTO, false);
    }

    /**
     * NextLib 的 NextRenderersFactory（继承官方 DefaultRenderersFactory）+ 按解码模式过滤的 MediaCodecSelector：
     * HARDWARE 只选硬件解码器（无可用时回退默认列表），SOFTWARE/FFMPEG 只选软件解码器（同上），
     * AUTO 用默认选择。FFmpeg 软解由 NextLib 扩展渲染器提供（扩展模式 ON，平台解码不支持时兜底）。
     * 原定制版的运动补偿、音频直通与 DV 策略开关仍无等价物。
     */
    static DefaultRenderersFactory buildRenderersFactory(@Nullable AudioProcessor audioProcessor, DecodeMode audioMode, DecodeMode videoMode, boolean decoderPrewarmingEnabled) {
        return new ExoRenderersFactory(audioProcessor, audioMode, videoMode).experimentalSetEnableMediaCodecVideoRendererPrewarming(decoderPrewarmingEnabled);
    }

    private static AudioSink buildAudioSink(Context context, boolean enableFloatOutput, boolean enableAudioOutputPlaybackParams, @Nullable AudioProcessor audioProcessor) {
        DefaultAudioSink.Builder builder = new DefaultAudioSink.Builder(context).setEnableFloatOutput(enableFloatOutput).setEnableAudioOutputPlaybackParameters(enableAudioOutputPlaybackParams);
        if (audioProcessor != null) builder.setAudioProcessors(new AudioProcessor[]{audioProcessor});
        return builder.build();
    }

    private static DecodeMode effectiveMode(DecodeMode mode) {
        return mode == DecodeMode.FFMPEG ? DecodeMode.SOFTWARE : mode;
    }

    private static final class ModeMediaCodecSelector implements MediaCodecSelector {

        private final DecodeMode audioMode;
        private final DecodeMode videoMode;

        private ModeMediaCodecSelector(DecodeMode audioMode, DecodeMode videoMode) {
            this.audioMode = audioMode;
            this.videoMode = videoMode;
        }

        @Override
        public List<MediaCodecInfo> getDecoderInfos(String mimeType, boolean requiresSecureDecoder, boolean requiresTunnelingDecoder) throws MediaCodecUtil.DecoderQueryException {
            List<MediaCodecInfo> infos = MediaCodecSelector.DEFAULT.getDecoderInfos(mimeType, requiresSecureDecoder, requiresTunnelingDecoder);
            DecodeMode mode = effectiveMode(MimeTypes.isVideo(mimeType) ? videoMode : MimeTypes.isAudio(mimeType) ? audioMode : DecodeMode.AUTO);
            if (mode != DecodeMode.HARDWARE && mode != DecodeMode.SOFTWARE) return infos;
            boolean wantHardware = mode == DecodeMode.HARDWARE;
            List<MediaCodecInfo> filtered = new ArrayList<>();
            for (MediaCodecInfo info : infos) if (info.hardwareAccelerated == wantHardware) filtered.add(info);
            return filtered.isEmpty() ? infos : filtered;
        }
    }

    private static final class ExoRenderersFactory extends NextRenderersFactory {

        @Nullable private final AudioProcessor audioProcessor;

        private ExoRenderersFactory(@Nullable AudioProcessor audioProcessor, DecodeMode audioMode, DecodeMode videoMode) {
            super(App.get());
            this.audioProcessor = audioProcessor;
            setEnableDecoderFallback(true);
            // NextLib 的 FFmpeg 扩展渲染器以普通优先级加入：平台解码器不支持的编码自动落到 FFmpeg 软解
            setExtensionRendererMode(EXTENSION_RENDERER_MODE_ON);
            setMediaCodecSelector(new ModeMediaCodecSelector(audioMode, videoMode));
        }

        @Override
        protected AudioSink buildAudioSink(Context context, boolean enableFloatOutput, boolean enableAudioOutputPlaybackParams) {
            return ExoUtil.buildAudioSink(context, enableFloatOutput, enableAudioOutputPlaybackParams, audioProcessor);
        }
    }
}

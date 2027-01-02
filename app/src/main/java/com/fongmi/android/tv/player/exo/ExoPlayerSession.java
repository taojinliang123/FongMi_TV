package com.fongmi.android.tv.player.exo;

import android.util.Log;

import androidx.annotation.NonNull;
import androidx.annotation.Nullable;
import androidx.media3.common.C;
import androidx.media3.common.MediaItem;
import androidx.media3.common.TrackSelectionOverride;
import androidx.media3.common.audio.AudioProcessor;
import androidx.media3.exoplayer.ExoPlayer;
import androidx.media3.exoplayer.source.MediaSource;
import androidx.media3.exoplayer.source.preload.DefaultPreloadManager;
import androidx.media3.exoplayer.source.preload.PreloadException;
import androidx.media3.exoplayer.source.preload.PreloadManagerListener;
import androidx.media3.exoplayer.trackselection.DefaultTrackSelector;
import androidx.media3.exoplayer.trackselection.TrackSelector;

import com.fongmi.android.tv.App;
import com.fongmi.android.tv.bean.Track;
import com.fongmi.android.tv.player.DecodeMode;
import com.fongmi.android.tv.player.ExoAudioFallback;
import com.fongmi.android.tv.player.track.TrackUtil;
import com.fongmi.android.tv.setting.DolbyVisionPolicy;
import com.fongmi.android.tv.setting.OutputSetting;
import com.fongmi.android.tv.setting.PlayerSetting;
import com.fongmi.android.tv.setting.PreloadSetting;

import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.atomic.AtomicReference;

/**
 * Exo 播放会话（官方 Media3 实现）。原定制版组件的替代关系：
 * 解码模式存于本类，构建 RenderersFactory 时经 MediaCodecSelector 生效，切换需重建播放器；
 * 集级音频偏好恢复 → 在轨道恢复时点经 Player 参数直接应用 Override；
 * libass 字幕会话 / 字幕台词 / 双字幕输出 → 已摘除（官方字幕路径）；
 * 运动补偿（插帧）→ 已摘除（原为定制功能）。
 */
final class ExoPlayerSession {

    private static final String TAG = ExoPlayerSession.class.getSimpleName();
    private static final int MAX_PRELOAD_BUFFER_BYTES = 64 * 1024 * 1024;
    private static final long PRELOAD_DURATION_MS = 10_000;

    private final DefaultPreloadManager preloadManager;
    private final AtomicReference<AudioPreloadPreference> preloadAudioPreference = new AtomicReference<>();
    private final List<ExoTrackSelector> trackSelectors = new ArrayList<>(2);
    private final boolean decoderPrewarmingEnabled;
    private final ExoPlayer player;

    private boolean live;
    private boolean audioPassThrough;
    private @DolbyVisionPolicy.Mode int dolbyVisionPolicy;
    private final DecodeMode appliedAudioMode;
    private final DecodeMode appliedVideoMode;
    private final int appliedBuffer;
    private final boolean appliedForceFfmpegAudio;

    @Nullable
    private PreloadRequest preloadRequest;

    ExoPlayerSession(AudioProcessor audioProcessor) {
        this.audioPassThrough = OutputSetting.isAudioPassThrough();
        this.dolbyVisionPolicy = OutputSetting.getDolbyVisionPolicy();
        this.decoderPrewarmingEnabled = PreloadSetting.shouldPrewarmDecoder();
        this.appliedAudioMode = PlayerSetting.getDecoderMode(PlayerSetting.ENGINE_EXO, C.TRACK_TYPE_AUDIO);
        this.appliedVideoMode = PlayerSetting.getDecoderMode(PlayerSetting.ENGINE_EXO, C.TRACK_TYPE_VIDEO);
        this.appliedBuffer = PlayerSetting.getBuffer();
        this.appliedForceFfmpegAudio = ExoAudioFallback.forceFfmpeg();
        DefaultPreloadManager.Builder builder = createPreloadManagerBuilder(audioProcessor);
        this.preloadManager = builder.build();
        this.preloadManager.addListener(new PreloadListener());
        this.player = ExoUtil.buildPlayer(builder);
    }

    ExoPlayer player() {
        return player;
    }

    boolean hasSettingsChanged() {
        return hasPlaybackSettingsChanged() || decoderPrewarmingEnabled != PreloadSetting.shouldPrewarmDecoder();
    }

    boolean hasPlaybackSettingsChanged() {
        return isTunnelingEnabled() != OutputSetting.isTunnelingEnabled()
                || audioPassThrough != OutputSetting.isAudioPassThrough()
                || dolbyVisionPolicy != OutputSetting.getDolbyVisionPolicy()
                || effective(appliedAudioMode) != effective(PlayerSetting.getDecoderMode(PlayerSetting.ENGINE_EXO, C.TRACK_TYPE_AUDIO))
                || effective(appliedVideoMode) != effective(PlayerSetting.getDecoderMode(PlayerSetting.ENGINE_EXO, C.TRACK_TYPE_VIDEO))
                || appliedBuffer != PlayerSetting.getBuffer()
                || appliedForceFfmpegAudio != ExoAudioFallback.forceFfmpeg();
    }

    void setDolbyVisionOutputPolicy(@DolbyVisionPolicy.Mode int policy) {
        // 官方 Media3 无 DV 输出策略 API：仅记录值用于变更检测，设置本身不生效
        dolbyVisionPolicy = policy;
    }

    void setAudioPassThrough(boolean enabled) {
        // 官方 Media3 无运行时音频直通开关：仅记录值，变更经重建流程处理（行为近似默认直通策略）
        audioPassThrough = enabled;
    }

    void setLive(boolean live) {
        this.live = live;
        for (ExoTrackSelector selector : trackSelectors) selector.setLive(live);
    }

    void setTunnelingEnabled(boolean enabled) {
        for (ExoTrackSelector selector : trackSelectors) selector.setParameters(selector.buildUponParameters().setTunnelingEnabled(enabled).build());
    }

    /**
     * HDR 转 SDR 开关变化后重跑视频轨选择：只失效主播放器的选择器，不动预载选择器
     * （预载中途重选变体会浪费已缓冲数据；下次预载选择时偏好按开关实时读取）。
     * 主选择器以参数对象与播放器当前参数同一实例识别，识别不到时全部刷新兜底。
     */
    void refreshVideoSelection() {
        boolean refreshed = false;
        for (ExoTrackSelector selector : trackSelectors) {
            if (selector.getParameters() == player.getTrackSelectionParameters()) {
                selector.refreshVideoSelection();
                refreshed = true;
            }
        }
        if (!refreshed) for (ExoTrackSelector selector : trackSelectors) selector.refreshVideoSelection();
    }

    boolean isTunnelingEnabled() {
        return ((DefaultTrackSelector.Parameters) player.getTrackSelectionParameters()).tunnelingEnabled;
    }

    private ExoTrackSelector createTrackSelector() {
        ExoTrackSelector selector = new ExoTrackSelector(App.get());
        selector.setLive(live);
        ExoUtil.configureTrackSelector(selector);
        trackSelectors.add(selector);
        return selector;
    }

    // 返回本会话实际构建的模式（非实时设置）：切模式后重建完成前，面板/判定
    // 都应按正在跑的渲染器集说话，不能按刚写下的设置误判
    @Nullable
    DecodeMode decoderMode(@C.TrackType int trackType) {
        return switch (trackType) {
            case C.TRACK_TYPE_AUDIO -> effective(appliedAudioMode);
            case C.TRACK_TYPE_VIDEO -> effective(appliedVideoMode);
            default -> null;
        };
    }

    void setDecoderMode(@C.TrackType int trackType, DecodeMode mode) {
        // 模式由 PlayerManager 持久化到 PlayerSetting；与已构建模式不一致时经 hasSettingsChanged 触发重建
        clearPreload();
    }

    private static DecodeMode effective(DecodeMode mode) {
        return mode == DecodeMode.FFMPEG ? DecodeMode.SOFTWARE : mode;
    }

    void preload(MediaItem mediaItem, long startPositionMs, Runnable onReady, Runnable onError) {
        PreloadRequest request = new PreloadRequest(mediaItem, Math.max(0, startPositionMs), onReady, onError);
        clearPreload();
        preloadAudioPreference.set(findAudioPreference(mediaItem));
        preloadRequest = request;
        preloadManager.add(request.mediaItem(), 0);
        preloadManager.invalidate();
    }

    void updatePreloadAudioPreference() {
        PreloadRequest request = preloadRequest;
        if (request == null) return;
        preloadAudioPreference.set(findAudioPreference(request.mediaItem()));
        preloadManager.invalidate();
        applyAudioPreference();
    }

    @Nullable
    private AudioPreloadPreference findAudioPreference(MediaItem mediaItem) {
        Track track = Track.find(mediaItem.mediaId).stream().filter(item -> item.getType() == C.TRACK_TYPE_AUDIO && !item.isSecondary()).findFirst().orElse(null);
        return track == null ? null : new AudioPreloadPreference(mediaItem.requestMetadata, track);
    }

    private void applyAudioPreference() {
        AudioPreloadPreference preference = preloadAudioPreference.get();
        if (preference == null || !preference.matches(player.getCurrentMediaItem())) return;
        TrackSelectionOverride override = TrackUtil.findRestorationOverride(player.getCurrentTracks(), preference.track());
        if (override == null) return;
        player.setTrackSelectionParameters(player.getTrackSelectionParameters().buildUpon().setOverrideForType(override).build());
        preloadAudioPreference.compareAndSet(preference, null);
    }

    @Nullable
    MediaSource usePreloadedMediaSource(MediaItem mediaItem) {
        PreloadRequest request = preloadRequest;
        if (request != null && mediaItem.equals(request.mediaItem())) return preloadManager.getMediaSource(request.mediaItem());
        clearPreload();
        return null;
    }

    MediaSource createMediaSource(MediaItem mediaItem) {
        MediaSource preloaded = usePreloadedMediaSource(mediaItem);
        return preloaded != null ? preloaded : ExoMediaSourceFactory.supplier().get().createMediaSource(mediaItem);
    }

    void clearPreload() {
        PreloadRequest request = preloadRequest;
        if (request == null) return;
        preloadRequest = null;
        preloadManager.remove(request.mediaItem());
    }

    void clearPreloadAudioPreference() {
        preloadAudioPreference.set(null);
    }

    void onTrackRestoreRequested() {
        applyAudioPreference();
    }

    void release() {
        preloadRequest = null;
        preloadManager.release();
        player.release();
    }

    long getPreloadStartPositionMs() {
        return preloadRequest == null ? 0 : preloadRequest.startPositionMs();
    }

    private DefaultPreloadManager.Builder createPreloadManagerBuilder(AudioProcessor audioProcessor) {
        TrackSelector.Factory trackSelectorFactory = context -> createTrackSelector();
        return new DefaultPreloadManager.Builder(App.get(), ignored -> DefaultPreloadManager.PreloadStatus.specifiedRangeLoaded(getPreloadStartPositionMs(), PRELOAD_DURATION_MS)).setMediaSourceFactorySupplier(ExoMediaSourceFactory.supplier()).setRenderersFactory(ExoUtil.buildRenderersFactory(audioProcessor, appliedAudioMode, appliedVideoMode, decoderPrewarmingEnabled)).setTrackSelectorFactory(trackSelectorFactory).setLoadControl(ExoUtil.buildLoadControl(MAX_PRELOAD_BUFFER_BYTES));
    }

    private final class PreloadListener implements PreloadManagerListener {

        @Override
        public void onCompleted(@NonNull MediaItem mediaItem) {
            PreloadRequest request = preloadRequest;
            if (request == null || !mediaItem.equals(request.mediaItem())) return;
            Log.d(TAG, "Preload ready");
            request.onReady().run();
        }

        @Override
        public void onError(PreloadException exception) {
            PreloadRequest request = preloadRequest;
            if (request == null || !exception.mediaItem.equals(request.mediaItem())) return;
            Log.w(TAG, "Preload failed", exception);
            clearPreload();
            request.onError().run();
        }
    }

    private record AudioPreloadPreference(MediaItem.RequestMetadata requestMetadata, Track track) {

        boolean matches(@Nullable MediaItem mediaItem) {
            return mediaItem != null && mediaItem.requestMetadata == requestMetadata;
        }
    }

    private record PreloadRequest(MediaItem mediaItem, long startPositionMs, Runnable onReady, Runnable onError) {
    }
}

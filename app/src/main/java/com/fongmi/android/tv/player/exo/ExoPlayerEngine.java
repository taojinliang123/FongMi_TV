package com.fongmi.android.tv.player.exo;

import android.util.Log;

import androidx.annotation.NonNull;
import androidx.annotation.Nullable;
import androidx.media3.common.AudioAttributes;
import androidx.media3.common.C;
import androidx.media3.common.Format;
import androidx.media3.common.MediaItem;
import androidx.media3.common.PlaybackException;
import androidx.media3.common.Player;
import androidx.media3.common.Timeline;
import androidx.media3.common.TrackSelectionOverride;
import androidx.media3.common.Tracks;
import androidx.media3.exoplayer.DecoderReuseEvaluation;
import androidx.media3.exoplayer.ExoPlaybackException;
import androidx.media3.exoplayer.ExoPlayer;
import androidx.media3.exoplayer.PlayerMessage;
import androidx.media3.exoplayer.trackselection.DefaultTrackSelector;
import androidx.media3.exoplayer.analytics.AnalyticsListener;
import androidx.media3.exoplayer.audio.AudioSink;
import androidx.media3.exoplayer.source.MediaSource;
import androidx.media3.exoplayer.util.EventLogger;
import androidx.media3.ui.PlayerView;

import com.fongmi.android.tv.App;
import com.fongmi.android.tv.player.DecodeMode;
import com.fongmi.android.tv.player.effect.PlayerEffect;
import com.fongmi.android.tv.player.engine.PlayerEngine;
import com.fongmi.android.tv.player.media.MediaItemFactory;
import com.fongmi.android.tv.player.media.PlaySpec;
import com.fongmi.android.tv.player.subtitle.SubtitleDelay;
import com.fongmi.android.tv.player.subtitle.SubtitleSelectionSnapshot;
import com.fongmi.android.tv.server.LogSession;
import com.fongmi.android.tv.setting.DolbyVisionPolicy;
import com.fongmi.android.tv.setting.OutputSetting;
import com.fongmi.android.tv.setting.VideoSetting;
import com.google.gson.JsonObject;

import java.util.List;

/**
 * Exo 引擎（官方 Media3）。原定制版组件的替代关系：
 * 光盘导航 → 已摘除，直接使用原始 ExoPlayer；
 * 片尾跳过 → 用官方 PlayerMessage 在 (时长-片尾) 处触发跳集/结束，时长不再被裁剪；
 * 预加载定位 → 用 Player.seekTo(index, positionMs)；
 * 字幕偏移 → 官方无此 API，仅在本类保存 SubtitleDelay 值（不生效）。
 */
public class ExoPlayerEngine implements PlayerEngine, AnalyticsListener {

    private static final int ENDING_MESSAGE_TYPE = 1;

    private final ExoErrorMessageProvider provider;
    private final ExoSubtitleController subtitles;
    private final ExoPlayerSession session;
    private final ExoPlayerEffect effect;
    private final ExoDiskPreload preload;
    private final ExoPlayer player;
    private final ExoPlaybackLog playbackLog = new ExoPlaybackLog();
    private final Runnable updateLog = this::updateEventLogger;
    private final Runnable logListener = () -> App.post(updateLog);
    @Nullable private Runnable audioOutputListener;
    private EventLogger eventLogger;
    private boolean ffmpegRetried;
    private boolean videoDecoderUnsupportedWarned;
    private boolean audioDecoderUnsupportedWarned;
    private boolean decoderInitRetried;
    private boolean ioRetried;
    private int behindLiveWindowRetries;
    private long readySinceMs;
    // 延迟重试代次：切集/切引擎/停止/释放时递增并取消回调，
    // 迟到回调不得对新条目 prepare+seek 到旧位置或操作已释放播放器
    private int retryGeneration;
    @Nullable private Runnable pendingRetry;
    private PlaySpec spec;
    private boolean live;
    private PlaySpec preloadSpec;
    private MediaItem preloadItem;
    private boolean preloadAttached;
    private long endingMs;
    @Nullable private PlayerMessage endingMessage;
    private SubtitleDelay subtitleDelay = SubtitleDelay.EMPTY;

    private final Player.Listener endingListener = new Player.Listener() {
        @Override
        public void onTimelineChanged(@NonNull Timeline timeline, int reason) {
            scheduleEnding();
        }

        @Override
        public void onMediaItemTransition(@Nullable MediaItem mediaItem, int reason) {
            // 解码器/DRM/输入格式按 period 分桶：旧条目状态不串新条目，
            // 预热期已记入新条目桶的状态在此生效；已离开时间线的旧桶清理
            effect.onCurrentItemChanged();
            scheduleEnding();
        }

        @Override
        public void onPlaybackStateChanged(int state) {
            if (state == Player.STATE_READY) {
                if (readySinceMs == 0) readySinceMs = System.currentTimeMillis();
                scheduleEnding();
            } else if (state == Player.STATE_BUFFERING || state == Player.STATE_ENDED || state == Player.STATE_IDLE) {
                // READY 闪烁不清重试计数：持续 READY 满 15 秒才在下次落窗时清零
                if (readySinceMs > 0 && System.currentTimeMillis() - readySinceMs >= 15_000) behindLiveWindowRetries = 0;
                readySinceMs = 0;
            }
        }
    };

    public ExoPlayerEngine(Player.Listener listener) {
        this.effect = new ExoPlayerEffect();
        this.preload = new ExoDiskPreload();
        this.provider = new ExoErrorMessageProvider();
        this.session = new ExoPlayerSession(effect.getAudioProcessor());
        this.effect.setAppliedVideoMode(session.decoderMode(C.TRACK_TYPE_VIDEO));
        this.player = session.player();
        this.subtitles = new ExoSubtitleController(player);
        this.player.addListener(listener);
        this.player.addListener(endingListener);
        this.player.addAnalyticsListener(this);
        this.player.addAnalyticsListener(playbackLog);
        this.effect.setPlayer(player);
        LogSession.get().addListener(logListener);
        updateEventLogger();
    }

    private void updateEventLogger() {
        boolean enabled = LogSession.get().isRunning();
        if (enabled && eventLogger == null) {
            eventLogger = new EventLogger("EventLogger-" + Integer.toHexString(System.identityHashCode(player)));
            player.addAnalyticsListener(eventLogger);
        } else if (!enabled && eventLogger != null) {
            player.removeAnalyticsListener(eventLogger);
            eventLogger = null;
        }
    }

    @Override
    public void onAudioTrackInitialized(@NonNull EventTime eventTime, @NonNull AudioSink.AudioTrackConfig audioTrackConfig) {
        onAudioOutputChanged();
    }

    @Override
    public void onAudioTrackReleased(@NonNull EventTime eventTime, @NonNull AudioSink.AudioTrackConfig audioTrackConfig) {
        onAudioOutputChanged();
    }

    private void onAudioOutputChanged() {
        effect.applyAudioEffect();
        if (audioOutputListener != null) audioOutputListener.run();
    }

    @Override
    public void setAudioOutputListener(@Nullable Runnable listener) {
        audioOutputListener = listener;
    }

    @Override
    public void setVideoEffectListener(@Nullable Runnable listener) {
        effect.setVideoEffectListener(listener);
    }

    @Override
    public void onAudioSinkError(@NonNull EventTime eventTime, @NonNull Exception error) {
        if (eventLogger == null) return;
        String message = String.valueOf(error.getMessage());
        int end = message.offsetByCodePoints(0, Math.min(1024, message.codePointCount(0, message.length())));
        AudioAttributes attributes = player.getAudioAttributes();
        Log.e("TV-Playback", "player=" + Integer.toHexString(System.identityHashCode(player)) + " event=audioSinkError"
                + " elapsedRealtimeMs=" + eventTime.realtimeMs + " positionMs=" + eventTime.currentPlaybackPositionMs
                + " playerAudioSessionId=" + player.getAudioSessionId() + " tunnelingSettingEnabled=" + OutputSetting.isTunnelingEnabled()
                + " playerAudioUsage=" + attributes.usage + " playerAudioFlags=" + attributes.flags
                + " error=" + message.substring(0, end) + (end < message.length() ? " [truncated]" : ""));
    }

    // 事件所属 period 的 uid：优先 mediaPeriodId，其次按事件窗口在事件时间线里查首 period；
    // 都解析不到返回 null（效果层归入当前桶）。预热/预载下一集的事件由此与当前条目分开计数
    @Nullable
    private Object periodUidOf(@NonNull EventTime eventTime) {
        if (eventTime.mediaPeriodId != null) return eventTime.mediaPeriodId.periodUid;
        Timeline timeline = eventTime.timeline;
        if (timeline == null || timeline.isEmpty()) return null;
        if (eventTime.windowIndex < 0 || eventTime.windowIndex >= timeline.getWindowCount()) return null;
        int periodIndex = timeline.getWindow(eventTime.windowIndex, new Timeline.Window()).firstPeriodIndex;
        if (periodIndex < 0 || periodIndex >= timeline.getPeriodCount()) return null;
        return timeline.getPeriod(periodIndex, new Timeline.Period()).uid;
    }

    private boolean isCurrentEvent(@NonNull EventTime eventTime) {
        return eventTime.windowIndex == eventTime.currentWindowIndex;
    }

    @Override
    public void onTracksChanged(@NonNull EventTime eventTime, @NonNull Tracks tracks) {
        if (!isCurrentEvent(eventTime)) return;
        // 无已选视频轨（关视频轨/纯音频）或已选轨编码已变时清输入格式，旧 HDR/DRM 格式不再参与判定
        Format selectedVideo = null;
        for (Tracks.Group group : tracks.getGroups()) {
            if (group.getType() != C.TRACK_TYPE_VIDEO) continue;
            for (int i = 0; i < group.length; i++) {
                if (!group.isTrackSelected(i)) continue;
                Format format = group.getTrackFormat(i);
                if (selectedVideo == null || format.bitrate > selectedVideo.bitrate) selectedVideo = format;
            }
        }
        boolean hasVideoGroup = false;
        boolean videoDisabled = player.getTrackSelectionParameters().disabledTrackTypes.contains(C.TRACK_TYPE_VIDEO);
        for (Tracks.Group group : tracks.getGroups()) {
            if (group.getType() != C.TRACK_TYPE_VIDEO) continue;
            hasVideoGroup = true;
            TrackSelectionOverride override =
                    player.getTrackSelectionParameters().overrides.get(group.getMediaTrackGroup());
            // 空 Override 是禁用该组（关视频轨）
            if (override != null && override.trackIndices.isEmpty()) videoDisabled = true;
        }
        effect.onCurrentTracksChanged(hasVideoGroup, videoDisabled, selectedVideo);
        warnUnsupportedDecoder(tracks);
        // 开关变化时轨道未就绪记的待刷新，轨道到齐补跑
        if (pendingVideoSelectionRefresh && selectedVideo != null) refreshVideoSelection();
    }

    // 硬解/软解模式下无可用解码器：轨道报不支持、可能黑屏/无声，
    // 每条目音/视频各提示一次切模式（音频已回退兜底，一般只剩视频会触发）
    private void warnUnsupportedDecoder(Tracks tracks) {
        for (int type : new int[]{C.TRACK_TYPE_VIDEO, C.TRACK_TYPE_AUDIO}) {
            if (type == C.TRACK_TYPE_VIDEO ? videoDecoderUnsupportedWarned : audioDecoderUnsupportedWarned) continue;
            DecodeMode mode = session.decoderMode(type);
            if (mode != DecodeMode.HARDWARE && mode != DecodeMode.SOFTWARE) continue;
            boolean hasGroup = false;
            boolean anySupported = false;
            for (Tracks.Group group : tracks.getGroups()) {
                if (group.getType() != type) continue;
                hasGroup = true;
                for (int i = 0; i < group.length; i++) if (group.isTrackSupported(i)) anySupported = true;
            }
            if (hasGroup && !anySupported) {
                if (type == C.TRACK_TYPE_VIDEO) videoDecoderUnsupportedWarned = true;
                else audioDecoderUnsupportedWarned = true;
                com.fongmi.android.tv.utils.Notify.show(decoderUnsupportedMessage(type, mode));
            }
        }
    }

    // 提示区分音/视频：用户选的是视频硬解时，音频无解码器的提示不能误导成视频问题，反之亦然
    private static int decoderUnsupportedMessage(int type, DecodeMode mode) {
        if (type == C.TRACK_TYPE_AUDIO) {
            return mode == DecodeMode.HARDWARE
                    ? com.fongmi.android.tv.R.string.error_hardware_audio_decoder_unsupported
                    : com.fongmi.android.tv.R.string.error_software_audio_decoder_unsupported;
        }
        return mode == DecodeMode.HARDWARE
                ? com.fongmi.android.tv.R.string.error_hardware_video_decoder_unsupported
                : com.fongmi.android.tv.R.string.error_software_video_decoder_unsupported;
    }

    // 实际解码器/DRM 会话确知转换跑不了（落 FFmpeg/安全解码/DRM）而当前选的是 HDR 变体时，
    // 按实际判定重选 SDR 变体——初始选择的预测与实际不一致时在此纠正
    private void refreshIfConversionActuallyUnavailable() {
        if (!VideoSetting.isHdrToSdrEnabled(live) || effect.supportsHdrToSdr()) return;
        refreshVideoSelection();
    }

    // 第二参是 DRM 会话状态、不是轨道类型：只按所属 period 记账，
    // 是否算视频 DRM 由效果层结合已选视频轨证据判定（纯音频 DRM 不误灰清流视频）
    @Override
    public void onDrmSessionAcquired(@NonNull EventTime eventTime, int sessionState) {
        effect.onDrmSessionAcquired(periodUidOf(eventTime));
        if (isCurrentEvent(eventTime)) refreshIfConversionActuallyUnavailable();
    }

    @Override
    public void onDrmSessionReleased(@NonNull EventTime eventTime) {
        effect.onDrmSessionReleased(periodUidOf(eventTime));
    }

    // 解码器实际类型（FFmpeg 扩展/安全解码）与输入格式晚到时，重新判定效果可用性与 HDR 补挂；
    // 非当前条目（预热下一集）事件只记入其 period 桶，不影响当前判定
    @Override
    public void onVideoDecoderInitialized(@NonNull EventTime eventTime, @NonNull String decoderName, long initializedTimestampMs, long initializationDurationMs) {
        effect.onVideoDecoderInitialized(periodUidOf(eventTime), decoderName);
        if (isCurrentEvent(eventTime)) refreshIfConversionActuallyUnavailable();
    }

    @Override
    public void onVideoDecoderReleased(@NonNull EventTime eventTime, @NonNull String decoderName) {
        effect.onVideoDecoderReleased(periodUidOf(eventTime), decoderName);
    }

    @Override
    public void onVideoInputFormatChanged(@NonNull EventTime eventTime, @NonNull Format format, @Nullable DecoderReuseEvaluation decoderReuseEvaluation) {
        // 解码器复用不发初始化事件：复用确知的解码器名传给效果层记为活跃解码器
        String reusedDecoderName = decoderReuseEvaluation != null && decoderReuseEvaluation.result != DecoderReuseEvaluation.REUSE_RESULT_NO
                ? decoderReuseEvaluation.decoderName : null;
        effect.onVideoInputFormatChanged(periodUidOf(eventTime), format, reusedDecoderName);
    }

    @Override
    public void onRenderedFirstFrame(@NonNull EventTime eventTime, @NonNull Object output, long renderTimeMs) {
        if (isCurrentEvent(eventTime)) effect.applyVideoEffect();
    }

    @Override
    public void onVideoTrackSwitching() {
        effect.onVideoTrackSwitching();
    }

    @Override
    public Type getType() {
        return Type.EXO;
    }

    @Override
    public boolean needsRebuild() {
        return session.hasSettingsChanged();
    }

    @Override
    public boolean canReuseForPreload() {
        return !session.hasPlaybackSettingsChanged();
    }

    public void setDolbyVisionOutputPolicy(@DolbyVisionPolicy.Mode int policy) {
        session.setDolbyVisionOutputPolicy(policy);
    }

    public void setAudioPassThrough(boolean enabled) {
        session.setAudioPassThrough(enabled);
    }

    public void updatePreloadAudioPreference() {
        session.updatePreloadAudioPreference();
    }

    public void setTunnelingEnabled(boolean enabled) {
        session.setTunnelingEnabled(enabled);
    }

    public boolean isTunnelingEnabled() {
        return session.isTunnelingEnabled();
    }

    /**
     * HDR 转 SDR 开关变化后重选视频变体：只在选择结果真会变时才失效选择，避免无谓重选
     * 重新缓冲。判定与 ExoTrackSelector 对齐：任一视频组有手动 Override（含未选组）不动；
     * 想要 SDR（开关开、或显示明确不支持 HDR）且当前已选 HDR 时，须存在合格 SDR 变体
     * （可解码、非 trick-play、角色一致、过约束）且不被分辨率守卫挡住（转换真能跑时
     * 4K HDR 只剩低清 SDR 保留 HDR）才重选；不想要 SDR 且当前已选 SDR 时，须存在可解码
     * HDR 变体才重选回官方偏好（显示明确不支持 HDR 时选择器仍会选 SDR，不重选）。
     */
    // 开关变化时轨道未就绪（起播缓冲/切集间隙）：记待刷新，轨道到齐后补跑，不留变体与开关不一致
    private boolean pendingVideoSelectionRefresh;

    public void refreshVideoSelection() {
        Format selectedHdr = null;
        Format selectedSdr = null;
        Format supportedHdr = null;
        java.util.List<Format> sdrCandidates = new java.util.ArrayList<>();
        for (Tracks.Group group : player.getCurrentTracks().getGroups()) {
            if (group.getType() != C.TRACK_TYPE_VIDEO) continue;
            // 空 Override 是禁用组、不算手动选轨，不挡重选
            if (ExoTrackSelector.hasManualOverride(player.getTrackSelectionParameters().overrides.get(group.getMediaTrackGroup()))) return;
            for (int i = 0; i < group.length; i++) {
                Format format = group.getTrackFormat(i);
                boolean hdr = HdrFormats.isHdr(format);
                if (group.isTrackSelected(i)) {
                    if (hdr) {
                        if (selectedHdr == null || ExoTrackSelector.bitrateOf(format) > ExoTrackSelector.bitrateOf(selectedHdr)) selectedHdr = format;
                    } else if (selectedSdr == null || ExoTrackSelector.bitrateOf(format) > ExoTrackSelector.bitrateOf(selectedSdr)) {
                        selectedSdr = format;
                    }
                }
                if (!group.isTrackSupported(i)) continue;
                // 可选 HDR 只认主视频轨：trick-play/备用机位/手语等角色轨不作重选回 HDR 的依据
                if (hdr && ExoTrackSelector.isSdrCandidateRole(format)) {
                    if (supportedHdr == null || ExoTrackSelector.bitrateOf(format) > ExoTrackSelector.bitrateOf(supportedHdr)) supportedHdr = format;
                }
                if (!hdr) sdrCandidates.add(format);
            }
        }
        if (selectedHdr == null && selectedSdr == null) {
            pendingVideoSelectionRefresh = true;
            return;
        }
        pendingVideoSelectionRefresh = false;
        boolean conversion = VideoSetting.isHdrToSdrEnabled(live);
        if (selectedHdr != null) {
            boolean wantSdr = conversion || Boolean.FALSE.equals(ExoTrackSelector.displaySupportsHdr(selectedHdr));
            if (!wantSdr) return;
            DefaultTrackSelector.Parameters params = (DefaultTrackSelector.Parameters) player.getTrackSelectionParameters();
            Format bestSdr = null;
            for (Format candidate : sdrCandidates) {
                if (!ExoTrackSelector.isSdrCandidate(candidate, selectedHdr)) continue;
                if (!ExoTrackSelector.fitsSdrConstraints(candidate, params, false)
                        && !(params.exceedVideoConstraintsIfNecessary
                        && ExoTrackSelector.fitsSdrConstraints(candidate, params, true))) continue;
                if (bestSdr == null || ExoTrackSelector.compareSdr(candidate, bestSdr, params) < 0) bestSdr = candidate;
            }
            if (bestSdr == null) return;
            // 转换真能跑（效果层实际判定）且分辨率落差大时选择器会保留 HDR，重选结果不变，不失效
            boolean conversionAvailable = effect.supportsHdrToSdr() && !OutputSetting.isTunnelingEnabled();
            if (conversion && conversionAvailable
                    && ExoTrackSelector.resolutionGuardBlocks(selectedHdr, bestSdr)) return;
            session.refreshVideoSelection();
        } else if (selectedSdr != null && !conversion && supportedHdr != null
                && (supportedHdr.roleFlags & NON_MAIN_ROLE_FLAGS) == (selectedSdr.roleFlags & NON_MAIN_ROLE_FLAGS)
                && !Boolean.FALSE.equals(ExoTrackSelector.displaySupportsHdr(supportedHdr))) {
            session.refreshVideoSelection();
        }
    }

    private static final int NON_MAIN_ROLE_FLAGS = C.ROLE_FLAG_ALTERNATE | C.ROLE_FLAG_SUPPLEMENTARY
            | C.ROLE_FLAG_COMMENTARY | C.ROLE_FLAG_SIGN | C.ROLE_FLAG_DESCRIBES_VIDEO | C.ROLE_FLAG_AUXILIARY;

    @Override
    public Player getPlayer() {
        return player;
    }

    public ExoPlayer getExoPlayer() {
        return player;
    }

    @Override
    public JsonObject getPlaybackLog() {
        return playbackLog.snapshot();
    }

    @Override
    public int getAudioChannelCount() {
        Format format = player.getAudioFormat();
        return format == null ? Format.NO_VALUE : format.channelCount;
    }

    @Override
    public PlayerEffect getEffect() {
        return effect;
    }

    @Override
    public void release() {
        cancelPendingRetry();
        LogSession.get().removeListener(logListener);
        App.removeCallbacks(updateLog);
        cancelEnding();
        if (eventLogger != null) {
            Log.i("TV-Playback", "player=" + Integer.toHexString(System.identityHashCode(player)) + " event=engineRelease");
            player.removeAnalyticsListener(eventLogger);
            eventLogger = null;
        }
        subtitles.release();
        player.removeAnalyticsListener(this);
        player.removeAnalyticsListener(playbackLog);
        player.removeListener(endingListener);
        playbackLog.clear();
        preload.release();
        effect.release();
        session.release();
    }

    @Override
    public List<DecodeMode> getSupportedDecoderModes(@C.TrackType int trackType) {
        return getDecoderMode(trackType) == null ? List.of() : List.of(DecodeMode.AUTO, DecodeMode.HARDWARE, DecodeMode.SOFTWARE);
    }

    @Override
    @Nullable
    public DecodeMode getDecoderMode(@C.TrackType int trackType) {
        return session.decoderMode(trackType);
    }

    @Override
    public void setDecoderMode(@C.TrackType int trackType, DecodeMode mode) {
        clearPreload();
        session.setDecoderMode(trackType, mode);
    }

    @Override
    public void prepareForNewMedia() {
        subtitles.prepareForNewMedia();
    }

    // 直播/影视上下文同步到效果层与轨道选择器（HDR 转 SDR 分开关）
    private void setLiveContext(boolean live) {
        this.live = live;
        effect.setLive(live);
        session.setLive(live);
    }

    @Override
    public boolean setMediaItem(PlaySpec spec, long startPositionMs) {
        cancelPendingRetry();
        this.spec = spec;
        setLiveContext(spec.isLive());
        this.endingMs = spec.getEnding();
        ffmpegRetried = false;
        decoderInitRetried = false;
        ioRetried = false;
        behindLiveWindowRetries = 0;
        videoDecoderUnsupportedWarned = false;
        audioDecoderUnsupportedWarned = false;
        session.clearPreloadAudioPreference();
        effect.resetPeriodStates();
        clearPreloadQueue();
        MediaItem item = MediaItemFactory.from(this.spec);
        MediaSource source = session.createMediaSource(item);
        effect.clearAudioEffect();
        player.setMediaSource(source, startPositionMs);
        preload.start(player, item);
        return true;
    }

    @Override
    public void setEnding(long endingMs) {
        if (spec != null) spec.setEnding(endingMs);
        if (preloadSpec != null) preloadSpec.setEnding(endingMs);
        this.endingMs = endingMs;
        scheduleEnding();
    }

    @Override
    public boolean isEndingManaged() {
        return endingMs > 0;
    }

    @Override
    public long getOriginalDurationMs() {
        // 时长未被裁剪，PlayerManager 回退到 player.getDuration() 即为原始时长
        return C.TIME_UNSET;
    }

    private void scheduleEnding() {
        cancelEnding();
        if (endingMs <= 0 || player.getPlaybackState() == Player.STATE_IDLE || player.isCurrentMediaItemLive()) return;
        long duration = player.getDuration();
        if (duration == C.TIME_UNSET || duration <= endingMs) return;
        int index = player.getCurrentMediaItemIndex();
        endingMessage = player.createMessage((type, payload) -> onEndingReached(index))
                .setType(ENDING_MESSAGE_TYPE)
                .setPosition(index, duration - endingMs)
                .setDeleteAfterDelivery(true)
                .send();
    }

    private void cancelEnding() {
        if (endingMessage != null) {
            endingMessage.cancel();
            endingMessage = null;
        }
    }

    private void onEndingReached(int index) {
        if (player.getCurrentMediaItemIndex() != index) return;
        if (index + 1 < player.getMediaItemCount()) player.seekToNextMediaItem();
        else player.seekTo(index, player.getDuration());
    }

    @Override
    public boolean preload(PlaySpec spec, long startPositionMs, Runnable onError) {
        if (player.getMediaItemCount() == 0 || player.getPlaybackState() == Player.STATE_IDLE || player.isCurrentMediaItemLive()) return false;
        MediaItem item = MediaItemFactory.from(spec);
        clearPreload();
        preloadSpec = spec;
        preloadItem = item;
        session.preload(item, startPositionMs, () -> onPreloadReady(item, spec, startPositionMs), () -> onPreloadError(item, onError));
        return true;
    }

    private void onPreloadReady(MediaItem item, PlaySpec spec, long startPositionMs) {
        if (preloadItem != item || preloadAttached || player.getPlaybackState() == Player.STATE_IDLE || player.getPlaybackState() == Player.STATE_ENDED) return;
        preloadAttached = true;
        player.addMediaSource(session.createMediaSource(item));
    }

    private void onPreloadError(MediaItem item, Runnable onError) {
        if (preloadItem != item) return;
        clearPreload();
        onError.run();
    }

    @Override
    public boolean seekToNext() {
        int index = player.getCurrentMediaItemIndex() + 1;
        if (!preloadAttached || preloadItem == null || index >= player.getMediaItemCount() || !preloadItem.equals(player.getMediaItemAt(index))) return false;
        player.seekTo(index, session.getPreloadStartPositionMs());
        return true;
    }

    @Override
    @Nullable
    public PlaySpec consumePreload(MediaItem item) {
        if (!preloadAttached || player.getCurrentMediaItemIndex() <= 0 || preloadItem == null || !preloadItem.equals(item)) return null;
        cancelPendingRetry();
        ffmpegRetried = false;
        decoderInitRetried = false;
        ioRetried = false;
        behindLiveWindowRetries = 0;
        spec = preloadSpec;
        setLiveContext(spec.isLive());
        endingMs = spec.getEnding();
        preloadSpec = null;
        preloadItem = null;
        preloadAttached = false;
        session.clearPreload();
        prepareForNewMedia();
        // 预载条目桶（预热期解码器/DRM/输入格式）保留并成为当前判定，旧条目桶清理
        effect.onCurrentItemChanged();
        effect.applyAudioEffect();
        effect.applyVideoEffect();
        preload.start(player, item);
        int index = player.getCurrentMediaItemIndex();
        if (index > 0) player.removeMediaItems(0, index);
        // 旧条目移除后再清理其 period 桶，防 periodUid 被后续条目复用时串判定
        effect.onCurrentItemChanged();
        long startPositionMs = session.getPreloadStartPositionMs();
        if (startPositionMs > 0 && player.getCurrentPosition() < startPositionMs) player.seekTo(startPositionMs);
        scheduleEnding();
        return spec;
    }

    @Override
    public void clearPreload() {
        clearPreloadQueue();
        session.clearPreload();
    }

    @Override
    public void onTrackRestoreRequested() {
        session.onTrackRestoreRequested();
    }

    private void clearPreloadQueue() {
        preloadSpec = null;
        preloadItem = null;
        preloadAttached = false;
        int index = player.getCurrentMediaItemIndex() + 1;
        if (index < player.getMediaItemCount()) player.removeMediaItems(index, player.getMediaItemCount());
    }

    @Override
    public void bindPlayerView(PlayerView playerView) {
        playerView.setPlayer(player);
        subtitles.bindPlayerView(playerView);
    }

    @Override
    public void applySubtitleStyle() {
        subtitles.applySubtitleStyle();
    }

    @Override
    public SubtitleSelectionSnapshot getSubtitleSelectionState() {
        return subtitles.getSubtitleSelectionState();
    }

    @Override
    public SubtitleDelay getSubtitleOffsets() {
        return subtitleDelay;
    }

    @Override
    public void setSubtitleOffsets(SubtitleDelay offsets) {
        subtitleDelay = offsets == null ? SubtitleDelay.EMPTY : offsets;
    }

    @Override
    public boolean supportsSubtitleOffsets() {
        // 偏移值可保存/编辑，但官方渲染管线不消费该值（不生效）
        return true;
    }

    @Override
    public void setSecondarySubtitleSelection(@Nullable TrackSelectionOverride selection) {
        subtitles.setSecondarySubtitleSelection(selection);
    }

    @Override
    public void restoreSecondarySubtitleSelection(@Nullable TrackSelectionOverride selection) {
        subtitles.restoreSecondarySubtitleSelection(selection);
    }

    @Override
    public void stop() {
        cancelPendingRetry();
        clearPreloadQueue();
        preload.stop();
        effect.resetPeriodStates();
        cancelEnding();
        player.stop();
    }

    @Override
    public String getErrorMessage(PlaybackException e) {
        return provider.get(e);
    }

    @Override
    public ErrorAction handleError(PlaybackException e) {
        return switch (e.errorCode) {
            case PlaybackException.ERROR_CODE_BEHIND_LIVE_WINDOW -> seekToDefaultPosition();
            case PlaybackException.ERROR_CODE_PARSING_CONTAINER_UNSUPPORTED, PlaybackException.ERROR_CODE_PARSING_CONTAINER_MALFORMED -> retryWithFfmpegExtractor();
            case PlaybackException.ERROR_CODE_DECODER_INIT_FAILED, PlaybackException.ERROR_CODE_DECODING_RESOURCES_RECLAIMED -> retryDecoderInit(e);
            // 瞬时网络错误：原地址延迟重试一次，再失败交管理层刷新重解析/切 IJK
            case PlaybackException.ERROR_CODE_IO_NETWORK_CONNECTION_FAILED,
                 PlaybackException.ERROR_CODE_IO_NETWORK_CONNECTION_TIMEOUT,
                 PlaybackException.ERROR_CODE_IO_UNSPECIFIED -> retryIo(e);
            // 地址类错误（状态码/文件不存在/类型无效/明文被拒/无权限）：刷新重解析一次，
            // 刷新仍失败由管理层切 IJK，不再直接报错停住
            case PlaybackException.ERROR_CODE_IO_BAD_HTTP_STATUS,
                 PlaybackException.ERROR_CODE_IO_FILE_NOT_FOUND,
                 PlaybackException.ERROR_CODE_IO_INVALID_HTTP_CONTENT_TYPE,
                 PlaybackException.ERROR_CODE_IO_CLEARTEXT_NOT_PERMITTED,
                 PlaybackException.ERROR_CODE_IO_NO_PERMISSION,
                 PlaybackException.ERROR_CODE_IO_READ_POSITION_OUT_OF_RANGE -> ErrorAction.REFRESH;
            default -> ErrorAction.FATAL;
        };
    }

    private void cancelPendingRetry() {
        retryGeneration++;
        if (pendingRetry != null) App.removeCallbacks(pendingRetry);
        pendingRetry = null;
    }

    // 延迟重试统一入口：回调带代次，期间切集/停止/释放后迟到回调直接丢弃
    private void postRetry(long delayMs, Runnable action) {
        cancelPendingRetry();
        int generation = retryGeneration;
        pendingRetry = () -> {
            if (generation != retryGeneration) return;
            pendingRetry = null;
            action.run();
        };
        App.post(pendingRetry, delayMs);
    }

    private ErrorAction retryIo(PlaybackException e) {
        Log.e("TV-Playback", "ioError retried=" + ioRetried + " code=" + e.getErrorCodeName() + " position=" + player.getCurrentPosition());
        if (ioRetried) return ErrorAction.REFRESH;
        ioRetried = true;
        long position = player.getCurrentPosition();
        boolean live = player.isCurrentMediaItemLive();
        postRetry(1000, () -> {
            // 延迟期间用户暂停不得被重试盖回播放：按回调时刻的 playWhenReady
            boolean playWhenReady = player.getPlayWhenReady();
            player.prepare();
            if (!live && position > 0) player.seekTo(position);
            player.setPlayWhenReady(playWhenReady);
        });
        return ErrorAction.RECOVERED;
    }

    // 引擎切换后旧解码器实例可能未释放完，新 EXO 申请同一硬解被拒（Decoder Init Failed）：
    // 记录原因链，延迟重试一次等释放完成；再失败才报错
    private ErrorAction retryDecoderInit(PlaybackException e) {
        StringBuilder chain = new StringBuilder();
        for (Throwable cause = e; cause != null; cause = cause.getCause()) {
            if (chain.length() > 0) chain.append(" <- ");
            chain.append(cause.getClass().getSimpleName()).append(": ").append(cause.getMessage());
        }
        Log.e("TV-Playback", "decoderInitFailed retried=" + decoderInitRetried + " position=" + player.getCurrentPosition() + " causes=" + chain);
        // 音频渲染器初始化失败多为声明与实际编码不一致（如声明 AAC 实际 MP2）：
        // 同渲染器延迟重试必然再失败，直接交管理层切 FFmpeg 音频渲染器重建重试
        if (e.errorCode == PlaybackException.ERROR_CODE_DECODER_INIT_FAILED && isAudioRendererError(e)) return ErrorAction.FATAL;
        if (decoderInitRetried) return ErrorAction.FATAL;
        decoderInitRetried = true;
        long position = player.getCurrentPosition();
        postRetry(600, () -> {
            boolean playWhenReady = player.getPlayWhenReady();
            player.prepare();
            if (position > 0) player.seekTo(position);
            player.setPlayWhenReady(playWhenReady);
        });
        return ErrorAction.RECOVERED;
    }

    static boolean isAudioRendererError(PlaybackException e) {
        return e instanceof ExoPlaybackException exo
                && exo.rendererFormat != null
                && exo.rendererFormat.sampleMimeType != null
                && exo.rendererFormat.sampleMimeType.startsWith("audio/");
    }

    private ErrorAction retryWithFfmpegExtractor() {
        cancelPendingRetry();
        MediaItem item = player.getCurrentMediaItem();
        if (item == null || ffmpegRetried) return ErrorAction.FATAL;
        MediaSource source = ExoMediaSourceFactory.createFfmpegMediaSource(item);
        if (source == null) return ErrorAction.FATAL;
        ffmpegRetried = true;
        long position = player.getCurrentPosition();
        boolean playWhenReady = player.getPlayWhenReady();
        player.setMediaSource(source);
        player.prepare();
        if (position > 0) player.seekTo(position);
        player.setPlayWhenReady(playWhenReady);
        return ErrorAction.RECOVERED;
    }

    // 落出直播窗口：seek 回默认位置重试，但设上限——时钟偏差/DVR 窗口异常时
    // 无条件 prepare 会无限循环；超限报 FATAL 交上层换线。READY 后计数清零
    private ErrorAction seekToDefaultPosition() {
        if (readySinceMs > 0 && System.currentTimeMillis() - readySinceMs >= 15_000) behindLiveWindowRetries = 0;
        readySinceMs = 0;
        if (++behindLiveWindowRetries > 3) return ErrorAction.FATAL;
        player.seekToDefaultPosition();
        player.prepare();
        return ErrorAction.RECOVERED;
    }
}

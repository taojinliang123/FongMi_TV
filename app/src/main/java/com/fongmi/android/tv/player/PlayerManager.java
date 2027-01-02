package com.fongmi.android.tv.player;

import android.content.SharedPreferences;
import android.net.Uri;
import android.text.TextUtils;
import android.util.Log;

import androidx.annotation.NonNull;
import androidx.annotation.Nullable;
import androidx.media3.common.C;
import androidx.media3.common.Format;
import androidx.media3.common.MediaItem;
import androidx.media3.common.MediaMetadata;
import androidx.media3.common.PlaybackException;
import androidx.media3.common.PlaybackParameters;
import androidx.media3.common.Player;
import androidx.media3.common.Timeline;
import androidx.media3.common.TrackSelectionOverride;
import androidx.media3.common.Tracks;
import androidx.media3.exoplayer.ExoPlaybackException;
import androidx.media3.ui.PlayerView;

import com.fongmi.android.tv.App;
import com.fongmi.android.tv.Constant;
import com.fongmi.android.tv.R;
import com.fongmi.android.tv.bean.Danmaku;
import com.fongmi.android.tv.bean.Result;
import com.fongmi.android.tv.bean.Sub;
import com.fongmi.android.tv.bean.Track;
import com.fongmi.android.tv.impl.ParseCallback;
import com.fongmi.android.tv.impl.ParseCandidate;
import com.fongmi.android.tv.player.effect.PlayerEffectManager;
import com.fongmi.android.tv.player.effect.audio.AudioEffectBands;
import com.fongmi.android.tv.player.engine.PlayerEngine;
import com.fongmi.android.tv.player.engine.PlayerEngineFactory;
import com.fongmi.android.tv.player.exo.ExoCommand;
import com.fongmi.android.tv.player.exo.ExoPlayerEngine;
import com.fongmi.android.tv.player.media.MediaItemFactory;
import com.fongmi.android.tv.player.media.PlaySpec;
import com.fongmi.android.tv.player.parse.ParseJob;
import com.fongmi.android.tv.player.subtitle.SubtitleDelay;
import com.fongmi.android.tv.player.subtitle.SubtitleSelectionSnapshot;
import com.fongmi.android.tv.player.track.TrackUtil;
import com.fongmi.android.tv.server.LogSession;
import com.fongmi.android.tv.setting.DanmakuOptions;
import com.fongmi.android.tv.setting.DanmakuSetting;
import com.fongmi.android.tv.setting.DolbyVisionPolicy;
import com.fongmi.android.tv.setting.OutputSetting;
import com.fongmi.android.tv.setting.PlayerSetting;
import com.fongmi.android.tv.setting.PreloadSetting;
import com.fongmi.android.tv.setting.SpeedSetting;
import com.fongmi.android.tv.setting.VideoSetting;
import com.fongmi.android.tv.utils.Notify;
import com.fongmi.android.tv.utils.ResUtil;
import com.fongmi.android.tv.utils.Util;
import com.github.catvod.utils.Prefers;
import com.google.common.net.HttpHeaders;
import com.google.common.util.concurrent.Futures;
import com.google.common.util.concurrent.ListenableFuture;
import com.google.common.util.concurrent.MoreExecutors;
import com.google.gson.JsonObject;

import org.json.JSONException;

import java.lang.ref.WeakReference;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CopyOnWriteArraySet;

public class PlayerManager implements ParseCallback {

    private final PlayerEffectManager effects;
    private final Runnable runnable;
    private final Callback callback;
    private final TimeshiftPlayback timeshift;
    private PendingPreload pendingPreload;
    private PendingPreload queuedPreload;
    @Nullable private AudioPassThroughChange audioPassThroughChange;
    private PlayerEngine engine;
    private ParseJob parseJob;
    private PlaySpec spec;
    private Player player;
    private List<ParseCandidate> sniffCandidates = List.of();
    private int sniffIndex = -1;
    private String playbackId;
    private long playbackAttempt;
    private float speedBeforePress = Float.NaN;
    private long danmakuTimeOffsetMs;

    private long pendingStartPositionMs;
    private Result browseResult;
    private boolean browsePreparing;
    private boolean browseItemReady;
    private boolean danmakuEnabled;
    private boolean refreshAttempted;
    private boolean initTrack;
    private final Runnable stallRunnable = this::onStallCheck;
    private boolean parsingFallbackAttempted;
    private boolean exoFallbackAttempted;
    private boolean exoFallbackActive;
    private boolean ijkFallbackActive;
    // 引擎切换/换提取器前捕获的手动选轨，轨道恢复时与持久化选轨合并（捕获优先）
    private final List<Track> fallbackTrackRestore = new ArrayList<>();
    private long readySinceMs;
    private boolean stallReady;
    private boolean stallRecoveryAttempted;
    private long stallPosition;
    private long stallBufferedPosition;
    private long stallRecoveryPosition = C.TIME_UNSET;
    private final List<Track> pendingTrackRestore = new ArrayList<>();
    // 输出设置页改隧道时立即同步运行时（见 OutputSetting 隧道监听）
    private final Runnable tunnelSettingListener = this::syncTunnelingRuntime;
    // 效果可用性监听多播：多个面板同时打开互不覆盖；引擎只绑一个分发器
    private final Set<Runnable> videoEffectListeners = new CopyOnWriteArraySet<>();
    private final Runnable videoEffectDispatcher = () -> {
        for (Runnable listener : videoEffectListeners) listener.run();
    };
    // 当前活跃管理器（最近构造/绑定播放视图者）：隧道运行时同步只由活跃者处理，
    // 避免多个管理器各同步一份、重复清预载；非活跃者在下次绑定时补同步
    private static WeakReference<PlayerManager> activeManager;
    // 播放中偏好被外部改写（备份恢复直写等）时立即解隧道+HDR 双开并同步运行时
    private int lastBuffer = PlayerSetting.getBuffer();
    private final SharedPreferences.OnSharedPreferenceChangeListener preferenceListener = (prefs, key) -> {
        if ("buffer".equals(key)) {
            // 缓冲倍数播放中改了立即生效：EXO 经会话设置变更检测重建 LoadControl，
            // IJK 重开流重读缓冲参数；值没变（取消对话框回写同值）不重启
            int buffer = PlayerSetting.getBuffer();
            if (buffer == lastBuffer) return;
            lastBuffer = buffer;
            App.post(() -> {
                if (!isReleased() && isActiveManager() && !isEmpty()) restartCurrent();
            });
            return;
        }
        if (!"video_hdr_to_sdr".equals(key) && !"video_hdr_to_sdr_vod".equals(key) && !"video_hdr_to_sdr_live".equals(key) && !"output_tunnel".equals(key) && !"output_render".equals(key)) return;
        // 偏好回调在写偏好线程（备份恢复可能在后台线程）：播放器调用切回主线程，避免跨线程调播放器
        App.post(() -> {
            if (isReleased()) return;
            resolveTunnelHdrConflict();
            syncTunnelingRuntime();
            // HDR 转 SDR 开关变化：混合 HDR/SDR 变体组按新偏好重选（开=选 SDR 变体，关=恢复官方偏好）
            boolean hdrKey = "video_hdr_to_sdr".equals(key) || (isLiveContext() ? "video_hdr_to_sdr_live" : "video_hdr_to_sdr_vod").equals(key);
            if (hdrKey && isActiveManager() && engine instanceof ExoPlayerEngine exo) exo.refreshVideoSelection();
            refreshVideoSetting();
        });
    };

    public PlayerManager(Callback callback) {
        this.callback = callback;
        this.runnable = this::onPlayTimeout;
        this.pendingStartPositionMs = C.TIME_UNSET;
        // 引擎构建前先解隧道+HDR 转 SDR 双开（旧版本/备份恢复）：以转换为准关隧道，
        // 新引擎选择器直接按关后值构建，不依赖打开画质面板
        resolveTunnelHdrConflict();
        this.engine = PlayerEngineFactory.create(listener);
        this.effects = new PlayerEffectManager(() -> engine);
        this.danmakuEnabled = DanmakuSetting.isShow();
        this.player = engine.getPlayer();
        this.timeshift = new TimeshiftPlayback(this);
        OutputSetting.addTunnelListener(tunnelSettingListener);
        Prefers.getPrefers().registerOnSharedPreferenceChangeListener(preferenceListener);
        activeManager = new WeakReference<>(this);
    }

    private boolean isActiveManager() {
        PlayerManager active = activeManager == null ? null : activeManager.get();
        return active == null || active == this;
    }

    // 双开解互斥：持久化关隧道，运行时经隧道监听同步选择器（引擎未建时仅清持久化）；
    // 不可用引擎（IJK/FFmpeg/DRM）下同样清持久化双开。播放绑定/起播/引擎构建前调用
    private void resolveTunnelHdrConflict() {
        if (VideoSetting.isAnyHdrToSdrEnabled() && OutputSetting.isTunnel()) OutputSetting.putTunnel(false);
    }

    // 当前播放属直播还是影视（HDR 转 SDR 分开关判定）：规格元数据为准，
    // 时移/直播窗口兜底（普通渐进流直播靠元数据 station 识别）
    public boolean isLiveContext() {
        return spec != null && spec.isLive() || timeshift.isActive() || player != null && player.isCurrentMediaItemLive();
    }

    public boolean isHdrToSdrEnabled() {
        return VideoSetting.isHdrToSdrEnabled(isLiveContext());
    }

    // 持久化隧道值同步到运行时选择器（输出设置页后台改隧道、双开解互斥共用）；
    // 与画质面板拨隧道开关同路径：changeDecoder 清预载并通知解码变更
    private void syncTunnelingRuntime() {
        if (isReleased() || engine == null || !isActiveManager()) return;
        if (engine instanceof ExoPlayerEngine exo && exo.isTunnelingEnabled() != OutputSetting.isTunnelingEnabled()) {
            changeDecoder(() -> exo.setTunnelingEnabled(OutputSetting.isTunnelingEnabled()));
        }
        refreshVideoSetting();
    }

    public void release() {
        OutputSetting.removeTunnelListener(tunnelSettingListener);
        Prefers.getPrefers().unregisterOnSharedPreferenceChangeListener(preferenceListener);
        if (activeManager != null && activeManager.get() == this) activeManager = null;
        videoEffectListeners.clear();
        timeshift.clear();
        App.removeCallbacks(runnable);
        App.removeCallbacks(stallRunnable);
        stopParse();
        clearSpeedPressState();
        if (player != null) player.removeListener(listener);
        if (engine != null) engine.release();
        engine = null;
        player = null;
        audioPassThroughChange = null;
    }

    public Player getPlayer() {
        return player;
    }

    @Nullable
    public Player getVideoSettingEventSource() {
        return engine instanceof ExoPlayerEngine exo ? exo.getExoPlayer() : player;
    }

    public TimeshiftPlayback getTimeshift() {
        return timeshift;
    }

    @Nullable
    public String getPlaybackId() {
        return playbackId;
    }

    public long getPlaybackAttempt() {
        return playbackAttempt;
    }

    @Nullable
    public JsonObject getPlaybackLog() {
        return engine == null ? null : engine.getPlaybackLog();
    }

    private void beginPlaybackAttempt(boolean newMedia) {
        if (newMedia || playbackId == null) resetPlaybackAttempt();
        playbackAttempt++;
        logPlaybackAttempt();
    }

    private void resetPlaybackAttempt() {
        playbackId = UUID.randomUUID().toString();
        playbackAttempt = 0;
    }

    private void logPlaybackAttempt() {
        if (!LogSession.get().isRunning()) return;
        String playerId = Integer.toHexString(System.identityHashCode(player));
        Log.i("TV-Playback", "player=" + playerId + " event=playbackAttempt playbackId=" + playbackId + " attempt=" + playbackAttempt);
    }

    public ExoCommand.Result runExoCommand(PlaybackScripts.Item item, PlayerView playerView) {
        if (!(engine instanceof ExoPlayerEngine) || !item.enabled || !item.isCommand()) return ExoCommand.Result.UNAVAILABLE;
        return ExoCommand.execute(this, playerView, item.command);
    }

    private void setPlayer(Player player) {
        clearSpeedPressState();
        audioPassThroughChange = null;
        this.player = player;
        callback.onPlayerRebuild(player);
    }

    public Tracks getCurrentTracks() {
        return player.getCurrentTracks();
    }

    public int getAudioChannelCount() {
        return engine == null ? Format.NO_VALUE : engine.getAudioChannelCount();
    }

    public MediaItem getCurrentMediaItem() {
        return player.getCurrentMediaItem();
    }

    public int getPlaybackState() {
        return player.getPlaybackState();
    }

    public boolean isPlaying() {
        return player.isPlaying();
    }

    public boolean isReleased() {
        return player == null;
    }

    public String getUrl() {
        return spec != null ? spec.getUrl() : null;
    }

    public String getKey() {
        return spec != null ? spec.getKey() : null;
    }

    public void updateKey(String oldKey, String newKey) {
        if (spec == null || !oldKey.equals(spec.getKey())) return;
        spec.setKey(newKey);
        MediaItem current = player.getCurrentMediaItem();
        if (current != null) player.replaceMediaItem(player.getCurrentMediaItemIndex(), current.buildUpon().setMediaId(newKey).build());
    }

    public List<Danmaku> getDanmakus() {
        return spec != null ? spec.getDanmakus() : List.of();
    }

    private void notifyDanmakuSourceChanged() {
        callback.onDanmakuSourceChanged(getSelectedDanmakuUri());
    }

    public MediaMetadata getMetadata() {
        return spec != null ? spec.getMetadata() : null;
    }

    public String getMediaTitle() {
        MediaMetadata metadata = getMetadata();
        return metadata == null ? "" : MediaItemFactory.getDisplayTitle(metadata);
    }

    public void setMetadata(@NonNull MediaMetadata metadata) {
        if (spec == null || metadata.equals(spec.getMetadata())) return;
        spec.setMetadata(metadata);
        if (TextUtils.isEmpty(spec.getUrl())) return;
        MediaItem current = player.getCurrentMediaItem();
        if (current != null) player.replaceMediaItem(player.getCurrentMediaItemIndex(), current.buildUpon().setMediaMetadata(metadata).build());
    }

    public Map<String, String> getHeaders() {
        return spec == null || spec.getHeaders() == null ? new HashMap<>() : spec.getHeaders();
    }

    public java.util.List<com.fongmi.android.tv.bean.Sub> getSubs() {
        return spec == null || spec.getSubs() == null ? java.util.List.of() : spec.getSubs();
    }

    public boolean hasDrm() {
        return spec != null && spec.getDrm() != null;
    }

    public String getFormat() {
        return spec == null ? null : spec.getFormat();
    }

    public boolean hasDanmaku() {
        return spec != null && spec.getSelectedDanmaku() != null;
    }

    public float getSpeed() {
        return player.getPlaybackParameters().speed;
    }

    public boolean isEmpty() {
        return spec == null || TextUtils.isEmpty(spec.getUrl());
    }

    public boolean hasPlaySpec() {
        return spec != null;
    }

    public boolean canPreloadNext() {
        return PreloadSetting.shouldPreloadNextEpisode() && engine != null && engine.getType() == PlayerEngine.Type.EXO && !player.isCurrentMediaItemLive();
    }

    public boolean isPortrait() {
        return getVideoHeight() > getVideoWidth();
    }

    public boolean isLandscape() {
        return getVideoWidth() > getVideoHeight();
    }

    public boolean isLive() {
        return player.getCurrentMediaItem() != null && (timeshift.isActive() || player.isCurrentMediaItemLive());
    }

    public boolean isVod() {
        return player.getCurrentMediaItem() != null && !isLive();
    }

    public boolean canSeek() {
        return timeshift.isActive() || !isLive() && player.isCommandAvailable(Player.COMMAND_SEEK_IN_CURRENT_MEDIA_ITEM);
    }

    public boolean haveTrack(int type) {
        return TrackUtil.count(getCurrentTracks(), type) > 0;
    }

    public boolean haveEdition() {
        // 版本（Edition）信息来自光盘/定制管线，已摘除
        return false;
    }

    public boolean haveChapter() {
        // 章节信息来自光盘/定制管线，已摘除
        return false;
    }

    public boolean haveDanmaku() {
        return spec != null && spec.getSelectedDanmaku() != null;
    }

    public boolean canSetOpening(long position, long duration) {
        return position > 0 && duration > 0 && position <= Constant.getOpEdLimit(duration);
    }

    public boolean canSetEnding(long position, long duration) {
        return position > 0 && duration > 0 && duration - position <= Constant.getOpEdLimit(duration);
    }

    public int getVideoWidth() {
        return player == null ? 0 : player.getVideoSize().width;
    }

    public int getVideoHeight() {
        return player == null ? 0 : player.getVideoSize().height;
    }

    public long getPosition() {
        return timeshift.isActive() ? timeshift.getPosition() : player.getCurrentPosition();
    }

    public String getSizeText() {
        return (getVideoWidth() == 0 && getVideoHeight() == 0) ? "" : getVideoWidth() + " x " + getVideoHeight();
    }

    @Nullable
    public DecodeMode getDecoderMode(@C.TrackType int trackType) {
        return engine == null ? null : engine.getDecoderMode(trackType);
    }

    public List<DecodeMode> getSupportedDecoderModes(@C.TrackType int trackType) {
        return engine == null ? List.of() : engine.getSupportedDecoderModes(trackType);
    }

    public void setDecoderMode(@C.TrackType int trackType, DecodeMode mode) {
        if (getDecoderMode(trackType) == null || !getSupportedDecoderModes(trackType).contains(mode)) return;
        if (getDecoderMode(trackType) == mode && PlayerSetting.getDecoderMode(getEngine(), trackType) == mode) return;
        clearPreload();
        engine.setDecoderMode(trackType, mode);
        PlayerSetting.putDecoderMode(getEngine(), trackType, mode);
        // 切模式立即重建当前播放（EXO 换渲染器集、IJK 重开流读新 mediacodec 开关）：
        // 直播不换台也生效，出错时切模式自救不再对旧渲染器集 prepare。
        // 无当前条目时只写设置，下次起播按新模式构建
        if (!isEmpty() && spec != null && spec.getUrl() != null) restartCurrent();
        callback.onDecodeChanged();
    }

    private void changeDecoder(Runnable change) {
        boolean recover = player.getPlayerError() != null;
        clearPreload();
        change.run();
        if (recover && player.getPlaybackState() == Player.STATE_IDLE) {
            player.prepare();
            App.post(runnable, Constant.TIMEOUT_PLAY);
        }
        callback.onDecodeChanged();
    }

    public boolean canSetAudioSetting() {
        return effects.canSetAudioSetting();
    }

    public AudioEffectBands getAudioSettingBands() {
        return effects.getAudioSettingBands();
    }

    public int getAudioSettingError() {
        return effects.getAudioSettingError();
    }

    @Nullable
    public Runnable observeAudioOutput(Runnable listener) {
        PlayerEngine current = engine;
        if (current == null) return null;
        current.setAudioOutputListener(listener);
        return () -> current.setAudioOutputListener(null);
    }

    // 画质面板订阅效果可用性变化（解码器/DRM/输入格式事件）：多播，后来者不覆盖先来者；
    // 引擎替换时分发器自动转绑新引擎。返回的 Runnable 只退订自己这一份
    @Nullable
    public Runnable observeVideoEffect(Runnable listener) {
        videoEffectListeners.add(listener);
        if (engine != null) engine.setVideoEffectListener(videoEffectDispatcher);
        return () -> {
            videoEffectListeners.remove(listener);
            if (videoEffectListeners.isEmpty() && engine != null) engine.setVideoEffectListener(null);
        };
    }

    public boolean canSetVideoSetting() {
        return effects.canSetVideoSetting();
    }

    public boolean canSetHdrToSdr() {
        return effects.canSetHdrToSdr();
    }

    public List<Integer> getHdrToSdrErrors() {
        return effects.getHdrToSdrErrors();
    }

    public boolean hasHdrToSdrContent() {
        return effects.hasHdrToSdrContent();
    }

    public boolean isSdrVariantSelected() {
        return effects.isSdrVariantSelected();
    }

    public void setHdrToSdrEnabled(boolean enabled) {
        // 与隧道互斥：开转换先关隧道（运行时+持久化），再开转换并立即挂效果
        if (enabled && OutputSetting.isTunnelingEnabled()) setTunnelingEnabled(false);
        VideoSetting.putHdrToSdrEnabled(isLiveContext(), enabled);
        refreshVideoSetting();
    }

    public List<Integer> getVideoSettingErrors() {
        return effects.getVideoSettingErrors();
    }

    @Nullable
    public String getVideoDecoderName() {
        return effects.getVideoDecoderName();
    }

    public boolean supportsVideoSharpness() {
        return effects.supportsVideoSharpness();
    }

    public int getEngine() {
        return engine != null && engine.getType() == PlayerEngine.Type.IJK ? PlayerSetting.ENGINE_IJK : PlayerSetting.ENGINE_EXO;
    }

    public void setEngine(int targetEngine) {
        ijkFallbackActive = exoFallbackActive = false;
        RtspTransport.reset();
        ExoAudioFallback.reset();
        PlayerSetting.putEngine(targetEngine);
        if (isEmpty() || PlayerEngineFactory.matches(engine, spec)) return;
        restartCurrent();
    }

    public ListenableFuture<Void> setAudioPassThrough(@Nullable Player source, boolean enabled) {
        if (isReleased() || player != source) return Futures.immediateCancelledFuture();
        if (engine instanceof ExoPlayerEngine exo) {
            exo.setAudioPassThrough(enabled);
            OutputSetting.putAudioPassThrough(enabled);
        }
        return Futures.immediateVoidFuture();
    }

    @Nullable
    public AudioPassThroughChange getAudioPassThroughChange(@Nullable Player source) {
        AudioPassThroughChange change = audioPassThroughChange;
        return source != null && player == source && change != null && !change.result().isDone() ? change : null;
    }

    public ListenableFuture<Void> setDolbyVisionPolicy(@Nullable Player source, @DolbyVisionPolicy.Mode int policy) {
        if (isReleased() || source != getVideoSettingEventSource()) return Futures.immediateCancelledFuture();
        if (engine instanceof ExoPlayerEngine exo) exo.setDolbyVisionOutputPolicy(policy);
        OutputSetting.putDolbyVisionPolicy(policy);
        return Futures.immediateVoidFuture();
    }

    public boolean canSetTunneling() {
        return engine instanceof ExoPlayerEngine && OutputSetting.getRender() == OutputSetting.RENDER_SURFACE;
    }

    public void setTunnelingEnabled(boolean enabled) {
        // 开隧道需 EXO+Surface 渲染面；关隧道任何引擎下都允许（清持久化）
        if (enabled && !canSetTunneling()) return;
        if (enabled == OutputSetting.isTunnel()) {
            syncTunnelingRuntime();
            return;
        }
        // putTunnel 通知监听器同步运行时选择器并刷新效果；开隧道自动关 HDR 转 SDR（互斥）
        OutputSetting.putTunnel(enabled);
    }

    public String getPositionTime(long delta) {
        return Util.timeMs(Math.clamp(getPosition() + delta, 0, Math.max(0, getDuration())));
    }

    public long getDuration() {
        if (timeshift.isActive()) return timeshift.getDuration();
        long duration = engine.getOriginalDurationMs();
        return duration == C.TIME_UNSET ? player.getDuration() : duration;
    }

    public void setEnding(long endingMs) {
        if (spec != null) spec.setEnding(endingMs);
        if (pendingPreload != null) pendingPreload.spec().setEnding(endingMs);
        if (queuedPreload != null) queuedPreload.spec().setEnding(endingMs);
        if (engine != null) engine.setEnding(endingMs);
    }

    public boolean isEndingManaged() {
        return engine != null && engine.isEndingManaged();
    }

    public String getDurationTime() {
        return Util.timeMs(Math.max(0, getDuration()));
    }

    public void setSub(Sub sub) {
        if (sub == null || sub.isEmpty()) return;
        if (spec != null) spec.setSub(sub);
        if (engine.addSubtitle(sub)) play();
        else startCurrent();
    }

    public DanmakuOptions getDanmakuConfig() {
        return DanmakuSetting.getConfig().buildUpon().setTimeOffsetMs(danmakuTimeOffsetMs).build();
    }

    public void setDanmakuConfig(DanmakuOptions config) {
        danmakuTimeOffsetMs = config.timeOffsetMs;
        callback.onDanmakuConfigChanged(config);
    }

    public void setDanmakuEnabled(boolean enabled) {
        if (danmakuEnabled == enabled) return;
        danmakuEnabled = enabled;
        callback.onDanmakuEnabledChanged(danmakuEnabled);
    }

    public void applySubtitleStyle() {
        if (engine != null) engine.applySubtitleStyle();
    }

    public SubtitleSelectionSnapshot getSubtitleSelectionState() {
        return engine == null ? SubtitleSelectionSnapshot.EMPTY : engine.getSubtitleSelectionState();
    }

    public void setSecondarySubtitleSelection(@Nullable TrackSelectionOverride selection) {
        if (engine == null) return;
        engine.setSecondarySubtitleSelection(selection);
        clearPendingTrackRestore(C.TRACK_TYPE_TEXT, Track.ROLE_SECONDARY);
        if (selection == null) {
            Track.delete(getKey(), C.TRACK_TYPE_TEXT, Track.ROLE_SECONDARY);
            return;
        }
        Track track = TrackUtil.fromSelection(player.getCurrentTracks(), selection, Track.ROLE_SECONDARY);
        if (track != null) track.key(getKey()).save();
    }

    public void sendDanmaku(String text) {
        callback.onDanmakuSent(text);
    }

    public float setSpeed(float speed) {
        if (!applySpeed(speed)) return getSpeed();
        clearSpeedPressState();
        float applied = getSpeed();
        MediaItem item = player.getCurrentMediaItem();
        if (item != null && !isEmpty() && item.mediaId.equals(getKey()) && !isLive()) callback.onSpeedChanged(applied);
        return applied;
    }

    private boolean applySpeed(float speed) {
        if (!player.isCommandAvailable(Player.COMMAND_SET_SPEED_AND_PITCH)) return false;
        player.setPlaybackParameters(player.getPlaybackParameters().withSpeed(SpeedSetting.clamp(speed)));
        return true;
    }

    public boolean startSpeedPress(float speed) {
        float previous = getSpeed();
        if (!applySpeed(speed)) return false;
        if (Float.isNaN(speedBeforePress)) speedBeforePress = previous;
        return true;
    }

    public void endSpeedPress() {
        if (Float.isNaN(speedBeforePress)) return;
        float speed = speedBeforePress;
        clearSpeedPressState();
        applySpeed(speed);
    }

    private void clearSpeedPressState() {
        speedBeforePress = Float.NaN;
    }

    public float toggleSpeed() {
        return setSpeed(getSpeed() == 1 ? SpeedSetting.getLongPress() : 1);
    }

    public boolean supportsSkipSilence() {
        return effects.supportsSkipSilence();
    }

    public boolean isSkipSilence() {
        return effects.isSkipSilence();
    }

    public void setSkipSilenceEnabled(boolean enabled) {
        effects.setSkipSilenceEnabled(enabled);
    }

    public void setTrack(Track track) {
        if (track.isSecondary()) setSecondaryTrack(track);
        else setPrimaryTrack(track);
    }

    private void setSecondaryTrack(Track track) {
        TrackSelectionOverride selection = track.isSelected() ? TrackUtil.findSelection(player, track) : null;
        if (track.isSelected() && selection == null) return;
        engine.restoreSecondarySubtitleSelection(selection);
        track.key(getKey()).save();
        clearPendingTrackRestore(track.getType(), track.getRole());
    }

    private void setPrimaryTrack(Track track) {
        TrackSelectionOverride secondary = track.getType() == C.TRACK_TYPE_TEXT && !track.isSelected()
                ? getSubtitleSelectionState().activeSecondarySelection : null;
        Track promoted = secondary == null ? null : TrackUtil.fromSelection(player.getCurrentTracks(), secondary, Track.ROLE_PRIMARY);
        Track secondaryOff = secondary == null ? null : TrackUtil.fromSelection(player.getCurrentTracks(), secondary, Track.ROLE_SECONDARY);
        if (track.getType() == C.TRACK_TYPE_VIDEO && engine != null) engine.onVideoTrackSwitching();
        if (!TrackUtil.setTrackSelection(player, track)) return;
        if (promoted != null && secondaryOff != null) {
            secondaryOff.setSelected(false);
            secondaryOff.key(getKey()).save();
            promoted.key(getKey()).save();
            clearPendingTrackRestore(C.TRACK_TYPE_TEXT, Track.ROLE_PRIMARY);
            clearPendingTrackRestore(C.TRACK_TYPE_TEXT, Track.ROLE_SECONDARY);
            return;
        }
        track.key(getKey()).save();
        clearPendingTrackRestore(track.getType(), track.getRole());
        if (track.getType() == C.TRACK_TYPE_AUDIO) refreshPreloadAudioSelection();
    }

    public void setVideoSetting(int preset) {
        effects.setVideoSetting(preset);
    }

    public void refreshVideoSetting() {
        effects.refreshVideoSetting();
    }

    public void previewVideoSetting(boolean original) {
        effects.previewVideoSetting(original);
    }

    public void setAudioSetting(int preset) {
        effects.setAudioSetting(preset);
    }

    public void refreshAudioSetting() {
        effects.refreshAudioSetting();
    }

    public void previewAudioSetting(boolean original) {
        effects.previewAudioSetting(original);
    }

    // While a DLNA cast session is live the TV owns playback; a local
    // play (manual tap, episode switch autoplay) would double-play.
    // The cast layer flips this and resumes through resumeFromCast().
    private static volatile boolean castActive;
    private static volatile long castBlockToastAt;

    public static void setCastActive(boolean active) {
        castActive = active;
    }

    public static boolean isCastActive() {
        return castActive;
    }

    private static void notifyCastBlocked() {
        long now = System.currentTimeMillis();
        if (now - castBlockToastAt > 3000) {
            castBlockToastAt = now;
            Notify.show(R.string.cast_local_blocked);
        }
    }

    public void play() {
        if (castActive) {
            notifyCastBlocked();
            return;
        }
        player.play();
    }

    /** Local resume when a cast session ends; bypasses the cast guard. */
    public void resumeFromCast(long positionMs, boolean live, boolean wasPlaying, boolean foreground) {
        if (live) {
            if (wasPlaying && foreground) player.play();
            return;
        }
        if (positionMs > 0) {
            if (timeshift.isActive()) timeshift.seekTo(positionMs);
            else player.seekTo(positionMs);
        }
        // Never start sounding from the background, and never turn a
        // pre-cast pause into playback: position is restored either way.
        if (wasPlaying && foreground) player.play();
        else player.pause();
    }

    public void pause() {
        player.pause();
    }

    public void stop() {
        App.removeCallbacks(runnable);
        clearStallState();
        timeshift.clear();
        endSpeedPress();
        pendingPreload = null;
        queuedPreload = null;
        engine.stop();
        stopParse();
    }

    public void clearMediaItems() {
        App.removeCallbacks(runnable);
        clearStallState();
        timeshift.clear();
        endSpeedPress();
        clearPreload();
        player.clearMediaItems();
        applySpeed(SpeedSetting.NORMAL);
        setDanmakuConfig(DanmakuSetting.getConfig());
    }

    public void prepareForReplacement() {
        timeshift.clear();
        endSpeedPress();
        reset();
        clearPreload();
        stopParse();
    }

    public boolean isRepeatOne() {
        return player.getRepeatMode() == Player.REPEAT_MODE_ONE;
    }

    public void setRepeatOne(boolean repeat) {
        player.setRepeatMode(repeat ? Player.REPEAT_MODE_ONE : Player.REPEAT_MODE_OFF);
    }

    public void replay(long positionMs) {
        if (timeshift.isActive()) timeshift.seekTo(positionMs);
        else if (positionMs == C.TIME_UNSET) player.seekToDefaultPosition();
        else player.seekTo(positionMs);
        play();
    }

    public void seekTo(long time) {
        if (timeshift.isActive()) timeshift.seekTo(time);
        else player.seekTo(time);
    }

    public long getTextOffsetMs() {
        return getSubtitleOffsets().primaryMs;
    }

    public void setTextOffsetMs(long offsetMs) {
        SubtitleDelay offsets = getSubtitleOffsets();
        setSubtitleOffsets(new SubtitleDelay(offsetMs, offsets.secondaryMs));
    }

    public SubtitleDelay getSubtitleOffsets() {
        return engine == null ? SubtitleDelay.EMPTY : engine.getSubtitleOffsets();
    }

    public void setSubtitleOffsets(SubtitleDelay offsets) {
        if (engine != null && engine.supportsSubtitleOffsets()) engine.setSubtitleOffsets(offsets);
    }

    public boolean supportsSubtitleOffsets() {
        return engine != null && engine.supportsSubtitleOffsets();
    }

    // 官方 Player 无音频偏移 API：仅保存数值（供设置界面与命令读写，不作用于渲染）
    private long audioOffsetMs;

    public long getAudioOffsetMs() {
        return audioOffsetMs;
    }

    public void setAudioOffsetMs(long offsetMs) {
        audioOffsetMs = offsetMs;
    }

    // READY 时界面层调 reset 只为撤起播超时：不得清卡顿自愈标记，
    // 否则重载后短暂 READY 又冻住的流每轮都清标记、无限重载永不报错。
    // 卡顿状态在新条目/stop/clear 时由 clearStallState 清理
    public void reset() {
        App.removeCallbacks(runnable);
        App.removeCallbacks(stallRunnable);
        refreshAttempted = false;
    }

    public void clear() {
        App.removeCallbacks(runnable);
        clearStallState();
        spec = null;
    }

    private void clearStallState() {
        App.removeCallbacks(stallRunnable);
        stallReady = false;
        stallRecoveryAttempted = false;
        stallRecoveryPosition = C.TIME_UNSET;
        readySinceMs = 0;
    }

    public boolean preload(PlaySpec spec, long startPositionMs, Object tag) {
        if (!canPreloadNext() || spec == null || !PlayerEngineFactory.canPreload(engine, spec)) return false;
        clearPreload();
        PendingPreload preload = new PendingPreload(spec.checkUa(), Math.max(0, startPositionMs), tag);
        pendingPreload = preload;
        startPreloadIfReady();
        return pendingPreload == preload || queuedPreload == preload;
    }

    public boolean seekToPreloaded(Object tag) {
        return queuedPreload != null && queuedPreload.tag() == tag && engine.seekToNext();
    }

    public void clearPreload() {
        pendingPreload = null;
        queuedPreload = null;
        if (engine != null) engine.clearPreload();
    }

    public void bindPlayerView(PlayerView playerView) {
        activeManager = new WeakReference<>(this);
        resolveTunnelHdrConflict();
        // 非活跃期间隧道运行时可能已变（同步被去重跳过），成为活跃者时补同步
        syncTunnelingRuntime();
        if (engine != null) engine.bindPlayerView(playerView);
    }

    public void resetTrack() {
        pendingTrackRestore.clear();
        fallbackTrackRestore.clear();
        TrackUtil.reset(player);
        refreshPreloadAudioSelection();
    }

    private void handleRefreshError(PlaybackException e) {
        if (!refreshAttempted) {
            refreshAttempted = true;
            if (callback.onRefresh()) return;
        }
        // 刷新重解析仍失败：再试引擎兜底（EXO→IJK / IJK→EXO）与 RTSP 切 UDP，都不行才报错
        if (!tryEngineFallback(e) && !tryRtspUdpFallback(e)) callback.onError(errorMessageFor(e));
    }

    private boolean isDecodingError(PlaybackException e) {
        return switch (e.errorCode) {
            case PlaybackException.ERROR_CODE_DECODING_FAILED,
                 PlaybackException.ERROR_CODE_DECODING_FORMAT_UNSUPPORTED,
                 PlaybackException.ERROR_CODE_DECODING_FORMAT_EXCEEDS_CAPABILITIES,
                 PlaybackException.ERROR_CODE_DECODER_QUERY_FAILED,
                 PlaybackException.ERROR_CODE_DECODER_INIT_FAILED -> true;
            default -> false;
        };
    }

    private String errorMessageFor(PlaybackException e) {
        if (engine != null && engine.getType() == PlayerEngine.Type.EXO && isDecodingError(e)) {
            if (getDecoderMode(C.TRACK_TYPE_VIDEO) == DecodeMode.HARDWARE) return ResUtil.getString(R.string.error_hardware_video_decoder_unsupported);
            if (getDecoderMode(C.TRACK_TYPE_VIDEO) == DecodeMode.SOFTWARE) return ResUtil.getString(R.string.error_software_video_decoder_unsupported);
        }
        return engine.getErrorMessage(e);
    }

    private void restartCurrent() {
        if (spec == null || spec.getUrl() == null) return;
        endSpeedPress();
        PlayerEngine.Type previousType = engine.getType();
        boolean replaying = timeshift.isReplaying();
        boolean live = player.isCurrentMediaItemLive() && player.isCurrentMediaItemDynamic() && !replaying;
        long timeshiftMediaPositionMs = replaying ? player.getCurrentPosition() : C.TIME_UNSET;
        PlaybackSnapshot snapshot = PlaybackSnapshot.capture(this);
        ensureEngine(spec.checkUa());
        boolean engineTypeChanged = previousType != engine.getType();
        long startPositionMs = live && engineTypeChanged ? C.TIME_UNSET : snapshot.positionMs();
        restartMedia(engineTypeChanged, startPositionMs, timeshiftMediaPositionMs);
        snapshot.restorePlayerState(this);
    }

    private void restartMedia(boolean engineTypeChanged, long startPositionMs, long timeshiftMediaPositionMs) {
        if (!engineTypeChanged && timeshift.isActive()) {
            timeshift.onSourceRestart();
            setMediaItem(Constant.TIMEOUT_PLAY, timeshiftMediaPositionMs, false);
        } else {
            startCurrent(startPositionMs);
        }
    }

    private void onPlayTimeout() {
        if (player == null || spec == null) return;
        int state = player.getPlaybackState();
        if (state == Player.STATE_READY || state == Player.STATE_ENDED) return;
        // 暂停中不判超时（起播缓冲时暂停、恢复类重试暂停态挂死都不误杀），恢复播放后再计时
        if (!player.getPlayWhenReady()) {
            App.post(runnable, Constant.TIMEOUT_PLAY);
            return;
        }
        // RTSP TCP 起播挂死（无轨道、无报错）先切 UDP 重试一次；已出画后卡死不切（TCP 已证明能通）
        if (!stallReady && tryRtspUdpFallback(null)) return;
        callback.onError(ResUtil.getString(R.string.error_play_timeout));
        stop();
    }

    // 引擎兜底（每条目每方向只兜一次，不改持久化引擎设置，下一条目仍按设置走）：
    // EXO 报解析/解码/音频/IO 类错误（官方提取器拆不开、硬解解不动、地址类错误刷新仍失败）
    // 且引擎内 FFmpeg 提取器重试也已失败时，自动换 IJK 原位置续播；DRM/时移不切。
    // 反向：默认 IJK 时失败换 EXO（DRM/DASH/HDR 等 EXO 能播的流不再只换线/换源）；
    // 已由 EXO 兜底切到 IJK 的不再回切，避免两引擎来回切
    private boolean tryEngineFallback(PlaybackException e) {
        if (spec == null || spec.getUrl() == null || engine == null || timeshift.isActive()) return false;
        if (engine.getType() == PlayerEngine.Type.EXO) {
            // 已由 IJK 兜底切到 EXO 的不再切回刚失败的 IJK；硬解模式下解码失败
            // 不切 IJK 绕过硬解意图（提示切模式，见 errorMessageFor）
            if (exoFallbackActive || parsingFallbackAttempted || spec.getDrm() != null || !isIjkFallbackError(e)) return false;
            if (getDecoderMode(C.TRACK_TYPE_VIDEO) == DecodeMode.HARDWARE && isDecodingError(e)) return false;
            parsingFallbackAttempted = true;
            ijkFallbackActive = true;
            switchEngineFallback(PlayerEngine.Type.IJK);
            return true;
        }
        if (engine.getType() == PlayerEngine.Type.IJK) {
            if (ijkFallbackActive || exoFallbackAttempted) return false;
            exoFallbackAttempted = true;
            exoFallbackActive = true;
            switchEngineFallback(PlayerEngine.Type.EXO);
            return true;
        }
        return false;
    }

    // EXO 音频 FFmpeg 兜底：音频解码初始化/解码失败（典型为播放列表声明 AAC、
    // 实际 MP2，选轨绑了 MediaCodec 后初始化失败）时，先在 EXO 内切 FFmpeg 音频
    // 渲染器重建重试一次（ExoAudioFallback 状态，新条目重置），仍失败再走引擎兜底切 IJK。
    // DRM 音频 FFmpeg 解不了、时移重建无意义，均不切
    private boolean tryExoAudioFallback(PlaybackException e) {
        if (spec == null || spec.getUrl() == null || engine == null || timeshift.isActive()) return false;
        if (engine.getType() != PlayerEngine.Type.EXO || spec.getDrm() != null) return false;
        if (!isAudioDecodingError(e)) return false;
        if (!ExoAudioFallback.fallbackToFfmpeg()) return false;
        Log.e("TV-Playback", "exoAudioFallback to ffmpeg code=" + e.getErrorCodeName());
        PlaybackSnapshot snapshot = PlaybackSnapshot.capture(this);
        boolean live = player.isCurrentMediaItemLive() && player.isCurrentMediaItemDynamic();
        // 直接换新 EXO 引擎（新渲染器集只留 FFmpeg 音频）；不走 ensureEngine，
        // 它在 exoFallbackActive（IJK 兜底切来的 EXO）时会跳过重建、重试仍绑旧渲染器
        replaceEngine(PlayerEngineFactory.create(PlayerEngine.Type.EXO, listener));
        startCurrent(live ? C.TIME_UNSET : snapshot.positionMs());
        snapshot.restorePlayerState(this);
        notifyDanmakuSourceChanged();
        return true;
    }

    private boolean isAudioDecodingError(PlaybackException e) {
        boolean audio = e instanceof ExoPlaybackException exo
                && exo.rendererFormat != null
                && exo.rendererFormat.sampleMimeType != null
                && exo.rendererFormat.sampleMimeType.startsWith("audio/");
        if (!audio) return false;
        return switch (e.errorCode) {
            case PlaybackException.ERROR_CODE_DECODER_INIT_FAILED,
                 PlaybackException.ERROR_CODE_DECODING_FAILED,
                 PlaybackException.ERROR_CODE_DECODING_FORMAT_UNSUPPORTED,
                 PlaybackException.ERROR_CODE_DECODING_FORMAT_EXCEEDS_CAPABILITIES,
                 PlaybackException.ERROR_CODE_DECODER_QUERY_FAILED -> true;
            default -> false;
        };
    }

    // RTSP 传输兜底：默认 TCP，引擎兜底也失败（或起播超时挂死）后切 UDP 在当前引擎重试一次，
    // 覆盖只支持 UDP 的摄像头/老 PLTV 源；每条目只切一次（RtspTransport 状态，新条目重置回 TCP）。
    // 只认 IO 类错误（传输层失败），解码类错误切传输没用、不拖延报错。e 为 null 表示起播超时。
    private boolean tryRtspUdpFallback(@Nullable PlaybackException e) {
        if (spec == null || !RtspTransport.isRtsp(spec.getUrl()) || engine == null || timeshift.isActive()) return false;
        if (e != null && !isRtspTransportError(e)) return false;
        if (!RtspTransport.fallbackToUdp()) return false;
        PlaybackSnapshot snapshot = PlaybackSnapshot.capture(this);
        boolean live = player.isCurrentMediaItemLive() && player.isCurrentMediaItemDynamic();
        startCurrent(live ? C.TIME_UNSET : snapshot.positionMs());
        snapshot.restorePlayerState(this);
        notifyDanmakuSourceChanged();
        return true;
    }

    private boolean isRtspTransportError(PlaybackException e) {
        return switch (e.errorCode) {
            case PlaybackException.ERROR_CODE_IO_UNSPECIFIED,
                 PlaybackException.ERROR_CODE_IO_NETWORK_CONNECTION_FAILED,
                 PlaybackException.ERROR_CODE_IO_NETWORK_CONNECTION_TIMEOUT,
                 PlaybackException.ERROR_CODE_IO_BAD_HTTP_STATUS,
                 PlaybackException.ERROR_CODE_IO_FILE_NOT_FOUND,
                 PlaybackException.ERROR_CODE_IO_INVALID_HTTP_CONTENT_TYPE,
                 PlaybackException.ERROR_CODE_IO_CLEARTEXT_NOT_PERMITTED,
                 PlaybackException.ERROR_CODE_IO_NO_PERMISSION,
                 PlaybackException.ERROR_CODE_IO_READ_POSITION_OUT_OF_RANGE -> true;
            default -> false;
        };
    }

    private void switchEngineFallback(PlayerEngine.Type type) {
        PlaybackSnapshot snapshot = PlaybackSnapshot.capture(this);
        boolean live = player.isCurrentMediaItemLive() && player.isCurrentMediaItemDynamic();
        replaceEngine(PlayerEngineFactory.create(type, listener));
        startCurrent(live ? C.TIME_UNSET : snapshot.positionMs());
        snapshot.restorePlayerState(this);
        notifyDanmakuSourceChanged();
    }

    private boolean isIjkFallbackError(PlaybackException e) {
        return switch (e.errorCode) {
            case PlaybackException.ERROR_CODE_PARSING_CONTAINER_UNSUPPORTED,
                 PlaybackException.ERROR_CODE_PARSING_CONTAINER_MALFORMED,
                 PlaybackException.ERROR_CODE_PARSING_MANIFEST_UNSUPPORTED,
                 PlaybackException.ERROR_CODE_PARSING_MANIFEST_MALFORMED,
                 // 解码类：硬解能初始化但解不动（MTK 常见）/格式不支持/超能力，IJK 软解兜底
                 PlaybackException.ERROR_CODE_DECODING_FAILED,
                 PlaybackException.ERROR_CODE_DECODING_FORMAT_UNSUPPORTED,
                 PlaybackException.ERROR_CODE_DECODING_FORMAT_EXCEEDS_CAPABILITIES,
                 PlaybackException.ERROR_CODE_DECODER_QUERY_FAILED,
                 PlaybackException.ERROR_CODE_DECODER_INIT_FAILED,
                 PlaybackException.ERROR_CODE_AUDIO_TRACK_INIT_FAILED,
                 PlaybackException.ERROR_CODE_AUDIO_TRACK_WRITE_FAILED,
                 // IO 类已在引擎内重试/刷新过仍失败，换引擎再试
                 PlaybackException.ERROR_CODE_IO_UNSPECIFIED,
                 PlaybackException.ERROR_CODE_IO_NETWORK_CONNECTION_FAILED,
                 PlaybackException.ERROR_CODE_IO_NETWORK_CONNECTION_TIMEOUT,
                 PlaybackException.ERROR_CODE_IO_BAD_HTTP_STATUS,
                 PlaybackException.ERROR_CODE_IO_FILE_NOT_FOUND,
                 PlaybackException.ERROR_CODE_IO_INVALID_HTTP_CONTENT_TYPE,
                 PlaybackException.ERROR_CODE_IO_CLEARTEXT_NOT_PERMITTED,
                 PlaybackException.ERROR_CODE_IO_NO_PERMISSION,
                 PlaybackException.ERROR_CODE_IO_READ_POSITION_OUT_OF_RANGE -> true;
            default -> false;
        };
    }

    // 播放中卡顿看门狗（仿 TVBoxOS）：起播成功后中途卡在 BUFFERING 且无任何推进，
    // 先重载一次自愈（点播原位置、直播回边缘）；自愈后再卡死才按播放超时报错。
    // 直播同样覆盖（冻住不报错不再永远转圈，超时后上层换线）；
    // 暂停态不计时，恢复播放时由 onPlayWhenReadyChanged 重新布防
    private void armStallCheck() {
        App.removeCallbacks(stallRunnable);
        if (!stallReady || player == null || spec == null) return;
        if (!player.getPlayWhenReady() || timeshift.isActive()) return;
        // 自愈后已持续播放足够久（READY 持续 15 秒或位置推进 5 秒）才允许下一次自愈，
        // 短暂 READY 又冻住不重置标记，避免无限重载
        if (stallRecoveryAttempted && ((readySinceMs > 0 && System.currentTimeMillis() - readySinceMs >= 15_000)
                || (stallRecoveryPosition != C.TIME_UNSET && player.getCurrentPosition() - stallRecoveryPosition >= 5000))) {
            stallRecoveryAttempted = false;
            stallRecoveryPosition = C.TIME_UNSET;
        }
        stallPosition = player.getCurrentPosition();
        stallBufferedPosition = player.getBufferedPosition();
        App.post(stallRunnable, Constant.TIMEOUT_STALL);
    }

    private void onStallCheck() {
        if (player == null || spec == null || !stallReady) return;
        if (player.getPlaybackState() != Player.STATE_BUFFERING || !player.getPlayWhenReady() || timeshift.isActive()) return;
        long position = player.getCurrentPosition();
        long buffered = player.getBufferedPosition();
        if (position != stallPosition || buffered > stallBufferedPosition) {
            if (stallRecoveryAttempted && stallRecoveryPosition != C.TIME_UNSET && position - stallRecoveryPosition >= 5000) {
                stallRecoveryAttempted = false;
                stallRecoveryPosition = C.TIME_UNSET;
            }
            stallPosition = position;
            stallBufferedPosition = buffered;
            App.post(stallRunnable, Constant.TIMEOUT_STALL);
            return;
        }
        if (stallRecoveryAttempted) {
            onPlayTimeout();
            return;
        }
        stallRecoveryAttempted = true;
        stallRecoveryPosition = position;
        boolean live = player.isCurrentMediaItemLive() && player.isCurrentMediaItemDynamic();
        startCurrent(live ? C.TIME_UNSET : position);
    }

    private void ensureEngine(PlaySpec spec) {
        // 起播/重启前解双开：运行时选择器同步关隧道后再判引擎是否需重建，避免隧道赢、转换静默不生效
        resolveTunnelHdrConflict();
        // 引擎兜底切走后，重启当前条目不能按设置把引擎换回，否则兜底被立即撤销
        if (ijkFallbackActive && engine != null && engine.getType() == PlayerEngine.Type.IJK) return;
        if (exoFallbackActive && engine != null && engine.getType() == PlayerEngine.Type.EXO) return;
        if (PlayerEngineFactory.matches(engine, spec)) return;
        replaceEngine(PlayerEngineFactory.create(spec, listener));
    }

    private void replaceEngine(PlayerEngine replacement) {
        PlayerEngine old = engine;
        player.removeListener(listener);
        // 先断开并释放旧引擎再绑新引擎：旧引擎（尤其 IJK）还占着 Surface 时，
        // 新 EXO 效果管线在同一 Surface 上建 EGL surface 会 EGL_BAD_ALLOC
        player.clearVideoSurface();
        old.release();
        engine = replacement;
        setPlayer(engine.getPlayer());
        if (!videoEffectListeners.isEmpty()) {
            engine.setVideoEffectListener(videoEffectDispatcher);
            videoEffectDispatcher.run();
        }
    }

    public boolean browse(Result result, String key, MediaMetadata metadata, long startPositionMs) {
        reset();
        clear();
        stopParse();
        spec = PlaySpec.from(result, key, metadata);
        boolean needsParse = result.needParse() || result.isUseParse();
        if (needsParse) player.stop();
        startMediaItem(Constant.TIMEOUT_PLAY, startPositionMs, true, false);
        if (!browseItemReady) return false;
        pendingStartPositionMs = startPositionMs;
        browseResult = needsParse || player.getPlaybackState() == Player.STATE_IDLE ? result : null;
        return true;
    }

    public void prepareBrowse() {
        Result result = browseResult;
        browseResult = null;
        if (result != null && (result.needParse() || result.isUseParse())) {
            parse(spec.getKey(), result, result.isUseParse(), spec.getMetadata(), pendingStartPositionMs);
            browsePreparing = true;
        } else if (!browsePreparing && (result == null || browseItemReady) && player.getPlaybackState() == Player.STATE_IDLE) {
            App.post(runnable, Constant.TIMEOUT_PLAY);
            player.prepare();
            if (castActive) player.setPlayWhenReady(false);
            callback.onPrepare();
        }
    }

    public void cancelBrowse() {
        if (browseResult == null && !browsePreparing) return;
        stop();
        clearMediaItems();
    }

    public void start(PlaySpec spec, long timeout) {
        start(spec, timeout, C.TIME_UNSET);
    }

    public void start(PlaySpec spec, long timeout, long startPositionMs) {
        stopParse();
        clearSniffCandidates();
        this.spec = spec;
        setMediaItem(timeout, startPositionMs, true);
    }

    public void parse(String key, Result result, boolean useParse, MediaMetadata metadata) {
        parse(key, result, useParse, metadata, C.TIME_UNSET);
    }

    public void parse(String key, Result result, boolean useParse, MediaMetadata metadata, long startPositionMs) {
        parse(PlaySpec.fromParse(result, key, metadata), result, useParse, startPositionMs);
    }

    public void parse(PlaySpec spec, Result result, boolean useParse, long startPositionMs) {
        stopParse();
        clearSniffCandidates();
        pendingStartPositionMs = startPositionMs;
        this.spec = spec;
        parseJob = ParseJob.create(this).start(result, useParse);
    }

    private void stopParse() {
        if (parseJob != null) parseJob.stop();
        parseJob = null;
        pendingStartPositionMs = C.TIME_UNSET;
        browseResult = null;
        browsePreparing = false;
    }

    private void setMediaItem(long timeout, long startPositionMs, boolean newMedia) {
        if (spec == null || spec.getUrl() == null) return;
        startMediaItem(timeout, startPositionMs, newMedia, true);
    }

    private void startMediaItem(long timeout, long startPositionMs, boolean newMedia, boolean prepare) {
        endSpeedPress();
        if (newMedia) {
            parsingFallbackAttempted = exoFallbackAttempted = exoFallbackActive = ijkFallbackActive = false;
            RtspTransport.reset();
            ExoAudioFallback.reset();
            fallbackTrackRestore.clear();
            clearStallState();
        }
        if (newMedia && refreshAttempted) spec.refresh();
        MediaItem current = player.getCurrentMediaItem();
        boolean newContent = newMedia && (current == null || !TextUtils.equals(current.mediaId, spec.getKey()));
        boolean playWhenReady = player.getPlayWhenReady();
        ensureEngine(spec.checkUa());
        if (newMedia) timeshift.start(spec);
        Float initialSpeed = spec.getInitialSpeed();
        if (newMedia && initialSpeed != null) applySpeed(initialSpeed);
        else if (newContent) applySpeed(SpeedSetting.NORMAL);
        if (newContent) setDanmakuConfig(DanmakuSetting.getConfig());
        beginPlaybackAttempt(newMedia);
        if (newMedia) engine.prepareForNewMedia();
        pendingPreload = null;
        queuedPreload = null;
        initTrack = false;
        pendingTrackRestore.clear();
        if (!prepare) {
            browseItemReady = engine.setMediaItem(spec, startPositionMs);
            player.setPlayWhenReady(castActive ? false : playWhenReady);
        } else if (browsePreparing) {
            prepareBrowseItem(startPositionMs, castActive ? false : playWhenReady);
        } else if (castActive) {
            // 投屏中切集/自动下一集：本机只装载暂停，不出声双播（电视仍播旧集，
            // 停投后按新条目恢复）；提示与 play() 守卫共用节流
            if (engine.setMediaItem(spec, startPositionMs)) {
                player.prepare();
                player.setPlayWhenReady(false);
            }
            notifyCastBlocked();
        } else {
            engine.start(spec, startPositionMs);
        }
        notifyDanmakuSourceChanged();
        if (prepare) {
            App.post(runnable, timeout);
            callback.onPrepare();
        }
    }

    private void prepareBrowseItem(long startPositionMs, boolean playWhenReady) {
        if (engine.setMediaItem(spec, startPositionMs)) {
            player.setPlayWhenReady(playWhenReady);
            player.prepare();
        }
        browsePreparing = false;
    }

    private void startCurrent() {
        startCurrent(getPosition());
    }

    // 播放页调整数据源相关设置（如多线程数）后立即生效：以当前进度重建当前条目的媒体源；
    // 仅 EXO 且正在播放/缓冲时执行，IJK 不受该类设置影响、时移中重建无意义，均跳过
    public void restartForDataSourceChange() {
        if (spec == null || spec.getUrl() == null || isReleased() || engine == null) return;
        if (engine.getType() != PlayerEngine.Type.EXO || timeshift.isActive()) return;
        int state = player.getPlaybackState();
        if (state != Player.STATE_READY && state != Player.STATE_BUFFERING) return;
        boolean live = player.isCurrentMediaItemLive() && player.isCurrentMediaItemDynamic();
        startCurrent(live ? C.TIME_UNSET : getPosition());
    }

    private void startCurrent(long startPositionMs) {
        if (timeshift.isActive()) timeshift.seekTo(startPositionMs);
        else setMediaItem(Constant.TIMEOUT_PLAY, startPositionMs, false);
    }

    void applyTimeshift(String url, String format, Map<String, String> headers) {
        boolean playWhenReady = player.getPlayWhenReady();
        spec.setUrl(url);
        spec.setFormat(format);
        spec.setHeaders(new HashMap<>(headers));
        setMediaItem(Constant.TIMEOUT_PLAY, C.TIME_UNSET, false);
        player.setPlayWhenReady(playWhenReady);
    }

    void onTimeshiftChanged() {
        callback.onTimeshiftChanged();
    }

    void onTimeshiftError() {
        Notify.show(R.string.error_play_url);
    }

    private void startPreloadIfReady() {
        PendingPreload preload = pendingPreload;
        if (preload == null || player.getPlaybackState() != Player.STATE_READY) return;
        pendingPreload = null;
        queuedPreload = preload;
        if (!engine.preload(preload.spec(), preload.startPositionMs(), () -> onPreloadError(preload))) onPreloadError(preload);
    }

    private void refreshPreloadAudioSelection() {
        if (engine instanceof ExoPlayerEngine exo) exo.updatePreloadAudioPreference();
    }

    private void onPreloadError(PendingPreload preload) {
        if (pendingPreload != preload && queuedPreload != preload) return;
        clearPreload();
        callback.onPreloadError(preload.tag());
    }

    @Nullable
    public Uri getSelectedDanmakuUri() {
        Danmaku item = spec != null ? spec.getSelectedDanmaku() : null;
        Uri uri = item == null ? null : item.getUri();
        return timeshift.isReplaying() && LiveDanmaku.isLive(uri) ? null : uri;
    }

    public void setDanmaku(Danmaku item) {
        if (spec == null) return;
        spec.selectDanmaku(item);
        notifyDanmakuSourceChanged();
    }

    public void clearDanmaku() {
        if (spec == null) return;
        spec.clearDanmaku();
        notifyDanmakuSourceChanged();
    }

    public void toggleDanmaku(Danmaku item) {
        if (spec == null) return;
        spec.toggleDanmaku(item);
        notifyDanmakuSourceChanged();
    }

    public void addDanmaku(Danmaku item) {
        if (spec != null) spec.addDanmaku(item);
    }

    @Override
    public void onParseSuccess(Map<String, String> headers, String url, String from) {
        clearSniffCandidates();
        if (!TextUtils.isEmpty(from)) Notify.show(ResUtil.getString(R.string.parse_from, from));
        if (headers != null) headers.remove(HttpHeaders.RANGE);
        if (spec != null) spec.setHeaders(headers);
        if (spec != null) spec.setUrl(url);
        setMediaItem(Constant.TIMEOUT_PLAY, pendingStartPositionMs, true);
        pendingStartPositionMs = C.TIME_UNSET;
    }

    @Override
    public void onParseCandidates(List<ParseCandidate> candidates, String from) {
        if (spec == null || candidates == null || candidates.isEmpty()) return;
        sniffCandidates = List.copyOf(candidates);
        sniffIndex = 0;
        for (int i = 0; i < candidates.size(); i++) {
            if (candidates.get(i).url().equals(spec.getUrl())) {
                sniffIndex = i;
                break;
            }
        }
        callback.onMediaOptionsChanged();
    }

    private void clearSniffCandidates() {
        sniffCandidates = List.of();
        sniffIndex = -1;
    }

    public List<ParseCandidate> getSniffCandidates() {
        return sniffCandidates;
    }

    public int getSniffIndex() {
        return sniffIndex;
    }

    /** 切换到另一个嗅探地址播放，保持当前进度。 */
    public void playSniffCandidate(int index) {
        if (spec == null || player == null || index < 0 || index >= sniffCandidates.size() || index == sniffIndex) return;
        ParseCandidate candidate = sniffCandidates.get(index);
        sniffIndex = index;
        long position = player.getCurrentPosition();
        Map<String, String> headers = new HashMap<>(candidate.headers());
        headers.remove(HttpHeaders.RANGE);
        spec.setHeaders(headers);
        spec.setUrl(candidate.url());
        setMediaItem(Constant.TIMEOUT_PLAY, position, true);
        callback.onMediaOptionsChanged();
    }

    @Override
    public void onParseError() {
        pendingStartPositionMs = C.TIME_UNSET;
        callback.onError(ResUtil.getString(R.string.error_play_parse));
    }

    public interface Callback {

        default void onSpeedChanged(float speed) {
        }

        default void onTimeshiftChanged() {
        }

        default void onPreloadError(Object tag) {
        }

        default void onPreloadTransition(Object tag, long oldPositionMs, long oldDurationMs) {
        }

        void onPrepare();

        void onTracksChanged();

        void onDecodeChanged();

        void onMediaOptionsChanged();

        void onError(String msg);

        boolean onRefresh();

        void onPlayerRebuild(Player newPlayer);

        void onDanmakuSourceChanged(@Nullable Uri uri);

        void onDanmakuConfigChanged(DanmakuOptions config);

        void onDanmakuEnabledChanged(boolean enabled);

        void onDanmakuSent(String text);
    }

    public record AudioPassThroughChange(boolean enabled, ListenableFuture<Void> result) {
    }

    private record PendingPreload(PlaySpec spec, long startPositionMs, Object tag) {
    }

    private void restoreTrackSelection() {
        pendingTrackRestore.clear();
        List<Track> tracks = new ArrayList<>(Track.find(getKey()));
        // 引擎切换/换提取器前捕获的手动选轨优先于持久化选轨（同类型同角色替换）
        for (Track fallback : fallbackTrackRestore) {
            tracks.removeIf(track -> track.getType() == fallback.getType() && track.getRole() == fallback.getRole());
            tracks.add(fallback);
        }
        fallbackTrackRestore.clear();
        Track secondary = tracks.stream().filter(Track::isSecondary).findFirst().orElse(null);
        if (secondary != null) engine.restoreSecondarySubtitleSelection(null);
        pendingTrackRestore.addAll(TrackUtil.setTrackSelection(player, tracks));
        if (secondary != null && secondary.isSelected()) {
            TrackSelectionOverride selection = TrackUtil.findSelection(player, secondary);
            if (selection != null) engine.restoreSecondarySubtitleSelection(selection);
            else pendingTrackRestore.add(secondary);
        }
        engine.onTrackRestoreRequested();
    }

    private void retryPendingTrackSelection() {
        List<Track> pending = new ArrayList<>(pendingTrackRestore);
        pendingTrackRestore.clear();
        for (Track track : pending) if (!track.isSecondary() && !TrackUtil.setTrackSelection(player, track)) pendingTrackRestore.add(track);
        for (Track track : pending) if (track.isSecondary()) restoreSecondaryTrack(track);
    }

    private void restoreSecondaryTrack(Track track) {
        TrackSelectionOverride selection = TrackUtil.findSelection(player, track);
        if (selection == null) pendingTrackRestore.add(track);
        else engine.restoreSecondarySubtitleSelection(selection);
    }

    private void clearPendingTrackRestore(int type, int role) {
        pendingTrackRestore.removeIf(track -> track.getType() == type && track.getRole() == role);
        // 手动选轨后，之前捕获的待恢复选轨不得再盖回手动选择
        fallbackTrackRestore.removeIf(track -> track.getType() == type && track.getRole() == role);
    }

    private long getPreviousDuration(int mediaItemIndex) {
        Timeline timeline = player.getCurrentTimeline();
        long duration = mediaItemIndex >= 0 && mediaItemIndex < timeline.getWindowCount()
                ? timeline.getWindow(mediaItemIndex, new Timeline.Window()).getDurationMs() : C.TIME_UNSET;
        long originalDuration = engine.getOriginalDurationMs();
        if (originalDuration != C.TIME_UNSET) duration = originalDuration;
        return duration;
    }

    private void applyPreloadTransition(PendingPreload preload, PlaySpec next, long oldPositionMs, long duration) {
        queuedPreload = null;
        spec = next;
        beginPlaybackAttempt(true);
        endSpeedPress();
        initTrack = false;
        pendingTrackRestore.clear();
        parsingFallbackAttempted = exoFallbackAttempted = exoFallbackActive = ijkFallbackActive = false;
        RtspTransport.reset();
        ExoAudioFallback.reset();
        fallbackTrackRestore.clear();
        clearStallState();
        reset();
        callback.onPreloadTransition(preload.tag(), oldPositionMs, duration);
        notifyDanmakuSourceChanged();
        if (!player.getCurrentTracks().isEmpty()) {
            initTrack = true;
            restoreTrackSelection();
            callback.onTracksChanged();
        }
    }

    private record PlaybackSnapshot(long positionMs, boolean playWhenReady, PlaybackParameters playbackParameters, int repeatMode, float volume, long audioOffsetMs, SubtitleDelay subtitleOffsets, List<Track> tracks) {

        private static PlaybackSnapshot capture(PlayerManager manager) {
            Player player = manager.player;
            float volume = player.isCommandAvailable(Player.COMMAND_GET_VOLUME) ? player.getVolume() : Float.NaN;
            int repeatMode = player.getRepeatMode();
            // 手动选轨随快照走：切引擎后 TrackGroup 身份已变，靠格式描述在新轨道上重新匹配
            List<Track> tracks = TrackUtil.captureSelections(player, false);
            return new PlaybackSnapshot(manager.getPosition(), player.getPlayWhenReady(), player.getPlaybackParameters(), repeatMode, volume, manager.getAudioOffsetMs(), manager.getSubtitleOffsets(), tracks);
        }

        private void restorePlayerState(PlayerManager manager) {
            Player player = manager.player;
            if (player.isCommandAvailable(Player.COMMAND_SET_SPEED_AND_PITCH)) player.setPlaybackParameters(playbackParameters);
            if (player.isCommandAvailable(Player.COMMAND_SET_REPEAT_MODE)) player.setRepeatMode(repeatMode);
            if (!Float.isNaN(volume) && player.isCommandAvailable(Player.COMMAND_SET_VOLUME)) player.setVolume(volume);
            manager.setAudioOffsetMs(audioOffsetMs);
            manager.fallbackTrackRestore.clear();
            manager.fallbackTrackRestore.addAll(tracks);
            if (subtitleOffsets != null && manager.supportsSubtitleOffsets()) manager.setSubtitleOffsets(subtitleOffsets);
            if (player.isCommandAvailable(Player.COMMAND_PLAY_PAUSE)) player.setPlayWhenReady(playWhenReady);
        }

    }

    private final Player.Listener listener = new Player.Listener() {

        @Override
        public void onPositionDiscontinuity(@NonNull Player.PositionInfo oldPosition, @NonNull Player.PositionInfo newPosition, int reason) {
            PendingPreload preload = queuedPreload;
            if (preload == null || newPosition.mediaItem == null) return;
            long duration = getPreviousDuration(oldPosition.mediaItemIndex);
            PlaySpec next = engine.consumePreload(newPosition.mediaItem);
            if (next != preload.spec()) return;
            applyPreloadTransition(preload, next, oldPosition.contentPositionMs, duration);
        }

        @Override
        public void onPlayWhenReadyChanged(boolean playWhenReady, int reason) {
            // 暂停期间卡顿看门狗不计时，恢复播放且仍在缓冲时重新布防
            if (playWhenReady && player != null && player.getPlaybackState() == Player.STATE_BUFFERING) armStallCheck();
        }

        @Override
        public void onPlaybackStateChanged(int state) {
            if (state == Player.STATE_READY || state == Player.STATE_ENDED) App.removeCallbacks(runnable);
            if (state == Player.STATE_READY) {
                stallReady = true;
                if (readySinceMs == 0) readySinceMs = System.currentTimeMillis();
                App.removeCallbacks(stallRunnable);
                refreshAttempted = false;
                startPreloadIfReady();
            } else if (state == Player.STATE_BUFFERING) {
                armStallCheck();
                readySinceMs = 0;
            } else if (state == Player.STATE_ENDED) {
                readySinceMs = 0;
                App.removeCallbacks(stallRunnable);
            }
        }

        @Override
        public void onTracksChanged(@NonNull Tracks tracks) {
            if (tracks.isEmpty()) return;
            boolean initialize = !initTrack;
            if (initialize) {
                initTrack = true;
                restoreTrackSelection();
            } else if (!pendingTrackRestore.isEmpty()) {
                retryPendingTrackSelection();
            }
            if (initialize) callback.onTracksChanged();
        }

        @Override
        public void onPlayerError(@NonNull PlaybackException e) {
            PlaybackLog.recordError(PlaybackLog.capture(PlayerManager.this), e);
            if (LogSession.get().isRunning()) Log.e("TV-Playback", "player=" + Integer.toHexString(System.identityHashCode(player)) + " event=playerError playbackId=" + playbackId + " attempt=" + playbackAttempt + " code=" + e.getErrorCodeName());
            if (spec == null) return;
            clearPreload();
            // 换提取器（FFmpeg）后 TrackGroup 身份变，手动选轨先捕获、轨道到齐后恢复
            // IJK 适配层同样保存手动 Override，只捕获手动选轨，自动选轨不钉成手动 Override
            List<Track> capturedTracks = TrackUtil.captureSelections(player, false);
            PlayerEngine.ErrorAction action = engine.handleError(e);
            App.removeCallbacks(stallRunnable);
            switch (action) {
                case REFRESH -> {
                    App.removeCallbacks(runnable);
                    handleRefreshError(e);
                }
                case RECOVERED -> {
                    if (e.errorCode == PlaybackException.ERROR_CODE_PARSING_CONTAINER_UNSUPPORTED
                            || e.errorCode == PlaybackException.ERROR_CODE_PARSING_CONTAINER_MALFORMED) {
                        // 换提取器后轨道身份变，轨道到齐时恢复（手动选轨会清掉对应项）
                        initTrack = false;
                        fallbackTrackRestore.clear();
                        fallbackTrackRestore.addAll(capturedTracks);
                    } else if (!capturedTracks.isEmpty() && !player.getCurrentTracks().isEmpty()) {
                        // 同引擎恢复重试：立即把手动选轨盖回当前轨道，不留残留盖后续手动选择；
                        // 匹配不上的进 pending，轨道变化时重试
                        pendingTrackRestore.clear();
                        pendingTrackRestore.addAll(TrackUtil.setTrackSelection(player, capturedTracks));
                    }
                    // 恢复类重试（换提取器/解码器/IO/落出窗口）后若一直缓冲，起播超时重新布防：
                    // READY 已撤的看门狗在此补回，直播与暂停态也不再无超时挂死
                    App.post(runnable, Constant.TIMEOUT_PLAY);
                    notifyDanmakuSourceChanged();
                }
                case FATAL -> {
                    App.removeCallbacks(runnable);
                    if (!tryExoAudioFallback(e) && !tryEngineFallback(e) && !tryRtspUdpFallback(e)) callback.onError(errorMessageFor(e));
                }
            }
        }
    };
}

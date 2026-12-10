package com.fongmi.android.tv.player;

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
import com.fongmi.android.tv.utils.Notify;
import com.fongmi.android.tv.utils.ResUtil;
import com.fongmi.android.tv.utils.Util;
import com.google.common.net.HttpHeaders;
import com.google.common.util.concurrent.Futures;
import com.google.common.util.concurrent.ListenableFuture;
import com.google.common.util.concurrent.MoreExecutors;
import com.google.gson.JsonObject;

import org.json.JSONException;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;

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
    private boolean stallReady;
    private boolean stallRecoveryAttempted;
    private long stallPosition;
    private long stallBufferedPosition;
    private long stallRecoveryPosition = C.TIME_UNSET;
    private final List<Track> pendingTrackRestore = new ArrayList<>();

    public PlayerManager(Callback callback) {
        this.callback = callback;
        this.runnable = this::onPlayTimeout;
        this.pendingStartPositionMs = C.TIME_UNSET;
        this.engine = PlayerEngineFactory.create(listener);
        this.effects = new PlayerEffectManager(() -> engine);
        this.danmakuEnabled = DanmakuSetting.isShow();
        this.player = engine.getPlayer();
        this.timeshift = new TimeshiftPlayback(this);
    }

    public void release() {
        timeshift.clear();
        App.removeCallbacks(runnable);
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
        return player != null ? player.getCurrentTracks() : Tracks.EMPTY;
    }

    public int getAudioChannelCount() {
        return engine == null ? Format.NO_VALUE : engine.getAudioChannelCount();
    }

    public MediaItem getCurrentMediaItem() {
        return player != null ? player.getCurrentMediaItem() : null;
    }

    public int getPlaybackState() {
        return player != null ? player.getPlaybackState() : Player.STATE_IDLE;
    }

    public boolean isPlaying() {
        return player != null && player.isPlaying();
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
        if (spec == null || !oldKey.equals(spec.getKey()) || player == null) return;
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
        if (spec == null || metadata.equals(spec.getMetadata()) || player == null) return;
        spec.setMetadata(metadata);
        if (TextUtils.isEmpty(spec.getUrl())) return;
        MediaItem current = player.getCurrentMediaItem();
        if (current != null) player.replaceMediaItem(player.getCurrentMediaItemIndex(), current.buildUpon().setMediaMetadata(metadata).build());
    }

    public Map<String, String> getHeaders() {
        return spec == null || spec.getHeaders() == null ? new HashMap<>() : spec.getHeaders();
    }

    public float getSpeed() {
        return player != null ? player.getPlaybackParameters().speed : 1.0f;
    }

    public boolean isEmpty() {
        return spec == null || TextUtils.isEmpty(spec.getUrl());
    }

    public boolean hasPlaySpec() {
        return spec != null;
    }

    public boolean canPreloadNext() {
        return PreloadSetting.shouldPreloadNextEpisode() && engine != null && engine.getType() == PlayerEngine.Type.EXO && player != null && !player.isCurrentMediaItemLive();
    }

    public boolean isPortrait() {
        return getVideoHeight() > getVideoWidth();
    }

    public boolean isLandscape() {
        return getVideoWidth() > getVideoHeight();
    }

    public boolean isLive() {
        return player != null && player.getCurrentMediaItem() != null && (timeshift.isActive() || player.isCurrentMediaItemLive());
    }

    public boolean isVod() {
        return player != null && player.getCurrentMediaItem() != null && !isLive();
    }

    public boolean canSeek() {
        return player != null && (timeshift.isActive() || !isLive() && player.isCommandAvailable(Player.COMMAND_SEEK_IN_CURRENT_MEDIA_ITEM));
    }

    public boolean haveTrack(int type) {
        return TrackUtil.count(getCurrentTracks(), type) > 0;
    }

    public boolean haveEdition() {
        return false;
    }

    public boolean haveChapter() {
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
        return player != null ? player.getVideoSize().width : 0;
    }

    public int getVideoHeight() {
        return player != null ? player.getVideoSize().height : 0;
    }

    public long getPosition() {
        return timeshift.isActive() ? timeshift.getPosition() : (player != null ? player.getCurrentPosition() : 0);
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
        changeDecoder(() -> {
            engine.setDecoderMode(trackType, mode);
            PlayerSetting.putDecoderMode(getEngine(), trackType, mode);
        });
    }

    private void changeDecoder(Runnable change) {
        boolean recover = player != null && player.getPlayerError() != null;
        clearPreload();
        change.run();
        if (recover && player != null && player.getPlaybackState() == Player.STATE_IDLE) {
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

    public boolean canSetVideoSetting() {
        return effects.canSetVideoSetting();
    }

    public int getVideoSettingError() {
        return effects.getVideoSettingError();
    }

    public boolean supportsVideoSharpness() {
        return effects.supportsVideoSharpness();
    }

    public int getEngine() {
        if (engine != null) {
            if (engine.getType() == PlayerEngine.Type.IJK) return PlayerSetting.ENGINE_IJK;
            if (engine.getType() == PlayerEngine.Type.MPV) return PlayerSetting.ENGINE_MPV;
        }
        return PlayerSetting.ENGINE_EXO;
    }

    public void setEngine(int targetEngine) {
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
        if (!canSetTunneling() || enabled == OutputSetting.isTunnelingEnabled()) return;
        ExoPlayerEngine exo = (ExoPlayerEngine) engine;
        changeDecoder(() -> {
            exo.setTunnelingEnabled(enabled);
            OutputSetting.putTunnel(enabled);
        });
    }

    public String getPositionTime(long delta) {
        return Util.timeMs(Math.clamp(getPosition() + delta, 0, Math.max(0, getDuration())));
    }

    public long getDuration() {
        if (timeshift.isActive()) return timeshift.getDuration();
        long duration = engine != null ? engine.getOriginalDurationMs() : C.TIME_UNSET;
        return duration == C.TIME_UNSET ? (player != null ? player.getDuration() : 0) : duration;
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
        if (engine != null && engine.addSubtitle(sub)) play();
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
        if (engine == null || player == null) return;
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
        MediaItem item = player != null ? player.getCurrentMediaItem() : null;
        if (item != null && !isEmpty() && item.mediaId.equals(getKey()) && !isLive()) callback.onSpeedChanged(applied);
        return applied;
    }

    private boolean applySpeed(float speed) {
        if (player == null || !player.isCommandAvailable(Player.COMMAND_SET_SPEED_AND_PITCH)) return false;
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
        if (player == null) return;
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

    public void play() {
        if (player != null) player.play();
    }

    public void pause() {
        if (player != null) player.pause();
    }

    public void stop() {
        App.removeCallbacks(stallRunnable);
        timeshift.clear();
        endSpeedPress();
        pendingPreload = null;
        queuedPreload = null;
        if (engine != null) engine.stop();
        stopParse();
    }

    public void clearMediaItems() {
        timeshift.clear();
        endSpeedPress();
        clearPreload();
        if (player != null) {
            player.clearMediaItems();
            applySpeed(SpeedSetting.NORMAL);
        }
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
        return player != null && player.getRepeatMode() == Player.REPEAT_MODE_ONE;
    }

    public void setRepeatOne(boolean repeat) {
        if (player != null) {
            player.setRepeatMode(repeat ? Player.REPEAT_MODE_ONE : Player.REPEAT_MODE_OFF);
        }
    }

    public void replay(long positionMs) {
        if (timeshift.isActive()) timeshift.seekTo(positionMs);
        else if (player != null) {
            if (positionMs == C.TIME_UNSET) player.seekToDefaultPosition();
            else player.seekTo(positionMs);
            player.play();
        }
    }

    public void seekTo(long time) {
        if (timeshift.isActive()) timeshift.seekTo(time);
        else if (player != null) player.seekTo(time);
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

    private long audioOffsetMs;
    public long getAudioOffsetMs() { return audioOffsetMs; }
    public void setAudioOffsetMs(long offsetMs) { audioOffsetMs = offsetMs; }

    public void reset() {
        App.removeCallbacks(runnable);
        App.removeCallbacks(stallRunnable);
        refreshAttempted = false;
        stallReady = false;
        stallRecoveryAttempted = false;
        stallRecoveryPosition = C.TIME_UNSET;
    }

    public void clear() {
        spec = null;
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
        if (engine != null) engine.bindPlayerView(playerView);
    }

    public void resetTrack() {
        pendingTrackRestore.clear();
        if (player != null) TrackUtil.reset(player);
        refreshPreloadAudioSelection();
    }

    private void handleRefreshError(PlaybackException e) {
        if (!refreshAttempted) {
            refreshAttempted = true;
            if (callback.onRefresh()) return;
        }
        callback.onError(engine.getErrorMessage(e));
    }

    private void restartCurrent() {
        if (spec == null || spec.getUrl() == null) return;
        endSpeedPress();
        PlayerEngine.Type previousType = engine.getType();
        boolean replaying = timeshift.isReplaying();
        boolean live = player != null && player.isCurrentMediaItemLive() && player.isCurrentMediaItemDynamic() && !replaying;
        long timeshiftMediaPositionMs = replaying && player != null ? player.getCurrentPosition() : C.TIME_UNSET;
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
        callback.onError(ResUtil.getString(R.string.error_play_timeout));
        stop();
    }

    private boolean tryParsingIjkFallback(PlaybackException e) {
        if (parsingFallbackAttempted || spec == null || spec.getUrl() == null || engine == null) return false;
        if (engine.getType() != PlayerEngine.Type.EXO || spec.getDrm() != null || timeshift.isActive()) return false;
        if (!isParsingError(e)) return false;
        parsingFallbackAttempted = true;
        PlaybackSnapshot snapshot = PlaybackSnapshot.capture(this);
        boolean live = player != null && player.isCurrentMediaItemLive() && player.isCurrentMediaItemDynamic();
        replaceEngine(PlayerEngineFactory.create(PlayerEngine.Type.IJK, listener));
        startCurrent(live ? C.TIME_UNSET : snapshot.positionMs());
        snapshot.restorePlayerState(this);
        notifyDanmakuSourceChanged();
        return true;
    }

    private boolean isParsingError(PlaybackException e) {
        return switch (e.errorCode) {
            case PlaybackException.ERROR_CODE_PARSING_CONTAINER_UNSUPPORTED,
                 PlaybackException.ERROR_CODE_PARSING_CONTAINER_MALFORMED,
                 PlaybackException.ERROR_CODE_PARSING_MANIFEST_UNSUPPORTED,
                 PlaybackException.ERROR_CODE_PARSING_MANIFEST_MALFORMED -> true;
            default -> false;
        };
    }

    private void armStallCheck() {
        App.removeCallbacks(stallRunnable);
        if (!stallReady || player == null || spec == null) return;
        if (!player.getPlayWhenReady() || player.isCurrentMediaItemLive() || timeshift.isActive()) return;
        stallPosition = player.getCurrentPosition();
        stallBufferedPosition = player.getBufferedPosition();
        App.post(stallRunnable, Constant.TIMEOUT_STALL);
    }

    private void onStallCheck() {
        if (player == null || spec == null || !stallReady) return;
        if (player.getPlaybackState() != Player.STATE_BUFFERING || !player.getPlayWhenReady() || player.isCurrentMediaItemLive() || timeshift.isActive()) return;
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
        startCurrent(position);
    }

    private void ensureEngine(PlaySpec spec) {
        if (PlayerEngineFactory.matches(engine, spec)) return;
        replaceEngine(PlayerEngineFactory.create(spec, listener));
    }

    private void replaceEngine(PlayerEngine replacement) {
        PlayerEngine old = engine;
        if (player != null) player.removeListener(listener);
        engine = replacement;
        
        Player newPlayer = engine.getPlayer();
        if (newPlayer != null) {
            setPlayer(newPlayer);
        } else {
            // 【绝杀黑科技】如果新引擎是 MPV（返回 null），为了防 UI 崩溃，保留旧的 Player 实例！
            if (player != null) {
                try {
                    player.pause();
                    player.clearMediaItems();
                } catch (Exception ignored) {}
            }
        }
        if (old != null) old.release();
    }

    public boolean browse(Result result, String key, MediaMetadata metadata, long startPositionMs) {
        reset();
        clear();
        stopParse();
        spec = PlaySpec.from(result, key, metadata);
        boolean needsParse = result.needParse() || result.isUseParse();
        if (needsParse && player != null) player.stop();
        startMediaItem(Constant.TIMEOUT_PLAY, startPositionMs, true, false);
        if (!browseItemReady) return false;
        pendingStartPositionMs = startPositionMs;
        browseResult = needsParse || (player != null && player.getPlaybackState() == Player.STATE_IDLE) ? result : null;
        return true;
    }

    public void prepareBrowse() {
        Result result = browseResult;
        browseResult = null;
        if (result != null && (result.needParse() || result.isUseParse())) {
            parse(spec.getKey(), result, result.isUseParse(), spec.getMetadata(), pendingStartPositionMs);
            browsePreparing = true;
        } else if (!browsePreparing && (result == null || browseItemReady) && (player == null || player.getPlaybackState() == Player.STATE_IDLE)) {
            App.post(runnable, Constant.TIMEOUT_PLAY);
            if (player != null) player.prepare();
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
        if (newMedia) parsingFallbackAttempted = false;
        if (newMedia && refreshAttempted) spec.refresh();
        MediaItem current = player != null ? player.getCurrentMediaItem() : null;
        boolean newContent = newMedia && (current == null || !TextUtils.equals(current.mediaId, spec.getKey()));
        boolean playWhenReady = player != null && player.getPlayWhenReady();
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
            if (player != null) player.setPlayWhenReady(playWhenReady);
        } else if (browsePreparing) {
            prepareBrowseItem(startPositionMs, playWhenReady);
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
            if (player != null) {
                player.setPlayWhenReady(playWhenReady);
                player.prepare();
            }
        }
        browsePreparing = false;
    }

    private void startCurrent() {
        startCurrent(getPosition());
    }

    public void restartForDataSourceChange() {
        if (spec == null || spec.getUrl() == null || isReleased() || engine == null) return;
        if (engine.getType() != PlayerEngine.Type.EXO || timeshift.isActive()) return;
        int state = player != null ? player.getPlaybackState() : Player.STATE_IDLE;
        if (state != Player.STATE_READY && state != Player.STATE_BUFFERING) return;
        boolean live = player != null && player.isCurrentMediaItemLive() && player.isCurrentMediaItemDynamic();
        startCurrent(live ? C.TIME_UNSET : getPosition());
    }

    private void startCurrent(long startPositionMs) {
        if (timeshift.isActive()) timeshift.seekTo(startPositionMs);
        else setMediaItem(Constant.TIMEOUT_PLAY, startPositionMs, false);
    }

    void applyTimeshift(String url, String format, Map<String, String> headers) {
        boolean playWhenReady = player != null && player.getPlayWhenReady();
        spec.setUrl(url);
        spec.setFormat(format);
        spec.setHeaders(new HashMap<>(headers));
        setMediaItem(Constant.TIMEOUT_PLAY, C.TIME_UNSET, false);
        if (player != null) player.setPlayWhenReady(playWhenReady);
    }

    void onTimeshiftChanged() {
        callback.onTimeshiftChanged();
    }

    void onTimeshiftError() {
        Notify.show(R.string.error_play_url);
    }

    private void startPreloadIfReady() {
        PendingPreload preload = pendingPreload;
        if (preload == null || player == null || player.getPlaybackState() != Player.STATE_READY) return;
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
        default void onSpeedChanged(float speed) {}
        default void onTimeshiftChanged() {}
        default void onPreloadError(Object tag) {}
        default void onPreloadTransition(Object tag, long oldPositionMs, long oldDurationMs) {}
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

    public record AudioPassThroughChange(boolean enabled, ListenableFuture<Void> result) {}

    private record PendingPreload(PlaySpec spec, long startPositionMs, Object tag) {}

    private void restoreTrackSelection() {
        pendingTrackRestore.clear();
        List<Track> tracks = Track.find(getKey());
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
    }

    private long getPreviousDuration(int mediaItemIndex) {
        Timeline timeline = player != null ? player.getCurrentTimeline() : Timeline.EMPTY;
        long duration = mediaItemIndex >= 0 && mediaItemIndex < timeline.getWindowCount()
                ? timeline.getWindow(mediaItemIndex, new Timeline.Window()).getDurationMs() : C.TIME_UNSET;
        long originalDuration = engine != null ? engine.getOriginalDurationMs() : C.TIME_UNSET;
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
        reset();
        callback.onPreloadTransition(preload.tag(), oldPositionMs, duration);
        notifyDanmakuSourceChanged();
        if (player != null && !player.getCurrentTracks().isEmpty()) {
            initTrack = true;
            restoreTrackSelection();
            callback.onTracksChanged();
        }
    }

    private record PlaybackSnapshot(long positionMs, boolean playWhenReady, PlaybackParameters playbackParameters, int repeatMode, float volume, long audioOffsetMs, SubtitleDelay subtitleOffsets) {
        private static PlaybackSnapshot capture(PlayerManager manager) {
            Player player = manager.player;
            float volume = player != null && player.isCommandAvailable(Player.COMMAND_GET_VOLUME) ? player.getVolume() : Float.NaN;
            int repeatMode = player != null ? player.getRepeatMode() : Player.REPEAT_MODE_OFF;
            PlaybackParameters params = player != null ? player.getPlaybackParameters() : PlaybackParameters.DEFAULT;
            return new PlaybackSnapshot(manager.getPosition(), player != null && player.getPlayWhenReady(), params, repeatMode, volume, manager.getAudioOffsetMs(), manager.getSubtitleOffsets());
        }

        private void restorePlayerState(PlayerManager manager) {
            Player player = manager.player;
            if (player == null) return;
            if (player.isCommandAvailable(Player.COMMAND_SET_SPEED_AND_PITCH)) player.setPlaybackParameters(playbackParameters);
            if (player.isCommandAvailable(Player.COMMAND_SET_REPEAT_MODE)) player.setRepeatMode(repeatMode);
            if (!Float.isNaN(volume) && player.isCommandAvailable(Player.COMMAND_SET_VOLUME)) player.setVolume(volume);
            manager.setAudioOffsetMs(audioOffsetMs);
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
        public void onPlaybackStateChanged(int state) {
            if (state == Player.STATE_READY || state == Player.STATE_ENDED) App.removeCallbacks(runnable);
            if (state == Player.STATE_READY) {
                stallReady = true;
                App.removeCallbacks(stallRunnable);
                refreshAttempted = false;
                startPreloadIfReady();
            } else if (state == Player.STATE_BUFFERING) {
                armStallCheck();
            } else if (state == Player.STATE_ENDED) {
                App.removeCallbacks(stallRunnable);
            }
        }

        @Override
        public void onTracksChanged(@NonNull Tracks tracks) {
            if (tracks.isEmpty() || player == null) return;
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
            PlayerEngine.ErrorAction action = engine.handleError(e);
            App.removeCallbacks(stallRunnable);
            if (action != PlayerEngine.ErrorAction.RECOVERED) App.removeCallbacks(runnable);
            switch (action) {
                case REFRESH -> handleRefreshError(e);
                case RECOVERED -> notifyDanmakuSourceChanged();
                case FATAL -> {
                    if (!tryParsingIjkFallback(e)) callback.onError(engine.getErrorMessage(e));
                }
            }
        }
    };
}

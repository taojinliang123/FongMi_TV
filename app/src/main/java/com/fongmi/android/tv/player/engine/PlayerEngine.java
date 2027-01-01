package com.fongmi.android.tv.player.engine;

import androidx.annotation.Nullable;
import androidx.media3.common.C;
import androidx.media3.common.MediaItem;
import androidx.media3.common.PlaybackException;
import androidx.media3.common.Player;
import androidx.media3.common.TrackSelectionOverride;
import androidx.media3.ui.PlayerView;

import com.fongmi.android.tv.bean.Sub;
import com.fongmi.android.tv.player.DecodeMode;
import com.fongmi.android.tv.player.effect.PlayerEffect;
import com.fongmi.android.tv.player.media.PlaySpec;
import com.fongmi.android.tv.player.subtitle.SubtitleDelay;
import com.fongmi.android.tv.player.subtitle.SubtitleSelectionSnapshot;
import com.google.gson.JsonObject;

import java.util.List;

public interface PlayerEngine {

    Type getType();

    default boolean needsRebuild() {
        return false;
    }

    default boolean canReuseForPreload() {
        return false;
    }

    Player getPlayer();

    @Nullable
    default JsonObject getPlaybackLog() {
        return null;
    }

    int getAudioChannelCount();

    default void setAudioOutputListener(@Nullable Runnable listener) {
    }

    // 视频效果可用性变化（解码器初始化/释放、DRM 会话、输入格式）通知，画质面板刷新灰度
    default void setVideoEffectListener(@Nullable Runnable listener) {
    }

    void release();

    default List<DecodeMode> getSupportedDecoderModes(@C.TrackType int trackType) {
        return List.of();
    }

    @Nullable
    default DecodeMode getDecoderMode(@C.TrackType int trackType) {
        return null;
    }

    default void setDecoderMode(@C.TrackType int trackType, DecodeMode mode) {
    }

    default void prepareForNewMedia() {
    }

    default PlayerEffect getEffect() {
        return PlayerEffect.NONE;
    }

    boolean setMediaItem(PlaySpec spec, long startPositionMs);

    default void start(PlaySpec spec, long startPositionMs) {
        if (!setMediaItem(spec, startPositionMs)) return;
        getPlayer().prepare();
        getPlayer().play();
    }

    default void setEnding(long endingMs) {
    }

    default boolean isEndingManaged() {
        return false;
    }

    default long getOriginalDurationMs() {
        return C.TIME_UNSET;
    }

    default boolean preload(PlaySpec spec, long startPositionMs) {
        return preload(spec, startPositionMs, () -> {});
    }

    default boolean preload(PlaySpec spec, long startPositionMs, Runnable onError) {
        return false;
    }

    @Nullable
    default PlaySpec consumePreload(MediaItem mediaItem) {
        return null;
    }

    default boolean seekToNext() {
        return false;
    }

    default void clearPreload() {
    }

    default void onTrackRestoreRequested() {
    }

    // 用户手动换视频轨：旧轨道输入格式在新格式事件到之前不得参与效果判定
    default void onVideoTrackSwitching() {
    }

    default void bindPlayerView(PlayerView playerView) {
    }

    void stop();

    default void applySubtitleStyle() {
    }

    default SubtitleSelectionSnapshot getSubtitleSelectionState() {
        return SubtitleSelectionSnapshot.EMPTY;
    }

    default SubtitleDelay getSubtitleOffsets() {
        return SubtitleDelay.EMPTY;
    }

    default void setSubtitleOffsets(SubtitleDelay offsets) {
    }

    default boolean supportsSubtitleOffsets() {
        return false;
    }

    void setSecondarySubtitleSelection(@Nullable TrackSelectionOverride selection);

    void restoreSecondarySubtitleSelection(@Nullable TrackSelectionOverride selection);

    default boolean addSubtitle(Sub sub) {
        return false;
    }

    String getErrorMessage(PlaybackException e);

    ErrorAction handleError(PlaybackException e);

    enum ErrorAction {
        RECOVERED,
        REFRESH,
        FATAL
    }

    enum Type {
        EXO,
        IJK
    }
}

package com.fongmi.android.tv.player.mpv;

import android.view.Surface;

import androidx.annotation.NonNull;
import androidx.annotation.Nullable;
import androidx.media3.common.BasePlayer;
import androidx.media3.common.C;
import androidx.media3.common.MediaItem;
import androidx.media3.common.PlaybackException;
import androidx.media3.common.PlaybackParameters;
import androidx.media3.common.Player;
import androidx.media3.common.Timeline;
import androidx.media3.common.Tracks;
import androidx.media3.common.VideoSize;
import androidx.media3.common.util.Size;
import androidx.media3.exoplayer.source.SinglePeriodTimeline;

import java.util.ArrayList;
import java.util.List;

import dev.jdtech.mpv.MPVLib;

/**
 * 强行把 MPV 伪装成 Media3 的 Player，专供 FongMi 的 UI 读取。
 * 由于 MPV 是 C 库，这里大量使用了定时轮询来假装是事件回调。
 */
public final class MpvPlayerAdapter extends BasePlayer {

    private static final Player.Commands AVAILABLE_COMMANDS = new Player.Commands.Builder()
            .addAll(
                    COMMAND_PLAY_PAUSE, COMMAND_PREPARE, COMMAND_STOP,
                    COMMAND_SEEK_IN_CURRENT_MEDIA_ITEM, COMMAND_SET_SPEED_AND_PITCH,
                    COMMAND_SET_REPEAT_MODE, COMMAND_GET_CURRENT_MEDIA_ITEM,
                    COMMAND_GET_TIMELINE, COMMAND_GET_METADATA, COMMAND_SET_MEDIA_ITEM,
                    COMMAND_SET_VIDEO_SURFACE
            ).build();

    private final List<Player.Listener> listeners = new ArrayList<>();
    private final MPVLib mpv;
    private final android.os.Handler handler = new android.os.Handler(android.os.Looper.getMainLooper());
    
    @Nullable private MediaItem mediaItem;
    private Timeline timeline = Timeline.EMPTY;
    private int state = STATE_IDLE;
    private boolean playWhenReady = false;
    private boolean prepared = false;
    private long durationMs = C.TIME_UNSET;
    private VideoSize videoSize = VideoSize.UNKNOWN;
    private PlaybackParameters playbackParameters = PlaybackParameters.DEFAULT;
    
    private final Runnable progressUpdater = new Runnable() {
        @Override
        public void run() {
            if (prepared) {
                // 把 MPV 的进度伪装成事件发给 UI，让进度条动起来
                for (Player.Listener listener : listeners) {
                    listener.onEvents(MpvPlayerAdapter.this, new Player.Events(new androidx.media3.common.FlagSet.Builder().add(Player.EVENT_POSITION_DISCONTINUITY).build()));
                }
            }
            handler.postDelayed(this, 500);
        }
    };

    public MpvPlayerAdapter(MPVLib mpv) {
        this.mpv = mpv;
        if (mpv != null) {
            // 初始化 MPV 参数
            mpv.setOptionString("vo", "gpu");
            mpv.setOptionString("hwdec", "auto");
            mpv.init();
        }
    }

    public void setPrepared(boolean prepared, long durationMs) {
        this.prepared = prepared;
        this.durationMs = durationMs;
        updateTimeline();
        setState(prepared ? STATE_READY : STATE_IDLE);
        if (prepared) {
            handler.post(progressUpdater);
        }
    }

    private void updateTimeline() {
        if (mediaItem == null) {
            timeline = Timeline.EMPTY;
        } else {
            timeline = new SinglePeriodTimeline(durationMs, true, false, false, null, mediaItem);
        }
        for (Player.Listener listener : listeners) {
            listener.onTimelineChanged(timeline, TIMELINE_CHANGE_REASON_SOURCE_UPDATE);
        }
    }

    private void setState(int newState) {
        if (state == newState) return;
        state = newState;
        for (Player.Listener listener : listeners) listener.onPlaybackStateChanged(newState);
    }

    @Override
    public void addListener(@NonNull Player.Listener listener) {
        listeners.add(listener);
    }

    @Override
    public void removeListener(@NonNull Player.Listener listener) {
        listeners.remove(listener);
    }

    @Override
    public void setMediaItems(@NonNull List<MediaItem> mediaItems, int startIndex, long startPositionMs) {
        mediaItem = mediaItems.isEmpty() ? null : mediaItems.get(0);
        updateTimeline();
    }

    @Override
    public Player.Commands getAvailableCommands() {
        return AVAILABLE_COMMANDS;
    }

    @Override
    public int getPlaybackState() {
        return state;
    }

    @Override
    public void prepare() {
        setState(STATE_READY);
    }

    @Override
    public long getCurrentPosition() {
        if (mpv == null || !prepared) return 0;
        try {
            // MPV 的时间单位是秒
            return (long) (mpv.getDoubleProperty("time-pos") * 1000);
        } catch (Exception e) {
            return 0;
        }
    }

    @Override
    public long getDuration() {
        if (mpv == null || !prepared) return durationMs;
        try {
            long dur = (long) (mpv.getDoubleProperty("duration") * 1000);
            return dur > 0 ? dur : durationMs;
        } catch (Exception e) {
            return durationMs;
        }
    }

    @Override
    public long getContentPosition() {
        return getCurrentPosition();
    }

    @Override
    public void setPlayWhenReady(boolean playWhenReady) {
        this.playWhenReady = playWhenReady;
        if (mpv != null) {
            mpv.setPropertyString("pause", playWhenReady ? "no" : "yes");
        }
        for (Player.Listener listener : listeners) listener.onPlayWhenReadyChanged(playWhenReady, PLAY_WHEN_READY_CHANGE_REASON_USER_REQUEST);
    }

    @Override
    public boolean getPlayWhenReady() {
        return playWhenReady;
    }

    @Override
    public boolean isPlaying() {
        return playWhenReady && state == STATE_READY;
    }

    @Override
    public void seekTo(long positionMs) {
        if (mpv != null && prepared) {
            mpv.command(new String[]{"seek", String.valueOf(positionMs / 1000.0), "absolute"});
        }
    }

    @Override
    public void setVideoSurface(@Nullable Surface surface) {
        if (mpv != null && surface != null) {
            mpv.setPropertyString("wid", String.valueOf(surface.hashCode()));
        }
    }

    @Override
    public void stop() {
        setState(STATE_ENDED);
    }

    @Override
    public void release() {
        handler.removeCallbacksAndMessages(null);
        listeners.clear();
    }

    @NonNull
    @Override
    public Timeline getCurrentTimeline() {
        return timeline;
    }

    @NonNull
    @Override
    public VideoSize getVideoSize() {
        return videoSize;
    }

    @NonNull
    @Override
    public Tracks getCurrentTracks() {
        // 暂时留空，防止 UI 崩溃。音轨字幕后续再适配
        return Tracks.EMPTY;
    }

    @NonNull
    @Override
    public PlaybackParameters getPlaybackParameters() {
        return playbackParameters;
    }

    @Override
    public void setPlaybackParameters(@NonNull PlaybackParameters playbackParameters) {
        this.playbackParameters = playbackParameters;
        if (mpv != null) {
            mpv.setPropertyString("speed", String.valueOf(playbackParameters.speed));
        }
    }
    
    // 其它必须实现的空方法，防止编译报错
    @Override public void setRepeatMode(int repeatMode) {}
    @Override public int getRepeatMode() { return REPEAT_MODE_OFF; }
    @Override public void setShuffleModeEnabled(boolean shuffleModeEnabled) {}
    @Override public boolean getShuffleModeEnabled() { return false; }
    @Override public boolean isLoading() { return false; }
    @Override public long getSeekBackIncrement() { return 5000; }
    @Override public long getSeekForwardIncrement() { return 15000; }
    @Override public long getMaxSeekToPreviousPosition() { return 3000; }
    @Override public int getCurrentPeriodIndex() { return 0; }
    @Override public int getCurrentMediaItemIndex() { return 0; }
    @Override public int getPlaybackSuppressionReason() { return PLAYBACK_SUPPRESSION_REASON_NONE; }
    @Nullable @Override public PlaybackException getPlayerError() { return null; }
    @Override public void setAudioAttributes(@NonNull androidx.media3.common.AudioAttributes audioAttributes, boolean handleAudioFocus) {}
    @NonNull @Override public androidx.media3.common.AudioAttributes getAudioAttributes() { return androidx.media3.common.AudioAttributes.DEFAULT; }
    @Override public void setVolume(float audioVolume) {}
    @Override public float getVolume() { return 1f; }
    @NonNull @Override public MediaItem getCurrentMediaItem() { return mediaItem; }
    @NonNull @Override public androidx.media3.common.MediaMetadata getMediaMetadata() { return MediaMetadata.EMPTY; }
    @NonNull @Override public androidx.media3.common.MediaMetadata getPlaylistMetadata() { return MediaMetadata.EMPTY; }
    @Override public void setPlaylistMetadata(@NonNull androidx.media3.common.MediaMetadata mediaMetadata) {}
    @NonNull @Override public androidx.media3.common.text.CueGroup getCurrentCues() { return CueGroup.EMPTY_TIME_ZERO; }
    @NonNull @Override public androidx.media3.common.DeviceInfo getDeviceInfo() { return androidx.media3.common.DeviceInfo.UNKNOWN; }
    @Override public int getAudioSessionId() { return 0; }
    @Override public int getDeviceVolume() { return 0; }
    @Override public boolean isDeviceMuted() { return false; }
    @Override public void setDeviceVolume(int volume) {}
    @Override public void increaseDeviceVolume() {}
    @Override public void decreaseDeviceVolume() {}
    @Override public void setDeviceMuted(boolean muted) {}
}

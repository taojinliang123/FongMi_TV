package com.fongmi.android.tv.player.mpv;

import android.net.Uri;
import android.os.Handler;
import android.os.Looper;
import android.view.Surface;
import android.view.SurfaceHolder;
import android.view.SurfaceView;
import android.view.TextureView;

import androidx.annotation.NonNull;
import androidx.annotation.Nullable;
import androidx.media3.common.AudioAttributes;
import androidx.media3.common.BasePlayer;
import androidx.media3.common.C;
import androidx.media3.common.DeviceInfo;
import androidx.media3.common.MediaItem;
import androidx.media3.common.MediaMetadata;
import androidx.media3.common.PlaybackException;
import androidx.media3.common.PlaybackParameters;
import androidx.media3.common.Player;
import androidx.media3.common.Timeline;
import androidx.media3.common.TrackSelectionParameters;
import androidx.media3.common.Tracks;
import androidx.media3.common.VideoSize;
import androidx.media3.common.text.CueGroup;
import androidx.media3.common.util.Size;
import androidx.media3.exoplayer.source.SinglePeriodTimeline;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;

import dev.jdtech.mpv.MPVLib;

public final class MpvPlayerAdapter extends BasePlayer {

    private static final Player.Commands AVAILABLE_COMMANDS = new Player.Commands.Builder()
            .addAll(
                    COMMAND_PLAY_PAUSE, COMMAND_PREPARE, COMMAND_STOP,
                    COMMAND_SEEK_IN_CURRENT_MEDIA_ITEM, COMMAND_SET_SPEED_AND_PITCH,
                    COMMAND_SET_REPEAT_MODE, COMMAND_GET_CURRENT_MEDIA_ITEM,
                    COMMAND_GET_TIMELINE, COMMAND_GET_METADATA, COMMAND_SET_MEDIA_ITEM,
                    COMMAND_SET_VIDEO_SURFACE, COMMAND_GET_TRACKS,
                    COMMAND_SET_TRACK_SELECTION_PARAMETERS
            ).build();

    private final List<Player.Listener> listeners = new ArrayList<>();
    private final Handler handler = new Handler(Looper.getMainLooper());

    private MPVLib mpv;
    @Nullable private String urlToPlay;
    private long startPositionToPlay = 0;
    private Map<String, String> headersToPlay;
    @Nullable private Surface surface;

    @Nullable private MediaItem mediaItem;
    private Timeline timeline = Timeline.EMPTY;
    private int state = STATE_IDLE;
    private boolean playWhenReady = false;
    private boolean prepared = false;
    private long durationMs = C.TIME_UNSET;
    private VideoSize videoSize = VideoSize.UNKNOWN;
    private PlaybackParameters playbackParameters = PlaybackParameters.DEFAULT;
    private TrackSelectionParameters trackSelectionParameters = TrackSelectionParameters.DEFAULT;

    private final Runnable progressUpdater = new Runnable() {
        @Override
        public void run() {
            if (prepared && mpv != null) {
                // 实时从 MPV 获取时长，拿到后刷新 UI，让进度条弹出来
                try {
                    long dur = (long) (mpv.getPropertyDouble("duration") * 1000);
                    if (dur > 0 && dur != durationMs) {
                        durationMs = dur;
                        updateTimeline();
                        setState(STATE_READY);
                        for (Player.Listener listener : listeners) listener.onIsPlayingChanged(true);
                    }
                } catch (Exception ignored) {}

                for (Player.Listener listener : listeners) {
                    listener.onEvents(MpvPlayerAdapter.this, new Player.Events(new androidx.media3.common.FlagSet.Builder().add(Player.EVENT_POSITION_DISCONTINUITY).build()));
                }
            }
            handler.postDelayed(this, 500);
        }
    };

    public MpvPlayerAdapter() {}

    public void initMpv(android.content.Context context, SurfaceHolder holder) {
        if (mpv != null) return;
        try {
            mpv = MPVLib.create(context);
            if (mpv != null) {
                mpv.setOptionString("vo", "gpu");
                mpv.setOptionString("hwdec", "auto");
                mpv.setOptionString("ao", "audiotrack");
                mpv.init();

                if (holder != null && holder.getSurface() != null) {
                    surface = holder.getSurface();
                    mpv.attachSurface(surface);
                }

                if (urlToPlay != null) {
                    playUrl(urlToPlay, startPositionToPlay, headersToPlay);
                }
            }
        } catch (Throwable e) {
            e.printStackTrace();
        }
    }

    public void playUrl(String url, long startPositionMs, Map<String, String> headers) {
        this.urlToPlay = url;
        this.startPositionToPlay = startPositionMs;
        this.headersToPlay = headers;

        // 【核心修复 1】先把 MediaItem 灌进去，让 timeline 非空，否则 READY 状态会被 SimpleBasePlayer 判非法崩溃
        if (mediaItem == null && url != null) {
            mediaItem = new MediaItem.Builder().setUri(Uri.parse(url)).build();
        }
        updateTimeline();

        if (mpv != null) {
            // 标准化处理请求头，解决追剧/秒播源被 403 拦截黑屏的问题
            if (headers != null && !headers.isEmpty()) {
                StringBuilder sb = new StringBuilder();
                for (Map.Entry<String, String> entry : headers.entrySet()) {
                    if (entry.getValue() == null || entry.getValue().isEmpty()) continue;
                    if (sb.length() > 0) sb.append(",");
                    sb.append(entry.getKey()).append(": ").append(entry.getValue());
                }
                mpv.setPropertyString("http-header-fields", sb.toString());
            }

            mpv.command(new String[]{"loadfile", url, "replace"});
            if (startPositionMs > 0) {
                mpv.command(new String[]{"seek", String.valueOf(startPositionMs / 1000.0), "absolute"});
            }

            setPrepared(true, 0);
            setPlayWhenReady(true);
        }
    }

    public void setPrepared(boolean prepared, long durationMs) {
        this.prepared = prepared;
        this.durationMs = durationMs;
        // 【核心修复 2】兜底：进 READY 前必须保证 timeline 非空
        if (prepared && mediaItem == null) {
            mediaItem = new MediaItem.Builder().setUri(Uri.parse(urlToPlay == null ? "http://placeholder" : urlToPlay)).build();
        }
        updateTimeline();
        setState(prepared ? STATE_READY : STATE_IDLE);

        if (prepared) {
            for (Player.Listener listener : listeners) {
                listener.onIsPlayingChanged(true);
            }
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

    @Override public Looper getApplicationLooper() { return Looper.getMainLooper(); }
    @Override public void addListener(@NonNull Player.Listener listener) { listeners.add(listener); }
    @Override public void removeListener(@NonNull Player.Listener listener) { listeners.remove(listener); }
    @Override public Player.Commands getAvailableCommands() { return AVAILABLE_COMMANDS; }
    @Override public int getCurrentMediaItemIndex() { return 0; }

    @Override public void setMediaItems(@NonNull List<MediaItem> mediaItems, boolean resetPosition) { setMediaItems(mediaItems, 0, C.TIME_UNSET); }
    @Override public void setMediaItems(@NonNull List<MediaItem> mediaItems, int startIndex, long startPositionMs) {
        mediaItem = mediaItems.isEmpty() ? null : mediaItems.get(0);
        updateTimeline();
    }

    @Override public void addMediaItems(int index, @NonNull List<MediaItem> mediaItems) {}
    @Override public void moveMediaItems(int fromIndex, int toIndex, int newFromIndex) {}
    @Override public void removeMediaItems(int fromIndex, int toIndex) {}
    @Override public void replaceMediaItems(int fromIndex, int toIndex, @NonNull List<MediaItem> mediaItems) {}

    @Override public int getPlaybackState() { return state; }
    @Override public void prepare() {
        // 【核心修复 3】没有 MediaItem 时不许进 READY，否则空列表 + READY 直接崩
        if (mediaItem == null) {
            setState(STATE_IDLE);
            return;
        }
        setState(STATE_READY);
    }

    @Override public long getCurrentPosition() {
        if (mpv == null || !prepared) return 0;
        try { return (long) (mpv.getPropertyDouble("time-pos") * 1000); } catch (Exception e) { return 0; }
    }

    @Override public long getDuration() {
        if (mpv == null || !prepared) return durationMs;
        try {
            long dur = (long) (mpv.getPropertyDouble("duration") * 1000);
            return dur > 0 ? dur : durationMs;
        } catch (Exception e) { return durationMs; }
    }

    @Override public long getContentPosition() { return getCurrentPosition(); }

    @Override public void setPlayWhenReady(boolean playWhenReady) {
        this.playWhenReady = playWhenReady;
        if (mpv != null) {
            mpv.setPropertyString("pause", playWhenReady ? "no" : "yes");
        }
        for (Player.Listener listener : listeners) {
            listener.onPlayWhenReadyChanged(playWhenReady, PLAY_WHEN_READY_CHANGE_REASON_USER_REQUEST);
            listener.onIsPlayingChanged(playWhenReady);
        }
    }

    @Override public boolean getPlayWhenReady() { return playWhenReady; }

    @Override protected void seekTo(int mediaItemIndex, long positionMs, int seekCommand, boolean isRepeatingPeriod) {
        if (mpv != null && prepared) { mpv.command(new String[]{"seek", String.valueOf(positionMs / 1000.0), "absolute"}); }
    }

    @Override public void stop() { setState(STATE_ENDED); }

    @Override public void release() {
        handler.removeCallbacksAndMessages(null);
        listeners.clear();
        if (mpv != null) {
            if (surface != null) {
                mpv.detachSurface();
            }
            mpv.destroy();
            mpv = null;
        }
    }

    @NonNull @Override public Timeline getCurrentTimeline() { return timeline; }
    @NonNull @Override public VideoSize getVideoSize() { return videoSize; }
    @NonNull @Override public Tracks getCurrentTracks() { return Tracks.EMPTY; }
    @NonNull @Override public TrackSelectionParameters getTrackSelectionParameters() { return trackSelectionParameters; }
    @Override public void setTrackSelectionParameters(@NonNull TrackSelectionParameters parameters) { this.trackSelectionParameters = parameters; }
    @NonNull @Override public PlaybackParameters getPlaybackParameters() { return playbackParameters; }

    @Override public void setPlaybackParameters(@NonNull PlaybackParameters playbackParameters) {
        this.playbackParameters = playbackParameters;
        if (mpv != null) { mpv.setPropertyString("speed", String.valueOf(playbackParameters.speed)); }
    }

    @Override public void clearVideoSurface() { if (mpv != null && surface != null) { mpv.detachSurface(); surface = null; } }
    @Override public void clearVideoSurface(@Nullable Surface surface) { if (this.surface == surface) clearVideoSurface(); }
    @Override public void setVideoSurface(@Nullable Surface surface) {
        this.surface = surface;
        if (mpv != null && surface != null) { mpv.attachSurface(surface); }
    }
    @Override public void setVideoSurfaceHolder(@Nullable SurfaceHolder surfaceHolder) { setVideoSurface(surfaceHolder == null ? null : surfaceHolder.getSurface()); }
    @Override public void clearVideoSurfaceHolder(@Nullable SurfaceHolder surfaceHolder) { if (surfaceHolder != null && surfaceHolder.getSurface() == surface) clearVideoSurface(); }
    @Override public void setVideoSurfaceView(@Nullable SurfaceView surfaceView) { setVideoSurface(surfaceView == null ? null : surfaceView.getHolder().getSurface()); }
    @Override public void clearVideoSurfaceView(@Nullable SurfaceView surfaceView) { if (surfaceView != null && surfaceView.getHolder().getSurface() == surface) clearVideoSurface(); }
    @Override public void setVideoTextureView(@Nullable TextureView textureView) {}
    @Override public void clearVideoTextureView(@Nullable TextureView textureView) {}

    @Override public void setRepeatMode(int repeatMode) {}
    @Override public int getRepeatMode() { return REPEAT_MODE_OFF; }
    @Override public void setShuffleModeEnabled(boolean shuffleModeEnabled) {}
    @Override public boolean getShuffleModeEnabled() { return false; }
    @Override public boolean isLoading() { return false; }
    @Override public long getSeekBackIncrement() { return 5000; }
    @Override public long getSeekForwardIncrement() { return 15000; }
    @Override public long getMaxSeekToPreviousPosition() { return 3000; }
    @Override public int getCurrentPeriodIndex() { return 0; }
    @Override public int getPlaybackSuppressionReason() { return PLAYBACK_SUPPRESSION_REASON_NONE; }
    @Nullable @Override public PlaybackException getPlayerError() { return null; }
    @Override public void setAudioAttributes(@NonNull AudioAttributes audioAttributes, boolean handleAudioFocus) {}
    @NonNull @Override public AudioAttributes getAudioAttributes() { return AudioAttributes.DEFAULT; }
    @Override public void setVolume(float audioVolume) { if (mpv != null) mpv.setPropertyDouble("volume", audioVolume * 100); }
    @Override public float getVolume() { return 1f; }
    @NonNull @Override public MediaMetadata getMediaMetadata() { return MediaMetadata.EMPTY; }
    @NonNull @Override public MediaMetadata getPlaylistMetadata() { return MediaMetadata.EMPTY; }
    @Override public void setPlaylistMetadata(@NonNull MediaMetadata mediaMetadata) {}
    @NonNull @Override public Size getSurfaceSize() { return Size.UNKNOWN; }
    @Override public long getBufferedPosition() { return getCurrentPosition(); }
    @Override public long getTotalBufferedDuration() { return 0; }
    @Override public long getContentBufferedPosition() { return getCurrentPosition(); }

    @Override public int getCurrentAdGroupIndex() { return -1; }
    @Override public int getCurrentAdIndexInAdGroup() { return -1; }
    @Override public boolean isPlayingAd() { return false; }
    @NonNull @Override public CueGroup getCurrentCues() { return CueGroup.EMPTY_TIME_ZERO; }
    @NonNull @Override public DeviceInfo getDeviceInfo() { return DeviceInfo.UNKNOWN; }
    @Override public int getAudioSessionId() { return 0; }

    // 音量 / 静音：单参 + 双参两个版本都要实现，注意不要重复写单参
    @Override public int getDeviceVolume() { return 0; }
    @Override public void setDeviceVolume(int volume) {}
    @Override public void setDeviceVolume(int volume, int flags) {}
    @Override public void increaseDeviceVolume() {}
    @Override public void increaseDeviceVolume(int flags) {}
    @Override public void decreaseDeviceVolume() {}
    @Override public void decreaseDeviceVolume(int flags) {}
    @Override public boolean isDeviceMuted() { return false; }
    @Override public void setDeviceMuted(boolean muted) {}
    @Override public void setDeviceMuted(boolean muted, int flags) {}
    @Override public void mute() { setVolume(0f); }
    @Override public void unmute() { setVolume(1f); }
}

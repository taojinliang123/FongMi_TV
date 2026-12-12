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

import is.xyz.mpv.MPVLib;

public final class MpvPlayerAdapter extends BasePlayer implements MPVLib.EventObserver {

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

    private boolean mpvCreated = false;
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
            if (prepared && mpvCreated) {
                try {
                    Double d = MPVLib.getPropertyDouble("duration");
                    if (d != null && d > 0 && (long) (d * 1000) != durationMs) {
                        durationMs = (long) (d * 1000);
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
        if (mpvCreated) return;
        try {
            MPVLib.create(context.getApplicationContext());
            mpvCreated = true;
            MPVLib.setOptionString("vo", "gpu");
            MPVLib.setOptionString("hwdec", "auto");
            MPVLib.setOptionString("user-agent", "Mozilla/5.0 (Linux; Android 12) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/120.0.0.0 Mobile Safari/537.36");
            MPVLib.setOptionString("tls-verify", "no");
            MPVLib.setOptionString("network-timeout", "30");
            MPVLib.addObserver(this);
            MPVLib.init();
            if (holder != null && holder.getSurface() != null && holder.getSurface().isValid()) {
                surface = holder.getSurface();
                MPVLib.attachSurface(surface);
            }
            if (urlToPlay != null) playUrl(urlToPlay, startPositionToPlay, headersToPlay);
        } catch (Throwable e) {
            e.printStackTrace();
        }
    }

    public void playUrl(String url, long startPositionMs, Map<String, String> headers) {
        this.urlToPlay = url;
        this.startPositionToPlay = startPositionMs;
        this.headersToPlay = headers;
        if (mediaItem == null && url != null) {
            mediaItem = new MediaItem.Builder().setUri(Uri.parse(url)).build();
        }
        updateTimeline();
        if (mpvCreated) {
android.util.Log.d("MPV", ">>> playUrl called, url=" + url + ", mpvCreated=" + mpvCreated);
            if (headers != null && !headers.isEmpty()) {
                StringBuilder sb = new StringBuilder();
                for (Map.Entry<String, String> entry : headers.entrySet()) {
                    if (entry.getValue() == null || entry.getValue().isEmpty()) continue;
                    if (sb.length() > 0) sb.append(",");
                    sb.append(entry.getKey()).append(": ").append(entry.getValue());
                }
android.util.Log.d("MPV", "headers=" + sb.toString());
                MPVLib.setPropertyString("http-header-fields", sb.toString());
            }
            android.util.Log.d("MPV", ">>> loadfile now: " + url);
MPVLib.command(new String[]{"loadfile", url, "replace"});
            if (startPositionMs > 0) {
                MPVLib.command(new String[]{"seek", String.valueOf(startPositionMs / 1000.0), "absolute"});
            }
            setPrepared(true, 0);
            setPlayWhenReady(true);
        }
    }

    @Override public void eventProperty(@NonNull String property) {}
    @Override public void eventProperty(@NonNull String property, long value) {}
    @Override public void eventProperty(@NonNull String property, boolean value) {}
    @Override public void eventProperty(@NonNull String property, double value) {}
    @Override public void eventProperty(@NonNull String property, @NonNull String value) {}
    @Override public void event(int eventId) {
        if (eventId == MPVLib.mpvEventId.MPV_EVENT_FILE_LOADED
                || eventId == MPVLib.mpvEventId.MPV_EVENT_PLAYBACK_RESTART) {
            try {
                Double d = MPVLib.getPropertyDouble("duration");
                if (d != null && d > 0) durationMs = (long) (d * 1000);
            } catch (Exception ignored) {}
            setPrepared(true, durationMs);
        }
    }

    public void setPrepared(boolean prepared, long durationMs) {
        this.prepared = prepared;
        if (durationMs > 0) this.durationMs = durationMs;
        if (prepared && mediaItem == null) {
            mediaItem = new MediaItem.Builder().setUri(Uri.parse(urlToPlay == null ? "http://placeholder" : urlToPlay)).build();
        }
        updateTimeline();
        setState(prepared ? STATE_READY : STATE_IDLE);
        if (prepared) {
            for (Player.Listener listener : listeners) listener.onIsPlayingChanged(playWhenReady);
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
        if (mediaItem == null) { setState(STATE_IDLE); return; }
        setState(STATE_READY);
    }

    @Override public long getCurrentPosition() {
        if (!mpvCreated || !prepared) return 0;
        try { Double p = MPVLib.getPropertyDouble("time-pos"); return p != null ? (long) (p * 1000) : 0; } catch (Exception e) { return 0; }
    }
    @Override public long getDuration() {
        if (!mpvCreated || !prepared) return durationMs;
        try { Double d = MPVLib.getPropertyDouble("duration"); return (d != null && d > 0) ? (long) (d * 1000) : durationMs; } catch (Exception e) { return durationMs; }
    }
    @Override public long getContentPosition() { return getCurrentPosition(); }

    @Override public void setPlayWhenReady(boolean playWhenReady) {
        this.playWhenReady = playWhenReady;
        if (mpvCreated) MPVLib.setPropertyString("pause", playWhenReady ? "no" : "yes");
        for (Player.Listener listener : listeners) {
            listener.onPlayWhenReadyChanged(playWhenReady, PLAY_WHEN_READY_CHANGE_REASON_USER_REQUEST);
            listener.onIsPlayingChanged(playWhenReady && prepared);
        }
    }
    @Override public boolean getPlayWhenReady() { return playWhenReady; }

    @Override protected void seekTo(int mediaItemIndex, long positionMs, int seekCommand, boolean isRepeatingPeriod) {
        if (mpvCreated && prepared) MPVLib.command(new String[]{"seek", String.valueOf(positionMs / 1000.0), "absolute"});
    }

    @Override public void stop() { setState(STATE_ENDED); }

    @Override public void release() {
        handler.removeCallbacksAndMessages(null);
        listeners.clear();
        if (mpvCreated) {
            try { MPVLib.removeObserver(this); } catch (Exception ignored) {}
            if (surface != null) { try { MPVLib.detachSurface(); } catch (Exception ignored) {} surface = null; }
            try { MPVLib.destroy(); } catch (Exception ignored) {}
            mpvCreated = false;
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
        if (mpvCreated) MPVLib.setPropertyString("speed", String.valueOf(playbackParameters.speed));
    }

    @Override public void clearVideoSurface() {
        if (mpvCreated && surface != null) { try { MPVLib.detachSurface(); } catch (Exception ignored) {} surface = null; }
    }
    @Override public void clearVideoSurface(@Nullable Surface surface) { if (this.surface == surface) clearVideoSurface(); }
    @Override public void setVideoSurface(@Nullable Surface surface) {
        this.surface = surface;
        if (mpvCreated && surface != null) MPVLib.attachSurface(surface);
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
    @Override public void setVolume(float audioVolume) { if (mpvCreated) MPVLib.setPropertyDouble("volume", audioVolume * 100); }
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

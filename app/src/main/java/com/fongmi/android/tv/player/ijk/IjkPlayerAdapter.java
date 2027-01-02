package com.fongmi.android.tv.player.ijk;

import android.net.Uri;
import android.os.Handler;
import android.os.Looper;
import android.text.TextUtils;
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
import androidx.media3.common.FlagSet;
import androidx.media3.common.Format;
import androidx.media3.common.MediaItem;
import androidx.media3.common.MediaMetadata;
import androidx.media3.common.MimeTypes;
import androidx.media3.common.PlaybackException;
import androidx.media3.common.PlaybackParameters;
import androidx.media3.common.Player;
import androidx.media3.common.Timeline;
import androidx.media3.common.TrackGroup;
import androidx.media3.common.TrackSelectionOverride;
import androidx.media3.common.TrackSelectionParameters;
import androidx.media3.common.Tracks;
import androidx.media3.common.VideoSize;
import androidx.media3.common.text.Cue;
import androidx.media3.common.text.CueGroup;
import androidx.media3.common.util.Size;
import androidx.media3.exoplayer.source.SinglePeriodTimeline;
import androidx.media3.extractor.text.CuesWithTiming;
import androidx.media3.extractor.text.SubtitleParser;
import androidx.media3.extractor.text.ssa.SsaParser;
import androidx.media3.extractor.text.subrip.SubripParser;
import androidx.media3.extractor.text.ttml.TtmlParser;
import androidx.media3.extractor.text.webvtt.WebvttParser;

import com.fongmi.android.tv.App;
import com.fongmi.android.tv.bean.Sub;
import com.fongmi.android.tv.player.track.TrackUtil;
import com.github.catvod.net.OkHttp;
import com.github.catvod.utils.Task;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.InputStream;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.CopyOnWriteArrayList;

import okhttp3.Request;
import okhttp3.Response;
import okhttp3.ResponseBody;

import tv.danmaku.ijk.media.player.IMediaPlayer;
import tv.danmaku.ijk.media.player.IjkMediaMeta;
import tv.danmaku.ijk.media.player.IjkMediaPlayer;
import tv.danmaku.ijk.media.player.misc.IMediaFormat;
import tv.danmaku.ijk.media.player.misc.ITrackInfo;
import tv.danmaku.ijk.media.player.misc.IjkTrackInfo;

/**
 * 把 ijkplayer 的 IMediaPlayer 适配成 Media3 的 Player 接口，
 * 使其能挂进既有的 PlayerManager / PlayerView / 弹幕时钟体系。
 * 单条目播放器：不支持播放列表；音轨/视频轨经内核 getTrackInfo/selectTrack
 * 组装成 Media3 Tracks 接入既有轨道面板，内嵌字幕轨不纳入（选中也无法出字）；
 * 外挂字幕由本类在应用层解析（SRT/VTT/ASS/TTML），按进度经 onCues 喂给
 * PlayerView 的 SubtitleView 显示。
 */
public final class IjkPlayerAdapter extends BasePlayer {

    private static final Player.Commands AVAILABLE_COMMANDS = new Player.Commands.Builder()
            .addAll(
                    COMMAND_PLAY_PAUSE,
                    COMMAND_PREPARE,
                    COMMAND_STOP,
                    COMMAND_SEEK_IN_CURRENT_MEDIA_ITEM,
                    COMMAND_SEEK_TO_DEFAULT_POSITION,
                    COMMAND_SEEK_BACK,
                    COMMAND_SEEK_FORWARD,
                    COMMAND_SET_SPEED_AND_PITCH,
                    COMMAND_SET_REPEAT_MODE,
                    COMMAND_GET_CURRENT_MEDIA_ITEM,
                    COMMAND_GET_TIMELINE,
                    COMMAND_GET_METADATA,
                    COMMAND_SET_MEDIA_ITEM,
                    COMMAND_CHANGE_MEDIA_ITEMS,
                    COMMAND_GET_AUDIO_ATTRIBUTES,
                    COMMAND_SET_AUDIO_ATTRIBUTES,
                    COMMAND_GET_VOLUME,
                    COMMAND_SET_VOLUME,
                    COMMAND_SET_VIDEO_SURFACE,
                    COMMAND_GET_TRACKS,
                    COMMAND_SET_TRACK_SELECTION_PARAMETERS)
            .build();

    private final List<Player.Listener> listeners = new CopyOnWriteArrayList<>();
    private final Handler handler = new Handler(Looper.getMainLooper());
    private final IjkMediaPlayer ijk;

    @Nullable private MediaItem mediaItem;
    private java.util.Map<String, String> headers = java.util.Map.of();
    private Timeline timeline = Timeline.EMPTY;
    @Nullable private PlaybackException playerError;
    private PlaybackParameters playbackParameters = PlaybackParameters.DEFAULT;
    private TrackSelectionParameters trackSelectionParameters = TrackSelectionParameters.DEFAULT;
    private Tracks currentTracks = Tracks.EMPTY;
    private final Map<Integer, Integer> trackTypes = new HashMap<>(); // ijk 全局序号 -> C.TRACK_TYPE_*
    private int selectedAudioTrack = -1;
    private int selectedVideoTrack = -1;
    private int defaultAudioTrack = -1;
    private int defaultVideoTrack = -1;
    private AudioAttributes audioAttributes = AudioAttributes.DEFAULT;
    private MediaMetadata playlistMetadata = MediaMetadata.EMPTY;
    private VideoSize videoSize = VideoSize.UNKNOWN;
    @Nullable private Surface surface;
    private int state = STATE_IDLE;
    private int repeatMode = REPEAT_MODE_OFF;
    private int bufferedPercent;
    private long pendingSeekMs = C.TIME_UNSET;
    private long seekPositionMs;
    private float volume = 1f;
    private boolean playWhenReady;
    private boolean loading;
    private boolean preparing;
    private boolean prepared;
    private boolean released;
    private boolean rendered;
    private boolean monitoring;
    private long monitorPosMs = -1;
    private int monitorPlayingTicks;
    private boolean startKickUsed;

    // 这套 ijk 构建的原生 getCurrentPosition 会冻结（软硬解都一样、画面却在播），
    // 位置改由适配层按墙钟维护：播放时累进、暂停/缓冲时冻结、拖动时重置；
    // 原生位置一旦恢复走动且与维护值偏差超过 2 秒，就对齐回原生值
    private long clockBaseMs;
    private long clockAnchorMs;
    private boolean clockRunning;
    private long lastNativePosMs = -1;

    private long computePosition() {
        if (!clockRunning) return clockBaseMs;
        return clockBaseMs + (long) ((android.os.SystemClock.elapsedRealtime() - clockAnchorMs) * playbackParameters.speed);
    }

    private void clockFreeze() {
        clockBaseMs = computePosition();
        clockRunning = false;
    }

    private void clockResume() {
        clockAnchorMs = android.os.SystemClock.elapsedRealtime();
        clockRunning = true;
    }

    private void clockSet(long positionMs) {
        clockBaseMs = Math.max(0, positionMs);
        clockAnchorMs = android.os.SystemClock.elapsedRealtime();
    }

    private volatile List<CuesWithTiming> timedCues = List.of();
    private List<Cue> lastCues = List.of();
    private CueGroup currentCueGroup = CueGroup.EMPTY_TIME_ZERO;
    private int subtitleGeneration;

    // 状态进出以 ijk 事件为准（与 TVBoxOS 同构）；巡检做两件兜底：
    // 1) BUFFERING 中已出画且 ijk 自报正在播放持续 2 秒，强制回 READY，避免一直转圈；
    // 2) 原生位置恢复走动且与维护时钟偏差超过 2 秒时，把维护时钟对齐回原生位置
    private final Runnable progressMonitor = new Runnable() {
        @Override
        public void run() {
            if (released || !monitoring) return;
            if (prepared && state != STATE_ENDED) {
                long nativePos = -1;
                try {
                    nativePos = ijk.getCurrentPosition();
                } catch (Throwable ignored) {
                }
                if (nativePos > 0 && nativePos != lastNativePosMs && Math.abs(nativePos - computePosition()) > 2000) {
                    clockSet(nativePos);
                    if (clockRunning) clockResume();
                }
                if (nativePos >= 0) lastNativePosMs = nativePos;
                if (state == STATE_BUFFERING && playWhenReady && ijk.isPlaying() && nativePos > 0 && nativePos != monitorPosMs) {
                    if (monitorPosMs >= 0 && ++monitorPlayingTicks >= 2) {
                        setLoading(false);
                        setState(STATE_READY);
                        notifyIsPlayingChanged();
                    }
                    monitorPosMs = nativePos;
                } else if (state == STATE_BUFFERING && rendered && playWhenReady && ijk.isPlaying() && ++monitorPlayingTicks >= 4) {
                    setLoading(false);
                    setState(STATE_READY);
                    notifyIsPlayingChanged();
                }
            }
            updateCues(false);
            handler.postDelayed(this, 500);
        }
    };

    private void startMonitoring() {
        if (monitoring) return;
        monitoring = true;
        monitorPosMs = -1;
        monitorPlayingTicks = 0;
        handler.removeCallbacks(progressMonitor);
        handler.postDelayed(progressMonitor, 500);
    }

    private void stopMonitoring() {
        monitoring = false;
        handler.removeCallbacks(progressMonitor);
    }

    public IjkPlayerAdapter() {
        ijk = new IjkMediaPlayer();
        ijk.setOnPreparedListener(this::onPrepared);
        ijk.setOnCompletionListener(mp -> onCompletion());
        ijk.setOnErrorListener((mp, what, extra) -> onError(what, extra));
        ijk.setOnInfoListener(this::onInfo);
        ijk.setOnVideoSizeChangedListener((mp, w, h, sarNum, sarDen) -> onVideoSize(w, h, sarNum, sarDen));
        ijk.setOnSeekCompleteListener(mp -> onSeekComplete());
        ijk.setOnBufferingUpdateListener((mp, percent) -> bufferedPercent = Math.clamp(percent, 0, 100));
    }

    public IjkMediaPlayer getIjk() {
        return ijk;
    }

    /** 引擎 addSubtitle 的入口：就地换字幕，不重启播放。 */
    public void setExternalSubtitle(@Nullable Sub sub) {
        if (sub == null || sub.isEmpty()) loadSubtitle(null, null);
        else loadSubtitle(sub.getUri(), sub.getFormat());
    }

    private void setSubtitleFromItem(@Nullable MediaItem item) {
        MediaItem.LocalConfiguration local = item == null ? null : item.localConfiguration;
        List<MediaItem.SubtitleConfiguration> configs = local == null ? null : local.subtitleConfigurations;
        if (configs == null || configs.isEmpty()) {
            loadSubtitle(null, null);
            return;
        }
        MediaItem.SubtitleConfiguration chosen = configs.get(0);
        for (MediaItem.SubtitleConfiguration config : configs) {
            if ((config.selectionFlags & C.SELECTION_FLAG_DEFAULT) != 0) {
                chosen = config;
                break;
            }
        }
        loadSubtitle(chosen.uri, chosen.mimeType);
    }

    private void loadSubtitle(@Nullable Uri uri, @Nullable String mimeType) {
        int generation = ++subtitleGeneration;
        timedCues = List.of();
        handler.post(() -> {
            if (generation == subtitleGeneration) updateCues(true);
        });
        if (uri == null) return;
        Task.execute(() -> {
            try {
                byte[] data = readSubtitleBytes(uri);
                if (data == null || data.length == 0) return;
                List<CuesWithTiming> parsed = new ArrayList<>();
                createSubtitleParser(mimeType, uri).parse(data, 0, data.length, SubtitleParser.OutputOptions.allCues(), parsed::add);
                parsed.sort(Comparator.comparingLong(cues -> cues.startTimeUs));
                handler.post(() -> {
                    if (released || generation != subtitleGeneration) return;
                    timedCues = parsed;
                    updateCues(true);
                });
            } catch (Throwable ignored) {
            }
        });
    }

    private byte[] readSubtitleBytes(Uri uri) throws Exception {
        String scheme = uri.getScheme();
        if ("http".equals(scheme) || "https".equals(scheme)) {
            Request request = new Request.Builder().url(uri.toString()).build();
            try (Response response = OkHttp.client().newCall(request).execute()) {
                ResponseBody body = response.body();
                return body == null ? null : body.bytes();
            }
        }
        InputStream input;
        if ("content".equals(scheme)) input = App.get().getContentResolver().openInputStream(uri);
        else input = new FileInputStream(new File(uri.getPath() == null ? uri.toString() : uri.getPath()));
        if (input == null) return null;
        try (InputStream stream = input; ByteArrayOutputStream output = new ByteArrayOutputStream()) {
            byte[] buffer = new byte[8192];
            int read;
            while ((read = stream.read(buffer)) != -1) output.write(buffer, 0, read);
            return output.toByteArray();
        }
    }

    private SubtitleParser createSubtitleParser(@Nullable String mimeType, Uri uri) {
        String mime = TextUtils.isEmpty(mimeType) ? TrackUtil.getSubtitleMimeType(uri.getPath()) : mimeType;
        if (MimeTypes.TEXT_VTT.equals(mime)) return new WebvttParser();
        if (MimeTypes.TEXT_SSA.equals(mime)) return new SsaParser();
        if (MimeTypes.APPLICATION_TTML.equals(mime)) return new TtmlParser();
        return new SubripParser();
    }

    private void updateCues(boolean force) {
        if (released) return;
        List<Cue> active = List.of();
        List<CuesWithTiming> all = timedCues;
        if (!all.isEmpty() && prepared) {
            long positionUs = getCurrentPosition() * 1000;
            List<Cue> merged = null;
            for (CuesWithTiming timing : all) {
                if (timing.startTimeUs > positionUs) break;
                if (timing.endTimeUs > positionUs) {
                    if (merged == null) merged = new ArrayList<>();
                    merged.addAll(timing.cues);
                }
            }
            if (merged != null) active = merged;
        }
        if (!force && active.equals(lastCues)) return;
        lastCues = active;
        currentCueGroup = new CueGroup(active, getCurrentPosition() * 1000);
        for (Player.Listener listener : listeners) listener.onCues(currentCueGroup);
    }

    /** MediaItem 不携带 HTTP 请求头，由引擎在 setMediaItem 时单独传入。 */
    public void setHeaders(java.util.Map<String, String> headers) {
        this.headers = headers == null ? java.util.Map.of() : headers;
    }

    public boolean isPrepared() {
        return prepared;
    }

    public boolean isReleased() {
        return released;
    }

    // ---- ijk 事件 ----

    private void onPrepared(IMediaPlayer mp) {
        if (released) return;
        preparing = false;
        prepared = true;
        setLoading(false);
        updateTimeline();
        if (pendingSeekMs != C.TIME_UNSET && pendingSeekMs > 0) {
            seekPositionMs = pendingSeekMs;
            ijk.seekTo(pendingSeekMs);
        }
        pendingSeekMs = C.TIME_UNSET;
        setState(STATE_READY);
        refreshTracksFromKernel();
        clockSet(seekPositionMs);
        clockRunning = playWhenReady;
        if (clockRunning) clockResume();
        if (playWhenReady) ijk.start();
        else ijk.pause();
        notifyIsPlayingChanged();
        // 起播看门狗：个别流 ijk 备好后不进入播放（不出画、一直转圈、拖一下进度条就好），
        // 2 秒后仍未出画就按同款动作 seek 一次把它踢进播放，每个条目只踢一次
        handler.postDelayed(() -> {
            if (released || !prepared || !playWhenReady || rendered || state == STATE_ENDED || startKickUsed) return;
            startKickUsed = true;
            try {
                if (!ijk.isPlaying()) ijk.start();
                ijk.seekTo(seekPositionMs);
            } catch (Throwable ignored) {
            }
        }, 2000);
    }

    private void onCompletion() {
        if (released) return;
        if (repeatMode == REPEAT_MODE_ONE) return; // ijk looping 接管，不会上报完成
        stopMonitoring();
        setState(STATE_ENDED);
        notifyIsPlayingChanged();
    }

    private boolean onError(int what, int extra) {
        if (released) return true;
        preparing = false;
        stopMonitoring();
        setLoading(false);
        playerError = new PlaybackException("ijk error what=" + what + " extra=" + extra, null, PlaybackException.ERROR_CODE_REMOTE_ERROR);
        for (Player.Listener listener : listeners) listener.onPlayerError(playerError);
        // 与 ExoPlayer 一致：带 error 的状态只能是 IDLE，否则会话层快照重建会抛异常
        setState(STATE_IDLE);
        return true;
    }

    private boolean onInfo(IMediaPlayer mp, int what, int extra) {
        if (released) return false;
        switch (what) {
            case IMediaPlayer.MEDIA_INFO_BUFFERING_START -> {
                // 与 TVBoxOS 一致：每次 BUFFERING_START 都进 BUFFERING，靠 END/首帧/巡检兜底回 READY
                setLoading(true);
                if (prepared && state == STATE_READY) setState(STATE_BUFFERING);
            }
            case IMediaPlayer.MEDIA_INFO_BUFFERING_END -> {
                setLoading(false);
                if (prepared && state == STATE_BUFFERING) setState(STATE_READY);
                notifyIsPlayingChanged();
            }
            case IMediaPlayer.MEDIA_INFO_VIDEO_RENDERING_START -> {
                rendered = true;
                setLoading(false);
                if (prepared && state == STATE_BUFFERING) setState(STATE_READY);
                for (Player.Listener listener : listeners) listener.onRenderedFirstFrame();
            }
        }
        return false;
    }

    private void onVideoSize(int width, int height, int sarNum, int sarDen) {
        if (released || width <= 0 || height <= 0) return;
        float ratio = sarNum > 0 && sarDen > 0 ? (float) sarNum / sarDen : 1f;
        VideoSize size = new VideoSize(width, height, ratio);
        if (size.equals(videoSize)) return;
        videoSize = size;
        for (Player.Listener listener : listeners) listener.onVideoSizeChanged(size);
        for (Player.Listener listener : listeners) listener.onSurfaceSizeChanged(width, height);
    }

    private void onSeekComplete() {
        if (released) return;
        Player.PositionInfo oldPosition = positionInfo(Math.max(0, getCurrentPosition()));
        Player.PositionInfo newPosition = positionInfo(seekPositionMs);
        for (Player.Listener listener : listeners) listener.onPositionDiscontinuity(oldPosition, newPosition, DISCONTINUITY_REASON_SEEK);
        notifyEvents(Player.EVENT_POSITION_DISCONTINUITY);
        clockSet(seekPositionMs);
        if (!playWhenReady) {
            setLoading(false);
            setState(STATE_READY);
        }
        updateCues(true);
    }

    private Player.PositionInfo positionInfo(long positionMs) {
        return new Player.PositionInfo(null, 0, mediaItem, null, 0, positionMs, positionMs, -1, -1);
    }

    private void updateTimeline() {
        if (mediaItem == null) {
            timeline = Timeline.EMPTY;
            return;
        }
        long durationUs = prepared ? ijk.getDuration() * 1000L : C.TIME_UNSET;
        timeline = new SinglePeriodTimeline(durationUs, true, false, false, null, mediaItem);
        for (Player.Listener listener : listeners) listener.onTimelineChanged(timeline, TIMELINE_CHANGE_REASON_SOURCE_UPDATE);
        notifyEvents(Player.EVENT_TIMELINE_CHANGED);
    }

    private void setState(int newState) {
        if (state == newState) return;
        // 会话层 State 校验：IDLE/ENDED 下 isLoading 必须为 false，否则快照重建直接抛异常
        if ((newState == STATE_IDLE || newState == STATE_ENDED) && loading) setLoading(false);
        state = newState;
        // 每次进入 BUFFERING 都重置巡检基准，避免拿旧位置误判；位置时钟随状态冻结/恢复
        if (newState == STATE_BUFFERING) {
            monitorPosMs = -1;
            monitorPlayingTicks = 0;
            clockFreeze();
        } else if (newState == STATE_READY && playWhenReady && prepared) {
            clockResume();
        } else if (newState == STATE_ENDED) {
            clockFreeze();
        }
        for (Player.Listener listener : listeners) listener.onPlaybackStateChanged(newState);
        notifyEvents(Player.EVENT_PLAYBACK_STATE_CHANGED);
    }

    private void setLoading(boolean value) {
        if (loading == value) return;
        if (value && (state == STATE_IDLE || state == STATE_ENDED)) return;
        loading = value;
        for (Player.Listener listener : listeners) {
            listener.onLoadingChanged(value);
            listener.onIsLoadingChanged(value);
        }
        notifyEvents(Player.EVENT_IS_LOADING_CHANGED);
    }

    private void notifyIsPlayingChanged() {
        boolean playing = isPlaying();
        for (Player.Listener listener : listeners) listener.onIsPlayingChanged(playing);
        notifyEvents(Player.EVENT_IS_PLAYING_CHANGED);
    }

    // 必须补发 onEvents：会话层的 ForwardingSimpleBasePlayer 只靠 onEvents 刷新状态快照，
    // 缺了它控制器侧（进度条、加载圈）会永远停在初始快照上，尽管播放本身正常
    private void notifyEvents(int... flags) {
        if (listeners.isEmpty()) return;
        FlagSet.Builder builder = new FlagSet.Builder();
        for (int flag : flags) builder.add(flag);
        Player.Events events = new Player.Events(builder.build());
        for (Player.Listener listener : listeners) listener.onEvents(this, events);
    }

    private void applySurface() {
        if (released) return;
        try {
            ijk.setSurface(surface);
        } catch (Throwable ignored) {
        }
    }

    // ---- Player 接口 ----

    @Override
    public Looper getApplicationLooper() {
        return Looper.getMainLooper();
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
    public void setMediaItems(@NonNull List<MediaItem> mediaItems, boolean resetPosition) {
        setMediaItems(mediaItems, 0, resetPosition ? C.TIME_UNSET : Math.max(0, getCurrentPosition()));
    }

    @Override
    public void setMediaItems(@NonNull List<MediaItem> mediaItems, int startIndex, long startPositionMs) {
        if (released) return;
        mediaItem = mediaItems.isEmpty() ? null : mediaItems.get(Math.clamp(startIndex, 0, mediaItems.size() - 1));
        playerError = null;
        prepared = false;
        preparing = false;
        rendered = false;
        stopMonitoring();
        setSubtitleFromItem(mediaItem);
        bufferedPercent = 0;
        videoSize = VideoSize.UNKNOWN;
        pendingSeekMs = startPositionMs;
        seekPositionMs = startPositionMs == C.TIME_UNSET ? 0 : startPositionMs;
        clockSet(seekPositionMs);
        clockRunning = false;
        lastNativePosMs = -1;
        startKickUsed = false;
        currentTracks = Tracks.EMPTY;
        trackTypes.clear();
        selectedAudioTrack = selectedVideoTrack = defaultAudioTrack = defaultVideoTrack = -1;
        try {
            ijk.reset();
        } catch (Throwable ignored) {
        }
        // 先落 IDLE 再换时间线：空时间线只允许配 IDLE/ENDED，反序会在快照重建时抛异常
        setState(STATE_IDLE);
        updateTimeline();
        for (Player.Listener listener : listeners) listener.onMediaItemTransition(mediaItem, MEDIA_ITEM_TRANSITION_REASON_PLAYLIST_CHANGED);
        for (Player.Listener listener : listeners) listener.onAvailableCommandsChanged(getAvailableCommands());
    }

    @Override
    public void addMediaItems(int index, @NonNull List<MediaItem> mediaItems) {
        if (mediaItem == null) setMediaItems(mediaItems, 0, C.TIME_UNSET);
    }

    @Override
    public void moveMediaItems(int fromIndex, int toIndex, int newFromIndex) {
    }

    @Override
    public void replaceMediaItems(int fromIndex, int toIndex, @NonNull List<MediaItem> mediaItems) {
        setMediaItems(mediaItems, 0, C.TIME_UNSET);
    }

    @Override
    public void removeMediaItems(int fromIndex, int toIndex) {
        if (fromIndex == 0) setMediaItems(List.of(), 0, C.TIME_UNSET);
    }

    @Override
    public Player.Commands getAvailableCommands() {
        return AVAILABLE_COMMANDS;
    }

    @Override
    public void prepare() {
        if (released || mediaItem == null || prepared || preparing) return;
        MediaItem.RequestMetadata request = mediaItem.requestMetadata;
        android.net.Uri uri = request.mediaUri;
        if (uri == null && mediaItem.localConfiguration != null) uri = mediaItem.localConfiguration.uri;
        if (uri == null) {
            onError(IMediaPlayer.MEDIA_ERROR_UNKNOWN, 0);
            return;
        }
        preparing = true;
        playerError = null;
        setState(STATE_BUFFERING);
        setLoading(true);
        startMonitoring();
        try {
            ijk.setDataSource(com.fongmi.android.tv.App.get(), uri, headers);
            applySurface();
            ijk.setAudioStreamType(android.media.AudioManager.STREAM_MUSIC);
            ijk.prepareAsync();
        } catch (Throwable e) {
            preparing = false;
            setLoading(false);
            playerError = new PlaybackException("ijk setDataSource failed", e, PlaybackException.ERROR_CODE_IO_NETWORK_CONNECTION_FAILED);
            for (Player.Listener listener : listeners) listener.onPlayerError(playerError);
            setState(STATE_IDLE);
        }
    }

    @Override
    public int getPlaybackState() {
        return state;
    }

    @Override
    public int getPlaybackSuppressionReason() {
        return PLAYBACK_SUPPRESSION_REASON_NONE;
    }

    @Nullable
    @Override
    public PlaybackException getPlayerError() {
        return playerError;
    }

    @Override
    public void setPlayWhenReady(boolean playWhenReady) {
        if (this.playWhenReady == playWhenReady) {
            if (playWhenReady && prepared && !ijk.isPlaying() && state != STATE_ENDED) ijk.start();
            return;
        }
        this.playWhenReady = playWhenReady;
        if (prepared) {
            if (playWhenReady) {
                ijk.start();
                clockResume();
            } else {
                clockFreeze();
                ijk.pause();
            }
        }
        for (Player.Listener listener : listeners) listener.onPlayWhenReadyChanged(playWhenReady, PLAY_WHEN_READY_CHANGE_REASON_USER_REQUEST);
        notifyEvents(Player.EVENT_PLAY_WHEN_READY_CHANGED);
        notifyIsPlayingChanged();
    }

    @Override
    public boolean getPlayWhenReady() {
        return playWhenReady;
    }

    @Override
    public void setRepeatMode(int repeatMode) {
        this.repeatMode = repeatMode;
        try {
            ijk.setLooping(repeatMode == REPEAT_MODE_ONE);
        } catch (Throwable ignored) {
        }
        for (Player.Listener listener : listeners) listener.onRepeatModeChanged(repeatMode);
    }

    @Override
    public int getRepeatMode() {
        return repeatMode;
    }

    @Override
    public void setShuffleModeEnabled(boolean shuffleModeEnabled) {
    }

    @Override
    public boolean getShuffleModeEnabled() {
        return false;
    }

    @Override
    public boolean isLoading() {
        return loading;
    }

    @Override
    protected void seekTo(int mediaItemIndex, long positionMs, int seekCommand, boolean isRepeatingPeriod) {
        if (released) return;
        seekPositionMs = Math.max(0, positionMs);
        if (!prepared) {
            pendingSeekMs = seekPositionMs;
            return;
        }
        clockSet(seekPositionMs);
        // 快进后 ijk 可能不发 BUFFERING_START，主动进 BUFFERING 转圈并冻结时钟，
        // 靠出画/BUFFERING_END/巡检回 READY，避免黑屏加载中界面却显示正常播放
        rendered = false;
        setLoading(true);
        setState(STATE_BUFFERING);
        try {
            ijk.seekTo(seekPositionMs);
        } catch (Throwable ignored) {
        }
    }

    @Override
    public long getSeekBackIncrement() {
        return 5000;
    }

    @Override
    public long getSeekForwardIncrement() {
        return 15000;
    }

    @Override
    public long getMaxSeekToPreviousPosition() {
        return 3000;
    }

    @Override
    public void setPlaybackParameters(@NonNull PlaybackParameters playbackParameters) {
        boolean running = clockRunning;
        if (running) clockFreeze();
        this.playbackParameters = playbackParameters;
        if (running) clockResume();
        try {
            ijk.setSpeed(playbackParameters.speed);
        } catch (Throwable ignored) {
        }
        for (Player.Listener listener : listeners) listener.onPlaybackParametersChanged(playbackParameters);
    }

    @NonNull
    @Override
    public PlaybackParameters getPlaybackParameters() {
        return playbackParameters;
    }

    @Override
    public void stop() {
        if (released) return;
        try {
            ijk.stop();
        } catch (Throwable ignored) {
        }
        prepared = false;
        preparing = false;
        setLoading(false);
        setState(STATE_IDLE);
        notifyIsPlayingChanged();
    }

    @Override
    public void release() {
        if (released) return;
        released = true;
        try {
            ijk.release();
        } catch (Throwable ignored) {
        }
        listeners.clear();
        handler.removeCallbacksAndMessages(null);
    }

    @NonNull
    @Override
    public Timeline getCurrentTimeline() {
        return timeline;
    }

    @Override
    public int getCurrentPeriodIndex() {
        return 0;
    }

    @Override
    public int getCurrentMediaItemIndex() {
        return 0;
    }

    @Override
    public long getDuration() {
        if (!prepared) return C.TIME_UNSET;
        try {
            long duration = ijk.getDuration();
            return duration <= 0 ? C.TIME_UNSET : duration;
        } catch (Throwable e) {
            return C.TIME_UNSET;
        }
    }

    @Override
    public long getCurrentPosition() {
        if (!prepared) return pendingSeekMs == C.TIME_UNSET ? 0 : pendingSeekMs;
        long position = computePosition();
        long duration = getDuration();
        if (duration != C.TIME_UNSET) position = Math.min(position, duration);
        return Math.max(0, position);
    }

    @Override
    public long getBufferedPosition() {
        long duration = getDuration();
        if (duration == C.TIME_UNSET) return getCurrentPosition();
        return Math.max(getCurrentPosition(), duration * bufferedPercent / 100);
    }

    @Override
    public long getTotalBufferedDuration() {
        return Math.max(0, getBufferedPosition() - getCurrentPosition());
    }

    @Override
    public long getContentPosition() {
        return getCurrentPosition();
    }

    @Override
    public long getContentBufferedPosition() {
        return getBufferedPosition();
    }

    @Override
    public int getCurrentAdGroupIndex() {
        return -1;
    }

    @Override
    public int getCurrentAdIndexInAdGroup() {
        return -1;
    }

    @Override
    public boolean isPlayingAd() {
        return false;
    }

    @Override
    public void setAudioAttributes(@NonNull AudioAttributes audioAttributes, boolean handleAudioFocus) {
        this.audioAttributes = audioAttributes;
    }

    @NonNull
    @Override
    public AudioAttributes getAudioAttributes() {
        return audioAttributes;
    }

    @Override
    public void setVolume(float audioVolume) {
        volume = Math.clamp(audioVolume, 0f, 1f);
        try {
            ijk.setVolume(volume, volume);
        } catch (Throwable ignored) {
        }
    }

    @Override
    public float getVolume() {
        return volume;
    }

    @Override
    public void clearVideoSurface() {
        surface = null;
        applySurface();
    }

    @Override
    public void clearVideoSurface(@Nullable Surface surface) {
        if (this.surface == surface) clearVideoSurface();
    }

    @Override
    public void setVideoSurface(@Nullable Surface surface) {
        this.surface = surface;
        applySurface();
        if (surface != null && videoSize != VideoSize.UNKNOWN) {
            for (Player.Listener listener : listeners) listener.onSurfaceSizeChanged(videoSize.width, videoSize.height);
        }
    }

    @Override
    public void setVideoSurfaceHolder(@Nullable SurfaceHolder surfaceHolder) {
        setVideoSurface(surfaceHolder == null ? null : surfaceHolder.getSurface());
    }

    @Override
    public void clearVideoSurfaceHolder(@Nullable SurfaceHolder surfaceHolder) {
        if (surfaceHolder != null && surfaceHolder.getSurface() == surface) clearVideoSurface();
    }

    @Override
    public void setVideoSurfaceView(@Nullable SurfaceView surfaceView) {
        setVideoSurface(surfaceView == null ? null : surfaceView.getHolder().getSurface());
    }

    @Override
    public void clearVideoSurfaceView(@Nullable SurfaceView surfaceView) {
        if (surfaceView != null && surfaceView.getHolder().getSurface() == surface) clearVideoSurface();
    }

    @Override
    public void setVideoTextureView(@Nullable TextureView textureView) {
    }

    @Override
    public void clearVideoTextureView(@Nullable TextureView textureView) {
    }

    @NonNull
    @Override
    public VideoSize getVideoSize() {
        return videoSize;
    }

    @NonNull
    @Override
    public Size getSurfaceSize() {
        return videoSize == VideoSize.UNKNOWN ? Size.UNKNOWN : new Size(videoSize.width, videoSize.height);
    }

    // ---- 轨道：把 ijk 内核的轨道表组装成 Media3 Tracks，选轨回写内核 ----

    /** 备好后从内核读轨道表：当前选中轨即内核默认轨，记下来供清 override 时回退。 */
    private void refreshTracksFromKernel() {
        try {
            selectedAudioTrack = ijk.getSelectedTrack(ITrackInfo.MEDIA_TRACK_TYPE_AUDIO);
            selectedVideoTrack = ijk.getSelectedTrack(ITrackInfo.MEDIA_TRACK_TYPE_VIDEO);
        } catch (Throwable ignored) {
            selectedAudioTrack = selectedVideoTrack = -1;
        }
        defaultAudioTrack = selectedAudioTrack;
        defaultVideoTrack = selectedVideoTrack;
        rebuildTracks();
    }

    private void rebuildTracks() {
        currentTracks = buildTracks();
        for (Player.Listener listener : listeners) listener.onTracksChanged(currentTracks);
        notifyEvents(Player.EVENT_TRACKS_CHANGED);
    }

    private Tracks buildTracks() {
        trackTypes.clear();
        IjkTrackInfo[] infos;
        try {
            infos = ijk.getTrackInfo();
        } catch (Throwable ignored) {
            return Tracks.EMPTY;
        }
        if (infos == null || infos.length == 0) return Tracks.EMPTY;
        List<Format> audio = new ArrayList<>();
        List<Format> video = new ArrayList<>();
        for (int i = 0; i < infos.length; i++) {
            ITrackInfo info = infos[i];
            if (info == null) continue;
            if (info.getTrackType() == ITrackInfo.MEDIA_TRACK_TYPE_AUDIO) {
                trackTypes.put(i, C.TRACK_TYPE_AUDIO);
                audio.add(buildFormat(i, info, false));
            } else if (info.getTrackType() == ITrackInfo.MEDIA_TRACK_TYPE_VIDEO) {
                trackTypes.put(i, C.TRACK_TYPE_VIDEO);
                video.add(buildFormat(i, info, true));
            }
            // 内嵌字幕轨（TIMEDTEXT/SUBTITLE）不纳入：面板选了也无法经现有管线出字，字幕继续走外挂
        }
        List<Tracks.Group> groups = new ArrayList<>();
        if (!video.isEmpty()) groups.add(makeGroup(video, selectedVideoTrack));
        if (!audio.isEmpty()) groups.add(makeGroup(audio, selectedAudioTrack));
        return groups.isEmpty() ? Tracks.EMPTY : new Tracks(groups);
    }

    private Tracks.Group makeGroup(List<Format> formats, int selectedGlobal) {
        int[] support = new int[formats.size()];
        boolean[] selected = new boolean[formats.size()];
        for (int i = 0; i < formats.size(); i++) {
            support[i] = C.FORMAT_HANDLED;
            selected[i] = parseGlobal(formats.get(i)) == selectedGlobal;
        }
        return new Tracks.Group(new TrackGroup(formats.toArray(new Format[0])), false, support, selected);
    }

    private int parseGlobal(@Nullable Format format) {
        if (format == null || format.id == null) return -1;
        try {
            return Integer.parseInt(format.id);
        } catch (NumberFormatException ignored) {
            return -1;
        }
    }

    private Format buildFormat(int global, ITrackInfo info, boolean isVideo) {
        IMediaFormat format = null;
        try {
            format = info.getFormat();
        } catch (Throwable ignored) {
        }
        String codec = format == null ? null : format.getString(IjkMediaMeta.IJKM_KEY_CODEC_NAME);
        Format.Builder builder = new Format.Builder()
                .setId(String.valueOf(global))
                .setLanguage(info.getLanguage())
                .setSampleMimeType(mimeTypeFor(isVideo, codec))
                .setCodecs(codec);
        if (format != null) {
            int bitrate = format.getInteger(IjkMediaMeta.IJKM_KEY_BITRATE);
            if (bitrate > 0) builder.setAverageBitrate(bitrate);
            if (isVideo) {
                int width = format.getInteger(IjkMediaMeta.IJKM_KEY_WIDTH);
                int height = format.getInteger(IjkMediaMeta.IJKM_KEY_HEIGHT);
                if (width > 0) builder.setWidth(width);
                if (height > 0) builder.setHeight(height);
                int fpsNum = format.getInteger(IjkMediaMeta.IJKM_KEY_FPS_NUM);
                int fpsDen = format.getInteger(IjkMediaMeta.IJKM_KEY_FPS_DEN);
                if (fpsNum > 0 && fpsDen > 0) builder.setFrameRate((float) fpsNum / fpsDen);
            } else {
                int sampleRate = format.getInteger(IjkMediaMeta.IJKM_KEY_SAMPLE_RATE);
                if (sampleRate > 0) builder.setSampleRate(sampleRate);
                int layout = format.getInteger(IjkMediaMeta.IJKM_KEY_CHANNEL_LAYOUT);
                if (layout > 0) builder.setChannelCount(Integer.bitCount(layout));
            }
        }
        return builder.build();
    }

    private String mimeTypeFor(boolean isVideo, @Nullable String codec) {
        if (codec == null) return isVideo ? MimeTypes.VIDEO_UNKNOWN : MimeTypes.AUDIO_UNKNOWN;
        switch (codec.toLowerCase(Locale.ROOT)) {
            case "aac":
                return MimeTypes.AUDIO_AAC;
            case "mp3":
                return MimeTypes.AUDIO_MPEG;
            case "ac3":
                return MimeTypes.AUDIO_AC3;
            case "eac3":
                return MimeTypes.AUDIO_E_AC3;
            case "dts":
                return MimeTypes.AUDIO_DTS;
            case "flac":
                return MimeTypes.AUDIO_FLAC;
            case "opus":
                return MimeTypes.AUDIO_OPUS;
            case "vorbis":
                return MimeTypes.AUDIO_VORBIS;
            case "truehd":
                return MimeTypes.AUDIO_TRUEHD;
            case "alac":
                return MimeTypes.AUDIO_ALAC;
            case "h264":
                return MimeTypes.VIDEO_H264;
            case "hevc":
            case "h265":
                return MimeTypes.VIDEO_H265;
            case "mpeg4":
                return MimeTypes.VIDEO_MP4V;
            case "mpeg2video":
                return MimeTypes.VIDEO_MPEG2;
            case "vp9":
                return MimeTypes.VIDEO_VP9;
            case "av1":
                return MimeTypes.VIDEO_AV1;
            case "wmv3":
                return MimeTypes.VIDEO_VC1;
            default:
                return isVideo ? MimeTypes.VIDEO_UNKNOWN : MimeTypes.AUDIO_UNKNOWN;
        }
    }

    private boolean selectTrack(int global, boolean audio) {
        if (global < 0) return false;
        if ((audio ? selectedAudioTrack : selectedVideoTrack) == global) return false;
        try {
            ijk.selectTrack(global);
        } catch (Throwable ignored) {
            return false;
        }
        if (audio) selectedAudioTrack = global;
        else selectedVideoTrack = global;
        return true;
    }

    private boolean selectDefault(boolean audio) {
        return selectTrack(audio ? defaultAudioTrack : defaultVideoTrack, audio);
    }

    // 关轨：真 deselect 当前轨，只记禁用不 deselect 的话内核照常出画/出声
    private boolean deselectTrack(boolean audio) {
        int global = audio ? selectedAudioTrack : selectedVideoTrack;
        if (global < 0) return false;
        try {
            ijk.deselectTrack(global);
        } catch (Throwable ignored) {
            return false;
        }
        if (audio) selectedAudioTrack = -1;
        else selectedVideoTrack = -1;
        return true;
    }

    @NonNull
    @Override
    public Tracks getCurrentTracks() {
        return currentTracks;
    }

    @NonNull
    @Override
    public TrackSelectionParameters getTrackSelectionParameters() {
        return trackSelectionParameters;
    }

    @Override
    public void setTrackSelectionParameters(@NonNull TrackSelectionParameters parameters) {
        trackSelectionParameters = parameters;
        if (released || !prepared) return;
        boolean changed = false;
        boolean audioOverridden = false;
        boolean videoOverridden = false;
        boolean audioDisabled = parameters.disabledTrackTypes.contains(C.TRACK_TYPE_AUDIO);
        boolean videoDisabled = parameters.disabledTrackTypes.contains(C.TRACK_TYPE_VIDEO);
        for (Map.Entry<TrackGroup, TrackSelectionOverride> entry : parameters.overrides.entrySet()) {
            TrackSelectionOverride override = entry.getValue();
            TrackGroup group = entry.getKey();
            if (override.trackIndices.isEmpty()) {
                // 空 Override=禁用该组：按组首轨判类型，整类型关轨（与 EXO 空 Override+禁用一致）
                if (group.length == 0) continue;
                Integer type = trackTypes.get(parseGlobal(group.getFormat(0)));
                if (type != null && type == C.TRACK_TYPE_AUDIO) audioDisabled = true;
                else if (type != null && type == C.TRACK_TYPE_VIDEO) videoDisabled = true;
                continue;
            }
            int within = override.trackIndices.get(0);
            if (within < 0 || within >= group.length) continue;
            int global = parseGlobal(group.getFormat(within));
            Integer type = trackTypes.get(global);
            if (type == null) continue;
            if (type == C.TRACK_TYPE_AUDIO) {
                audioOverridden = true;
                changed |= selectTrack(global, true);
            } else if (type == C.TRACK_TYPE_VIDEO) {
                videoOverridden = true;
                changed |= selectTrack(global, false);
            }
        }
        // 禁用且无已选 Override 时真 deselect；已选 Override 优先于禁用标记
        if (audioDisabled && !audioOverridden) changed |= deselectTrack(true);
        if (videoDisabled && !videoOverridden) changed |= deselectTrack(false);
        // 无 override 且未被显式禁用时回到内核默认轨，与 EXO 清 override 后回自动选择一致
        if (!audioOverridden && !audioDisabled) changed |= selectDefault(true);
        if (!videoOverridden && !videoDisabled) changed |= selectDefault(false);
        if (changed) rebuildTracks();
    }

    @NonNull
    @Override
    public MediaMetadata getMediaMetadata() {
        return mediaItem == null ? MediaMetadata.EMPTY : mediaItem.mediaMetadata;
    }

    @NonNull
    @Override
    public MediaMetadata getPlaylistMetadata() {
        return playlistMetadata;
    }

    @Override
    public void setPlaylistMetadata(@NonNull MediaMetadata mediaMetadata) {
        playlistMetadata = mediaMetadata;
    }

    @NonNull
    @Override
    public androidx.media3.common.text.CueGroup getCurrentCues() {
        return currentCueGroup;
    }

    @Override
    public int getAudioSessionId() {
        if (!prepared) return C.AUDIO_SESSION_ID_UNSET;
        try {
            return ijk.getAudioSessionId();
        } catch (Throwable e) {
            return C.AUDIO_SESSION_ID_UNSET;
        }
    }

    @NonNull
    @Override
    public DeviceInfo getDeviceInfo() {
        return DeviceInfo.UNKNOWN;
    }

    @Override
    public void setDeviceVolume(int volume, int flags) {
    }

    @Override
    public void setDeviceVolume(int volume) {
    }

    @Override
    public void increaseDeviceVolume(int flags) {
    }

    @Override
    public void increaseDeviceVolume() {
    }

    @Override
    public void decreaseDeviceVolume(int flags) {
    }

    @Override
    public void decreaseDeviceVolume() {
    }

    @Override
    public void setDeviceMuted(boolean muted, int flags) {
    }

    @Override
    public void setDeviceMuted(boolean muted) {
    }

    @Override
    public void mute() {
        setVolume(0f);
    }

    @Override
    public void unmute() {
        setVolume(1f);
    }

    @Override
    public boolean isDeviceMuted() {
        return false;
    }

    @Override
    public int getDeviceVolume() {
        return 0;
    }
}

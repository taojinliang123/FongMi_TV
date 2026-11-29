package com.fongmi.android.tv.player.ijk;

import androidx.annotation.Nullable;
import androidx.media3.common.Format;
import androidx.media3.common.PlaybackException;
import androidx.media3.common.Player;
import androidx.media3.common.TrackSelectionOverride;

import com.fongmi.android.tv.player.engine.PlayerEngine;
import com.fongmi.android.tv.player.media.MediaItemFactory;
import com.fongmi.android.tv.player.media.PlaySpec;

import tv.danmaku.ijk.media.player.IjkMediaPlayer;

/**
 * IJK 引擎（ijkplayer 0.8.8 / FFmpeg 拆封装+软解，硬解走 mediacodec）。
 * 兼容性兜底定位：EXO 拆不开的封装与编码优先在此尝试。
 * 已知取舍：无外挂字幕轨道、无选轨、无 DRM，界面上的字幕/轨道在 IJK 下为空。
 */
public final class IjkPlayerEngine implements PlayerEngine {

    private final IjkPlayerAdapter player;
    private PlaySpec spec;

    public IjkPlayerEngine(Player.Listener listener) {
        this.player = new IjkPlayerAdapter();
        this.player.addListener(listener);
    }

    @Override
    public Type getType() {
        return Type.IJK;
    }

    @Override
    public Player getPlayer() {
        return player;
    }

    @Override
    public int getAudioChannelCount() {
        return Format.NO_VALUE;
    }

    @Override
    public boolean setMediaItem(PlaySpec spec, long startPositionMs) {
        this.spec = spec;
        player.setHeaders(spec.getHeaders());
        player.setMediaItem(MediaItemFactory.from(spec), startPositionMs);
        applyOptions();
        return true;
    }

    private void applyOptions() {
        IjkMediaPlayer ijk = player.getIjk();
        ijk.setOption(IjkMediaPlayer.OPT_CATEGORY_PLAYER, "mediacodec", 1);
        ijk.setOption(IjkMediaPlayer.OPT_CATEGORY_PLAYER, "mediacodec-auto-rotate", 1);
        ijk.setOption(IjkMediaPlayer.OPT_CATEGORY_PLAYER, "mediacodec-handle-resolution-change", 1);
        ijk.setOption(IjkMediaPlayer.OPT_CATEGORY_PLAYER, "opensles", 0);
        ijk.setOption(IjkMediaPlayer.OPT_CATEGORY_PLAYER, "framedrop", 1);
        ijk.setOption(IjkMediaPlayer.OPT_CATEGORY_PLAYER, "start-on-prepared", 0);
        ijk.setOption(IjkMediaPlayer.OPT_CATEGORY_FORMAT, "http-detect-range-support", 0);
        ijk.setOption(IjkMediaPlayer.OPT_CATEGORY_CODEC, "skip_loop_filter", 48);
    }

    @Override
    public void stop() {
        player.stop();
    }

    @Override
    public void release() {
        player.release();
    }

    @Override
    public void setSecondarySubtitleSelection(@Nullable TrackSelectionOverride selection) {
    }

    @Override
    public void restoreSecondarySubtitleSelection(@Nullable TrackSelectionOverride selection) {
    }

    @Override
    public String getErrorMessage(PlaybackException e) {
        return "IJK：" + e.getErrorCodeName();
    }

    @Override
    public ErrorAction handleError(PlaybackException e) {
        return ErrorAction.FATAL;
    }
}

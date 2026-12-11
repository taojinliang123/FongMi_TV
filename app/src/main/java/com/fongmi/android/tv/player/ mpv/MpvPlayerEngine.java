package com.fongmi.android.tv.player.mpv;

import android.view.SurfaceHolder;
import android.view.SurfaceView;
import android.view.View;

import androidx.annotation.Nullable;
import androidx.media3.common.PlaybackException;
import androidx.media3.common.Player;
import androidx.media3.common.TrackSelectionOverride;
import androidx.media3.ui.PlayerView;

import com.fongmi.android.tv.player.engine.PlayerEngine;
import com.fongmi.android.tv.player.media.PlaySpec;

public class MpvPlayerEngine implements PlayerEngine {

    private final MpvPlayerAdapter adapter;
    private final Player.Listener listener;

    public MpvPlayerEngine(Player.Listener listener) {
        this.listener = listener;
        this.adapter = new MpvPlayerAdapter();
        this.adapter.addListener(listener);
    }

    @Override
    public Type getType() { return Type.MPV; }

    @Override
    public Player getPlayer() { return adapter; }

    @Override
    public int getAudioChannelCount() { return 2; }

    @Override
    public void release() {
        if (adapter != null) adapter.release();
    }

    @Override
    public boolean setMediaItem(PlaySpec spec, long startPositionMs) {
        adapter.playUrl(spec.getUrl(), startPositionMs, spec.getHeaders());
        return true;
    }

    @Override
    public void start(PlaySpec spec, long startPositionMs) {
        setMediaItem(spec, startPositionMs);
    }

    @Override
    public void stop() {
        adapter.stop();
    }

    @Override
    public String getErrorMessage(PlaybackException e) { return e != null ? e.getMessage() : "MPV Error"; }

    @Override
    public ErrorAction handleError(PlaybackException e) { return ErrorAction.FATAL; }

    @Override
    public void bindPlayerView(PlayerView playerView) {
        if (playerView == null) return;
        
        // 【核心修复 1】把咱们的适配器交给 PlayerView，这样进度条和 UI 就会重新出来！
        playerView.setPlayer(adapter);

        // 【核心修复 2】不要隐藏 PlayerView！使用它自带的视频渲染层。
        View surfaceView = playerView.getVideoSurfaceView();
        if (surfaceView instanceof SurfaceView) {
            SurfaceView sv = (SurfaceView) surfaceView;
            // 等待 Surface 准备好后，把 Surface 交给 MPV 渲染画面
            sv.getHolder().addCallback(new SurfaceHolder.Callback() {
                @Override
                public void surfaceCreated(SurfaceHolder holder) {
                    adapter.initMpv(playerView.getContext(), holder); 
                }

                @Override
                public void surfaceChanged(SurfaceHolder holder, int format, int width, int height) {}

                @Override
                public void surfaceDestroyed(SurfaceHolder holder) {}
            });
        }
    }

    @Override
    public void setSecondarySubtitleSelection(@Nullable TrackSelectionOverride selection) {}
    @Override
    public void restoreSecondarySubtitleSelection(@Nullable TrackSelectionOverride selection) {}
}

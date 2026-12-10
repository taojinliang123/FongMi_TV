package com.fongmi.android.tv.player.mpv;

import android.view.SurfaceHolder;
import android.view.SurfaceView;
import android.view.ViewGroup;
import android.widget.FrameLayout;

import androidx.annotation.Nullable;
import androidx.media3.common.PlaybackException;
import androidx.media3.common.Player;
import androidx.media3.common.TrackSelectionOverride;
import androidx.media3.ui.PlayerView;

import com.fongmi.android.tv.player.engine.PlayerEngine;
import com.fongmi.android.tv.player.media.PlaySpec;

public class MpvPlayerEngine implements PlayerEngine {

    private SurfaceView surfaceView;
    private final MpvPlayerAdapter adapter; // 【绝杀】在构造时就创建，绝不返回 null
    private final Player.Listener listener;

    public MpvPlayerEngine(Player.Listener listener) {
        this.listener = listener;
        this.adapter = new MpvPlayerAdapter();
        this.adapter.addListener(listener);
    }

    @Override
    public Type getType() { return Type.MPV; }

    @Override
    public Player getPlayer() {
        return adapter; // 永远返回
    }

    @Override
    public int getAudioChannelCount() { return 2; }

    @Override
    public void release() {
        if (adapter != null) adapter.release();
        surfaceView = null;
    }

    @Override
    public boolean setMediaItem(PlaySpec spec, long startPositionMs) {
        adapter.playUrl(spec.getUrl(), startPositionMs); // 直接交给 Adapter 处理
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
        ViewGroup parent = (ViewGroup) playerView.getParent();
        if (parent != null) {
            playerView.setVisibility(android.view.View.GONE);
            if (surfaceView == null) {
                surfaceView = new SurfaceView(playerView.getContext());
                surfaceView.setLayoutParams(new FrameLayout.LayoutParams(
                        ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));

                surfaceView.getHolder().addCallback(new SurfaceHolder.Callback() {
                    @Override
                    public void surfaceCreated(SurfaceHolder holder) {
                        // 把 Surface 和 Context 交给 Adapter 去初始化 MPV
                        adapter.initMpv(playerView.getContext(), holder); 
                    }

                    @Override
                    public void surfaceChanged(SurfaceHolder holder, int format, int width, int height) {}

                    @Override
                    public void surfaceDestroyed(SurfaceHolder holder) {}
                });
                parent.addView(surfaceView);
            }
            surfaceView.setVisibility(android.view.View.VISIBLE);
        }
    }

    @Override
    public void setSecondarySubtitleSelection(@Nullable TrackSelectionOverride selection) {}
    @Override
    public void restoreSecondarySubtitleSelection(@Nullable TrackSelectionOverride selection) {}
}

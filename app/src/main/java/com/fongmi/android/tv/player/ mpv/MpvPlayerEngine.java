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
import dev.jdtech.mpv.MPVLib;

public class MpvPlayerEngine implements PlayerEngine {

    private SurfaceView surfaceView;
    private MPVLib mpv;
    private MpvPlayerAdapter adapter; // 【核心】引入伪装者
    private final Player.Listener listener;

    public MpvPlayerEngine(Player.Listener listener) {
        this.listener = listener;
    }

    @Override
    public Type getType() { return Type.MPV; }

    @Override
    public Player getPlayer() {
        return adapter; // 【核心修复】不再返回 null，把伪装者交给 UI
    }

    @Override
    public int getAudioChannelCount() { return 2; }

    @Override
    public void release() {
        if (adapter != null) {
            adapter.release();
            adapter = null;
        }
        if (mpv != null) {
            mpv.destroy();
            mpv = null;
        }
        surfaceView = null;
    }

    @Override
    public boolean setMediaItem(PlaySpec spec, long startPositionMs) {
        if (mpv == null) return false;
        mpv.command(new String[]{"loadfile", spec.getUrl(), "replace"});
        if (startPositionMs > 0) {
            mpv.command(new String[]{"seek", String.valueOf(startPositionMs / 1000.0), "absolute"});
        }
        return true;
    }

    @Override
    public void start(PlaySpec spec, long startPositionMs) {
        setMediaItem(spec, startPositionMs);
        if (adapter != null) {
            adapter.setPrepared(true, 0); // 假装已准备
        }
    }

    @Override
    public void stop() {
        if (mpv != null) mpv.command(new String[]{"stop"});
        if (adapter != null) adapter.stop();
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
                        mpv = MPVLib.create(playerView.getContext());
                        if (mpv != null) {
                            adapter = new MpvPlayerAdapter(mpv); // 实例化适配器
                            if (listener != null) adapter.addListener(listener);
                            // 把 Surface 直接交给 MPV
                            mpv.setPropertyString("wid", String.valueOf(holder.getSurface().hashCode()));
                        }
                    }

                    @Override
                    public void surfaceChanged(SurfaceHolder holder, int format, int width, int height) {}

                    @Override
                    public void surfaceDestroyed(SurfaceHolder holder) {
                        if (mpv != null) {
                            mpv.destroy();
                            mpv = null;
                        }
                        adapter = null;
                    }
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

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

import com.fongmi.android.tv.bean.Sub;
import com.fongmi.android.tv.player.engine.PlayerEngine;
import com.fongmi.android.tv.player.media.PlaySpec;
// 依然使用这个包名
import dev.jdtech.mpv.MPVLib;

public class MpvPlayerEngine implements PlayerEngine {

    private SurfaceView surfaceView;
    // 【核心修复】声明一个实例变量，而不是直接用静态类
    private MPVLib mpv; 
    private final Player.Listener listener;

    public MpvPlayerEngine(Player.Listener listener) {
        this.listener = listener;
    }

    @Override
    public Type getType() { return Type.MPV; }

    @Override
    public Player getPlayer() { return null; }

    @Override
    public int getAudioChannelCount() { return 2; }

    @Override
    public void release() {
        // 【修复】通过实例调用 destroy
        if (mpv != null) {
            mpv.destroy();
            mpv = null;
        }
        surfaceView = null;
    }

    @Override
    public boolean setMediaItem(PlaySpec spec, long startPositionMs) {
        if (mpv == null) return false;
        // 【修复】通过实例调用 command
        mpv.command(new String[]{"loadfile", spec.getUrl(), "replace"});
        if (startPositionMs > 0) {
            mpv.command(new String[]{"seek", String.valueOf(startPositionMs / 1000.0), "absolute"});
        }
        return true;
    }

    @Override
    public void stop() {
        // 【修复】通过实例调用 command
        if (mpv != null) mpv.command(new String[]{"stop"});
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
                        // 【核心修复】create 返回一个实例，赋值给 mpv
                        mpv = MPVLib.create(playerView.getContext());
                        
                        // 然后全部通过实例来调用
                        if (mpv != null) {
                            mpv.setOptionString("vo", "gpu");
                            mpv.setOptionString("hwdec", "auto");
                            mpv.setPropertyString("wid", String.valueOf(holder.getSurface().hashCode()));
                            mpv.init();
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

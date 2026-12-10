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
import dev.jdtech.mpv.MPVLib;

public class MpvPlayerEngine implements PlayerEngine {

    private SurfaceView surfaceView;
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
        if (surfaceView != null) {
            MPVLib.destroy();
            surfaceView = null;
        }
    }

    @Override
    public boolean setMediaItem(PlaySpec spec, long startPositionMs) {
        if (surfaceView == null) return false;
        MPVLib.command(new String[]{"loadfile", spec.getUrl(), "replace"});
        if (startPositionMs > 0) {
            MPVLib.command(new String[]{"seek", String.valueOf(startPositionMs / 1000.0), "absolute"});
        }
        return true;
    }

    @Override
    public void stop() {
        if (surfaceView != null) MPVLib.command(new String[]{"stop"});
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
                        MPVLib.create(playerView.getContext());
                        MPVLib.setOptionString("vo", "gpu");
                        MPVLib.setOptionString("hwdec", "auto");
                        // 将 Surface 交给 MPV 渲染
                        MPVLib.setPropertyString("wid", String.valueOf(holder.getSurface().hashCode()));
                        MPVLib.init();
                    }

                    @Override
                    public void surfaceChanged(SurfaceHolder holder, int format, int width, int height) {}

                    @Override
                    public void surfaceDestroyed(SurfaceHolder holder) {
                        MPVLib.destroy();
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

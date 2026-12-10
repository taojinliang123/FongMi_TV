package com.fongmi.android.tv.player.mpv;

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
import com.github.jarnedemeulemeester.libmpv.MPVLib;
import com.github.jarnedemeulemeester.libmpv.MPVView;

public class MpvPlayerEngine implements PlayerEngine {

    private MPVView mpvView;
    private final Player.Listener listener; // 接收它，虽然MPV不用，但防止工厂报错

    public MpvPlayerEngine(Player.Listener listener) {
        this.listener = listener;
    }

    @Override
    public Type getType() {
        return Type.MPV;
    }

    @Override
    public Player getPlayer() {
        return null; // MPV 不是 Media3 的 Player
    }

    @Override
    public int getAudioChannelCount() {
        return 2;
    }

    @Override
    public void release() {
        if (mpvView != null) {
            MPVLib.destroy();
            mpvView = null;
        }
    }

    @Override
    public boolean setMediaItem(PlaySpec spec, long startPositionMs) {
        if (mpvView == null) return false;
        MPVLib.command(new String[]{"loadfile", spec.getUrl(), "replace"});
        if (startPositionMs > 0) {
            MPVLib.command(new String[]{"seek", String.valueOf(startPositionMs / 1000.0), "absolute"});
        }
        return true;
    }

    @Override
    public void stop() {
        if (mpvView != null) {
            MPVLib.command(new String[]{"stop"});
        }
    }

    @Override
    public String getErrorMessage(PlaybackException e) {
        return e != null ? e.getMessage() : "MPV Error";
    }

    @Override
    public ErrorAction handleError(PlaybackException e) {
        return ErrorAction.FATAL;
    }

    @Override
    public void bindPlayerView(PlayerView playerView) {
        if (playerView == null) return;
        
        ViewGroup parent = (ViewGroup) playerView.getParent();
        if (parent != null) {
            playerView.setVisibility(android.view.View.GONE); // 隐藏原界面
            
            if (mpvView == null) {
                mpvView = new MPVView(playerView.getContext());
                mpvView.setLayoutParams(new FrameLayout.LayoutParams(
                        ViewGroup.LayoutParams.MATCH_PARENT,
                        ViewGroup.LayoutParams.MATCH_PARENT));
                
                // 初始化 MPV 引擎
                MPVLib.create(playerView.getContext());
                MPVLib.setOptionString("vo", "gpu");
                MPVLib.setOptionString("hwdec", "auto");
                MPVLib.init();
                
                parent.addView(mpvView);
            }
            mpvView.setVisibility(android.view.View.VISIBLE);
        }
    }

    @Override
    public void setSecondarySubtitleSelection(@Nullable TrackSelectionOverride selection) {}

    @Override
    public void restoreSecondarySubtitleSelection(@Nullable TrackSelectionOverride selection) {}
}

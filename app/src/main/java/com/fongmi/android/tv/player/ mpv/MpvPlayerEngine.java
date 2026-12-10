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

    @Override
    public Type getType() {
        return Type.MPV;
    }

    // FongMi 强绑定了 Media3，这里我们只能返回 null 或者抛异常
    // 因为 MPV 根本不是 Media3 Player
    @Override
    public Player getPlayer() {
        return null; 
    }

    @Override
    public int getAudioChannelCount() {
        return 2; // 假装是双声道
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
        // 使用 MPV 的命令加载视频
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

    // ==========================================
    // 核心魔法：李代桃僵
    // ==========================================
    @Override
    public void bindPlayerView(PlayerView playerView) {
        if (playerView == null) return;
        
        // 1. 找到 PlayerView 的父容器
        ViewGroup parent = (ViewGroup) playerView.getParent();
        if (parent != null) {
            // 2. 把原本的 Media3 播放画面隐藏掉
            playerView.setVisibility(android.view.View.GONE);
            
            // 3. 创建我们的 MPVView 并添加到父容器里
            if (mpvView == null) {
                mpvView = new MPVView(playerView.getContext());
                mpvView.setLayoutParams(new FrameLayout.LayoutParams(
                        ViewGroup.LayoutParams.MATCH_PARENT,
                        ViewGroup.LayoutParams.MATCH_PARENT));
                
                // 初始化 MPV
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
    public void setSecondarySubtitleSelection(@Nullable TrackSelectionOverride selection) {
    }

    @Override
    public void restoreSecondarySubtitleSelection(@Nullable TrackSelectionOverride selection) {
    }
}

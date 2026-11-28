package com.fongmi.android.tv.player.exo;

import androidx.annotation.Nullable;
import androidx.media3.common.C;
import androidx.media3.common.Player;
import androidx.media3.common.TrackSelectionOverride;
import androidx.media3.common.Tracks;
import androidx.media3.ui.PlayerView;
import androidx.media3.ui.SubtitleView;

import com.fongmi.android.tv.player.subtitle.SubtitleSelectionSnapshot;
import com.fongmi.android.tv.setting.SubtitleSetting;

import java.util.List;

/**
 * 官方字幕路径（替代原 libass 管线）：样式经 PlayerView 的官方 SubtitleView 应用
 * （SubtitleSetting.applyStyle），主字幕选择状态由 Player 的当前 Tracks 推导。
 * 双字幕（副字幕轨）依赖定制渲染管线，已摘除：副字幕选择方法保留为空操作。
 */
final class ExoSubtitleController {

    private final Player player;
    @Nullable private PlayerView playerView;

    ExoSubtitleController(Player player) {
        this.player = player;
    }

    void release() {
        playerView = null;
    }

    void bindPlayerView(PlayerView playerView) {
        this.playerView = playerView;
        applySubtitleStyle();
    }

    void applySubtitleStyle() {
        PlayerView view = playerView;
        if (view == null) return;
        SubtitleView subtitleView = view.getSubtitleView();
        if (subtitleView != null) SubtitleSetting.applyStyle(subtitleView);
    }

    SubtitleSelectionSnapshot getSubtitleSelectionState() {
        Tracks tracks = player.getCurrentTracks();
        for (Tracks.Group group : tracks.getGroups()) {
            if (group.getType() != C.TRACK_TYPE_TEXT) continue;
            for (int i = 0; i < group.length; i++) {
                if (group.isTrackSelected(i)) return new SubtitleSelectionSnapshot(new TrackSelectionOverride(group.getMediaTrackGroup(), i), null, null, List.of(), false);
            }
        }
        return SubtitleSelectionSnapshot.EMPTY;
    }

    void setSecondarySubtitleSelection(@Nullable TrackSelectionOverride selection) {
        // 双字幕已摘除：无操作
    }

    void restoreSecondarySubtitleSelection(@Nullable TrackSelectionOverride selection) {
        // 双字幕已摘除：无操作
    }

    void prepareForNewMedia() {
    }
}

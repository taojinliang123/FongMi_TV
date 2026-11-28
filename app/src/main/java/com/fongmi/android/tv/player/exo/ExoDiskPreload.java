package com.fongmi.android.tv.player.exo;

import androidx.media3.common.MediaItem;
import androidx.media3.exoplayer.ExoPlayer;

/**
 * 播放中磁盘预加载（官方 Media3 无对应的磁盘预加载管理器）。
 * 保留原公开 API 形状，全部为空操作；下一集预加载仍由 ExoPlayerSession 的
 * 官方 DefaultPreloadManager 承担，此处仅是不再把当前条目额外写入磁盘缓存。
 */
public class ExoDiskPreload {

    public ExoDiskPreload() {
    }

    public void start(ExoPlayer player, MediaItem mediaItem) {
    }

    public void stop() {
    }

    public void release() {
    }
}

package com.fongmi.android.tv.player.exo;

import android.content.Context;
import android.hardware.display.DisplayManager;
import android.util.Pair;
import android.view.Display;

import androidx.annotation.Nullable;
import androidx.media3.common.C;
import androidx.media3.common.ColorInfo;
import androidx.media3.common.Format;
import androidx.media3.common.TrackGroup;
import androidx.media3.common.util.UnstableApi;
import androidx.media3.exoplayer.ExoPlaybackException;
import androidx.media3.exoplayer.RendererCapabilities;
import androidx.media3.exoplayer.trackselection.DefaultTrackSelector;
import androidx.media3.exoplayer.trackselection.ExoTrackSelection;
import androidx.media3.exoplayer.trackselection.MappingTrackSelector;

import com.fongmi.android.tv.App;
import com.fongmi.android.tv.setting.VideoSetting;

/**
 * 官方 DefaultTrackSelector + HDR/SDR 变体偏好修正：
 * Media3 1.12 起 HLS 解析 VIDEO-RANGE 进 Format.colorInfo，官方选择逻辑无条件偏好 HDR 变体
 * （只看解码器支持、不看显示设备）。显示设备不支持对应 HDR 类型、或用户开了 HDR 转 SDR 时，
 * 同组存在 SDR 变体就改选最佳 SDR 变体（原生 SDR 优于 HDR 转换，也避免 SDR 屏选到 HDR 发暗/偏色）。
 * 手动选轨走 Override，不经 selectVideoTrack，不受影响；无 SDR 变体时保持官方选择。
 */
@UnstableApi
final class ExoTrackSelector extends DefaultTrackSelector {

    ExoTrackSelector(Context context) {
        super(context);
    }

    /** HDR 转 SDR 开关变化后重跑选择（调用方已确认当前组 HDR/SDR 混合，避免无谓重选）。 */
    void refreshVideoSelection() {
        invalidate(getParameters());
    }

    @Nullable
    @Override
    protected Pair<ExoTrackSelection.Definition, Integer> selectVideoTrack(MappingTrackSelector.MappedTrackInfo mappedTrackInfo, @RendererCapabilities.Capabilities int[][][] rendererFormatSupports, @RendererCapabilities.AdaptiveSupport int[] mixedMimeTypeSupports, Parameters params, @Nullable String selectedAudioLanguage) throws ExoPlaybackException {
        Pair<ExoTrackSelection.Definition, Integer> selected = super.selectVideoTrack(mappedTrackInfo, rendererFormatSupports, mixedMimeTypeSupports, params, selectedAudioLanguage);
        if (selected == null) return null;
        TrackGroup group = selected.first.group;
        Format hdrFormat = null;
        for (int index : selected.first.tracks) {
            Format format = group.getFormat(index);
            if (ColorInfo.isTransferHdr(format.colorInfo)) {
                hdrFormat = format;
                break;
            }
        }
        if (hdrFormat == null || !preferSdr(hdrFormat)) return selected;
        int sdrIndex = findBestSdrIndex(mappedTrackInfo, rendererFormatSupports, selected.second, group, params);
        if (sdrIndex == C.INDEX_UNSET) return selected;
        return Pair.create(new ExoTrackSelection.Definition(group, sdrIndex), selected.second);
    }

    private static boolean preferSdr(Format hdrFormat) {
        if (VideoSetting.isHdrToSdrEnabled()) return true;
        return !displaySupportsHdr(hdrFormat);
    }

    private static boolean displaySupportsHdr(Format format) {
        DisplayManager manager = (DisplayManager) App.get().getSystemService(Context.DISPLAY_SERVICE);
        Display display = manager == null ? null : manager.getDisplay(Display.DEFAULT_DISPLAY);
        Display.HdrCapabilities capabilities = display == null ? null : display.getHdrCapabilities();
        if (capabilities == null) return false;
        int transfer = format.colorInfo == null ? Format.NO_VALUE : format.colorInfo.colorTransfer;
        for (int type : capabilities.getSupportedHdrTypes()) {
            if (transfer == C.COLOR_TRANSFER_HLG && type == Display.HdrCapabilities.HDR_TYPE_HLG) return true;
            if (transfer == C.COLOR_TRANSFER_ST2084 && (type == Display.HdrCapabilities.HDR_TYPE_HDR10
                    || type == Display.HdrCapabilities.HDR_TYPE_HDR10_PLUS
                    || type == Display.HdrCapabilities.HDR_TYPE_DOLBY_VISION)) return true;
        }
        return false;
    }

    private static int findBestSdrIndex(MappingTrackSelector.MappedTrackInfo mappedTrackInfo, @RendererCapabilities.Capabilities int[][][] rendererFormatSupports, int rendererIndex, TrackGroup group, Parameters params) {
        int groupIndex = mappedTrackInfo.getTrackGroups(rendererIndex).indexOf(group);
        if (groupIndex == C.INDEX_UNSET) return C.INDEX_UNSET;
        int bestIndex = C.INDEX_UNSET;
        long bestPixels = -1;
        int bestBitrate = -1;
        for (int i = 0; i < group.length; i++) {
            Format format = group.getFormat(i);
            if (ColorInfo.isTransferHdr(format.colorInfo)) continue;
            @SuppressWarnings("deprecation") boolean supported = isSupported(rendererFormatSupports[rendererIndex][groupIndex][i], false);
            if (!supported) continue;
            if (format.width > params.maxVideoWidth || format.height > params.maxVideoHeight || format.bitrate > params.maxVideoBitrate) continue;
            long pixels = (long) Math.max(0, format.width) * Math.max(0, format.height);
            if (pixels > bestPixels || (pixels == bestPixels && format.bitrate > bestBitrate)) {
                bestIndex = i;
                bestPixels = pixels;
                bestBitrate = format.bitrate;
            }
        }
        return bestIndex;
    }
}

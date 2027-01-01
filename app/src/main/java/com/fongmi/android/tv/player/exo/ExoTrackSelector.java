package com.fongmi.android.tv.player.exo;

import android.content.Context;
import android.hardware.display.DisplayManager;
import android.util.Pair;
import android.view.Display;

import androidx.annotation.Nullable;
import androidx.media3.common.C;
import androidx.media3.common.Format;
import androidx.media3.common.MimeTypes;
import androidx.media3.common.TrackGroup;
import androidx.media3.common.util.UnstableApi;
import androidx.media3.exoplayer.ExoPlaybackException;
import androidx.media3.exoplayer.mediacodec.MediaCodecInfo;
import androidx.media3.exoplayer.mediacodec.MediaCodecUtil;
import androidx.media3.exoplayer.RendererCapabilities;
import androidx.media3.exoplayer.source.TrackGroupArray;
import androidx.media3.exoplayer.trackselection.DefaultTrackSelector;
import androidx.media3.exoplayer.trackselection.ExoTrackSelection;
import androidx.media3.exoplayer.trackselection.MappingTrackSelector;

import com.fongmi.android.tv.App;
import com.fongmi.android.tv.setting.VideoSetting;
import com.fongmi.android.tv.utils.Util;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

/**
 * 官方 DefaultTrackSelector + HDR/SDR 变体偏好修正：
 * Media3 1.12 起 HLS 解析 VIDEO-RANGE 进 Format.colorInfo，官方选择逻辑无条件偏好 HDR 变体
 * （只看解码器支持、不看显示设备）。显示设备明确不支持对应 HDR 类型、或用户开了 HDR 转 SDR 时，
 * 存在 SDR 变体就改选最佳 SDR 变体（原生 SDR 优于 HDR 转换，也避免 SDR 屏选到 HDR 发暗/偏色）；
 * SDR 变体可在同组（HLS）或不同组（DASH 不同 AdaptationSet），两处都找。
 * 手动选轨（Override，含未选组）不替换；无 SDR 变体、或电视版显示 HDR 能力未知时保持官方选择。
 * 转换实际跑不了（隧道/DRM 加密样本/无平台解码器落 FFmpeg 扩展渲染器）时不设分辨率守卫，
 * 原生 SDR 变体是兑现开关意图的次选。
 */
@UnstableApi
final class ExoTrackSelector extends DefaultTrackSelector {

    // 非主视频角色位：跨组找 SDR 时角色须与已选轨一致，备用机位/手语/解说轨不冒充主视频
    private static final int NON_MAIN_ROLE_FLAGS = C.ROLE_FLAG_ALTERNATE | C.ROLE_FLAG_SUPPLEMENTARY
            | C.ROLE_FLAG_COMMENTARY | C.ROLE_FLAG_SIGN | C.ROLE_FLAG_DESCRIBES_VIDEO | C.ROLE_FLAG_AUXILIARY;
    // 格式是否有平台解码器支持（设备属性，缓存）：预测转换是否会落 FFmpeg 扩展渲染器而跑不了
    private static final Map<String, Boolean> PLATFORM_SUPPORT_CACHE = new HashMap<>();

    ExoTrackSelector(Context context) {
        super(context);
    }

    /** HDR 转 SDR 开关变化后重跑选择（调用方已确认存在可换的 SDR 变体，避免无谓重选）。 */
    void refreshVideoSelection() {
        invalidate(getParameters());
    }

    @Nullable
    @Override
    protected Pair<ExoTrackSelection.Definition, Integer> selectVideoTrack(MappingTrackSelector.MappedTrackInfo mappedTrackInfo, @RendererCapabilities.Capabilities int[][][] rendererFormatSupports, @RendererCapabilities.AdaptiveSupport int[] mixedMimeTypeSupports, Parameters params, @Nullable String selectedAudioLanguage) throws ExoPlaybackException {
        Pair<ExoTrackSelection.Definition, Integer> selected = super.selectVideoTrack(mappedTrackInfo, rendererFormatSupports, mixedMimeTypeSupports, params, selectedAudioLanguage);
        if (selected == null) return null;
        // 手动选轨走 Override（含未选组的手动指定）：官方选择已计入用户指定，不替换成 SDR
        TrackGroupArray rendererGroups = mappedTrackInfo.getTrackGroups(selected.second);
        for (int i = 0; i < rendererGroups.length; i++) {
            if (params.overrides.containsKey(rendererGroups.get(i))) return selected;
        }
        Format hdrFormat = null;
        for (int index : selected.first.tracks) {
            Format format = selected.first.group.getFormat(index);
            if (HdrFormats.isHdr(format)) {
                hdrFormat = format;
                break;
            }
        }
        if (hdrFormat == null) return selected;
        boolean conversion = VideoSetting.isHdrToSdrEnabled();
        if (!conversion && !Boolean.FALSE.equals(displaySupportsHdr(hdrFormat))) return selected;
        Pair<TrackGroup, int[]> sdr = findBestSdr(mappedTrackInfo, rendererFormatSupports, selected.second, params, hdrFormat);
        if (sdr == null) return selected;
        // 开转换且转换真能跑时原生 SDR 只在分辨率落差不大时才优于 HDR 转换：4K HDR 只剩
        // 720p SDR 时保留 HDR 走转换，不为原生 SDR 丢分辨率。转换跑不了（隧道/DRM/FFmpeg）
        // 或显示不支持 HDR 且未开转换时无转换可走，低清 SDR 也比 HDR 直出到 SDR 屏发暗好，
        // 不设此守卫
        if (conversion && conversionAvailable(hdrFormat, params) && pixels(hdrFormat) > 0
                && pixels(sdr.first.getFormat(sdr.second[0])) * 2 < pixels(hdrFormat)) return selected;
        return Pair.create(new ExoTrackSelection.Definition(sdr.first, sdr.second), selected.second);
    }

    /**
     * 显示设备是否支持该 HDR 类型：任一显示屏（默认屏/外接屏）上报对应类型即支持。
     * 能力为空时分设备：电视版返回 null（未知，不少安卓电视/盒子支持 HDR 却上报为空，
     * 未知时保持官方 HDR 偏好，不把 HDR 电视误判成 SDR 屏）；手机版空上报即明确 SDR 屏，
     * 返回 false，正确上报的 SDR 手机也能选到 SDR 变体。PQ 只认 HDR10/HDR10+，
     * 只支持杜比视界的屏不算支持 HDR10；杜比视界格式只认杜比视界类型。
     */
    @Nullable
    static Boolean displaySupportsHdr(Format format) {
        DisplayManager manager = (DisplayManager) App.get().getSystemService(Context.DISPLAY_SERVICE);
        if (manager == null) return null;
        boolean reported = false;
        for (Display display : manager.getDisplays()) {
            Display.HdrCapabilities capabilities = display.getHdrCapabilities();
            if (capabilities == null) continue;
            for (int type : capabilities.getSupportedHdrTypes()) {
                reported = true;
                if (HdrFormats.isDolbyVision(format) && type == Display.HdrCapabilities.HDR_TYPE_DOLBY_VISION) return true;
                if (HdrFormats.isHlg(format) && type == Display.HdrCapabilities.HDR_TYPE_HLG) return true;
                if (HdrFormats.isPq(format) && !HdrFormats.isDolbyVision(format)
                        && (type == Display.HdrCapabilities.HDR_TYPE_HDR10
                        || type == Display.HdrCapabilities.HDR_TYPE_HDR10_PLUS)) return true;
            }
        }
        if (reported) return false;
        return Util.isLeanback() ? null : false;
    }

    /**
     * HDR 转 SDR 转换对该格式是否真能跑：隧道直通绕过 GL、DRM 加密样本、无平台解码器
     * 落 FFmpeg 扩展渲染器时官方视频效果都不生效。杜比视界不预判（可能走 HEVC 基础层），
     * 查询失败不误判跑不了。引擎重选守卫以效果层实际判定为准，此处供初始选择预测。
     */
    private static boolean conversionAvailable(Format format, Parameters params) {
        if (params.tunnelingEnabled) return false;
        if (format.cryptoType != C.CRYPTO_TYPE_NONE) return false;
        String mime = format.sampleMimeType;
        if (mime == null || !MimeTypes.isVideo(mime) || "video/dolby-vision".equals(mime)) return true;
        String key = mime + '|' + format.codecs + '|' + format.width + 'x' + format.height
                + '|' + format.frameRate + '|' + format.cryptoType;
        Boolean cached = PLATFORM_SUPPORT_CACHE.get(key);
        if (cached != null) return cached;
        boolean supported;
        try {
            List<MediaCodecInfo> infos = new ArrayList<>(MediaCodecUtil.getDecoderInfos(mime, false, false));
            if (format.drmInitData != null) infos.addAll(MediaCodecUtil.getDecoderInfos(mime, true, false));
            supported = false;
            for (MediaCodecInfo info : infos) {
                if (info.isFormatSupported(App.get(), format)) {
                    supported = true;
                    break;
                }
            }
        } catch (MediaCodecUtil.DecoderQueryException | RuntimeException e) {
            supported = true;
        }
        PLATFORM_SUPPORT_CACHE.put(key, supported);
        return supported;
    }

    /**
     * 在该渲染器的全部视频组里找最佳 SDR 变体（同组与跨组都覆盖），
     * 返回所在组与同组同 mime 的全部合格 SDR 轨下标（最佳在前，保留自适应切换）。
     * 筛选套官方约束：解码支持、最大/最小宽高/码率/帧率、viewport、trick-play 排除；
     * exceedVideoConstraintsIfNecessary 时无合格轨再放宽尺寸类约束重试一遍。
     */
    @Nullable
    private static Pair<TrackGroup, int[]> findBestSdr(MappingTrackSelector.MappedTrackInfo mappedTrackInfo, @RendererCapabilities.Capabilities int[][][] rendererFormatSupports, int rendererIndex, Parameters params, Format selectedFormat) {
        Pair<TrackGroup, int[]> best = findBestSdr(mappedTrackInfo, rendererFormatSupports, rendererIndex, params, selectedFormat, false);
        if (best == null && params.exceedVideoConstraintsIfNecessary) {
            best = findBestSdr(mappedTrackInfo, rendererFormatSupports, rendererIndex, params, selectedFormat, true);
        }
        return best;
    }

    @Nullable
    private static Pair<TrackGroup, int[]> findBestSdr(MappingTrackSelector.MappedTrackInfo mappedTrackInfo, @RendererCapabilities.Capabilities int[][][] rendererFormatSupports, int rendererIndex, Parameters params, Format selectedFormat, boolean exceedConstraints) {
        TrackGroupArray groups = mappedTrackInfo.getTrackGroups(rendererIndex);
        TrackGroup bestGroup = null;
        Format bestFormat = null;
        for (int groupIndex = 0; groupIndex < groups.length; groupIndex++) {
            TrackGroup group = groups.get(groupIndex);
            for (int i = 0; i < group.length; i++) {
                Format format = group.getFormat(i);
                if (!isEligibleSdr(format, rendererFormatSupports[rendererIndex][groupIndex][i], params, selectedFormat, exceedConstraints)) continue;
                if (bestFormat == null || compareSdr(format, bestFormat, params) < 0) {
                    bestGroup = group;
                    bestFormat = format;
                }
            }
        }
        if (bestGroup == null) return null;
        // 同组同 mime 的合格 SDR 轨全部纳入自适应集，最佳排首位
        int groupIndex = groups.indexOf(bestGroup);
        List<Integer> indices = new ArrayList<>();
        for (int i = 0; i < bestGroup.length; i++) {
            Format format = bestGroup.getFormat(i);
            if (!java.util.Objects.equals(format.sampleMimeType, bestFormat.sampleMimeType)) continue;
            if (isEligibleSdr(format, rendererFormatSupports[rendererIndex][groupIndex][i], params, selectedFormat, exceedConstraints)) indices.add(i);
        }
        TrackGroup sortedGroup = bestGroup;
        indices.sort((a, b) -> compareSdr(sortedGroup.getFormat(a), sortedGroup.getFormat(b), params));
        int[] tracks = new int[indices.size()];
        for (int i = 0; i < tracks.length; i++) tracks[i] = indices.get(i);
        return Pair.create(bestGroup, tracks);
    }

    private static boolean isEligibleSdr(Format format, @RendererCapabilities.Capabilities int capabilities, Parameters params, Format selectedFormat, boolean exceedConstraints) {
        if (!isSdrCandidate(format, selectedFormat)) return false;
        @SuppressWarnings("deprecation") boolean supported = isSupported(capabilities, params.exceedRendererCapabilitiesIfNecessary);
        if (!supported) return false;
        return fitsSdrConstraints(format, params, exceedConstraints);
    }

    /** SDR 候选基本资格（不含解码支持）：非 HDR、非 trick-play、角色与已选轨一致。引擎重选守卫共用。 */
    static boolean isSdrCandidate(Format format, Format selectedFormat) {
        if (format.sampleMimeType != null && !MimeTypes.isVideo(format.sampleMimeType)) return false;
        if (HdrFormats.isHdr(format)) return false;
        if ((format.roleFlags & C.ROLE_FLAG_TRICK_PLAY) != 0) return false;
        return (format.roleFlags & NON_MAIN_ROLE_FLAGS) == (selectedFormat.roleFlags & NON_MAIN_ROLE_FLAGS);
    }

    /** SDR 候选约束资格（尺寸/码率/帧率/viewport）：引擎重选守卫共用，避免结果不变也重选。 */
    static boolean fitsSdrConstraints(Format format, Parameters params, boolean exceedConstraints) {
        // 与官方一致：forceHighestSupportedBitrate 时尺寸/码率/viewport 约束不参与资格判定
        if (exceedConstraints || params.forceHighestSupportedBitrate) return true;
        if (format.width != Format.NO_VALUE && (format.width > params.maxVideoWidth || format.width < params.minVideoWidth)) return false;
        if (format.height != Format.NO_VALUE && (format.height > params.maxVideoHeight || format.height < params.minVideoHeight)) return false;
        if (format.bitrate != Format.NO_VALUE && (format.bitrate > params.maxVideoBitrate || format.bitrate < params.minVideoBitrate)) return false;
        if (format.frameRate != Format.NO_VALUE && (format.frameRate > params.maxVideoFrameRate || format.frameRate < params.minVideoFrameRate)) return false;
        return fitsViewport(format, params);
    }

    private static boolean fitsViewport(Format format, Parameters params) {
        if (params.viewportWidth == Format.NO_VALUE || params.viewportHeight == Format.NO_VALUE) return true;
        if (format.width == Format.NO_VALUE || format.height == Format.NO_VALUE) return true;
        if (format.width <= params.viewportWidth && format.height <= params.viewportHeight) return true;
        return params.viewportOrientationMayChange
                && format.width <= params.viewportHeight && format.height <= params.viewportWidth;
    }

    /** SDR 变体排序：偏好 mime/角色在前，其次像素、帧率、码率从高到低。负数表示 a 更优。 */
    private static int compareSdr(Format a, Format b, Parameters params) {
        int mime = Integer.compare(mimeRank(a, params), mimeRank(b, params));
        if (mime != 0) return mime;
        int role = Boolean.compare(!hasPreferredRole(a, params), !hasPreferredRole(b, params));
        if (role != 0) return role;
        int pixel = Long.compare(pixels(b), pixels(a));
        if (pixel != 0) return pixel;
        int frameRate = Float.compare(frameRate(b), frameRate(a));
        if (frameRate != 0) return frameRate;
        return Integer.compare(Math.max(0, b.bitrate), Math.max(0, a.bitrate));
    }

    private static int mimeRank(Format format, Parameters params) {
        // HLS 梯子没写 CODECS 时变体 mime 可为空：偏好表是 ImmutableList，查 null 抛 NPE，空 mime 排最后
        if (format.sampleMimeType == null) return params.preferredVideoMimeTypes.size();
        int index = params.preferredVideoMimeTypes.indexOf(format.sampleMimeType);
        return index == C.INDEX_UNSET ? params.preferredVideoMimeTypes.size() : index;
    }

    private static boolean hasPreferredRole(Format format, Parameters params) {
        return params.preferredVideoRoleFlags != 0 && (format.roleFlags & params.preferredVideoRoleFlags) != 0;
    }

    private static long pixels(Format format) {
        return (long) Math.max(0, format.width) * Math.max(0, format.height);
    }

    private static float frameRate(Format format) {
        return format.frameRate == Format.NO_VALUE ? 0 : format.frameRate;
    }
}

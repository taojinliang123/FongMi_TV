package com.fongmi.android.tv.player.exo;

import androidx.annotation.Nullable;
import androidx.media3.common.C;
import androidx.media3.common.Format;
import androidx.media3.common.MediaItem;
import androidx.media3.common.Timeline;
import androidx.media3.common.Tracks;
import androidx.media3.common.audio.AudioProcessor;
import androidx.media3.exoplayer.ExoPlayer;
import androidx.media3.exoplayer.mediacodec.MediaCodecInfo;
import androidx.media3.exoplayer.mediacodec.MediaCodecUtil;

import com.fongmi.android.tv.App;
import com.fongmi.android.tv.R;
import com.fongmi.android.tv.player.effect.PlayerEffect;
import com.fongmi.android.tv.player.effect.audio.AudioEffectBands;
import com.fongmi.android.tv.player.effect.audio.ExoAudioEffectController;
import com.fongmi.android.tv.player.effect.video.ExoVideoEffectController;
import com.fongmi.android.tv.player.effect.video.VideoEffectProfile;
import com.fongmi.android.tv.player.DecodeMode;
import com.fongmi.android.tv.setting.OutputSetting;
import com.fongmi.android.tv.utils.ResUtil;
import com.fongmi.android.tv.setting.VideoSetting;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.concurrent.CopyOnWriteArraySet;

/**
 * Exo 效果门面（官方 API）。原定制版的 getVideoEffectsSupport/getAudioProcessingSupport 查询不存在于
 * 官方 Media3：视频效果改为默认可用（setVideoEffects 由官方管线处理），音频效果以系统 Equalizer
 * 应用结果为准（失败后标记 audioEffectFailed 并回报错误文案）。
 *
 * 解码器/DRM 会话/输入格式按媒体 period（periodUid）分桶计数：预热下一集、预载时段的事件
 * 只记入其所属 period，不串到当前条目判定；切到该条目时其桶自动成为当前判定依据。
 * periodUid 无法解析的事件归入当前桶（哨兵键），时间线确知后并入当前 period 桶。
 */
public final class ExoPlayerEffect implements PlayerEffect {

    private static final Object CURRENT_PERIOD = new Object();

    private final ExoAudioEffectController audioEffectController;
    private final ExoVideoEffectController videoEffectController;

    // 本会话实际构建的视频解码模式（引擎构造时注入）：FFmpeg 预判按它判定，
    // 不读实时设置——缓冲期切模式在重建完成前不改变正在跑的渲染器集
    private DecodeMode appliedVideoMode = DecodeMode.AUTO;
    // 当前条目属直播还是影视（引擎起播时注入）：HDR 转 SDR 分开关按此取对应值
    private boolean live;

    void setLive(boolean live) {
        this.live = live;
    }
    private boolean previewVideoEffect;
    private boolean previewAudioEffect;
    private boolean audioEffectFailed;
    private ExoPlayer player;
    // 每 period 的实际视频解码器/DRM 会话/输入格式状态（AnalyticsListener 回报）
    private final Map<Object, PeriodState> periodStates = new HashMap<>();
    // 解码器/DRM/输入格式变化通知（画质面板刷新灰度与勾选），多播；引擎释放时清除
    private final Set<Runnable> videoEffectListeners = new CopyOnWriteArraySet<>();
    // 格式是否有平台解码器支持（设备属性，缓存）：起播缓冲期解码器未初始化时预判是否落 FFmpeg 扩展渲染器。
    // 可能被不同线程（面板/播放）并发读写，用 ConcurrentHashMap 并设上限
    private final Map<String, Boolean> platformSupportCache = new java.util.concurrent.ConcurrentHashMap<>();

    private static final class PeriodState {
        // 当前活跃视频解码器名（最新初始化为准）：同条目先落 FFmpeg 后切硬解时，
        // 旧 FFmpeg 释放事件即使没记进同一桶，也不再靠计数残留压过正在跑的硬解
        @Nullable private String activeDecoderName;
        // 最近一次确知的解码器名：释放后重初始化间隙按它判定，不重新走格式预判误灰
        @Nullable private String lastDecoderName;
        private boolean decoderEverInitialized;
        private int drmSessionCount;
        @Nullable private Format videoInputFormat;

        private boolean isEmpty() {
            // decoderEverInitialized 须保留到条目切换/重置：释放间隙靠它阻止重新预判
            return !decoderEverInitialized && drmSessionCount <= 0 && videoInputFormat == null;
        }

        @Nullable
        private String knownDecoderName() {
            return activeDecoderName != null ? activeDecoderName : lastDecoderName;
        }
    }

    public ExoPlayerEffect() {
        this.audioEffectController = new ExoAudioEffectController();
        this.videoEffectController = new ExoVideoEffectController();
    }

    public AudioProcessor getAudioProcessor() {
        return audioEffectController.getProcessor();
    }

    public void setVideoEffectListener(@Nullable Runnable listener) {
        if (listener == null) videoEffectListeners.clear();
        else videoEffectListeners.add(listener);
    }

    public void removeVideoEffectListener(@Nullable Runnable listener) {
        if (listener != null) videoEffectListeners.remove(listener);
    }

    private void notifyVideoEffectChanged() {
        for (Runnable listener : videoEffectListeners) listener.run();
    }

    public void setAppliedVideoMode(DecodeMode mode) {
        appliedVideoMode = mode == null ? DecodeMode.AUTO : mode;
    }

    public void setPlayer(ExoPlayer player) {
        this.player = player;
        periodStates.clear();
        // 不要无条件 setVideoEffects(空)：会激活 GL 视频管线，引擎切换后建 EGL surface 失败；
        // 只在真有效果时由 applyVideoEffect 设置
    }

    public void release() {
        audioEffectController.release();
        player = null;
        periodStates.clear();
        previewVideoEffect = false;
        audioEffectFailed = false;
        videoEffectListeners.clear();
    }

    // ---- Analytics 事件入口（periodUid 由引擎按 EventTime 解析，null 表示无法解析、归当前桶） ----

    public void onVideoDecoderInitialized(@Nullable Object periodUid, String decoderName) {
        PeriodState state = stateFor(periodUid);
        state.activeDecoderName = decoderName;
        state.lastDecoderName = decoderName;
        state.decoderEverInitialized = true;
        if (isCurrentPeriod(periodUid)) {
            applyVideoEffect();
            notifyVideoEffectChanged();
        }
    }

    public void onVideoDecoderReleased(@Nullable Object periodUid, String decoderName) {
        PeriodState state = stateFor(periodUid);
        // 只清与活跃解码器匹配的释放：迟到的旧解码器释放不误清正在跑的新解码器
        if (decoderName != null && decoderName.equals(state.activeDecoderName)) state.activeDecoderName = null;
        pruneIfEmpty(periodUid, state);
        // 释放瞬间不立即重挂效果：新解码器/渲染面未就绪时 setVideoEffects 有 EGL 风险，
        // 等初始化/首帧/输入格式事件再 apply（签名缓存防重复）；此处只通知面板刷新灰度
        if (isCurrentPeriod(periodUid)) notifyVideoEffectChanged();
    }

    // 解码器输入格式晚到（容器没带 colorInfo、轨道变化后才确知）时补挂 HDR 转换；
    // 解码器复用不发初始化事件，复用确知的解码器名一并记为活跃解码器
    public void onVideoInputFormatChanged(@Nullable Object periodUid, @Nullable Format format, @Nullable String reusedDecoderName) {
        PeriodState state = stateFor(periodUid);
        state.videoInputFormat = format;
        if (reusedDecoderName != null) {
            state.activeDecoderName = reusedDecoderName;
            state.lastDecoderName = reusedDecoderName;
            state.decoderEverInitialized = true;
        }
        if (isCurrentPeriod(periodUid)) {
            applyVideoEffect();
            notifyVideoEffectChanged();
        }
    }

    // 实际 DRM 会话（软件级 Widevine 解码器名不带 .secure 时靠此识别）。Analytics 的
    // onDrmSessionAcquired 第二参是会话状态、不是轨道类型，无法区分音/视频轨：
    // 会话只记入所属 period 桶，是否算视频 DRM 在 isDrmContent 里结合已选视频轨证据判定，
    // 纯音频 DRM（视频轨确知清流）不误灰
    public void onDrmSessionAcquired(@Nullable Object periodUid) {
        stateFor(periodUid).drmSessionCount++;
        if (isCurrentPeriod(periodUid)) {
            applyVideoEffect();
            notifyVideoEffectChanged();
        }
    }

    public void onDrmSessionReleased(@Nullable Object periodUid) {
        PeriodState state = stateFor(periodUid);
        state.drmSessionCount = Math.max(0, state.drmSessionCount - 1);
        pruneIfEmpty(periodUid, state);
        // 同解码器释放：不立即重挂，等后续初始化/轨道/首帧事件；只通知面板刷新灰度
        if (isCurrentPeriod(periodUid)) notifyVideoEffectChanged();
    }

    // 切集/条目切换：清掉已不在时间线内的旧 period 桶（防 periodUid 复用串判定），
    // 新当前条目按其桶（预热期已记的解码器/DRM/输入格式）+ 已选轨重新判定
    public void onCurrentItemChanged() {
        pruneStalePeriods();
        applyVideoEffect();
        notifyVideoEffectChanged();
    }

    // 换视频轨：旧输入格式与旧解码器名在新格式/新解码器事件到之前不得参与判定
    // （已切硬件仍按旧 FFmpeg 名灰、或该灰不灰），先清当前桶再按已选轨预判
    public void onVideoTrackSwitching() {
        PeriodState state = currentState(false);
        if (state != null) clearDecoderState(state);
        applyVideoEffect();
        notifyVideoEffectChanged();
    }

    private static void clearDecoderState(PeriodState state) {
        state.videoInputFormat = null;
        state.activeDecoderName = null;
        state.lastDecoderName = null;
        state.decoderEverInitialized = false;
    }

    // 无视频轨（纯音频）/视频轨被禁用/已选轨编码已变时清旧解码器名与输入格式：
    // 纯音频面板不再显示旧解码器名，换轨后不再按旧解码器判定灰度
    public void onCurrentTracksChanged(boolean hasVideoGroup, boolean videoDisabled, @Nullable Format selectedVideoFormat) {
        PeriodState state = currentState(false);
        if (state != null) {
            boolean stale = !hasVideoGroup || videoDisabled
                    || (selectedVideoFormat != null && state.videoInputFormat != null
                    && !sameCodec(state.videoInputFormat, selectedVideoFormat));
            if (stale) clearDecoderState(state);
        }
        if (periodStates.size() > 4) pruneStalePeriods();
        applyVideoEffect();
    }

    // 新媒体/停止：旧条目的解码器/DRM/输入格式计数整体作废（periodUid 可能被新时间线复用）
    public void resetPeriodStates() {
        periodStates.clear();
    }

    private PeriodState stateFor(@Nullable Object periodUid) {
        Object key = periodUid == null ? CURRENT_PERIOD : periodUid;
        PeriodState state = periodStates.computeIfAbsent(key, ignored -> new PeriodState());
        // 长直播 period 桶只增不减：超限时清理已不在时间线内的旧桶，仍超限则
        // 丢弃非当前桶（其判定在切到该条目时按已选轨重新预判）
        if (periodStates.size() > 8) {
            pruneStalePeriods();
            Object current = currentPeriodUid();
            periodStates.keySet().removeIf(k -> periodStates.size() > 8 && k != CURRENT_PERIOD && !k.equals(current) && !k.equals(key));
        }
        return state;
    }

    @Nullable
    private PeriodState currentState(boolean create) {
        Object uid = currentPeriodUid();
        if (uid != null) {
            PeriodState state = periodStates.get(uid);
            if (state == null) {
                // 时间线确知前归入当前哨兵桶的事件并入当前 period 桶
                state = periodStates.remove(CURRENT_PERIOD);
                if (state != null) periodStates.put(uid, state);
            }
            if (state == null && create) state = stateFor(uid);
            return state;
        }
        return create ? stateFor(null) : periodStates.get(CURRENT_PERIOD);
    }

    private boolean isCurrentPeriod(@Nullable Object periodUid) {
        if (periodUid == null) return true;
        Object current = currentPeriodUid();
        return current == null || periodUid.equals(current);
    }

    @Nullable
    private Object currentPeriodUid() {
        if (player == null) return null;
        Timeline timeline = player.getCurrentTimeline();
        int periodIndex = player.getCurrentPeriodIndex();
        if (timeline.isEmpty() || periodIndex < 0 || periodIndex >= timeline.getPeriodCount()) return null;
        return timeline.getPeriod(periodIndex, new Timeline.Period()).uid;
    }

    private void pruneIfEmpty(@Nullable Object periodUid, PeriodState state) {
        if (state.isEmpty()) periodStates.remove(periodUid == null ? CURRENT_PERIOD : periodUid, state);
    }

    private void pruneStalePeriods() {
        if (player == null) return;
        Timeline timeline = player.getCurrentTimeline();
        if (timeline.isEmpty()) return;
        Set<Object> alive = new HashSet<>();
        Timeline.Period period = new Timeline.Period();
        for (int i = 0; i < timeline.getPeriodCount(); i++) alive.add(timeline.getPeriod(i, period).uid);
        periodStates.keySet().removeIf(key -> key != CURRENT_PERIOD && !alive.contains(key));
    }

    private static boolean isFfmpegDecoder(String decoderName) {
        return decoderName != null && decoderName.startsWith("ffmpeg");
    }

    private static boolean isSecureDecoder(String decoderName) {
        return decoderName != null && decoderName.contains(".secure");
    }

    // 官方限制：视频效果只走默认 MediaCodecVideoRenderer，扩展渲染器（FFmpeg 软解）与
    // DRM 内容不生效；隧道直通绕过 GL 管线同样不生效。软件 MediaCodec 仍是默认渲染器，不在此列
    @Override
    public boolean supportsVideoEffect() {
        return supportsHdrToSdr() && !OutputSetting.isTunnelingEnabled();
    }

    @Override
    public boolean supportsHdrToSdr() {
        return player != null && !isFfmpegDecoding() && !isDrmContent();
    }

    @Override
    public List<Integer> getHdrToSdrErrors() {
        List<Integer> errors = new ArrayList<>(2);
        if (supportsHdrToSdr()) return errors;
        if (player != null && isDrmContent()) errors.add(R.string.error_hdr_to_sdr_drm);
        if (player != null && isFfmpegDecoding()) errors.add(R.string.error_hdr_to_sdr_ffmpeg);
        if (errors.isEmpty()) errors.add(R.string.error_hdr_to_sdr_unsupported);
        return errors;
    }

    // 实际已用 FFmpeg 扩展渲染器，或解码器尚未初始化（起播缓冲/预载消费间隙）但当前条目
    // 主视频格式无平台解码器支持、必然落扩展渲染器时，都按 FFmpeg 软解判定，不等初始化事件才灰。
    // 已有平台解码器实际初始化时以实际为准，不再预判误灰
    private boolean isFfmpegDecoding() {
        PeriodState state = currentState(false);
        // 已确知实际解码器（活跃或释放间隙的最近一次）时以实际为准，不再预判；
        // 硬解模式已在渲染器工厂关掉 FFmpeg 扩展渲染器，起播期更不能预判误灰
        if (state != null && state.decoderEverInitialized) return isFfmpegDecoder(state.knownDecoderName());
        if (appliedVideoMode == DecodeMode.HARDWARE) return false;
        Format format = primaryVideoFormat();
        if (format == null) return false;
        String mime = format.sampleMimeType;
        if (mime == null || !mime.startsWith("video/")) return false;
        // 杜比视界无专用解码器时仍可能走 HEVC 平台解码（基础层），且未知 DV profile 的
        // isFormatSupported 一律为假，预判会误灰：DV 不预判，等实际解码器事件判定
        if ("video/dolby-vision".equals(mime)) return false;
        return !hasPlatformSupport(format);
    }

    // 按格式查平台支持（编码+profile/level+分辨率/帧率），不只看 mime：
    // 平台有该编码解码器但不支持当前 profile/尺寸时同样落 FFmpeg。
    // 查不到确切信息（查询异常/无解码器列表）时不误灰，宁可亮着、落 FFmpeg 后再灰
    private boolean hasPlatformSupport(Format format) {
        String key = format.sampleMimeType + '|' + format.codecs + '|' + format.width + 'x' + format.height
                + '|' + format.frameRate + '|' + format.bitrate + '|' + format.rotationDegrees
                + '|' + format.cryptoType + '|' + (format.drmInitData != null)
                + '|' + (format.colorInfo == null ? "" : format.colorInfo.colorSpace + "/" + format.colorInfo.colorTransfer);
        Boolean cached = platformSupportCache.get(key);
        if (cached != null) return cached;
        boolean supported;
        try {
            List<MediaCodecInfo> infos = new ArrayList<>(MediaCodecUtil.getDecoderInfos(format.sampleMimeType, false, false));
            // 加密样本可能只走安全解码器：安全列表一并查，避免把安全解码误判 FFmpeg
            if (format.cryptoType != C.CRYPTO_TYPE_NONE || format.drmInitData != null) {
                infos.addAll(MediaCodecUtil.getDecoderInfos(format.sampleMimeType, true, false));
            }
            supported = false;
            for (MediaCodecInfo info : infos) {
                if (info.isFormatSupported(App.get(), format)) {
                    supported = true;
                    break;
                }
            }
        } catch (MediaCodecUtil.DecoderQueryException | RuntimeException e) {
            return true; // 查询失败不误灰也不缓存（瞬时失败不恒判），等实际解码器初始化事件判定
        }
        if (platformSupportCache.size() >= 256) platformSupportCache.clear();
        platformSupportCache.put(key, supported);
        return supported;
    }

    // 当前实际视频解码器名（面板灰掉原因附带，真机定性误判还是真软解）；未确知返回 null
    @Override
    @Nullable
    public String getVideoDecoderName() {
        PeriodState state = currentState(false);
        if (state != null && state.activeDecoderName != null) return state.activeDecoderName;
        // 预判灰掉（解码器未启动）时也要有名字可分辨；已释放的旧名标注为上一个，
        // 不再冒充「当前解码器」
        if (isFfmpegDecoding() && (state == null || !state.decoderEverInitialized)) {
            return ResUtil.getString(R.string.player_video_decoder_predicted);
        }
        if (state != null && state.lastDecoderName != null) {
            return ResUtil.getString(R.string.player_video_decoder_released, state.lastDecoderName);
        }
        return null;
    }

    @Override
    public boolean supportsVideoSharpness() {
        // 官方 media3-effect 无锐化效果，VideoEffectProfile 的 sharpness 不生效。
        return false;
    }

    @Override
    public List<Integer> getVideoEffectErrors() {
        List<Integer> errors = new ArrayList<>(3);
        if (supportsVideoEffect()) return errors;
        if (player != null && isDrmContent()) errors.add(R.string.error_video_effect_drm);
        if (player != null && isFfmpegDecoding()) errors.add(R.string.error_video_effect_ffmpeg);
        if (player != null && OutputSetting.isTunnelingEnabled()) errors.add(R.string.error_video_effect_tunnel);
        if (errors.isEmpty()) errors.add(R.string.error_video_effect_unsupported);
        return errors;
    }

    @Override
    public void applyVideoEffect() {
        if (player == null) return;
        if (supportsVideoEffect()) videoEffectController.apply(player, getVideoProfile(), isHdrToSdrActive());
        else videoEffectController.clear(player);
    }

    @Override
    public void previewVideoEffect(boolean original) {
        if (previewVideoEffect == original) return;
        previewVideoEffect = original;
        applyVideoEffect();
    }

    @Override
    public boolean supportsAudioEffect() {
        return player != null && !audioEffectFailed;
    }

    @Override
    public AudioEffectBands getAudioEffectBands() {
        return AudioEffectBands.STANDARD;
    }

    @Override
    public int getAudioEffectError() {
        if (player == null) return R.string.error_audio_effect_unsupported;
        return audioEffectFailed ? R.string.error_audio_effect_apply : 0;
    }

    @Override
    public void applyAudioEffect() {
        if (player == null) return;
        audioEffectFailed = !audioEffectController.apply(player, previewAudioEffect);
    }

    public void clearAudioEffect() {
        audioEffectController.release();
        audioEffectFailed = false;
    }

    @Override
    public void previewAudioEffect(boolean original) {
        if (previewAudioEffect == original) return;
        previewAudioEffect = original;
        applyAudioEffect();
    }

    @Override
    public boolean supportsSkipSilence() {
        return player != null;
    }

    @Override
    public void setSkipSilenceEnabled(boolean enabled) {
        if (player != null) player.setSkipSilenceEnabled(enabled);
    }

    // 实验开关开且当前视频确为 HDR 才挂转换，SDR 不白走 GL 管线；预览原画时不转换。
    // 判定汇集当前 period 输入格式、当前视频格式与已选视频轨主变体，任一确知 HDR 即挂；
    // 轨道/输入格式/解码器/首帧变化都会重新 apply，格式晚到也能补挂
    private boolean isHdrToSdrActive() {
        return !previewVideoEffect && hasHdrToSdrContent();
    }

    @Override
    public boolean hasHdrToSdrContent() {
        if (!VideoSetting.isHdrToSdrEnabled(live)) return false;
        if (!supportsHdrToSdr() || OutputSetting.isTunnelingEnabled()) return false;
        for (Format format : candidateVideoFormats()) if (HdrFormats.isHdr(format)) return true;
        return false;
    }

    // 开关已开、梯子含 HDR 变体但当前已选 SDR 变体：转换无事可做，面板提示已选 SDR 变体，
    // 避免用户以为开关没生效。已选 HDR 时 hasHdrToSdrContent 为真，不走此提示
    @Override
    public boolean isSdrVariantSelected() {
        if (player == null || !VideoSetting.isHdrToSdrEnabled(live) || hasHdrToSdrContent()) return false;
        Format selectedSdr = null;
        for (Tracks.Group group : player.getCurrentTracks().getGroups()) {
            if (group.getType() != C.TRACK_TYPE_VIDEO) continue;
            for (int i = 0; i < group.length; i++) {
                if (!group.isTrackSelected(i)) continue;
                Format format = group.getTrackFormat(i);
                // 已选自适应集混有 HDR 变体时转换仍在工作（切到 HDR 变体即转），不提示无需转换
                if (HdrFormats.isHdr(format)) return false;
                if (selectedSdr == null || bitrateOf(format) > bitrateOf(selectedSdr)) selectedSdr = format;
            }
        }
        if (selectedSdr == null) return false;
        // 梯子含 HDR 只认与已选 SDR 同角色、可解码的主视频轨：trick-play/备用组不误提示
        for (Tracks.Group group : player.getCurrentTracks().getGroups()) {
            if (group.getType() != C.TRACK_TYPE_VIDEO) continue;
            for (int i = 0; i < group.length; i++) {
                Format format = group.getTrackFormat(i);
                if (!HdrFormats.isHdr(format) || !group.isTrackSupported(i)) continue;
                if ((format.roleFlags & C.ROLE_FLAG_TRICK_PLAY) != 0) continue;
                if ((format.roleFlags & NON_MAIN_ROLE_FLAGS) == (selectedSdr.roleFlags & NON_MAIN_ROLE_FLAGS)) return true;
            }
        }
        return false;
    }

    private static final int NON_MAIN_ROLE_FLAGS = C.ROLE_FLAG_ALTERNATE | C.ROLE_FLAG_SUPPLEMENTARY
            | C.ROLE_FLAG_COMMENTARY | C.ROLE_FLAG_SIGN | C.ROLE_FLAG_DESCRIBES_VIDEO | C.ROLE_FLAG_AUXILIARY;

    // DRM 按实际证据判定，无证据不灰：安全视频解码器 / 样本确为加密（cryptoType）/
    // 已获取 DRM 会话且已选视频轨带 DRM 证据（init data 或加密样本）或视频格式尚未确知。
    // drmInitData 单独存在只是清单带保护描述，样本未加密（如清流）且无会话时不灰；
    // 纯音频 DRM 时视频轨确知清流，会话不算视频 DRM、不误灰；
    // 已配置 DRM 会话时与 init data 互证，或格式尚未确知（起播缓冲）时保守判定
    private boolean isDrmContent() {
        PeriodState state = currentState(false);
        if (state != null && isSecureDecoder(state.knownDecoderName())) return true;
        List<Format> formats = candidateVideoFormats();
        boolean hasDrmInitData = false;
        for (Format format : formats) {
            if (format.cryptoType != C.CRYPTO_TYPE_NONE) return true;
            if (format.drmInitData != null) hasDrmInitData = true;
        }
        if (state != null && state.drmSessionCount > 0 && (hasDrmInitData || formats.isEmpty())) return true;
        MediaItem item = player.getCurrentMediaItem();
        boolean drmConfigured = item != null && item.localConfiguration != null && item.localConfiguration.drmConfiguration != null;
        if (!drmConfigured) return false;
        return hasDrmInitData || formats.isEmpty();
    }

    // 当前条目候选格式：当前 period 输入格式 + 与已选轨对得上的当前视频格式 + 每组已选主变体。
    // 旧条目/旧轨道的输入格式按 period 分桶隔离；getVideoFormat 与已选轨对不上（切集/换轨
    // 瞬间残留的旧格式）时不参与判定；自适应组只取最高码率已选变体，低变体不误判
    private List<Format> candidateVideoFormats() {
        List<Format> formats = new ArrayList<>(3);
        if (player == null) return formats;
        PeriodState state = currentState(false);
        if (state != null && state.videoInputFormat != null) formats.add(state.videoInputFormat);
        List<Format> selected = selectedVideoFormats();
        Format videoFormat = player.getVideoFormat();
        if (videoFormat != null && matchesAny(videoFormat, selected)) formats.add(videoFormat);
        formats.addAll(selected);
        return formats;
    }

    // FFmpeg 预判口径：实际输入格式优先，否则已选主变体（最高码率）
    @Nullable
    private Format primaryVideoFormat() {
        if (player == null) return null;
        PeriodState state = currentState(false);
        if (state != null && state.videoInputFormat != null) return state.videoInputFormat;
        List<Format> selected = selectedVideoFormats();
        return selected.isEmpty() ? null : selected.get(0);
    }

    private List<Format> selectedVideoFormats() {
        List<Format> selected = new ArrayList<>(1);
        if (player == null) return selected;
        for (Tracks.Group group : player.getCurrentTracks().getGroups()) {
            if (group.getType() != C.TRACK_TYPE_VIDEO) continue;
            Format best = null;
            for (int i = 0; i < group.length; i++) {
                if (!group.isTrackSelected(i)) continue;
                Format format = group.getTrackFormat(i);
                if (best == null || bitrateOf(format) > bitrateOf(best)) best = format;
            }
            if (best != null) selected.add(best);
        }
        return selected;
    }

    private static int bitrateOf(Format format) {
        return format.bitrate == Format.NO_VALUE ? 0 : format.bitrate;
    }

    private static boolean matchesAny(Format format, List<Format> candidates) {
        for (Format candidate : candidates) {
            if (format.id != null && format.id.equals(candidate.id)) return true;
            if (sameCodec(format, candidate)) return true;
        }
        return false;
    }

    private static boolean sameCodec(Format a, Format b) {
        return Objects.equals(a.sampleMimeType, b.sampleMimeType) && Objects.equals(a.codecs, b.codecs);
    }

    private VideoEffectProfile getVideoProfile() {
        return previewVideoEffect ? VideoEffectProfile.off() : VideoSetting.getAppliedProfile();
    }
}

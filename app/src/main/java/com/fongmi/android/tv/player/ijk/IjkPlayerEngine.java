package com.fongmi.android.tv.player.ijk;

import android.text.TextUtils;

import androidx.annotation.Nullable;
import androidx.media3.common.C;
import androidx.media3.common.Format;
import androidx.media3.common.PlaybackException;
import androidx.media3.common.Player;
import androidx.media3.common.TrackSelectionOverride;

import com.fongmi.android.tv.R;
import com.fongmi.android.tv.bean.Sub;
import com.fongmi.android.tv.player.DecodeMode;
import com.fongmi.android.tv.player.RtspTransport;
import com.fongmi.android.tv.player.effect.PlayerEffect;
import com.fongmi.android.tv.player.engine.PlayerEngine;
import com.fongmi.android.tv.player.media.MediaItemFactory;
import com.fongmi.android.tv.player.media.PlaySpec;
import com.fongmi.android.tv.setting.PlayerSetting;
import com.fongmi.android.tv.utils.ResUtil;
import com.google.gson.JsonObject;

import java.util.List;

import tv.danmaku.ijk.media.player.IjkMediaPlayer;
import tv.danmaku.ijk.media.player.MediaInfo;

/**
 * IJK 引擎（TVBoxOS 定制 ijk / FFmpeg 拆封装+软解，硬解走 mediacodec）。
 * 兼容性兜底定位：EXO 拆不开的封装与编码优先在此尝试。
 * 已知取舍：无选轨、无 DRM；外挂字幕由适配层解析渲染（搜索/本地/源自带均可），内嵌轨不可选。
 */
public final class IjkPlayerEngine implements PlayerEngine {

    private final IjkPlayerAdapter player;
    private PlaySpec spec;
    private boolean optionsApplied;
    private boolean appliedHardware;
    private int appliedMaxFps;
    private int appliedMaxCachedDurationMs;
    private int appliedMaxBufferSizeBytes;
    private int appliedDecoderThreads;
    private boolean appliedRtspTcp;
    @Nullable private String cachedDecoderName;
    private long cachedDecoderNameAtMs;

    // IJK 无画质效果通道，但要把实际解码器暴露给画质面板：选了硬解却静默回退
    // avcodec 软解时，面板能直接看出来，不再只剩一句泛化的“不支持”
    private final PlayerEffect effect = new PlayerEffect() {
        @Override
        @Nullable
        public String getVideoDecoderName() {
            return getActualVideoDecoderName();
        }
    };

    public IjkPlayerEngine(Player.Listener listener) {
        this.player = new IjkPlayerAdapter();
        this.player.addListener(listener);
    }

    @Override
    public Type getType() {
        return Type.IJK;
    }

    @Override
    public Player getPlayer() {
        return player;
    }

    @Override
    public PlayerEffect getEffect() {
        return effect;
    }

    @Override
    public JsonObject getPlaybackLog() {
        JsonObject body = new JsonObject();
        body.addProperty("optionsApplied", optionsApplied);
        body.addProperty("hardwareRequested", appliedHardware);
        body.addProperty("maxFps", appliedMaxFps);
        // 请求值：官方 ijk 的 AVOption 上限为 15MB 时原生层会钳制，定制构建上限更高时才真正扩容
        body.addProperty("requestedMaxBufferSizeBytes", appliedMaxBufferSizeBytes);
        body.addProperty("maxCachedDurationMs", appliedMaxCachedDurationMs);
        body.addProperty("decoderThreads", appliedDecoderThreads);
        body.addProperty("rtspTransport", appliedRtspTcp ? "tcp" : "udp");
        if (!player.isPrepared() || player.isReleased()) return body;
        try {
            IjkMediaPlayer ijk = player.getIjk();
            int decoder = ijk.getVideoDecoder();
            body.addProperty("videoDecoderType", decoder);
            body.addProperty("videoDecoderTypeName", decoderTypeName(decoder));
            body.addProperty("videoOutputFps", ijk.getVideoOutputFramesPerSecond());
            body.addProperty("videoDecodeFps", ijk.getVideoDecodeFramesPerSecond());
            body.addProperty("dropFrameRate", ijk.getDropFrameRate());
            body.addProperty("videoCachedDurationMs", ijk.getVideoCachedDuration());
            body.addProperty("audioCachedDurationMs", ijk.getAudioCachedDuration());
            body.addProperty("videoCachedBytes", ijk.getVideoCachedBytes());
            body.addProperty("audioCachedBytes", ijk.getAudioCachedBytes());
            MediaInfo info = ijk.getMediaInfo();
            if (info != null) {
                body.addProperty("videoDecoderCodec", info.mVideoDecoder);
                body.addProperty("videoDecoderImpl", info.mVideoDecoderImpl);
                body.addProperty("audioDecoderCodec", info.mAudioDecoder);
                body.addProperty("audioDecoderImpl", info.mAudioDecoderImpl);
            }
        } catch (Throwable ignored) {
            // 原生属性在切集/释放间隙可能不可读，日志保留已确知的应用参数即可
        }
        return body;
    }

    @Nullable
    private String getActualVideoDecoderName() {
        if (!player.isPrepared() || player.isReleased() || player.getPlaybackState() == Player.STATE_IDLE) {
            return ResUtil.getString(R.string.player_ijk_decoder_unknown);
        }
        // 面板每秒刷新 fps 时不反复打原生 getMediaInfo：500ms 内复用上次结果
        long now = System.currentTimeMillis();
        if (cachedDecoderName != null && now - cachedDecoderNameAtMs < 500) return cachedDecoderName;
        String name = readActualVideoDecoderName();
        cachedDecoderName = name;
        cachedDecoderNameAtMs = now;
        return name;
    }

    @Nullable
    private String readActualVideoDecoderName() {
        try {
            IjkMediaPlayer ijk = player.getIjk();
            int decoder = ijk.getVideoDecoder();
            String name = switch (decoder) {
                case IjkMediaPlayer.FFP_PROPV_DECODER_MEDIACODEC -> ResUtil.getString(R.string.player_ijk_decoder_hardware);
                // 选了硬解却落 avcodec 是静默回退，文案明说，避免误以为硬解在跑
                case IjkMediaPlayer.FFP_PROPV_DECODER_AVCODEC -> ResUtil.getString(appliedHardware
                        ? R.string.player_ijk_decoder_software_fallback : R.string.player_ijk_decoder_software);
                case IjkMediaPlayer.FFP_PROPV_DECODER_VIDEOTOOLBOX -> "VideoToolbox";
                default -> ResUtil.getString(R.string.player_ijk_decoder_unknown);
            };
            String codec = null;
            try {
                MediaInfo info = ijk.getMediaInfo();
                if (info != null && !TextUtils.isEmpty(info.mVideoDecoder)) codec = info.mVideoDecoder.trim();
            } catch (Throwable ignored) {
            }
            if (!TextUtils.isEmpty(codec)) name += " " + codec;
            float outputFps = ijk.getVideoOutputFramesPerSecond();
            if (Float.isFinite(outputFps) && outputFps > 0) {
                return ResUtil.getString(R.string.player_ijk_decoder_output_fps, name, outputFps);
            }
            return name;
        } catch (Throwable ignored) {
            return ResUtil.getString(R.string.player_ijk_decoder_unknown);
        }
    }

    private static String decoderTypeName(int decoder) {
        return switch (decoder) {
            case IjkMediaPlayer.FFP_PROPV_DECODER_MEDIACODEC -> "mediacodec";
            case IjkMediaPlayer.FFP_PROPV_DECODER_AVCODEC -> "avcodec";
            case IjkMediaPlayer.FFP_PROPV_DECODER_VIDEOTOOLBOX -> "videotoolbox";
            default -> "unknown";
        };
    }

    @Override
    public int getAudioChannelCount() {
        return Format.NO_VALUE;
    }

    @Override
    public boolean setMediaItem(PlaySpec spec, long startPositionMs) {
        resetAppliedOptions();
        this.spec = spec;
        player.setHeaders(spec.getHeaders());
        player.setMediaItem(MediaItemFactory.from(spec), startPositionMs);
        applyOptions();
        return true;
    }

    @Override
    public boolean addSubtitle(Sub sub) {
        // 适配层应用层渲染，就地生效，不必像默认实现那样重启播放
        player.setExternalSubtitle(sub);
        return true;
    }

    @Override
    public List<DecodeMode> getSupportedDecoderModes(@C.TrackType int trackType) {
        // ijk 的 mediacodec 开关只作用于视频；音频恒为 FFmpeg 软解，不提供切换
        return trackType == C.TRACK_TYPE_VIDEO ? List.of(DecodeMode.AUTO, DecodeMode.HARDWARE, DecodeMode.SOFTWARE) : List.of();
    }

    @Override
    @Nullable
    public DecodeMode getDecoderMode(@C.TrackType int trackType) {
        if (trackType != C.TRACK_TYPE_VIDEO) return null;
        DecodeMode mode = PlayerSetting.getDecoderMode(PlayerSetting.ENGINE_IJK, trackType);
        return mode == DecodeMode.FFMPEG ? DecodeMode.SOFTWARE : mode;
    }

    @Override
    public void setDecoderMode(@C.TrackType int trackType, DecodeMode mode) {
        // 模式由 PlayerManager 持久化到 PlayerSetting，applyOptions 在下次打开流时读取生效
    }

    private void applyOptions() {
        IjkMediaPlayer ijk = player.getIjk();
        DecodeMode mode = getDecoderMode(C.TRACK_TYPE_VIDEO);
        // 注意：这套定制 ijk 的 mediacodec 硬解路径时钟不走字（getCurrentPosition 冻结、
        // BUFFERING_END 不发），TVBoxOS 默认用的就是软解码组。故 AUTO 也按软解处理，
        // 只有显式选「硬件」才开 mediacodec
        boolean hardware = mode == DecodeMode.HARDWARE;
        int buffer = PlayerSetting.getBuffer();
        optionsApplied = true;
        appliedHardware = hardware;
        // max-fps 不是单纯的渲染上限：源帧率超过它会被 ijk 判为高帧率并开启
        // skip_frame/skip_loop_filter/skip_idct 降质。50/59.94fps 的 4K 直播在旧值 30 下
        // 正好被压帧降质、画面一卡一卡；硬解放宽到 120（60/120fps 源也不压），
        // 软解保留 30 控 CPU（AUTO=软解播高帧率源仍会压帧，面板会显示 avcodec 软解）
        appliedMaxFps = hardware ? 120 : 30;
        // 缓冲时长跟随播放设置的缓冲倍数（此前 IJK 完全不读该设置）。不设 10 秒下限：
        // max_cached_duration 同时参与缓冲结束判定，阈值高于包队列实际能装的时长
        // （15MB 对 30Mbps 的 4K 只够约 4 秒）会让起播/换台转圈更久、直播延迟变大；
        // 默认倍数保持旧值 3 秒，用户调大缓冲倍数才同步抬高，上限 15 秒
        appliedMaxCachedDurationMs = Math.clamp(3000 * buffer, 3000, 15000);
        // 包队列字节数同步按缓冲倍数请求扩容（默认请求 48MB、最高 128MB）：
        // 官方 ijk 的 max-buffer-size AVOption 上限是 MAX_QUEUE_SIZE 15MB，原生层会钳制；
        // TVBox 定制构建若抬高了上限则真正生效，钳制时行为与旧版一致、不更差
        appliedMaxBufferSizeBytes = Math.clamp(16 * 1024 * 1024 * buffer, 48 * 1024 * 1024, 128 * 1024 * 1024);
        // 解码线程按核数给（旧值写死 2）：硬解被静默回退 avcodec 时软解不至于只有 2 线程硬扛 4K，
        // mediacodec 路径不吃该参数；上限 4 控发热与内存
        appliedDecoderThreads = Math.clamp(Runtime.getRuntime().availableProcessors() - 2, 2, 4);
        // RTSP 默认 RTP over TCP（与 EXO 的 forceUseRtpTcp 共用 RtspTransport 状态）：FFmpeg 默认 UDP，
        // NAT/防火墙后收不到 RTP 包就一直缓冲无轨道，电信 PLTV 等源尤其明显；
        // TCP 失败/超时后 PlayerManager 切 UDP 重试。非 RTSP 显式写回 udp，避免选项残留到下一条目
        String scheme = spec == null || spec.getUrl() == null ? null : spec.getUri().getScheme();
        appliedRtspTcp = RtspTransport.isRtspScheme(scheme) && RtspTransport.useTcp();
        // 选项与 TVBoxOS 的默认 IJK 预设（软/硬解码组）+ 固定项逐项对齐：
        // 同一 ijk 构建在 TVBox 上靠 BUFFERING_END 正常收尾，选项不一致会让它漏发该事件、界面一直转圈
        ijk.setOption(IjkMediaPlayer.OPT_CATEGORY_PLAYER, "mediacodec", hardware ? 1 : 0);
        ijk.setOption(IjkMediaPlayer.OPT_CATEGORY_PLAYER, "mediacodec-all-videos", hardware ? 1 : 0);
        ijk.setOption(IjkMediaPlayer.OPT_CATEGORY_PLAYER, "mediacodec-auto-rotate", hardware ? 1 : 0);
        ijk.setOption(IjkMediaPlayer.OPT_CATEGORY_PLAYER, "mediacodec-handle-resolution-change", hardware ? 1 : 0);
        ijk.setOption(IjkMediaPlayer.OPT_CATEGORY_PLAYER, "mediacodec-hevc", hardware ? 1 : 0);
        ijk.setOption(IjkMediaPlayer.OPT_CATEGORY_PLAYER, "opensles", 0);
        ijk.setOption(IjkMediaPlayer.OPT_CATEGORY_PLAYER, "framedrop", 1);
        ijk.setOption(IjkMediaPlayer.OPT_CATEGORY_PLAYER, "soundtouch", 1);
        // 不用 start-on-prepared=1：它会让 ijk 在界面层 start() 之前就开播，个别流会卡在
        // 初始缓冲不出画（手动拖一下进度条才动）；改由适配层在 onPrepared 里显式 start
        ijk.setOption(IjkMediaPlayer.OPT_CATEGORY_PLAYER, "start-on-prepared", 0);
        ijk.setOption(IjkMediaPlayer.OPT_CATEGORY_PLAYER, "reconnect", 1);
        ijk.setOption(IjkMediaPlayer.OPT_CATEGORY_PLAYER, "enable-accurate-seek", 0);
        ijk.setOption(IjkMediaPlayer.OPT_CATEGORY_PLAYER, "max-buffer-size", appliedMaxBufferSizeBytes);
        ijk.setOption(IjkMediaPlayer.OPT_CATEGORY_PLAYER, "max-fps", appliedMaxFps);
        ijk.setOption(IjkMediaPlayer.OPT_CATEGORY_PLAYER, "subtitle", 1);
        ijk.setOption(IjkMediaPlayer.OPT_CATEGORY_PLAYER, "max_cached_duration", appliedMaxCachedDurationMs);
        ijk.setOption(IjkMediaPlayer.OPT_CATEGORY_FORMAT, "fflags", "fastseek");
        ijk.setOption(IjkMediaPlayer.OPT_CATEGORY_FORMAT, "http-detect-range-support", 0);
        ijk.setOption(IjkMediaPlayer.OPT_CATEGORY_FORMAT, "dns_cache_clear", 1);
        ijk.setOption(IjkMediaPlayer.OPT_CATEGORY_FORMAT, "dns_cache_timeout", -1);
        ijk.setOption(IjkMediaPlayer.OPT_CATEGORY_FORMAT, "safe", 0);
        ijk.setOption(IjkMediaPlayer.OPT_CATEGORY_FORMAT, "infbuf", 0);
        ijk.setOption(IjkMediaPlayer.OPT_CATEGORY_FORMAT, "rtsp_transport", appliedRtspTcp ? "tcp" : "udp");
        ijk.setOption(IjkMediaPlayer.OPT_CATEGORY_FORMAT, "protocol_whitelist", "ijkio,ffio,async,cache,crypto,file,dash,http,https,ijkhttphook,ijkinject,ijklivehook,ijklongurl,ijksegment,ijktcphook,pipe,rtp,tcp,tls,udp,ijkurlhook,data");
        ijk.setOption(IjkMediaPlayer.OPT_CATEGORY_CODEC, "skip_loop_filter", 48);
        ijk.setOption(IjkMediaPlayer.OPT_CATEGORY_CODEC, "threads", String.valueOf(appliedDecoderThreads));
        // 与 TVBoxOS 同款处理：UA 单独走 user_agent 选项，比 headers 大串更可靠
        if (spec != null) for (var entry : spec.getHeaders().entrySet()) {
            if ("User-Agent".equalsIgnoreCase(entry.getKey()) && entry.getValue() != null && !entry.getValue().isEmpty()) {
                ijk.setOption(IjkMediaPlayer.OPT_CATEGORY_FORMAT, "user_agent", entry.getValue());
                break;
            }
        }
    }

    // 停播/释放/换条目后清掉已应用参数，日志不再残留上一条目的值冒充当前
    private void resetAppliedOptions() {
        optionsApplied = false;
        appliedHardware = false;
        appliedMaxFps = 0;
        appliedMaxCachedDurationMs = 0;
        appliedMaxBufferSizeBytes = 0;
        appliedDecoderThreads = 0;
        appliedRtspTcp = false;
        cachedDecoderName = null;
        cachedDecoderNameAtMs = 0;
    }

    @Override
    public void stop() {
        player.stop();
        resetAppliedOptions();
    }

    @Override
    public void release() {
        player.release();
        resetAppliedOptions();
    }

    @Override
    public void setSecondarySubtitleSelection(@Nullable TrackSelectionOverride selection) {
    }

    @Override
    public void restoreSecondarySubtitleSelection(@Nullable TrackSelectionOverride selection) {
    }

    @Override
    public String getErrorMessage(PlaybackException e) {
        // 适配层已把 ijk 原生 what/extra 写进异常消息，优先展示以便定位
        return "IJK：" + (e.getMessage() != null ? e.getMessage() : e.getErrorCodeName());
    }

    @Override
    public ErrorAction handleError(PlaybackException e) {
        return ErrorAction.FATAL;
    }
}

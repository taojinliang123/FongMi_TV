package com.fongmi.android.tv.player.exo;

import androidx.annotation.NonNull;
import androidx.annotation.Nullable;
import androidx.media3.common.C;
import androidx.media3.common.Format;
import androidx.media3.common.MediaItem;
import androidx.media3.common.MimeTypes;
import androidx.media3.common.util.Util;
import androidx.media3.database.StandaloneDatabaseProvider;
import androidx.media3.datasource.DataSource;
import androidx.media3.datasource.DefaultDataSource;
import androidx.media3.datasource.HttpDataSource;
import androidx.media3.datasource.cache.Cache;
import androidx.media3.datasource.cache.CacheDataSource;
import androidx.media3.datasource.cache.LeastRecentlyUsedCacheEvictor;
import androidx.media3.datasource.cache.SimpleCache;
import androidx.media3.datasource.okhttp.OkHttpDataSource;
import androidx.media3.exoplayer.drm.DrmSessionManagerProvider;
import androidx.media3.exoplayer.rtsp.RtspMediaSource;
import androidx.media3.exoplayer.source.ClippingMediaSource;
import androidx.media3.exoplayer.source.ConcatenatingMediaSource2;
import androidx.media3.exoplayer.source.DefaultMediaSourceFactory;
import androidx.media3.exoplayer.source.MediaSource;
import androidx.media3.exoplayer.source.MergingMediaSource;
import androidx.media3.exoplayer.source.ProgressiveMediaExtractor;
import androidx.media3.exoplayer.source.ProgressiveMediaSource;
import androidx.media3.exoplayer.source.preload.MediaSourceFactorySupplier;
import androidx.media3.exoplayer.upstream.LoadErrorHandlingPolicy;
import androidx.media3.extractor.DefaultExtractorsFactory;
import androidx.media3.extractor.Extractor;
import androidx.media3.extractor.ExtractorsFactory;
import androidx.media3.extractor.text.SubtitleExtractor;
import androidx.media3.extractor.ts.TsExtractor;
import androidx.media3.extractor.text.DefaultSubtitleParserFactory;

import com.fongmi.android.tv.App;
import com.fongmi.android.tv.player.RtspTransport;
import com.fongmi.android.tv.player.media.ConcatenatingUrl;
import com.fongmi.android.tv.setting.PlayerSetting;
import com.fongmi.android.tv.setting.PreloadSetting;
import com.github.catvod.net.OkHttp;
import com.github.catvod.utils.Auth;
import com.github.catvod.utils.Path;
import com.github.catvod.utils.UriUtil;

import io.github.anilbeesetti.nextlib.media3ext.ffdecoder.FfmpegProgressiveMediaExtractor;
import io.github.anilbeesetti.nextlib.media3ext.ffdecoder.FfmpegSubtitleSourceKt;
import io.github.anilbeesetti.nextlib.media3ext.ffdecoder.ReopeningDataSource;
import io.github.anilbeesetti.nextlib.media3ext.ffdecoder.SubtitleRenderingMode;

import java.io.File;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;

public class ExoMediaSourceFactory implements MediaSource.Factory {

    private static final int CACHE_SPACE_PERCENT = 80;

    private static StandaloneDatabaseProvider databaseProvider;
    private static Cache cache;

    private final DefaultMediaSourceFactory defaultMediaSourceFactory;

    private ExoMediaSourceFactory() {
        this.defaultMediaSourceFactory = new DefaultMediaSourceFactory(App.get(), createDefaultExtractorsFactory()).setLoadOnlySelectedTracks(false); // 1.12 默认只加载选中轨道，保持 1.11 行为
    }

    static MediaSourceFactorySupplier supplier() {
        return new MediaSourceFactorySupplier() {
            @NonNull
            @Override
            public MediaSourceFactorySupplier setCache(Cache cache) {
                return this;
            }

            @NonNull
            @Override
            public MediaSourceFactorySupplier setDataSourceFactory(DataSource.Factory dataSourceFactory) {
                return this;
            }

            @Override
            public MediaSource.Factory get() {
                return new ExoMediaSourceFactory();
            }
        };
    }

    static DataSource.Factory createUpstreamDataSourceFactory(Map<String, String> headers, Auth.Context auth) {
        HttpDataSource.Factory factory = new OkHttpDataSource.Factory(OkHttp.player(auth));
        factory.setDefaultRequestProperties(headers == null ? Map.of() : headers);
        DataSource.Factory http = factory;
        int threads = PlayerSetting.getParallelThreads();
        if (threads > 1) http = new ParallelDataSource.Factory(factory, threads);
        return new DefaultDataSource.Factory(App.get(), http);
    }

    public static DataSource.Factory createDataSourceFactory(Map<String, String> headers) {
        return createDataSourceFactory(headers, null);
    }

    public static DataSource.Factory createDataSourceFactory(Map<String, String> headers, Auth.Context auth) {
        // ISO 磁盘缓存包装随 ISO 功能摘除，直接返回标准缓存数据源；
        // 最外层套去广告包装：只拦播放列表请求做文本净化（受设置开关控制），缓存里存的仍是原始列表
        DataSource.Factory cache = new CacheDataSource.Factory().setCache(getCache()).setUpstreamDataSourceFactory(createUpstreamDataSourceFactory(headers, auth)).setCacheWriteDataSinkFactory(null).setFlags(CacheDataSource.FLAG_IGNORE_CACHE_ON_ERROR);
        return new AdFilterDataSource.Factory(cache);
    }

    public static synchronized Cache getCache() {
        if (cache != null) return cache;
        File dir = Path.exoCache();
        return cache = new SimpleCache(dir, new LeastRecentlyUsedCacheEvictor(getMaxCacheSize(dir)), getDatabaseProvider());
    }

    private static StandaloneDatabaseProvider getDatabaseProvider() {
        if (databaseProvider == null) databaseProvider = new StandaloneDatabaseProvider(App.get());
        return databaseProvider;
    }

    private static long getMaxCacheSize(File dir) {
        long availableBytes = Math.max(0, Path.available(dir));
        long maxCacheBytes = PreloadSetting.getSizeBytes();
        if (availableBytes >= maxCacheBytes * 100 / CACHE_SPACE_PERCENT) return maxCacheBytes;
        long usedBytes = Path.size(dir);
        long storageBudget = (usedBytes + availableBytes) * CACHE_SPACE_PERCENT / 100;
        return Math.min(maxCacheBytes, storageBudget);
    }

    @NonNull
    @Override
    public MediaSource.Factory setDrmSessionManagerProvider(@NonNull DrmSessionManagerProvider drmSessionManagerProvider) {
        return this;
    }

    @NonNull
    @Override
    public MediaSource.Factory setLoadErrorHandlingPolicy(@NonNull LoadErrorHandlingPolicy loadErrorHandlingPolicy) {
        return this;
    }

    @NonNull
    @Override
    public @C.ContentType int[] getSupportedTypes() {
        return defaultMediaSourceFactory.getSupportedTypes();
    }

    @NonNull
    @Override
    public MediaSource createMediaSource(@NonNull MediaItem mediaItem) {
        List<ConcatenatingUrl.Segment> segments = ConcatenatingUrl.parse(mediaItem.localConfiguration.uri.toString());
        MediaSource.Factory factory = createMediaSourceFactory(mediaItem);
        if (segments.isEmpty()) return createMediaSource(mediaItem, factory);
        ConcatenatingMediaSource2.Builder builder = new ConcatenatingMediaSource2.Builder().setMediaItem(mediaItem);
        for (ConcatenatingUrl.Segment segment : segments) builder.add(createMediaSource(mediaItem.buildUpon().setUri(UriUtil.uri(segment.url())).build(), factory), segment.durationMs());
        return builder.build();
    }

    private MediaSource createMediaSource(MediaItem mediaItem, MediaSource.Factory factory) {
        return isRtsp(mediaItem) ? createRtspMediaSource(mediaItem) : factory.createMediaSource(mediaItem);
    }

    private static boolean isRtsp(MediaItem mediaItem) {
        return mediaItem.localConfiguration != null && mediaItem.localConfiguration.uri != null
                && RtspTransport.isRtspScheme(mediaItem.localConfiguration.uri.getScheme());
    }

    /**
     * RTSP 默认强制 RTP over TCP：DefaultMediaSourceFactory 内部创建的 RtspMediaSource 默认先走 UDP，
     * NAT/防火墙后收不到 RTP 包时要等超时才切 TCP，电信 PLTV 等源表现为长时间转圈、无轨道。
     * 这里直接用官方 RtspMediaSource.Factory 按 RtspTransport 状态设 forceUseRtpTcp
     * （TCP 失败/超时后 PlayerManager 切 UDP 重试，覆盖只支持 UDP 的源；rtsps 同样走这里）；
     * 外挂字幕与裁剪仍按主链合并（与 Default 工厂的 sidecar 合并方式一致），
     * UA 从频道 headers 里带过去（官方 RTSP 工厂只支持 UA，不支持任意 headers）。
     */
    private MediaSource createRtspMediaSource(MediaItem mediaItem) {
        MediaItem primary = mediaItem.buildUpon().setSubtitleConfigurations(List.of()).setClippingConfiguration(MediaItem.ClippingConfiguration.UNSET).build();
        String userAgent = findUserAgent(ExoUtil.extractHeaders(mediaItem));
        MediaSource video;
        if (isPltv(mediaItem)) {
            // 电信 PLTV 的 SDP 是 RTP/MP2T（PT33），官方 RtspMediaSource 不支持该载荷，
            // 握手后拿不到轨道一直转圈；改自研握手剥 RTP 头、TS 直通 TsExtractor
            DataSource.Factory tsFactory = new RtspTsDataSource.Factory(RtspTransport.useTcp(), userAgent);
            video = new ProgressiveMediaSource.Factory(tsFactory, createDefaultExtractorsFactory())
                    .setLoadOnlySelectedTracks(false).createMediaSource(primary);
        } else {
            RtspMediaSource.Factory factory = new RtspMediaSource.Factory().setForceUseRtpTcp(RtspTransport.useTcp());
            if (userAgent != null) factory.setUserAgent(userAgent);
            video = factory.createMediaSource(primary);
        }
        DataSource.Factory dataSourceFactory = createDataSourceFactory(ExoUtil.extractHeaders(mediaItem), ExoUtil.extractAuth(mediaItem));
        return mergeSidecarsAndClip(mediaItem, video, dataSourceFactory, false);
    }

    private static boolean isPltv(MediaItem mediaItem) {
        if (mediaItem.localConfiguration == null || mediaItem.localConfiguration.uri == null) return false;
        String path = mediaItem.localConfiguration.uri.getPath();
        return path != null && path.toLowerCase(java.util.Locale.ROOT).contains("/pltv/");
    }

    @Nullable
    private static String findUserAgent(Map<String, String> headers) {
        if (headers == null) return null;
        for (Map.Entry<String, String> entry : headers.entrySet()) {
            if ("User-Agent".equalsIgnoreCase(entry.getKey()) && entry.getValue() != null && !entry.getValue().isEmpty()) return entry.getValue();
        }
        return null;
    }

    /**
     * FFmpeg 拆封装兜底：官方提取器不认（CONTAINER_UNSUPPORTED）或解析失败（CONTAINER_MALFORMED）的封装
     * 改走 NextLib 的 FFmpeg 提取器（FFmpeg 拆封装、仍用 Media3 的渲染器播放）。
     * DRM 与多段拼接地址不支持，返回 null 表示不兜底。
     */
    @Nullable
    static MediaSource createFfmpegMediaSource(MediaItem mediaItem) {
        if (mediaItem.localConfiguration == null || mediaItem.localConfiguration.drmConfiguration != null) return null;
        // HLS/DASH 不走这里：FFmpeg progressive 提取器读不了播放列表/清单，烂清单由管理层切 IJK 兜底。
        // 判定不只看 URI 后缀：无后缀清单靠 mimeType 识别，地址带查询串时也查路径段
        if (isManifest(mediaItem)) return null;
        if (!ConcatenatingUrl.parse(mediaItem.localConfiguration.uri.toString()).isEmpty()) return null;
        DataSource.Factory dataSourceFactory = createDataSourceFactory(ExoUtil.extractHeaders(mediaItem), ExoUtil.extractAuth(mediaItem));
        return createFfmpegMediaSource(mediaItem, dataSourceFactory);
    }

    private static boolean isManifest(MediaItem mediaItem) {
        String mimeType = mediaItem.localConfiguration.mimeType;
        if (mimeType != null) {
            String mime = mimeType.toLowerCase(java.util.Locale.ROOT).split(";", 2)[0].trim();
            if (mime.equals(MimeTypes.APPLICATION_M3U8) || mime.equals(MimeTypes.APPLICATION_MPD)
                    || mime.equals("application/x-mpegurl") || mime.equals("application/vnd.apple.mpegurl")
                    || mime.equals("audio/mpegurl") || mime.equals("audio/x-mpegurl")
                    || mime.equals("application/dash+xml") || mime.equals("video/vnd.mpeg.dash.mpd")
                    || mime.equals("application/vnd.ms-sstr+xml")) return true;
        }
        android.net.Uri uri = mediaItem.localConfiguration.uri;
        if (uri == null) return false;
        int type = Util.inferContentType(uri);
        if (type == C.CONTENT_TYPE_HLS || type == C.CONTENT_TYPE_DASH || type == C.CONTENT_TYPE_SS) return true;
        String path = uri.getPath();
        if (path == null) return false;
        String lower = path.toLowerCase(java.util.Locale.ROOT);
        return lower.contains(".m3u8") || lower.contains(".mpd") || lower.endsWith(".m3u")
                || lower.contains(".ism/manifest") || lower.contains(".isml/manifest");
    }

    /**
     * 与 NextLib FfmpegMediaSourceFactory 相同的构造（FFmpeg 提取器 + 外挂字幕合并 + 裁剪），
     * 唯一差别：其工厂不暴露 setLoadOnlySelectedTracks，内部 ProgressiveMediaSource 用 1.12 默认 true，
     * 多视频轨文件切视轨会重新缓冲；这里显式关掉，与主链行为一致。
     */
    private static MediaSource createFfmpegMediaSource(MediaItem mediaItem, DataSource.Factory dataSourceFactory) {
        // Media3 在同一线程上先建该 period 的 DataSource、紧接着建提取器，ThreadLocal 交接 reader
        ThreadLocal<ReopeningDataSource> pending = new ThreadLocal<>();
        DataSource.Factory factory = () -> {
            if (pending.get() != null) throw new IllegalStateException("Unconsumed FFmpeg source reader");
            ReopeningDataSource source = new ReopeningDataSource(dataSourceFactory.createDataSource());
            pending.set(source);
            return source;
        };
        MediaItem primary = mediaItem.buildUpon().setSubtitleConfigurations(List.of()).setClippingConfiguration(MediaItem.ClippingConfiguration.UNSET).build();
        ProgressiveMediaExtractor.Factory extractorFactory = playerId -> {
            ReopeningDataSource source = pending.get();
            if (source == null) throw new IllegalStateException("FFmpeg extractor requires its loader's reader");
            pending.remove();
            return new FfmpegProgressiveMediaExtractor(source, SubtitleRenderingMode.FFMPEG);
        };
        MediaSource video = new ProgressiveMediaSource.Factory(factory, extractorFactory).setLoadOnlySelectedTracks(false).createMediaSource(primary);
        return mergeSidecarsAndClip(mediaItem, video, dataSourceFactory, true);
    }

    // 主源已剥掉外挂字幕与裁剪配置时，在外层补回：字幕逐个建 sidecar 合并，裁剪套 ClippingMediaSource。
    // preservePublicMediaItem 为真时恒用原 MediaItem 对外（FFmpeg 兜底既有行为）；
    // 为假时无字幕无裁剪直接返回主源，避免给 RTSP 等主链源多套一层转发包装。
    private static MediaSource mergeSidecarsAndClip(MediaItem mediaItem, MediaSource primarySource, DataSource.Factory dataSourceFactory, boolean preservePublicMediaItem) {
        List<MediaSource> sources = new ArrayList<>();
        sources.add(primarySource);
        DefaultSubtitleParserFactory parsers = new DefaultSubtitleParserFactory();
        if (mediaItem.localConfiguration != null) {
            for (MediaItem.SubtitleConfiguration subtitle : mediaItem.localConfiguration.subtitleConfigurations) {
                MediaSource sidecar = createSidecarSource(subtitle, dataSourceFactory, parsers);
                if (sidecar != null) sources.add(sidecar);
            }
        }
        boolean clipped = !mediaItem.clippingConfiguration.equals(MediaItem.ClippingConfiguration.UNSET);
        if (!preservePublicMediaItem && sources.size() == 1 && !clipped) return primarySource;
        MediaSource merged = sources.size() == 1 ? primarySource : new MergingMediaSource(sources.toArray(new MediaSource[0]));
        MediaSource result = clipped ? new ClippingMediaSource.Builder(merged).setClippingConfiguration(mediaItem.clippingConfiguration).build() : merged;
        return FfmpegSubtitleSourceKt.withPublicMediaItem(result, mediaItem);
    }

    // 外挂字幕源按 NextLib FfmpegMediaSourceFactory 内部组装方式复刻（其 createSidecarSource
    // 并非公开接口，0.21.0 包里不存在）：Format 沿用字幕配置，官方 SubtitleExtractor 解析。
    // ASS 别名/无 mime 时归一为 TEXT_SSA，保证解析器找得到；加载错误策略用工厂默认，
    // 与主链 DefaultMediaSourceFactory 一致。
    @Nullable
    private static MediaSource createSidecarSource(MediaItem.SubtitleConfiguration subtitle, DataSource.Factory dataSourceFactory, DefaultSubtitleParserFactory parsers) {
        String mimeType = normalizeSubtitleMime(subtitle);
        Format format = new Format.Builder().setId(subtitle.id).setSampleMimeType(mimeType)
                .setLanguage(subtitle.language).setLabel(subtitle.label).setSelectionFlags(subtitle.selectionFlags)
                .setRoleFlags(subtitle.roleFlags).setSubsampleOffsetUs(0).build();
        // 异形/不支持的 mime 直接跳过该外挂字幕，不抛异常炸掉整个 FFmpeg 兜底起播
        if (!parsers.supportsFormat(format)) return null;
        ExtractorsFactory extractors = () -> new Extractor[]{new SubtitleExtractor(parsers.create(format), format)};
        return new ProgressiveMediaSource.Factory(dataSourceFactory, extractors)
                .setLoadOnlySelectedTracks(false)
                .createMediaSource(MediaItem.fromUri(subtitle.uri));
    }

    // 外挂字幕 mime 归一：srt/vtt/ttml 等异形写法映射到官方解析器认的 mime，
    // 无 mime/通用 mime 时按地址后缀判，仍判不出时默认 SubRip
    private static String normalizeSubtitleMime(MediaItem.SubtitleConfiguration subtitle) {
        if (isAssSubtitle(subtitle)) return MimeTypes.TEXT_SSA;
        String mime = subtitle.mimeType == null ? "" : subtitle.mimeType.toLowerCase(java.util.Locale.ROOT).split(";", 2)[0].trim();
        switch (mime) {
            case MimeTypes.APPLICATION_SUBRIP, "application/srt", "text/srt", "text/x-srt" -> {
                return MimeTypes.APPLICATION_SUBRIP;
            }
            case MimeTypes.TEXT_VTT, "application/vtt", "text/webvtt" -> {
                return MimeTypes.TEXT_VTT;
            }
            case MimeTypes.APPLICATION_TTML, "text/ttml" -> {
                return MimeTypes.APPLICATION_TTML;
            }
            case MimeTypes.APPLICATION_MP4VTT, MimeTypes.APPLICATION_MP4CEA608 -> {
                return mime;
            }
            default -> {
            }
        }
        if (!mime.isEmpty() && !mime.equals("application/octet-stream") && !mime.equals("text/plain")) return mime;
        String uri = subtitle.uri == null ? "" : subtitle.uri.toString().toLowerCase(java.util.Locale.ROOT).split("[?#]", 2)[0];
        if (uri.endsWith(".vtt")) return MimeTypes.TEXT_VTT;
        if (uri.endsWith(".ttml") || uri.endsWith(".dfxp") || uri.endsWith(".xml")) return MimeTypes.APPLICATION_TTML;
        return MimeTypes.APPLICATION_SUBRIP;
    }

    // ASS 判定不只认 text/x-ssa 精确匹配：带参数 mime（text/x-ssa; charset=...）、
    // 常见别名 mime 与 .ass/.ssa 后缀（地址带查询/片段或后缀后跟路径段也算）都认
    private static boolean isAssSubtitle(MediaItem.SubtitleConfiguration subtitle) {
        String mime = subtitle.mimeType == null ? "" : subtitle.mimeType.toLowerCase(java.util.Locale.ROOT);
        mime = mime.split(";", 2)[0].trim();
        if (mime.equals(MimeTypes.TEXT_SSA) || mime.equals("application/x-ass") || mime.equals("text/x-ass")
                || mime.equals("application/x-ssa") || mime.equals("application/ass")) return true;
        // 显式 mime 已确知非 ASS 时以 mime 为准，地址后缀不覆盖（通用 mime 除外，靠地址判）
        if (!mime.isEmpty() && !mime.equals("application/octet-stream") && !mime.equals("text/plain")) return false;
        String uri = subtitle.uri == null ? "" : subtitle.uri.toString().toLowerCase(java.util.Locale.ROOT);
        uri = uri.split("[?#]", 2)[0];
        try {
            uri = java.net.URLDecoder.decode(uri, "UTF-8");
        } catch (Exception ignored) {
            // 解码失败按原样判
        }
        if (uri.endsWith(".ass") || uri.endsWith(".ssa")
                || uri.endsWith(".ass.gz") || uri.endsWith(".ssa.gz")) return true;
        // 后缀后跟无扩展名的路径段（如 /sub.ass/extra）才算，目录名含 .ass/ 而文件是别的字幕不算
        int slash = uri.lastIndexOf('/');
        String lastSegment = slash >= 0 ? uri.substring(slash + 1) : uri;
        return !lastSegment.contains(".") && (uri.contains(".ass/") || uri.contains(".ssa/"));
    }

    private MediaSource.Factory createMediaSourceFactory(MediaItem mediaItem) {
        // 原 libass 字幕管线、字幕转录与 MP4 内嵌 ClearKey（setMp4ClearKeys）均依赖定制库，已摘除：
        // 字幕走官方提取/渲染路径，DRM 走 MediaItem.DrmConfiguration 的标准会话管理
        DataSource.Factory dataSourceFactory = createDataSourceFactory(ExoUtil.extractHeaders(mediaItem), ExoUtil.extractAuth(mediaItem));
        return new DefaultMediaSourceFactory(dataSourceFactory, createDefaultExtractorsFactory()).setLoadOnlySelectedTracks(false);
    }

    static DefaultExtractorsFactory createDefaultExtractorsFactory() {
        // 定制版的 setMatroskaExtractorFlagsForHttpSources / FLAG_DEFER_SEEK_FOR_CUES 在官方提取器中不存在，Matroska 走官方默认标志
        return new DefaultExtractorsFactory().setTsExtractorTimestampSearchBytes(TsExtractor.DEFAULT_TIMESTAMP_SEARCH_BYTES * 10);
    }
}

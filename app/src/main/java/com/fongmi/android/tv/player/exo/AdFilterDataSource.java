package com.fongmi.android.tv.player.exo;

import android.net.Uri;

import androidx.annotation.NonNull;
import androidx.annotation.Nullable;
import androidx.media3.common.C;
import androidx.media3.datasource.DataSource;
import androidx.media3.datasource.DataSpec;
import androidx.media3.datasource.TransferListener;

import com.fongmi.android.tv.setting.Setting;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.util.List;
import java.util.Map;

/**
 * 去广告数据层：只拦截 HLS 播放列表请求（URI 带 m3u8 特征、整段读取），
 * 用 {@link M3u8AdFilter} 净化后把新文本喂给播放器；其余请求（切片、DASH、直链文件等）原样直通。
 * 位于缓存层之外：缓存里存的始终是原始列表，开关切换与规则更新下次加载即生效，直播列表每次刷新都会重新净化。
 * getUri 始终返回上游的真实地址，净化文本中的相对 URI 仍按原列表地址解析。
 * 开关为设置里的「去广告」（Setting.isAdblock，默认开），每次 open 时读取，改完即对下个列表生效。
 */
public final class AdFilterDataSource implements DataSource {

    public static final class Factory implements DataSource.Factory {

        private final DataSource.Factory upstream;

        public Factory(DataSource.Factory upstream) {
            this.upstream = upstream;
        }

        @NonNull
        @Override
        public DataSource createDataSource() {
            return new AdFilterDataSource(upstream.createDataSource());
        }
    }

    private static final int MAX_PLAYLIST_BYTES = 32 * 1024 * 1024;

    private final DataSource upstream;
    private byte[] data;
    private int position;
    private Uri uri;

    private AdFilterDataSource(DataSource upstream) {
        this.upstream = upstream;
    }

    @Override
    public void addTransferListener(@NonNull TransferListener transferListener) {
        upstream.addTransferListener(transferListener);
    }

    @Override
    public long open(@NonNull DataSpec spec) throws IOException {
        uri = spec.uri;
        if (!isPlaylistRequest(spec)) return upstream.open(spec);
        long length = upstream.open(spec);
        Uri resolved = upstream.getUri();
        if (resolved != null) uri = resolved;
        byte[] raw = readAll(upstream, length);
        String purified = null;
        try {
            purified = M3u8AdFilter.purify(uri.toString(), new String(raw, java.nio.charset.StandardCharsets.UTF_8));
        } catch (Throwable ignored) {
            // 净化出任何意外都回退原文，不能反过来把能播的列表弄坏
        }
        data = purified == null ? raw : purified.getBytes(java.nio.charset.StandardCharsets.UTF_8);
        position = 0;
        return data.length;
    }

    @Override
    public int read(@NonNull byte[] buffer, int offset, int length) throws IOException {
        if (data == null) return upstream.read(buffer, offset, length);
        if (position >= data.length) return C.RESULT_END_OF_INPUT;
        int count = Math.min(length, data.length - position);
        System.arraycopy(data, position, buffer, offset, count);
        position += count;
        return count;
    }

    @Nullable
    @Override
    public Uri getUri() {
        Uri resolved = upstream.getUri();
        return resolved != null ? resolved : uri;
    }

    @NonNull
    @Override
    public Map<String, List<String>> getResponseHeaders() {
        return upstream.getResponseHeaders();
    }

    @Override
    public void close() throws IOException {
        data = null;
        upstream.close();
    }

    private boolean isPlaylistRequest(DataSpec spec) {
        if (!Setting.isAdblock()) return false;
        if (spec.position != 0 || spec.length != C.LENGTH_UNSET) return false;
        String scheme = spec.uri.getScheme();
        if (!"http".equals(scheme) && !"https".equals(scheme)) return false;
        String uri = spec.uri.toString().toLowerCase(java.util.Locale.ROOT);
        if (!uri.contains("m3u8")) return false;
        // 排除名字里恰好带 m3u8 的媒体切片，避免把切片整段缓冲
        String path = uri;
        int query = path.indexOf('?');
        if (query >= 0) path = path.substring(0, query);
        return !path.endsWith(".ts") && !path.endsWith(".m4s") && !path.endsWith(".mp4") &&
                !path.endsWith(".aac") && !path.endsWith(".mp3") && !path.endsWith(".vtt") && !path.endsWith(".key");
    }

    private byte[] readAll(DataSource source, long length) throws IOException {
        ByteArrayOutputStream output = new ByteArrayOutputStream(length > 0 && length < MAX_PLAYLIST_BYTES ? (int) length : 8192);
        byte[] buffer = new byte[8192];
        while (true) {
            int read = source.read(buffer, 0, buffer.length);
            if (read == C.RESULT_END_OF_INPUT) break;
            output.write(buffer, 0, read);
            if (output.size() > MAX_PLAYLIST_BYTES) break;
        }
        return output.toByteArray();
    }
}

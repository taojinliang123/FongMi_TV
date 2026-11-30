package com.fongmi.android.tv.download;

import com.github.catvod.net.OkHttp;

import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import javax.crypto.Cipher;
import javax.crypto.spec.IvParameterSpec;
import javax.crypto.spec.SecretKeySpec;

import okhttp3.Request;
import okhttp3.Response;
import okhttp3.ResponseBody;

// HLS 下载：拉播放列表 → 4 线程并发下分片（已存在的分片跳过，可断点续传）→ 可选 AES-128 解密 → 按序合并为单个 .ts
public final class HlsDownloader {

    public interface Callback {
        void onProgress(long doneBytes, int doneSegs, int totalSegs);

        boolean isCanceled();
    }

    public static class CanceledException extends IOException {
        public CanceledException() {
            super("canceled");
        }
    }

    private static final Pattern BANDWIDTH = Pattern.compile("BANDWIDTH=(\\d+)");
    private static final Pattern KEY_URI = Pattern.compile("URI=\"([^\"]+)\"");
    private static final Pattern KEY_IV = Pattern.compile("IV=0x([0-9A-Fa-f]+)");

    private HlsDownloader() {
    }

    public static File download(String url, Map<String, String> headers, File workDir, Callback callback) throws Exception {
        String playlist = fetchText(url, headers);
        if (playlist.contains("#EXT-X-STREAM-INF")) {
            url = pickVariant(url, playlist);
            playlist = fetchText(url, headers);
        }
        if (playlist.contains("#EXT-X-MAP")) throw new IOException("fMP4 HLS not supported");
        List<String> segments = new ArrayList<>();
        long sequence = 0;
        String keyUri = null;
        byte[] keyIv = null;
        boolean encrypted = false;
        for (String raw : playlist.split("\n")) {
            String line = raw.trim();
            if (line.startsWith("#EXT-X-MEDIA-SEQUENCE:")) {
                sequence = parseLong(line.substring("#EXT-X-MEDIA-SEQUENCE:".length()), 0);
            } else if (line.startsWith("#EXT-X-KEY:")) {
                if (line.contains("METHOD=NONE")) {
                    encrypted = false;
                    keyUri = null;
                } else if (line.contains("METHOD=AES-128")) {
                    encrypted = true;
                    Matcher uriMatcher = KEY_URI.matcher(line);
                    if (!uriMatcher.find()) throw new IOException("AES key uri missing");
                    keyUri = resolve(url, uriMatcher.group(1));
                    Matcher ivMatcher = KEY_IV.matcher(line);
                    keyIv = ivMatcher.find() ? hexToBytes(ivMatcher.group(1)) : null;
                } else {
                    throw new IOException("unsupported HLS encryption");
                }
            } else if (!line.isEmpty() && !line.startsWith("#")) {
                segments.add(resolve(url, line));
            }
        }
        if (segments.isEmpty()) throw new IOException("no segments in playlist");
        byte[] key = encrypted ? fetchBytes(keyUri, headers) : null;
        if (key != null && key.length != 16) throw new IOException("bad AES key length");
        File segDir = new File(workDir, "segs");
        if (!segDir.exists()) segDir.mkdirs();
        downloadSegments(segments, headers, segDir, key, keyIv, sequence, callback);
        File output = new File(workDir, "merged.ts");
        try (OutputStream out = new FileOutputStream(output)) {
            byte[] buffer = new byte[256 * 1024];
            for (int i = 0; i < segments.size(); i++) {
                if (callback.isCanceled()) throw new CanceledException();
                File seg = new File(segDir, segmentName(i));
                try (InputStream in = new FileInputStream(seg)) {
                    int read;
                    while ((read = in.read(buffer)) != -1) out.write(buffer, 0, read);
                }
            }
            out.flush();
        }
        return output;
    }

    private static void downloadSegments(List<String> segments, Map<String, String> headers, File segDir, byte[] key, byte[] keyIv, long sequence, Callback callback) throws Exception {
        int total = segments.size();
        AtomicInteger done = new AtomicInteger();
        AtomicLong bytes = new AtomicLong();
        for (int i = 0; i < total; i++) {
            File seg = new File(segDir, segmentName(i));
            if (seg.exists() && seg.length() > 0) {
                done.incrementAndGet();
                bytes.addAndGet(seg.length());
            }
        }
        callback.onProgress(bytes.get(), done.get(), total);
        ExecutorService pool = Executors.newFixedThreadPool(4);
        try {
            List<Future<?>> futures = new ArrayList<>();
            for (int i = 0; i < total; i++) {
                File seg = new File(segDir, segmentName(i));
                if (seg.exists() && seg.length() > 0) continue;
                int index = i;
                futures.add(pool.submit(() -> {
                    if (callback.isCanceled()) throw new CanceledException();
                    byte[] data = fetchBytes(segments.get(index), headers);
                    if (key != null) data = decrypt(data, key, keyIv != null ? keyIv : sequenceIv(sequence + index));
                    File tmp = new File(segDir, segmentName(index) + ".tmp");
                    try (OutputStream out = new FileOutputStream(tmp)) {
                        out.write(data);
                    }
                    if (!tmp.renameTo(seg)) throw new IOException("segment write failed");
                    callback.onProgress(bytes.addAndGet(data.length), done.incrementAndGet(), total);
                    return null;
                }));
            }
            for (Future<?> future : futures) {
                try {
                    future.get();
                } catch (Exception e) {
                    if (callback.isCanceled()) throw new CanceledException();
                    Throwable cause = e.getCause() == null ? e : e.getCause();
                    if (cause instanceof Exception exception) throw exception;
                    throw new IOException(cause);
                }
            }
        } finally {
            pool.shutdownNow();
        }
        if (callback.isCanceled()) throw new CanceledException();
    }

    private static String pickVariant(String base, String playlist) {
        String best = null;
        long bestBandwidth = -1;
        String[] lines = playlist.split("\n");
        for (int i = 0; i < lines.length; i++) {
            String line = lines[i].trim();
            if (!line.startsWith("#EXT-X-STREAM-INF")) continue;
            long bandwidth = 0;
            Matcher matcher = BANDWIDTH.matcher(line);
            if (matcher.find()) bandwidth = parseLong(matcher.group(1), 0);
            for (int j = i + 1; j < lines.length; j++) {
                String next = lines[j].trim();
                if (next.isEmpty()) continue;
                if (next.startsWith("#")) break;
                if (bandwidth >= bestBandwidth) {
                    bestBandwidth = bandwidth;
                    best = resolve(base, next);
                }
                break;
            }
        }
        if (best == null) throw new IllegalStateException("no variant in master playlist");
        return best;
    }

    private static String segmentName(int index) {
        return String.format(java.util.Locale.ROOT, "seg_%05d", index);
    }

    private static String resolve(String base, String ref) {
        try {
            return URI.create(base).resolve(ref).toString();
        } catch (Exception e) {
            return ref;
        }
    }

    private static Request request(String url, Map<String, String> headers) {
        Request.Builder builder = new Request.Builder().url(url);
        if (headers != null) for (Map.Entry<String, String> entry : headers.entrySet()) {
            try {
                builder.addHeader(entry.getKey(), entry.getValue());
            } catch (Exception ignored) {
            }
        }
        return builder.build();
    }

    private static String fetchText(String url, Map<String, String> headers) throws IOException {
        try (Response response = OkHttp.client().newCall(request(url, headers)).execute()) {
            ResponseBody body = response.body();
            if (!response.isSuccessful() || body == null) throw new IOException("HTTP " + response.code());
            return new String(body.bytes(), StandardCharsets.UTF_8);
        }
    }

    private static byte[] fetchBytes(String url, Map<String, String> headers) throws IOException {
        try (Response response = OkHttp.client().newCall(request(url, headers)).execute()) {
            ResponseBody body = response.body();
            if (!response.isSuccessful() || body == null) throw new IOException("HTTP " + response.code());
            return body.bytes();
        }
    }

    private static byte[] decrypt(byte[] data, byte[] key, byte[] iv) throws Exception {
        Cipher cipher = Cipher.getInstance("AES/CBC/PKCS5Padding");
        cipher.init(Cipher.DECRYPT_MODE, new SecretKeySpec(key, "AES"), new IvParameterSpec(iv));
        return cipher.doFinal(data);
    }

    private static byte[] sequenceIv(long sequence) {
        byte[] iv = new byte[16];
        for (int i = 15; i >= 8; i--) {
            iv[i] = (byte) (sequence & 0xFF);
            sequence >>= 8;
        }
        return iv;
    }

    private static byte[] hexToBytes(String hex) {
        if (hex.length() % 2 == 1) hex = "0" + hex;
        byte[] out = new byte[hex.length() / 2];
        for (int i = 0; i < out.length; i++) out[i] = (byte) Integer.parseInt(hex.substring(i * 2, i * 2 + 2), 16);
        return out;
    }

    private static long parseLong(String text, long fallback) {
        try {
            return Long.parseLong(text.trim());
        } catch (Exception e) {
            return fallback;
        }
    }
}

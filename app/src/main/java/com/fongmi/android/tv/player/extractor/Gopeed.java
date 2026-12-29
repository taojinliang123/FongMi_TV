package com.fongmi.android.tv.player.extractor;

import android.net.Uri;
import android.system.ErrnoException;
import android.system.Os;
import android.util.Log;

import com.fongmi.android.tv.App;
import com.fongmi.android.tv.R;
import com.fongmi.android.tv.bean.Episode;
import com.fongmi.android.tv.bean.Result;
import com.fongmi.android.tv.exception.ExtractException;
import com.fongmi.android.tv.utils.ResUtil;
import com.fongmi.android.tv.utils.TorrentUrl;
import com.github.catvod.utils.Crypto;
import com.github.catvod.utils.Path;
import com.github.catvod.utils.UriUtil;
import com.gopeed.libgopeed.InvokeResultListener;
import com.gopeed.libgopeed.Libgopeed;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.File;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.RandomAccessFile;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.concurrent.CancellationException;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;

import fi.iki.elonen.NanoHTTPD;
import go.Seq;

/**
 * Gopeed 内核引擎（libgojni）：ed2k/ftp 解析出文件列表（复用 TorrentUrl
 * 选文件机制），选中文件下载到缓存目录并经本地 HTTP 服务 Range 流式播放。
 * 内核常驻不退出，退出播放只删任务；有速度不超时，连续 60 秒无进展放弃。
 */
public class Gopeed implements Source.Extractor {

    private static final String TAG = "TV-Playback";
    private static final Object START_LOCK = new Object();
    private static final AtomicLong REQUEST_ID = new AtomicLong();
    private static volatile boolean started;

    private volatile String taskId;
    private volatile long downloaded;
    private volatile boolean done;
    private volatile String taskError;
    private StreamServer server;
    private File mediaFile;
    private long mediaSize;

    @Override
    public boolean match(Uri uri) {
        String scheme = UriUtil.scheme(uri);
        return "ed2k".equals(scheme) || "ftp".equals(scheme);
    }

    @Override
    public String fetch(Result result) throws Exception {
        return fetch(result, result.getUrl().v());
    }

    @Override
    public String fetch(Result result, String id) throws Exception {
        if (Thread.currentThread().isInterrupted()) throw new CancellationException();
        result.setDirect();
        String url = TorrentUrl.original(result.getUrl().v());
        TorrentUrl selected = TorrentUrl.match(id) ? TorrentUrl.from(id) : null;
        JSONObject resolved = resolve(url);
        JSONObject res = resolved.getJSONObject("res");
        List<Episode> episodes = episodes(url, res);
        if (episodes.isEmpty()) throw new ExtractException(ResUtil.getString(R.string.error_play_url));
        int position = findSelected(episodes, selected);
        episodes.get(position).setSelected(true);
        int fileIndex = TorrentUrl.from(episodes.get(position).getUrl()).index();
        File marker = marker(url);
        if (result.getTorrentFile() == null) {
            marker.getParentFile().mkdirs();
            try (FileOutputStream out = new FileOutputStream(marker)) {
                out.write(url.getBytes(StandardCharsets.UTF_8));
            }
            result.setTorrentFile(marker);
            result.setResolvedEpisodes(episodes);
            return url;
        }
        result.setResolvedEpisodes(List.of());
        JSONObject file = res.getJSONArray("files").getJSONObject(fileIndex);
        return download(url, resolved.optString("id"), fileIndex, file);
    }

    @Override
    public String fetch(String url) throws Exception {
        throw new ExtractException(ResUtil.getString(R.string.error_play_url));
    }

    private File dir(String url) {
        return Path.cache("gopeed/" + Crypto.md5(url));
    }

    private File marker(String url) {
        return new File(dir(url), "source.txt");
    }

    private List<Episode> episodes(String url, JSONObject res) throws Exception {
        JSONArray files = res.getJSONArray("files");
        List<Episode> episodes = new ArrayList<>();
        for (int i = 0; i < files.length(); i++) {
            JSONObject file = files.getJSONObject(i);
            String name = file.optString("name");
            episodes.add(Episode.create(name, formatSize(file.optLong("size")), new TorrentUrl(url, name, i).url()));
        }
        return episodes;
    }

    private int findSelected(List<Episode> episodes, TorrentUrl selected) {
        if (selected == null) return 0;
        for (int i = 0; i < episodes.size(); i++) {
            TorrentUrl item = TorrentUrl.from(episodes.get(i).getUrl());
            if (item.index() == selected.index() && item.name().equals(selected.name())) return i;
        }
        throw new IllegalArgumentException("Gopeed file is no longer available");
    }

    private JSONObject resolve(String url) throws Exception {
        ensureStarted();
        JSONObject body = new JSONObject().put("req", new JSONObject().put("url", url));
        JSONObject data = invoke("POST", "/api/v1/resolve", body).getJSONObject("data");
        Log.i(TAG, "gopeed resolve id=" + data.optString("id") + " files=" + data.getJSONObject("res").getJSONArray("files").length());
        return data;
    }

    private String download(String url, String rid, int fileIndex, JSONObject file) throws Exception {
        stopTask();
        File dir = dir(url);
        dir.mkdirs();
        String name = file.optString("name");
        String path = file.optString("path");
        mediaFile = new File(dir, path.isEmpty() ? name : path + "/" + name);
        mediaSize = file.optLong("size");
        downloaded = 0;
        done = false;
        taskError = null;
        JSONObject opts = new JSONObject()
                .put("path", dir.getAbsolutePath())
                .put("selectFiles", new JSONArray().put(fileIndex));
        JSONObject body = new JSONObject().put("rid", rid).put("opts", opts);
        taskId = invoke("POST", "/api/v1/tasks", body).getString("data");
        Log.i(TAG, "gopeed download start task=" + taskId + " file=" + mediaFile + " size=" + mediaSize);
        awaitFirstData();
        if (server != null) server.stop();
        server = new StreamServer();
        server.start(NanoHTTPD.SOCKET_READ_TIMEOUT, false);
        return "http://127.0.0.1:" + server.getListeningPort() + "/stream";
    }

    // 有速度/有进展不超时；连续 60 秒 downloaded 不涨才放弃
    private void awaitFirstData() throws Exception {
        long lastProgressAt = System.currentTimeMillis();
        long lastDownloaded = -1;
        while (true) {
            if (Thread.currentThread().isInterrupted()) throw new CancellationException();
            JSONObject task = invoke("GET", "/api/v1/tasks/" + taskId, null).getJSONObject("data");
            String status = task.optString("status");
            downloaded = task.optJSONObject("progress") == null ? 0 : task.getJSONObject("progress").optLong("downloaded");
            if ("error".equals(status)) throw new ExtractException(task.optJSONObject("error") == null ? status : task.getJSONObject("error").optString("message", status));
            if ("done".equals(status)) done = true;
            if (downloaded > lastDownloaded) {
                lastDownloaded = downloaded;
                lastProgressAt = System.currentTimeMillis();
            }
            Log.i(TAG, "gopeed diag status=" + status + " downloaded=" + downloaded + "/" + mediaSize);
            if (done || (downloaded > 0 && mediaFile.isFile() && mediaFile.length() > 0)) return;
            if (System.currentTimeMillis() - lastProgressAt > 60_000) throw new ExtractException(ResUtil.getString(R.string.error_play_timeout));
            Thread.sleep(1000);
        }
    }

    private void refreshProgress() {
        String id = taskId;
        if (id == null || done) return;
        try {
            JSONObject task = invoke("GET", "/api/v1/tasks/" + id, null).getJSONObject("data");
            if (task.optJSONObject("progress") != null) downloaded = task.getJSONObject("progress").optLong("downloaded");
            if ("done".equals(task.optString("status"))) done = true;
            if ("error".equals(task.optString("status"))) taskError = task.optJSONObject("error") == null ? "error" : task.getJSONObject("error").optString("message", "error");
        } catch (Exception ignored) {
        }
    }

    private static void ensureStarted() throws Exception {
        if (started) return;
        synchronized (START_LOCK) {
            if (started) return;
            Seq.setContext(App.get());
            File storage = Path.cache("gopeed/storage");
            storage.mkdirs();
            JSONObject cfg = new JSONObject()
                    .put("storageDir", storage.getAbsolutePath())
                    .put("tempDir", Path.cache("gopeed/temp").getAbsolutePath())
                    .put("refreshInterval", 350);
            Libgopeed.start(cfg.toString());
            started = true;
            Log.i(TAG, "gopeed kernel started");
        }
    }

    private static JSONObject invoke(String method, String path, JSONObject body) throws Exception {
        long requestId = REQUEST_ID.incrementAndGet();
        CountDownLatch latch = new CountDownLatch(1);
        String[] payload = new String[1];
        boolean[] success = new boolean[1];
        InvokeResultListener listener = (id, ok, result) -> {
            if (id != requestId) return;
            success[0] = ok;
            payload[0] = result;
            latch.countDown();
        };
        Libgopeed.invokeAsync(method, path, "", body == null ? "" : body.toString(), requestId, listener);
        if (!latch.await(10, TimeUnit.MINUTES)) throw new ExtractException(ResUtil.getString(R.string.error_play_timeout));
        if (!success[0]) throw new ExtractException(payload[0]);
        JSONObject result = new JSONObject(payload[0]);
        if (result.optInt("code") != 0) throw new ExtractException(result.optString("msg"));
        return result;
    }

    private void stopTask() {
        String id = taskId;
        taskId = null;
        if (id == null) return;
        try {
            invoke("DELETE", "/api/v1/tasks/" + id, null);
        } catch (Exception ignored) {
        }
    }

    @Override
    public void stop() {
        stopTask();
        if (server != null) server.stop();
        server = null;
    }

    @Override
    public void exit() {
        stop();
    }

    private static String formatSize(long size) {
        if (size <= 0) return "";
        if (size < 1024) return size + " B";
        if (size < 1024 * 1024) return String.format(Locale.US, "%.1f KB", size / 1024.0);
        if (size < 1024 * 1024 * 1024) return String.format(Locale.US, "%.1f MB", size / 1024.0 / 1024);
        return String.format(Locale.US, "%.2f GB", size / 1024.0 / 1024 / 1024);
    }

    private class StreamServer extends NanoHTTPD {

        StreamServer() {
            super(0);
        }

        @Override
        public Response serve(IHTTPSession session) {
            try {
                long size = mediaSize;
                long start = 0;
                long end = size - 1;
                String range = session.getHeaders().get("range");
                if (range != null && range.startsWith("bytes=")) {
                    String[] parts = range.substring(6).split("-", 2);
                    if (!parts[0].isEmpty()) start = Long.parseLong(parts[0]);
                    if (parts.length > 1 && !parts[1].isEmpty()) end = Math.min(end, Long.parseLong(parts[1]));
                }
                if (start > end) return newFixedLengthResponse(Response.Status.RANGE_NOT_SATISFIABLE, "text/plain", "");
                InputStream stream = new DownloadInputStream(start, end - start + 1);
                Response response = newFixedLengthResponse(range == null ? Response.Status.OK : Response.Status.PARTIAL_CONTENT, "video/mp4", stream, end - start + 1);
                response.addHeader("Accept-Ranges", "bytes");
                if (range != null) response.addHeader("Content-Range", "bytes " + start + "-" + end + "/" + size);
                return response;
            } catch (Exception e) {
                return newFixedLengthResponse(Response.Status.INTERNAL_ERROR, "text/plain", String.valueOf(e.getMessage()));
            }
        }
    }

    private class DownloadInputStream extends InputStream {

        private final RandomAccessFile file;
        private long position;
        private long remaining;
        private long lastRefreshAt;

        DownloadInputStream(long start, long length) throws IOException {
            this.file = new RandomAccessFile(mediaFile, "r");
            this.position = start;
            this.remaining = length;
        }

        @Override
        public int read() throws IOException {
            byte[] one = new byte[1];
            int read = read(one, 0, 1);
            return read < 0 ? -1 : one[0] & 0xff;
        }

        @Override
        public int read(byte[] buffer, int offset, int length) throws IOException {
            if (remaining <= 0) return -1;
            long available = awaitDownloaded(position);
            file.seek(position);
            int read = file.read(buffer, offset, (int) Math.min(Math.min(length, remaining), available));
            if (read < 0) return -1;
            position += read;
            remaining -= read;
            return read;
        }

        /**
         * 等该位置真实已写到盘，返回从 pos 起连续可用字节数。内核 API 没有分块
         * 状态/优先接口（stats 只有 peer/连接），ed2k 乱序下 downloaded 总量口径
         * 会读到零填充，故查文件实际已写区间（SEEK_DATA/SEEK_HOLE 找空洞）；
         * 文件系统不支持或整文件预分配（单区间覆盖全文件但未下完）时回退
         * downloaded 总量口径。有进展不超时，连续 60 秒 downloaded 不涨才放弃。
         */
        private long awaitDownloaded(long pos) throws IOException {
            long lastDownloaded = -1;
            long lastProgressAt = System.currentTimeMillis();
            while (true) {
                if (taskId == null && !done) throw new IOException("Gopeed stopped");
                if (taskError != null) throw new IOException("Gopeed task error: " + taskError);
                if (done) return remaining;
                if (System.currentTimeMillis() - lastRefreshAt > 500) {
                    lastRefreshAt = System.currentTimeMillis();
                    refreshProgress();
                }
                long available = availableAt(pos);
                if (available > 0) return available;
                if (downloaded > lastDownloaded) {
                    lastDownloaded = downloaded;
                    lastProgressAt = System.currentTimeMillis();
                }
                if (System.currentTimeMillis() - lastProgressAt > 60_000) throw new IOException("Gopeed download timeout at " + pos);
                try {
                    Thread.sleep(100);
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                    throw new IOException(e);
                }
            }
        }

        // SEEK_DATA=3 / SEEK_HOLE=4（Linux 值，OsConstants 未暴露）
        private long availableAt(long pos) {
            try {
                long data = Os.lseek(file.getFD(), pos, 3);
                if (data > pos) return 0;
                long hole = Os.lseek(file.getFD(), pos, 4);
                if (hole <= pos) return 0;
                // 单区间覆盖全文件但还没下完 = 预分配零填充，区间不可信，回退总量口径
                if (hole >= mediaSize && downloaded < mediaSize) return downloaded > pos ? downloaded - pos : 0;
                return hole - pos;
            } catch (ErrnoException e) {
                if (e.errno == 6) return 0; // ENXIO：pos 之后无数据
                return downloaded > pos ? downloaded - pos : 0;
            } catch (IOException e) {
                return downloaded > pos ? downloaded - pos : 0;
            }
        }
        @Override
        public void close() throws IOException {
            file.close();
        }
    }
}

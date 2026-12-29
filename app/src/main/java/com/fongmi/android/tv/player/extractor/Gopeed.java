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
import java.nio.file.Files;
import java.nio.file.StandardCopyOption;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.CancellationException;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.BooleanSupplier;

import fi.iki.elonen.NanoHTTPD;
import go.Seq;

/**
 * Gopeed 内核引擎（libgojni）：ed2k/ftp 解析出文件列表（复用 TorrentUrl
 * 选文件机制），选中文件下载到缓存目录并经本地 HTTP 服务 Range 流式播放。
 * 内核常驻不退出，退出播放只删任务；有速度不超时，连续无进展才放弃。
 * 每次解析一个独立 Session（代次标记）：新解析顶掉旧的，旧线程在检查点
 * 自行取消并清理自己的任务，不再共享字段互相删任务。
 */
public class Gopeed implements Source.Extractor {

    private static final String TAG = "TV-Playback";
    private static final Object START_LOCK = new Object();
    private static final AtomicLong REQUEST_ID = new AtomicLong();
    private static volatile boolean started;

    private final AtomicInteger fetchGeneration = new AtomicInteger();
    private volatile Session current;

    /** 一次解析/下载的全部状态，互不共享。 */
    private static final class Session {
        final int generation;
        final AtomicBoolean closed = new AtomicBoolean();
        final AtomicBoolean refreshing = new AtomicBoolean();
        volatile String taskId;
        volatile long downloaded;
        volatile long speed;
        volatile String statsInfo = "";
        volatile boolean done;
        volatile String taskError;
        volatile long lastServeAt = System.currentTimeMillis();
        StreamServer server;
        File mediaFile;
        long mediaSize;

        Session(int generation) {
            this.generation = generation;
        }

        void close() {
            if (!closed.compareAndSet(false, true)) return;
            if (server != null) server.stop();
            server = null;
            String id = taskId;
            taskId = null;
            if (id == null) return;
            try {
                invoke("DELETE", "/api/v1/tasks/" + id, null, () -> false, 5000);
            } catch (Exception ignored) {
            }
        }
    }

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
        Session session = beginSession();
        try {
            result.setDirect();
            String url = TorrentUrl.original(result.getUrl().v());
            TorrentUrl selected = TorrentUrl.match(id) ? TorrentUrl.from(id) : null;
            JSONObject resolved = resolve(session, url);
            checkActive(session);
            JSONObject res = resolved.getJSONObject("res");
            List<Episode> episodes = episodes(url, res);
            if (episodes.isEmpty()) throw new ExtractException(ResUtil.getString(R.string.error_play_url));
            int position = findSelected(episodes, selected);
            episodes.get(position).setSelected(true);
            int fileIndex = TorrentUrl.from(episodes.get(position).getUrl()).index();
            File marker = marker(url);
            if (result.getTorrentFile() == null) {
                writeMarker(marker, url);
                result.setTorrentFile(marker);
                result.setResolvedEpisodes(episodes);
                return url;
            }
            result.setResolvedEpisodes(List.of());
            JSONObject file = res.getJSONArray("files").getJSONObject(fileIndex);
            return download(session, dir(url), resolved.optString("id"), fileIndex, file);
        } catch (Exception e) {
            // 取消/异常统一清理本会话任务与流服务，不留内核里继续下
            session.close();
            if (current == session) current = null;
            throw e;
        }
    }

    @Override
    public String fetch(String url) throws Exception {
        throw new ExtractException(ResUtil.getString(R.string.error_play_url));
    }

    /** 新解析顶掉旧解析：代次递增，旧会话立即清理，旧线程检查点取消。 */
    private Session beginSession() {
        Session session = new Session(fetchGeneration.incrementAndGet());
        Session old;
        synchronized (this) {
            old = current;
            current = session;
        }
        if (old != null) old.close();
        return session;
    }

    private void checkActive(Session session) {
        if (session.closed.get() || session.generation != fetchGeneration.get()
                || Thread.currentThread().isInterrupted()) throw new CancellationException();
    }

    private BooleanSupplier cancelOf(Session session) {
        return () -> session.closed.get() || session.generation != fetchGeneration.get()
                || Thread.currentThread().isInterrupted();
    }

    private File dir(String url) {
        return Path.cache("gopeed/" + Crypto.md5(url));
    }

    private File marker(String url) {
        return new File(dir(url), "source.txt");
    }

    /** marker 原子写：临时文件写完再 rename，并发/崩溃不留半截。 */
    private static void writeMarker(File marker, String url) throws IOException {
        File parent = marker.getParentFile();
        if (parent != null) parent.mkdirs();
        File temp = new File(parent, marker.getName() + ".tmp");
        try (FileOutputStream out = new FileOutputStream(temp)) {
            out.write(url.getBytes(StandardCharsets.UTF_8));
        }
        try {
            Files.move(temp.toPath(), marker.toPath(), StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE);
        } catch (IOException e) {
            Files.move(temp.toPath(), marker.toPath(), StandardCopyOption.REPLACE_EXISTING);
        }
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

    private JSONObject resolve(Session session, String url) throws Exception {
        return resolve(url, cancelOf(session));
    }

    // resolve 无进展信号可查（内核不报连服务器进度），按 torrent 解析口径给
    // 5 分钟上限，卡住不再无限等；等待中可取消（退出/换源立即中断）
    private static JSONObject resolve(String url, BooleanSupplier canceled) throws Exception {
        ensureStarted();
        String scheme = url.contains("://") ? url.substring(0, url.indexOf("://")) : "?";
        Log.i(TAG, "gopeed resolve start scheme=" + scheme);
        long startAt = System.currentTimeMillis();
        JSONObject body = new JSONObject().put("req", new JSONObject().put("url", url));
        JSONObject data = invoke("POST", "/api/v1/resolve", body, canceled, 300_000).getJSONObject("data");
        Log.i(TAG, "gopeed resolve done elapsedMs=" + (System.currentTimeMillis() - startAt));
        Log.i(TAG, "gopeed resolve id=" + data.optString("id") + " files=" + data.getJSONObject("res").getJSONArray("files").length());
        return data;
    }

    private String download(Session session, File dir, String rid, int fileIndex, JSONObject file) throws Exception {
        createTask(session, dir, rid, fileIndex, file, cancelOf(session));
        awaitFirstData(session);
        checkActive(session);
        session.server = new StreamServer(session);
        session.server.start(NanoHTTPD.SOCKET_READ_TIMEOUT, false);
        session.lastServeAt = System.currentTimeMillis();
        return "http://127.0.0.1:" + session.server.getListeningPort() + "/stream";
    }

    private static void createTask(Session session, File dir, String rid, int fileIndex, JSONObject file, BooleanSupplier canceled) throws Exception {
        dir.mkdirs();
        String name = file.optString("name");
        String path = file.optString("path");
        session.mediaFile = new File(dir, path.isEmpty() ? name : path + "/" + name);
        session.mediaSize = file.optLong("size");
        session.downloaded = 0;
        session.done = false;
        session.taskError = null;
        JSONObject opts = new JSONObject()
                .put("path", dir.getAbsolutePath())
                .put("selectFiles", new JSONArray().put(fileIndex));
        JSONObject body = new JSONObject().put("rid", rid).put("opts", opts);
        session.taskId = invoke("POST", "/api/v1/tasks", body, canceled, 0).getString("data");
        Log.i(TAG, "gopeed download start task=" + session.taskId + " file=" + session.mediaFile + " size=" + session.mediaSize);
    }

    // 起播判据：文件头实际区间已写到盘（ed2k 乱序时 downloaded>0 不保证头到了）；
    // 有进展不超时，连续 60 秒 downloaded 与文件长度都不涨才放弃
    private void awaitFirstData(Session session) throws Exception {
        long lastProgressAt = System.currentTimeMillis();
        long lastDownloaded = -1;
        long lastLength = -1;
        while (true) {
            checkActive(session);
            JSONObject task = invoke("GET", "/api/v1/tasks/" + session.taskId, null, cancelOf(session), 0).getJSONObject("data");
            updateFromTask(session, task);
            String status = task.optString("status");
            if ("error".equals(status)) throw new ExtractException(session.taskError == null ? status : session.taskError);
            long length = session.mediaFile.isFile() ? session.mediaFile.length() : 0;
            if (session.downloaded > lastDownloaded || length > lastLength) {
                lastDownloaded = Math.max(lastDownloaded, session.downloaded);
                lastLength = Math.max(lastLength, length);
                lastProgressAt = System.currentTimeMillis();
            }
            fetchStats(session);
            Log.i(TAG, "gopeed diag status=" + status + " downloaded=" + session.downloaded + "/" + session.mediaSize
                    + " speed=" + session.speed + session.statsInfo
                    + " idleSec=" + (System.currentTimeMillis() - lastProgressAt) / 1000);
            if (session.done || headAvailable(session) > 0) return;
            if (System.currentTimeMillis() - lastProgressAt > 60_000) throw new ExtractException(ResUtil.getString(R.string.error_play_timeout));
            Thread.sleep(1000);
        }
    }

    private static void updateFromTask(Session session, JSONObject task) {
        JSONObject progress = task.optJSONObject("progress");
        if (progress != null) {
            session.downloaded = progress.optLong("downloaded");
            session.speed = progress.optLong("speed");
        }
        if ("done".equals(task.optString("status"))) session.done = true;
        if ("error".equals(task.optString("status"))) {
            JSONObject error = task.optJSONObject("error");
            session.taskError = error == null ? "error" : error.optString("message", "error");
        }
        // ftp 等 resolve 时 size 可能为 0，任务里补到就回填
        if (session.mediaSize <= 0) {
            long size = task.optLong("size");
            JSONObject meta = task.optJSONObject("meta");
            JSONObject res = meta == null ? null : meta.optJSONObject("res");
            if (size <= 0 && res != null) size = res.optLong("size");
            if (size > 0) session.mediaSize = size;
        }
    }

    /** 文件头连续可用字节；查不了区间时回退 downloaded 口径。 */
    private static long headAvailable(Session session) {
        if (session.mediaFile == null || !session.mediaFile.isFile() || session.mediaFile.length() == 0) return 0;
        try (RandomAccessFile file = new RandomAccessFile(session.mediaFile, "r")) {
            return availableAt(session, file, 0);
        } catch (IOException e) {
            return session.downloaded > 0 ? session.downloaded : 0;
        }
    }

    // SEEK_DATA=3 / SEEK_HOLE=4（Linux 值，OsConstants 未暴露）
    private static long availableAt(Session session, RandomAccessFile file, long pos) {
        try {
            if (session.done) return Math.max(0, file.length() - pos);
            long data = Os.lseek(file.getFD(), pos, 3);
            if (data > pos) return 0;
            long hole = Os.lseek(file.getFD(), pos, 4);
            if (hole <= pos) return 0;
            long available = hole - pos;
            // 单区间覆盖全文件但还没下完 = 预分配零填充，区间不可信，回退总量口径
            if (session.mediaSize > 0 && hole >= session.mediaSize && session.downloaded < session.mediaSize) {
                return session.downloaded > pos ? session.downloaded - pos : 0;
            }
            // downloaded 总量给可用长度封顶，防区间口径超报读到零填充
            if (session.downloaded > 0) available = Math.min(available, Math.max(0, session.downloaded - pos));
            return available;
        } catch (ErrnoException e) {
            if (e.errno == 6) return 0; // ENXIO：pos 之后无数据
            return session.downloaded > pos ? session.downloaded - pos : 0;
        } catch (IOException e) {
            return session.downloaded > pos ? session.downloaded - pos : 0;
        }
    }

    /**
     * 诊断用 stats：ed2k 有 state/activePeers/totalPeers/downloadRate，
     * ftp 有 connections 数组。ed2k 服务器/Kad 连接状态内核 API 没暴露
     * （只有 peer 来源标记），没速度时靠 peer 数与 state 区分没源/没连上。
     * 失败静默，不影响播放链路。
     */
    private static void fetchStats(Session session) {
        String id = session.taskId;
        if (id == null) return;
        try {
            JSONObject data = invoke("GET", "/api/v1/tasks/" + id + "/stats", null, () -> false, 3000).optJSONObject("data");
            if (data == null) return;
            JSONObject runtime = data.optJSONObject("runtime");
            if (runtime != null && runtime.has("activePeers")) {
                session.statsInfo = " state=" + runtime.optString("state")
                        + " peers=" + runtime.optInt("activePeers") + "/" + runtime.optInt("totalPeers")
                        + " rate=" + runtime.optInt("downloadRate");
                return;
            }
            JSONObject snapshot = data.optJSONObject("snapshot");
            JSONArray connections = runtime != null ? runtime.optJSONArray("connections")
                    : snapshot == null ? null : snapshot.optJSONArray("connections");
            if (connections != null) {
                int active = 0;
                for (int i = 0; i < connections.length(); i++) {
                    JSONObject connection = connections.optJSONObject(i);
                    if (connection != null && !connection.optBoolean("completed") && !connection.optBoolean("failed")) active++;
                }
                session.statsInfo = " connections=" + active + "/" + connections.length();
            }
        } catch (Exception ignored) {
        }
    }

    /** 流线程只触发后台刷新，不同步 invoke 长堵读线程。 */
    private static void refreshProgress(Session session) {
        String id = session.taskId;
        if (id == null || session.done || session.closed.get()) return;
        if (!session.refreshing.compareAndSet(false, true)) return;
        Thread thread = new Thread(() -> {
            try {
                JSONObject task = invoke("GET", "/api/v1/tasks/" + id, null, () -> false, 5000).getJSONObject("data");
                if (id.equals(session.taskId)) {
                    updateFromTask(session, task);
                    fetchStats(session);
                }
            } catch (Exception ignored) {
            } finally {
                session.refreshing.set(false);
            }
        }, "gopeed-refresh");
        thread.setDaemon(true);
        thread.start();
    }

    /** 选 torrent/迅雷+torrent 时应用启动预热内核，第一次播 ed2k/ftp 不付启动时间。 */
    public static void warmUp() {
        Thread thread = new Thread(() -> {
            try {
                ensureStarted();
                Log.i(TAG, "gopeed kernel warmUp done");
            } catch (Exception e) {
                Log.i(TAG, "gopeed kernel warmUp failed " + e);
            }
        }, "gopeed-warmup");
        thread.setDaemon(true);
        thread.start();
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
            awaitReadyAndCleanStale();
        }
    }

    /**
     * 就绪等待 + 清理上个进程残留任务：内核 storage 持久化，进程重启后旧任务
     * 可能自己续下并与新任务写同一目录。首次启动时本进程还没建任何任务，
     * 列出的全是残留，逐个删掉。探活失败不硬拦，resolve 时再暴露真错误。
     */
    private static void awaitReadyAndCleanStale() {
        long deadline = System.currentTimeMillis() + 10_000;
        while (true) {
            try {
                JSONObject result = invoke("GET", "/api/v1/tasks", null, () -> false, 3000);
                JSONArray tasks = taskList(result.opt("data"));
                int cleaned = 0;
                for (int i = 0; tasks != null && i < tasks.length(); i++) {
                    String id = tasks.optJSONObject(i) == null ? "" : tasks.optJSONObject(i).optString("id");
                    if (id.isEmpty()) continue;
                    try {
                        invoke("DELETE", "/api/v1/tasks/" + id, null, () -> false, 5000);
                        cleaned++;
                    } catch (Exception ignored) {
                    }
                }
                Log.i(TAG, "gopeed kernel ready staleCleaned=" + cleaned);
                return;
            } catch (Exception e) {
                if (System.currentTimeMillis() >= deadline) {
                    Log.i(TAG, "gopeed kernel ready probe failed, proceed: " + e.getMessage());
                    return;
                }
                try {
                    Thread.sleep(500);
                } catch (InterruptedException interrupted) {
                    Thread.currentThread().interrupt();
                    return;
                }
            }
        }
    }

    private static JSONArray taskList(Object data) {
        if (data instanceof JSONArray) return (JSONArray) data;
        if (data instanceof JSONObject) {
            JSONObject object = (JSONObject) data;
            if (object.optJSONArray("list") != null) return object.optJSONArray("list");
            if (object.optJSONArray("tasks") != null) return object.optJSONArray("tasks");
        }
        return null;
    }

    private static JSONObject invoke(String method, String path, JSONObject body) throws Exception {
        return invoke(method, path, body, () -> Thread.currentThread().isInterrupted(), 0);
    }

    /**
     * invoke 等待可中断：分片等待并查取消条件，取消即抛 CancellationException
     * 不再干等固定 10 分钟；timeoutMs>0 时才有硬上限（探活/刷新/清理用）。
     * 主链路 timeoutMs=0：有无进展由上层判据管，内核真卡死靠用户退出取消。
     */
    private static JSONObject invoke(String method, String path, JSONObject body, BooleanSupplier canceled, long timeoutMs) throws Exception {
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
        long deadline = timeoutMs > 0 ? System.currentTimeMillis() + timeoutMs : Long.MAX_VALUE;
        while (!latch.await(500, TimeUnit.MILLISECONDS)) {
            if (canceled.getAsBoolean()) throw new CancellationException();
            if (System.currentTimeMillis() >= deadline) throw new ExtractException(ResUtil.getString(R.string.error_play_timeout));
        }
        if (!success[0]) {
            String detail = payload[0] == null || payload[0].isEmpty() ? "no payload" : payload[0];
            throw new ExtractException("Gopeed invoke failed " + method + " " + path + ": " + detail);
        }
        JSONObject result;
        try {
            result = new JSONObject(payload[0]);
        } catch (Exception e) {
            throw new ExtractException("Gopeed invoke bad payload " + method + " " + path + ": " + payload[0]);
        }
        if (result.optInt("code") != 0) {
            String msg = result.optString("msg");
            throw new ExtractException("Gopeed invoke error " + method + " " + path
                    + " code=" + result.optInt("code") + (msg.isEmpty() ? "" : " msg=" + msg));
        }
        return result;
    }

    @Override
    public void stop() {
        fetchGeneration.incrementAndGet();
        Session session = current;
        current = null;
        if (session != null) session.close();
    }

    @Override
    public void exit() {
        stop();
    }

    /** 内置整片下载（下载管理）：ed2k/ftp 解析后下最大文件整片到 workDir。 */
    public static File downloadWhole(String url, File workDir, Torrent.DownloadCallback callback) throws Exception {
        BooleanSupplier canceled = () -> callback.isCanceled() || Thread.currentThread().isInterrupted();
        JSONObject resolved = resolve(url, canceled);
        JSONObject res = resolved.getJSONObject("res");
        JSONArray files = res.getJSONArray("files");
        int index = 0;
        for (int i = 0; i < files.length(); i++) {
            if (files.getJSONObject(i).optLong("size") > files.getJSONObject(index).optLong("size")) index = i;
        }
        JSONObject file = files.getJSONObject(index);
        Session session = new Session(0);
        try {
            createTask(session, workDir, resolved.optString("id"), index, file, canceled);
            long lastProgressAt = System.currentTimeMillis();
            long lastDownloaded = -1;
            long lastAt = System.currentTimeMillis();
            long lastBytes = 0;
            long lastDiagAt = 0;
            while (true) {
                if (canceled.getAsBoolean()) throw new CancellationException();
                JSONObject task = invoke("GET", "/api/v1/tasks/" + session.taskId, null, canceled, 0).getJSONObject("data");
                updateFromTask(session, task);
                if (session.taskError != null) throw new ExtractException(session.taskError);
                long now = System.currentTimeMillis();
                long speed = now > lastAt ? (session.downloaded - lastBytes) * 1000 / (now - lastAt) : 0;
                lastAt = now;
                lastBytes = session.downloaded;
                callback.onProgress(session.mediaSize, session.downloaded, Math.max(0, speed));
                if (now - lastDiagAt >= 5000) {
                    lastDiagAt = now;
                    fetchStats(session);
                    Log.i(TAG, "gopeed diag phase=downloadWhole downloaded=" + session.downloaded + "/" + session.mediaSize
                            + " speed=" + Math.max(0, speed) + session.statsInfo);
                }
                if (session.done) break;
                if (session.downloaded > lastDownloaded) {
                    lastDownloaded = session.downloaded;
                    lastProgressAt = now;
                }
                // 整片下载容忍更久：连续 300 秒无进展才放弃
                if (now - lastProgressAt > 300_000) throw new ExtractException(ResUtil.getString(R.string.error_play_timeout));
                Thread.sleep(500);
            }
            if (!session.mediaFile.isFile()) throw new ExtractException(ResUtil.getString(R.string.error_play_url));
            Log.i(TAG, "gopeed downloadWhole done file=" + session.mediaFile.getName());
            // 下完不删任务记录：DELETE 是否连文件一起删未真机确认，成品先保住；
            // 残留记录下次进程启动时统一清理
            return session.mediaFile;
        } catch (Exception e) {
            // 暂停/删除/失败：删任务停下载，保留已下文件供继续时同目录续传
            session.close();
            throw e;
        }
    }

    /** 外置下载（1DM）用的本地流：解析后交 127.0.0.1 HTTP 地址，不交 ed2k/ftp 链接本身。 */
    public static final class ExternalStream {
        public final String url;
        public final String fileName;

        ExternalStream(String url, String fileName) {
            this.url = url;
            this.fileName = fileName;
        }
    }

    // 外置下载期间保活：实例静态持有，1DM 下完/长时间无请求后清理
    private static final Map<String, Gopeed> EXTERNAL_STREAMS = new ConcurrentHashMap<>();

    public static ExternalStream openExternalStream(String url) throws Exception {
        Gopeed gopeed = new Gopeed();
        Session session = gopeed.beginSession();
        try {
            JSONObject resolved = gopeed.resolve(session, url);
            JSONObject res = resolved.getJSONObject("res");
            JSONArray files = res.getJSONArray("files");
            int index = 0;
            for (int i = 0; i < files.length(); i++) {
                if (files.getJSONObject(i).optLong("size") > files.getJSONObject(index).optLong("size")) index = i;
            }
            JSONObject file = files.getJSONObject(index);
            String stream = gopeed.download(session, gopeed.dir(url), resolved.optString("id"), index, file);
            Gopeed old = EXTERNAL_STREAMS.put(url, gopeed);
            if (old != null && old != gopeed) old.stop();
            gopeed.watchExternalStream(url, session);
            Log.i(TAG, "gopeed externalStream open url=" + stream + " file=" + file.optString("name"));
            return new ExternalStream(stream, file.optString("name"));
        } catch (Exception e) {
            session.close();
            throw e;
        }
    }

    public static void closeExternalStream(String url) {
        Gopeed gopeed = EXTERNAL_STREAMS.remove(url);
        if (gopeed != null) gopeed.stop();
    }

    // 清理时机：文件下完且流服务 60 秒无请求（1DM 已下完），或 30 分钟无请求（1DM 取消/未开始）
    private void watchExternalStream(String url, Session session) {
        Thread thread = new Thread(() -> {
            while (EXTERNAL_STREAMS.get(url) == this && !session.closed.get()) {
                try {
                    Thread.sleep(10000);
                } catch (InterruptedException e) {
                    return;
                }
                refreshProgress(session);
                long idle = System.currentTimeMillis() - session.lastServeAt;
                if ((session.done && idle > 60000) || idle > 1800000) {
                    Log.i(TAG, "gopeed externalStream close done=" + session.done + " idleMs=" + idle);
                    closeExternalStream(url);
                    return;
                }
            }
        }, "gopeed-external-stream");
        thread.setDaemon(true);
        thread.start();
    }

    private static String formatSize(long size) {
        if (size <= 0) return "";
        if (size < 1024) return size + " B";
        if (size < 1024 * 1024) return String.format(Locale.US, "%.1f KB", size / 1024.0);
        if (size < 1024 * 1024 * 1024) return String.format(Locale.US, "%.1f MB", size / 1024.0 / 1024);
        return String.format(Locale.US, "%.2f GB", size / 1024.0 / 1024 / 1024);
    }

    private static class StreamServer extends NanoHTTPD {

        private final Session session;

        StreamServer(Session session) {
            super(0);
            this.session = session;
        }

        @Override
        public Response serve(IHTTPSession http) {
            session.lastServeAt = System.currentTimeMillis();
            try {
                long size = session.mediaSize;
                long start = 0;
                long end = size - 1;
                String range = http.getHeaders().get("range");
                if (range != null && range.startsWith("bytes=")) {
                    String[] parts = range.substring(6).split("-", 2);
                    if (!parts[0].isEmpty()) start = Long.parseLong(parts[0]);
                    if (parts.length > 1 && !parts[1].isEmpty()) end = size > 0 ? Math.min(end, Long.parseLong(parts[1])) : Long.parseLong(parts[1]);
                }
                if (size > 0 && start > end) return newFixedLengthResponse(Response.Status.RANGE_NOT_SATISFIABLE, "text/plain", "");
                // ftp 等 size 未知（0）：chunked 流，读到任务 done 且文件读完为止
                long length = size > 0 ? end - start + 1 : (range != null && end >= start ? end - start + 1 : Long.MAX_VALUE - start);
                InputStream stream = new DownloadInputStream(session, start, length);
                Response response = size > 0 || length != Long.MAX_VALUE - start
                        ? newFixedLengthResponse(range == null ? Response.Status.OK : Response.Status.PARTIAL_CONTENT, "video/mp4", stream, length)
                        : newChunkedResponse(Response.Status.OK, "video/mp4", stream);
                response.addHeader("Accept-Ranges", "bytes");
                if (range != null && size > 0) response.addHeader("Content-Range", "bytes " + start + "-" + end + "/" + size);
                return response;
            } catch (Exception e) {
                return newFixedLengthResponse(Response.Status.INTERNAL_ERROR, "text/plain", String.valueOf(e.getMessage()));
            }
        }
    }

    private static class DownloadInputStream extends InputStream {

        private final Session session;
        private final RandomAccessFile file;
        private long position;
        private long remaining;
        private long lastRefreshAt;
        private long lastDiagAt;

        DownloadInputStream(Session session, long start, long length) throws IOException {
            this.session = session;
            this.file = new RandomAccessFile(session.mediaFile, "r");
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
            if (available <= 0) return -1;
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
         * 文件系统不支持或整文件预分配时回退 downloaded 总量口径。
         * 有进展不超时，连续 60 秒 downloaded 不涨才放弃；任务 done 且读完返回 0。
         */
        private long awaitDownloaded(long pos) throws IOException {
            long lastDownloaded = -1;
            long lastProgressAt = System.currentTimeMillis();
            while (true) {
                if (session.closed.get() || (session.taskId == null && !session.done)) throw new IOException("Gopeed stopped");
                if (session.taskError != null) throw new IOException("Gopeed task error: " + session.taskError);
                if (System.currentTimeMillis() - lastRefreshAt > 500) {
                    lastRefreshAt = System.currentTimeMillis();
                    refreshProgress(session);
                }
                long available = availableAt(session, file, pos);
                if (available > 0) return available;
                if (System.currentTimeMillis() - lastDiagAt >= 5000) {
                    lastDiagAt = System.currentTimeMillis();
                    Log.i(TAG, "gopeed diag phase=stream pos=" + pos + " downloaded=" + session.downloaded + "/" + session.mediaSize
                            + " speed=" + session.speed + session.statsInfo
                            + " idleSec=" + (System.currentTimeMillis() - lastProgressAt) / 1000);
                }
                if (session.done) return 0;
                if (session.downloaded > lastDownloaded) {
                    lastDownloaded = session.downloaded;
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

        @Override
        public void close() throws IOException {
            file.close();
        }
    }
}

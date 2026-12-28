package com.fongmi.android.tv.player.extractor;

import android.net.Uri;
import android.util.Log;

import com.fongmi.android.tv.R;
import com.fongmi.android.tv.bean.Episode;
import com.fongmi.android.tv.bean.Result;
import com.fongmi.android.tv.exception.ExtractException;
import com.fongmi.android.tv.utils.ResUtil;
import com.fongmi.android.tv.utils.TorrentUrl;
import com.github.catvod.utils.Crypto;
import com.github.catvod.utils.Path;
import com.github.catvod.utils.UriUtil;

import org.libtorrent4j.AddTorrentParams;
import org.libtorrent4j.AlertListener;
import org.libtorrent4j.AnnounceEntry;
import org.libtorrent4j.alerts.Alert;
import org.libtorrent4j.alerts.AlertType;
import org.libtorrent4j.alerts.ListenFailedAlert;
import org.libtorrent4j.alerts.ListenSucceededAlert;
import org.libtorrent4j.FileStorage;
import org.libtorrent4j.Priority;
import org.libtorrent4j.Sha1Hash;
import org.libtorrent4j.SessionManager;
import org.libtorrent4j.SessionParams;
import org.libtorrent4j.SettingsPack;
import org.libtorrent4j.swig.settings_pack;
import org.libtorrent4j.TorrentHandle;
import org.libtorrent4j.TorrentInfo;
import org.libtorrent4j.TorrentStatus;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.IOException;
import java.io.InputStream;
import java.io.RandomAccessFile;
import java.nio.file.Files;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.concurrent.CancellationException;

import fi.iki.elonen.NanoHTTPD;
import okhttp3.OkHttpClient;
import okhttp3.Request;
import okhttp3.Response;

/**
 * torrent 引擎（libtorrent4j）：磁力/.torrent 解析出文件列表（复用 Thunder 的
 * TorrentUrl 选文件机制），选中文件顺序下载并经本地 HTTP 服务 Range 流式播放。
 */
public class Torrent implements Source.Extractor {

    private static final String TAG = "TV-Playback";
    /** 订阅 tracker 分批轮询：每批 300 条，间隔 10 秒，轮询不停直到全部加完。 */
    private static final int TRACKER_BATCH = 300;
    private static final long TRACKER_BATCH_INTERVAL_MS = 10000;

    // session 常驻复用：退出播放只停任务不停 session，DHT 持续热着（内存/电量代价：
    // 一个监听端口 + DHT 周期维护，选 torrent/迅雷+torrent 时才启动）
    private static SessionManager session;
    private static volatile boolean sessionReady;
    private volatile int diagGeneration;
    private volatile int trackerGeneration;
    private volatile int fetchGeneration;
    private TorrentHandle handle;
    private StreamServer server;
    private File mediaFile;
    private long mediaOffset;
    private long mediaSize;
    private int pieceLength;

    @Override
    public boolean match(Uri uri) {
        return "magnet".equals(UriUtil.scheme(uri)) || Thunder.Parser.isTorrent(uri.toString());
    }

    @Override
    public String fetch(Result result) throws Exception {
        return fetch(result, result.getUrl().v());
    }

    @Override
    public String fetch(Result result, String id) throws Exception {
        // 同一时刻只允许一个磁力解析：新解析取消旧的（重试/自动换源不再并发轮询）
        int generation = ++fetchGeneration;
        if (Thread.currentThread().isInterrupted()) throw new CancellationException();
        result.setDirect();
        String url = TorrentUrl.original(result.getUrl().v());
        TorrentUrl selected = TorrentUrl.match(id) ? TorrentUrl.from(id) : null;
        File cached = result.getTorrentFile();
        TorrentInfo info = readInfo(url, cached, generation);
        List<Episode> episodes = episodes(url, info);
        if (episodes.isEmpty()) throw new ExtractException(ResUtil.getString(R.string.error_play_url));
        int position = findSelected(episodes, selected);
        episodes.get(position).setSelected(true);
        if (cached == null || !cached.isFile()) {
            result.setTorrentFile(torrentFile(url));
            result.setResolvedEpisodes(episodes);
            return url;
        }
        result.setResolvedEpisodes(List.of());
        return download(url, info, position);
    }

    @Override
    public String fetch(String url) throws Exception {
        throw new ExtractException(ResUtil.getString(R.string.error_play_url));
    }

    private File dir(String url) {
        return Path.cache("torrent/" + Crypto.md5(url));
    }

    private File torrentFile(String url) {
        return new File(dir(url), "source.torrent");
    }

    private TorrentInfo readInfo(String url, File cached, int generation) throws Exception {
        if (cached != null && cached.isFile()) return new TorrentInfo(cached);
        File dir = dir(url);
        dir.mkdirs();
        File torrent = torrentFile(url);
        if ("magnet".equals(UriUtil.scheme(url))) {
            awaitSessionReady(generation);
            return fetchMagnetHandle(url, dir, torrent, generation);
        } else if (url.startsWith("http")) {
            try (Response response = new OkHttpClient().newCall(new Request.Builder().url(url).build()).execute()) {
                if (!response.isSuccessful() || response.body() == null) throw new ExtractException(ResUtil.getString(R.string.error_play_url));
                Files.write(torrent.toPath(), response.body().bytes());
            }
        } else {
            try (InputStream input = Path.open(UriUtil.uri(url), "Unable to open torrent file")) {
                Files.copy(input, torrent.toPath(), java.nio.file.StandardCopyOption.REPLACE_EXISTING);
            }
        }
        return new TorrentInfo(torrent);
    }

    private List<Episode> episodes(String url, TorrentInfo info) {
        FileStorage files = info.files();
        List<Episode> episodes = new ArrayList<>();
        for (int i = 0; i < files.numFiles(); i++) {
            if (files.padFileAt(i)) continue;
            String name = files.fileName(i);
            episodes.add(Episode.create(name, formatSize(files.fileSize(i)), new TorrentUrl(url, name, i).url()));
        }
        return episodes;
    }

    private int findSelected(List<Episode> episodes, TorrentUrl selected) {
        if (selected == null) return 0;
        for (int i = 0; i < episodes.size(); i++) {
            TorrentUrl item = TorrentUrl.from(episodes.get(i).getUrl());
            if (item.index() == selected.index() && item.name().equals(selected.name())) return i;
        }
        throw new IllegalArgumentException("Torrent file is no longer available");
    }

    private String formatSize(long size) {
        if (size >= 1L << 30) return String.format(Locale.ROOT, "%.2f GB", size / (double) (1L << 30));
        if (size >= 1L << 20) return String.format(Locale.ROOT, "%.1f MB", size / (double) (1L << 20));
        return String.format(Locale.ROOT, "%.1f KB", size / 1024.0);
    }

    /** 应用启动预热（仅选 torrent/迅雷+torrent 时由 App 调用），DHT 提前热起来。 */
    public static void warmUp() {
        Thread thread = new Thread(() -> {
            try {
                new Torrent().session();
                Log.i(TAG, "torrent session warmUp done dhtNodes=" + session.dhtNodes() + " listen=" + session.listenEndpoints());
            } catch (RuntimeException e) {
                Log.i(TAG, "torrent session warmUp failed " + e);
            }
        }, "torrent-warmup");
        thread.setDaemon(true);
        thread.start();
    }

    private synchronized SessionManager session() {
        if (session == null) {
            // 设置先组好再 start(SessionParams)：start 后再 applySettings 稀疏包
            // 会让监听/DHT 在默认设置下先起一遍，真机出现 listen=[] dhtRunning=false
            SettingsPack pack = new SettingsPack();
            pack.setEnableDht(true);
            pack.setEnableLsd(true);
            pack.setBoolean(settings_pack.bool_types.enable_upnp.swigValue(), true);
            pack.setBoolean(settings_pack.bool_types.enable_natpmp.swigValue(), true);
            pack.listenInterfaces("0.0.0.0:6881,[::]:6881");
            pack.setDhtBootstrapNodes("router.bittorrent.com:6881,router.utorrent.com:6881,dht.transmissionbt.com:6881,dht.aelitis.com:6881,router.bitcomet.com:6881");
            session = new SessionManager();
            session.addListener(new AlertListener() {
                @Override
                public int[] types() {
                    return new int[]{AlertType.LISTEN_FAILED.swig(), AlertType.LISTEN_SUCCEEDED.swig()};
                }

                @Override
                public void alert(Alert<?> alert) {
                    if (alert instanceof ListenFailedAlert failed) {
                        Log.i(TAG, "torrent listen failed interface=" + failed.listenInterface() + " address=" + failed.address()
                                + " port=" + failed.port() + " socket=" + failed.socketType() + " op=" + failed.operation()
                                + " error=" + failed.error());
                    } else if (alert instanceof ListenSucceededAlert succeeded) {
                        Log.i(TAG, "torrent listen succeeded address=" + succeeded.address() + " port=" + succeeded.port()
                                + " socket=" + succeeded.socketType());
                    }
                }
            });
            session.start(new SessionParams(pack));
            SettingsPack applied = session.settings();
            Log.i(TAG, "torrent session start dht=" + applied.isEnableDht() + " lsd=" + applied.isEnableLsd()
                    + " upnp=" + applied.getBoolean(settings_pack.bool_types.enable_upnp.swigValue())
                    + " natpmp=" + applied.getBoolean(settings_pack.bool_types.enable_natpmp.swigValue())
                    + " listenInterfaces=" + applied.listenInterfaces()
                    + " dhtRunning=" + session.isDhtRunning() + " listen=" + session.listenEndpoints());
        }
        return session;
    }

    /** 等监听或 DHT 节点任一就绪再解析/下载；30 秒超时也继续（tracker 还能工作），只等第一次。 */
    private void awaitSessionReady() throws Exception {
        awaitSessionReady(fetchGeneration);
    }

    private void awaitSessionReady(int generation) throws Exception {
        if (sessionReady) return;
        SessionManager current = session();
        long start = System.currentTimeMillis();
        boolean ready = false;
        while (System.currentTimeMillis() - start < 30000) {
            if (Thread.currentThread().isInterrupted() || generation != fetchGeneration) throw new CancellationException();
            if (!current.listenEndpoints().isEmpty() || current.dhtNodes() > 0) {
                ready = true;
                break;
            }
            Thread.sleep(200);
        }
        sessionReady = true;
        Log.i(TAG, "torrent session ready=" + ready + " waitedMs=" + (System.currentTimeMillis() - start)
                + " listen=" + current.listenEndpoints() + " dhtRunning=" + current.isDhtRunning()
                + " dhtNodes=" + current.dhtNodes());
    }

    private String download(String url, TorrentInfo info, int index) throws Exception {
        File dir = dir(url);
        FileStorage files = info.files();
        Priority[] priorities = Priority.array(Priority.IGNORE, files.numFiles());
        priorities[index] = Priority.TOP_PRIORITY;
        // 解析阶段的 handle 直接复用（peer/tracker 都热着），不销毁重加
        boolean reuse = handle != null && session != null && info.infoHash().equals(handle.infoHash());
        int subTrackers;
        if (reuse) {
            diagGeneration++;
            if (server != null) server.stop();
            server = null;
            handle.prioritizeFiles(priorities);
            handle.resume();
            subTrackers = -1;
        } else {
            stop();
            awaitSessionReady();
            session().download(info, dir, null, priorities, null, null);
            handle = session().find(info.infoHash());
            if (handle == null) throw new ExtractException(ResUtil.getString(R.string.error_play_url));
            subTrackers = addTrackers(handle, "download");
        }
        Log.i(TAG, "torrent download start infohash=" + info.infoHash().toHex() + " name=" + info.name()
                + " file=" + index + "/" + files.numFiles() + " size=" + files.fileSize(index)
                + " trackers=" + handle.trackers().size() + " subTrackers=" + subTrackers);
        startDiagnostics(handle);
        int firstPiece = files.pieceIndexAtFile(index);
        int lastPiece = files.lastPieceIndexAtFile(index);
        handle.setSequentialRange(firstPiece, lastPiece);
        handle.setPieceDeadline(firstPiece, 0);
        mediaFile = new File(dir, files.filePath(index));
        mediaOffset = files.fileOffset(index);
        mediaSize = files.fileSize(index);
        pieceLength = info.pieceLength();
        waitProgress(handle);
        server = new StreamServer();
        server.start(NanoHTTPD.SOCKET_READ_TIMEOUT, false);
        return "http://127.0.0.1:" + server.getListeningPort() + "/stream";
    }

    /**
     * 磁力解析（非阻塞，像 Gopeed/anacrolix）：磁力直接 add 进常驻 session 拿 handle，
     * tracker 按批轮询加入并发 announce，DHT/PEX 同时找 peer；轮询 status 等元数据。
     * 有进展（peer/listPeers 增长、速度、已下载增长）不超时，连续 120 秒无进展放弃
     * （解析比下载放宽：冷门种子 peer 出现慢）。拿到元数据后文件先全 IGNORE，
     * handle 保留给选文件后的下载复用。
     */
    private TorrentInfo fetchMagnetHandle(String url, File dir, File torrent, int generation) throws Exception {
        Sha1Hash hash = AddTorrentParams.parseMagnetUri(url).getInfoHashes().getBest();
        TorrentHandle target = session().find(hash);
        if (target == null) {
            if (handle != null && session != null) session.remove(handle);
            handle = null;
            session().download(url, dir, null);
            for (int i = 0; i < 50 && target == null; i++) {
                if (Thread.currentThread().isInterrupted() || generation != fetchGeneration) throw new CancellationException();
                target = session().find(hash);
                if (target == null) Thread.sleep(100);
            }
            if (target == null) throw new ExtractException(ResUtil.getString(R.string.error_play_url));
        }
        handle = target;
        int subTrackers = addTrackers(target, "fetchMagnet");
        Log.i(TAG, "torrent fetchMagnet start subTrackers=" + subTrackers + " magnet=" + url);
        startDiagnostics(target);
        int idle = 0;
        int lastPeers = -1, lastListPeers = -1;
        long lastDone = -1;
        for (int tick = 0; ; tick++) {
            if (Thread.currentThread().isInterrupted() || generation != fetchGeneration || handle != target) {
                Log.i(TAG, "torrent fetchMagnet stop reason=cancelled");
                throw new CancellationException();
            }
            TorrentStatus status = target.status();
            if (status.hasMetadata()) break;
            if (status.errorCode() != null && status.errorCode().isError()) throw new ExtractException(status.errorCode().getMessage());
            boolean progress = status.numPeers() > lastPeers || status.listPeers() > lastListPeers
                    || status.downloadRate() > 0 || status.totalDone() > lastDone;
            idle = progress ? 0 : idle + 1;
            lastPeers = Math.max(lastPeers, status.numPeers());
            lastListPeers = Math.max(lastListPeers, status.listPeers());
            lastDone = Math.max(lastDone, status.totalDone());
            if (tick % 20 == 0) Log.i(TAG, "torrent fetchMagnet wait peers=" + status.numPeers()
                    + " listPeers=" + status.listPeers() + " rate=" + status.downloadRate()
                    + " state=" + status.state() + " idleSec=" + idle / 2
                    + " dhtNodes=" + session().dhtNodes());
            if (idle >= 240) {
                Log.i(TAG, "torrent fetchMagnet stop reason=noProgress peers=" + status.numPeers()
                        + " listPeers=" + status.listPeers() + " state=" + status.state());
                if (session != null) session.remove(target);
                if (handle == target) handle = null;
                throw new ExtractException(ResUtil.getString(R.string.error_play_timeout));
            }
            Thread.sleep(500);
        }
        TorrentInfo info = target.torrentFile();
        if (info == null || !info.isValid()) throw new ExtractException(ResUtil.getString(R.string.error_play_url));
        target.prioritizeFiles(Priority.array(Priority.IGNORE, info.files().numFiles()));
        writeTorrentFile(info, torrent);
        Log.i(TAG, "torrent fetchMagnet done name=" + info.name() + " files=" + info.files().numFiles());
        return info;
    }

    /** info section 原始字节拼回 .torrent 落盘，供后续选文件走缓存。 */
    private void writeTorrentFile(TorrentInfo info, File torrent) throws IOException {
        org.libtorrent4j.swig.byte_span section = info.swig().get_info_section();
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        out.write("d4:info".getBytes(java.nio.charset.StandardCharsets.US_ASCII));
        for (long i = 0; i < section.size(); i++) out.write(section.at(i));
        out.write('e');
        Files.write(torrent.toPath(), out.toByteArray());
    }

    /**
     * Tracker 订阅分批轮询加入（见 TrackerSubs）：先加第一批 300 条，之后每 10 秒
     * 加下一批 300 条，有 peer/速度也不停，直到全部加完；已加的 tracker 保留不撤。
     * stop/exit/换 handle 时轮询线程停。返回订阅 tracker 总条数。
     */
    private int addTrackers(TorrentHandle target, String phase) {
        List<String> trackers = TrackerSubs.trackers();
        int generation = ++trackerGeneration;
        int first = Math.min(trackers.size(), TRACKER_BATCH);
        addTrackerBatch(target, trackers, 0, first);
        int batches = Math.max(1, (trackers.size() + TRACKER_BATCH - 1) / TRACKER_BATCH);
        Log.i(TAG, "torrent trackerBatch phase=" + phase + " batch=1/" + batches
                + " added=" + first + " total=" + trackers.size());
        if (first < trackers.size()) {
            Thread thread = new Thread(() -> pollTrackerBatches(target, trackers, generation, phase), "torrent-trackers");
            thread.setDaemon(true);
            thread.start();
        }
        return trackers.size();
    }

    private void pollTrackerBatches(TorrentHandle target, List<String> trackers, int generation, String phase) {
        int batches = (trackers.size() + TRACKER_BATCH - 1) / TRACKER_BATCH;
        for (int batch = 2; batch <= batches; batch++) {
            try {
                Thread.sleep(TRACKER_BATCH_INTERVAL_MS);
            } catch (InterruptedException e) {
                return;
            }
            if (generation != trackerGeneration || handle != target) {
                Log.i(TAG, "torrent trackerBatch stop phase=" + phase + " reason=stopped batch=" + batch);
                return;
            }
            int from = (batch - 1) * TRACKER_BATCH;
            int to = Math.min(trackers.size(), batch * TRACKER_BATCH);
            addTrackerBatch(target, trackers, from, to);
            Log.i(TAG, "torrent trackerBatch phase=" + phase + " batch=" + batch + "/" + batches
                    + " added=" + to + " total=" + trackers.size());
        }
        Log.i(TAG, "torrent trackerBatch stop phase=" + phase + " reason=allBatches batches=" + batches);
    }

    private void addTrackerBatch(TorrentHandle target, List<String> trackers, int from, int to) {
        for (int i = from; i < to; i++) {
            try {
                target.addTracker(new AnnounceEntry(trackers.get(i)));
            } catch (RuntimeException ignored) {
            }
        }
    }

    /** 下载诊断：每 5 秒一行 peer/速度/tracker/DHT 状态，stop/exit 或换 handle 时停。 */
    private void startDiagnostics(TorrentHandle target) {
        int generation = ++diagGeneration;
        Thread thread = new Thread(() -> {
            while (generation == diagGeneration && handle == target) {
                try {
                    TorrentStatus status = target.status();
                    int working = 0, fails = 0, updating = 0;
                    for (AnnounceEntry entry : target.trackers()) {
                        try {
                            org.libtorrent4j.AnnounceInfohash v1 = entry.endpoints().isEmpty() ? null : entry.endpoints().get(0).infohashV1();
                            if (v1 == null) continue;
                            if (v1.isWorking()) working++;
                            if (v1.fails() > 0) fails++;
                            if (v1.updating()) updating++;
                        } catch (RuntimeException ignored) {
                        }
                    }
                    SessionManager current = session;
                    Log.i(TAG, "torrent diag state=" + status.state() + " peers=" + status.numPeers() + " seeds=" + status.numSeeds()
                            + " listPeers=" + status.listPeers() + " connectCandidates=" + status.connectCandidates()
                            + " rate=" + status.downloadRate() + " done=" + status.totalDone()
                            + " trackers working=" + working + " fails=" + fails + " updating=" + updating + "/" + target.trackers().size()
                            + " currentTracker=" + status.currentTracker()
                            + " dhtNodes=" + (current == null ? -1 : current.dhtNodes())
                            + " dhtRunning=" + (current != null && current.isDhtRunning()));
                } catch (RuntimeException e) {
                    Log.i(TAG, "torrent diag error=" + e);
                    return;
                }
                try {
                    Thread.sleep(5000);
                } catch (InterruptedException e) {
                    return;
                }
            }
        }, "torrent-diag");
        thread.setDaemon(true);
        thread.start();
    }

    private void waitProgress(TorrentHandle handle) throws Exception {
        // 有下载速度/进度增长就不超时；连续 60 秒无进展才放弃（与迅雷一致）
        long lastDone = -1;
        for (int idle = 0; idle < 600; ) {
            if (Thread.currentThread().isInterrupted() || this.handle != handle) throw new CancellationException();
            TorrentStatus status = handle.status();
            if (status.errorCode() != null && status.errorCode().isError()) throw new ExtractException(status.errorCode().getMessage());
            if (status.totalDone() > 0) {
                Log.i(TAG, "torrent firstProgress done=" + status.totalDone() + " rate=" + status.downloadRate() + " peers=" + status.numPeers());
                return;
            }
            if (status.downloadRate() > 0 || status.totalDone() > lastDone) idle = 0;
            else idle++;
            lastDone = Math.max(lastDone, status.totalDone());
            Thread.sleep(100);
        }
        TorrentStatus status = handle.status();
        Log.i(TAG, "torrent waitProgress timeout peers=" + status.numPeers() + " listPeers=" + status.listPeers()
                + " rate=" + status.downloadRate() + " state=" + status.state() + " currentTracker=" + status.currentTracker());
        throw new ExtractException(ResUtil.getString(R.string.error_play_timeout));
    }

    @Override
    public synchronized void stop() {
        // 退出/切集停解析；download 内部调用时当前线程就是解析线程，不打断自己
        fetchGeneration++;
        diagGeneration++;
        trackerGeneration++;
        if (server != null) server.stop();
        server = null;
        if (handle != null && session != null) session.remove(handle);
        handle = null;
    }

    @Override
    public synchronized void exit() {
        // 只停任务，session 常驻保 DHT 热度；进程退出随之销毁
        stop();
    }

    /** 本地 HTTP 流：Range 请求，未下载到的分片阻塞等待并提升截止优先级。 */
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
                InputStream stream = new PieceInputStream(start, end - start + 1);
                Response response = newFixedLengthResponse(range == null ? Response.Status.OK : Response.Status.PARTIAL_CONTENT, "video/mp4", stream, end - start + 1);
                response.addHeader("Accept-Ranges", "bytes");
                if (range != null) response.addHeader("Content-Range", "bytes " + start + "-" + end + "/" + size);
                return response;
            } catch (Exception e) {
                return newFixedLengthResponse(Response.Status.INTERNAL_ERROR, "text/plain", String.valueOf(e.getMessage()));
            }
        }

    }

    private class PieceInputStream extends InputStream {

        private final RandomAccessFile file;
        private long position;
        private long remaining;

        PieceInputStream(long start, long length) throws IOException {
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
            awaitPiece(position);
            file.seek(position);
            int read = file.read(buffer, offset, (int) Math.min(length, remaining));
            if (read < 0) return -1;
            position += read;
            remaining -= read;
            return read;
        }

        private void awaitPiece(long pos) throws IOException {
            TorrentHandle current = handle;
            if (current == null || pieceLength <= 0) return;
            int piece = (int) ((mediaOffset + pos) / pieceLength);
            current.setPieceDeadline(piece, 0);
            for (int i = 0; i < 600 && !current.havePiece(piece); i++) {
                if (handle != current) throw new IOException("Torrent stopped");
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

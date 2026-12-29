package com.fongmi.android.tv.player.extractor;

import android.net.Uri;
import android.util.Log;

import com.fongmi.android.tv.R;
import com.fongmi.android.tv.bean.Episode;
import com.fongmi.android.tv.bean.Result;
import com.fongmi.android.tv.exception.ExtractException;
import com.fongmi.android.tv.setting.MagnetSetting;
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
import org.libtorrent4j.alerts.PeerBanAlert;
import org.libtorrent4j.alerts.PeerBlockedAlert;
import org.libtorrent4j.alerts.PeerConnectAlert;
import org.libtorrent4j.alerts.PeerDisconnectedAlert;
import org.libtorrent4j.alerts.PeerErrorAlert;
import org.libtorrent4j.alerts.PeerSnubbedAlert;
import org.libtorrent4j.alerts.PeerUnsnubbedAlert;
import org.libtorrent4j.FileStorage;
import org.libtorrent4j.Priority;
import org.libtorrent4j.Sha1Hash;
import org.libtorrent4j.SessionManager;
import org.libtorrent4j.SessionParams;
import org.libtorrent4j.SettingsPack;
import org.libtorrent4j.swig.settings_pack;
import org.libtorrent4j.swig.torrent_flags_t;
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
import java.util.Collections;
import java.util.Set;
import java.util.WeakHashMap;
import java.util.concurrent.CancellationException;
import java.util.concurrent.atomic.AtomicInteger;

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

    // session 常驻复用：退出播放只停任务不停 session，DHT 持续热着（内存/电量代价：
    // 一个监听端口 + DHT 周期维护，选 torrent/迅雷+torrent 时才启动）
    private static final Object SESSION_LOCK = new Object();
    private static final Set<TorrentHandle> TRACKERS_ADDED = Collections.synchronizedSet(Collections.newSetFromMap(new WeakHashMap<>()));
    private static volatile SessionManager session;
    // handle 互斥登记：播放（含外置流）与整片下载共用同一 handle 时互相让行，
    // 下载不 clear 播放窗口、不 remove 播放中 handle，播放不掐停下载
    private static final Object HANDLE_LOCK = new Object();
    private static final java.util.Map<Sha1Hash, Torrent> PLAYBACK_HANDLES = new java.util.HashMap<>();
    private static final java.util.Map<Sha1Hash, Integer> WHOLE_DOWNLOADS = new java.util.HashMap<>();
    // handle 引用计数：播放/外置流/整片下载/流线程各持一份，归零才 session.remove。
    // 重试/自动换源的 stop() 删 handle 时流线程还在 awaitPiece 读它，真机
    // invalid torrent handle + Torrent stopped 把重试也拖成 NETWORK_CONNECTION_FAILED
    private static final java.util.Map<Sha1Hash, Integer> HANDLE_REFS = new java.util.HashMap<>();
    private Sha1Hash playbackRefHash;
    // 流线程正在等的分片：窗口重设（探尾 moov/多路 Range）不许把它们 IGNORE 掉
    private final java.util.Map<Integer, Integer> activePieces = new java.util.HashMap<>();
    private static volatile boolean sessionReady;
    // peer 连接计数（diag 打总量，断开原因逐条打日志定位连不上/掉线）
    private static final AtomicInteger PEER_CONNECTS = new AtomicInteger();
    private static final AtomicInteger PEER_DISCONNECTS = new AtomicInteger();
    private static volatile String appliedParams;
    private final AtomicInteger diagGeneration = new AtomicInteger();
    private final AtomicInteger fetchGeneration = new AtomicInteger();
    private volatile TorrentHandle handle;
    private StreamServer server;
    private File mediaFile;
    private long mediaOffset;
    private long mediaSize;
    private int pieceLength;
    private int firstPiece;
    private int lastPiece;
    private int deadlineWindowStart = -1;
    private long deadlineWindowAt;
    private volatile long lastServeAt;

    // 分片 deadline 窗口（像迅雷/Gopeed 的流式优先）：播放位置起 16 片设阶梯
    // 截止时间，当前片最紧、后续每片 +500ms，引擎集中带宽先下窗口内分片；
    // seek 到窗口外时 clearPieceDeadlines 重设窗口
    private static final int DEADLINE_STEP_MS = 500;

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
        int generation = fetchGeneration.incrementAndGet();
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
        // episodes 过滤了 padding 文件，position 不是文件下标；真实下标在 TorrentUrl 里
        int fileIndex = TorrentUrl.from(episodes.get(position).getUrl()).index();
        if (cached == null || !cached.isFile()) {
            result.setTorrentFile(torrentFile(url));
            result.setResolvedEpisodes(episodes);
            return url;
        }
        result.setResolvedEpisodes(List.of());
        return download(url, info, fileIndex);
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
                SessionManager current = new Torrent().session();
                Log.i(TAG, "torrent session warmUp done dhtNodes=" + current.dhtNodes() + " listen=" + current.listenEndpoints());
            } catch (RuntimeException e) {
                Log.i(TAG, "torrent session warmUp failed " + e);
            }
        }, "torrent-warmup");
        thread.setDaemon(true);
        thread.start();
    }

    private SessionManager session() {
        SessionManager current = session;
        if (current != null) {
            applyParamsIfChanged(current);
            return current;
        }
        synchronized (SESSION_LOCK) {
            if (session != null) return session;
            // 设置先组好再 start(SessionParams)：start 后再 applySettings 稀疏包
            // 会让监听/DHT 在默认设置下先起一遍，真机出现 listen=[] dhtRunning=false
            SettingsPack pack = new SettingsPack();
            pack.setEnableDht(true);
            pack.setEnableLsd(true);
            pack.setBoolean(settings_pack.bool_types.enable_upnp.swigValue(), true);
            pack.setBoolean(settings_pack.bool_types.enable_natpmp.swigValue(), true);
            // tracker 全 announce：announce_to_all_trackers 同 tier 全部并行 +
            // announce_to_all_tiers 每 tier 一个。只开后者时 tier 是 uint8 上限 255，
            // 3687 条最多 announce 256 条；两者都开才是真全部（默认都 false 时
            // 只 announce 一个，第一个只给几个 peer 就卡住，真机 peers=0/listPeers=2）
            pack.setBoolean(settings_pack.bool_types.announce_to_all_trackers.swigValue(), true);
            pack.setBoolean(settings_pack.bool_types.announce_to_all_tiers.swigValue(), true);
            // 3687 条全 announce 的突发压力：HTTP announce 并发限 100（UDP 无对应
            // 设置，靠 tracker 自身超时收敛），避免 DNS/HTTP 连接风暴堵死网络
            pack.setInteger(settings_pack.int_types.max_concurrent_http_announces.swigValue(), MagnetSetting.getHttpAnnounces());
            pack.setInteger(settings_pack.int_types.connections_limit.swigValue(), MagnetSetting.getConnections());
            pack.setInteger(settings_pack.int_types.download_rate_limit.swigValue(), MagnetSetting.getDownloadLimitKb() * 1024);
            // peer 连接显式对齐 qBittorrent/anacrolix 默认并放宽重试：真机元数据/
            // tracker/DHT 都正常但 peers 掉 0、listPeers 有候选连不上。加密
            // pe_enabled(1)=加密优先明文兜底、allowed_enc_level both(3)、
            // prefer_rc4 防运营商识别限速；uTP+TCP 双开（默认本就开，写死防
            // 稀疏包/版本差异）；同 IP 多连接允许（小 swarm 多 peer 同 NAT 出口
            // 时默认拒绝会把候选全挡掉）；连接尝试 30->100/s、重连间隔
            // 60->15s、连接超时 15->10s，死 peer 快速轮换不占候选位；
            // unchoke 槽 8->16，上传互惠换下载 unchoke
            pack.setBoolean(settings_pack.bool_types.enable_outgoing_utp.swigValue(), true);
            pack.setBoolean(settings_pack.bool_types.enable_incoming_utp.swigValue(), true);
            pack.setBoolean(settings_pack.bool_types.enable_outgoing_tcp.swigValue(), true);
            pack.setBoolean(settings_pack.bool_types.enable_incoming_tcp.swigValue(), true);
            pack.setBoolean(settings_pack.bool_types.prefer_rc4.swigValue(), true);
            pack.setBoolean(settings_pack.bool_types.allow_multiple_connections_per_ip.swigValue(), true);
            pack.setInteger(settings_pack.int_types.out_enc_policy.swigValue(), 1);
            pack.setInteger(settings_pack.int_types.in_enc_policy.swigValue(), 1);
            pack.setInteger(settings_pack.int_types.allowed_enc_level.swigValue(), 3);
            pack.setInteger(settings_pack.int_types.connection_speed.swigValue(), 100);
            pack.setInteger(settings_pack.int_types.min_reconnect_time.swigValue(), 15);
            pack.setInteger(settings_pack.int_types.peer_connect_timeout.swigValue(), 10);
            pack.setInteger(settings_pack.int_types.unchoke_slots_limit.swigValue(), 16);
            // 随机端口、只 IPv4：固定 6881 可能被占，用户网络 IPv6 坏死时 [::]
            // 监听失败拖垮整个 listen/DHT（真机 listen=[] dhtNodes=0）
            pack.listenInterfaces("0.0.0.0:0");
            pack.setDhtBootstrapNodes("router.bittorrent.com:6881,router.utorrent.com:6881,dht.transmissionbt.com:6881,dht.aelitis.com:6881,router.bitcomet.com:6881");
            SessionManager created = new SessionManager();
            created.addListener(new AlertListener() {
                @Override
                public int[] types() {
                    return new int[]{AlertType.LISTEN_FAILED.swig(), AlertType.LISTEN_SUCCEEDED.swig(),
                            AlertType.PEER_CONNECT.swig(), AlertType.PEER_DISCONNECTED.swig(),
                            AlertType.PEER_ERROR.swig(), AlertType.PEER_SNUBBED.swig(),
                            AlertType.PEER_UNSNUBBED.swig(), AlertType.PEER_BAN.swig(),
                            AlertType.PEER_BLOCKED.swig()};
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
                    } else if (alert instanceof PeerConnectAlert) {
                        PEER_CONNECTS.incrementAndGet();
                    } else if (alert instanceof PeerDisconnectedAlert disconnected) {
                        PEER_DISCONNECTS.incrementAndGet();
                        Log.i(TAG, "torrent peerDisconnected endpoint=" + disconnected.endpoint()
                                + " socket=" + disconnected.socketType() + " reason=" + disconnected.reason()
                                + " op=" + disconnected.operation() + " error=" + disconnected.error());
                    } else if (alert instanceof PeerErrorAlert peerError) {
                        Log.i(TAG, "torrent peerError endpoint=" + peerError.endpoint()
                                + " op=" + peerError.operation() + " error=" + peerError.error());
                    } else if (alert instanceof PeerSnubbedAlert snubbed) {
                        Log.i(TAG, "torrent peerSnubbed endpoint=" + snubbed.endpoint());
                    } else if (alert instanceof PeerUnsnubbedAlert unsnubbed) {
                        Log.i(TAG, "torrent peerUnsnubbed endpoint=" + unsnubbed.endpoint());
                    } else if (alert instanceof PeerBanAlert ban) {
                        Log.i(TAG, "torrent peerBan endpoint=" + ban.endpoint());
                    } else if (alert instanceof PeerBlockedAlert blocked) {
                        Log.i(TAG, "torrent peerBlocked reason=" + blocked.reason());
                    }
                }
            });
            // start 抛错时不赋值，下次调用可重试，不留半成品 session
            created.start(new SessionParams(pack));
            session = created;
            appliedParams = paramsKey();
            SettingsPack applied = created.settings();
            Log.i(TAG, "torrent session start dht=" + applied.isEnableDht() + " lsd=" + applied.isEnableLsd()
                    + " upnp=" + applied.getBoolean(settings_pack.bool_types.enable_upnp.swigValue())
                    + " natpmp=" + applied.getBoolean(settings_pack.bool_types.enable_natpmp.swigValue())
                    + " announceAllTrackers=" + applied.getBoolean(settings_pack.bool_types.announce_to_all_trackers.swigValue())
                    + " announceAllTiers=" + applied.getBoolean(settings_pack.bool_types.announce_to_all_tiers.swigValue())
                    + " maxConcurrentHttpAnnounces=" + applied.getInteger(settings_pack.int_types.max_concurrent_http_announces.swigValue())
                    + " connectionsLimit=" + applied.getInteger(settings_pack.int_types.connections_limit.swigValue())
                    + " downloadRateLimit=" + applied.getInteger(settings_pack.int_types.download_rate_limit.swigValue())
                    + " outUtp=" + applied.getBoolean(settings_pack.bool_types.enable_outgoing_utp.swigValue())
                    + " outTcp=" + applied.getBoolean(settings_pack.bool_types.enable_outgoing_tcp.swigValue())
                    + " preferRc4=" + applied.getBoolean(settings_pack.bool_types.prefer_rc4.swigValue())
                    + " outEnc=" + applied.getInteger(settings_pack.int_types.out_enc_policy.swigValue())
                    + " inEnc=" + applied.getInteger(settings_pack.int_types.in_enc_policy.swigValue())
                    + " connSpeed=" + applied.getInteger(settings_pack.int_types.connection_speed.swigValue())
                    + " minReconnect=" + applied.getInteger(settings_pack.int_types.min_reconnect_time.swigValue())
                    + " unchokeSlots=" + applied.getInteger(settings_pack.int_types.unchoke_slots_limit.swigValue())
                    + " listenInterfaces=" + applied.listenInterfaces()
                    + " dhtRunning=" + created.isDhtRunning() + " listen=" + created.listenEndpoints());
            return created;
        }
    }

    private static String paramsKey() {
        return MagnetSetting.getHttpAnnounces() + "/" + MagnetSetting.getConnections() + "/" + MagnetSetting.getDownloadLimitKb();
    }

    /** 展开设置改了 announce 并发/连接数/下载限速时，运行中 session 热应用（窗口/超时参数每次使用时现读）。 */
    private static void applyParamsIfChanged(SessionManager current) {
        String key = paramsKey();
        if (key.equals(appliedParams)) return;
        synchronized (SESSION_LOCK) {
            if (key.equals(appliedParams)) return;
            try {
                SettingsPack pack = current.settings();
                pack.setInteger(settings_pack.int_types.max_concurrent_http_announces.swigValue(), MagnetSetting.getHttpAnnounces());
                pack.setInteger(settings_pack.int_types.connections_limit.swigValue(), MagnetSetting.getConnections());
                pack.setInteger(settings_pack.int_types.download_rate_limit.swigValue(), MagnetSetting.getDownloadLimitKb() * 1024);
                current.applySettings(pack);
                appliedParams = key;
                Log.i(TAG, "torrent session params applied " + key);
            } catch (RuntimeException e) {
                Log.i(TAG, "torrent session params apply failed " + e);
            }
        }
    }

    /** 等监听或 DHT 节点任一就绪再解析/下载；30 秒超时也继续（tracker 还能工作），只等第一次。 */
    private void awaitSessionReady() throws Exception {
        awaitSessionReady(fetchGeneration.get());
    }

    private void awaitSessionReady(int generation) throws Exception {
        if (sessionReady) return;
        SessionManager current = session();
        long start = System.currentTimeMillis();
        boolean ready = false;
        while (System.currentTimeMillis() - start < 30000) {
            if (Thread.currentThread().isInterrupted() || generation != fetchGeneration.get()) throw new CancellationException();
            if (!current.listenEndpoints().isEmpty() || current.dhtNodes() > 0) {
                ready = true;
                break;
            }
            Thread.sleep(200);
        }
        // 超时不置 ready：下次解析再等（监听/DHT 可能后来才起来）
        if (ready) sessionReady = true;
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
        // 整片下载共用同一 handle 时只抬选中文件，不 IGNORE 其它文件掐停下载
        boolean sharing = isWholeDownloading(info.infoHash());
        int subTrackers;
        if (reuse) {
            diagGeneration.incrementAndGet();
            if (server != null) server.stop();
            server = null;
            if (sharing) handle.filePriority(index, Priority.TOP_PRIORITY);
            else handle.prioritizeFiles(priorities);
            handle.resume();
            // 解析阶段订阅为空没加成时这里补加（已加过会自跳过）
            subTrackers = addTrackers(handle, "download");
        } else {
            stop();
            awaitSessionReady();
            session().download(info, dir, null, sharing ? null : priorities, null, new torrent_flags_t());
            handle = session().find(info.infoHash());
            if (handle != null && sharing) handle.filePriority(index, Priority.TOP_PRIORITY);
            if (handle == null) throw new ExtractException(ResUtil.getString(R.string.error_play_url));
            subTrackers = addTrackers(handle, "download");
        }
        synchronized (HANDLE_LOCK) {
            PLAYBACK_HANDLES.put(info.infoHash(), this);
        }
        if (playbackRefHash == null || !playbackRefHash.equals(info.infoHash())) {
            if (playbackRefHash != null) releaseHandle(playbackRefHash, null);
            playbackRefHash = info.infoHash();
            acquireHandle(playbackRefHash);
        }
        Log.i(TAG, "torrent download start infohash=" + info.infoHash().toHex() + " name=" + info.name()
                + " file=" + index + "/" + files.numFiles() + " size=" + files.fileSize(index)
                + " trackers=" + handle.trackers().size() + " subTrackers=" + subTrackers);
        startDiagnostics(handle);
        firstPiece = files.pieceIndexAtFile(index);
        lastPiece = files.lastPieceIndexAtFile(index);
        deadlineWindowStart = -1;
        applyDeadlineWindow(handle, firstPiece);
        mediaFile = new File(dir, files.filePath(index));
        mediaOffset = files.fileOffset(index);
        mediaSize = files.fileSize(index);
        pieceLength = info.pieceLength();
        waitProgress(handle, firstPiece);
        server = new StreamServer();
        server.start(NanoHTTPD.SOCKET_READ_TIMEOUT, false);
        return "http://127.0.0.1:" + server.getListeningPort() + "/stream";
    }

    /**
     * 磁力解析（非阻塞，像 Gopeed/anacrolix）：磁力直接 add 进常驻 session 拿 handle，
     * tracker 一次全加并发 announce，DHT/PEX 同时找 peer；轮询 status 等元数据。
     * 有进展（peer/listPeers 增长、速度、已下载增长）不超时，连续 300 秒无进展放弃
     * （解析比下载放宽：冷门种子 peer 出现慢）。拿到元数据后文件先全 IGNORE，
     * handle 保留给选文件后的下载复用。
     */
    private TorrentInfo fetchMagnetHandle(String url, File dir, File torrent, int generation) throws Exception {
        Sha1Hash hash = AddTorrentParams.parseMagnetUri(url).getInfoHashes().getBest();
        TorrentHandle target = session().find(hash);
        boolean preExisting = target != null;
        try {
            if (target == null) {
                if (handle != null && session != null && !isWholeDownloading(handle.infoHash())) {
                    // 旧 handle 还有流线程/播放引用时不删，引用归零时 releaseHandle 删
                    if (playbackRefHash != null && playbackRefHash.equals(handle.infoHash())) {
                        releaseHandle(playbackRefHash, handle);
                        playbackRefHash = null;
                    } else {
                        removeIfUnreferenced(handle.infoHash(), handle);
                    }
                }
                handle = null;
                session().download(url, dir, new torrent_flags_t());
                for (int i = 0; i < 50 && target == null; i++) {
                    if (Thread.currentThread().isInterrupted() || generation != fetchGeneration.get()) throw new CancellationException();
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
                if (Thread.currentThread().isInterrupted() || generation != fetchGeneration.get() || handle != target) {
                    Log.i(TAG, "torrent fetchMagnet stop reason=cancelled interrupted=" + Thread.currentThread().isInterrupted()
                            + " generation=" + generation + "/" + fetchGeneration.get() + " handleSame=" + (handle == target));
                    throw new CancellationException();
                }
                TorrentStatus status = target.status();
                if (status.hasMetadata()) break;
                if (status.errorCode() != null && status.errorCode().isError()) throw new ExtractException(status.errorCode().getMessage());
                // 无进展按窗口变化判断：与上一采样比（掉下去再涨回来也算进展）；
                // 单纯 rate>0 不续命，要 peer/listPeers 增长或已下载增长
                boolean progress = status.numPeers() > lastPeers || status.listPeers() > lastListPeers
                        || status.totalDone() > lastDone;
                idle = progress ? 0 : idle + 1;
                lastPeers = status.numPeers();
                lastListPeers = status.listPeers();
                lastDone = status.totalDone();
                if (tick % 20 == 0) Log.i(TAG, "torrent fetchMagnet wait peers=" + status.numPeers()
                        + " listPeers=" + status.listPeers() + " rate=" + status.downloadRate()
                        + " state=" + status.state() + " idleSec=" + idle / 2
                        + " dhtNodes=" + session().dhtNodes());
                if (idle >= MagnetSetting.getParseIdleMinutes() * 120) {
                    Log.i(TAG, "torrent fetchMagnet stop reason=noProgress peers=" + status.numPeers()
                            + " listPeers=" + status.listPeers() + " state=" + status.state());
                    throw new ExtractException(ResUtil.getString(R.string.error_play_timeout));
                }
                Thread.sleep(500);
            }
            TorrentInfo info = target.torrentFile();
            if (info == null || !info.isValid()) throw new ExtractException(ResUtil.getString(R.string.error_play_url));
            if (!isWholeDownloading(hash)) target.prioritizeFiles(Priority.array(Priority.IGNORE, info.files().numFiles()));
            writeTorrentFile(info, torrent);
            Log.i(TAG, "torrent fetchMagnet done name=" + info.name() + " files=" + info.files().numFiles());
            return info;
        } catch (Exception | Error e) {
            // 取消/异常统一清理本次新建的 handle 与诊断线程；此前成功解析的复用 handle 保留
            if (!preExisting) {
                TorrentHandle orphan = target != null ? target : (session == null ? null : session.find(hash));
                if (orphan != null && !isWholeDownloading(hash)) {
                    removeIfUnreferenced(hash, orphan);
                }
                if (handle == target || handle == orphan) {
                    diagGeneration.incrementAndGet();
                    handle = null;
                }
            }
            throw e;
        }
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
     * Tracker 订阅一次全加（见 TrackerSubs）：自定义优先顺序保留，全部 addTracker
     * 后并发 announce，不分批轮询。返回订阅 tracker 总条数。
     */
    private int addTrackers(TorrentHandle target, String phase) {
        if (TRACKERS_ADDED.contains(target)) {
            Log.i(TAG, "torrent trackers phase=" + phase + " skipped alreadyAdded total=" + target.trackers().size());
            return 0;
        }
        List<String> trackers = TrackerSubs.trackers();
        if (trackers.isEmpty()) {
            // 订阅为空不标记：订阅后来有了（后台刷新/改设置）还能在下次
            // fetch/download/downloadWhole 时补加，不被一次空订阅堵死
            Log.i(TAG, "torrent trackers phase=" + phase + " skipped emptySubs");
            return 0;
        }
        // 同一 handle 只加一次：重试/复用时重复全量 addTracker 会让 announce 翻倍
        synchronized (TRACKERS_ADDED) {
            if (!TRACKERS_ADDED.add(target)) {
                Log.i(TAG, "torrent trackers phase=" + phase + " skipped alreadyAdded total=" + target.trackers().size());
                return 0;
            }
        }
        int added = 0;
        for (int i = 0; i < trackers.size(); i++) {
            try {
                AnnounceEntry entry = new AnnounceEntry(trackers.get(i));
                // tier 从 1 起递增、钳到 255（tier 是 uint8，超了原生层回绕到
                // 0 会和磁力自带 tr= 同 tier 竞争）；announce_to_all_trackers
                // 已保证同 tier 也全部并行，tier 只剩排序意义
                entry.tier((short) Math.min(i + 1, 255));
                target.addTracker(entry);
                added++;
            } catch (RuntimeException ignored) {
            }
        }
        // addTracker 后立即 announce：不 force 的话复用 handle 补加要等下个
        // announce 周期才生效
        try {
            target.forceReannounce();
        } catch (RuntimeException ignored) {
        }
        Log.i(TAG, "torrent trackers phase=" + phase + " added=" + added + " total=" + trackers.size());
        return trackers.size();
    }

    /** 下载诊断：每 5 秒一行 peer/速度/tracker/DHT 状态，stop/exit 或换 handle 时停。 */
    private void startDiagnostics(TorrentHandle target) {
        int generation = diagGeneration.incrementAndGet();
        Thread thread = new Thread(() -> {
            while (generation == diagGeneration.get() && handle == target) {
                try {
                    TorrentStatus status = target.status();
                    // handle 刚 add 时 status 可能为 null：跳过这一轮继续重试，
                    // 不能让诊断线程死掉（没速度时全靠它看 working/fails）
                    if (status != null) {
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
                            + " rate=" + status.downloadRate() + " upRate=" + status.uploadRate()
                            + " connects=" + PEER_CONNECTS.get() + "/" + PEER_DISCONNECTS.get()
                            + " wanted=" + status.totalWantedDone() + "/" + status.totalWanted()
                            + " done=" + status.totalDone()
                            + " trackers working=" + working + " fails=" + fails + " updating=" + updating + "/" + target.trackers().size()
                            + " currentTracker=" + status.currentTracker()
                            + " dhtNodes=" + (current == null ? -1 : current.dhtNodes())
                            + " dhtRunning=" + (current != null && current.isDhtRunning()));
                    }
                } catch (RuntimeException | Error e) {
                    // 诊断出错不退出（Error 也接）：下一轮继续，stop/换 handle 靠循环条件停
                    Log.i(TAG, "torrent diag error=" + e);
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

    /**
     * 给 startPiece 起的窗口分片设阶梯 deadline：窗口内 TOP_PRIORITY，窗口后
     * 2 倍窗口片数 LOW 预读带，其余 IGNORE。预读带必须 wanted：窗口外全
     * IGNORE 时 wanted 只剩窗口内未下几片，peer 没有这几片就 not-interested
     * 断开、种子也因无需求被 close_redundant 关掉，真机 peers 掉 0 而
     * Gopeed 整文件 wanted 能保持连接。预读带低优先级不抢 deadline 带宽，
     * 暂停下完窗口+预读带就停，不整片下；seek 时窗口跟过去。
     * 整片下载共用同一 handle 时不 IGNORE 窗口外分片，下载照常整片下、播放靠
     * deadline 优先。已下载的分片跳过 deadline。
     */
    private synchronized void applyDeadlineWindow(TorrentHandle target, int startPiece) {
        if (target == null) return;
        int start = Math.max(firstPiece, Math.min(startPiece, lastPiece));
        try {
            target.clearPieceDeadlines();
            boolean sharing = isWholeDownloading(target.infoHash());
            int window = MagnetSetting.getWindowPieces();
            for (int piece = firstPiece; piece <= lastPiece; piece++) {
                boolean inWindow = piece >= start && piece < start + window;
                boolean inReadahead = piece >= start + window && piece < start + window * 3;
                boolean active;
                synchronized (activePieces) {
                    active = activePieces.containsKey(piece);
                }
                if (inWindow || active) target.piecePriority(piece, Priority.TOP_PRIORITY);
                else if (inReadahead) target.piecePriority(piece, Priority.LOW);
                else if (!sharing) target.piecePriority(piece, Priority.IGNORE);
            }
            for (int i = 0; i < MagnetSetting.getWindowPieces() && start + i <= lastPiece; i++) {
                if (!target.havePiece(start + i)) target.setPieceDeadline(start + i, i * DEADLINE_STEP_MS);
            }
            deadlineWindowStart = start;
            deadlineWindowAt = System.currentTimeMillis();
            Log.i(TAG, "torrent deadlineWindow start=" + start + " pieces=" + Math.min(window, lastPiece - start + 1)
                    + " readahead=" + Math.max(0, Math.min(window * 2, lastPiece - start - window + 1)) + " sharing=" + sharing);
        } catch (RuntimeException ignored) {
        }
    }

    /** 整片下载是否在用同一 handle（downloadWhole 注册，见下方互斥登记）。 */
    private static boolean isWholeDownloading(Sha1Hash hash) {
        synchronized (HANDLE_LOCK) {
            return WHOLE_DOWNLOADS.containsKey(hash);
        }
    }

    private static void acquireHandle(Sha1Hash hash) {
        if (hash == null) return;
        synchronized (HANDLE_LOCK) {
            HANDLE_REFS.merge(hash, 1, Integer::sum);
        }
    }

    /** 释放一份引用；归零才真正 remove（整片下载在用时同样靠计数保住）。 */
    private static void releaseHandle(Sha1Hash hash, TorrentHandle target) {
        if (hash == null) return;
        boolean remove;
        synchronized (HANDLE_LOCK) {
            Integer count = HANDLE_REFS.get(hash);
            if (count == null) return;
            if (count > 1) {
                HANDLE_REFS.put(hash, count - 1);
                remove = false;
            } else {
                HANDLE_REFS.remove(hash);
                remove = true;
            }
        }
        if (remove && target != null && session != null) {
            TRACKERS_ADDED.remove(target);
            try {
                session.remove(target);
            } catch (RuntimeException ignored) {
            }
            Log.i(TAG, "torrent handle removed hash=" + hash.toHex());
        }
    }

    /** 无引用时才 remove（解析清理旧/孤儿 handle 用，不动别人的计数）。 */
    private static void removeIfUnreferenced(Sha1Hash hash, TorrentHandle target) {
        if (hash == null || target == null || session == null) return;
        synchronized (HANDLE_LOCK) {
            if (HANDLE_REFS.containsKey(hash)) return;
        }
        TRACKERS_ADDED.remove(target);
        try {
            session.remove(target);
        } catch (RuntimeException ignored) {
        }
    }

    private void waitProgress(TorrentHandle handle, int firstPiece) throws Exception {
        // 等选中文件首片到齐才起播（totalDone>0 不保证首片到了，会读到零填充）；
        // 有下载速度/进度增长就不超时，连续 60 秒无进展才放弃（与迅雷一致）
        long lastDone = -1;
        for (int idle = 0; idle < MagnetSetting.getDownloadIdleSeconds() * 10; ) {
            if (Thread.currentThread().isInterrupted() || this.handle != handle) throw new CancellationException();
            TorrentStatus status = handle.status();
            if (status.errorCode() != null && status.errorCode().isError()) throw new ExtractException(status.errorCode().getMessage());
            if (handle.havePiece(firstPiece)) {
                Log.i(TAG, "torrent firstProgress piece=" + firstPiece + " done=" + status.totalDone() + " rate=" + status.downloadRate() + " peers=" + status.numPeers());
                return;
            }
            if (status.downloadRate() > 0 || status.totalDone() > lastDone) idle = 0;
            else idle++;
            lastDone = Math.max(lastDone, status.totalDone());
            Thread.sleep(100);
        }
        TorrentStatus status = handle.status();
        Log.i(TAG, "torrent waitProgress timeout piece=" + firstPiece + " peers=" + status.numPeers() + " listPeers=" + status.listPeers()
                + " rate=" + status.downloadRate() + " state=" + status.state() + " currentTracker=" + status.currentTracker());
        throw new ExtractException(ResUtil.getString(R.string.error_play_timeout));
    }


    public interface DownloadCallback {
        void onProgress(long totalBytes, long doneBytes, long speed);

        boolean isCanceled();
    }

    /**
     * 内置整片下载（下载管理）：复用常驻 session 与 tracker 订阅，解析元数据后
     * 下种子内最大文件整片到 workDir，进度/速度回调，取消（暂停/删除）时停 handle
     * 保留已下文件供续传。返回下完的文件。
     */
    public static File downloadWhole(String url, File workDir, DownloadCallback callback) throws Exception {
        Torrent torrent = new Torrent();
        workDir.mkdirs();
        torrent.awaitSessionReady(torrent.fetchGeneration.get());
        Sha1Hash hash = null;
        TorrentInfo info = null;
        TorrentHandle target = null;
        if ("magnet".equals(UriUtil.scheme(url))) {
            hash = AddTorrentParams.parseMagnetUri(url).getInfoHashes().getBest();
            target = session == null ? null : session.find(hash);
            if (target == null) {
                torrent.session().download(url, workDir, new torrent_flags_t());
                for (int i = 0; i < 50 && target == null; i++) {
                    if (callback.isCanceled()) throw new CancellationException();
                    target = torrent.session().find(hash);
                    if (target == null) Thread.sleep(100);
                }
                if (target == null) throw new ExtractException(ResUtil.getString(R.string.error_play_url));
            }
        } else {
            File torrentFile = new File(workDir, "source.torrent");
            if (url.startsWith("http")) {
                try (Response response = new OkHttpClient().newCall(new Request.Builder().url(url).build()).execute()) {
                    if (!response.isSuccessful() || response.body() == null) throw new ExtractException(ResUtil.getString(R.string.error_play_url));
                    Files.write(torrentFile.toPath(), response.body().bytes());
                }
            } else {
                try (InputStream input = Path.open(UriUtil.uri(url), "Unable to open torrent file")) {
                    Files.copy(input, torrentFile.toPath(), java.nio.file.StandardCopyOption.REPLACE_EXISTING);
                }
            }
            info = new TorrentInfo(torrentFile);
            hash = info.infoHash();
            target = torrent.session().find(hash);
            if (target == null) {
                torrent.session().download(info, workDir, null, null, null, new torrent_flags_t());
                target = torrent.session().find(hash);
                if (target == null) throw new ExtractException(ResUtil.getString(R.string.error_play_url));
            }
        }
        torrent.addTrackers(target, "downloadWhole");
        synchronized (HANDLE_LOCK) {
            WHOLE_DOWNLOADS.merge(hash, 1, Integer::sum);
        }
        acquireHandle(hash);
        try {
            // 等元数据：有进展不超时，连续 300 秒无进展放弃（与解析一致）
            int idle = 0, lastPeers = -1, lastListPeers = -1;
            long lastDone = -1;
            while (!target.status().hasMetadata()) {
                if (callback.isCanceled()) throw new CancellationException();
                TorrentStatus status = target.status();
                if (status.errorCode() != null && status.errorCode().isError()) throw new ExtractException(status.errorCode().getMessage());
                boolean progress = status.numPeers() > lastPeers || status.listPeers() > lastListPeers || status.totalDone() > lastDone;
                idle = progress ? 0 : idle + 1;
                lastPeers = status.numPeers();
                lastListPeers = status.listPeers();
                lastDone = status.totalDone();
                callback.onProgress(0, status.totalDone(), status.downloadRate());
                if (idle >= MagnetSetting.getParseIdleMinutes() * 120) throw new ExtractException(ResUtil.getString(R.string.error_play_timeout));
                Thread.sleep(500);
            }
            info = target.torrentFile();
            FileStorage files = info.files();
            int index = 0;
            for (int i = 0; i < files.numFiles(); i++) {
                if (!files.padFileAt(i) && files.fileSize(i) > files.fileSize(index)) index = i;
            }
            long total = files.fileSize(index);
            int first = files.pieceIndexAtFile(index);
            int last = files.lastPieceIndexAtFile(index);
            Torrent playback;
            synchronized (HANDLE_LOCK) {
                playback = PLAYBACK_HANDLES.get(hash);
            }
            if (playback != null) {
                // 与播放共用 handle：不 clear 播放 deadline 窗口、不 IGNORE 播放文件；
                // 整片分片设 DEFAULT 全下，窗口分片由播放侧重设 TOP+deadline 优先
                target.filePriority(index, Priority.TOP_PRIORITY);
                for (int piece = first; piece <= last; piece++) target.piecePriority(piece, Priority.DEFAULT);
                if (playback.deadlineWindowStart >= 0) playback.applyDeadlineWindow(target, playback.deadlineWindowStart);
            } else {
                Priority[] priorities = Priority.array(Priority.IGNORE, files.numFiles());
                priorities[index] = Priority.TOP_PRIORITY;
                target.prioritizeFiles(priorities);
                target.clearPieceDeadlines();
            }
            target.resume();
            Log.i(TAG, "torrent downloadWhole start name=" + files.fileName(index) + " size=" + total + " file=" + index + "/" + files.numFiles());
            int appliedLimit = -1;
            Sha1Hash self = hash;
            while (true) {
                // 不同磁力播放中：整片下载限速 512KB/s 让播放；同磁力共用不限速
                boolean playbackElsewhere;
                synchronized (HANDLE_LOCK) {
                    playbackElsewhere = PLAYBACK_HANDLES.keySet().stream().anyMatch(h -> !h.equals(self));
                }
                int limit = playbackElsewhere ? 512 * 1024 : 0;
                if (limit != appliedLimit) {
                    target.setDownloadLimit(limit);
                    appliedLimit = limit;
                    Log.i(TAG, "torrent downloadWhole limit=" + limit);
                }
                if (callback.isCanceled()) throw new CancellationException();
                TorrentStatus status = target.status();
                if (status.errorCode() != null && status.errorCode().isError()) throw new ExtractException(status.errorCode().getMessage());
                callback.onProgress(total, Math.min(total, status.totalDone()), status.downloadRate());
                boolean done = true;
                for (int piece = first; piece <= last; piece++) if (!target.havePiece(piece)) { done = false; break; }
                if (done) break;
                Thread.sleep(500);
            }
            File output = new File(workDir, files.filePath(index));
            Log.i(TAG, "torrent downloadWhole done file=" + output.getName());
            return output;
        } finally {
            synchronized (HANDLE_LOCK) {
                WHOLE_DOWNLOADS.computeIfPresent(hash, (h, count) -> count > 1 ? count - 1 : null);
            }
            Torrent playback;
            synchronized (HANDLE_LOCK) {
                playback = PLAYBACK_HANDLES.get(hash);
            }
            try {
                target.setDownloadLimit(0);
            } catch (RuntimeException ignored) {
            }
            if (playback != null && playback.handle == target) {
                // 播放还在用同一 handle：不 remove，恢复窗口外 IGNORE 只下窗口
                if (playback.deadlineWindowStart >= 0) playback.applyDeadlineWindow(target, playback.deadlineWindowStart);
                Log.i(TAG, "torrent downloadWhole end keep playback handle");
            }
            // 引用归零才 remove 保留文件：暂停后继续时重新 add 同目录续传
            releaseHandle(hash, target);
        }
    }

    /** 外置下载（1DM）用的本地流：解析后交 127.0.0.1 HTTP 地址，不交磁力链接本身。 */
    public static final class ExternalStream {
        public final String url;
        public final String fileName;

        ExternalStream(String url, String fileName) {
            this.url = url;
            this.fileName = fileName;
        }
    }

    // 外置下载期间保活：实例（含 handle 与流服务）静态持有，1DM 下完/长时间无请求后清理
    private static final java.util.Map<String, Torrent> EXTERNAL_STREAMS = new java.util.concurrent.ConcurrentHashMap<>();

    public static ExternalStream openExternalStream(String url) throws Exception {
        Torrent torrent = new Torrent();
        int generation = torrent.fetchGeneration.incrementAndGet();
        TorrentInfo info = torrent.readInfo(url, null, generation);
        FileStorage files = info.files();
        int index = 0;
        for (int i = 0; i < files.numFiles(); i++) {
            if (!files.padFileAt(i) && files.fileSize(i) > files.fileSize(index)) index = i;
        }
        String stream = torrent.download(url, info, index);
        torrent.lastServeAt = System.currentTimeMillis();
        Torrent old = EXTERNAL_STREAMS.put(url, torrent);
        if (old != null && old != torrent) old.stop();
        torrent.watchExternalStream(url);
        Log.i(TAG, "torrent externalStream open url=" + stream + " file=" + files.fileName(index));
        return new ExternalStream(stream, files.fileName(index));
    }

    public static void closeExternalStream(String url) {
        Torrent torrent = EXTERNAL_STREAMS.remove(url);
        if (torrent != null) torrent.stop();
    }

    // 清理时机：文件全部分片到齐且流服务 60 秒无请求（1DM 已下完），或 30 分钟无请求（1DM 取消/未开始）
    private void watchExternalStream(String url) {
        Thread thread = new Thread(() -> {
            while (EXTERNAL_STREAMS.get(url) == this) {
                try {
                    Thread.sleep(10000);
                } catch (InterruptedException e) {
                    return;
                }
                long idle = System.currentTimeMillis() - lastServeAt;
                boolean done = handle != null;
                if (done) {
                    for (int piece = firstPiece; piece <= lastPiece && done; piece++) done = handle.havePiece(piece);
                }
                if ((done && idle > 60000) || idle > 1800000) {
                    Log.i(TAG, "torrent externalStream close done=" + done + " idleMs=" + idle);
                    closeExternalStream(url);
                    return;
                }
            }
        }, "torrent-external-stream");
        thread.setDaemon(true);
        thread.start();
    }

    @Override
    public synchronized void stop() {
        // 退出/切集停解析；download 内部调用时当前线程就是解析线程，不打断自己
        fetchGeneration.incrementAndGet();
        diagGeneration.incrementAndGet();
        if (server != null) server.stop();
        server = null;
        if (handle != null) {
            synchronized (HANDLE_LOCK) {
                if (PLAYBACK_HANDLES.get(handle.infoHash()) == this) PLAYBACK_HANDLES.remove(handle.infoHash());
            }
            // 不直接 remove：流线程/整片下载还持引用时等归零再删，
            // 否则 awaitPiece 读已删 handle 抛 invalid torrent handle
            if (playbackRefHash != null) {
                releaseHandle(playbackRefHash, handle);
                playbackRefHash = null;
            }
        }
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
            lastServeAt = System.currentTimeMillis();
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
                Log.i(TAG, "torrent stream serve range=" + range + " start=" + start + " end=" + end);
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
        private final TorrentHandle streamHandle;
        private final Sha1Hash streamHash;
        private boolean closed;
        private long position;
        private long remaining;

        PieceInputStream(long start, long length) throws IOException {
            this.file = new RandomAccessFile(mediaFile, "r");
            this.position = start;
            this.remaining = length;
            // 流线程持一份 handle 引用：stop/重试删不掉正在读的 handle
            this.streamHandle = handle;
            this.streamHash = streamHandle == null ? null : streamHandle.infoHash();
            acquireHandle(streamHash);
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
            // 不跨分片读：跨进未下分片会读到空洞零填充/文件尾 EOF，固定长度
            // 响应被截断，EXO 报 IO_UNSPECIFIED（byteCount=-1）
            while (true) {
                awaitPiece(position);
                long pieceEnd = pieceLength > 0
                        ? ((mediaOffset + position) / pieceLength + 1) * (long) pieceLength - mediaOffset
                        : position + length;
                int want = (int) Math.min(Math.min(length, remaining), Math.max(1, pieceEnd - position));
                file.seek(position);
                int read = file.read(buffer, offset, want);
                if (read > 0) {
                    position += read;
                    remaining -= read;
                    return read;
                }
                // havePiece 已到但文件还没落盘到该位置：等一等重试，不当 EOF 截断响应
                if (handle != streamHandle) throw new IOException("Torrent stopped");
                try {
                    Thread.sleep(100);
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                    throw new IOException(e);
                }
            }
        }

        private void awaitPiece(long pos) throws IOException {
            TorrentHandle current = streamHandle;
            if (current == null || pieceLength <= 0) return;
            int piece = (int) ((mediaOffset + pos) / pieceLength);
            try {
                if (current.havePiece(piece)) return;
            } catch (RuntimeException e) {
                // handle 已被删（stop/重试竞态）：优雅结束，不抛 RuntimeException
                throw new IOException("Torrent stopped");
            }
            synchronized (activePieces) {
                activePieces.merge(piece, 1, Integer::sum);
            }
            try {
                awaitPieceInner(current, piece);
            } finally {
                synchronized (activePieces) {
                    activePieces.computeIfPresent(piece, (k, count) -> count > 1 ? count - 1 : null);
                }
            }
        }

        private void awaitPieceInner(TorrentHandle current, int piece) throws IOException {
            // 多路 Range 并发读（探测尾部 moov + 播放）不互相抢窗口：向前 seek 立即
            // 重设窗口；向后/探测读在窗口刚重设 2 秒内只给本片单独 deadline+TOP，
            // 不 clear 播放窗口，2 秒后仍缺片才认定是真 seek、重设窗口
            long lastDone = -1;
            long lastProgressAt = System.currentTimeMillis();
            while (true) {
                try {
                    if (current.havePiece(piece)) return;
                } catch (RuntimeException e) {
                    throw new IOException("Torrent stopped");
                }
                if (handle != current) throw new IOException("Torrent stopped");
                try {
                    current.piecePriority(piece, Priority.TOP_PRIORITY);
                    current.setPieceDeadline(piece, 0);
                } catch (RuntimeException ignored) {
                }
                boolean inWindow = piece >= deadlineWindowStart && piece < deadlineWindowStart + MagnetSetting.getWindowPieces();
                if (!inWindow) {
                    if (piece > deadlineWindowStart || System.currentTimeMillis() - deadlineWindowAt > 2000) {
                        applyDeadlineWindow(current, piece);
                    } else {
                        try {
                            current.piecePriority(piece, Priority.TOP_PRIORITY);
                            current.setPieceDeadline(piece, 0);
                        } catch (RuntimeException ignored) {
                        }
                    }
                }
                // 有速度/进度增长不超时，连续 60 秒无进展才放弃（与起播一致）
                TorrentStatus status;
                try {
                    status = current.status();
                } catch (RuntimeException e) {
                    throw new IOException("Torrent stopped");
                }
                if (status != null && (status.downloadRate() > 0 || status.totalDone() > lastDone)) lastProgressAt = System.currentTimeMillis();
                if (status != null) lastDone = Math.max(lastDone, status.totalDone());
                if (System.currentTimeMillis() - lastProgressAt > MagnetSetting.getDownloadIdleSeconds() * 1000L) throw new IOException("Torrent piece timeout: " + piece);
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
            if (closed) return;
            closed = true;
            try {
                file.close();
            } finally {
                releaseHandle(streamHash, streamHandle);
            }
        }
    }
}

package com.fongmi.android.tv.localpack;

import android.content.Context;
import android.net.Uri;
import android.provider.DocumentsContract;

import androidx.documentfile.provider.DocumentFile;

import com.fongmi.android.tv.App;
import com.fongmi.android.tv.server.Server;
import com.fongmi.android.tv.utils.UrlUtil;
import com.github.catvod.bean.Header;
import com.github.catvod.bean.Proxy;
import com.github.catvod.net.OkHttp;
import com.github.catvod.utils.Auth;
import com.github.catvod.utils.Decoder;
import com.github.catvod.utils.Json;
import com.github.catvod.utils.Path;
import com.github.catvod.utils.UriUtil;
import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.charset.Charset;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.time.LocalDate;
import java.time.format.DateTimeFormatter;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import okhttp3.Call;
import okhttp3.HttpUrl;
import okhttp3.MediaType;
import okhttp3.OkHttpClient;
import okhttp3.Request;
import okhttp3.Response;
import okhttp3.ResponseBody;

// 本地包下载（仅手机版）：只下输入地址的配置到用户选的目录，空地址不下。
// 配置按 Decoder 同法解密（Base64/2423 AES）后存明文，相对路径 ./ ../ 原样保留；
// 引用的相对文件按原目录结构落盘（镜像 host+path），之后把配置指向本地文件即可用。
// 绝对地址默认保留不抓、不报（仓库 urls[] 子配置除外，它是配置入口本身）；
// 开关打开时绝对文件引用也下载并改写为包内相对路径，服务地址仍不下。不自动切换配置。
// jar 的 ;md5 文件段与真实加载同口径：下不到只提示、不算失败（加载时比对不上会重下 jar）。
//
// 请求环境与配置加载一致（UA/headers/代理/hosts/DoH/Auth 口径），但每份配置用独立
// 客户端环境：不写全局拦截器，点播/直播/仓库子配置互不串扰，下载完不污染播放。
// 重定向后仍按原引用位置落盘；相对引用期望位置与镜像位置不一致时（如 ../ 越过
// host 根、配置重定向到别目录）额外在期望位置存一份，包内相对引用不断链。
// 落盘先写临时文件再改名，失败/取消不毁旧副本；镜像路径碰撞报失败不静默覆盖。
// 整包先下到选中目录下的临时目录，全部成功才逐个顶层目录替换旧包（旧目录先改名
// 备份、替换成功再删）；取消删临时目录、失败保留临时目录供「重试失败项」续下，
// 旧包在替换前始终完整。单项连接/读取超时短（10s/20s），坏源重试 2 次跳过；
// 可多线程并发（任务边发现边入队），单项异常只记失败不打断其余。
// 相对引用全形态：./ ../ 裸名/根相对/协议相对/反斜杠/%2e/__JS1__ 都下载，非 ./ 写法
// 改写保存的配置为包内 ./ ../ 形式；query 保留下载；直播 txt/m3u/xml 内容递归
// （logo/epg/catchup/DRM key/嵌套源，频道流不下）；{date} 展开三天，{id}/{name} 等
// 逐频道占位符与 danmaku/parses/click 等服务型相对地址报清单不静默。
public final class LocalPackageDownloader {

    public interface Listener {
        void onProgress(int done, int total, String current);

        // retryable>0 表示有可重试的失败项，临时目录已保留，可调 retryFailed() 续下；
        // 为 0 且未取消表示已替换旧包（或无可重试失败）。
        void onDone(List<String> success, List<String> failed, List<String> warnings, boolean cancelled, int retryable);
    }

    private static final String EXT_ALT = "jar|m?js|cjs|jsx|pyw?|json|txt|m3u8?|xml|gz|zip|png|jpe?g|gif|webp|svg|ico|bmp|avif|mp4|ts|flv|mkv|webm|md5|css|html?|wasm|bin|dat|ya?ml|csv|md|dex|so|db";
    private static final Pattern REL_FILE = Pattern.compile("['\"](\\.{1,2}/[^'\"\\s]+?\\.(?:" + EXT_ALT + ")(?:\\?[^'\"\\s]*)?)['\"]", Pattern.CASE_INSENSITIVE);
    private static final Pattern EMBED_REL = Pattern.compile("(?:__JS1__|__JS2__|\\.{1,2}/)[^\\s'\"<>]+?\\.(?:" + EXT_ALT + ")(?:\\?[^\\s'\"<>]*)?", Pattern.CASE_INSENSITIVE);
    private static final Pattern ABS_FILE = Pattern.compile("https?://[^\\s'\"<>]+?\\.(?:" + EXT_ALT + ")(?:\\?[^\\s'\"<>]*)?", Pattern.CASE_INSENSITIVE);
    private static final Pattern SCHEME = Pattern.compile("^[a-zA-Z][a-zA-Z0-9+.-]*:");
    private static final Set<String> FILE_EXTS = Set.of("jar", "js", "mjs", "cjs", "jsx", "py", "pyw", "json", "txt", "m3u", "m3u8", "xml", "gz", "zip", "png", "jpg", "jpeg", "gif", "webp", "svg", "ico", "bmp", "avif", "mp4", "ts", "flv", "mkv", "webm", "md5", "css", "html", "htm", "wasm", "bin", "dat", "yml", "yaml", "csv", "md", "dex", "so", "db");
    private static final Set<String> TEXT_EXTS = Set.of("js", "mjs", "cjs", "jsx", "py", "pyw", "json", "txt", "md5", "m3u", "m3u8", "xml", "css", "html", "htm", "yml", "yaml", "svg", "csv", "md");
    private static final Set<String> PY_STDLIB = Set.of("os", "sys", "re", "json", "time", "math", "random", "hashlib", "base64", "urllib", "requests", "threading", "datetime", "collections", "itertools", "functools", "string", "io", "html", "http", "ssl", "socket", "struct", "zlib", "gzip", "traceback", "typing", "pathlib", "shutil", "subprocess", "concurrent", "queue", "logging", "uuid", "copy", "csv", "xml", "bs4", "lxml", "Crypto", "cryptodome", "base", "spider");

    private static final int MAX_ATTEMPTS = 3; // 首下 + 重试 2 次，坏源不死磕
    private static final String STAGING_PREFIX = ".lptmp-";
    private static final String BACKUP_PREFIX = ".lpold-";

    private final Context context;
    private final DocumentFile root;
    private volatile DocumentFile staging;
    private volatile Listener listener;
    private final String tag = "LocalPackageDownloader-" + UUID.randomUUID();
    private final Map<String, Task> seen = new HashMap<>();
    private final Map<String, String> claims = new HashMap<>();
    private final Map<String, DocumentFile> dirs = new HashMap<>();
    private final List<String> success = new ArrayList<>();
    private final List<String> failed = new ArrayList<>();
    private final List<Task> failedTasks = new ArrayList<>();
    private final List<String> warnings = new ArrayList<>();
    private final Set<Call> currentCalls = ConcurrentHashMap.newKeySet();
    private final Object stateLock = new Object();
    private final Object doneLock = new Object();
    private final AtomicInteger pending = new AtomicInteger();
    private final AtomicInteger done = new AtomicInteger();
    private final AtomicInteger total = new AtomicInteger();
    private volatile ExecutorService executor;
    private volatile boolean cancelled;
    private volatile boolean committing;
    private volatile boolean commitFailed;
    private final Set<String> notes = new LinkedHashSet<>();
    private final ThreadLocal<Map<String, String>> rewrites = new ThreadLocal<>();

    private enum Kind {CONFIG, FILE, WALL}

    // origin 决定 Auth 口径：点播配置无 Auth 上下文（auth 参数拦截生效）；
    // 直播配置/直播源 Auth.Context.NONE（与 LiveConfig.load / LiveParser 一致）；文件无上下文。
    private enum Origin {VOD, LIVE, FILE, LIVE_FILE}

    // 一份配置的独立请求环境：全局已装环境快照 + 本配置 headers/proxy/hosts。
    private static final class Env {
        final List<Header> headers;
        final List<Proxy> proxies;
        final List<String> hosts;
        private OkHttpClient client;

        Env(List<Header> headers, List<Proxy> proxies, List<String> hosts) {
            this.headers = headers;
            this.proxies = proxies;
            this.hosts = hosts;
        }

        Env merge(List<Header> addHeaders, List<Proxy> addProxies, List<String> addHosts) {
            if (addHeaders.isEmpty() && addProxies.isEmpty() && addHosts.isEmpty()) return this;
            List<Header> h = new ArrayList<>(headers);
            h.addAll(addHeaders);
            List<Proxy> p = new ArrayList<>(proxies);
            p.addAll(addProxies);
            List<String> s = new ArrayList<>(hosts);
            s.addAll(addHosts);
            return new Env(h, p, s);
        }

        synchronized OkHttpClient client() {
            // 本地包单项超时短：连接 10s、读取 20s 无数据放弃，死链不死等；
            // 其余口径（UA/headers/代理/hosts/DoH/Auth）与配置加载一致。
            if (client == null) client = OkHttp.client(headers, proxies, hosts).newBuilder()
                    .connectTimeout(10, TimeUnit.SECONDS)
                    .readTimeout(20, TimeUnit.SECONDS)
                    .writeTimeout(10, TimeUnit.SECONDS)
                    .build();
            return client;
        }
    }

    private static final class Task {
        final String url;
        final Origin origin;
        final Env env;
        final Map<String, String> headers;
        final Set<List<String>> aliases = new LinkedHashSet<>();
        Kind kind;
        boolean probe;
        boolean noScan;
        boolean finished;
        boolean failedOnce;
        boolean md5;
        boolean queued;
        boolean running;
        boolean dirty;
        boolean autoRetried;

        Task(String url, Kind kind, Origin origin, boolean probe, Env env, Map<String, String> headers) {
            this.url = url;
            this.kind = kind;
            this.origin = origin;
            this.probe = probe;
            this.env = env;
            this.headers = headers;
        }
    }

    private final String address;
    private final boolean absolute;
    private final int threads;

    private LocalPackageDownloader(Uri treeUri, String address, boolean absolute, int threads, Listener listener) {
        this.context = App.get();
        this.root = DocumentFile.fromTreeUri(context, treeUri);
        this.address = address == null ? "" : address.trim();
        this.absolute = absolute;
        this.threads = Math.max(1, Math.min(16, threads));
        this.listener = listener;
    }

    // 只下输入地址的配置及其引用文件；空地址不下。absolute 开则绝对文件引用也下并改写。
    // threads=1 串行，>1 文件级并发。
    public static LocalPackageDownloader start(Uri treeUri, String address, boolean absolute, int threads, Listener listener) {
        LocalPackageDownloader downloader = new LocalPackageDownloader(treeUri, address, absolute, threads, listener);
        new Thread(downloader::run, "local-package").start();
        return downloader;
    }

    // 取消真中断：置标志、取消全部在途连接、停线程池；临时目录删除、旧包保留。
    public void cancel() {
        cancelled = true;
        for (Call call : currentCalls) call.cancel();
        ExecutorService pool = executor;
        if (pool != null) {
            List<Runnable> drained = pool.shutdownNow();
            if (!drained.isEmpty()) {
                pending.addAndGet(-drained.size());
                synchronized (doneLock) {
                    doneLock.notifyAll();
                }
            }
        }
    }

    // 重试失败项：续用同一临时目录，只重下失败任务；全成功后替换旧包。
    public boolean retryFailed(Listener retryListener) {
        if (staging == null || executor != null && !executor.isShutdown()) return false;
        listener = retryListener;
        cancelled = false;
        commitFailed = false;
        new Thread(this::runRetry, "local-package-retry").start();
        return true;
    }

    // 放弃失败的临时包（结果弹窗点确定时调），旧包不受影响。
    public void discard() {
        DocumentFile dir = staging;
        if (dir == null) return;
        staging = null;
        new Thread(() -> deleteRecursively(dir), "local-package-discard").start();
    }

    private void run() {
        boolean fatal = false;
        try {
            if (root == null || !root.canWrite()) throw new IOException("dir not writable");
            if (address.isEmpty()) throw new IOException("address empty");
            cleanStaleStaging();
            staging = createStaging();
            executor = Executors.newFixedThreadPool(threads);
            enqueue(address, Kind.CONFIG, Origin.VOD, false, baseEnv(), null, null);
            awaitPending();
        } catch (Exception e) {
            fatal = true;
            if (!cancelled) addFailed(message(e));
        }
        finish(fatal);
    }

    private void runRetry() {
        List<Task> retry;
        synchronized (stateLock) {
            retry = new ArrayList<>(failedTasks);
            failedTasks.clear();
            for (Task task : retry) {
                task.finished = false;
                task.failedOnce = false;
                failed.removeIf(item -> item.startsWith(task.url + "（"));
            }
        }
        done.set(0);
        total.set(0);
        executor = Executors.newFixedThreadPool(threads);
        for (Task task : retry) submit(task);
        awaitPending();
        finish(false);
    }

    private void awaitPending() {
        synchronized (doneLock) {
            while (pending.get() > 0) {
                try {
                    doneLock.wait(200);
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                    return;
                }
            }
        }
        ExecutorService pool = executor;
        if (pool != null) pool.shutdown();
    }

    // 收尾：取消删临时目录；有可重试失败保留临时目录等重试；全成功替换旧包。
    private void finish(boolean fatal) {
        int retryable;
        synchronized (stateLock) {
            retryable = failedTasks.size();
        }
        if (cancelled || fatal) {
            DocumentFile dir = staging;
            staging = null;
            if (dir != null) deleteRecursively(dir);
            retryable = 0;
        } else if (retryable == 0 && staging != null) {
            try {
                commitStaging();
            } catch (Exception e) {
                commitFailed = true;
                addFailed("替换旧包失败：" + message(e));
                retryable = 1;
            }
        }
        executor = null;
        Listener current = listener;
        if (current != null) {
            List<String> ok;
            List<String> bad;
            List<String> warn;
            synchronized (stateLock) {
                ok = new ArrayList<>(success);
                bad = new ArrayList<>(failed);
                warn = new ArrayList<>(warnings);
            }
            current.onDone(ok, bad, warn, cancelled, retryable);
        }
    }

    private DocumentFile createStaging() throws IOException {
        String name = STAGING_PREFIX + UUID.randomUUID();
        DocumentFile dir = root.createDirectory(name);
        if (dir == null || !name.equals(dir.getName())) {
            if (dir != null) dir.delete();
            throw new IOException("create staging failed");
        }
        return dir;
    }

    private void cleanStaleStaging() {
        try {
            for (DocumentFile child : root.listFiles()) {
                String name = child.getName();
                if (name != null && name.startsWith(STAGING_PREFIX)) deleteRecursively(child);
            }
        } catch (Exception ignored) {
        }
    }

    // 全部成功后替换：逐个顶层目录，旧的先改名备份、新的移入、成功删备份；
    // 移入失败删残缺新目录并把备份改回，旧包恢复。
    private void commitStaging() throws IOException {
        committing = true;
        try {
            DocumentFile dir = staging;
            if (dir == null) return;
            for (DocumentFile child : dir.listFiles()) {
                String name = child.getName();
                if (name == null || name.isEmpty()) continue;
                DocumentFile existing = root.findFile(name);
                DocumentFile backup = null;
                if (existing != null) {
                    String backupName = BACKUP_PREFIX + UUID.randomUUID();
                    if (!existing.renameTo(backupName)) throw new IOException("backup old failed: " + name);
                    backup = existing;
                }
                try {
                    moveOrCopy(child, dir, root);
                } catch (Exception e) {
                    DocumentFile partial = root.findFile(name);
                    if (partial != null) deleteRecursively(partial);
                    if (backup != null) backup.renameTo(name);
                    throw e instanceof IOException ? (IOException) e : new IOException(message(e));
                }
                if (backup != null) deleteRecursively(backup);
            }
            deleteRecursively(dir);
            staging = null;
            synchronized (dirs) {
                dirs.clear();
            }
        } finally {
            committing = false;
        }
    }

    private void moveOrCopy(DocumentFile child, DocumentFile from, DocumentFile to) throws IOException {
        try {
            Uri moved = DocumentsContract.moveDocument(context.getContentResolver(), child.getUri(), from.getUri(), to.getUri());
            if (moved != null) return;
        } catch (Exception ignored) {
            // 部分 SAF 提供方不支持 move，退回递归拷贝
        }
        copyEntry(child, to);
    }

    private void copyEntry(DocumentFile src, DocumentFile targetDir) throws IOException {
        String name = src.getName();
        if (name == null || name.isEmpty()) throw new IOException("copy unnamed entry");
        if (src.isDirectory()) {
            DocumentFile dir = targetDir.createDirectory(name);
            if (dir == null || !name.equals(dir.getName())) {
                if (dir != null) dir.delete();
                throw new IOException("create dir failed: " + name);
            }
            for (DocumentFile child : src.listFiles()) copyEntry(child, dir);
            return;
        }
        String tempName = ".lptmp-" + UUID.randomUUID();
        DocumentFile file = targetDir.createFile("application/octet-stream", tempName);
        if (file == null || !tempName.equals(file.getName())) {
            if (file != null) file.delete();
            throw new IOException("create file failed: " + name);
        }
        try {
            try (InputStream in = openInput(src); OutputStream out = openStream(file)) {
                copy(in, out);
            }
            if (!file.renameTo(name) || !name.equals(file.getName())) throw new IOException("rename failed: " + name);
        } catch (IOException e) {
            file.delete();
            throw e;
        }
    }

    private void deleteRecursively(DocumentFile file) {
        try {
            if (file.isDirectory()) for (DocumentFile child : file.listFiles()) deleteRecursively(child);
            file.delete();
        } catch (Exception ignored) {
        }
    }

    private void submit(Task task) {
        synchronized (stateLock) {
            if (task.queued || task.running || cancelled) return;
            task.queued = true;
            total.incrementAndGet();
        }
        pending.incrementAndGet();
        ExecutorService pool = executor;
        try {
            if (pool == null) throw new RejectedExecutionException("no pool");
            pool.execute(() -> processTask(task));
        } catch (RejectedExecutionException e) {
            synchronized (stateLock) {
                task.queued = false;
            }
            pending.decrementAndGet();
            synchronized (doneLock) {
                doneLock.notifyAll();
            }
        }
    }

    // 单项处理：失败重试 2 次（探活不重试），最终失败记清单不打断其余任务。
    private void processTask(Task task) {
        synchronized (stateLock) {
            task.queued = false;
            task.running = true;
        }
        Listener current = listener;
        if (current != null) current.onProgress(done.get(), total.get(), task.url);
        try {
            if (!cancelled) {
                int attempts = task.probe ? 1 : MAX_ATTEMPTS;
                Exception last = null;
                for (int attempt = 0; attempt < attempts && !cancelled; attempt++) {
                    try {
                        process(task);
                        last = null;
                        break;
                    } catch (Exception e) {
                        last = e;
                        if (cancelled || attempt == attempts - 1 || !retryableError(e)) break;
                        backoff(attempt);
                    }
                }
                synchronized (stateLock) {
                    task.finished = true;
                    task.failedOnce = last != null;
                    if (last == null) {
                        failedTasks.remove(task);
                    } else if (!task.probe && !cancelled) {
                        if (task.md5) warn(task.url + "（md5 未下载，不影响加载：" + message(last) + "）");
                        else {
                            failed.add(task.url + "（" + message(last) + "）");
                            if (!failedTasks.contains(task)) failedTasks.add(task);
                        }
                    }
                }
                if (last == null) addSuccess(mirrorPath(task.url));
            }
        } finally {
            boolean requeue;
            synchronized (stateLock) {
                task.running = false;
                requeue = task.dirty && !cancelled;
                task.dirty = false;
                if (requeue) task.finished = false;
            }
            done.incrementAndGet();
            if (requeue) submit(task);
            pending.decrementAndGet();
            synchronized (doneLock) {
                doneLock.notifyAll();
            }
        }
    }

    private boolean retryableError(Exception e) {
        if (e instanceof HttpException) {
            int code = ((HttpException) e).code;
            return code == 408 || code == 429 || code >= 500;
        }
        return true;
    }

    private void backoff(int attempt) {
        try {
            Thread.sleep(attempt == 0 ? 400 : 1200);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }

    private static final class HttpException extends IOException {
        final int code;

        HttpException(int code) {
            super("HTTP " + code);
            this.code = code;
        }
    }

    private String message(Exception e) {
        String msg = e.getMessage();
        return msg == null || msg.isEmpty() ? e.getClass().getSimpleName() : msg;
    }

    private Env baseEnv() {
        return new Env(OkHttp.responseInterceptor().getHeaders(), new ArrayList<>(OkHttp.selector().getProxy()), OkHttp.dns().getHosts());
    }

    // ---------- 入队 / 路径占用 ----------

    private void enqueue(String url, Kind kind, Origin origin, boolean probe, Env env, Map<String, String> headers, List<String> alias) {
        enqueue(url, kind, origin, probe, env, headers, alias, false);
    }

    private void enqueue(String url, Kind kind, Origin origin, boolean probe, Env env, Map<String, String> headers, List<String> alias, boolean md5) {
        if (url == null || url.isBlank() || cancelled) return;
        url = url.trim();
        Task submitTask = null;
        boolean companions = false;
        synchronized (stateLock) {
            Task existing = seen.get(url);
            if (existing != null) {
                // 同一地址只要有一处是普通文件引用，失败就按失败算；全是 md5 段才降级提示
                existing.md5 = existing.md5 && md5;
                boolean upgrade = kind == Kind.CONFIG && existing.kind != Kind.CONFIG;
                if (upgrade) existing.kind = Kind.CONFIG;
                if (!probe) existing.probe = false;
                boolean newAlias = alias != null && existing.aliases.add(alias);
                if (existing.running && (upgrade || newAlias)) existing.dirty = true;
                else if (existing.finished && (upgrade || newAlias || (existing.failedOnce && !existing.probe && !existing.autoRetried))) {
                    if (existing.failedOnce) existing.autoRetried = true;
                    existing.finished = false;
                    failedTasks.remove(existing);
                    failed.removeIf(item -> item.startsWith(existing.url + "（"));
                    submitTask = existing;
                }
            } else {
                List<String> mirror = mirrorSegments(url);
                if (!claim(mirror, url, md5)) return;
                if (alias != null && !alias.equals(mirror) && !claim(alias, url, md5)) alias = null;
                Task task = new Task(url, kind, origin, probe, env, headers);
                task.md5 = md5;
                if (alias != null && !alias.equals(mirror)) task.aliases.add(alias);
                seen.put(url, task);
                submitTask = task;
                companions = true;
            }
        }
        if (submitTask != null) submit(submitTask);
        if (companions) enqueueNodeCompanions(submitTask);
    }

    // Node 配置 index.js.md5：本体与伴随文件一起下，缺一不可用（manifest 可选，探活）。
    private void enqueueNodeCompanions(Task task) {
        String path = stripQuery(task.url).toLowerCase(Locale.ROOT);
        if (!path.endsWith("/index.js.md5") && !path.equals("index.js.md5")) return;
        for (String name : new String[]{"index.js", "index.config.js", "index.config.js.md5"}) {
            String companion = resolve(task.url, "./" + name);
            enqueue(companion, Kind.FILE, Origin.FILE, false, task.env, null, expectedSegments(task.url, "./" + name));
            Task added = seen.get(companion);
            if (added != null) added.noScan = true;
        }
        String manifest = resolve(task.url, "./index.manifest.json");
        enqueue(manifest, Kind.FILE, Origin.FILE, true, task.env, null, expectedSegments(task.url, "./index.manifest.json"));
    }

    private boolean claim(List<String> segments, String url) {
        return claim(segments, url, false);
    }

    private boolean claim(List<String> segments, String url, boolean md5) {
        synchronized (stateLock) {
            String key = String.join("/", segments).toLowerCase(Locale.ROOT);
            String owner = claims.get(key);
            if (owner == null) {
                claims.put(key, url);
                return true;
            }
            if (!owner.equals(url)) {
                String text = url + "（本地路径与 " + owner + " 碰撞：" + String.join("/", segments) + "）";
                if (md5) warn(text + "，md5 未下载不影响加载");
                else failed.add(text);
            }
            return owner.equals(url);
        }
    }

    private void addSuccess(String path) {
        synchronized (stateLock) {
            if (!success.contains(path)) success.add(path);
        }
    }

    private void addFailed(String text) {
        synchronized (stateLock) {
            failed.add(text);
        }
    }

    // ---------- 下载处理 ----------

    private void process(Task task) throws Exception {
        if (task.kind == Kind.WALL || (task.kind == Kind.FILE && !isTextFile(task.url))) {
            streamToTargets(task);
            return;
        }
        Fetched fetched = fetch(task);
        String text = new String(fetched.bytes(), fetched.charset());
        if (task.kind == Kind.CONFIG) {
            String plain = Decoder.decrypt(text);
            String rewritten = scanConfig(fetched.base(), task.url, plain, task);
            writeToTargets(task, rewritten.getBytes(StandardCharsets.UTF_8));
        } else if (!task.noScan) {
            String rewritten = scanFile(task.url, text, task.env);
            writeToTargets(task, rewritten == null ? fetched.bytes() : rewritten.getBytes(fetched.charset()));
        } else {
            writeToTargets(task, fetched.bytes());
        }
    }

    private record Fetched(byte[] bytes, Charset charset, String base) {
    }

    private Fetched fetch(Task task) throws Exception {
        String scheme = UriUtil.scheme(task.url);
        if (scheme.equals("file")) {
            try (InputStream in = new FileInputStream(Path.local(task.url))) {
                return new Fetched(readAll(in), StandardCharsets.UTF_8, task.url);
            }
        }
        if (scheme.equals("assets")) {
            try (InputStream in = context.getAssets().open(assetPath(task.url))) {
                return new Fetched(readAll(in), StandardCharsets.UTF_8, task.url);
            }
        }
        String fetchUrl = task.url;
        if (scheme.equals("proxy")) {
            Server.get().start();
            fetchUrl = UrlUtil.convert(task.url);
        }
        Call call = task.env.client().newCall(buildRequest(task, fetchUrl, false));
        setCurrent(call);
        try (Response res = call.execute()) {
            if (!res.isSuccessful()) throw new HttpException(res.code());
            ResponseBody body = res.body();
            if (body == null) throw new IOException("empty body");
            byte[] bytes = body.bytes();
            MediaType type = body.contentType();
            Charset charset = type == null ? StandardCharsets.UTF_8 : type.charset(StandardCharsets.UTF_8);
            // Decoder.load 口径：重定向后 query 个数变化（auth 等注入）时相对路径仍按原 url 解析；
            // 落盘始终按原引用位置（task.url），不随重定向漂移。
            HttpUrl httpUrl = res.request().url();
            HttpUrl original = HttpUrl.parse(fetchUrl);
            String base = original != null && httpUrl.querySize() == original.querySize() ? httpUrl.toString() : fetchUrl;
            return new Fetched(bytes, charset, task.kind == Kind.CONFIG ? base : task.url);
        } finally {
            clearCurrent(call);
        }
    }

    private Request buildRequest(Task task, String fetchUrl, boolean binary) {
        Request.Builder builder = new Request.Builder().url(fetchUrl).tag(tag);
        if (task.origin == Origin.LIVE || task.origin == Origin.LIVE_FILE) builder.tag(Auth.Context.class, Auth.Context.NONE);
        if (task.headers != null) task.headers.forEach((key, value) -> {
            if (key != null && value != null && !value.isEmpty()) builder.header(key, value);
        });
        if (binary) builder.header("Accept-Encoding", "identity");
        return builder.build();
    }

    private void setCurrent(Call call) {
        currentCalls.add(call);
        if (cancelled) call.cancel();
    }

    private void clearCurrent(Call call) {
        currentCalls.remove(call);
    }

    private String assetPath(String url) {
        String path = url.substring(url.indexOf("://") + 3);
        return path.startsWith("/") ? path.substring(1) : path;
    }

    // ---------- 配置扫描 ----------

    // 返回改写后的配置文本：非 ./ 相对写法（裸名/根相对/协议相对/反斜杠/%2e）改写成
    // 包内可解析的 ./ ../ 形式（蜂蜜 Decoder.fix 只展开 ./ ../），JSON 转义写法对齐。
    private String scanConfig(String resolveBase, String saveUrl, String text, Task task) {
        rewrites.set(new HashMap<>());
        try {
            if (!Json.isObj(text)) {
                scanLiveText(saveUrl, text, task.env);
                return applyRewrites(text, false);
            }
            JsonObject object;
            try {
                object = Json.parse(text).getAsJsonObject();
            } catch (Exception e) {
                return text;
            }
            Env env = task.env;
            env = env.merge(Header.arrayFrom(fetchArrayLike(object, "headers", resolveBase, saveUrl, env)), List.of(), List.of());
            env = env.merge(List.of(), Proxy.arrayFrom(fetchArrayLike(object, "proxy", resolveBase, saveUrl, env)), List.of());
            fetchArrayLike(object, "rules", resolveBase, saveUrl, env);
            fetchArrayLike(object, "doh", resolveBase, saveUrl, env);
            enqueueRemoteString(object, "flags", resolveBase, saveUrl, env);
            enqueueRemoteString(object, "ads", resolveBase, saveUrl, env);
            if (object.has("hosts") && object.get("hosts").isJsonPrimitive()) enqueueRemoteString(object, "hosts", resolveBase, saveUrl, env);
            else env = env.merge(List.of(), List.of(), Json.safeListString(object, "hosts"));
            // 服务型相对地址：抓成文件也用不上，报清单不静默
            noteService(Json.safeString(object, "danmaku"), "danmaku");
            for (JsonElement item : array(object, "parses")) noteService(string(item, "url"), "parses");
            // 仓库：子配置递归（相对/绝对都下，它是配置入口），环境继承父配置
            for (JsonElement item : array(object, "urls")) {
                String url = string(item, "url");
                if (url.isBlank()) continue;
                String ref = normalizeRef(url);
                if (isPlaceholder(ref)) {
                    note("未入包（运行时占位符）：" + ref);
                    continue;
                }
                List<String> alias = refKind(ref) != 0 ? aliasFor(saveUrl, resolveBase, ref) : absolute && isAbsolute(ref) ? mirrorSegments(ref) : null;
                if (refKind(ref) > 1 || (absolute && isAbsolute(ref))) addRewrite(url.trim(), relativeForm(saveUrl, alias, queryOf(ref)));
                enqueue(resolve(resolveBase, ref), Kind.CONFIG, task.origin, false, env, null, alias);
            }
            enqueueRef(resolveBase, saveUrl, Json.safeString(object, "spider"), true, env, Origin.FILE, null);
            enqueueRef(resolveBase, saveUrl, Json.safeString(object, "wallpaper"), false, env, Origin.FILE, null);
            enqueueRef(resolveBase, saveUrl, Json.safeString(object, "logo"), false, env, Origin.FILE, null);
            for (JsonElement item : array(object, "sites")) scanSite(resolveBase, saveUrl, item, env);
            for (JsonElement item : array(object, "lives")) scanLive(resolveBase, saveUrl, item, env);
            scanGeneric(resolveBase, saveUrl, object, env, "");
            return applyRewrites(text, true);
        } finally {
            rewrites.remove();
        }
    }

    private String applyRewrites(String text, boolean json) {
        String out = text;
        if (json) {
            // JSON 转义的相对标记对齐成 Decoder.fix 能展开的形式
            out = out.replace("\\u002e\\u002e/", "../").replace("\\u002e/", "./")
                    .replace("..\\/", "../").replace(".\\/", "./");
        }
        Map<String, String> map = rewrites.get();
        if (map != null) {
            for (Map.Entry<String, String> entry : map.entrySet()) {
                String from = entry.getKey();
                String to = entry.getValue();
                out = out.replace("\"" + from + "\"", "\"" + to + "\"");
                out = out.replace("'" + from + "'", "'" + to + "'");
                out = out.replace("\"" + from.replace("/", "\\/") + "\"", "\"" + to + "\"");
                if (!json) out = out.replace("=" + from, "=" + to).replace("," + from, "," + to);
            }
        }
        return out;
    }

    private void addRewrite(String from, String to) {
        Map<String, String> map = rewrites.get();
        if (map != null && from != null && to != null && !from.equals(to)) map.put(from, to);
    }

    private void note(String text) {
        synchronized (stateLock) {
            if (notes.add(text)) failed.add(text);
        }
    }

    private void warn(String text) {
        synchronized (stateLock) {
            if (!warnings.contains(text)) warnings.add(text);
        }
    }

    private void noteService(String value, String field) {
        if (value == null || value.isBlank()) return;
        String ref = normalizeRef(value);
        // parses 的 Web 是嗅探标记、不是地址；绝对/协议相对服务地址保留原样，不下不报
        if (field.equals("parses") && ref.equalsIgnoreCase("web")) return;
        int kind = refKind(ref);
        if (kind == 0 || kind == 4) return;
        note("未入包（服务地址 " + field + "）：" + ref);
    }

    // 相对写法归一：trim、__JS1__/__JS2__ 还原、反斜杠、%2e 点段
    private String normalizeRef(String value) {
        if (value == null) return "";
        String ref = value.trim().replace("__JS1__", "./").replace("__JS2__", "../").replace('\\', '/');
        String lower = ref.toLowerCase(Locale.ROOT);
        if (lower.startsWith("%2e%2e/")) ref = "../" + ref.substring(6);
        else if (lower.startsWith("%2e/")) ref = "./" + ref.substring(3);
        return ref;
    }

    private boolean isPlaceholder(String ref) {
        return ref.contains("{") || ref.contains("${");
    }

    // 0 非相对 / 1 ./ ../ / 2 裸名 / 3 根相对 / 4 协议相对
    private int refKind(String ref) {
        if (ref == null || ref.isEmpty() || ref.startsWith("#") || ref.startsWith("$") || ref.startsWith("{")) return 0;
        if (ref.startsWith("./") || ref.startsWith("../")) return 1;
        if (ref.startsWith("//")) return 4;
        if (SCHEME.matcher(ref).find()) return 0;
        if (ref.startsWith("/")) return 3;
        return 2;
    }

    private String queryOf(String ref) {
        int query = ref.indexOf('?');
        return query < 0 ? "" : ref.substring(query);
    }

    // 引用在包内的期望位置：./ ../ 按引用方目录展开；裸名同目录；根/协议相对按镜像位置
    private List<String> aliasFor(String saveUrl, String resolveBase, String ref) {
        int kind = refKind(ref);
        String path = stripQuery(ref);
        if (kind == 1) return expectedSegments(saveUrl, path);
        if (kind == 2) return expectedSegments(saveUrl, "./" + path);
        return mirrorSegments(resolve(resolveBase, path));
    }

    // 包内相对形式：从引用方落盘目录到目标位置的 ../ 链
    private String relativeForm(String saveUrl, List<String> alias, String query) {
        List<String> base = mirrorSegments(saveUrl);
        List<String> dir = base.subList(0, base.size() - 1);
        int common = 0;
        while (common < dir.size() && common < alias.size() && dir.get(common).equalsIgnoreCase(alias.get(common))) common++;
        StringBuilder form = new StringBuilder();
        for (int i = common; i < dir.size(); i++) form.append("../");
        if (form.length() == 0) form.append("./");
        form.append(String.join("/", alias.subList(common, alias.size())));
        return form + query;
    }

    // 已知文件字段的相对引用统一入口：query 保留下载、占位符处理、非 ./ 写法登记改写。
    // jar=true 时按 ; 分段（url;md5 / url;md5文件地址）。
    private void enqueueRef(String resolveBase, String saveUrl, String value, boolean jar, Env env, Origin origin, Map<String, String> headers) {
        if (value == null || value.isBlank()) return;
        String[] parts = jar ? value.split(";") : new String[]{value};
        for (int i = 0; i < parts.length; i++) {
            String raw = parts[i].trim();
            if (raw.isEmpty()) continue;
            if (i > 0 && raw.matches("[0-9a-fA-F]{32}")) continue;
            enqueueOneRef(resolveBase, saveUrl, raw, env, origin, headers, jar && i > 0);
        }
    }

    private void enqueueOneRef(String resolveBase, String saveUrl, String raw, Env env, Origin origin, Map<String, String> headers) {
        enqueueOneRef(resolveBase, saveUrl, raw, env, origin, headers, false);
    }

    private boolean isAbsolute(String ref) {
        String lower = ref.toLowerCase(Locale.ROOT);
        return lower.startsWith("http://") || lower.startsWith("https://");
    }

    private void enqueueOneRef(String resolveBase, String saveUrl, String raw, Env env, Origin origin, Map<String, String> headers, boolean md5) {
        String ref = normalizeRef(raw);
        int kind = refKind(ref);
        if (kind == 0 && !(absolute && isAbsolute(ref))) return;
        if (isPlaceholder(ref)) {
            enqueuePlaceholder(resolveBase, saveUrl, ref, env, origin, headers, md5);
            return;
        }
        List<String> alias = kind == 0 ? mirrorSegments(ref) : aliasFor(saveUrl, resolveBase, ref);
        if (kind > 1 || kind == 0) addRewrite(raw, relativeForm(saveUrl, alias, queryOf(ref)));
        enqueue(kind == 0 ? ref : resolve(resolveBase, ref), Kind.FILE, origin, false, env, headers, alias, md5);
        scanQueryRefs(resolveBase, saveUrl, ref, env);
    }

    // {date} 按 LiveApi 口径展开昨天/今天/明天；{id}/{name} 等逐频道占位符无法静态展开，报清单。
    private void enqueuePlaceholder(String resolveBase, String saveUrl, String ref, Env env, Origin origin, Map<String, String> headers, boolean md5) {
        String rest = ref.replace("{date}", "");
        if (ref.contains("{date}") && !rest.contains("{")) {
            DateTimeFormatter format = DateTimeFormatter.ofPattern("yyyy-MM-dd", Locale.ROOT);
            for (int offset = -1; offset <= 1; offset++) {
                String dated = ref.replace("{date}", LocalDate.now().plusDays(offset).format(format));
                List<String> alias = refKind(dated) == 0 ? mirrorSegments(dated) : aliasFor(saveUrl, resolveBase, dated);
                if (refKind(dated) > 1 || refKind(dated) == 0) addRewrite(ref, relativeForm(saveUrl, alias, queryOf(dated)).replaceAll("\\d{4}-\\d{2}-\\d{2}", "{date}"));
                enqueue(refKind(dated) == 0 ? dated : resolve(resolveBase, dated), Kind.FILE, origin, false, env, headers, alias, md5);
            }
            return;
        }
        if (md5) warn("md5 未下载，不影响加载（运行时占位符）：" + ref);
        else note("未入包（运行时占位符）：" + ref);
    }

    // BaseConfig.fetchArray 口径：字符串值/字符串数组项是远程 JSON 数组引用。
    private JsonArray fetchArrayLike(JsonObject object, String key, String resolveBase, String saveUrl, Env env) {
        if (!object.has(key)) return new JsonArray();
        JsonElement element = object.get(key);
        if (element.isJsonObject()) return new JsonArray();
        JsonArray result = new JsonArray();
        if (element.isJsonPrimitive()) {
            result.addAll(fetchRef(element.getAsString(), resolveBase, saveUrl, env));
            return result;
        }
        for (JsonElement item : element.getAsJsonArray()) {
            if (item.isJsonPrimitive()) result.addAll(fetchRef(item.getAsString(), resolveBase, saveUrl, env));
            else if (item.isJsonObject()) result.add(item);
        }
        return result;
    }

    private JsonArray fetchRef(String ref, String resolveBase, String saveUrl, Env env) {
        String value = normalizeRef(ref);
        if (value.isEmpty() || isPlaceholder(value)) return new JsonArray();
        int kind = refKind(value);
        String resolved = kind != 0 ? resolve(resolveBase, value) : value;
        Exception last = null;
        for (int attempt = 0; attempt < MAX_ATTEMPTS && !cancelled; attempt++) {
            try {
                Task refTask = new Task(resolved, Kind.FILE, Origin.FILE, false, env, null);
                Fetched fetched = fetch(refTask);
                String text = new String(fetched.bytes(), fetched.charset());
                if (kind != 0 || (absolute && isAbsolute(value))) {
                    List<String> alias = kind == 0 ? mirrorSegments(value) : aliasFor(saveUrl, resolveBase, value);
                    if (kind > 1 || kind == 0) addRewrite(ref.trim(), relativeForm(saveUrl, alias, queryOf(value)));
                    saveFetched(resolved, alias, fetched.bytes());
                }
                JsonElement parsed = Json.parse(text);
                if (parsed.isJsonArray() || parsed.isJsonObject()) scanGeneric(resolved, resolved, parsed, env, "");
                return parsed.isJsonArray() ? parsed.getAsJsonArray() : new JsonArray();
            } catch (Exception e) {
                last = e;
                if (cancelled || attempt == MAX_ATTEMPTS - 1 || !retryableError(e)) break;
                backoff(attempt);
            }
        }
        if (!cancelled && last != null) registerFailedRef(resolved, env, last);
        return new JsonArray();
    }

    // headers/proxy/rules/doh 远程引用取回失败：登记为可重试失败任务，
    // 「重试失败项」时按普通文件补下入包。
    private void registerFailedRef(String url, Env env, Exception e) {
        synchronized (stateLock) {
            Task existing = seen.get(url);
            if (existing != null) {
                existing.probe = false;
                existing.md5 = false;
                if (existing.finished && !existing.failedOnce) return;
                if (!failedTasks.contains(existing) && !existing.queued && !existing.running) {
                    failed.add(url + "（" + message(e) + "）");
                    failedTasks.add(existing);
                }
                return;
            }
            List<String> mirror = mirrorSegments(url);
            if (!claim(mirror, url)) return;
            Task task = new Task(url, Kind.FILE, Origin.FILE, false, env, null);
            task.finished = true;
            task.failedOnce = true;
            seen.put(url, task);
            failed.add(url + "（" + message(e) + "）");
            failedTasks.add(task);
        }
    }

    // 远程引用文件已取回，直接落盘并登记，避免队列重复下载。
    private void saveFetched(String url, List<String> alias, byte[] bytes) throws IOException {
        Task task;
        synchronized (stateLock) {
            if (seen.containsKey(url)) return;
            List<String> mirror = mirrorSegments(url);
            if (!claim(mirror, url)) return;
            task = new Task(url, Kind.FILE, Origin.FILE, false, baseEnv(), null);
            if (alias != null && !alias.equals(mirror) && claim(alias, url)) task.aliases.add(alias);
            task.finished = true;
            seen.put(url, task);
        }
        try {
            writeToTargets(task, bytes);
        } catch (IOException e) {
            synchronized (stateLock) {
                if (seen.get(url) == task) seen.remove(url);
            }
            throw e;
        }
        addSuccess(mirrorPath(url));
    }

    private void enqueueRemoteString(JsonObject object, String key, String resolveBase, String saveUrl, Env env) {
        if (!object.has(key) || !object.get(key).isJsonPrimitive()) return;
        enqueueOneRef(resolveBase, saveUrl, object.get(key).getAsString(), env, Origin.FILE, null);
    }

    private void scanSite(String resolveBase, String saveUrl, JsonElement item, Env env) {
        enqueueRef(resolveBase, saveUrl, string(item, "jar"), true, env, Origin.FILE, null);
        enqueueApi(resolveBase, saveUrl, string(item, "api"), env);
        scanExt(resolveBase, saveUrl, item, env);
        noteService(string(item, "click"), "click");
        noteService(string(item, "playUrl"), "playUrl");
    }

    private void scanLive(String resolveBase, String saveUrl, JsonElement item, Env env) {
        enqueueRef(resolveBase, saveUrl, string(item, "jar"), true, env, Origin.FILE, null);
        enqueueApi(resolveBase, saveUrl, string(item, "api"), env);
        scanExt(resolveBase, saveUrl, item, env);
        // 直播源文件与 LiveParser 同口径：Auth.NONE + 源自带 headers/ua/origin/referer
        enqueueRef(resolveBase, saveUrl, string(item, "url"), false, env, Origin.LIVE_FILE, liveHeaders(item));
        enqueueRef(resolveBase, saveUrl, string(item, "logo"), false, env, Origin.FILE, null);
        for (String epg : string(item, "epg").split(",")) enqueueRef(resolveBase, saveUrl, epg, false, env, Origin.FILE, null);
        noteService(string(item, "click"), "click");
        if (item != null && item.isJsonObject() && item.getAsJsonObject().has("catchup")) {
            JsonElement catchup = item.getAsJsonObject().get("catchup");
            if (catchup.isJsonObject()) noteService(string(catchup, "source"), "catchup");
            else if (catchup.isJsonPrimitive()) noteService(catchup.getAsString(), "catchup");
        }
        // groups/channel 内嵌频道：logo/epg/urls 相对引用
        scanGeneric(resolveBase, saveUrl, item, env, "");
    }

    private Map<String, String> liveHeaders(JsonElement item) {
        Map<String, String> headers = new HashMap<>();
        if (item != null && item.isJsonObject() && item.getAsJsonObject().has("header")) {
            JsonElement header = item.getAsJsonObject().get("header");
            Map<String, String> map = header.isJsonObject() ? Json.toMap(header) : header.isJsonPrimitive() ? Json.toMap(header.getAsString()) : null;
            if (map != null) headers.putAll(map);
        }
        putHeader(headers, "User-Agent", string(item, "ua"));
        putHeader(headers, "Origin", string(item, "origin"));
        putHeader(headers, "Referer", string(item, "referer"));
        return headers.isEmpty() ? null : headers;
    }

    private void putHeader(Map<String, String> headers, String key, String value) {
        if (value != null && !value.isEmpty()) headers.put(key, value);
    }

    private static final Set<String> SERVICE_KEYS = Set.of("danmaku", "click", "playUrl", "source");

    // 兜底：所有字符串值里形似相对文件的引用（未知字段也覆盖）；复合串分段、字符串中间引用也抓
    private void scanGeneric(String resolveBase, String saveUrl, JsonElement element, Env env, String key) {
        if (element == null) return;
        if (element.isJsonObject()) {
            for (Map.Entry<String, JsonElement> entry : element.getAsJsonObject().entrySet()) {
                if (key.equals("parses") && entry.getKey().equals("url")) continue;
                scanGeneric(resolveBase, saveUrl, entry.getValue(), env, entry.getKey());
            }
        } else if (element.isJsonArray()) {
            for (JsonElement item : element.getAsJsonArray()) scanGeneric(resolveBase, saveUrl, item, env, key);
        } else if (element.isJsonPrimitive() && element.getAsJsonPrimitive().isString()) {
            if (SERVICE_KEYS.contains(key)) return;
            String value = element.getAsString().trim();
            boolean jarField = key.equals("spider") || key.equals("jar");
            String[] parts = value.split("[;,]");
            for (int i = 0; i < parts.length; i++) {
                String ref = normalizeRef(parts[i]);
                boolean stream = key.equals("urls") && (STREAM_EXTS.contains(extOf(ref)) || extOf(ref).equals("m3u8"));
                if (!stream && (refKind(ref) != 0 || (absolute && isAbsolute(ref))) && FILE_EXTS.contains(extOf(ref)) && !isPlaceholder(ref)) enqueueOneRef(resolveBase, saveUrl, parts[i].trim(), env, Origin.FILE, null, jarField && i > 0);
            }
            if (absolute) {
                Matcher abs = ABS_FILE.matcher(value);
                while (abs.find()) if (!isPlaceholder(abs.group())) enqueueOneRef(resolveBase, saveUrl, abs.group(), env, Origin.FILE, null);
            }
            Matcher matcher = EMBED_REL.matcher(value);
            int semi = jarField ? value.indexOf(';') : -1;
            while (matcher.find()) {
                // jar 的 ;md5 段已按 md5 口径入队，嵌入扫描不再当普通文件重复入队
                if (semi >= 0 && matcher.start() > semi) continue;
                String ref = normalizeRef(matcher.group());
                if (!isPlaceholder(ref)) enqueueOneRef(resolveBase, saveUrl, matcher.group(), env, Origin.FILE, null);
            }
        }
    }

    private void enqueueApi(String resolveBase, String saveUrl, String api, Env env) {
        String ref = normalizeRef(api);
        if (refKind(ref) == 0 && !(absolute && isAbsolute(ref))) return;
        String path = stripQuery(ref).toLowerCase(Locale.ROOT);
        boolean script = path.endsWith(".py") || path.endsWith(".pyw") || path.endsWith(".js") || path.endsWith(".mjs")
                || path.endsWith(".cjs") || path.endsWith(".jsx") || path.contains(".js/") || path.contains(".py/")
                || (extOf(ref).isEmpty() && path.contains("/"));
        if (script) enqueueOneRef(resolveBase, saveUrl, api.trim(), env, Origin.FILE, null);
        else scanQueryRefs(resolveBase, saveUrl, ref, env);
    }

    // ext 字符串/对象/数组：字符串是文件地址（或内嵌 JSON），对象数组里相对文件引用一并下
    private void scanExt(String resolveBase, String saveUrl, JsonElement item, Env env) {
        if (item == null || !item.isJsonObject() || !item.getAsJsonObject().has("ext")) return;
        JsonElement ext = item.getAsJsonObject().get("ext");
        if (ext.isJsonPrimitive() && ext.getAsJsonPrimitive().isString()) {
            String value = ext.getAsString();
            String ref = normalizeRef(value);
            if ((refKind(ref) != 0 || (absolute && isAbsolute(ref))) && !value.trim().startsWith("{") && !value.trim().startsWith("[")) enqueueOneRef(resolveBase, saveUrl, value.trim(), env, Origin.FILE, null);
            else {
                Matcher matcher = EMBED_REL.matcher(value);
                while (matcher.find()) enqueueOneRef(resolveBase, saveUrl, matcher.group(), env, Origin.FILE, null);
            }
        } else {
            scanGeneric(resolveBase, saveUrl, ext, env, "ext");
        }
    }

    // drpy 式 ./x.js?y=./z ：query 里的相对引用按配置目录解析一并下
    private void scanQueryRefs(String resolveBase, String saveUrl, String value, Env env) {
        int query = value.indexOf('?');
        if (query < 0) return;
        Matcher matcher = EMBED_REL.matcher(value.substring(query + 1).replace("&", " "));
        while (matcher.find()) enqueueOneRef(resolveBase, saveUrl, matcher.group(), env, Origin.FILE, null);
    }

    // ---------- 文件内容递归 ----------

    // 返回改写后文本（直播 txt/m3u 里非 ./ 引用改写），无改写返回 null 保留原始字节
    private String scanFile(String base, String text, Env env) {
        String ext = extOf(base);
        rewrites.set(new HashMap<>());
        try {
            switch (ext) {
                case "js", "mjs", "cjs", "jsx" -> scanJs(base, text, env);
                case "py", "pyw" -> scanPy(base, text, env);
                case "txt", "m3u", "m3u8" -> scanLiveText(base, text, env);
                case "xml", "html", "htm" -> scanMarkup(base, text, env);
                case "css" -> scanCss(base, text, env);
                default -> scanGenericText(base, text, env);
            }
            String rewritten = applyRewrites(text, false);
            return rewritten.equals(text) ? null : rewritten;
        } finally {
            rewrites.remove();
        }
    }

    private static final Pattern JS_IMPORT = Pattern.compile("(?:import|export)[^'\"`;]*?from\\s*['\"`]([^'\"`]+)['\"`]|import\\s*['\"`]([^'\"`]+)['\"`]|require\\(\\s*['\"`]([^'\"`]+)['\"`]\\s*\\)|import\\(\\s*['\"`]([^'\"`]+)['\"`]\\s*\\)|fetch\\(\\s*['\"`]([^'\"`]+)['\"`]");
    private static final Pattern PY_IMPORT = Pattern.compile("(?m)^\\s*(?:from\\s+(\\.+[\\w.]*|[A-Za-z_]\\w*(?:\\.\\w+)*)\\s+import\\s+([^\\n#]+)|import\\s+([^\\n#]+))");
    private static final Pattern PY_FILE = Pattern.compile("['\"]([\\w./-]+\\.(?:txt|json|dat|db|csv|md|xml|ya?ml|bin))['\"]", Pattern.CASE_INSENSITIVE);
    private static final Pattern LIVE_ATTR = Pattern.compile("(?:tvg-logo|tvg-url|url-tvg|catchup-source|license_key|logo|epg)=\"([^\"]+)\"|#EXT-X-KEY:[^\\n]*URI=\"([^\"]+)\"", Pattern.CASE_INSENSITIVE);
    private static final Pattern MARKUP_SRC = Pattern.compile("(?:src|href|icon)=\"([^\"]+)\"", Pattern.CASE_INSENSITIVE);
    private static final Pattern CSS_URL = Pattern.compile("url\\(\\s*['\"]?([^'\")]+)['\"]?\\s*\\)", Pattern.CASE_INSENSITIVE);
    private static final Set<String> STREAM_EXTS = Set.of("ts", "flv", "mkv", "mp4", "webm", "aac", "mp3");

    private void scanJs(String base, String text, Env env) {
        Matcher matcher = JS_IMPORT.matcher(text);
        while (matcher.find()) {
            String ref = firstGroup(matcher);
            if (ref == null) continue;
            String normalized = normalizeRef(ref);
            if (refKind(normalized) == 1 || refKind(normalized) == 3 || refKind(normalized) == 4 || (absolute && isAbsolute(normalized))) {
                enqueueOneRef(base, base, ref, env, Origin.FILE, null);
            } else if (refKind(normalized) == 2 && !normalized.startsWith("@")) {
                // 裸包名/裸路径：宿主 Module.normalize 按入口目录解析，探活几种形态
                for (String candidate : new String[]{"./" + normalized, "./" + normalized + ".js", "./" + normalized + "/index.js"}) {
                    enqueue(resolve(base, candidate), Kind.FILE, Origin.FILE, true, env, null, expectedSegments(base, candidate));
                }
            }
        }
        scanGenericText(base, text, env);
    }

    private void scanPy(String base, String text, Env env) {
        Matcher matcher = PY_IMPORT.matcher(text);
        while (matcher.find()) {
            if (matcher.group(1) != null) {
                String module = matcher.group(1);
                if (module.startsWith(".")) {
                    int dots = 0;
                    while (dots < module.length() && module.charAt(dots) == '.') dots++;
                    String prefix = "../".repeat(Math.max(0, dots - 1));
                    String rest = module.substring(dots).replace('.', '/');
                    if (!rest.isEmpty()) probePy(base, prefix + rest, env);
                    for (String name : matcher.group(2).split(",")) {
                        String item = name.trim().split("\\s+")[0].replaceAll("[()]", "");
                        if (!item.isEmpty() && !item.equals("*")) probePy(base, prefix + (rest.isEmpty() ? item : rest + "/" + item), env);
                    }
                } else if (!PY_STDLIB.contains(module.split("\\.")[0])) {
                    probePy(base, module.replace('.', '/'), env);
                }
            } else if (matcher.group(3) != null) {
                for (String name : matcher.group(3).split(",")) {
                    String module = name.trim().split("\\s+")[0];
                    if (!module.isEmpty() && !PY_STDLIB.contains(module.split("\\.")[0])) probePy(base, module.replace('.', '/'), env);
                }
            }
        }
        // open()/getDependence 等裸数据文件：探活下，缺失不报（可能是运行时生成）
        Matcher files = PY_FILE.matcher(text);
        while (files.find()) {
            String ref = normalizeRef(files.group(1));
            if (refKind(ref) == 1) enqueueOneRef(base, base, files.group(1), env, Origin.FILE, null);
            else if (refKind(ref) == 2) enqueue(resolve(base, "./" + ref), Kind.FILE, Origin.FILE, true, env, null, expectedSegments(base, "./" + ref));
        }
        scanGenericText(base, text, env);
    }

    private void probePy(String base, String path, Env env) {
        String file = (path.startsWith("../") ? path : "./" + path) + ".py";
        String init = (path.startsWith("../") ? path : "./" + path) + "/__init__.py";
        enqueue(resolve(base, file), Kind.FILE, Origin.FILE, true, env, null, expectedSegments(base, file));
        enqueue(resolve(base, init), Kind.FILE, Origin.FILE, true, env, null, expectedSegments(base, init));
    }

    // 直播 txt/m3u/m3u8 内容：logo/epg/catchup/DRM key 相对引用、嵌套直播源；频道流地址不下
    private void scanLiveText(String base, String text, Env env) {
        Matcher attrs = LIVE_ATTR.matcher(text);
        while (attrs.find()) {
            String ref = firstGroup(attrs);
            if (ref == null) continue;
            String normalized = normalizeRef(ref);
            if (refKind(normalized) != 0) enqueueOneRef(base, base, ref, env, Origin.FILE, null);
            else if (absolute && isAbsolute(normalized) && FILE_EXTS.contains(extOf(normalized)) && !isPlaceholder(normalized)) enqueueOneRef(base, base, ref, env, Origin.FILE, null);
        }
        for (String line : text.split("\\R")) {
            String value = line.trim();
            int comma = value.lastIndexOf(',');
            if (comma > 0) value = value.substring(comma + 1).trim();
            String ref = normalizeRef(value);
            if (refKind(ref) != 0 && !STREAM_EXTS.contains(extOf(ref))
                    && (extOf(ref).equals("m3u") || extOf(ref).equals("m3u8") || extOf(ref).equals("txt") || extOf(ref).equals("xml"))) {
                enqueueOneRef(base, base, value, env, Origin.LIVE_FILE, null);
            }
        }
        Matcher matcher = EMBED_REL.matcher(text);
        while (matcher.find()) {
            String ref = normalizeRef(matcher.group());
            if (!STREAM_EXTS.contains(extOf(ref)) && !isPlaceholder(ref)) enqueueOneRef(base, base, matcher.group(), env, Origin.FILE, null);
        }
    }

    private void scanMarkup(String base, String text, Env env) {
        Matcher matcher = MARKUP_SRC.matcher(text);
        while (matcher.find()) {
            String ref = normalizeRef(matcher.group(1));
            if ((refKind(ref) != 0 || (absolute && isAbsolute(ref))) && FILE_EXTS.contains(extOf(ref))) enqueueOneRef(base, base, matcher.group(1), env, Origin.FILE, null);
        }
        scanGenericText(base, text, env);
    }

    private void scanCss(String base, String text, Env env) {
        Matcher matcher = CSS_URL.matcher(text);
        while (matcher.find()) {
            String ref = normalizeRef(matcher.group(1));
            if (refKind(ref) != 0 || (absolute && isAbsolute(ref))) enqueueOneRef(base, base, matcher.group(1), env, Origin.FILE, null);
        }
        scanGenericText(base, text, env);
    }

    private void scanGenericText(String base, String text, Env env) {
        if (absolute) {
            Matcher abs = ABS_FILE.matcher(text);
            while (abs.find()) if (!isPlaceholder(abs.group())) enqueueOneRef(base, base, abs.group(), env, Origin.FILE, null);
        }
        Matcher matcher = REL_FILE.matcher(text);
        while (matcher.find()) enqueueOneRef(base, base, matcher.group(1), env, Origin.FILE, null);
        Matcher embed = EMBED_REL.matcher(text);
        while (embed.find()) {
            String ref = normalizeRef(embed.group());
            if (!isPlaceholder(ref)) enqueueOneRef(base, base, embed.group(), env, Origin.FILE, null);
        }
    }

    private String firstGroup(Matcher matcher) {
        for (int i = 1; i <= matcher.groupCount(); i++) if (matcher.group(i) != null) return matcher.group(i);
        return null;
    }

    // ---------- 落盘（临时文件 + 改名，失败/取消不毁旧副本） ----------

    private List<List<String>> targets(Task task) {
        List<List<String>> targets = new ArrayList<>();
        targets.add(mirrorSegments(task.url));
        targets.addAll(task.aliases);
        return targets;
    }

    private void writeToTargets(Task task, byte[] bytes) throws IOException {
        for (List<String> segments : targets(task)) {
            Temp temp = createTemp(segments);
            try {
                try (OutputStream out = openStream(temp.file)) {
                    out.write(bytes);
                }
                commit(temp);
            } catch (IOException e) {
                temp.file.delete();
                throw e;
            }
        }
    }

    private void streamToTargets(Task task) throws Exception {
        List<List<String>> targets = targets(task);
        Temp primary = createTemp(targets.get(0));
        List<Temp> temps = new ArrayList<>();
        temps.add(primary);
        try {
            try (InputStream in = openSource(task); OutputStream out = openStream(primary.file)) {
                copy(in, out);
            }
            if (!task.noScan && extOf(task.url).isEmpty()) scanBinaryTemp(task, primary);
            for (int i = 1; i < targets.size(); i++) {
                Temp alias = createTemp(targets.get(i));
                temps.add(alias);
                try (InputStream in = openInput(primary.file); OutputStream out = openStream(alias.file)) {
                    copy(in, out);
                }
            }
            for (int i = temps.size() - 1; i >= 0; i--) commit(temps.get(i));
        } catch (Exception e) {
            for (Temp temp : temps) temp.file.delete();
            throw e;
        }
    }

    // 无扩展名文件按二进制原样保存；内容像 JSON 时顺带扫一层相对引用。
    private void scanBinaryTemp(Task task, Temp temp) {
        try {
            if (temp.file.length() > 2 * 1024 * 1024) return;
            byte[] bytes;
            try (InputStream in = openInput(temp.file)) {
                bytes = readAll(in);
            }
            String text = new String(bytes, StandardCharsets.UTF_8).trim();
            if (text.startsWith("{") || text.startsWith("[")) scanGenericText(task.url, text, task.env);
        } catch (Exception ignored) {
        }
    }

    private InputStream openSource(Task task) throws Exception {
        String scheme = UriUtil.scheme(task.url);
        if (scheme.equals("file")) return new FileInputStream(Path.local(task.url));
        if (scheme.equals("assets")) return context.getAssets().open(assetPath(task.url));
        String fetchUrl = task.url;
        if (scheme.equals("proxy")) {
            Server.get().start();
            fetchUrl = UrlUtil.convert(task.url);
        }
        Call call = task.env.client().newCall(buildRequest(task, fetchUrl, true));
        setCurrent(call);
        Response res = call.execute();
        if (!res.isSuccessful() || res.body() == null) {
            int code = res.code();
            res.close();
            clearCurrent(call);
            throw new HttpException(code);
        }
        InputStream in = res.body().byteStream();
        return new InputStream() {
            @Override
            public int read() throws IOException {
                return in.read();
            }

            @Override
            public int read(byte[] b, int off, int len) throws IOException {
                return in.read(b, off, len);
            }

            @Override
            public void close() throws IOException {
                try {
                    in.close();
                } finally {
                    res.close();
                    clearCurrent(call);
                }
            }
        };
    }

    private record Temp(DocumentFile dir, DocumentFile file, String name) {
    }

    private Temp createTemp(List<String> segments) throws IOException {
        DocumentFile dir = ensureDir(segments.subList(0, segments.size() - 1));
        String name = segments.get(segments.size() - 1);
        String tempName = ".lptmp-" + UUID.randomUUID();
        DocumentFile file = dir.createFile("application/octet-stream", tempName);
        if (file == null) throw new IOException("create file failed: " + name);
        if (!tempName.equals(file.getName())) {
            file.delete();
            throw new IOException("create file renamed: " + name);
        }
        return new Temp(dir, file, name);
    }

    private void commit(Temp temp) throws IOException {
        if (cancelled) throw new IOException("cancelled");
        DocumentFile existing = temp.dir.findFile(temp.name);
        if (existing != null) {
            if (existing.isDirectory()) throw new IOException("path is directory: " + temp.name);
            if (!existing.delete()) throw new IOException("delete old failed: " + temp.name);
        }
        if (!temp.file.renameTo(temp.name) || !temp.name.equals(temp.file.getName())) throw new IOException("rename failed: " + temp.name);
    }

    private DocumentFile ensureDir(List<String> segments) throws IOException {
        synchronized (dirs) {
            return ensureDirLocked(segments);
        }
    }

    private DocumentFile ensureDirLocked(List<String> segments) throws IOException {
        DocumentFile dir = staging;
        if (dir == null) throw new IOException("staging gone");
        StringBuilder key = new StringBuilder();
        for (String segment : segments) {
            key.append('/').append(segment.toLowerCase(Locale.ROOT));
            DocumentFile cached = dirs.get(key.toString());
            if (cached == null) {
                cached = dir.findFile(segment);
                if (cached != null && !cached.isDirectory()) throw new IOException("path is file: " + segment);
                if (cached == null) {
                    cached = dir.createDirectory(segment);
                    if (cached == null) throw new IOException("create dir failed: " + segment);
                    if (!segment.equals(cached.getName())) {
                        cached.delete();
                        throw new IOException("create dir renamed: " + segment);
                    }
                }
                dirs.put(key.toString(), cached);
            }
            dir = cached;
        }
        return dir;
    }

    private OutputStream openStream(DocumentFile file) throws IOException {
        OutputStream out = context.getContentResolver().openOutputStream(file.getUri(), "wt");
        if (out == null) throw new IOException("open output failed: " + file.getName());
        return out;
    }

    private InputStream openInput(DocumentFile file) throws IOException {
        InputStream in = context.getContentResolver().openInputStream(file.getUri());
        if (in == null) throw new IOException("open input failed: " + file.getName());
        return in;
    }

    private String mirrorPath(String url) {
        return String.join("/", mirrorSegments(url));
    }

    // 镜像 host+path（编码段原样保留，如 %20），保持相对结构；
    // 非默认端口/http 另加后缀，避免与 https 同路径碰撞。
    private List<String> mirrorSegments(String url) {
        Uri uri = Uri.parse(url);
        String scheme = UriUtil.scheme(url);
        List<String> segments = new ArrayList<>();
        if (scheme.equals("http") || scheme.equals("https")) {
            String host = uri.getHost();
            String dir = host == null || host.isEmpty() ? "local" : host.toLowerCase(Locale.ROOT);
            int port = uri.getPort();
            if (port > 0 && port != (scheme.equals("https") ? 443 : 80)) dir += "_" + port;
            if (scheme.equals("http")) dir += "_http";
            segments.add(sanitize(dir));
        } else {
            segments.add(sanitize(scheme.isEmpty() ? "local" : scheme));
        }
        String encodedPath = uri.getEncodedPath();
        if (encodedPath != null) for (String segment : encodedPath.split("/")) if (!segment.isEmpty()) segments.add(sanitize(segment));
        if (segments.size() == 1 || stripQuery(url).endsWith("/")) segments.add("config.json");
        return segments;
    }

    // 包内相对引用期望位置：以引用方落盘目录为基准展开 ./ ../（可越过 host 根到选中目录）。
    private List<String> expectedSegments(String baseUrl, String ref) {
        List<String> base = mirrorSegments(baseUrl);
        List<String> segments = new ArrayList<>(base.subList(0, base.size() - 1));
        for (String part : ref.split("/")) {
            if (part.isEmpty() || part.equals(".")) continue;
            if (part.equals("..")) {
                if (!segments.isEmpty()) segments.remove(segments.size() - 1);
            } else segments.add(sanitize(part));
        }
        if (segments.isEmpty()) segments.add("config.json");
        return segments;
    }

    private String sanitize(String segment) {
        String cleaned = segment.replaceAll("[\\\\/:*?\"<>|\\p{Cntrl}]", "_").trim();
        if (cleaned.isEmpty() || cleaned.equals(".") || cleaned.equals("..")) return "_";
        if (cleaned.length() > 180) cleaned = cleaned.substring(0, 160) + "-" + Integer.toHexString(segment.hashCode());
        return cleaned;
    }

    // ---------- 工具 ----------

    private String resolve(String base, String ref) {
        return UriUtil.resolve(base, ref);
    }

    private String stripQuery(String value) {
        int query = value.indexOf('?');
        int fragment = value.indexOf('#');
        int end = query < 0 ? value.length() : query;
        if (fragment >= 0) end = Math.min(end, fragment);
        return value.substring(0, end);
    }

    private String extOf(String value) {
        String path = stripQuery(value);
        int dot = path.lastIndexOf('.');
        int slash = path.lastIndexOf('/');
        if (dot < 0 || dot < slash) return "";
        return path.substring(dot + 1).toLowerCase(Locale.ROOT);
    }

    private boolean isTextFile(String url) {
        return TEXT_EXTS.contains(extOf(url));
    }

    private JsonArray array(JsonObject object, String key) {
        JsonElement element = object.get(key);
        return element != null && element.isJsonArray() ? element.getAsJsonArray() : new JsonArray();
    }

    private String string(JsonElement element, String key) {
        if (element == null || !element.isJsonObject()) return "";
        JsonElement value = element.getAsJsonObject().get(key);
        return value != null && value.isJsonPrimitive() ? value.getAsString() : "";
    }

    private byte[] readAll(InputStream in) throws IOException {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        copy(in, out);
        return out.toByteArray();
    }

    private void copy(InputStream in, OutputStream out) throws IOException {
        byte[] buffer = new byte[256 * 1024];
        int read;
        while ((read = in.read(buffer)) != -1) {
            if (cancelled && !committing) throw new IOException("cancelled");
            out.write(buffer, 0, read);
        }
        out.flush();
    }
}

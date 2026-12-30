package com.fongmi.android.tv.localpack;

import android.content.Context;
import android.net.Uri;

import androidx.documentfile.provider.DocumentFile;

import com.fongmi.android.tv.App;
import com.fongmi.android.tv.api.config.LiveConfig;
import com.fongmi.android.tv.api.config.VodConfig;
import com.fongmi.android.tv.api.config.WallConfig;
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
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Queue;
import java.util.Set;
import java.util.UUID;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import okhttp3.Call;
import okhttp3.HttpUrl;
import okhttp3.MediaType;
import okhttp3.OkHttpClient;
import okhttp3.Request;
import okhttp3.Response;
import okhttp3.ResponseBody;

// 本地包下载（仅手机版）：当前点播+直播+壁纸配置一起下到用户选的目录。
// 配置按 Decoder 同法解密（Base64/2423 AES）后存明文，相对路径 ./ ../ 原样保留；
// 引用的相对文件按原目录结构落盘（镜像 host+path），之后把配置指向本地文件即可用。
// 绝对地址不抓（仓库 urls[] 子配置除外，它是配置入口本身）。不自动切换配置。
//
// 请求环境与配置加载一致（UA/headers/代理/hosts/DoH/Auth 口径），但每份配置用独立
// 客户端环境：不写全局拦截器，点播/直播/仓库子配置互不串扰，下载完不污染播放。
// 重定向后仍按原引用位置落盘；相对引用期望位置与镜像位置不一致时（如 ../ 越过
// host 根、配置重定向到别目录）额外在期望位置存一份，包内相对引用不断链。
// 落盘先写临时文件再改名，失败/取消不毁旧副本；镜像路径碰撞报失败不静默覆盖。
public final class LocalPackageDownloader {

    public interface Listener {
        void onProgress(int done, int total, String current);

        void onDone(List<String> success, List<String> failed, boolean cancelled);
    }

    private static final Pattern JS_IMPORT = Pattern.compile("(?:import|export)[^'\";]*?from\\s*['\"]([^'\"]+)['\"]|import\\s*['\"]([^'\"]+)['\"]|require\\(\\s*['\"]([^'\"]+)['\"]\\s*\\)|import\\(\\s*['\"]([^'\"]+)['\"]\\s*\\)");
    private static final Pattern PY_IMPORT = Pattern.compile("(?m)^\\s*(?:from\\s+([A-Za-z_]\\w*(?:\\.\\w+)*)\\s+import|import\\s+([A-Za-z_]\\w*(?:\\.\\w+)*))");
    private static final Pattern REL_FILE = Pattern.compile("['\"](\\.{1,2}/[^'\"\\s]+?\\.(?:jar|js|py|json|txt|m3u8?|xml|gz|zip|png|jpe?g|gif|webp|svg|mp4|md5|css|html?|wasm|bin|dat|ya?ml))(?:\\?[^'\"]*)?['\"]", Pattern.CASE_INSENSITIVE);
    private static final Set<String> FILE_EXTS = Set.of("jar", "js", "py", "json", "txt", "m3u", "m3u8", "xml", "gz", "zip", "png", "jpg", "jpeg", "gif", "webp", "svg", "mp4", "md5", "css", "html", "htm", "wasm", "bin", "dat", "yml", "yaml");
    private static final Set<String> TEXT_EXTS = Set.of("js", "mjs", "cjs", "py", "json", "txt", "md5", "m3u", "m3u8", "xml", "css", "html", "htm", "yml", "yaml", "svg");
    private static final Set<String> PY_STDLIB = Set.of("os", "sys", "re", "json", "time", "math", "random", "hashlib", "base64", "urllib", "requests", "threading", "datetime", "collections", "itertools", "functools", "string", "io", "html", "http", "ssl", "socket", "struct", "zlib", "gzip", "traceback", "typing", "pathlib", "shutil", "subprocess", "concurrent", "queue", "logging", "uuid", "copy", "csv", "xml", "bs4", "lxml", "Crypto", "cryptodome", "base", "spider");

    private final Context context;
    private final DocumentFile tree;
    private final Listener listener;
    private final String tag = "LocalPackageDownloader-" + UUID.randomUUID();
    private final Queue<Task> queue = new ArrayDeque<>();
    private final Map<String, Task> seen = new HashMap<>();
    private final Map<String, String> claims = new HashMap<>();
    private final Map<String, DocumentFile> dirs = new HashMap<>();
    private final List<String> success = new ArrayList<>();
    private final List<String> failed = new ArrayList<>();
    private final Object callLock = new Object();
    private volatile boolean cancelled;
    private volatile Call current;
    private int done;
    private int total;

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
            if (client == null) client = OkHttp.client(headers, proxies, hosts);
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

        Task(String url, Kind kind, Origin origin, boolean probe, Env env, Map<String, String> headers) {
            this.url = url;
            this.kind = kind;
            this.origin = origin;
            this.probe = probe;
            this.env = env;
            this.headers = headers;
        }
    }

    private LocalPackageDownloader(Uri treeUri, Listener listener) {
        this.context = App.get();
        this.tree = DocumentFile.fromTreeUri(context, treeUri);
        this.listener = listener;
    }

    public static LocalPackageDownloader start(Uri treeUri, Listener listener) {
        LocalPackageDownloader downloader = new LocalPackageDownloader(treeUri, listener);
        new Thread(downloader::run, "local-package").start();
        return downloader;
    }

    public void cancel() {
        cancelled = true;
        synchronized (callLock) {
            if (current != null) current.cancel();
        }
    }

    private void run() {
        try {
            if (tree == null || !tree.canWrite()) throw new IOException("dir not writable");
            Env base = baseEnv();
            enqueue(VodConfig.getUrl(), Kind.CONFIG, Origin.VOD, false, base, null, null);
            enqueue(LiveConfig.getUrl(), Kind.CONFIG, Origin.LIVE, false, base, null, null);
            enqueue(WallConfig.getUrl(), Kind.WALL, Origin.FILE, false, base, null, null);
            while (!queue.isEmpty() && !cancelled) {
                Task task = queue.poll();
                listener.onProgress(done, total, task.url);
                try {
                    process(task);
                    task.finished = true;
                    task.failedOnce = false;
                    String path = mirrorPath(task.url);
                    if (!success.contains(path)) success.add(path);
                } catch (Exception e) {
                    task.finished = true;
                    task.failedOnce = true;
                    if (!task.probe && !cancelled) failed.add(task.url + "（" + message(e) + "）");
                }
                done++;
            }
        } catch (Exception e) {
            failed.add(message(e));
        }
        listener.onDone(success, failed, cancelled);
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
        if (url == null || url.isBlank() || cancelled) return;
        url = url.trim();
        Task existing = seen.get(url);
        if (existing != null) {
            boolean upgrade = kind == Kind.CONFIG && existing.kind != Kind.CONFIG;
            if (upgrade) existing.kind = Kind.CONFIG;
            if (!probe) existing.probe = false;
            boolean newAlias = alias != null && existing.aliases.add(alias);
            if (existing.finished && (upgrade || newAlias || (existing.failedOnce && !existing.probe))) {
                existing.finished = false;
                queue.add(existing);
                total++;
            }
            return;
        }
        List<String> mirror = mirrorSegments(url);
        if (!claim(mirror, url)) return;
        if (alias != null && !alias.equals(mirror) && !claim(alias, url)) alias = null;
        Task task = new Task(url, kind, origin, probe, env, headers);
        if (alias != null && !alias.equals(mirror)) task.aliases.add(alias);
        seen.put(url, task);
        queue.add(task);
        total++;
        enqueueNodeCompanions(task);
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
        String key = String.join("/", segments).toLowerCase(Locale.ROOT);
        String owner = claims.get(key);
        if (owner == null) {
            claims.put(key, url);
            return true;
        }
        if (!owner.equals(url)) failed.add(url + "（本地路径与 " + owner + " 碰撞：" + String.join("/", segments) + "）");
        return owner.equals(url);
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
            writeToTargets(task, plain.getBytes(StandardCharsets.UTF_8));
            scanConfig(fetched.base(), task.url, plain, task);
        } else {
            writeToTargets(task, fetched.bytes());
            if (!task.noScan) scanFile(task.url, text, task.env);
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
            if (!res.isSuccessful()) throw new IOException("HTTP " + res.code());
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
        synchronized (callLock) {
            current = call;
            if (cancelled) call.cancel();
        }
    }

    private void clearCurrent(Call call) {
        synchronized (callLock) {
            if (current == call) current = null;
        }
    }

    private String assetPath(String url) {
        String path = url.substring(url.indexOf("://") + 3);
        return path.startsWith("/") ? path.substring(1) : path;
    }

    // ---------- 配置扫描 ----------

    private void scanConfig(String resolveBase, String saveUrl, String text, Task task) {
        if (!Json.isObj(text)) return; // 直播 txt/m3u 明文 / Node md5，原样保存即可
        JsonObject object;
        try {
            object = Json.parse(text).getAsJsonObject();
        } catch (Exception e) {
            return;
        }
        // 与配置加载同序装环境，但只装进本配置的独立 Env，不写全局拦截器。
        // headers/proxy/rules/doh 支持远程引用（字符串或字符串数组，BaseConfig.fetchArray 口径）：
        // 相对引用入包，内容装载；绝对引用只装载不入包。
        Env env = task.env;
        env = env.merge(Header.arrayFrom(fetchArrayLike(object, "headers", resolveBase, saveUrl, env)), List.of(), List.of());
        env = env.merge(List.of(), Proxy.arrayFrom(fetchArrayLike(object, "proxy", resolveBase, saveUrl, env)), List.of());
        fetchArrayLike(object, "rules", resolveBase, saveUrl, env);
        fetchArrayLike(object, "doh", resolveBase, saveUrl, env);
        enqueueRemoteString(object, "flags", resolveBase, saveUrl, env);
        enqueueRemoteString(object, "ads", resolveBase, saveUrl, env);
        if (object.has("hosts") && object.get("hosts").isJsonPrimitive()) enqueueRemoteString(object, "hosts", resolveBase, saveUrl, env);
        else env = env.merge(List.of(), List.of(), Json.safeListString(object, "hosts"));
        // 仓库：子配置递归（相对/绝对都下，它是配置入口），环境继承父配置
        for (JsonElement item : array(object, "urls")) {
            String url = string(item, "url");
            if (url.isEmpty()) continue;
            List<String> alias = isRelative(url) ? expectedSegments(saveUrl, stripQuery(url)) : null;
            enqueue(resolve(resolveBase, url), Kind.CONFIG, task.origin, false, env, null, alias);
        }
        enqueueRelative(resolveBase, saveUrl, Json.safeString(object, "spider"), true, env);
        enqueueRelative(resolveBase, saveUrl, Json.safeString(object, "wallpaper"), false, env);
        enqueueRelative(resolveBase, saveUrl, Json.safeString(object, "logo"), false, env);
        for (JsonElement item : array(object, "sites")) scanSite(resolveBase, saveUrl, item, env);
        for (JsonElement item : array(object, "lives")) scanLive(resolveBase, saveUrl, item, env);
        scanGeneric(resolveBase, saveUrl, object, env);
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
        ref = ref == null ? "" : ref.trim();
        if (ref.isEmpty()) return new JsonArray();
        boolean relative = isRelative(ref);
        String resolved = relative ? resolve(resolveBase, stripQuery(ref)) : ref;
        try {
            Task refTask = new Task(resolved, Kind.FILE, Origin.FILE, false, env, null);
            Fetched fetched = fetch(refTask);
            String text = new String(fetched.bytes(), fetched.charset());
            if (relative) saveFetched(resolved, expectedSegments(saveUrl, stripQuery(ref)), fetched.bytes());
            JsonElement parsed = Json.parse(text);
            return parsed.isJsonArray() ? parsed.getAsJsonArray() : new JsonArray();
        } catch (Exception e) {
            if (!cancelled) failed.add(resolved + "（" + message(e) + "）");
            return new JsonArray();
        }
    }

    // 远程引用文件已取回，直接落盘并登记，避免队列重复下载。
    private void saveFetched(String url, List<String> alias, byte[] bytes) throws IOException {
        if (seen.containsKey(url)) return;
        List<String> mirror = mirrorSegments(url);
        if (!claim(mirror, url)) return;
        Task task = new Task(url, Kind.FILE, Origin.FILE, false, baseEnv(), null);
        if (alias != null && !alias.equals(mirror) && claim(alias, url)) task.aliases.add(alias);
        task.finished = true;
        seen.put(url, task);
        writeToTargets(task, bytes);
        String path = mirrorPath(url);
        if (!success.contains(path)) success.add(path);
    }

    private void enqueueRemoteString(JsonObject object, String key, String resolveBase, String saveUrl, Env env) {
        if (!object.has(key) || !object.get(key).isJsonPrimitive()) return;
        String value = object.get(key).getAsString().trim();
        if (isRelative(value)) enqueue(resolve(resolveBase, stripQuery(value)), Kind.FILE, Origin.FILE, false, env, null, expectedSegments(saveUrl, stripQuery(value)));
    }

    private void scanSite(String resolveBase, String saveUrl, JsonElement item, Env env) {
        enqueueRelative(resolveBase, saveUrl, string(item, "jar"), true, env);
        enqueueApi(resolveBase, saveUrl, string(item, "api"), env);
        enqueueExt(resolveBase, saveUrl, string(item, "ext"), env);
    }

    private void scanLive(String resolveBase, String saveUrl, JsonElement item, Env env) {
        enqueueRelative(resolveBase, saveUrl, string(item, "jar"), true, env);
        enqueueApi(resolveBase, saveUrl, string(item, "api"), env);
        enqueueExt(resolveBase, saveUrl, string(item, "ext"), env);
        // 直播源文件与 LiveParser 同口径：Auth.NONE + 源自带 headers/ua/origin/referer
        String url = string(item, "url");
        if (isRelative(url)) enqueue(resolve(resolveBase, stripQuery(url)), Kind.FILE, Origin.LIVE_FILE, false, env, liveHeaders(item), expectedSegments(saveUrl, stripQuery(url)));
        enqueueRelative(resolveBase, saveUrl, string(item, "logo"), false, env);
        for (String epg : string(item, "epg").split(",")) enqueueRelative(resolveBase, saveUrl, epg.trim(), false, env);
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

    // 兜底：所有字符串值里形似相对文件的引用（未知字段也覆盖）
    private void scanGeneric(String resolveBase, String saveUrl, JsonElement element, Env env) {
        if (element == null) return;
        if (element.isJsonObject()) {
            for (Map.Entry<String, JsonElement> entry : element.getAsJsonObject().entrySet()) scanGeneric(resolveBase, saveUrl, entry.getValue(), env);
        } else if (element.isJsonArray()) {
            for (JsonElement item : element.getAsJsonArray()) scanGeneric(resolveBase, saveUrl, item, env);
        } else if (element.isJsonPrimitive() && element.getAsJsonPrimitive().isString()) {
            String value = element.getAsString().trim();
            if (isRelative(value) && FILE_EXTS.contains(extOf(value))) enqueue(resolve(resolveBase, stripQuery(value)), Kind.FILE, Origin.FILE, false, env, null, expectedSegments(saveUrl, stripQuery(value)));
        }
    }

    private void enqueueApi(String resolveBase, String saveUrl, String api, Env env) {
        if (!isRelative(api)) return;
        String path = stripQuery(api).toLowerCase(Locale.ROOT);
        if (path.endsWith(".py") || path.endsWith(".js")) enqueue(resolve(resolveBase, stripQuery(api)), Kind.FILE, Origin.FILE, false, env, null, expectedSegments(saveUrl, stripQuery(api)));
        scanQueryRefs(resolveBase, saveUrl, api, env);
    }

    private void enqueueExt(String resolveBase, String saveUrl, String ext, Env env) {
        if (!isRelative(ext)) return;
        enqueue(resolve(resolveBase, stripQuery(ext)), Kind.FILE, Origin.FILE, false, env, null, expectedSegments(saveUrl, stripQuery(ext)));
        scanQueryRefs(resolveBase, saveUrl, ext, env);
    }

    // drpy 式 ./x.js?y=./z ：query 里的相对引用按配置目录解析一并下
    private void scanQueryRefs(String resolveBase, String saveUrl, String value, Env env) {
        int query = value.indexOf('?');
        if (query < 0) return;
        Matcher matcher = REL_FILE.matcher("'" + value.substring(query + 1).replace("&", "' '") + "'");
        while (matcher.find()) enqueue(resolve(resolveBase, matcher.group(1)), Kind.FILE, Origin.FILE, false, env, null, expectedSegments(saveUrl, matcher.group(1)));
    }

    // jar 值格式 url;md5 或 url;md5文件地址
    private void enqueueRelative(String resolveBase, String saveUrl, String value, boolean jar, Env env) {
        if (value == null || value.isBlank()) return;
        String[] parts = jar ? value.split(";") : new String[]{value};
        for (int i = 0; i < parts.length; i++) {
            String part = parts[i].trim();
            if (!isRelative(part)) continue;
            if (i > 0 && part.matches("[0-9a-fA-F]{32}")) continue;
            enqueue(resolve(resolveBase, stripQuery(part)), Kind.FILE, Origin.FILE, false, env, null, expectedSegments(saveUrl, stripQuery(part)));
        }
    }

    // ---------- 文件内容递归 ----------

    private void scanFile(String base, String text, Env env) {
        String ext = extOf(base);
        if (ext.equals("js") || ext.equals("mjs") || ext.equals("cjs")) scanJs(base, text, env);
        else if (ext.equals("py")) scanPy(base, text, env);
        else if (ext.equals("json")) scanGenericText(base, text, env);
    }

    private void scanJs(String base, String text, Env env) {
        Matcher matcher = JS_IMPORT.matcher(text);
        while (matcher.find()) {
            String ref = firstGroup(matcher);
            if (ref == null) continue;
            if (isRelative(ref)) enqueue(resolve(base, stripQuery(ref)), Kind.FILE, Origin.FILE, false, env, null, expectedSegments(base, stripQuery(ref)));
            else if (ref.contains("/") && FILE_EXTS.contains(extOf(ref))) enqueue(resolve(base, stripQuery(ref)), Kind.FILE, Origin.FILE, true, env, null, null);
        }
        scanGenericText(base, text, env);
    }

    private void scanPy(String base, String text, Env env) {
        Matcher matcher = PY_IMPORT.matcher(text);
        while (matcher.find()) {
            String module = matcher.group(1) != null ? matcher.group(1) : matcher.group(2);
            if (module == null) continue;
            String top = module.split("\\.")[0];
            if (PY_STDLIB.contains(top)) continue;
            String path = module.replace('.', '/');
            enqueue(resolve(base, "./" + path + ".py"), Kind.FILE, Origin.FILE, true, env, null, expectedSegments(base, "./" + path + ".py"));
            enqueue(resolve(base, "./" + path + "/__init__.py"), Kind.FILE, Origin.FILE, true, env, null, expectedSegments(base, "./" + path + "/__init__.py"));
        }
        scanGenericText(base, text, env);
    }

    private void scanGenericText(String base, String text, Env env) {
        Matcher matcher = REL_FILE.matcher(text);
        while (matcher.find()) enqueue(resolve(base, matcher.group(1)), Kind.FILE, Origin.FILE, false, env, null, expectedSegments(base, matcher.group(1)));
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
            throw new IOException("HTTP " + code);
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
        DocumentFile dir = tree;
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
        List<String> path = uri.getEncodedPathSegments();
        for (String segment : path) if (!segment.isEmpty()) segments.add(sanitize(segment));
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

    private boolean isRelative(String value) {
        return value != null && (value.startsWith("./") || value.startsWith("../"));
    }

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
            if (cancelled) throw new IOException("cancelled");
            out.write(buffer, 0, read);
        }
        out.flush();
    }
}

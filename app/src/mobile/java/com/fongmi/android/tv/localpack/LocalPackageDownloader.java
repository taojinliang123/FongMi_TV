package com.fongmi.android.tv.localpack;

import android.content.Context;
import android.net.Uri;

import androidx.documentfile.provider.DocumentFile;

import com.fongmi.android.tv.App;
import com.fongmi.android.tv.api.config.LiveConfig;
import com.fongmi.android.tv.api.config.VodConfig;
import com.fongmi.android.tv.api.config.WallConfig;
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
import java.nio.charset.StandardCharsets;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Queue;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import okhttp3.Call;
import okhttp3.HttpUrl;
import okhttp3.Request;
import okhttp3.Response;
import okhttp3.ResponseBody;

// 本地包下载（仅手机版）：当前点播+直播+壁纸配置一起下到用户选的目录。
// 配置按 Decoder 同法解密（Base64/2423 AES）后存明文，相对路径 ./ ../ 原样保留；
// 引用的相对文件按原目录结构落盘（镜像 host+path），之后把配置指向本地文件即可用。
// 绝对地址不抓（仓库 urls[] 子配置除外，它是配置入口本身）。不自动切换配置。
public final class LocalPackageDownloader {

    public interface Listener {
        void onProgress(int done, int total, String current);

        void onDone(List<String> success, List<String> failed, boolean cancelled);
    }

    private static final Pattern JS_IMPORT = Pattern.compile("(?:import|export)[^'\";]*?from\\s*['\"]([^'\"]+)['\"]|import\\s*['\"]([^'\"]+)['\"]|require\\(\\s*['\"]([^'\"]+)['\"]\\s*\\)|import\\(\\s*['\"]([^'\"]+)['\"]\\s*\\)");
    private static final Pattern PY_IMPORT = Pattern.compile("(?m)^\\s*(?:from\\s+([A-Za-z_]\\w*(?:\\.\\w+)*)\\s+import|import\\s+([A-Za-z_]\\w*(?:\\.\\w+)*))");
    private static final Pattern REL_FILE = Pattern.compile("['\"](\\.{1,2}/[^'\"\\s]+?\\.(?:jar|js|py|json|txt|m3u8?|xml|gz|zip|png|jpe?g|gif|webp|svg|mp4|md5|css|html?|wasm|bin|dat|ya?ml))(?:\\?[^'\"]*)?['\"]", Pattern.CASE_INSENSITIVE);
    private static final Set<String> FILE_EXTS = Set.of("jar", "js", "py", "json", "txt", "m3u", "m3u8", "xml", "gz", "zip", "png", "jpg", "jpeg", "gif", "webp", "svg", "mp4", "md5", "css", "html", "htm", "wasm", "bin", "dat", "yml", "yaml");
    private static final Set<String> PY_STDLIB = Set.of("os", "sys", "re", "json", "time", "math", "random", "hashlib", "base64", "urllib", "requests", "threading", "datetime", "collections", "itertools", "functools", "string", "io", "html", "http", "ssl", "socket", "struct", "zlib", "gzip", "traceback", "typing", "pathlib", "shutil", "subprocess", "concurrent", "queue", "logging", "uuid", "copy", "csv", "xml", "bs4", "lxml", "Crypto", "cryptodome", "base", "spider");

    private final Context context;
    private final DocumentFile tree;
    private final Listener listener;
    private final Queue<Task> queue = new ArrayDeque<>();
    private final Set<String> seen = new HashSet<>();
    private final Map<String, DocumentFile> dirs = new HashMap<>();
    private final List<String> success = new ArrayList<>();
    private final List<String> failed = new ArrayList<>();
    private volatile boolean cancelled;
    private volatile Call current;
    private int done;
    private int total;

    // origin 决定请求环境口径：点播配置 tag=VodConfig、无 Auth 上下文（auth 参数拦截生效）；
    // 直播配置 tag=LiveConfig、Auth.Context.NONE（与 LiveConfig.load 一致）；文件/壁纸 tag=url（与 Download.create 一致）。
    private record Task(String url, Kind kind, Origin origin, boolean probe) {
    }

    private enum Kind {CONFIG, FILE, WALL}

    private enum Origin {VOD, LIVE, FILE}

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
        Call call = current;
        if (call != null) call.cancel();
    }

    private void run() {
        try {
            if (tree == null || !tree.canWrite()) throw new IOException("dir not writable");
            enqueue(VodConfig.getUrl(), Kind.CONFIG, Origin.VOD, false);
            enqueue(LiveConfig.getUrl(), Kind.CONFIG, Origin.LIVE, false);
            enqueue(WallConfig.getUrl(), Kind.WALL, Origin.FILE, false);
            while (!queue.isEmpty() && !cancelled) {
                Task task = queue.poll();
                listener.onProgress(done, total, task.url());
                try {
                    process(task);
                    success.add(mirrorPath(task.url()));
                } catch (Exception e) {
                    if (!task.probe()) failed.add(task.url() + "（" + message(e) + "）");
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

    private void enqueue(String url, Kind kind, boolean probe) {
        enqueue(url, kind, Origin.FILE, probe);
    }

    private void enqueue(String url, Kind kind, Origin origin, boolean probe) {
        if (url == null || url.isBlank()) return;
        String key = kind + ":" + url;
        if (!seen.add(key)) return;
        queue.add(new Task(url, kind, origin, probe));
        total++;
    }

    private void process(Task task) throws Exception {
        String url = task.url().trim();
        if (task.kind() == Kind.WALL) {
            downloadBinary(url);
            return;
        }
        if (task.kind() == Kind.FILE && !isTextFile(url)) {
            downloadBinary(url);
            return;
        }
        Fetched fetched = fetchText(task);
        String text = fetched.text();
        if (task.kind() == Kind.CONFIG) {
            text = Decoder.decrypt(text);
            writeText(fetched.url(), text);
            scanConfig(fetched.url(), text, task.origin());
        } else {
            writeText(fetched.url(), text);
            scanFile(fetched.url(), text);
        }
    }

    private record Fetched(String url, String text) {
    }

    // 与配置加载同一请求环境：同一 OkHttp.client()（UA 无显式设置、配置 headers/DoH/代理/hosts
    // 拦截器、Cookie 无 jar、超时 0、ProxyRedirectInterceptor 重定向、TLS 全信任均同口径），
    // tag/Auth 上下文按来源对齐 Decoder.load，文本按 body.string() 的 charset 口径解码。
    private Request buildRequest(Task task, String fetchUrl) {
        Request.Builder builder = new Request.Builder().url(fetchUrl);
        switch (task.origin()) {
            case VOD -> builder.tag(VodConfig.class.getSimpleName());
            case LIVE -> builder.tag(LiveConfig.class.getSimpleName()).tag(Auth.Context.class, Auth.Context.NONE);
            case FILE -> builder.tag(task.url());
        }
        return builder.build();
    }

    private Fetched fetchText(Task task) throws Exception {
        String url = task.url().trim();
        String fetchUrl = UrlUtil.convert(url);
        if (fetchUrl.startsWith("file:")) {
            File file = Path.local(url);
            try (InputStream in = new FileInputStream(file)) {
                return new Fetched(url, new String(readAll(in), StandardCharsets.UTF_8));
            }
        }
        Call call = OkHttp.client().newCall(buildRequest(task, fetchUrl));
        current = call;
        try (Response res = call.execute()) {
            if (!res.isSuccessful()) throw new IOException("HTTP " + res.code());
            ResponseBody body = res.body();
            if (body == null) throw new IOException("empty body");
            // Decoder.load 口径：重定向后 query 个数变化（auth 等注入）时相对路径仍按原 url 解析
            HttpUrl httpUrl = res.request().url();
            String base = httpUrl.querySize() == HttpUrl.parse(fetchUrl).querySize() ? httpUrl.toString() : fetchUrl;
            return new Fetched(task.kind() == Kind.CONFIG ? base : httpUrl.toString(), body.string());
        } finally {
            current = null;
        }
    }

    private void downloadBinary(String url) throws Exception {
        String fetchUrl = UrlUtil.convert(url);
        if (fetchUrl.startsWith("file:")) {
            File file = Path.local(url);
            try (InputStream in = new FileInputStream(file); OutputStream out = openOutput(url)) {
                copy(in, out);
            }
            return;
        }
        Call call = OkHttp.client().newCall(buildRequest(new Task(url, Kind.FILE, Origin.FILE, false), fetchUrl));
        current = call;
        try (Response res = call.execute()) {
            if (!res.isSuccessful()) throw new IOException("HTTP " + res.code());
            ResponseBody body = res.body();
            if (body == null) throw new IOException("empty body");
            try (InputStream in = body.byteStream(); OutputStream out = openOutput(res.request().url().toString())) {
                copy(in, out);
            }
        } finally {
            current = null;
        }
    }

    // ---------- 配置扫描 ----------

    private void scanConfig(String base, String text, Origin origin) {
        if (!Json.isObj(text)) return; // 直播 txt/m3u 明文，原样保存即可
        JsonObject object;
        try {
            object = Json.parse(text).getAsJsonObject();
        } catch (Exception e) {
            return;
        }
        // 与配置加载同序：先把本配置 headers/proxy/hosts 装进全局拦截器，再下它引用的文件
        // （当前已加载配置本就已装；仓库子配置未加载，靠这步对齐。DoH 是用户设置、已在 dns 里。）
        OkHttp.responseInterceptor().addAll(Header.arrayFrom(array(object, "headers")));
        OkHttp.selector().addAll(Proxy.arrayFrom(array(object, "proxy")));
        OkHttp.dns().addAll(Json.safeListString(object, "hosts"));
        // 仓库：子配置递归（相对/绝对都下，它是配置入口），请求环境继承父配置口径
        for (JsonElement item : array(object, "urls")) {
            String url = string(item, "url");
            if (!url.isEmpty()) enqueue(resolve(base, url), Kind.CONFIG, origin, false);
        }
        enqueueRelative(base, Json.safeString(object, "spider"), true);
        enqueueRelative(base, Json.safeString(object, "wallpaper"), false);
        enqueueRelative(base, Json.safeString(object, "logo"), false);
        for (JsonElement item : array(object, "sites")) scanSite(base, item);
        for (JsonElement item : array(object, "lives")) scanLive(base, item);
        scanGeneric(base, object);
    }

    private void scanSite(String base, JsonElement item) {
        enqueueRelative(base, string(item, "jar"), true);
        enqueueApi(base, string(item, "api"));
        enqueueExt(base, string(item, "ext"));
    }

    private void scanLive(String base, JsonElement item) {
        enqueueRelative(base, string(item, "jar"), true);
        enqueueApi(base, string(item, "api"));
        enqueueExt(base, string(item, "ext"));
        enqueueRelative(base, string(item, "url"), false);
        enqueueRelative(base, string(item, "logo"), false);
        for (String epg : string(item, "epg").split(",")) enqueueRelative(base, epg.trim(), false);
    }

    // 兜底：所有字符串值里形似相对文件的引用（未知字段也覆盖）
    private void scanGeneric(String base, JsonElement element) {
        if (element == null) return;
        if (element.isJsonObject()) {
            for (Map.Entry<String, JsonElement> entry : element.getAsJsonObject().entrySet()) scanGeneric(base, entry.getValue());
        } else if (element.isJsonArray()) {
            for (JsonElement item : element.getAsJsonArray()) scanGeneric(base, item);
        } else if (element.isJsonPrimitive() && element.getAsJsonPrimitive().isString()) {
            String value = element.getAsString().trim();
            if (isRelative(value) && FILE_EXTS.contains(extOf(value))) enqueue(resolve(base, stripQuery(value)), Kind.FILE, false);
        }
    }

    private void enqueueApi(String base, String api) {
        if (!isRelative(api)) return;
        String path = stripQuery(api).toLowerCase(Locale.ROOT);
        if (path.endsWith(".py") || path.endsWith(".js")) enqueue(resolve(base, stripQuery(api)), Kind.FILE, false);
        scanQueryRefs(base, api);
    }

    private void enqueueExt(String base, String ext) {
        if (!isRelative(ext)) return;
        enqueue(resolve(base, stripQuery(ext)), Kind.FILE, false);
        scanQueryRefs(base, ext);
    }

    // drpy 式 ./x.js?y=./z ：query 里的相对引用按配置目录解析一并下
    private void scanQueryRefs(String base, String value) {
        int query = value.indexOf('?');
        if (query < 0) return;
        Matcher matcher = REL_FILE.matcher("'" + value.substring(query + 1).replace("&", "' '") + "'");
        while (matcher.find()) enqueue(resolve(base, matcher.group(1)), Kind.FILE, false);
    }

    // jar 值格式 url;md5 或 url;md5文件地址
    private void enqueueRelative(String base, String value, boolean jar) {
        if (value == null || value.isBlank()) return;
        String[] parts = jar ? value.split(";") : new String[]{value};
        for (int i = 0; i < parts.length; i++) {
            String part = parts[i].trim();
            if (!isRelative(part)) continue;
            if (i > 0 && part.matches("[0-9a-fA-F]{32}")) continue;
            enqueue(resolve(base, stripQuery(part)), Kind.FILE, false);
        }
    }

    // ---------- 文件内容递归 ----------

    private void scanFile(String base, String text) {
        String ext = extOf(base);
        if (ext.equals("js")) scanJs(base, text);
        else if (ext.equals("py")) scanPy(base, text);
        else if (ext.equals("json") || ext.isEmpty()) scanGenericText(base, text);
    }

    private void scanJs(String base, String text) {
        Matcher matcher = JS_IMPORT.matcher(text);
        while (matcher.find()) {
            String ref = firstGroup(matcher);
            if (ref == null) continue;
            if (isRelative(ref)) enqueue(resolve(base, stripQuery(ref)), Kind.FILE, false);
            else if (ref.contains("/") && FILE_EXTS.contains(extOf(ref))) enqueue(resolve(base, stripQuery(ref)), Kind.FILE, true);
        }
        scanGenericText(base, text);
    }

    private void scanPy(String base, String text) {
        Matcher matcher = PY_IMPORT.matcher(text);
        while (matcher.find()) {
            String module = matcher.group(1) != null ? matcher.group(1) : matcher.group(2);
            if (module == null) continue;
            String top = module.split("\\.")[0];
            if (PY_STDLIB.contains(top)) continue;
            String path = module.replace('.', '/');
            enqueue(resolve(base, "./" + path + ".py"), Kind.FILE, true);
            enqueue(resolve(base, "./" + path + "/__init__.py"), Kind.FILE, true);
        }
        scanGenericText(base, text);
    }

    private void scanGenericText(String base, String text) {
        Matcher matcher = REL_FILE.matcher(text);
        while (matcher.find()) enqueue(resolve(base, matcher.group(1)), Kind.FILE, false);
    }

    private String firstGroup(Matcher matcher) {
        for (int i = 1; i <= matcher.groupCount(); i++) if (matcher.group(i) != null) return matcher.group(i);
        return null;
    }

    // ---------- 落盘 ----------

    private void writeText(String url, String text) throws IOException {
        try (OutputStream out = openOutput(url)) {
            out.write(text.getBytes(StandardCharsets.UTF_8));
        }
    }

    private OutputStream openOutput(String url) throws IOException {
        List<String> segments = mirrorSegments(url);
        DocumentFile dir = tree;
        StringBuilder key = new StringBuilder();
        for (int i = 0; i < segments.size() - 1; i++) {
            key.append('/').append(segments.get(i));
            DocumentFile cached = dirs.get(key.toString());
            if (cached == null) {
                cached = dir.findFile(segments.get(i));
                if (cached == null || !cached.isDirectory()) cached = dir.createDirectory(segments.get(i));
                if (cached == null) throw new IOException("create dir failed: " + segments.get(i));
                dirs.put(key.toString(), cached);
            }
            dir = cached;
        }
        String name = segments.get(segments.size() - 1);
        DocumentFile existing = dir.findFile(name);
        if (existing != null) existing.delete();
        DocumentFile file = dir.createFile("application/octet-stream", name);
        if (file == null) throw new IOException("create file failed: " + name);
        OutputStream out = context.getContentResolver().openOutputStream(file.getUri());
        if (out == null) throw new IOException("open output failed: " + name);
        return out;
    }

    private String mirrorPath(String url) {
        return String.join("/", mirrorSegments(url));
    }

    // 镜像 host+path，保持相对结构：配置与它引用的 ./ ../ 文件相对位置不变
    private List<String> mirrorSegments(String url) {
        Uri uri = Uri.parse(url);
        List<String> segments = new ArrayList<>();
        String host = uri.getHost();
        segments.add(sanitize(host == null || host.isEmpty() ? "local" : host));
        List<String> path = uri.getPathSegments();
        for (String segment : path) if (!segment.isEmpty()) segments.add(sanitize(segment));
        if (segments.size() == 1 || url.endsWith("/")) segments.add("config.json");
        return segments;
    }

    private String sanitize(String segment) {
        String cleaned = segment.replaceAll("[\\\\/:*?\"<>|]", "_").trim();
        return cleaned.isEmpty() || cleaned.equals(".") || cleaned.equals("..") ? "_" : cleaned;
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
        String ext = extOf(url);
        return ext.equals("js") || ext.equals("py") || ext.equals("json") || ext.equals("txt") || ext.equals("md5") || ext.isEmpty();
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
        while ((read = in.read(buffer)) != -1) out.write(buffer, 0, read);
        out.flush();
    }
}

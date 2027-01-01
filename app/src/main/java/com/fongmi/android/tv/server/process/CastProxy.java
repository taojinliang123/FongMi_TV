package com.fongmi.android.tv.server.process;

import com.fongmi.android.tv.player.media.MediaItemFactory;
import com.fongmi.android.tv.server.Nano;
import com.fongmi.android.tv.server.Server;
import com.fongmi.android.tv.server.impl.Process;
import com.fongmi.android.tv.setting.Setting;
import com.github.catvod.net.OkHttp;
import com.github.catvod.utils.Util;

import java.io.ByteArrayInputStream;
import java.io.FilterInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.net.InetAddress;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.util.Base64;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.Semaphore;
import java.util.concurrent.TimeUnit;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import fi.iki.elonen.NanoHTTPD;
import fi.iki.elonen.NanoHTTPD.IHTTPSession;
import fi.iki.elonen.NanoHTTPD.Method;
import fi.iki.elonen.NanoHTTPD.Response;
import fi.iki.elonen.NanoHTTPD.Response.Status;
import okhttp3.OkHttpClient;
import okhttp3.Request;

/**
 * DLNA has no standard way to pass Referer/UA/Cookie to a renderer, so a
 * header-protected stream is re-served from the phone: the TV only ever
 * talks to this endpoint and the stored headers are added upstream.
 * HLS playlists are rewritten so segments/keys also come through here.
 *
 * The token alone must not become a credentialed open proxy: each entry
 * is bound to the TV's IP (when known), expires, and only fetches hosts
 * the registered URL or an upstream playlist actually referenced.
 * Sensitive headers never follow a redirect/target to another site, and
 * private/loopback targets are refused unless they are the registered
 * origin itself.
 */
public class CastProxy implements Process {

    private static final String PREFIX = "/castproxy/";
    private static final Pattern URI_ATTR = Pattern.compile("URI=(?:\"([^\"]+)\"|'([^']+)')");
    private static final Pattern DEFINE = Pattern.compile("#EXT-X-DEFINE:.*?(?:NAME|IMPORT)=\"([^\"]+)\"(?:,VALUE=\"([^\"]*)\")?");
    private static final Map<String, Entry> ENTRIES = new ConcurrentHashMap<>();
    private static final long TTL_MS = TimeUnit.HOURS.toMillis(12);
    private static final int MAX_CONCURRENT = 32;
    private static final int MAX_REDIRECTS = 5;
    private static final Semaphore SLOTS = new Semaphore(MAX_CONCURRENT);
    private static volatile OkHttpClient client;

    private static final class Entry {
        final String url;
        final Map<String, String> headers;
        final String clientIp;
        final long expiresAt;
        final Set<String> allowedHosts = ConcurrentHashMap.newKeySet();
        final Map<String, Boolean> hostPrivate = new ConcurrentHashMap<>();

        Entry(String url, Map<String, String> headers, String clientIp) {
            this.url = url;
            this.headers = new LinkedHashMap<>(headers);
            this.clientIp = clientIp;
            this.expiresAt = System.currentTimeMillis() + TTL_MS;
            String host = hostOf(url);
            if (host != null) allowedHosts.add(host);
        }
    }

    /** Registers url+headers for one TV and returns the LAN URL to hand to it, or null when unavailable. */
    public static String register(String url, Map<String, String> headers, String clientIp) {
        if (url == null || Util.getIp().isEmpty()) return null;
        if (!Server.get().start()) return null;
        String token = UUID.randomUUID().toString().replace("-", "");
        ENTRIES.put(token, new Entry(url, headers == null ? Map.of() : headers, clientIp));
        return Server.get().getAddress() + PREFIX + token + "/" + fileName(url);
    }

    public static void unregister(String proxyUrl) {
        if (proxyUrl == null) return;
        int start = proxyUrl.indexOf(PREFIX);
        if (start < 0) return;
        String rest = proxyUrl.substring(start + PREFIX.length());
        int slash = rest.indexOf('/');
        ENTRIES.remove(slash < 0 ? rest : rest.substring(0, slash));
    }

    private static String fileName(String url) {
        String path = url.split("[?#]")[0];
        String name = path.substring(path.lastIndexOf('/') + 1);
        if (name.isEmpty() || name.equals(".") || name.equals("..")) return "stream";
        StringBuilder out = new StringBuilder(name.length());
        for (byte b : name.getBytes(StandardCharsets.UTF_8)) {
            int c = b & 0xFF;
            boolean safe = c >= 'a' && c <= 'z' || c >= 'A' && c <= 'Z' || c >= '0' && c <= '9'
                    || c == '.' || c == '-' || c == '_' || c == '~';
            if (safe) out.append((char) c);
            else out.append('%').append(String.format("%02X", c));
        }
        String encoded = out.toString();
        return encoded.isEmpty() || encoded.equals(".") || encoded.equals("..") ? "stream" : encoded;
    }

    @Override
    public boolean isRequest(IHTTPSession session, String url) {
        return url.startsWith(PREFIX);
    }

    @Override
    public Response doResponse(IHTTPSession session, String url, Map<String, String> files) {
        if (session.getMethod() != Method.GET && session.getMethod() != Method.HEAD) {
            return Nano.error(Status.METHOD_NOT_ALLOWED, "Method not allowed");
        }
        String[] parts = url.substring(PREFIX.length()).split("/", 3);
        Entry entry = parts.length > 0 ? ENTRIES.get(parts[0]) : null;
        if (entry == null || System.currentTimeMillis() > entry.expiresAt) {
            if (entry != null) ENTRIES.remove(parts[0]);
            return Nano.error(Status.NOT_FOUND, "Cast session ended");
        }
        if (entry.clientIp != null && !entry.clientIp.isEmpty()
                && !entry.clientIp.equals(session.getRemoteIpAddress())) {
            return Nano.error(Status.FORBIDDEN, "Cast session bound to another device");
        }
        String target = entry.url;
        if (parts.length == 3 && parts[1].equals("u")) {
            try {
                target = new String(Base64.getUrlDecoder().decode(parts[2]), StandardCharsets.UTF_8);
            } catch (IllegalArgumentException e) {
                return Nano.error(Status.BAD_REQUEST, "Bad cast proxy target");
            }
            // Segment/key URLs minted by playlist rewriting only: the host
            // must have been referenced by the origin or a playlist.
            String host = hostOf(target);
            if (host == null || !entry.allowedHosts.contains(host)) {
                return Nano.error(Status.FORBIDDEN, "Cast proxy target not allowed");
            }
        }
        if (!SLOTS.tryAcquire()) return Nano.error(Status.SERVICE_UNAVAILABLE, "Cast proxy busy");
        // The slot is held until the response body has actually been
        // streamed to the TV (Nano writes it after doResponse returns),
        // so a paused TV holding connections counts against the cap.
        try {
            Response response = fetch(session, parts[0], entry, target);
            InputStream data = response.getData();
            if (data == null) SLOTS.release();
            else response.setData(new SlotInputStream(data));
            return response;
        } catch (RuntimeException e) {
            SLOTS.release();
            throw e;
        }
    }

    private static OkHttpClient client() {
        OkHttpClient current = client;
        if (current != null) return current;
        synchronized (CastProxy.class) {
            if (client == null) {
                // The player client has no timeouts (long streams); a hung
                // upstream or a paused TV holding a connection must not
                // pin proxy threads forever. Read timeout is idle time
                // between bytes, so a healthy stream is unaffected.
                client = OkHttp.player().newBuilder()
                        .connectTimeout(10, TimeUnit.SECONDS)
                        .readTimeout(60, TimeUnit.SECONDS)
                        .writeTimeout(10, TimeUnit.SECONDS)
                        .followRedirects(false)
                        .followSslRedirects(false)
                        .build();
            }
            return client;
        }
    }

    private Response fetch(IHTTPSession session, String token, Entry entry, String target) {
        String current = target;
        for (int hop = 0; hop <= MAX_REDIRECTS; hop++) {
            if (!isFetchable(entry, current)) return Nano.error(Status.FORBIDDEN, "Cast proxy target not allowed");
            Request request;
            try {
                request = buildRequest(session, entry, current);
            } catch (IllegalArgumentException e) {
                return Nano.error(Status.BAD_REQUEST, "Bad cast proxy target");
            }
            okhttp3.Response upstream;
            try {
                upstream = client().newCall(request).execute();
            } catch (IOException e) {
                return Nano.error(Status.INTERNAL_ERROR, "Cast proxy fetch failed");
            }
            int code = upstream.code();
            String location = upstream.header("Location");
            if (code >= 300 && code < 400 && location != null && code != 304) {
                upstream.close();
                if (hop == MAX_REDIRECTS) return Nano.error(Status.INTERNAL_ERROR, "Cast proxy fetch failed");
                try {
                    current = URI.create(current).resolve(location.trim()).toString();
                } catch (IllegalArgumentException e) {
                    return Nano.error(Status.INTERNAL_ERROR, "Cast proxy fetch failed");
                }
                // A redirect target is chosen by the origin server, so it
                // joins the allowlist; sensitive headers are still stripped
                // cross-site in buildRequest.
                String host = hostOf(current);
                if (host != null) entry.allowedHosts.add(host);
                continue;
            }
            try {
                return toResponse(session, token, entry, current, upstream);
            } catch (IOException e) {
                upstream.close();
                return Nano.error(Status.INTERNAL_ERROR, "Cast proxy fetch failed");
            }
        }
        return Nano.error(Status.INTERNAL_ERROR, "Cast proxy fetch failed");
    }

    private Request buildRequest(IHTTPSession session, Entry entry, String target) {
        Request.Builder builder = new Request.Builder().url(target);
        String originHost = hostOf(entry.url);
        String targetHost = hostOf(target);
        boolean sameSite = sameSite(originHost, targetHost);
        boolean hasUa = false;
        for (Map.Entry<String, String> header : entry.headers.entrySet()) {
            String key = header.getKey();
            String value = header.getValue();
            if (key == null || value == null) continue;
            // Hop-by-hop / framing headers must not be replayed: a stored
            // Accept-Encoding would make OkHttp hand the TV raw gzip, a
            // stored Content-Length/Range breaks segment fetches.
            if (key.equalsIgnoreCase("Range") || key.equalsIgnoreCase("Host")
                    || key.equalsIgnoreCase("Content-Length") || key.equalsIgnoreCase("Accept-Encoding")
                    || key.equalsIgnoreCase("Connection") || key.equalsIgnoreCase("Transfer-Encoding")) continue;
            if (!sameSite && (key.equalsIgnoreCase("Cookie") || key.equalsIgnoreCase("Authorization")
                    || key.equalsIgnoreCase("Referer"))) continue;
            if (key.equalsIgnoreCase("User-Agent")) hasUa = true;
            builder.header(key, value);
        }
        if (!hasUa) {
            String ua = Setting.getUa();
            builder.header("User-Agent", ua == null || ua.isEmpty() ? MediaItemFactory.getDefaultUserAgent() : ua);
        }
        String range = session.getHeaders().get("range");
        if (range != null) builder.header("Range", range);
        String ifNoneMatch = session.getHeaders().get("if-none-match");
        if (ifNoneMatch != null) builder.header("If-None-Match", ifNoneMatch);
        String ifModifiedSince = session.getHeaders().get("if-modified-since");
        if (ifModifiedSince != null) builder.header("If-Modified-Since", ifModifiedSince);
        if (session.getMethod() == Method.HEAD) builder.head();
        return builder.build();
    }

    /** http(s) only; private/loopback targets refused unless they are the registered origin host. */
    private boolean isFetchable(Entry entry, String target) {
        URI uri;
        try {
            uri = URI.create(target);
        } catch (IllegalArgumentException e) {
            return false;
        }
        String scheme = uri.getScheme();
        if (!"http".equalsIgnoreCase(scheme) && !"https".equalsIgnoreCase(scheme)) return false;
        String host = uri.getHost();
        if (host == null) return false;
        host = host.toLowerCase(Locale.US);
        if (host.equals(hostOf(entry.url))) return true;
        if (host.equals("localhost") || host.endsWith(".local")) return false;
        return !entry.hostPrivate.computeIfAbsent(host, CastProxy::resolvesPrivate);
    }

    private static boolean resolvesPrivate(String host) {
        try {
            for (InetAddress address : InetAddress.getAllByName(host)) {
                if (address.isLoopbackAddress() || address.isSiteLocalAddress()
                        || address.isLinkLocalAddress() || address.isAnyLocalAddress()) return true;
            }
            return false;
        } catch (Exception e) {
            return true;
        }
    }

    private Response toResponse(IHTTPSession session, String token, Entry entry, String target, okhttp3.Response upstream) throws IOException {
        String contentType = upstream.header("Content-Type", "application/octet-stream");
        Status status = Status.lookup(upstream.code());
        if (status == null) {
            // Unknown upstream status: do not stream its body under a made-up code.
            upstream.close();
            return Nano.error(Status.INTERNAL_ERROR, "Cast proxy fetch failed");
        }
        boolean head = session.getMethod() == Method.HEAD;
        // A 206 slice of a playlist is not a playlist; pass it through.
        if (!head && upstream.isSuccessful() && upstream.code() != 206 && isPlaylist(target, contentType)) {
            String body = upstream.body() == null ? "" : upstream.body().string();
            upstream.close();
            return playlistResponse(token, entry, upstream.request().url().toString(), body, status);
        }
        long sniffLength = upstream.body() == null ? 0 : upstream.body().contentLength();
        if (!head && upstream.isSuccessful() && upstream.code() != 206 && isSniffable(contentType)
                && sniffLength >= 0 && sniffLength <= 2_000_000) {
            // Extensionless playlist served as octet-stream/text: sniff the
            // head instead of handing the TV unrewritten segment URLs.
            byte[] bytes = upstream.body() == null ? new byte[0] : upstream.body().bytes();
            String base = upstream.request().url().toString();
            upstream.close();
            String text = new String(bytes, StandardCharsets.UTF_8);
            if (text.trim().startsWith("#EXTM3U")) return playlistResponse(token, entry, base, text, status);
            Response response = NanoHTTPD.newFixedLengthResponse(status, contentType, new ByteArrayInputStream(bytes), bytes.length);
            copyHeaders(upstream, response);
            return response;
        }
        InputStream stream = upstream.body() == null ? new ByteArrayInputStream(new byte[0]) : upstream.body().byteStream();
        long length = upstream.body() == null ? 0 : upstream.body().contentLength();
        Response response = length >= 0
                ? NanoHTTPD.newFixedLengthResponse(status, contentType, stream, length)
                : NanoHTTPD.newChunkedResponse(status, contentType, stream);
        copyHeaders(upstream, response);
        if (upstream.header("Accept-Ranges") == null && upstream.code() == 206) response.addHeader("Accept-Ranges", "bytes");
        return response;
    }

    private Response playlistResponse(String token, Entry entry, String base, String body, Status status) {
        byte[] bytes = rewritePlaylist(token, entry, base, body).getBytes(StandardCharsets.UTF_8);
        Response response = NanoHTTPD.newFixedLengthResponse(status, "application/vnd.apple.mpegurl", new ByteArrayInputStream(bytes), bytes.length);
        response.addHeader("Cache-Control", "no-cache");
        return response;
    }

    private void copyHeaders(okhttp3.Response upstream, Response response) {
        copyHeader(upstream, response, "Content-Range");
        copyHeader(upstream, response, "Accept-Ranges");
        copyHeader(upstream, response, "ETag");
        copyHeader(upstream, response, "Last-Modified");
        copyHeader(upstream, response, "Cache-Control");
        copyHeader(upstream, response, "Content-Encoding");
        for (String cookie : upstream.headers("Set-Cookie")) response.addHeader("Set-Cookie", cookie);
    }

    private void copyHeader(okhttp3.Response upstream, Response response, String name) {
        String value = upstream.header(name);
        if (value != null) response.addHeader(name, value);
    }

    private boolean isPlaylist(String target, String contentType) {
        String path = target.split("[?#]")[0].toLowerCase(Locale.US);
        String type = contentType.toLowerCase(Locale.US);
        return path.endsWith(".m3u8") || path.endsWith(".m3u")
                || type.contains("mpegurl") || type.contains("x-mpegurl");
    }

    private boolean isSniffable(String contentType) {
        String type = contentType.toLowerCase(Locale.US);
        return type.contains("octet-stream") || type.startsWith("text/plain") || type.contains("binary");
    }

    private String rewritePlaylist(String token, Entry entry, String base, String body) {
        Map<String, String> defines = new HashMap<>();
        for (String line : body.split("\n", -1)) {
            Matcher matcher = DEFINE.matcher(line.trim());
            if (matcher.find() && matcher.group(2) != null) defines.put(matcher.group(1), matcher.group(2));
        }
        StringBuilder out = new StringBuilder(body.length() + 256);
        for (String line : body.split("\n", -1)) {
            String trimmed = line.trim();
            if (trimmed.startsWith("#EXT")) {
                // Only real HLS tags get URI rewriting; comment lines pass through.
                Matcher matcher = URI_ATTR.matcher(line);
                StringBuffer replaced = new StringBuffer();
                while (matcher.find()) {
                    String ref = matcher.group(1) != null ? matcher.group(1) : matcher.group(2);
                    String rewritten = rewriteRef(token, entry, base, defines, ref);
                    matcher.appendReplacement(replaced, Matcher.quoteReplacement("URI=\"" + rewritten + "\""));
                }
                matcher.appendTail(replaced);
                out.append(replaced);
            } else if (!trimmed.isEmpty() && !trimmed.startsWith("#")) {
                out.append(rewriteRef(token, entry, base, defines, trimmed));
            } else {
                out.append(line);
            }
            out.append('\n');
        }
        return out.toString();
    }

    private String rewriteRef(String token, Entry entry, String base, Map<String, String> defines, String ref) {
        if (ref == null) return "";
        String expanded = expandVariables(base, defines, ref.trim());
        String lower = expanded.toLowerCase(Locale.US);
        // Inline/data/blob references are already self-contained (or
        // unusable by the TV); proxying them would break the key/segment.
        if (lower.startsWith("data:") || lower.startsWith("blob:") || lower.startsWith("javascript:")) return ref;
        String resolved = resolve(base, expanded);
        if (resolved == null) return ref;
        String host = hostOf(resolved);
        if (host != null) entry.allowedHosts.add(host);
        return proxyUrl(token, resolved);
    }

    private String expandVariables(String base, Map<String, String> defines, String ref) {
        String result = ref;
        for (Map.Entry<String, String> define : defines.entrySet()) {
            result = result.replace("{$" + define.getKey() + "}", define.getValue());
        }
        if (result.contains("{$host}")) {
            try {
                URI uri = URI.create(base);
                String authority = uri.getScheme() + "://" + uri.getRawAuthority();
                result = result.replace("{$host}", authority);
            } catch (IllegalArgumentException ignored) {
            }
        }
        return result;
    }

    private String proxyUrl(String token, String target) {
        String encoded = Base64.getUrlEncoder().withoutPadding().encodeToString(target.getBytes(StandardCharsets.UTF_8));
        return Server.get().getAddress() + PREFIX + token + "/u/" + encoded;
    }

    private String resolve(String base, String ref) {
        try {
            return URI.create(base).resolve(ref.replace(" ", "%20")).toString();
        } catch (IllegalArgumentException e) {
            return null;
        }
    }

    private static String hostOf(String url) {
        if (url == null) return null;
        try {
            String host = URI.create(url).getHost();
            return host == null ? null : host.toLowerCase(Locale.US);
        } catch (IllegalArgumentException e) {
            return null;
        }
    }

    private static boolean sameSite(String a, String b) {
        if (a == null || b == null) return false;
        if (a.equals(b)) return true;
        return registrable(a).equals(registrable(b));
    }

    // 常见二级公共后缀：example.co.uk 的可注册域是三段，只取后两段会把
    // a.co.uk 与 b.co.uk 判同站、把 Cookie/Authorization 带到异站
    private static final java.util.Set<String> SECOND_LEVEL_SUFFIXES = java.util.Set.of(
            "co.uk", "org.uk", "ac.uk", "gov.uk", "me.uk", "net.uk",
            "com.cn", "net.cn", "org.cn", "gov.cn", "edu.cn", "ac.cn",
            "com.tw", "org.tw", "net.tw", "com.hk", "org.hk", "net.hk",
            "com.au", "net.au", "org.au", "co.jp", "or.jp", "ne.jp", "ac.jp",
            "co.kr", "or.kr", "ne.kr", "com.br", "com.mx", "co.in", "com.in",
            "com.sg", "com.my", "co.nz", "org.nz", "com.ar", "com.co",
            "com.pe", "com.vn", "com.ph", "com.tr", "co.za", "com.ng",
            "com.pk", "com.bd", "com.eg", "com.sa", "com.ae", "co.id",
            "com.th", "co.th", "com.ua", "com.pl", "co.il", "com.kh");

    private static String registrable(String host) {
        String normalized = host.endsWith(".") ? host.substring(0, host.length() - 1) : host;
        // IP 主机（v4/v6）本身就是站点，不同 IP 永不同站
        if (isIpHost(normalized)) return normalized;
        String[] parts = normalized.split("\\.");
        if (parts.length <= 2) return normalized;
        String lastTwo = parts[parts.length - 2] + "." + parts[parts.length - 1];
        if (SECOND_LEVEL_SUFFIXES.contains(lastTwo) && parts.length > 3) {
            return parts[parts.length - 3] + "." + lastTwo;
        }
        if (SECOND_LEVEL_SUFFIXES.contains(lastTwo)) return normalized;
        return lastTwo;
    }

    private static boolean isIpHost(String host) {
        if (host.contains(":")) return true;
        String[] parts = host.split("\\.");
        if (parts.length != 4) return false;
        for (String part : parts) {
            if (part.isEmpty() || part.length() > 3) return false;
            for (int i = 0; i < part.length(); i++) if (!Character.isDigit(part.charAt(i))) return false;
        }
        return true;
    }

    private static final class SlotInputStream extends FilterInputStream {
        private boolean released;

        SlotInputStream(InputStream in) {
            super(in);
        }

        private void release() {
            if (!released) {
                released = true;
                SLOTS.release();
            }
        }

        @Override
        public int read() throws IOException {
            int value = super.read();
            if (value < 0) release();
            return value;
        }

        @Override
        public int read(byte[] buffer, int offset, int length) throws IOException {
            int count = super.read(buffer, offset, length);
            if (count < 0) release();
            return count;
        }

        @Override
        public void close() throws IOException {
            try {
                super.close();
            } finally {
                release();
            }
        }
    }
}

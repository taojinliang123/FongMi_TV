package com.fongmi.android.tv.server.process;

import com.fongmi.android.tv.server.Nano;
import com.fongmi.android.tv.server.Server;
import com.fongmi.android.tv.server.impl.Process;
import com.github.catvod.net.OkHttp;

import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.util.Base64;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import fi.iki.elonen.NanoHTTPD;
import fi.iki.elonen.NanoHTTPD.IHTTPSession;
import fi.iki.elonen.NanoHTTPD.Method;
import fi.iki.elonen.NanoHTTPD.Response;
import fi.iki.elonen.NanoHTTPD.Response.Status;
import okhttp3.Request;

/**
 * DLNA has no standard way to pass Referer/UA/Cookie to a renderer, so a
 * header-protected stream is re-served from the phone: the TV only ever
 * talks to this endpoint and the stored headers are added upstream.
 * HLS playlists are rewritten so segments/keys also come through here.
 */
public class CastProxy implements Process {

    private static final String PREFIX = "/castproxy/";
    private static final Pattern URI_ATTR = Pattern.compile("URI=\"([^\"]+)\"");
    private static final Map<String, Entry> ENTRIES = new ConcurrentHashMap<>();

    private record Entry(String url, Map<String, String> headers) {
    }

    /** Registers url+headers and returns the LAN URL to hand to the TV, or null when the local server is not running. */
    public static String register(String url, Map<String, String> headers) {
        if (Server.get().start()) {
            String token = UUID.randomUUID().toString().replace("-", "");
            ENTRIES.put(token, new Entry(url, new LinkedHashMap<>(headers)));
            return Server.get().getAddress() + PREFIX + token + "/" + fileName(url);
        }
        return null;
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
        return name.isEmpty() ? "stream" : name;
    }

    @Override
    public boolean isRequest(IHTTPSession session, String url) {
        return url.startsWith(PREFIX);
    }

    @Override
    public Response doResponse(IHTTPSession session, String url, Map<String, String> files) {
        String[] parts = url.substring(PREFIX.length()).split("/", 3);
        Entry entry = parts.length > 0 ? ENTRIES.get(parts[0]) : null;
        if (entry == null) return Nano.error(Status.NOT_FOUND, "Cast session ended");
        String target = entry.url();
        if (parts.length == 3 && parts[1].equals("u")) {
            try {
                target = new String(Base64.getUrlDecoder().decode(parts[2]), StandardCharsets.UTF_8);
            } catch (IllegalArgumentException e) {
                return Nano.error(Status.BAD_REQUEST, "Bad cast proxy target");
            }
        }
        return fetch(session, parts[0], entry, target);
    }

    private Response fetch(IHTTPSession session, String token, Entry entry, String target) {
        Request.Builder builder = new Request.Builder().url(target);
        entry.headers().forEach((key, value) -> {
            if (value != null && !key.equalsIgnoreCase("Range") && !key.equalsIgnoreCase("Host")) builder.header(key, value);
        });
        String range = session.getHeaders().get("range");
        if (range != null) builder.header("Range", range);
        if (session.getMethod() == Method.HEAD) builder.head();
        try {
            okhttp3.Response upstream = OkHttp.player().newCall(builder.build()).execute();
            return toResponse(session, token, target, upstream);
        } catch (IOException | IllegalArgumentException e) {
            return Nano.error(Status.BAD_GATEWAY, "Cast proxy fetch failed: " + e.getMessage());
        }
    }

    private Response toResponse(IHTTPSession session, String token, String target, okhttp3.Response upstream) throws IOException {
        String contentType = upstream.header("Content-Type", "application/octet-stream");
        Status status = Status.lookup(upstream.code());
        if (status == null) status = upstream.isSuccessful() ? Status.OK : Status.BAD_GATEWAY;
        if (isPlaylist(target, contentType) && upstream.isSuccessful() && session.getMethod() != Method.HEAD) {
            String body = upstream.body() == null ? "" : upstream.body().string();
            upstream.close();
            byte[] bytes = rewritePlaylist(token, upstream.request().url().toString(), body).getBytes(StandardCharsets.UTF_8);
            Response response = NanoHTTPD.newFixedLengthResponse(status, "application/vnd.apple.mpegurl", new ByteArrayInputStream(bytes), bytes.length);
            response.addHeader("Cache-Control", "no-cache");
            return response;
        }
        InputStream stream = upstream.body() == null ? new ByteArrayInputStream(new byte[0]) : upstream.body().byteStream();
        long length = upstream.body() == null ? 0 : upstream.body().contentLength();
        Response response = length >= 0
                ? NanoHTTPD.newFixedLengthResponse(status, contentType, stream, length)
                : NanoHTTPD.newChunkedResponse(status, contentType, stream);
        copyHeader(upstream, response, "Content-Range");
        copyHeader(upstream, response, "Accept-Ranges");
        if (upstream.header("Accept-Ranges") == null && upstream.code() == 206) response.addHeader("Accept-Ranges", "bytes");
        return response;
    }

    private void copyHeader(okhttp3.Response upstream, Response response, String name) {
        String value = upstream.header(name);
        if (value != null) response.addHeader(name, value);
    }

    private boolean isPlaylist(String target, String contentType) {
        String path = target.split("[?#]")[0].toLowerCase();
        return path.endsWith(".m3u8") || path.endsWith(".m3u") || contentType.contains("mpegurl");
    }

    private String rewritePlaylist(String token, String base, String body) {
        StringBuilder out = new StringBuilder(body.length() + 256);
        for (String line : body.split("\n", -1)) {
            String trimmed = line.trim();
            if (trimmed.startsWith("#")) {
                Matcher matcher = URI_ATTR.matcher(line);
                StringBuffer replaced = new StringBuffer();
                while (matcher.find()) matcher.appendReplacement(replaced, Matcher.quoteReplacement("URI=\"" + proxyUrl(token, resolve(base, matcher.group(1))) + "\""));
                matcher.appendTail(replaced);
                out.append(replaced);
            } else if (!trimmed.isEmpty()) {
                out.append(proxyUrl(token, resolve(base, trimmed)));
            } else {
                out.append(line);
            }
            out.append('\n');
        }
        return out.toString();
    }

    private String proxyUrl(String token, String target) {
        String encoded = Base64.getUrlEncoder().withoutPadding().encodeToString(target.getBytes(StandardCharsets.UTF_8));
        return Server.get().getAddress() + PREFIX + token + "/u/" + encoded;
    }

    private String resolve(String base, String ref) {
        try {
            return URI.create(base).resolve(ref).toString();
        } catch (IllegalArgumentException e) {
            return ref;
        }
    }
}

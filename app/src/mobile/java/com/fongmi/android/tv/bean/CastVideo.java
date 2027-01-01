package com.fongmi.android.tv.bean;

import com.fongmi.android.tv.player.PlayerManager;
import com.fongmi.android.tv.player.media.MediaItemFactory;
import com.fongmi.android.tv.server.Server;
import com.fongmi.android.tv.setting.Setting;
import com.github.catvod.utils.Path;
import com.github.catvod.utils.Util;

import java.io.File;
import java.net.InetAddress;
import java.net.NetworkInterface;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.util.Enumeration;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * Snapshot handed to a DLNA renderer. {@code url}/{@code subtitleUrl} are
 * the LAN-reachable forms given to the TV (127.0.0.1 rewritten to the LAN
 * address, file:// served over HTTP); {@code originalUrl} is the player's
 * own URL, kept so the end-of-cast resume check compares like with like
 * instead of never matching a transformed local stream.
 */
public record CastVideo(String name, String url, long position, Map<String, String> headers, long duration,
                        String subtitleUrl, String subtitleMime, boolean drm, boolean danmaku, float speed, String format,
                        String originalUrl, boolean live, boolean wasPlaying, long size) {

    public static CastVideo create(PlayerManager player, long position) {
        Sub sub = pickSubtitle(player.getSubs());
        String url = player.getUrl();
        return new CastVideo(player.getMediaTitle(), url, position, meaningfulHeaders(player.getHeaders()),
                player.getDuration(), sub == null ? "" : sub.getUrl(), sub == null ? "" : sub.getFormat(),
                player.hasDrm(), player.hasDanmaku(), player.getSpeed(), player.getFormat(),
                url, player.isLive(), player.isPlaying(), localSize(url));
    }

    /** The subtitle the user actually selected (forced flag, moved first by PlaySpec.setSub), not just the first http one. */
    private static Sub pickSubtitle(List<Sub> subs) {
        if (subs == null) return null;
        Sub fallback = null;
        for (Sub sub : subs) {
            if (sub == null || sub.getUrl().isEmpty()) continue;
            if (sub.isForced()) return sub;
            if (fallback == null) fallback = sub;
        }
        return fallback;
    }

    private static long localSize(String url) {
        try {
            if (url == null) return 0;
            String path = url.startsWith("file://") ? URI.create(url).getPath() : url.startsWith("/") ? url : null;
            if (path == null) return 0;
            File file = new File(path);
            return file.isFile() ? file.length() : 0;
        } catch (Exception e) {
            return 0;
        }
    }

    /**
     * The player always carries a User-Agent (app default or the user's
     * setting); that alone must not force the stream through the phone
     * proxy. Only source-specific headers (Referer/Cookie/custom UA/…)
     * are kept, and those are what a TV would otherwise miss.
     */
    private static Map<String, String> meaningfulHeaders(Map<String, String> headers) {
        Map<String, String> result = new LinkedHashMap<>();
        if (headers == null) return result;
        headers.forEach((key, value) -> {
            if (key == null || value == null || value.isEmpty()) return;
            if (key.equalsIgnoreCase("Cache-Control")) return;
            if (key.equalsIgnoreCase("User-Agent") && (value.equals(MediaItemFactory.getDefaultUserAgent()) || value.equals(Setting.getUa()))) return;
            result.put(key, value);
        });
        return result;
    }

    public CastVideo {
        headers = headers == null ? new LinkedHashMap<>() : new LinkedHashMap<>(headers);
        name = name == null ? "" : name;
        subtitleUrl = subtitleUrl == null ? "" : toLanUrl(subtitleUrl);
        subtitleMime = subtitleMime == null ? "" : subtitleMime;
        format = format == null ? "" : format;
        originalUrl = originalUrl == null ? url : originalUrl;
        url = url == null ? "" : toLanUrl(url);
    }

    /** Rewrites loopback/file URLs to the phone's LAN address; leaves the URL untouched when no LAN address is known. */
    private static String toLanUrl(String value) {
        if (value == null || value.isEmpty()) return value == null ? "" : value;
        String ip = Util.getIp();
        if (value.startsWith("file")) {
            if (ip.isEmpty()) return value;
            String path = value.replace(Path.rootPath(), "").replace("://", "");
            return Server.get().getAddress() + "/" + encodePath(path);
        }
        if (value.contains("127.0.0.1") || value.contains("://localhost")) {
            if (ip.isEmpty()) return value;
            return value.replace("127.0.0.1", ip).replace("://localhost", "://" + ip);
        }
        return value;
    }

    /** Percent-encodes spaces/non-ASCII/control chars in a path, keeping structure and existing escapes. */
    public static String encodePath(String path) {
        StringBuilder out = new StringBuilder(path.length());
        for (byte b : path.getBytes(StandardCharsets.UTF_8)) {
            int c = b & 0xFF;
            if (c < 0x21 || c > 0x7E || c == '"' || c == '<' || c == '>' || c == '\\' || c == '^' || c == '`' || c == '{' || c == '|' || c == '}') {
                out.append('%').append(String.format("%02X", c));
            } else {
                out.append((char) c);
            }
        }
        return out.toString();
    }

    public boolean isLocal() {
        return isLocalUrl(url) || isLocalUrl(originalUrl);
    }

    public boolean subtitleIsLocal() {
        return !subtitleUrl.isEmpty() && isLocalUrl(subtitleUrl);
    }

    /**
     * True when the URL is served by this phone: loopback, or any of this
     * device's interface addresses (dual-NIC/VPN/IP-change safe, unlike
     * comparing against the single Util.getIp() guess).
     */
    public static boolean isLocalUrl(String value) {
        if (value == null || value.isEmpty()) return false;
        if (value.startsWith("file")) return true;
        String host;
        try {
            host = URI.create(value).getHost();
        } catch (Exception e) {
            return value.contains("127.0.0.1") || value.contains("localhost");
        }
        if (host == null) return false;
        if (host.equals("localhost") || host.equals("127.0.0.1") || host.equals("::1")) return true;
        return localAddresses().contains(host);
    }

    private static volatile Set<String> cachedAddresses;
    private static volatile long cachedAt;

    private static Set<String> localAddresses() {
        long now = System.currentTimeMillis();
        Set<String> cached = cachedAddresses;
        if (cached != null && now - cachedAt < 30_000) return cached;
        Set<String> result = new HashSet<>();
        try {
            for (Enumeration<NetworkInterface> interfaces = NetworkInterface.getNetworkInterfaces(); interfaces.hasMoreElements(); ) {
                for (Enumeration<InetAddress> addresses = interfaces.nextElement().getInetAddresses(); addresses.hasMoreElements(); ) {
                    result.add(addresses.nextElement().getHostAddress());
                }
            }
        } catch (Exception ignored) {
        }
        String ip = Util.getIp();
        if (!ip.isEmpty()) result.add(ip);
        cachedAddresses = result;
        cachedAt = now;
        return result;
    }
}

package com.fongmi.android.tv.bean;

import com.fongmi.android.tv.player.PlayerManager;
import com.fongmi.android.tv.player.media.MediaItemFactory;
import com.fongmi.android.tv.server.Server;
import com.fongmi.android.tv.setting.Setting;
import com.github.catvod.utils.Path;
import com.github.catvod.utils.Util;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

public record CastVideo(String name, String url, long position, Map<String, String> headers, long duration,
                        String subtitleUrl, String subtitleMime, boolean drm, boolean danmaku, float speed, String format) {

    public static CastVideo create(PlayerManager player, long position) {
        Sub sub = pickSubtitle(player.getSubs());
        return new CastVideo(player.getMediaTitle(), player.getUrl(), position, meaningfulHeaders(player.getHeaders()),
                player.getDuration(), sub == null ? "" : sub.getUrl(), sub == null ? "" : sub.getFormat(),
                player.hasDrm(), player.hasDanmaku(), player.getSpeed(), player.getFormat());
    }

    private static Sub pickSubtitle(List<Sub> subs) {
        if (subs == null) return null;
        for (Sub sub : subs) if (sub != null && !sub.getUrl().isEmpty() && sub.getUrl().startsWith("http")) return sub;
        return null;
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
        subtitleUrl = subtitleUrl == null ? "" : subtitleUrl;
        subtitleMime = subtitleMime == null ? "" : subtitleMime;
        format = format == null ? "" : format;
        if (url != null && url.startsWith("file")) url = Server.get().getAddress() + "/" + url.replace(Path.rootPath(), "").replace("://", "");
        if (url != null && url.contains("127.0.0.1")) url = url.replace("127.0.0.1", Util.getIp());
        if (subtitleUrl.contains("127.0.0.1")) subtitleUrl = subtitleUrl.replace("127.0.0.1", Util.getIp());
    }

    public boolean isLocal() {
        if (url == null) return false;
        String ip = Util.getIp();
        return url.contains("127.0.0.1") || url.contains("localhost") || (!ip.isEmpty() && url.contains("://" + ip + ":"));
    }
}

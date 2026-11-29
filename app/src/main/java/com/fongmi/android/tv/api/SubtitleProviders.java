package com.fongmi.android.tv.api;

import android.text.TextUtils;

import com.fongmi.android.tv.bean.SubtitleSearchItem;
import com.fongmi.android.tv.setting.SubtitleSetting;
import com.fongmi.android.tv.utils.SubtitleArchive;
import com.github.catvod.net.OkHttp;
import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;

import java.io.File;
import java.io.IOException;
import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import okhttp3.MediaType;
import okhttp3.Request;
import okhttp3.RequestBody;
import okhttp3.Response;
import okhttp3.ResponseBody;

/**
 * ASSRT 之外的字幕源（均为阻塞调用，由 SubtitleApi 在后台线程聚合）：
 * SubHD（解析搜索页 + prepare-download 下载）、字幕库 srtku（解析搜索/详情/下载页）、
 * OpenSubtitles（官方 REST API，需要用户自备 API Key）。
 */
public final class SubtitleProviders {

    private static final String UA = "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/126.0 Safari/537.36";
    private static final String SUBHD = "https://subhd.tv";
    private static final String ZIMUKU = "https://srtku.com";
    private static final String OPENSUBTITLES = "https://api.opensubtitles.com/api/v1";

    private SubtitleProviders() {
    }

    public record Result(List<SubtitleSearchItem> items, boolean hasMore) {

        static Result empty() {
            return new Result(List.of(), false);
        }
    }

    // ---------- 通用 HTTP ----------

    private static String get(String url, String referer) throws IOException {
        Request.Builder builder = new Request.Builder().url(url).header("User-Agent", UA);
        if (!TextUtils.isEmpty(referer)) builder.header("Referer", referer);
        try (Response response = OkHttp.client().newCall(builder.build()).execute()) {
            ResponseBody body = response.body();
            String text = body == null ? "" : body.string();
            if (!response.isSuccessful()) throw new IOException("HTTP " + response.code());
            return text;
        }
    }

    private static String encode(String text) {
        return URLEncoder.encode(text, StandardCharsets.UTF_8);
    }

    private static String stripTags(String html) {
        return html.replaceAll("<[^>]+>", " ").replace("&nbsp;", " ").replace("&amp;", "&").trim();
    }

    private static String joinFound(String text, String... tokens) {
        List<String> found = new ArrayList<>();
        for (String token : tokens) if (text.contains(token) && !found.contains(token)) found.add(token);
        return String.join(" ", found);
    }

    // ---------- 迅雷 ----------

    public static Result searchXunlei(String keyword, int page) throws IOException {
        if (page > 0) return Result.empty();
        String text = get("https://api-shoulei-ssl.xunlei.com/oracle/subtitle?name=" + encode(keyword), "");
        JsonObject root = JsonParser.parseString(text).getAsJsonObject();
        if (!root.has("code") || root.get("code").getAsInt() != 0) throw new IOException("迅雷字幕接口异常");
        List<SubtitleSearchItem> items = new ArrayList<>();
        JsonArray data = root.has("data") ? root.getAsJsonArray("data") : new JsonArray();
        for (JsonElement element : data) {
            JsonObject object = element.getAsJsonObject();
            String name = object.has("name") ? object.get("name").getAsString() : "";
            String url = object.has("url") ? object.get("url").getAsString() : "";
            if (TextUtils.isEmpty(name) || !url.startsWith("http")) continue;
            String ext = object.has("ext") ? object.get("ext").getAsString() : "";
            items.add(SubtitleSearchItem.fromSource(SubtitleSearchItem.SOURCE_XUNLEI, "", name, url, ext.toUpperCase(java.util.Locale.ROOT)));
        }
        return new Result(items, false);
    }

    // ---------- SubHD ----------

    private static final Pattern SUBHD_TITLE = Pattern.compile("class=\"link-dark align-middle\" href='/a/([A-Za-z0-9]+)'[^>]*>([^<]+)</a>");
    private static final Pattern SUBHD_RELEASE = Pattern.compile("view-text[^>]*>\\s*<a[^>]*>([^<]+)</a>");
    private static final Pattern SUBHD_FORMAT = Pattern.compile(">(ASS|SRT|SSA|VTT|SUP)<");

    public static Result searchSubhd(String keyword, int page) throws IOException {
        String url = SUBHD + "/search/" + encode(keyword) + (page > 0 ? "/" + (page + 1) : "");
        String html = get(url, SUBHD + "/");
        List<SubtitleSearchItem> items = new ArrayList<>();
        Matcher matcher = SUBHD_TITLE.matcher(html);
        List<int[]> spans = new ArrayList<>();
        List<String[]> heads = new ArrayList<>();
        while (matcher.find()) {
            spans.add(new int[]{matcher.start(), matcher.end()});
            heads.add(new String[]{matcher.group(1), matcher.group(2).trim()});
        }
        for (int i = 0; i < heads.size(); i++) {
            int from = spans.get(i)[1];
            int to = i + 1 < spans.size() ? spans.get(i + 1)[0] : Math.min(html.length(), from + 2500);
            String block = html.substring(from, Math.min(to, from + 2500));
            String release = "";
            Matcher releaseMatcher = SUBHD_RELEASE.matcher(block);
            if (releaseMatcher.find()) release = releaseMatcher.group(1).trim();
            String plain = stripTags(block);
            String lang = joinFound(plain, "简体", "繁体", "英语", "日语", "韩语", "双语");
            Matcher formatMatcher = SUBHD_FORMAT.matcher(block);
            if (formatMatcher.find()) lang = TextUtils.isEmpty(lang) ? formatMatcher.group(1) : lang + " " + formatMatcher.group(1);
            String name = TextUtils.isEmpty(release) ? heads.get(i)[1] : release;
            items.add(SubtitleSearchItem.fromSource(SubtitleSearchItem.SOURCE_SUBHD, heads.get(i)[0], name, "", lang));
        }
        return new Result(items, items.size() >= 20);
    }

    public static List<SubtitleSearchItem> resolveSubhd(SubtitleSearchItem item) throws IOException {
        String sid = item.getRef();
        String referer = SUBHD + "/a/" + sid;
        Request prepare = new Request.Builder().url(SUBHD + "/api/sub/prepare-download")
                .header("User-Agent", UA).header("Referer", referer)
                .post(RequestBody.create("{\"sid\":\"" + sid + "\"}", MediaType.get("application/json; charset=utf-8"))).build();
        String downPath;
        StringBuilder cookie = new StringBuilder();
        try (Response response = OkHttp.client().newCall(prepare).execute()) {
            ResponseBody body = response.body();
            String text = body == null ? "" : body.string();
            if (!response.isSuccessful()) throw new IOException("HTTP " + response.code());
            for (String value : response.headers("Set-Cookie")) {
                int cut = value.indexOf(';');
                if (cookie.length() > 0) cookie.append("; ");
                cookie.append(cut > 0 ? value.substring(0, cut) : value);
            }
            JsonObject json = JsonParser.parseString(text).getAsJsonObject();
            if (!json.has("success") || !json.get("success").getAsBoolean() || !json.has("url")) throw new IOException("SubHD 下载准备失败");
            downPath = json.get("url").getAsString();
        }
        String downUrl = downPath.startsWith("http") ? downPath : SUBHD + downPath;
        Request.Builder download = new Request.Builder().url(downUrl).header("User-Agent", UA).header("Referer", referer);
        if (cookie.length() > 0) download.header("Cookie", cookie.toString());
        byte[] data;
        String fileName;
        try (Response response = OkHttp.client().newCall(download.build()).execute()) {
            ResponseBody body = response.body();
            if (!response.isSuccessful() || body == null) throw new IOException("HTTP " + response.code());
            String type = response.header("Content-Type", "");
            data = body.bytes();
            if (type.contains("text/html") || (data.length > 0 && data[0] == '<')) throw new IOException("SubHD 下载被拦截，请稍后再试");
            fileName = dispositionName(response.header("Content-Disposition"));
        }
        if (TextUtils.isEmpty(fileName)) fileName = item.getName();
        File dir = SubtitleArchive.getDir(downUrl);
        if (!dir.exists()) dir.mkdirs();
        File file = new File(dir, sanitize(fileName));
        Files.write(file.toPath(), data);
        if (SubtitleArchive.isZip(file.getName(), downUrl)) {
            List<File> files = SubtitleArchive.unzip(file, SubtitleArchive.getDir(downUrl));
            if (files.isEmpty()) throw new IOException("压缩包内没有字幕文件");
            return SubtitleSearchItem.fromFiles(files, item.getLang());
        }
        return SubtitleSearchItem.fromFiles(List.of(file), item.getLang());
    }

    private static String dispositionName(String disposition) {
        if (TextUtils.isEmpty(disposition)) return "";
        Matcher utf8 = Pattern.compile("filename\\*=UTF-8''([^;]+)").matcher(disposition);
        if (utf8.find()) return java.net.URLDecoder.decode(utf8.group(1), StandardCharsets.UTF_8);
        Matcher plain = Pattern.compile("filename=\"?([^\";]+)\"?").matcher(disposition);
        return plain.find() ? plain.group(1).trim() : "";
    }

    private static String sanitize(String name) {
        String clean = name.replaceAll("[\\\\/:*?\"<>|]", "_").trim();
        return clean.isEmpty() ? "subtitle" : clean;
    }

    // ---------- 字幕库（srtku） ----------

    private static final Pattern ZIMUKU_ITEM = Pattern.compile("href=\"/detail/(\\d+)\\.html\"[^>]*>([^<]+)</a>");
    private static final Pattern ZIMUKU_DLD = Pattern.compile("href=\"([^\"]*/dld/[^\"]+)\"");
    private static final Pattern ZIMUKU_FILE = Pattern.compile("<a[^>]+href=\"(https?://[^\"]+)\"[^>]*>([^<]*)</a>");

    private static void checkZimukuCaptcha(String html) throws IOException {
        if (html.contains("security_verify") || html.contains("网站防火墙") || html.contains("访问认证")) throw new IOException("字幕库触发人机验证，暂时不可用");
    }

    public static Result searchZimuku(String keyword, int page) throws IOException {
        if (page > 0) return Result.empty();
        String html = get(ZIMUKU + "/search?q=" + encode(keyword), ZIMUKU + "/");
        checkZimukuCaptcha(html);
        List<SubtitleSearchItem> items = new ArrayList<>();
        Set<String> seen = new LinkedHashSet<>();
        Matcher matcher = ZIMUKU_ITEM.matcher(html);
        List<int[]> spans = new ArrayList<>();
        List<String[]> heads = new ArrayList<>();
        while (matcher.find()) {
            if (matcher.group(2).trim().isEmpty() || !seen.add(matcher.group(1))) continue;
            spans.add(new int[]{matcher.start(), matcher.end()});
            heads.add(new String[]{matcher.group(1), matcher.group(2).trim()});
        }
        for (int i = 0; i < heads.size(); i++) {
            int from = spans.get(i)[1];
            int to = i + 1 < spans.size() ? spans.get(i + 1)[0] : Math.min(html.length(), from + 1200);
            String plain = stripTags(html.substring(from, Math.min(to, from + 1200)));
            String lang = joinFound(plain, "简体", "繁体", "英文", "英语", "双语", "中英");
            String format = joinFound(plain, "SRT", "ASS", "SSA", "VTT");
            if (!format.isEmpty()) lang = TextUtils.isEmpty(lang) ? format : lang + " " + format;
            items.add(SubtitleSearchItem.fromSource(SubtitleSearchItem.SOURCE_ZIMUKU, heads.get(i)[0], heads.get(i)[1], "", lang));
        }
        return new Result(items, false);
    }

    public static List<SubtitleSearchItem> resolveZimuku(SubtitleSearchItem item) throws IOException {
        String detailUrl = ZIMUKU + "/detail/" + item.getRef() + ".html";
        String detail = get(detailUrl, ZIMUKU + "/");
        checkZimukuCaptcha(detail);
        Matcher dldMatcher = ZIMUKU_DLD.matcher(detail);
        if (!dldMatcher.find()) throw new IOException("字幕库未找到下载页");
        String dld = dldMatcher.group(1);
        String dldUrl = dld.startsWith("http") ? dld : ZIMUKU + dld;
        String page = get(dldUrl, detailUrl);
        checkZimukuCaptcha(page);
        List<SubtitleSearchItem> items = new ArrayList<>();
        Set<String> seen = new LinkedHashSet<>();
        Matcher fileMatcher = ZIMUKU_FILE.matcher(page);
        while (fileMatcher.find()) {
            String url = fileMatcher.group(1);
            String text = fileMatcher.group(2).trim();
            if (!seen.add(url) || !SubtitleArchive.isSupported(text, url)) continue;
            String name = text.length() >= 4 ? text : url.substring(url.lastIndexOf('/') + 1);
            items.add(SubtitleSearchItem.fromSource(SubtitleSearchItem.SOURCE_ZIMUKU, item.getRef(), name, url, item.getLang()));
        }
        if (items.isEmpty()) throw new IOException("字幕库未找到下载链接");
        return items;
    }

    // ---------- OpenSubtitles ----------

    private static Request.Builder osRequest(String url) {
        return new Request.Builder().url(url)
                .header("Api-Key", SubtitleSetting.getOpensubtitlesKey())
                .header("User-Agent", "FongMiTV")
                .header("Accept", "application/json");
    }

    public static Result searchOpensubtitles(String keyword, int page) throws IOException {
        String url = OPENSUBTITLES + "/subtitles?query=" + encode(keyword) + "&languages=zh-cn,zh-tw,en&page=" + (page + 1);
        String text;
        try (Response response = OkHttp.client().newCall(osRequest(url).build()).execute()) {
            ResponseBody body = response.body();
            text = body == null ? "" : body.string();
            if (!response.isSuccessful()) throw new IOException("OpenSubtitles HTTP " + response.code());
        }
        JsonObject root = JsonParser.parseString(text).getAsJsonObject();
        int totalPages = root.has("total_pages") ? root.get("total_pages").getAsInt() : 1;
        List<SubtitleSearchItem> items = new ArrayList<>();
        JsonArray data = root.has("data") ? root.getAsJsonArray("data") : new JsonArray();
        for (JsonElement element : data) {
            JsonObject attributes = element.getAsJsonObject().getAsJsonObject("attributes");
            if (attributes == null) continue;
            JsonArray files = attributes.has("files") ? attributes.getAsJsonArray("files") : new JsonArray();
            if (files.isEmpty()) continue;
            JsonObject file = files.get(0).getAsJsonObject();
            String fileId = file.has("file_id") ? file.get("file_id").getAsString() : "";
            if (fileId.isEmpty()) continue;
            String name = file.has("file_name") ? file.get("file_name").getAsString() : "";
            if (TextUtils.isEmpty(name) && attributes.has("release")) name = attributes.get("release").getAsString();
            String lang = attributes.has("language") ? attributes.get("language").getAsString() : "";
            items.add(SubtitleSearchItem.fromSource(SubtitleSearchItem.SOURCE_OPENSUBTITLES, fileId, name, "", lang));
        }
        return new Result(items, page + 1 < totalPages);
    }

    public static List<SubtitleSearchItem> resolveOpensubtitles(SubtitleSearchItem item) throws IOException {
        long fileId;
        try {
            fileId = Long.parseLong(item.getRef());
        } catch (NumberFormatException e) {
            throw new IOException("OpenSubtitles 文件编号无效");
        }
        Request request = osRequest(OPENSUBTITLES + "/download")
                .post(RequestBody.create("{\"file_id\":" + fileId + "}", MediaType.get("application/json; charset=utf-8"))).build();
        try (Response response = OkHttp.client().newCall(request).execute()) {
            ResponseBody body = response.body();
            String text = body == null ? "" : body.string();
            if (!response.isSuccessful()) {
                String message = "";
                try {
                    JsonObject error = JsonParser.parseString(text).getAsJsonObject();
                    if (error.has("message")) message = error.get("message").getAsString();
                } catch (Exception ignored) {
                }
                throw new IOException(TextUtils.isEmpty(message) ? "OpenSubtitles HTTP " + response.code() : message);
            }
            JsonObject json = JsonParser.parseString(text).getAsJsonObject();
            String link = json.has("link") ? json.get("link").getAsString() : "";
            String name = json.has("file_name") ? json.get("file_name").getAsString() : item.getName();
            if (link.isEmpty()) throw new IOException("OpenSubtitles 未返回下载链接");
            return List.of(item.withNameUrl(name, link));
        }
    }

}

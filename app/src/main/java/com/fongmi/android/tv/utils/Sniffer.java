package com.fongmi.android.tv.utils;

import android.net.Uri;
import android.text.SpannableStringBuilder;
import android.text.Spanned;
import android.text.TextUtils;
import android.text.style.ClickableSpan;

import com.fongmi.android.tv.api.config.RuleConfig;
import com.fongmi.android.tv.bean.Result;
import com.fongmi.android.tv.bean.Rule;
import com.fongmi.android.tv.player.extractor.Source;
import com.github.catvod.utils.Json;
import com.github.catvod.utils.Trans;
import com.github.catvod.utils.UriUtil;
import com.github.catvod.utils.Util;

import java.util.Arrays;
import java.util.List;
import java.util.function.Function;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

public class Sniffer {

    public static final Pattern CLICKER = Pattern.compile("\\[a=cr:(\\{.*?\\})\\/](.*?)\\[\\/a]");
    public static final Pattern AI_PUSH = Pattern.compile("(https?|ftp|thunder|magnet|ed2k|video|webview|push):\\S+", Pattern.CASE_INSENSITIVE);
    // ts 不入列：会误命中 HLS 分片文件，把几秒的片段当正片播
    // 前三段为自有规则；其余为 TVBoxOS 内置的站点特例（西瓜/抖音 CDN、66yk、网易与若干 php 播放端点），追加合并、互不影响
    public static final Pattern SNIFFER = Pattern.compile("https?://[^\\s]{12,}\\.(?:m3u8|mp4|mkv|flv|mp3|m4a|aac|mpd|webm|avi|mov|m4v|wmv|rm|mpg)|https?://.*?video/tos[^\\s]*|rtmp:[^\\s]+|https?://[^\\s]*?/player/m3u8play\\.php\\?url=[^\\s]*|https?://[^\\s]*?/player/[^\\s]*?[pP]lay\\.php\\?url=[^\\s]*|https?://[^\\s]*?/playlist/m3u8/\\?vid=[^\\s]*|https?://[^\\s]*?\\.php\\?type=m3u8&[^\\s]*|https?://[^\\s]*?/download\\.aspx\\?[^\\s]*|https?://[^\\s]*?/api/up_api\\.php\\?[^\\s]*|https?://[^\\s]*\\.66yk\\.cn[^\\s]*|https?://[^\\s]*?netease\\.com/file/[^\\s]*|https?://[^\\s]*?default\\.ixigua\\.com/[^\\s]*|https?://[^\\s]*?dycdn-tos\\.pstatp[^\\s]*|https?://[^\\s]{20,}?/m3u8\\?pt=m3u8[^\\s]*");

    public static String getUrl(String text) {
        if (Source.isPush(text) || "video".equals(UriUtil.scheme(text)) || UrlUtil.isWebView(text) || Json.isObj(text)) return text;
        Matcher m = AI_PUSH.matcher(text);
        if (!m.find()) return text;
        String url = m.group(0);
        if (text.contains("$") && (text.substring(0, m.start()).contains("$") || m.find())) return text;
        return url;
    }

    public static boolean isVideoFormat(String url) {
        return isVideoFormat(url, getRule(UriUtil.uri(url)));
    }

    static boolean isVideoFormat(String url, Rule rule) {
        for (String exclude : rule.getExclude()) if (url.contains(exclude)) return false;
        for (Pattern exclude : rule.getExcludePatterns()) if (exclude.matcher(url).find()) return false;
        for (String regex : rule.getRegex()) if (url.contains(regex)) return true;
        for (Pattern regex : rule.getRegexPatterns()) if (regex.matcher(url).find()) return true;
        String path = UriUtil.stripQueryAndFragment(url);
        if (url.contains("url=http") || url.contains("v=http") || path.contains(".html")) return false;
        return SNIFFER.matcher(url).find();
    }

    // 候选评分：正片高分立即起播，广告/预览/分片低分短等更好候选
    public static int score(String url) {
        if (url == null) return 0;
        String u = url.toLowerCase();
        String path = UriUtil.stripQueryAndFragment(u);
        int score = 0;
        if (path.endsWith(".m3u8") || path.endsWith(".mpd")) score += 50;
        else if (path.endsWith(".mp4") || path.endsWith(".mkv") || path.endsWith(".webm") || path.endsWith(".mov") || path.endsWith(".m4v")) score += 40;
        else if (path.endsWith(".flv") || path.endsWith(".avi") || path.endsWith(".wmv")) score += 30;
        else if (path.endsWith(".mp3") || path.endsWith(".m4a") || path.endsWith(".aac")) score += 20;
        else score += 25; // 无后缀/站点特例，能命中规则多半是正片
        if (u.contains("master") || u.contains("playlist") || u.contains("/index.")) score += 10;
        if (u.contains("1080") || u.contains("720") || u.contains("4k")) score += 5;
        if (u.contains("token=") || u.contains("sign=") || u.contains("auth_key=") || u.contains("expires=")) score += 5;
        if (u.contains("/ad/") || u.contains("/ads/") || u.contains("advert") || u.contains("preroll") || u.contains("popunder")) score -= 60;
        if (u.contains("preview") || u.contains("trailer") || u.contains("teaser") || u.contains("sample") || u.contains("promo")) score -= 50;
        if (u.contains("segment") || u.contains("chunk") || u.contains("fragment")) score -= 30;
        if (path.endsWith(".ts")) score -= 50;
        return score;
    }

    public static List<String> getScript(Uri uri) {
        return getRule(uri).getScript();
    }

    public static List<String> getClick(Uri uri) {
        return getRule(uri).getClick();
    }

    private static Rule getRule(Uri uri) {
        if (uri.getHost() == null) return Rule.empty();
        String hosts = TextUtils.join(",", Arrays.asList(UriUtil.host(uri), UriUtil.host(uri.getQueryParameter("url"))));
        for (Rule rule : RuleConfig.get().getRules()) for (String host : rule.getHosts()) if (Util.containOrMatch(hosts, host)) return rule;
        return Rule.empty();
    }

    public static SpannableStringBuilder buildClickable(String text, Function<Result, ClickableSpan> factory) {
        SpannableStringBuilder span = new SpannableStringBuilder();
        Matcher matcher = CLICKER.matcher(text);
        int last = 0;
        while (matcher.find()) {
            span.append(text, last, matcher.start());
            appendClickable(span, matcher, factory);
            last = matcher.end();
        }
        span.append(text, last, text.length());
        return span;
    }

    private static void appendClickable(SpannableStringBuilder span, Matcher matcher, Function<Result, ClickableSpan> factory) {
        int start = span.length();
        span.append(Trans.s2t(matcher.group(2).trim()));
        span.setSpan(factory.apply(Result.type(matcher.group(1))), start, span.length(), Spanned.SPAN_EXCLUSIVE_EXCLUSIVE);
    }
}

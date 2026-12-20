package com.fongmi.android.tv.player.exo;

import androidx.media3.common.util.UriUtil;

import com.fongmi.android.tv.api.config.RuleConfig;
import com.fongmi.android.tv.bean.Rule;
import com.fongmi.android.tv.setting.Setting;
import com.github.catvod.utils.Util;

import java.math.BigDecimal;
import java.net.URI;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.regex.PatternSyntaxException;

/**
 * HLS 播放列表去广告：移植 TVBoxOS/Box 的 M3u8.purify 文本净化算法（少数派切片剔除 +
 * 配置规则剔除 + 广告标记剔除），在本仓 EXO 数据层加载播放列表时应用。
 * 与 TVBox 的差异：不经本地服务器中转，相对 URI 保持原样（播放器仍按原列表地址解析）；
 * 未移植 TVBoxOS 分支实验性的帧率/小数精度启发式（误杀风险高，Box 的经典版也没有）。
 * 广告规则取自当前加载的点播/直播配置（RuleConfig 的 rules 段），与嗅探规则同源。
 * 全部方法无状态、可在任意线程调用；无可剔除内容或任一安全检查不过时返回 null（用原文）。
 */
public final class M3u8AdFilter {

    private static final String TAG_DISCONTINUITY = "#EXT-X-DISCONTINUITY";
    private static final String TAG_MEDIA_DURATION = "#EXTINF";
    private static final String TAG_ENDLIST = "#EXT-X-ENDLIST";
    private static final String TAG_KEY = "#EXT-X-KEY";
    private static final String TAG_MAP = "#EXT-X-MAP";
    private static final String TAG_CUE_OUT = "#EXT-X-CUE-OUT";
    private static final String TAG_CUE_IN = "#EXT-X-CUE-IN";
    private static final String TAG_DATERANGE = "#EXT-X-DATERANGE";

    private static final Pattern REGEX_X_DISCONTINUITY = Pattern.compile("#EXT-X-DISCONTINUITY[\\s\\S]*?(?=#EXT-X-DISCONTINUITY|$)");
    private static final Pattern REGEX_MEDIA_DURATION = Pattern.compile(TAG_MEDIA_DURATION + ":([\\d\\.]+)\\b");
    private static final Pattern REGEX_AD_SEGMENT_URI = Pattern.compile("(?i)(^|[/?&=_.-])(ads?|adv|advert(ise(ment)?)?|commercial|preroll|pre-roll|midroll|mid-roll|postroll|post-roll|sponsor|scte|vast|vmap|interstitial|bumper)([/?&=_.-]|$)");

    private static final String[] AD_DOMAIN_KEYWORDS = {
            "adservice", "adserver", "adsystem", "doubleclick", "googlesyndication",
            "advertising", "2mdn.net", "moatads", "scorecardresearch", "quantserve"
    };

    private static final int MAX_PLAYLIST_CHARS = 16 * 1024 * 1024;
    private static final int timesNoAd = 15; // 出现超过多少次的域名不认为是广告

    private static final Map<String, Pattern> PATTERN_CACHE = new ConcurrentHashMap<>();

    private M3u8AdFilter() {
    }

    /** 配置里的某条 regex 是否是播放列表去广告规则（供外部判断，与 TVBox 的 isAd 一致）。 */
    public static boolean isAd(String regex) {
        return regex.contains(TAG_DISCONTINUITY) || regex.contains(TAG_MEDIA_DURATION) || regex.contains(TAG_ENDLIST) || regex.contains(TAG_KEY) || regex.contains(TAG_CUE_OUT) || regex.contains(TAG_CUE_IN) || regex.contains(TAG_DATERANGE) || isDouble(regex);
    }

    /**
     * 净化一个媒体播放列表。
     *
     * @param baseUrl 播放列表自身的完整 URL（相对 URI 按它解析、规则按它的域名匹配）
     * @param content 播放列表原文
     * @return 净化后的文本；没有剔除任何内容或安全检查未过时返回 null
     */
    public static String purify(String baseUrl, String content) {
        if (content == null || content.isEmpty() || content.length() > MAX_PLAYLIST_CHARS) return null;
        if (content.startsWith("\ufeff")) content = content.substring(1);
        if (!content.startsWith("#EXTM3U")) return null;
        if (content.contains("#EXT-X-STREAM-INF")) return null; // 主列表不处理，媒体列表被单独请求时再净化
        if (!content.contains(TAG_MEDIA_DURATION)) return null;

        int[] removed = {0};
        int totalSegments = 0;
        String split = content.contains("\r\n") ? "\r\n" : "\n";
        for (String line : content.split(split)) if (line.length() > 0 && line.charAt(0) != '#') totalSegments++;
        if (totalSegments == 0) return null;

        String result = removeMinorityUrl(baseUrl, content, removed);
        result = get(baseUrl, result != null ? result : content, removed);
        if (Setting.isAdblockEnhance()) result = removeByFps(result != null ? result : content, removed);
        result = keepVodEndList(content, result);

        // 安全检查：删太多多半是误判，整体回退原文
        if (removed[0] > totalSegments * 0.5) return null;
        if (removed[0] > 0 && !isPlayableMediaPlaylist(result)) return null;
        return removed[0] > 0 ? result : null;
    }


    // ---- 增强：帧率指纹（参考 zyfun 的 SSAI 判定）----
    // 正片切片时长通常对齐主帧率的整帧，拼接广告块的时长对不齐；
    // 以 DISCONTINUITY 分块，块内任一切片不对齐即整块剔除。误杀由 purify 的 50% 回滚兜底。

    private static final double[] COMMON_FPS = {23.976, 24, 25, 29.97, 30, 50, 60};

    private static String removeByFps(String content, int[] removed) {
        if (!content.contains(TAG_DISCONTINUITY)) return content;
        String split = content.contains("\r\n") ? "\r\n" : "\n";
        String[] lines = content.split(split);

        int[] fpsCounts = new int[COMMON_FPS.length];
        for (String line : lines) {
            double dur = extinfDuration(line);
            if (dur <= 0) continue;
            for (int i = 0; i < COMMON_FPS.length; i++) {
                double frames = dur * COMMON_FPS[i];
                if (Math.abs(frames - Math.round(frames)) < 0.05) fpsCounts[i]++;
            }
        }
        int best = 0;
        for (int i = 1; i < fpsCounts.length; i++) if (fpsCounts[i] > fpsCounts[best]) best = i;
        if (fpsCounts[best] == 0) return content;
        double mainFps = COMMON_FPS[best];

        StringBuilder out = new StringBuilder(content.length());
        List<String> block = new ArrayList<>();
        boolean[] adBlock = {false};
        int[] blockSegments = {0};
        Runnable flush = () -> {
            if (block.isEmpty()) return;
            if (adBlock[0]) removed[0] += blockSegments[0];
            else for (String line : block) out.append(line).append(split);
            block.clear();
            adBlock[0] = false;
            blockSegments[0] = 0;
        };
        for (String line : lines) {
            String t = line.trim();
            if (t.startsWith("#EXTM3U") || t.startsWith("#EXT-X-VERSION") || t.startsWith("#EXT-X-TARGETDURATION")
                    || t.startsWith("#EXT-X-MEDIA-SEQUENCE") || t.startsWith("#EXT-X-PLAYLIST-TYPE") || t.startsWith(TAG_ENDLIST)) {
                out.append(line).append(split);
                continue;
            }
            if (t.startsWith(TAG_DISCONTINUITY)) {
                flush.run();
                block.add(line);
                continue;
            }
            block.add(line);
            if (!t.isEmpty() && t.charAt(0) != '#') blockSegments[0]++;
            double dur = extinfDuration(line);
            if (dur > 0) {
                double frames = dur * mainFps;
                if (Math.abs(frames - Math.round(frames)) > 0.1) adBlock[0] = true;
            }
        }
        flush.run();
        return out.toString();
    }

    private static double extinfDuration(String line) {
        if (!line.startsWith(TAG_MEDIA_DURATION + ":")) return -1;
        try {
            return Double.parseDouble(line.substring(TAG_MEDIA_DURATION.length() + 1).split(",")[0].trim());
        } catch (NumberFormatException e) {
            return -1;
        }
    }

    // ---- 少数派 URL 剔除：正片切片的 URL 前缀必然占绝大多数，少数派即插入广告 ----

    private static String removeMinorityUrl(String baseUrl, String content, int[] removed) {
        String linesplit = content.contains("\r\n") ? "\r\n" : "\n";
        String[] lines = content.split(linesplit);

        int totalSegments = 0;
        for (String line : lines) if (line.length() > 0 && line.charAt(0) != '#') totalSegments++;

        // 第一遍：按归一化后的媒体路径前缀计数
        HashMap<String, Integer> preUrlMap = new HashMap<>();
        for (String line : lines) {
            if (line.length() == 0 || line.charAt(0) == '#') continue;
            String absoluteUrl = toAbsoluteUrl(baseUrl, line);
            int ilast = absoluteUrl.lastIndexOf('.');
            if (ilast <= 4) continue;
            String preUrl = absoluteUrl.substring(0, ilast - 4);
            preUrlMap.merge(preUrl, 1, Integer::sum);
        }
        if (preUrlMap.size() <= 1) return null;

        boolean domainFiltering = false;
        if (maxPercent(preUrlMap) < 0.8) {
            // 前缀不够集中时退化为按域名计数
            preUrlMap.clear();
            for (String line : lines) {
                if (line.length() == 0 || line.charAt(0) == '#') continue;
                String absoluteUrl = toAbsoluteUrl(baseUrl, line);
                if (!absoluteUrl.startsWith("http://") && !absoluteUrl.startsWith("https://")) return null;
                int ifirst = absoluteUrl.indexOf('/', 9);
                if (ifirst <= 0) continue;
                preUrlMap.merge(absoluteUrl.substring(0, ifirst), 1, Integer::sum);
            }
            if (preUrlMap.size() <= 1) return null;
            if (maxPercent(preUrlMap) < 0.8) return null;
            boolean allDomainsExceedThreshold = true;
            for (Integer count : preUrlMap.values()) {
                if (count <= timesNoAd) {
                    allDomainsExceedThreshold = false;
                    break;
                }
            }
            if (allDomainsExceedThreshold) return null;
            domainFiltering = true;
        }

        int maxTimes = 0;
        String maxTimesPreUrl = "";
        for (Map.Entry<String, Integer> entry : preUrlMap.entrySet()) {
            if (entry.getValue() > maxTimes) {
                maxTimesPreUrl = entry.getKey();
                maxTimes = entry.getValue();
            }
        }
        if (maxTimes == 0) return null;

        StringBuilder filtered = new StringBuilder();
        List<String> pendingSegmentTags = new ArrayList<>();
        int count = 0;
        for (String raw : lines) {
            String item = raw.trim();
            if (item.length() == 0) {
                if (pendingSegmentTags.isEmpty()) appendLine(filtered, raw, linesplit);
                else pendingSegmentTags.add(raw);
                continue;
            }
            if (item.charAt(0) == '#') {
                if (isSegmentTag(item)) pendingSegmentTags.add(raw);
                else {
                    flush(filtered, pendingSegmentTags, linesplit);
                    appendLine(filtered, raw, linesplit);
                }
                continue;
            }
            String absoluteUrl = toAbsoluteUrl(baseUrl, raw);
            if (shouldKeepMediaUrl(absoluteUrl, domainFiltering, maxTimesPreUrl, preUrlMap)) {
                flush(filtered, pendingSegmentTags, linesplit);
                appendLine(filtered, raw, linesplit); // 保持原始行：相对 URI 不改写
            } else {
                pendingSegmentTags.clear();
                count++;
            }
        }
        flush(filtered, pendingSegmentTags, linesplit);

        // 这一段删太多多半是误判，放弃本方法（后续规则法仍可继续）
        if (totalSegments > 0 && count > totalSegments * 0.3) return null;
        removed[0] += count;
        return count > 0 ? normalizeMediaPlaylist(filtered.toString()) : null;
    }

    private static double maxPercent(HashMap<String, Integer> preUrlMap) {
        int maxTimes = 0, totalTimes = 0;
        for (Integer value : preUrlMap.values()) {
            if (value > maxTimes) maxTimes = value;
            totalTimes += value;
        }
        return totalTimes == 0 ? 0 : maxTimes * 1.0 / totalTimes;
    }

    private static boolean shouldKeepMediaUrl(String absoluteUrl, boolean domainFiltering, String maxTimesPreUrl, HashMap<String, Integer> preUrlMap) {
        if (!domainFiltering) return absoluteUrl.startsWith(maxTimesPreUrl);
        int ifirst = absoluteUrl.indexOf('/', 9);
        String domain = ifirst > 0 ? absoluteUrl.substring(0, ifirst) : absoluteUrl;
        Integer cnt = preUrlMap.get(domain);
        return domain.equals(maxTimesPreUrl) || (cnt != null && cnt > timesNoAd);
    }

    // ---- 配置规则 + 广告标记 + 不连续块剔除 ----

    private static String get(String baseUrl, String content, int[] removed) {
        String line = content.replace("\r\n", "\n");
        List<String> ads = getRegex(baseUrl);
        if (!ads.isEmpty()) line = clean(line, ads, removed);
        line = cleanCommonAdMarkers(line, removed);
        return cleanDiscontinuityGroups(line, removed);
    }

    /** 取当前配置里域名与该列表匹配的全部规则 regex（与 Sniffer 取规则同一套域名匹配）。 */
    private static List<String> getRegex(String baseUrl) {
        List<String> result = new ArrayList<>();
        String hosts = hostsOf(baseUrl);
        if (hosts.isEmpty()) return result;
        for (Rule rule : RuleConfig.get().getRules()) {
            boolean match = false;
            for (String host : rule.getHosts()) if (Util.containOrMatch(hosts, host)) {
                match = true;
                break;
            }
            if (match) result.addAll(rule.getRegex());
        }
        return result;
    }

    private static String hostsOf(String url) {
        try {
            URI uri = URI.create(url);
            String host = uri.getHost();
            if (host == null) return "";
            StringBuilder sb = new StringBuilder(host);
            String query = uri.getQuery();
            if (query != null) {
                for (String part : query.split("&")) {
                    if (part.startsWith("url=")) {
                        String inner = URI.create(java.net.URLDecoder.decode(part.substring(4), "UTF-8")).getHost();
                        if (inner != null) sb.append(',').append(inner);
                    }
                }
            }
            return sb.toString();
        } catch (Exception e) {
            return "";
        }
    }

    private static String clean(String line, List<String> ads, int[] removed) {
        boolean scan = false;
        for (String ad : ads) {
            if (ad.contains(TAG_DISCONTINUITY) || ad.contains(TAG_MEDIA_DURATION)) line = scanAd(line, ad, removed);
            else if (isDouble(ad)) scan = true;
        }
        return scan ? scan(line, ads, removed) : line;
    }

    private static String scanAd(String line, String tagAd, int[] removed) {
        Pattern pattern = compile(tagAd);
        if (pattern == null) return line;
        Matcher m1 = pattern.matcher(line);
        List<String> needRemoveAd = new ArrayList<>();
        while (m1.find()) {
            String group = m1.group();
            Matcher m2 = REGEX_MEDIA_DURATION.matcher(group);
            int tCount = 0;
            while (m2.find()) tCount++;
            needRemoveAd.add(group.replace(TAG_ENDLIST, ""));
            removed[0] += tCount;
        }
        for (String rem : needRemoveAd) line = line.replace(rem, "");
        return line;
    }

    private static String scan(String line, List<String> ads, int[] removed) {
        Matcher m1 = REGEX_X_DISCONTINUITY.matcher(line);
        List<String> needRemoveAd = new ArrayList<>();
        while (m1.find()) {
            String group = m1.group();
            Matcher m2 = REGEX_MEDIA_DURATION.matcher(group);
            BigDecimal ft = BigDecimal.ZERO, lt = BigDecimal.ZERO, t = BigDecimal.ZERO;
            int tCount = 0;
            while (m2.find()) {
                if (ft.equals(BigDecimal.ZERO)) ft = new BigDecimal(m2.group(1));
                lt = new BigDecimal(m2.group(1));
                t = t.add(lt);
                tCount++;
            }
            String ftStr = ft.toString(), ltStr = lt.toString(), tStr = t.toString();
            for (String ad : ads) {
                if (ad.startsWith("-")) {
                    if (ltStr.startsWith(ad.substring(1))) {
                        needRemoveAd.add(group.replace(TAG_ENDLIST, ""));
                        removed[0] += tCount;
                        break;
                    }
                } else if (isDouble(ad) && (ftStr.startsWith(ad) || tStr.startsWith(ad))) {
                    needRemoveAd.add(group.replace(TAG_ENDLIST, ""));
                    removed[0] += tCount;
                    break;
                }
            }
        }
        for (String rem : needRemoveAd) line = line.replace(rem, "");
        return line;
    }

    private static String cleanCommonAdMarkers(String line, int[] removed) {
        StringBuilder sb = new StringBuilder();
        List<String> pending = new ArrayList<>();
        boolean inAdBreak = false;
        boolean changed = false;
        for (String raw : line.split("\n", -1)) {
            String item = raw.trim();
            if (item.length() == 0) {
                if (pending.isEmpty()) sb.append(raw).append("\n");
                else pending.add(raw);
                continue;
            }
            if (item.startsWith("#")) {
                if (item.startsWith(TAG_CUE_IN)) {
                    if (inAdBreak || hasAdSignal(pending)) {
                        inAdBreak = false;
                        pending.clear();
                        changed = true;
                        continue;
                    }
                }
                if (isAdBreakStart(item)) {
                    flush(sb, pending);
                    inAdBreak = true;
                    pending.add(raw);
                    changed = true;
                    continue;
                }
                if (inAdBreak) {
                    pending.add(raw);
                    changed = true;
                    continue;
                }
                if (isStandaloneAdTag(item)) {
                    flush(sb, pending);
                    removed[0] += 1;
                    changed = true;
                    continue;
                }
                if (isSegmentTag(item) || isAdSignalTag(item)) pending.add(raw);
                else {
                    flush(sb, pending);
                    sb.append(raw).append("\n");
                }
                continue;
            }
            if (inAdBreak || hasAdSignal(pending) || isAdSegmentUri(item) || hasAdDomain(item)) {
                pending.clear();
                removed[0] += 1;
                changed = true;
                continue;
            }
            flush(sb, pending);
            sb.append(raw).append("\n");
        }
        if (!inAdBreak) flush(sb, pending);
        return changed ? sb.toString() : line;
    }

    private static String cleanDiscontinuityGroups(String content, int[] removed) {
        List<Group> groups = buildDiscontinuityGroups(content.split("\n"));
        if (groups.size() < 3) return content;
        Group main = null;
        for (Group group : groups) {
            if (group.segmentCount == 0) continue;
            if (main == null || group.score() > main.score()) main = group;
        }
        if (main == null || main.segmentCount < 3) return content;
        StringBuilder sb = new StringBuilder();
        boolean changed = false;
        for (Group group : groups) {
            if (shouldDropGroup(group, main)) {
                removed[0] += group.segmentCount;
                changed = true;
                continue;
            }
            group.appendTo(sb);
        }
        return changed ? sb.toString() : content;
    }

    private static boolean shouldDropGroup(Group group, Group main) {
        if (group == main || group.segmentCount == 0) return false;
        boolean shortGroup = group.segmentCount <= 2 ||
                (main.totalDuration > 0 && group.totalDuration > 0 && group.totalDuration < main.totalDuration * 0.18);
        boolean differentHost = main.host.length() > 0 && group.host.length() > 0 && !main.host.equals(group.host);
        boolean differentPath = main.pathPrefix.length() > 0 && group.pathPrefix.length() > 0 && !main.pathPrefix.equals(group.pathPrefix);
        boolean hasAdFeature = group.adLikeCount > 0 || hasAdDomain(group.host) || isAdSegmentUri(group.pathPrefix);
        boolean adLike = hasAdFeature || differentHost || (group.segmentCount <= 2 && differentPath);
        return shortGroup && adLike;
    }

    private static List<Group> buildDiscontinuityGroups(String[] lines) {
        List<Group> groups = new ArrayList<>();
        Group group = new Group();
        for (String raw : lines) {
            String line = raw.trim();
            if (line.startsWith(TAG_DISCONTINUITY) && !line.startsWith("#EXT-X-DISCONTINUITY-SEQUENCE") && group.hasMedia()) {
                groups.add(group);
                group = new Group();
            }
            group.add(raw);
        }
        if (group.hasMedia() || !group.lines.isEmpty()) groups.add(group);
        return groups;
    }

    private static final class Group {
        private final List<String> lines = new ArrayList<>();
        private int segmentCount = 0;
        private int adLikeCount = 0;
        private double totalDuration = 0;
        private String host = "";
        private String pathPrefix = "";

        private void add(String raw) {
            lines.add(raw);
            String line = raw.trim();
            if (line.startsWith(TAG_MEDIA_DURATION)) {
                int start = line.indexOf(':');
                int end = line.indexOf(',', start + 1);
                if (end < 0) end = line.length();
                try {
                    totalDuration += Double.parseDouble(line.substring(start + 1, end));
                } catch (Exception ignored) {
                }
            }
            if (line.length() == 0 || line.startsWith("#")) {
                if (isAdSignalTag(line) || isStandaloneAdTag(line)) adLikeCount += 1;
                return;
            }
            segmentCount += 1;
            if (isAdSegmentUri(line) || hasAdDomain(line)) adLikeCount += 1;
            if (host.length() == 0) host = hostOf(line);
            if (pathPrefix.length() == 0) pathPrefix = pathPrefixOf(line);
        }

        private boolean hasMedia() {
            return segmentCount > 0;
        }

        private void appendTo(StringBuilder sb) {
            for (String line : lines) sb.append(line).append("\n");
        }

        private double score() {
            return totalDuration > 0 ? totalDuration : segmentCount;
        }
    }

    // ---- 工具 ----

    private static void flush(StringBuilder sb, List<String> pending) {
        for (String line : pending) sb.append(line).append("\n");
        pending.clear();
    }

    private static void flush(StringBuilder sb, List<String> pending, String linesplit) {
        for (String line : pending) appendLine(sb, line, linesplit);
        pending.clear();
    }

    private static void appendLine(StringBuilder sb, String line, String linesplit) {
        sb.append(line).append(linesplit);
    }

    private static boolean hasAdSignal(List<String> pending) {
        for (String line : pending) {
            String item = line.trim();
            if (isAdBreakStart(item) || isAdSignalTag(item)) return true;
        }
        return false;
    }

    private static boolean isAdBreakStart(String line) {
        return line.startsWith(TAG_CUE_OUT);
    }

    private static boolean isAdSignalTag(String line) {
        if (line.startsWith("#EXT-X-DISCONTINUITY-SEQUENCE")) return false;
        return line.startsWith("#EXT-OATCLS-SCTE35") || line.startsWith("#EXT-X-SCTE35") ||
                line.startsWith("#EXT-X-SPLICEPOINT-SCTE35") || line.startsWith("#EXT-X-CUE") ||
                line.startsWith("#EXT-X-ASSET") || line.startsWith("#EXT-X-VMAP-AD-BREAK") ||
                line.startsWith("#EXT-X-AD");
    }

    private static boolean isSegmentTag(String line) {
        if (line.startsWith("#EXT-X-DISCONTINUITY-SEQUENCE")) return false;
        return line.startsWith(TAG_MEDIA_DURATION) || line.startsWith("#EXT-X-BYTERANGE") ||
                line.startsWith("#EXT-X-PROGRAM-DATE-TIME") || line.startsWith(TAG_DISCONTINUITY) ||
                line.startsWith("#EXT-X-PART") || line.startsWith("#EXT-X-PRELOAD-HINT");
    }

    private static boolean isStandaloneAdTag(String line) {
        if (!line.startsWith(TAG_DATERANGE)) return false;
        return isAdLikeText(line) || line.contains("X-ASSET-URI") || line.contains("X-ASSET-LIST");
    }

    private static boolean isAdLikeText(String line) {
        String lower = line.toLowerCase();
        return lower.contains("scte") || lower.contains("cue") || lower.contains("interstitial") ||
                lower.contains("vmap") || lower.contains("vast") || lower.contains("advert") ||
                lower.contains("commercial") || lower.contains("ad-") || lower.contains("ad_") ||
                lower.contains("ad.") || lower.contains("preroll") || lower.contains("midroll") ||
                lower.contains("postroll") || lower.contains("bumper");
    }

    private static boolean isAdSegmentUri(String line) {
        return REGEX_AD_SEGMENT_URI.matcher(line).find();
    }

    private static boolean hasAdDomain(String url) {
        String lower = url.toLowerCase();
        for (String keyword : AD_DOMAIN_KEYWORDS) if (lower.contains(keyword)) return true;
        return false;
    }

    private static String hostOf(String url) {
        if (!url.startsWith("http://") && !url.startsWith("https://")) return "";
        int start = url.indexOf("://") + 3;
        int end = url.indexOf('/', start);
        return end > start ? url.substring(start, end) : url.substring(start);
    }

    private static String pathPrefixOf(String url) {
        String clean = url;
        int query = clean.indexOf('?');
        if (query >= 0) clean = clean.substring(0, query);
        int slash = clean.lastIndexOf('/');
        return slash > 0 ? clean.substring(0, slash + 1) : "";
    }

    private static String toAbsoluteUrl(String base, String url) {
        if (url == null) return "";
        String line = url.trim();
        if (line.length() == 0 || line.startsWith("http://") || line.startsWith("https://")) return line;
        try {
            return UriUtil.resolve(base, line);
        } catch (Exception e) {
            return line;
        }
    }

    private static String normalizeMediaPlaylist(String content) {
        StringBuilder sb = new StringBuilder();
        boolean seenMedia = false;
        boolean hasPendingDiscontinuity = false;
        String pendingDiscontinuity = "";
        for (String raw : content.replace("\r\n", "\n").split("\n", -1)) {
            String item = raw.trim();
            if (isDiscontinuityTag(item)) {
                if (seenMedia && !hasPendingDiscontinuity) {
                    pendingDiscontinuity = raw;
                    hasPendingDiscontinuity = true;
                }
                continue;
            }
            if (hasPendingDiscontinuity) {
                if (item.length() == 0) continue;
                if (!item.startsWith(TAG_ENDLIST)) sb.append(pendingDiscontinuity).append("\n");
                hasPendingDiscontinuity = false;
            }
            if (item.length() == 0 && sb.length() == 0) continue;
            sb.append(raw).append("\n");
            if (isMediaUriLine(item)) seenMedia = true;
        }
        return sb.toString();
    }

    private static boolean isPlayableMediaPlaylist(String content) {
        if (content == null || !content.startsWith("#EXTM3U")) return false;
        int mediaCount = 0;
        boolean pendingExtInf = false;
        for (String raw : content.replace("\r\n", "\n").split("\n")) {
            String line = raw.trim();
            if (line.length() == 0) continue;
            if (line.startsWith(TAG_MEDIA_DURATION)) {
                if (pendingExtInf) return false;
                pendingExtInf = true;
            } else if (isMediaUriLine(line)) {
                mediaCount += 1;
                pendingExtInf = false;
            } else if (line.startsWith(TAG_ENDLIST) && pendingExtInf) {
                return false;
            }
        }
        return mediaCount > 0 && !pendingExtInf;
    }

    private static String keepVodEndList(String original, String result) {
        if (result == null) return null;
        if (!hasEndList(original) || hasEndList(result)) return result;
        return result + (result.endsWith("\n") ? "" : "\n") + TAG_ENDLIST + "\n";
    }

    private static boolean hasEndList(String content) {
        if (content == null) return false;
        for (String raw : content.replace("\r\n", "\n").split("\n")) {
            if (raw.trim().startsWith(TAG_ENDLIST)) return true;
        }
        return false;
    }

    private static boolean isMediaUriLine(String line) {
        return line.length() > 0 && !line.startsWith("#");
    }

    private static boolean isDiscontinuityTag(String line) {
        return line.startsWith(TAG_DISCONTINUITY) && !line.startsWith("#EXT-X-DISCONTINUITY-SEQUENCE");
    }

    private static boolean isDouble(String ad) {
        try {
            return Double.parseDouble(ad) != 0;
        } catch (Exception e) {
            return false;
        }
    }

    private static Pattern compile(String regex) {
        try {
            return PATTERN_CACHE.computeIfAbsent(regex, Pattern::compile);
        } catch (PatternSyntaxException e) {
            return null;
        }
    }
}

package com.fongmi.android.tv.playback.vod;

import com.fongmi.android.tv.api.config.VodConfig;
import com.fongmi.android.tv.bean.Flag;
import com.fongmi.android.tv.bean.Result;
import com.fongmi.android.tv.bean.Site;
import com.fongmi.android.tv.bean.Vod;
import com.fongmi.android.tv.setting.Setting;

import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;

class VodFallbackPolicy {

    private final VodPlaybackController controller;
    private final VodPlaybackState state;
    private final VodPlaybackHost host;
    private final VodDataSource dataSource;
    // 已试线路（按站源+片 id 记）：手动选了最后一条失败时回绕试前面未试的，不直接跳换源
    private final Set<String> triedLines = new HashSet<>();
    private String triedLinesKey = "";

    VodFallbackPolicy(VodPlaybackController controller, VodPlaybackState state, VodPlaybackHost host, VodDataSource dataSource) {
        this.controller = controller;
        this.state = state;
        this.host = host;
        this.dataSource = dataSource;
    }

    private long readySinceMs;

    void onPlaybackReady() {
        if (readySinceMs == 0) readySinceMs = System.currentTimeMillis();
    }

    // 手动选线/成功持续播放后清已试记录：同片再失败重新试全部线路，
    // 不跳过已试线直接换源。短暂 READY 后报错不清（防线路间无限轮换）
    void clearTriedLines() {
        triedLines.clear();
        triedLinesKey = "";
        readySinceMs = 0;
    }

    void playbackError() {
        if (readySinceMs > 0 && System.currentTimeMillis() - readySinceMs >= 15_000) clearTriedLines();
        readySinceMs = 0;
        if (Setting.isAutoSwitchSource()) fallbackToNextLineOrSource();
    }

    void emptyFlag() {
        if (Setting.isAutoSwitchSource()) fallbackToNextLineOrSource();
    }

    void emptyDetail() {
        if (Setting.isAutoSwitchSource()) fallbackToNextSource(false);
    }

    void manualSwitchSource() {
        fallbackToNextSource(true);
    }

    void search(String keyword, boolean autoFallback) {
        state.setSearchKeyword(keyword);
        state.setAutoFallback(autoFallback);
        state.setSelectFirstSource(autoFallback);
        host.onSearchStarted(keyword);
        dataSource.searchContent(getSearchableSites(), keyword, true);
    }

    void onSearchResult(Result result) {
        List<Vod> items = new ArrayList<>(result.getList());
        items.removeIf(this::mismatch);
        state.setSources(items);
        if (state.isSelectFirstSource() && state.hasSources()) nextSource();
        else host.renderSources(state.getSources());
        if (items.isEmpty()) return;
        host.onSearchResult();
    }

    private void fallbackToNextLineOrSource() {
        if (!host.isSiteChangeable()) return;
        if (fallbackToNextLine()) return;
        fallbackToNextSource(false);
    }

    private boolean fallbackToNextLine() {
        List<Flag> flags = state.getFlags();
        if (flags.size() <= 1) return false;
        String key = host.getVodKey() + "|" + host.getVodId();
        if (!key.equals(triedLinesKey)) {
            triedLinesKey = key;
            triedLines.clear();
        }
        int current = state.getFlagPosition();
        if (current >= 0 && current < flags.size()) triedLines.add(flags.get(current).getFlag());
        // 先往后、再回绕到前面未试的线路，全部试过才换源
        for (int step = 1; step < flags.size(); step++) {
            Flag flag = flags.get((current + step) % flags.size());
            if (triedLines.contains(flag.getFlag())) continue;
            triedLines.add(flag.getFlag());
            host.showSwitchLine(flag);
            controller.selectFlagFromFallback(flag);
            return true;
        }
        return false;
    }

    private void fallbackToNextSource(boolean force) {
        if (!state.hasSources()) search(host.getVodName(), true);
        else if (state.isAutoFallback() || force) nextSource();
    }

    private void nextSource() {
        if (!state.hasSources()) return;
        Vod item = state.removeFirstSource();
        host.renderSources(state.getSources());
        host.showSwitchSource(item);
        // 失败记录带站源：不同站同为数字 id 不再互相误判已失败
        state.addFailedId(failedKey(host.getVodKey(), host.getVodId()));
        state.setSelectFirstSource(false);
        controller.fallbackSource(item);
    }

    private List<Site> getSearchableSites() {
        List<Site> sites = new ArrayList<>();
        for (Site site : VodConfig.get().getSites()) if (isPass(site)) sites.add(site);
        return sites;
    }

    private boolean isPass(Site item) {
        if (state.isAutoFallback() && !item.isChangeable()) return false;
        return item.isSearchable();
    }

    private boolean mismatch(Vod item) {
        if (host.getVodKey().equals(item.getSiteKey()) && host.getVodId().equals(item.getId())) return true;
        if (state.hasFailedId(failedKey(item.getSiteKey(), item.getId()))) return true;
        if (state.isAutoFallback()) return !nameMatches(item.getName(), state.getSearchKeyword());
        return !item.getName().contains(state.getSearchKeyword());
    }

    private String failedKey(String siteKey, String id) {
        return (siteKey == null ? "" : siteKey) + "|" + (id == null ? "" : id);
    }

    // 自动换源片名匹配：归一化（去空格/标点/大小写）后相等，或一方为另一方加
    // 年份/季数/版本后缀（命名带年份、后缀的源不再匹配不上）
    private boolean nameMatches(String name, String keyword) {
        String a = normalizeName(name);
        String b = normalizeName(keyword);
        if (a.isEmpty() || b.isEmpty()) return false;
        if (a.equals(b)) return true;
        String longer = a.length() > b.length() ? a : b;
        String shorter = a.length() > b.length() ? b : a;
        if (!longer.startsWith(shorter)) return false;
        String suffix = longer.substring(shorter.length());
        return suffix.matches("(19|20)\\d{2}.*")
                || suffix.matches("第[0-9一二三四五六七八九十]+[季部].*")
                || suffix.matches("season\\d+.*")
                || suffix.matches("s\\d{1,2}(e\\d{1,3})?.*")
                || suffix.matches("(国语|粤语|中字|字幕|配音|原版|修复|完整|未删减|高清|蓝光|4k|hd|bd).*");
    }

    private String normalizeName(String name) {
        if (name == null) return "";
        return name.toLowerCase(Locale.ROOT).replaceAll("[\\s\\p{Punct}《》【】「」『』·・—–_]+", "");
    }
}

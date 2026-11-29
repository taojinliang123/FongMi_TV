package com.fongmi.android.tv.bean;

import java.util.List;

public final class SubtitleSearchPage {

    private final List<SubtitleSearchItem> items;
    private final int resultCount;
    private final boolean hasMore;

    private SubtitleSearchPage(List<SubtitleSearchItem> items, int resultCount, boolean hasMore) {
        this.items = items;
        this.resultCount = resultCount;
        this.hasMore = hasMore;
    }

    public static SubtitleSearchPage from(List<SubtitleSearchItem> items, int resultCount) {
        return new SubtitleSearchPage(items, resultCount, false);
    }

    public static SubtitleSearchPage from(List<SubtitleSearchItem> items, int resultCount, boolean hasMore) {
        return new SubtitleSearchPage(items, resultCount, hasMore);
    }

    public List<SubtitleSearchItem> getItems() {
        return items;
    }

    public int getResultCount() {
        return resultCount;
    }

    public boolean hasMore() {
        return hasMore;
    }
}

package com.fongmi.android.tv.player.subtitle;

import java.util.Objects;

/**
 * 字幕偏移（应用本地值类型）。
 * 官方 Media3 没有字幕偏移 API，该值仅保存设置状态，不再作用于渲染管线。
 */
public final class SubtitleDelay {

    public static final SubtitleDelay EMPTY = new SubtitleDelay(0, 0);

    public final long primaryMs;
    public final long secondaryMs;

    public SubtitleDelay(long primaryMs, long secondaryMs) {
        this.primaryMs = primaryMs;
        this.secondaryMs = secondaryMs;
    }

    public boolean isEmpty() {
        return primaryMs == 0 && secondaryMs == 0;
    }

    @Override
    public boolean equals(Object o) {
        if (this == o) return true;
        if (!(o instanceof SubtitleDelay other)) return false;
        return primaryMs == other.primaryMs && secondaryMs == other.secondaryMs;
    }

    @Override
    public int hashCode() {
        return Objects.hash(primaryMs, secondaryMs);
    }

    @Override
    public String toString() {
        return "SubtitleDelay{primaryMs=" + primaryMs + ", secondaryMs=" + secondaryMs + '}';
    }
}

package com.fongmi.android.tv.setting;

import android.graphics.Typeface;

import androidx.annotation.Nullable;

import java.util.Objects;

/**
 * 弹幕渲染配置（应用本地配置类型）。
 * 字段与默认值与 DanmakuSetting 的持久化默认值对齐；
 * 渲染层由 DanmakuFlameMaster 承接（见 FlameDanmakuController 的映射）。
 */
public final class DanmakuOptions {

    public static final int STYLE_NONE = 0;
    public static final int STYLE_STROKE = 1;
    public static final int STYLE_SHADOW = 2;
    public static final int STYLE_PROJECTION = 3;

    public static final int COLOR_MODE_DEFAULT = 0;
    public static final int COLOR_MODE_COLORFUL = 1;
    public static final int COLOR_MODE_GRADIENT = 2;

    public static final DanmakuOptions DEFAULT = new Builder().build();

    public final float textScale;
    public final float transparency;
    public final boolean textBold;
    @Nullable
    public final Typeface typeface;
    public final int styleMode;
    public final float shadowTransparency;
    public final float strokeWidthMultiplier;
    public final float projectionOffsetXMultiplier;
    public final float projectionOffsetYMultiplier;
    public final float projectionTransparency;
    public final int colorMode;
    public final long durationMs;
    public final long fixedDurationMs;
    public final int maxOnScreen;
    public final float scrollAreaRatio;
    public final float scrollGapRatio;
    public final float lineSpacing;
    public final int maxScrollLines;
    public final int maxTopLines;
    public final int maxBottomLines;
    public final boolean showScroll;
    public final boolean showTop;
    public final boolean showBottom;
    public final boolean showReverse;
    public final boolean showPositioned;
    public final boolean showSubtitle;
    public final boolean showSpecial;
    public final long timeOffsetMs;

    private DanmakuOptions(Builder builder) {
        this.textScale = builder.textScale;
        this.transparency = builder.transparency;
        this.textBold = builder.textBold;
        this.typeface = builder.typeface;
        this.styleMode = builder.styleMode;
        this.shadowTransparency = builder.shadowTransparency;
        this.strokeWidthMultiplier = builder.strokeWidthMultiplier;
        this.projectionOffsetXMultiplier = builder.projectionOffsetXMultiplier;
        this.projectionOffsetYMultiplier = builder.projectionOffsetYMultiplier;
        this.projectionTransparency = builder.projectionTransparency;
        this.colorMode = builder.colorMode;
        this.durationMs = builder.durationMs;
        this.fixedDurationMs = builder.fixedDurationMs;
        this.maxOnScreen = builder.maxOnScreen;
        this.scrollAreaRatio = builder.scrollAreaRatio;
        this.scrollGapRatio = builder.scrollGapRatio;
        this.lineSpacing = builder.lineSpacing;
        this.maxScrollLines = builder.maxScrollLines;
        this.maxTopLines = builder.maxTopLines;
        this.maxBottomLines = builder.maxBottomLines;
        this.showScroll = builder.showScroll;
        this.showTop = builder.showTop;
        this.showBottom = builder.showBottom;
        this.showReverse = builder.showReverse;
        this.showPositioned = builder.showPositioned;
        this.showSubtitle = builder.showSubtitle;
        this.showSpecial = builder.showSpecial;
        this.timeOffsetMs = builder.timeOffsetMs;
    }

    public Builder buildUpon() {
        return new Builder(this);
    }

    @Override
    public boolean equals(Object o) {
        if (this == o) return true;
        if (!(o instanceof DanmakuOptions other)) return false;
        return Float.compare(textScale, other.textScale) == 0
                && Float.compare(transparency, other.transparency) == 0
                && textBold == other.textBold
                && Objects.equals(typeface, other.typeface)
                && styleMode == other.styleMode
                && Float.compare(shadowTransparency, other.shadowTransparency) == 0
                && Float.compare(strokeWidthMultiplier, other.strokeWidthMultiplier) == 0
                && Float.compare(projectionOffsetXMultiplier, other.projectionOffsetXMultiplier) == 0
                && Float.compare(projectionOffsetYMultiplier, other.projectionOffsetYMultiplier) == 0
                && Float.compare(projectionTransparency, other.projectionTransparency) == 0
                && colorMode == other.colorMode
                && durationMs == other.durationMs
                && fixedDurationMs == other.fixedDurationMs
                && maxOnScreen == other.maxOnScreen
                && Float.compare(scrollAreaRatio, other.scrollAreaRatio) == 0
                && Float.compare(scrollGapRatio, other.scrollGapRatio) == 0
                && Float.compare(lineSpacing, other.lineSpacing) == 0
                && maxScrollLines == other.maxScrollLines
                && maxTopLines == other.maxTopLines
                && maxBottomLines == other.maxBottomLines
                && showScroll == other.showScroll
                && showTop == other.showTop
                && showBottom == other.showBottom
                && showReverse == other.showReverse
                && showPositioned == other.showPositioned
                && showSubtitle == other.showSubtitle
                && showSpecial == other.showSpecial
                && timeOffsetMs == other.timeOffsetMs;
    }

    @Override
    public int hashCode() {
        return Objects.hash(textScale, transparency, textBold, typeface, styleMode, shadowTransparency,
                strokeWidthMultiplier, projectionOffsetXMultiplier, projectionOffsetYMultiplier, projectionTransparency,
                colorMode, durationMs, fixedDurationMs, maxOnScreen, scrollAreaRatio, scrollGapRatio, lineSpacing,
                maxScrollLines, maxTopLines, maxBottomLines, showScroll, showTop, showBottom, showReverse,
                showPositioned, showSubtitle, showSpecial, timeOffsetMs);
    }

    public static final class Builder {

        private float textScale = 1f;
        private float transparency = 0f;
        private boolean textBold = false;
        @Nullable
        private Typeface typeface = null;
        private int styleMode = STYLE_STROKE;
        private float shadowTransparency = 0.1f;
        private float strokeWidthMultiplier = 0.12f;
        private float projectionOffsetXMultiplier = 0.08f;
        private float projectionOffsetYMultiplier = 0.08f;
        private float projectionTransparency = 0.2f;
        private int colorMode = COLOR_MODE_DEFAULT;
        private long durationMs = 8000L;
        private long fixedDurationMs = 5000L;
        private int maxOnScreen = 150;
        private float scrollAreaRatio = 0.5f;
        private float scrollGapRatio = 0f;
        private float lineSpacing = 1.4f;
        private int maxScrollLines = 0;
        private int maxTopLines = 0;
        private int maxBottomLines = 0;
        private boolean showScroll = true;
        private boolean showTop = true;
        private boolean showBottom = true;
        private boolean showReverse = true;
        private boolean showPositioned = true;
        private boolean showSubtitle = true;
        private boolean showSpecial = true;
        private long timeOffsetMs = 0L;

        public Builder() {
        }

        private Builder(DanmakuOptions options) {
            this.textScale = options.textScale;
            this.transparency = options.transparency;
            this.textBold = options.textBold;
            this.typeface = options.typeface;
            this.styleMode = options.styleMode;
            this.shadowTransparency = options.shadowTransparency;
            this.strokeWidthMultiplier = options.strokeWidthMultiplier;
            this.projectionOffsetXMultiplier = options.projectionOffsetXMultiplier;
            this.projectionOffsetYMultiplier = options.projectionOffsetYMultiplier;
            this.projectionTransparency = options.projectionTransparency;
            this.colorMode = options.colorMode;
            this.durationMs = options.durationMs;
            this.fixedDurationMs = options.fixedDurationMs;
            this.maxOnScreen = options.maxOnScreen;
            this.scrollAreaRatio = options.scrollAreaRatio;
            this.scrollGapRatio = options.scrollGapRatio;
            this.lineSpacing = options.lineSpacing;
            this.maxScrollLines = options.maxScrollLines;
            this.maxTopLines = options.maxTopLines;
            this.maxBottomLines = options.maxBottomLines;
            this.showScroll = options.showScroll;
            this.showTop = options.showTop;
            this.showBottom = options.showBottom;
            this.showReverse = options.showReverse;
            this.showPositioned = options.showPositioned;
            this.showSubtitle = options.showSubtitle;
            this.showSpecial = options.showSpecial;
            this.timeOffsetMs = options.timeOffsetMs;
        }

        public Builder setTextScale(float textScale) {
            this.textScale = textScale;
            return this;
        }

        public Builder setTransparency(float transparency) {
            this.transparency = transparency;
            return this;
        }

        public Builder setTextBold(boolean textBold) {
            this.textBold = textBold;
            return this;
        }

        public Builder setTypeface(@Nullable Typeface typeface) {
            this.typeface = typeface;
            return this;
        }

        public Builder setStyleMode(int styleMode) {
            this.styleMode = styleMode;
            return this;
        }

        public Builder setShadowTransparency(float shadowTransparency) {
            this.shadowTransparency = shadowTransparency;
            return this;
        }

        public Builder setStrokeWidthMultiplier(float strokeWidthMultiplier) {
            this.strokeWidthMultiplier = strokeWidthMultiplier;
            return this;
        }

        public Builder setProjectionOffsetXMultiplier(float projectionOffsetXMultiplier) {
            this.projectionOffsetXMultiplier = projectionOffsetXMultiplier;
            return this;
        }

        public Builder setProjectionOffsetYMultiplier(float projectionOffsetYMultiplier) {
            this.projectionOffsetYMultiplier = projectionOffsetYMultiplier;
            return this;
        }

        public Builder setProjectionTransparency(float projectionTransparency) {
            this.projectionTransparency = projectionTransparency;
            return this;
        }

        public Builder setColorMode(int colorMode) {
            this.colorMode = colorMode;
            return this;
        }

        public Builder setDurationMs(long durationMs) {
            this.durationMs = durationMs;
            return this;
        }

        public Builder setFixedDurationMs(long fixedDurationMs) {
            this.fixedDurationMs = fixedDurationMs;
            return this;
        }

        public Builder setMaxOnScreen(int maxOnScreen) {
            this.maxOnScreen = maxOnScreen;
            return this;
        }

        public Builder setScrollAreaRatio(float scrollAreaRatio) {
            this.scrollAreaRatio = scrollAreaRatio;
            return this;
        }

        public Builder setScrollGapRatio(float scrollGapRatio) {
            this.scrollGapRatio = scrollGapRatio;
            return this;
        }

        public Builder setLineSpacing(float lineSpacing) {
            this.lineSpacing = lineSpacing;
            return this;
        }

        public Builder setMaxScrollLines(int maxScrollLines) {
            this.maxScrollLines = maxScrollLines;
            return this;
        }

        public Builder setMaxTopLines(int maxTopLines) {
            this.maxTopLines = maxTopLines;
            return this;
        }

        public Builder setMaxBottomLines(int maxBottomLines) {
            this.maxBottomLines = maxBottomLines;
            return this;
        }

        public Builder setShowScroll(boolean showScroll) {
            this.showScroll = showScroll;
            return this;
        }

        public Builder setShowTop(boolean showTop) {
            this.showTop = showTop;
            return this;
        }

        public Builder setShowBottom(boolean showBottom) {
            this.showBottom = showBottom;
            return this;
        }

        public Builder setShowReverse(boolean showReverse) {
            this.showReverse = showReverse;
            return this;
        }

        public Builder setShowPositioned(boolean showPositioned) {
            this.showPositioned = showPositioned;
            return this;
        }

        public Builder setShowSubtitle(boolean showSubtitle) {
            this.showSubtitle = showSubtitle;
            return this;
        }

        public Builder setShowSpecial(boolean showSpecial) {
            this.showSpecial = showSpecial;
            return this;
        }

        public Builder setTimeOffsetMs(long timeOffsetMs) {
            this.timeOffsetMs = timeOffsetMs;
            return this;
        }

        public DanmakuOptions build() {
            return new DanmakuOptions(this);
        }
    }
}

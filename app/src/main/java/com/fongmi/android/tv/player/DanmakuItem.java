package com.fongmi.android.tv.player;

import androidx.annotation.Nullable;

/**
 * 弹幕条目模型（应用本地模型，供弹幕渲染层消费）。
 * type 取值与 DanmakuFlameMaster 的 BaseDanmaku 对齐：1 滚动、4 底部、5 顶部、6 反向，
 * 与常见弹幕数据源（bilibili 风格）的类型编号一致。
 * size 为字号（<=0 表示默认 25），colors 为渐变色（ARGB），可空。
 */
public record DanmakuItem(String text, long time, int type, int color, float size, @Nullable int[] colors) {

    public static final int TYPE_SCROLL = 1;
    public static final int TYPE_BOTTOM = 4;
    public static final int TYPE_TOP = 5;
    public static final int TYPE_REVERSE = 6;
}

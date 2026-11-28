package com.fongmi.android.tv.setting;

import androidx.annotation.IntDef;

import java.lang.annotation.Retention;
import java.lang.annotation.RetentionPolicy;

/**
 * 杜比视界输出策略（应用本地常量）。
 * 数值与原持久化设置 output_dolby_vision_policy 对齐。
 * 官方 Media3 没有对应的输出策略 API，该设置仅保存、不再作用于解码管线。
 */
public final class DolbyVisionPolicy {

    public static final int AUTO = 0;
    public static final int ASSUME_SUPPORTED = 1;
    public static final int ASSUME_UNSUPPORTED = 2;

    @IntDef({AUTO, ASSUME_SUPPORTED, ASSUME_UNSUPPORTED})
    @Retention(RetentionPolicy.SOURCE)
    public @interface Mode {
    }

    private DolbyVisionPolicy() {
    }

    public static @Mode int clamp(int mode) {
        return mode >= AUTO && mode <= ASSUME_UNSUPPORTED ? mode : AUTO;
    }
}

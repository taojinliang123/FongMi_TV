package com.fongmi.android.tv.player.media;

import android.text.TextUtils;

/**
 * ClearKey 内联许可证识别（应用本地启发式判断）。
 * 启发式：key 内容是 JSON 对象且包含 "keys" 数组时，视为内联 ClearKey 许可证而非许可证 URL。
 */
public final class ClearKeyUtil {

    private ClearKeyUtil() {
    }

    public static boolean isInlineClearKey(String key) {
        if (TextUtils.isEmpty(key)) return false;
        String text = key.trim();
        return text.startsWith("{") && text.contains("\"keys\"");
    }
}

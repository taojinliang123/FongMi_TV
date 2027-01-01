package com.fongmi.android.tv.player.exo;

import androidx.annotation.Nullable;
import androidx.media3.common.C;
import androidx.media3.common.Format;

import java.util.Locale;

/**
 * HDR 格式多信号判定（效果补挂、变体选择、面板提示共用同一口径）：
 * 杜比视界（mime/codecs）、PQ/HLG transfer、codec string 里的
 * av01/vp09 传输特性字段（16=PQ、18=HLG）或 hlg 标记。
 * 静态元数据单独存在不判 HDR（BT.2020 SDR 也可能带），BT.2020 色域本身也不判；
 * HLG 但 transfer 未标注、codec string 也无标记的源认不出，属已知边界（不误转/不误选优先）。
 */
final class HdrFormats {

    private HdrFormats() {
    }

    static boolean isHdr(@Nullable Format format) {
        return isDolbyVision(format) || isHlg(format) || isPq(format);
    }

    static boolean isDolbyVision(@Nullable Format format) {
        if (format == null) return false;
        if ("video/dolby-vision".equals(format.sampleMimeType)) return true;
        if (format.codecs == null) return false;
        String codecs = format.codecs.toLowerCase(Locale.ROOT);
        return codecs.contains("dvhe.") || codecs.contains("dvh1.")
                || codecs.contains("dva1.") || codecs.contains("dav1.");
    }

    static boolean isHlg(@Nullable Format format) {
        if (format == null) return false;
        if (format.colorInfo != null && format.colorInfo.colorTransfer == C.COLOR_TRANSFER_HLG) return true;
        if (format.codecs == null) return false;
        String codecs = format.codecs.toLowerCase(Locale.ROOT);
        return codecs.contains("hlg") || hasTransferInCodecString(codecs, 18);
    }

    static boolean isPq(@Nullable Format format) {
        if (format == null) return false;
        if (format.colorInfo != null && format.colorInfo.colorTransfer == C.COLOR_TRANSFER_ST2084) return true;
        if (format.codecs == null) return false;
        return hasTransferInCodecString(format.codecs.toLowerCase(Locale.ROOT), 16);
    }

    // av01.P.LLT.DD.M.CCC.cp.tc.mc.F / vp09.PP.LL.DD.CC.cp.tc.mc.F：cp/tc/mc 为
    // 色域/传输/矩阵（ISO 23091-2），tc 16=PQ、18=HLG；字段数不足或非数字时不判。
    // 多 codec 串逐个看，任一带目标传输特性即算（前面的 SDR 字段不遮后面的 HDR 信号）
    private static boolean hasTransferInCodecString(String codecs, int target) {
        for (String codec : codecs.split(",")) {
            String[] parts = codec.trim().split("\\.");
            int transferIndex;
            if (parts.length >= 8 && parts[0].equals("av01")) transferIndex = 7;
            else if (parts.length >= 8 && parts[0].equals("vp09")) transferIndex = 6;
            else continue;
            try {
                if (Integer.parseInt(parts[transferIndex]) == target) return true;
            } catch (NumberFormatException ignored) {
                // 字段非数字不作证据
            }
        }
        return false;
    }
}

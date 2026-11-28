package com.fongmi.android.tv.player;

/**
 * 解码模式（应用本地枚举，持久化值与历史设置兼容）。
 * 枚举名与持久化字符串保持一致（decode_exo_audio_mode / decode_exo_video_mode / decode_mpv_video_mode），
 * 旧设置可直接解析。官方 Media3 没有 FFmpeg 扩展解码器，FFMPEG 在 Exo 引擎中按 SOFTWARE 处理。
 */
public enum DecodeMode {

    AUTO,
    HARDWARE,
    SOFTWARE,
    FFMPEG;

    public static DecodeMode from(String name) {
        if (name != null) for (DecodeMode mode : values()) if (mode.name().equals(name)) return mode;
        return AUTO;
    }
}

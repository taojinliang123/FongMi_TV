package com.fongmi.android.tv.player.engine;

import androidx.media3.common.Player;

import com.fongmi.android.tv.player.exo.ExoPlayerEngine;
import com.fongmi.android.tv.player.ijk.IjkPlayerEngine;
import com.fongmi.android.tv.player.mpv.MpvPlayerEngine; // 确保引入了 MPV
import com.fongmi.android.tv.player.media.PlaySpec;
import com.fongmi.android.tv.setting.PlayerSetting;

public final class PlayerEngineFactory {

    public static PlayerEngine create(Player.Listener listener) {
        return create(currentType(), listener);
    }

    public static PlayerEngine create(PlaySpec spec, Player.Listener listener) {
        return create(currentType(), listener);
    }

    public static PlayerEngine create(PlayerEngine.Type type, Player.Listener listener) {
        return switch (type) {
            case IJK -> new IjkPlayerEngine(listener);
            case EXO -> new ExoPlayerEngine(listener);
            case MPV -> new MpvPlayerEngine(listener); // 【核心】在这里创建 MPV 引擎
        };
    }

    private static PlayerEngine.Type currentType() {
        int engine = PlayerSetting.getEngine();
        if (engine == PlayerSetting.ENGINE_IJK) {
            return PlayerEngine.Type.IJK;
        } else if (engine == PlayerSetting.ENGINE_MPV) {
            return PlayerEngine.Type.MPV; // 【核心】真正识别 MPV
        }
        return PlayerEngine.Type.EXO;
    }

    public static boolean matches(PlayerEngine engine, PlaySpec spec) {
        return engine != null && engine.getType() == currentType() && !engine.needsRebuild();
    }

    public static boolean canPreload(PlayerEngine engine, PlaySpec spec) {
        return engine != null && engine.getType() == PlayerEngine.Type.EXO && engine.canReuseForPreload();
    }
}

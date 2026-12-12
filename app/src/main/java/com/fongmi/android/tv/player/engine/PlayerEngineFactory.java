package com.fongmi.android.tv.player.engine;

import androidx.media3.common.Player;

import com.fongmi.android.tv.player.exo.ExoPlayerEngine;
import com.fongmi.android.tv.player.ijk.IjkPlayerEngine;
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
        };
    }

    private static PlayerEngine.Type currentType() {
        return PlayerSetting.getEngine() == PlayerSetting.ENGINE_IJK ? PlayerEngine.Type.IJK : PlayerEngine.Type.EXO;
    }

    public static boolean matches(PlayerEngine engine, PlaySpec spec) {
        return engine != null && engine.getType() == currentType() && !engine.needsRebuild();
    }

    public static boolean canPreload(PlayerEngine engine, PlaySpec spec) {
        return engine != null && engine.getType() == PlayerEngine.Type.EXO && engine.canReuseForPreload();
    }
}
